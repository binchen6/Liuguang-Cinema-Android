package cn.liuguang.cinema.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class ManagedDriveCopy(
    val file: RemoteFile,
    val fileId: String,
    val driveId: String = "",
    val location: String = "流光影院",
    val recorded: Boolean = false,
    val playing: Boolean = false
)

internal interface CopyReceiptLedger {
    fun fileIds(): Set<String>
    fun forgetFile(personalId: String): Int
}

internal class VaultCopyReceiptLedger(private val store: Vault) : CopyReceiptLedger {
    override fun fileIds() = DriveCopies.ids(store)
    override fun forgetFile(personalId: String) = DriveCopies.forgetFile(store, personalId)
}

/** Matches only an active playback of this personal account's file, never an offline cache or live item. */
internal fun isDriveFilePlaying(current: Playback?, account: Account, item: ManagedDriveCopy): Boolean {
    if (current == null || current.live || current.cacheId.isNotBlank()) return false
    if (current.film.site != account.source && current.cloudSource != account.source) return false
    if (current.film.id == item.fileId || current.film.id == item.file.id) return true
    val playingPath = current.driveMedia?.filePath.orEmpty()
    return playingPath.isNotBlank() && playingPath == item.file.path
}

/**
 * Manages single-file deletion for transferred media inside the current personal account's
 * "流光影院" folder. DriveCopies only supplies local receipt ids; targets are always re-resolved
 * from the official personal folder listing immediately before deletion and never from share APIs.
 */
internal class DriveCopyCleaner(
    private val account: Account,
    private val ledger: CopyReceiptLedger,
    private val http: ShareTransport = officialTransport(),
    private val current: () -> Boolean = { true },
    private val resolveAccount: suspend (Account) -> Account = { it },
    private val isPlaying: (ManagedDriveCopy) -> Boolean = { false },
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    init {
        require(account.type == Provider.QUARK || account.type == Provider.UC ||
            account.type == Provider.BAIDU || account.type == Provider.ALI)
    }

    suspend fun list(): List<ManagedDriveCopy> {
        checkSession()
        val protocol = Protocol(resolveAccount(account), http, current, pause)
        val items = protocol.personalMedia(ledger.fileIds())
        checkSession()
        return items.map { it.copy(playing = isPlaying(it)) }
            .sortedWith(compareByDescending<ManagedDriveCopy> { it.recorded }.thenBy { it.file.name.lowercase() })
    }

    /** Returns the number of local DriveCopies entries removed after confirmed remote deletion. */
    suspend fun delete(item: ManagedDriveCopy): Int {
        checkSession()
        val protocol = Protocol(resolveAccount(account), http, current, pause)
        val verified = protocol.verifyTarget(item)
        checkSession()
        if (isPlaying(verified)) throw UserProblem("该文件正在播放，已跳过删除；请先停止播放后再删除")
        protocol.deleteVerified(verified)
        // The remote delete is confirmed; clean matching receipts even if the UI closed meanwhile.
        return withContext(NonCancellable) { ledger.forgetFile(verified.fileId) }
    }

    private suspend fun checkSession() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw UserProblem("账号已变更，请重新打开已转存文件管理")
    }

    private class Protocol(
        private val active: Account,
        private val http: ShareTransport,
        private val current: () -> Boolean,
        private val pause: suspend (Long) -> Unit
    ) {
        private val provider = active.type
        private val idPattern = Regex("[a-zA-Z0-9_-]{1,160}")
        private val numericPattern = Regex("[1-9][0-9]{0,23}")
        private val folderName = "流光影院"
        private val baiduFolder = "/流光影院"
        private val allowedHosts: Set<String> = when (provider) {
            Provider.QUARK -> setOf("drive-pc.quark.cn")
            Provider.UC -> setOf("pc-api.uc.cn")
            Provider.BAIDU -> setOf("pan.baidu.com")
            Provider.ALI -> setOf("api.alipan.com", "openapi.alipan.com")
            else -> emptySet()
        }
        private val credentials: Map<String, String> = if (provider == Provider.ALI)
            mapOf("Authorization" to "Bearer ${active.secret}", "Referer" to provider.web,
                "Origin" to provider.web.trimEnd('/'), "User-Agent" to Servers.BROWSER_UA)
        else Servers.mappedHeaders(active)

        init { require(active.secret.isNotBlank() && !active.secret.any(Char::isISOControl)) }

        private suspend fun checkSession() {
            currentCoroutineContext().ensureActive()
            if (!current()) throw UserProblem("账号已变更，请重新打开已转存文件管理")
        }

        private suspend fun send(url: String, headers: Map<String, String> = credentials,
                                 body: RequestBody? = null): WebResult {
            checkSession()
            val parsed = try { url.toHttpUrl() } catch (_: Exception) { throw UserProblem("网盘接口地址无效") }
            if (!parsed.isHttps || parsed.port != 443 || parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty() || parsed.fragment != null || parsed.host !in allowedHosts)
                throw UserProblem("网盘接口地址不受信任")
            val reply = http.request(url, headers, body)
            checkSession()
            if (reply.url != url) throw UserProblem("网盘接口返回了意外跳转")
            return reply
        }

        private fun parseJson(reply: WebResult): JSONObject {
            if (reply.code !in 200..299) throw UserProblem("网盘拒绝了请求（HTTP ${reply.code}）")
            val text = reply.text().trimStart()
            if (text.startsWith("<html", true) || text.startsWith("<!doctype", true))
                throw UserProblem("网盘登录状态已失效，请重新登录")
            try { return JSONObject(reply.text()) } catch (_: JSONException) {
                throw UserProblem("网盘返回了无法核对的响应")
            }
        }

        private suspend fun quarkJson(url: String, body: RequestBody? = null): JSONObject {
            val doc = parseJson(send(url, credentials, body))
            val code = doc.optInt("code", -1)
            if (code != 0 || doc.optInt("status", 200) !in 200..299)
                throw UserProblem("网盘未接受请求（错误码 $code），请检查登录状态和权限")
            return doc
        }

        private fun drive(action: String): String = when (provider) {
            Provider.UC -> "https://pc-api.uc.cn/1/clouddrive/$action?pr=UCBrowser&fr=pc"
            Provider.QUARK -> "https://drive-pc.quark.cn/1/clouddrive/$action?pr=ucpro&fr=pc"
            else -> error("Unexpected provider")
        }

        private fun baiduBase(action: String) = "https://pan.baidu.com/api/$action"

        suspend fun personalMedia(recordedIds: Set<String>): List<ManagedDriveCopy> = when (provider) {
            Provider.QUARK, Provider.UC -> {
                val folder = ucTransferFolder() ?: return emptyList()
                ucFolderItems(folder).mapNotNull { file ->
                    if (file.directory || !file.playable()) null
                    else ManagedDriveCopy(file, file.id, location = folderName, recorded = file.id in recordedIds)
                }
            }
            Provider.BAIDU -> baiduFolderItems().map { file ->
                ManagedDriveCopy(file, file.id, location = baiduFolder, recorded = file.id in recordedIds)
            }
            Provider.ALI -> {
                val spaces = AliSpaces.ids(active)
                val multi = spaces.size > 1
                val found = ArrayList<ManagedDriveCopy>()
                for (folder in aliTransferFolders(spaces)) {
                    for (file in aliFolderItems(folder.remoteId)) {
                        if (file.directory || !file.playable()) continue
                        val ref = AliSpaces.file(active, file.id)
                        if (ref.driveId != folder.driveId) AliSpaces.conflict()
                        val label = if (multi) folderName + " · " + AliSpaces.label(active, folder.driveId) else folderName
                        found.add(ManagedDriveCopy(file, ref.fileId, ref.driveId, label,
                            ref.fileId in recordedIds || file.id in recordedIds))
                    }
                }
                found.distinctBy { it.driveId to it.fileId }
            }
            else -> emptyList()
        }

        suspend fun verifyTarget(item: ManagedDriveCopy): ManagedDriveCopy {
            if (item.file.directory || !item.file.playable())
                throw UserProblem("只能选择个人网盘中的视频或音频文件")
            return when (provider) {
                Provider.QUARK, Provider.UC -> {
                    if (!item.fileId.matches(idPattern) || item.fileId == "0")
                        throw UserProblem("目标文件标识无效")
                    val folder = ucTransferFolder()
                        ?: throw UserProblem("个人网盘未找到「流光影院」目录，未执行删除")
                    val fresh = ucFolderItems(folder).firstOrNull { it.id == item.fileId && !it.directory }
                        ?: throw UserProblem("个人网盘「流光影院」目录中已不存在该文件，未删除；请刷新列表")
                    if (!fresh.playable()) throw UserProblem("目标文件格式不可核对，未执行删除")
                    item.copy(file = fresh, fileId = fresh.id)
                }
                Provider.BAIDU -> {
                    if (!item.fileId.matches(numericPattern)) throw UserProblem("目标文件标识无效")
                    val fresh = baiduFolderItems().firstOrNull { it.id == item.fileId }
                        ?: throw UserProblem("个人网盘「$baiduFolder」目录中已不存在该文件，未删除；请刷新列表")
                    checkBaiduDirectPath(fresh)
                    item.copy(file = fresh, fileId = fresh.id, location = baiduFolder)
                }
                Provider.ALI -> {
                    if (!item.fileId.matches(idPattern) || item.fileId == "root")
                        throw UserProblem("目标文件标识无效")
                    val spaces = AliSpaces.ids(active)
                    if (item.driveId.isNotBlank() && item.driveId !in spaces)
                        throw UserProblem("目标空间不属于当前账号个人网盘，未执行删除")
                    val matches = ArrayList<ManagedDriveCopy>()
                    for (folder in aliTransferFolders(spaces)) {
                        if (item.driveId.isNotBlank() && folder.driveId != item.driveId) continue
                        for (file in aliFolderItems(folder.remoteId)) {
                            if (file.directory) continue
                            val ref = AliSpaces.file(active, file.id)
                            if (ref.driveId == folder.driveId && ref.fileId == item.fileId)
                                matches.add(item.copy(file = file, fileId = ref.fileId,
                                    driveId = ref.driveId, location = folderName))
                        }
                    }
                    matches.distinctBy { it.driveId to it.fileId }.singleOrNull()
                        ?: throw UserProblem("个人网盘「流光影院」目录中未能唯一确认该文件，未删除；请刷新列表")
                }
                else -> throw UserProblem("不支持该网盘")
            }
        }

        suspend fun deleteVerified(target: ManagedDriveCopy) {
            checkSession()
            when (provider) {
                Provider.QUARK, Provider.UC -> deleteQuark(target.fileId)
                Provider.BAIDU -> deleteBaidu(target.file)
                Provider.ALI -> deleteAli(target.driveId, target.fileId)
                else -> throw UserProblem("不支持该网盘")
            }
        }

        private class UcRow(val file: RemoteFile, val directory: Boolean)

        private fun parseUcRows(list: JSONArray): List<UcRow> {
            val out = ArrayList<UcRow>()
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: throw UserProblem("网盘目录返回了异常条目")
                val fid = row.text("fid")
                val name = row.text("file_name")
                val dir = row.optBoolean("dir") || row.optInt("dir") == 1
                if (!fid.matches(idPattern) || fid == "0" || name.isBlank() || name.length > 512 ||
                    name.any(Char::isISOControl) || (!dir && ('/' in name || '\\' in name)))
                    throw UserProblem("网盘目录文件信息未能核对")
                out.add(UcRow(RemoteFile(fid, name, dir, row.optLong("size")), dir))
            }
            return out
        }

        private suspend fun ucTransferFolder(): String? {
            val matches = LinkedHashSet<String>()
            var marker = ""
            for (page in 1..50) {
                val number = if (marker.isEmpty()) page else marker.toIntOrNull() ?: break
                val url = urlParams(drive("file/sort"), "pdir_fid" to "0", "_page" to number,
                    "_size" to 200, "_sort" to "file_type:asc,file_name:asc")
                val doc = quarkJson(url)
                val list = doc.optJSONObject("data")?.optJSONArray("list")
                    ?: throw UserProblem("网盘未返回根目录列表")
                if (list.length() > 200) throw UserProblem("网盘根目录返回超出预期")
                for (row in parseUcRows(list)) if (row.directory && row.file.name == folderName) matches.add(row.file.id)
                if (matches.size > 1) throw UserProblem("个人根目录存在多个「流光影院」文件夹，请先在网盘中核对")
                marker = Servers.numberedDrivePage(doc, page, list.length(), 200)
                if (marker.isEmpty()) return matches.singleOrNull()
            }
            throw UserProblem("个人网盘根目录过大，未能核对「流光影院」目录")
        }

        private suspend fun ucFolderItems(folderFid: String): List<RemoteFile> {
            if (!folderFid.matches(idPattern) || folderFid == "0") throw UserProblem("个人目录编号无效")
            val found = LinkedHashMap<String, RemoteFile>()
            var marker = ""
            for (page in 1..50) {
                val number = if (marker.isEmpty()) page else marker.toIntOrNull() ?: break
                val url = urlParams(drive("file/sort"), "pdir_fid" to folderFid, "_page" to number,
                    "_size" to 200, "_sort" to "file_type:asc,file_name:asc")
                val doc = quarkJson(url)
                val list = doc.optJSONObject("data")?.optJSONArray("list")
                    ?: throw UserProblem("网盘未返回目录列表")
                if (list.length() > 200) throw UserProblem("网盘目录返回超出预期")
                for (row in parseUcRows(list)) {
                    val previous = found.put(row.file.id, row.file)
                    if (previous != null && previous != row.file)
                        throw UserProblem("网盘目录分页出现冲突记录，请刷新重试")
                }
                marker = Servers.numberedDrivePage(doc, page, list.length(), 200)
                if (marker.isEmpty()) return found.values.toList()
            }
            throw UserProblem("「流光影院」目录未能完整核对，请在官方网盘确认")
        }

        private suspend fun deleteQuark(fid: String) {
            if (!fid.matches(idPattern) || fid == "0") throw UserProblem("目标文件标识无效")
            val body = JSONObject().put("action_type", 2).put("filelist", JSONArray().put(fid))
                .put("exclude_fids", JSONArray()).body()
            val doc = quarkJson(drive("file/delete"), body)
            val data = doc.optJSONObject("data")
            val taskId = data?.text("task_id").orEmpty()
            val finish = data?.optBoolean("finish", false) == true
            if (taskId.isNotEmpty() && !finish) {
                if (taskId.length > 512 || taskId.any(Char::isISOControl))
                    throw UserProblem("网盘返回了无效的任务标识，转存记录已保留")
                var completed = false
                for (i in 0 until 8) {
                    pause(350L + i * 100L)
                    val taskUrl = urlParams(drive("task"), "task_id" to taskId, "retry_index" to i)
                    val task = quarkJson(taskUrl).optJSONObject("data")
                    when (task?.text("status").orEmpty()) {
                        "2" -> { completed = true; break }
                        "3" -> throw UserProblem("网盘删除任务执行失败，转存记录已保留")
                    }
                }
                if (!completed) throw UserProblem("网盘删除任务尚未确认完成，转存记录已保留")
            }
            val infoUrl = urlParams(drive("file/info"), "fids" to fid)
            val reply = send(infoUrl)
            val info = try { JSONObject(reply.text()) } catch (_: JSONException) {
                throw UserProblem("未能核对网盘删除结果，转存记录已保留")
            }
            val code = info.optInt("code", -1)
            val dataObj = info.optJSONObject("data")
            val dataList = info.optJSONArray("data")
            if (dataObj?.text("fid") == fid || dataList != null &&
                (0 until dataList.length()).any { dataList.optJSONObject(it)?.text("fid") == fid })
                throw UserProblem("网盘仍返回该文件，未确认删除，转存记录已保留")
            val notFoundCode = code == 21001 && (reply.code in 200..299 || reply.code == 404)
            val emptyData = reply.code in 200..299 && code == 0 &&
                (dataObj == null || dataObj.text("fid").isEmpty()) &&
                (dataList == null || dataList.length() == 0)
            if (!notFoundCode && !emptyData)
                throw UserProblem("未能确认网盘文件已移除，转存记录已保留")
        }

        private fun checkBaiduDirectPath(file: RemoteFile) {
            val name = file.name
            if (file.directory || name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name ||
                name.any(Char::isISOControl) || !file.id.matches(numericPattern) ||
                file.path != "$baiduFolder/$name")
                throw UserProblem("百度网盘目录路径未能核对，未执行删除")
        }

        private suspend fun baiduFolderItems(): List<RemoteFile> {
            val found = LinkedHashMap<String, RemoteFile>()
            for (page in 1..50) {
                val url = urlParams(baiduBase("list"), "dir" to baiduFolder, "order" to "name", "desc" to 0,
                    "page" to page, "num" to 200, "channel" to "chunlei", "web" to 1, "app_id" to 250528)
                val doc = parseJson(send(url))
                val errno = doc.optInt("errno", -1)
                if (errno == -9) return emptyList()
                if (errno != 0) throw UserProblem("百度网盘目录读取失败（错误码 $errno），请检查登录状态")
                val list = doc.optJSONArray("list") ?: throw UserProblem("百度网盘未返回完整目录")
                if (list.length() > 200) throw UserProblem("百度网盘目录返回超出预期")
                for (i in 0 until list.length()) {
                    val row = list.optJSONObject(i) ?: throw UserProblem("百度网盘目录包含异常条目")
                    if (row.optInt("isdir", 0) == 1) continue
                    val file = RemoteFile(row.text("fs_id"), row.text("server_filename"), false,
                        row.optLong("size"), path = row.text("path"))
                    checkBaiduDirectPath(file)
                    val previous = found.put(file.id, file)
                    if (previous != null && previous != file)
                        throw UserProblem("百度网盘目录分页出现冲突记录，请刷新重试")
                }
                val next = Servers.numberedDrivePage(doc, page, list.length(), 200)
                if (next.isEmpty()) return found.values.toList()
            }
            throw UserProblem("「流光影院」目录未能完整核对，请在官方网盘确认")
        }

        private suspend fun deleteBaidu(file: RemoteFile) {
            checkBaiduDirectPath(file)
            val tokenUrl = urlParams(baiduBase("gettemplatevariable"),
                "fields" to JSONArray().put("bdstoken").toString(),
                "channel" to "chunlei", "web" to 1, "app_id" to 250528)
            val tokenDoc = parseJson(send(tokenUrl))
            if (tokenDoc.optInt("errno", -1) != 0)
                throw UserProblem("百度网盘登录状态无效，未删除")
            val token = tokenDoc.optJSONObject("result")?.text("bdstoken").orEmpty()
            if (token.isBlank() || token.length > 512 || token.any(Char::isISOControl))
                throw UserProblem("未能取得百度网盘操作凭证，未删除")
            val url = urlParams(baiduBase("filemanager"), "opera" to "delete", "async" to 0,
                "channel" to "chunlei", "web" to 1, "app_id" to 250528, "bdstoken" to token)
            val form = FormBody.Builder().add("filelist", JSONArray().put(file.path).toString())
                .add("async", "0").add("bdstoken", token).build()
            val doc = parseJson(send(url, credentials, form))
            val errno = doc.optInt("errno", -1)
            if (errno != 0) throw UserProblem("百度网盘拒绝了删除（错误码 $errno），转存记录已保留")
            val info = doc.optJSONArray("info")
            val entry = if (info != null && info.length() == 1) info.optJSONObject(0) else null
            if (entry == null || entry.optInt("errno", -1) != 0 || entry.text("path") != file.path)
                throw UserProblem("百度网盘未确认该文件删除结果，转存记录已保留")
        }

        private class AliFolder(val driveId: String, val remoteId: String)

        private suspend fun aliRead(url: String, body: JSONObject?): JSONObject {
            val reply = send(url, credentials, body?.body())
            if (reply.code !in 200..299) AliSpaces.conflict()
            return try { JSONObject(reply.text()) } catch (_: JSONException) { AliSpaces.conflict() }
        }

        private suspend fun aliTransferFolders(spaces: List<String>): List<AliFolder> {
            val folders = ArrayList<AliFolder>()
            for (driveId in spaces) {
                val rootRemote = AliSpaces.root(active, driveId)
                val found = LinkedHashMap<String, String>()
                var marker = ""
                var complete = false
                for (page in 1..50) {
                    val currentMarker = marker
                    val result = AliDirectory.folder(active, rootRemote, "", currentMarker, ::aliRead)
                    for (entry in result.items) {
                        if (!entry.directory || entry.name != folderName) continue
                        val ref = AliSpaces.file(active, entry.id)
                        if (ref.driveId != driveId) AliSpaces.conflict()
                        found[ref.fileId] = entry.id
                    }
                    if (found.size > 1) throw UserProblem("阿里云盘存在多个「流光影院」文件夹，请先在网盘中核对")
                    if (result.next.isEmpty()) { complete = true; break }
                    marker = result.next
                    if (marker == currentMarker) throw UserProblem("阿里云盘目录分页游标异常")
                    if (found.isNotEmpty()) { complete = true; break }
                }
                if (!complete) throw UserProblem("阿里云盘根目录未能完整核对")
                for (remoteId in found.values) folders.add(AliFolder(driveId, remoteId))
            }
            return folders
        }

        private suspend fun aliFolderItems(folderRemoteId: String): List<RemoteFile> {
            val found = LinkedHashMap<String, RemoteFile>()
            var marker = ""
            for (page in 1..50) {
                val currentMarker = marker
                val result = AliDirectory.folder(active, folderRemoteId, "", currentMarker, ::aliRead)
                for (entry in result.items) {
                    val previous = found.put(entry.id, entry)
                    if (previous != null && previous != entry) AliSpaces.invalid()
                }
                if (result.next.isEmpty()) return found.values.toList()
                marker = result.next
                if (marker == currentMarker) throw UserProblem("阿里云盘目录分页游标异常")
            }
            throw UserProblem("阿里云盘「流光影院」目录未能完整核对")
        }

        private suspend fun deleteAli(driveId: String, fileId: String) {
            if (driveId !in AliSpaces.ids(active) || !fileId.matches(idPattern) || fileId == "root")
                throw UserProblem("目标文件不在当前账号个人空间内，未执行删除")
            val url = if (active.aliWeb) "https://api.alipan.com/v2/recyclebin/trash"
                else "https://openapi.alipan.com/adrive/v1.0/openFile/recyclebin/trash"
            val body = JSONObject().put("drive_id", driveId).put("file_id", fileId).body()
            val doc = parseJson(send(url, credentials, body))
            try { AliSpaces.envelope(doc) } catch (_: UserProblem) {
                throw UserProblem("阿里云盘拒绝了删除请求，转存记录已保留")
            }
            val echoDrive = doc.text("drive_id")
            if (doc.text("file_id") != fileId || (echoDrive.isNotEmpty() && echoDrive != driveId))
                throw UserProblem("阿里云盘返回的文件标识不匹配，未确认删除，转存记录已保留")
            if (doc.text("async_task_id").isNotEmpty())
                throw UserProblem("阿里云盘返回了异步处理任务，未确认完成，转存记录已保留；请到官方网盘核对")
        }
    }

    companion object {
        private val officialHttp = ShareTransport { url, headers, body ->
            val bytes = body?.let { part -> Buffer().also(part::writeTo).readByteArray() }
            Net.exchange(url, method = if (body == null) "GET" else "POST", headers = headers,
                body = bytes, limit = 3 * 1024 * 1024, publicOnly = false, timeoutSeconds = 23,
                follow = false, singleAttempt = true)
        }

        private fun officialTransport() = officialHttp
    }
}
