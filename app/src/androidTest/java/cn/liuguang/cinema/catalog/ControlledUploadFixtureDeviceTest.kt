package cn.liuguang.cinema.catalog

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.Account
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.CloudCredentials
import cn.liuguang.cinema.data.CloudEpisode
import cn.liuguang.cinema.data.CloudShare
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.Provider
import cn.liuguang.cinema.data.Servers
import cn.liuguang.cinema.data.WebResult
import cn.liuguang.cinema.data.text
import cn.liuguang.cinema.data.urlParams
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

private fun md5Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

private fun httpDate(): String = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
    .apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date())

private fun form(pairs: List<Pair<String, String>>): Pair<ByteArray, String> {
    val builder = FormBody.Builder()
    pairs.forEach { (key, value) -> builder.add(key, value) }
    val built = builder.build()
    val buffer = Buffer()
    built.writeTo(buffer)
    return buffer.readByteArray() to built.contentType().toString()
}

/** Creates and removes one synthetic public share in the QA account root. Only
 * booleans, counts and numeric HTTP/provider codes are ever reported. */
class ControlledUploadFixtureDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()

    private class StageFailure(val stage: String, val http: Int = 0, val code: Long = 0L,
                               val reason: String = "") : Exception()

    private fun report(value: String) {
        runner.sendStatus(0, Bundle().apply { putString("stream", "\nQA upload-fixture $value\n") })
    }


    private class Receipt(
        val service: String,
        val dirName: String,
        val folderId: String,
        val fileName: String,
        val fileId: String,
        val bytes: Long,
        val shareId: String,
        val sharePublicId: String,
        val uploadComplete: Boolean,
        val shareCreated: Boolean,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("version", 1)
            .put("service", service)
            .put("dirName", dirName)
            .put("folderId", folderId)
            .put("fileName", fileName)
            .put("fileId", fileId)
            .put("bytes", bytes)
            .put("shareId", shareId)
            .put("sharePublicId", sharePublicId)
            .put("uploadComplete", uploadComplete)
            .put("shareCreated", shareCreated)

        companion object {
            fun parse(text: String): Receipt {
                val o = try { JSONObject(text) } catch (_: Exception) { throw StageFailure("receipt-parse") }
                val service = o.optString("service")
                val dirName = o.optString("dirName")
                if (service !in setOf("QUARK", "UC", "BAIDU") || !dirName.matches(Regex("Liuguang-QA-[0-9a-f]{12}")))
                    throw StageFailure("receipt-parse")
                val fileName = o.optString("fileName")
                if (fileName != "qa-upload-src.mp4") throw StageFailure("receipt-parse")
                return Receipt(service, dirName, o.optString("folderId"), fileName, o.optString("fileId"),
                    o.optLong("bytes", 0L), o.optString("shareId"), o.optString("sharePublicId"),
                    o.optBoolean("uploadComplete"), o.optBoolean("shareCreated"))
            }
        }
    }

    private fun sampleFile(login: LoginSite) = File(app.cacheDir, "drive-qa-public-" + login.name.lowercase())
    private fun receiptFile(login: LoginSite) = File(app.cacheDir, "drive-qa-upload-receipt-" + login.name.lowercase())

    private fun writeLocal(file: File, text: String, stage: String) {
        try {
            if (file.exists()) {
                if (!file.isFile || Files.isSymbolicLink(file.toPath())) throw StageFailure(stage)
            }
            file.writeText(text, Charsets.UTF_8)
            if (!file.isFile || file.readText(Charsets.UTF_8) != text) throw StageFailure(stage)
        } catch (e: StageFailure) { throw e } catch (_: Exception) { throw StageFailure(stage) }
    }

    private fun saveReceipt(login: LoginSite, receipt: Receipt) =
        writeLocal(receiptFile(login), receipt.json().toString(), "receipt-write")

    private class Session(val login: LoginSite, val account: Account, val live: () -> Boolean) {
        val provider: Provider = account.type
        val apiHeaders: Map<String, String> = Servers.mappedHeaders(account)
        private val apiHost = when (provider) {
            Provider.QUARK -> "drive-pc.quark.cn"
            Provider.UC -> "pc-api.uc.cn"
            Provider.BAIDU -> "pan.baidu.com"
            else -> throw StageFailure("provider")
        }
        private val quarkPaths = setOf(
            "file", "file/sort", "file/info", "file/delete", "task",
            "file/upload/pre", "file/update/hash", "file/upload/auth", "file/upload/finish",
            "share", "share/password", "share/delete", "share/sharepage/token"
        )
        private val baiduPaths = setOf(
            "/api/gettemplatevariable", "/api/list", "/api/create", "/api/precreate", "/api/filemanager",
            "/share/pset", "/share/cancel", "/share/record", "/rest/2.0/pcs/file"
        )

        private fun note(value: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("stream", "\nQA upload-fixture $value\n")
            })
        }

        private suspend fun guard(stage: String) {
            currentCoroutineContext().ensureActive()
            if (!live()) throw StageFailure(stage, code = -999)
        }

        private fun quarkUrl(action: String, extra: Map<String, Any?> = emptyMap()): String {
            if (action !in quarkPaths) throw StageFailure("whitelist")
            val base = "https://$apiHost/1/clouddrive/$action"
            val pr = if (provider == Provider.UC) "UCBrowser" else "ucpro"
            val all = ArrayList<Pair<String, Any?>>()
            all.add("pr" to pr)
            all.add("fr" to "pc")
            all.addAll(extra.map { it.key to it.value })
            return urlParams(base, *all.toTypedArray())
        }

        private fun baiduUrl(path: String, token: String? = null, extra: List<Pair<String, Any?>> = emptyList()): String {
            if (path !in baiduPaths) throw StageFailure("whitelist")
            val params = arrayListOf<Pair<String, Any?>>("channel" to "chunlei", "web" to 1, "app_id" to 250528)
            params.addAll(extra)
            if (token != null) params.add("bdstoken" to token)
            return urlParams("https://pan.baidu.com$path", *params.toTypedArray())
        }

        suspend fun send(stage: String, url: String, method: String, headers: Map<String, String>,
                         body: ByteArray? = null, contentType: String? = null, ossHost: String? = null): WebResult {
            guard(stage)
            val parsed = url.toHttpUrlOrNull() ?: throw StageFailure(stage, reason = "url-parse")
            if (!parsed.isHttps || parsed.port != 443 || parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty() || parsed.fragment != null) throw StageFailure(stage, reason = "url-scheme")
            if (ossHost != null) {
                val ossSuffixOk = ossHost.endsWith(".aliyuncs.com") || ossHost.endsWith(".quark.cn") ||
                    (provider == Provider.UC && ossHost.endsWith(".uc.cn"))
                if (parsed.host != ossHost || !ossSuffixOk ||
                    parsed.encodedPath.length <= 1 || headers.keys.any { it.equals("Cookie", true) })
                    throw StageFailure(stage, reason = "oss-host")
            } else if (provider == Provider.BAIDU) {
                val ok = parsed.host == "pan.baidu.com" && parsed.encodedPath in baiduPaths ||
                    parsed.host == "d.pcs.baidu.com" && parsed.encodedPath == "/rest/2.0/pcs/superfile2" ||
                    parsed.host == "pcs.baidu.com" && parsed.encodedPath == "/rest/2.0/pcs/file"
                if (!ok) throw StageFailure(stage, reason = "baidu-host")
            } else {
                val relative = parsed.encodedPath.removePrefix("/1/clouddrive/")
                if (parsed.host != apiHost || relative == parsed.encodedPath || relative !in quarkPaths)
                    throw StageFailure(stage, reason = "quark-host")
            }
            val scoped = if (contentType != null) headers + ("Content-Type" to contentType) else headers
            val reply = try {
                Net.exchange(url, method, scoped, body, limit = 4 * 1024 * 1024, publicOnly = false,
                    timeoutSeconds = 30, follow = false, singleAttempt = true)
            } catch (e: Exception) {
                val name = e.javaClass.simpleName.filter { it.isLetterOrDigit() || it == '_' }.take(48)
                throw StageFailure(stage, reason = name)
            }
            if (reply.url != url) throw StageFailure(stage, reply.code, reason = "reply-url")
            guard(stage)
            return reply
        }

        private fun quarkCode(doc: JSONObject): Pair<Int, Int> = doc.optInt("code", -1) to doc.optInt("status", 200)

        private fun quarkCheck(stage: String, reply: WebResult): JSONObject {
            val doc = try { JSONObject(reply.text()) } catch (_: Exception) { throw StageFailure(stage, reply.code) }
            val (code, status) = quarkCode(doc)
            if (reply.code !in 200..299 || code != 0 || status !in 200..299) throw StageFailure(stage, reply.code, code.toLong())
            return doc
        }

        private fun baiduErrno(doc: JSONObject): Int = when {
            doc.has("errno") -> doc.optInt("errno", -1)
            doc.has("error_code") -> doc.optInt("error_code", -1)
            else -> -1
        }

        private suspend fun baiduJson(stage: String, url: String, method: String = "GET",
                                      body: ByteArray? = null, contentType: String? = null,
                                      allow: Set<Int> = emptySet()): JSONObject {
            val reply = send(stage, url, method, apiHeaders, body, contentType)
            val doc = try { JSONObject(reply.text()) } catch (_: Exception) { throw StageFailure(stage, reply.code) }
            val errno = baiduErrno(doc)
            if (reply.code !in 200..299 || errno != 0 && errno !in allow) throw StageFailure(stage, reply.code, errno.toLong())
            return doc
        }

        private suspend fun baiduListPage(stage: String, dirPath: String, token: String, page: Int,
                                          allowMissing: Boolean): Pair<JSONArray, Int> {
            val url = baiduUrl("/api/list", token, listOf("dir" to dirPath, "order" to "name", "desc" to 0,
                "page" to page, "num" to 200))
            val reply = send(stage, url, "GET", apiHeaders)
            val doc = try { JSONObject(reply.text()) } catch (_: Exception) { throw StageFailure(stage, reply.code) }
            val errno = baiduErrno(doc)
            if (reply.code in 200..299 && errno == -9 && allowMissing) return JSONArray() to -9
            if (reply.code !in 200..299 || errno != 0) throw StageFailure(stage, reply.code, errno.toLong())
            val list = doc.optJSONArray("list") ?: JSONArray()
            return list to 0
        }

        suspend fun baiduList(dirPath: String, token: String, allowMissing: Boolean = false): List<JSONObject>? {
            if (baiduListPage("folder-list", dirPath, token, 1, allowMissing).second == -9) return null
            val out = ArrayList<JSONObject>()
            for (page in 1..50) {
                val (list, _) = baiduListPage("folder-list", dirPath, token, page, allowMissing)
                for (i in 0 until list.length()) list.optJSONObject(i)?.let(out::add)
                val next = try { Servers.numberedDrivePage(JSONObject().put("errno", 0).put("list", list),
                    page, list.length(), 200) } catch (_: Exception) { "" }
                if (next.isEmpty() || list.length() < 200) break
            }
            return out
        }

        suspend fun baiduToken(): String {
            val url = baiduUrl("/api/gettemplatevariable", null, listOf("fields" to JSONArray().put("bdstoken").toString()))
            val doc = baiduJson("bdstoken", url)
            val token = doc.optJSONObject("result")?.text("bdstoken").orEmpty()
            if (token.isBlank() || token.length > 512 || token.any(Char::isISOControl)) throw StageFailure("bdstoken")
            return token
        }

        suspend fun ucList(pdirFid: String): List<JSONObject> {
            val out = ArrayList<JSONObject>()
            for (page in 1..50) {
                val url = quarkUrl("file/sort", mapOf("pdir_fid" to pdirFid, "_page" to page, "_size" to 200,
                    "_fetch_total" to 1, "_sort" to "file_type:asc,file_name:asc"))
                val reply = send("folder-list", url, "GET", apiHeaders)
                val doc = quarkCheck("folder-list", reply)
                val list = doc.optJSONObject("data")?.optJSONArray("list") ?: throw StageFailure("folder-list", reply.code)
                for (i in 0 until list.length()) list.optJSONObject(i)?.let(out::add)
                val next = try { Servers.numberedDrivePage(doc, page, list.length(), 200) } catch (_: Exception) { "" }
                if (next.isEmpty() || list.length() < 200) break
            }
            return out
        }

        private fun isUcDir(row: JSONObject): Boolean = row.optBoolean("dir") || row.optInt("dir") == 1
        private fun isBaiduDir(row: JSONObject): Boolean = row.optInt("isdir", 0) == 1

        suspend fun makeFolder(dirName: String, bytes: Long): Pair<String, String> {
            if (provider != Provider.BAIDU) {
                val body = JSONObject().put("file_name", dirName).put("dir_path", "")
                    .put("pdir_fid", "0").put("dir_init_lock", false).toString().toByteArray(Charsets.UTF_8)
                val doc = quarkCheck("mkdir", send("mkdir", quarkUrl("file"), "POST", apiHeaders, body, "application/json; charset=utf-8"))
                var folderId = doc.optJSONObject("data")?.text("fid").orEmpty()
                var found: String? = null
                for (attempt in 0 until 6) {
                    val matches = ucList("0").filter { isUcDir(it) && it.text("file_name") == dirName }
                    if (matches.size > 1) throw StageFailure("folder-unique")
                    if (matches.size == 1) {
                        val id = matches[0].text("fid")
                        if (folderId.isNotBlank() && folderId != id) throw StageFailure("folder-unique")
                        folderId = id
                        found = id
                        break
                    }
                    delay(400)
                }
                if (folderId.isBlank() || found == null || !folderId.matches(Regex("[a-zA-Z0-9_-]{1,160}")))
                    throw StageFailure("folder-unique")
                return folderId to ""
            }
            val token = baiduToken()
            val (formBytes, formType) = form(listOf("path" to "/$dirName", "isdir" to "1", "size" to "0",
                "block_list" to "[]", "rtype" to "3"))
            val doc = baiduJson("mkdir", baiduUrl("/api/create", token), "POST", formBytes, formType)
            var folderId = doc.opt("fs_id")?.toString().orEmpty()
            val root = baiduList("/", token) ?: emptyList()
            val matches = root.filter { isBaiduDir(it) && it.text("server_filename") == dirName }
            if (matches.size != 1) throw StageFailure("folder-unique")
            val listedId = matches[0].opt("fs_id")?.toString().orEmpty()
            if (!listedId.matches(Regex("[1-9][0-9]{0,23}"))) throw StageFailure("folder-unique")
            if (folderId.isNotBlank() && folderId != listedId) throw StageFailure("folder-unique")
            folderId = listedId
            return folderId to token
        }

        private fun ossHeaders(authKey: String, mime: String, date: String, extra: Map<String, String> = emptyMap()) =
            mapOf("Authorization" to authKey, "Content-Type" to mime,
                "x-oss-date" to date,
                "x-oss-user-agent" to "aliyun-sdk-js/6.6.1 Chrome 98.0.4758.80 on Windows 10 64-bit",
                "Referer" to provider.web) + extra

        private suspend fun quarkAuth(stage: String, taskId: String, authInfo: String, authMeta: String): String {
            val body = JSONObject().put("auth_info", authInfo).put("auth_meta", authMeta)
                .put("task_id", taskId).toString().toByteArray(Charsets.UTF_8)
            val doc = quarkCheck(stage, send(stage, quarkUrl("file/upload/auth"), "POST", apiHeaders,
                body, "application/json; charset=utf-8"))
            val key = doc.optJSONObject("data")?.text("auth_key").orEmpty()
            if (key.isBlank()) throw StageFailure(stage)
            return key
        }

        suspend fun uploadQuark(folderId: String, fileName: String, bytes: ByteArray,
                                        onPreFid: (String) -> Unit): String {
            val now = System.currentTimeMillis()
            val mime = "video/mp4"
            val preBody = JSONObject().put("ccp_hash_update", true).put("dir_name", "")
                .put("file_name", fileName).put("format_type", mime)
                .put("l_created_at", now).put("l_updated_at", now)
                .put("pdir_fid", folderId).put("size", bytes.size).toString().toByteArray(Charsets.UTF_8)
            val preDoc = quarkCheck("upload-pre", send("upload-pre", quarkUrl("file/upload/pre"), "POST",
                apiHeaders, preBody, "application/json; charset=utf-8"))
            val data = preDoc.optJSONObject("data") ?: throw StageFailure("upload-pre", reason = "dataMissing")
            val taskId = data.text("task_id")
            val fileId = data.text("fid")
            val uploadId = data.text("upload_id")
            val objKey = data.text("obj_key")
            val bucket = data.text("bucket")
            val uploadUrl = data.text("upload_url")
            val authInfo = data.text("auth_info")
            val rawRest = uploadUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
            val hostOnly = rawRest
            val objSafe = objKey.isNotBlank() && objKey.all { it.isLetterOrDigit() || it in "-_./" } &&
                objKey.split('/').none { it.isEmpty() || it == ".." }
            val hostSuffixOk = hostOnly.isNotBlank() && !hostOnly.contains('/') && !hostOnly.contains(':') &&
                (hostOnly.endsWith(".aliyuncs.com") || hostOnly.endsWith(".quark.cn") ||
                    provider == Provider.UC && hostOnly.endsWith(".uc.cn"))
            val ossHost = if (hostOnly.startsWith("$bucket.")) hostOnly else "$bucket.$hostOnly"
            if (taskId.isBlank() || uploadId.isBlank() || !objSafe || objKey.any(Char::isISOControl) ||
                authInfo.isBlank() || !fileId.matches(Regex("[a-zA-Z0-9_-]{1,160}")) ||
                !bucket.matches(Regex("[a-z0-9][a-z0-9-]{1,62}")) || !hostSuffixOk ||
                (uploadUrl.startsWith("https://") || uploadUrl.startsWith("http://")) == false)
                throw StageFailure("upload-pre", reason = "pre-fields")
            val callbackObj = data.optJSONObject("callback")
            onPreFid(fileId)

            val sha1Hex = MessageDigest.getInstance("SHA-1").digest(bytes)
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
            val hashBody = JSONObject().put("md5", md5Hex(bytes)).put("sha1", sha1Hex)
                .put("task_id", taskId).toString().toByteArray(Charsets.UTF_8)
            val hashDoc = quarkCheck("upload-hash", send("upload-hash", quarkUrl("file/update/hash"), "POST",
                apiHeaders, hashBody, "application/json; charset=utf-8"))
            val rapidDone = data.optBoolean("finish", false) || hashDoc.optJSONObject("data")?.optBoolean("finish", false) == true
            if (!rapidDone) {
                val partSize = preDoc.optJSONObject("metadata")?.optLong("part_size", bytes.size.toLong())
                    ?.takeIf { it > 0L } ?: bytes.size.toLong()
                val etags = ArrayList<Pair<Int, String>>()
                var offset = 0
                var partNumber = 1
                while (offset < bytes.size) {
                    if (partNumber > 64) throw StageFailure("upload-part")
                    val end = minOf(bytes.size.toLong(), offset.toLong() + partSize).toInt()
                    val chunk = bytes.copyOfRange(offset, end)
                    val date = httpDate()
                    val ossUa = "aliyun-sdk-js/6.6.1 Chrome 98.0.4758.80 on Windows 10 64-bit"
                    val authMeta = "PUT\n\n$mime\n$date\nx-oss-date:$date\nx-oss-user-agent:$ossUa\n/$bucket/$objKey?partNumber=$partNumber&uploadId=$uploadId"
                    val authKey = quarkAuth("upload-auth-part", taskId, authInfo, authMeta)
                    val ossUrl = urlParams("https://$ossHost/$objKey", "partNumber" to partNumber, "uploadId" to uploadId)
                    val putReply = send("upload-part", ossUrl, "PUT",
                        ossHeaders(authKey, mime, date), chunk, mime, ossHost = ossHost)
                    if (putReply.code != 200) throw StageFailure("upload-part", putReply.code)
                    val etag = putReply.headers["ETag"]?.takeIf { it.isNotBlank() && it.length < 512 }
                        ?: throw StageFailure("upload-part", putReply.code)
                    etags.add(partNumber to etag)
                    offset = end
                    partNumber++
                }
                if (etags.isEmpty()) throw StageFailure("upload-commit")
                val xml = buildString {
                    append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<CompleteMultipartUpload>\n")
                    for ((number, etag) in etags) {
                        val safeTag = etag.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                        append("<Part>\n<PartNumber>").append(number).append("</PartNumber>\n<ETag>")
                            .append(safeTag).append("</ETag>\n</Part>\n")
                    }
                    append("</CompleteMultipartUpload>")
                }
                val xmlBytes = xml.toByteArray(Charsets.UTF_8)
                val contentMd5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(xmlBytes))
                val cbRaw = (callbackObj ?: JSONObject()).toString().toByteArray(Charsets.UTF_8)
                val cb64 = Base64.getEncoder().encodeToString(cbRaw)
                val date = httpDate()
                val ossUa = "aliyun-sdk-js/6.6.1 Chrome 98.0.4758.80 on Windows 10 64-bit"
                val commitMeta = "POST\n$contentMd5\napplication/xml\n$date\nx-oss-callback:$cb64\nx-oss-date:$date\nx-oss-user-agent:$ossUa\n/$bucket/$objKey?uploadId=$uploadId"
                val commitKey = quarkAuth("upload-auth-commit", taskId, authInfo, commitMeta)
                val commitUrl = urlParams("https://$ossHost/$objKey", "uploadId" to uploadId)
                val commitHeaders = ossHeaders(commitKey, "application/xml", date, mapOf("Content-MD5" to contentMd5, "x-oss-callback" to cb64))
                val commitReply = send("upload-commit", commitUrl, "POST", commitHeaders, xmlBytes, "application/xml", ossHost = ossHost)
                if (commitReply.code !in setOf(200, 203)) throw StageFailure("upload-commit", commitReply.code)
                val commitText = commitReply.text().trimStart()
                if (commitText.startsWith('{')) {
                    val cj = runCatching { JSONObject(commitText) }.getOrNull() ?: throw StageFailure("upload-commit", commitReply.code)
                    val cCode = if (cj.has("code")) cj.optInt("code", -1) else 0
                    if (cCode != 0 || cj.optString("status").lowercase() in setOf("fail", "failed", "error"))
                        throw StageFailure("upload-commit", commitReply.code, cCode.toLong())
                } else if (commitText.contains("<Error")) {
                    val ossErr = Regex("<Code>([A-Za-z0-9]{2,48})</Code>").find(commitText)?.groupValues?.get(1).orEmpty()
                    throw StageFailure("upload-commit", commitReply.code, reason = "xmlError:$ossErr")
                }
            }

            val finishBody = JSONObject().put("obj_key", objKey).put("task_id", taskId).toString().toByteArray(Charsets.UTF_8)
            quarkCheck("upload-finish", send("upload-finish", quarkUrl("file/upload/finish"), "POST",
                apiHeaders, finishBody, "application/json; charset=utf-8"))
            for (attempt in 0 until 10) {
                val files = ucList(folderId).filter { !isUcDir(it) }
                if (files.size == 1 && files[0].text("fid") == fileId && files[0].optLong("size") == bytes.size.toLong())
                    return fileId
                delay(500)
            }
            throw StageFailure("upload-verify")
        }

        private fun multipart(bytes: ByteArray, fileName: String, boundary: String): Pair<ByteArray, String> {
            val out = ByteArrayOutputStream()
            val head = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\nContent-Type: video/mp4\r\n\r\n"
            out.write(head.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            return out.toByteArray() to "multipart/form-data; boundary=$boundary"
        }

        suspend fun uploadBaidu(folderId: String, dirName: String, token: String, fileName: String,
                                        bytes: ByteArray): String {
            val md5 = md5Hex(bytes)
            val remotePath = "/$dirName/$fileName"
            val blockList = JSONArray().put(md5).toString()
            val (preBytes, preType) = form(listOf("path" to remotePath, "size" to bytes.size.toString(), "isdir" to "0",
                "block_list" to blockList, "autoinit" to "1", "rtype" to "3", "content-md5" to md5))
            val preDoc = baiduJson("precreate", baiduUrl("/api/precreate", token), "POST", preBytes, preType)
            val uploadId = preDoc.text("uploadid")
            if (uploadId.isBlank() || uploadId.length > 1024 || uploadId.any(Char::isISOControl)) throw StageFailure("precreate")
            val returnType = preDoc.optInt("return_type", 1)
            note("service=BAIDU stage=precreate ok=true returnUpload=${returnType != 2}")
            if (returnType != 2) {
                val random = SecureRandom()
                val boundary = "----LiuguangQa" + (0 until 16).joinToString("") { "%02x".format(Locale.ROOT, random.nextInt(256)) }
                val (mpBytes, mpType) = multipart(bytes, fileName, boundary)
                val uploadUrl = urlParams("https://d.pcs.baidu.com/rest/2.0/pcs/superfile2",
                    "method" to "upload", "type" to "tmpfile", "app_id" to 250528, "path" to remotePath,
                    "uploadid" to uploadId, "partseq" to 0)
                val reply = send("superfile2", uploadUrl, "POST", apiHeaders, mpBytes, mpType)
                val doc = try { JSONObject(reply.text()) } catch (_: Exception) { throw StageFailure("superfile2", reply.code) }
                val errCode = when {
                    doc.has("errno") -> doc.optInt("errno")
                    doc.has("error_code") -> doc.optInt("error_code")
                    else -> 0
                }
                val sliceMd5 = doc.text("md5").lowercase(Locale.ROOT)
                if (reply.code !in 200..299 || errCode != 0 || sliceMd5 != md5) throw StageFailure("superfile2", reply.code, errCode.toLong())
                note("service=BAIDU stage=superfile2 ok=true md5Match=true")
            }
            val (createBytes, createType) = form(listOf("path" to remotePath, "size" to bytes.size.toString(), "isdir" to "0",
                "block_list" to blockList, "uploadid" to uploadId, "rtype" to "3"))
            val createDoc = baiduJson("create", baiduUrl("/api/create", token), "POST", createBytes, createType)
            var fsId = createDoc.opt("fs_id")?.toString().orEmpty()
            val items = baiduList("/$dirName", token) ?: throw StageFailure("upload-verify")
            val files = items.filter { !isBaiduDir(it) }
            if (files.size != 1 || files[0].text("server_filename") != fileName || files[0].optLong("size") != bytes.size.toLong())
                throw StageFailure("upload-verify")
            val listedId = files[0].opt("fs_id")?.toString().orEmpty()
            if (fsId.isNotBlank() && fsId != listedId) throw StageFailure("upload-verify")
            fsId = listedId
            if (!fsId.matches(Regex("[1-9][0-9]{0,23}"))) throw StageFailure("upload-verify")
            note("service=BAIDU stage=create ok=true fsIdMatched=true")
            return fsId
        }

        private suspend fun quarkTask(taskId: String): JSONObject {
            for (attempt in 0 until 20) {
                val url = quarkUrl("task", mapOf("task_id" to taskId, "retry_index" to attempt))
                val reply = send("share-task", url, "GET", apiHeaders)
                val doc = try { JSONObject(reply.text()) } catch (_: Exception) { throw StageFailure("share-task", reply.code) }
                val data = doc.optJSONObject("data")
                if (reply.code in 200..299 && doc.optInt("code", -1) == 0 && data != null) {
                    val state = data.optInt("status", -1)
                    if (state == 2 || data.optLong("finished_at", 0L) > 0L) return data
                    if (state == 3) throw StageFailure("share-task", reply.code, 3L)
                }
                delay(500)
            }
            throw StageFailure("share-task-timeout")
        }

        suspend fun createShare(fileId: String, fileName: String, token: String): Pair<String, String> {
            if (provider != Provider.BAIDU) {
                val body = JSONObject().put("fid_list", JSONArray().put(fileId)).put("title", fileName)
                    .put("url_type", 1).put("expired_type", 2).toString().toByteArray(Charsets.UTF_8)
                val created = quarkCheck("share-create", send("share-create", quarkUrl("share"), "POST",
                    apiHeaders, body, "application/json; charset=utf-8"))
                var shareId = created.optJSONObject("data")?.text("share_id").orEmpty()
                if (shareId.isEmpty()) {
                    val taskId = created.optJSONObject("data")?.text("task_id").orEmpty()
                    if (taskId.isBlank()) throw StageFailure("share-create")
                    shareId = quarkTask(taskId).text("share_id")
                }
                if (shareId.isBlank()) throw StageFailure("share-task")
                val infoBody = JSONObject().put("share_id", shareId).toString().toByteArray(Charsets.UTF_8)
                val info = quarkCheck("share-link", send("share-link", quarkUrl("share/password"), "POST",
                    apiHeaders, infoBody, "application/json; charset=utf-8")).optJSONObject("data")
                    ?: throw StageFailure("share-link")
                if (!info.isNull("passcode") && info.text("passcode").isNotEmpty()) throw StageFailure("share-link-pwd")
                val shareUrl = info.text("share_url")
                val link = CloudShare.parse(shareUrl) ?: throw StageFailure("share-link-parse")
                val parsed = shareUrl.toHttpUrlOrNull()
                val expectedHost = if (provider == Provider.UC) "drive.uc.cn" else "pan.quark.cn"
                if (link.provider != provider || link.code.isNotEmpty() || parsed?.host != expectedHost ||
                    parsed.queryParameter("pwd") != null || parsed.queryParameter("passcode") != null ||
                    parsed.queryParameter("share_pwd") != null) throw StageFailure("share-link-parse")
                val pwdId = link.id
                if (!pwdId.matches(Regex("[a-zA-Z0-9_-]{1,24}"))) throw StageFailure("share-link-parse")
                if (info.text("pwd_id").isNotEmpty() && info.text("pwd_id") != pwdId) throw StageFailure("share-link-parse")
                return shareId to pwdId
            }

            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val random = SecureRandom()
            val randomPwd = buildString(4) { repeat(4) { append(alphabet[random.nextInt(alphabet.length)]) } }
            val fidArray = JSONArray().put(fileId.toLong()).toString()
            val (pBytes, pType) = form(listOf("fid_list" to fidArray, "schannel" to "4", "channel_list" to "[]",
                "period" to "1", "public" to "0", "pwd" to randomPwd, "is_knowledge" to "0",
                "linkOrQrcode" to "link"))
            val doc = baiduJson("share-create", baiduUrl("/share/pset", token), "POST", pBytes, pType)
            val linkStr = doc.text("link")
            val parsed = linkStr.toHttpUrlOrNull() ?: throw StageFailure("share-link-parse")
            val link = CloudShare.parse(linkStr) ?: throw StageFailure("share-link-parse")
            if (link.provider != Provider.BAIDU || link.code.isNotEmpty() || parsed.host != "pan.baidu.com" ||
                parsed.queryParameter("pwd") != null || parsed.pathSegments.size != 2 ||
                !link.id.matches(Regex("1[a-zA-Z0-9_-]{22}"))) throw StageFailure("share-link-parse")
            val shareId = doc.opt("shareid")?.toString().orEmpty()
            if (!shareId.matches(Regex("[1-9][0-9]{0,23}"))) throw StageFailure("share-link-parse")
            note("service=BAIDU stage=share-create ok=true days=1 sharePasswordSet=${randomPwd.length == 4} pwdPersisted=false")
            return shareId to link.id
        }

        suspend fun cancelShare(receipt: Receipt, token: String?): Pair<Boolean, Long> {
            if (receipt.shareId.isBlank() || !receipt.shareCreated) return false to 0L
            if (provider != Provider.BAIDU) {
                if (!receipt.shareId.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) throw StageFailure("share-cancel")
                try {
                    val body = JSONObject().put("share_ids", JSONArray().put(receipt.shareId))
                        .toString().toByteArray(Charsets.UTF_8)
                    quarkCheck("share-cancel", send("share-cancel", quarkUrl("share/delete"), "POST",
                        apiHeaders, body, "application/json; charset=utf-8"))
                } catch (_: StageFailure) { /* Confirm by public token denial below. */ }
                var lastCode = 0L
                for (attempt in 0 until 6) {
                    val probeBody = JSONObject().put("pwd_id", receipt.sharePublicId).put("passcode", "")
                        .toString().toByteArray(Charsets.UTF_8)
                    val reply = send("share-cancel-verify", quarkUrl("share/sharepage/token"), "POST",
                        apiHeaders, probeBody, "application/json; charset=utf-8")
                    val doc = runCatching { JSONObject(reply.text()) }.getOrNull()
                    val code = doc?.optInt("code", -1) ?: -1
                    val status = doc?.optInt("status", -1) ?: -1
                    lastCode = code.toLong()
                    if (reply.code !in 200..299 || code != 0 || status != 200) return true to lastCode
                    delay(600)
                }
                throw StageFailure("share-cancel-verify", code = lastCode)
            }

            if (!receipt.shareId.matches(Regex("[1-9][0-9]{0,23}"))) throw StageFailure("share-cancel")
            val btoken = token ?: baiduToken()
            val (cBytes, cType) = form(listOf("shareid_list" to "[${receipt.shareId}]"))
            baiduJson("share-cancel", baiduUrl("/share/cancel", btoken), "POST", cBytes, cType)
            var remaining = -1L
            for (attempt in 0 until 8) {
                val url = baiduUrl("/share/record", btoken, listOf("page" to 1, "num" to 50,
                    "desc" to 1, "order" to "time", "clienttype" to 0))
                val doc = baiduJson("share-cancel-verify", url)
                val list = doc.optJSONArray("list")
                var count = 0L
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val row = list.optJSONObject(i) ?: continue
                        val id = row.opt("shareid")?.toString() ?: row.opt("shareId")?.toString().orEmpty()
                        if (id == receipt.shareId) count++
                    }
                }
                remaining = count
                if (count == 0L) return true to 0L
                delay(600)
            }
            throw StageFailure("share-cancel-verify", code = remaining)
        }

        suspend fun deleteFolder(receipt: Receipt, token: String?): Pair<Boolean, Int> {
            if (provider != Provider.BAIDU) {
                val rootMatches = ucList("0").filter { isUcDir(it) && it.text("file_name") == receipt.dirName }
                if (rootMatches.isEmpty()) return true to 0
                if (rootMatches.size != 1 || rootMatches[0].text("fid") != receipt.folderId) throw StageFailure("delete-unique")
                val folderItems = ucList(receipt.folderId)
                val nonDir = folderItems.filter { !isUcDir(it) }
                if (folderItems.size != nonDir.size || nonDir.size > 1) throw StageFailure("delete-contents")
                for (item in nonDir) {
                    if (item.text("file_name") != receipt.fileName) throw StageFailure("delete-contents")
                    if (receipt.fileId.isNotBlank() && item.text("fid") != receipt.fileId) throw StageFailure("delete-contents")
                    if (receipt.uploadComplete && item.optLong("size") != receipt.bytes) throw StageFailure("delete-contents")
                }
                if (receipt.uploadComplete && nonDir.size != 1) throw StageFailure("delete-contents")
                val body = JSONObject().put("action_type", 2).put("filelist", JSONArray().put(receipt.folderId))
                    .put("exclude_fids", JSONArray()).toString().toByteArray(Charsets.UTF_8)
                val doc = quarkCheck("delete-folder", send("delete-folder", quarkUrl("file/delete"), "POST",
                    apiHeaders, body, "application/json; charset=utf-8"))
                val data = doc.optJSONObject("data")
                val taskId = data?.text("task_id").orEmpty()
                if (taskId.isNotEmpty() && data?.optBoolean("finish", false) != true) {
                    var done = false
                    for (i in 0 until 12) {
                        delay(400)
                        val task = quarkCheck("delete-task", send("delete-task",
                            quarkUrl("task", mapOf("task_id" to taskId, "retry_index" to i)), "GET", apiHeaders))
                            .optJSONObject("data")
                        when (task?.text("status")) {
                            "2" -> { done = true; break }
                            "3" -> throw StageFailure("delete-task", code = 3L)
                        }
                    }
                    if (!done) throw StageFailure("delete-task-timeout")
                }
                for (attempt in 0 until 8) {
                    if (ucList("0").none { it.text("file_name") == receipt.dirName }) return true to nonDir.size
                    delay(500)
                }
                throw StageFailure("delete-verify")
            }

            val btoken = token ?: baiduToken()
            val root = baiduList("/", btoken) ?: emptyList()
            val rootMatches = root.filter { isBaiduDir(it) && it.text("server_filename") == receipt.dirName }
            if (rootMatches.isEmpty()) return true to 0
            if (rootMatches.size != 1 || rootMatches[0].opt("fs_id")?.toString() != receipt.folderId)
                throw StageFailure("delete-unique")
            val inside = baiduList("/${receipt.dirName}", btoken) ?: emptyList()
            if (inside.size > 1) throw StageFailure("delete-contents")
            for (item in inside) {
                if (isBaiduDir(item) || item.text("server_filename") != receipt.fileName) throw StageFailure("delete-contents")
                if (receipt.fileId.isNotBlank() && item.opt("fs_id")?.toString() != receipt.fileId) throw StageFailure("delete-contents")
                if (receipt.uploadComplete && item.optLong("size") != receipt.bytes) throw StageFailure("delete-contents")
            }
            if (receipt.uploadComplete && inside.size != 1) throw StageFailure("delete-contents")
            val dirPath = "/${receipt.dirName}"
            val fileNameLiteral = receipt.fileName
            val paramJson = JSONObject().put("list", JSONArray().put(
                JSONObject().put("path", dirPath))).toString()

            fun parseErrno(reply: WebResult): Int {
                val txt = reply.text().trimStart()
                val doc = runCatching { JSONObject(txt) }.getOrNull()
                    ?: runCatching { org.json.JSONArray(txt).optJSONObject(0) }.getOrNull()
                    ?: return -99999
                return when {
                    doc.has("errno") -> doc.optInt("errno")
                    doc.has("error_code") -> doc.optInt("error_code")
                    else -> 0
                }
            }

            suspend fun gone(): Boolean {
                val list = baiduList(dirPath, btoken, allowMissing = true)
                val rootNow = baiduList("/", btoken) ?: emptyList()
                return list == null && rootNow.none { it.text("server_filename") == receipt.dirName }
            }

            suspend fun verifyStillOurs() {
                val rNow = (baiduList("/", btoken) ?: emptyList()).filter {
                    isBaiduDir(it) && it.text("server_filename") == receipt.dirName
                }
                if (rNow.size != 1 || rNow[0].opt("fs_id")?.toString() != receipt.folderId)
                    throw StageFailure("delete-unique")
                val inNow = baiduList(dirPath, btoken) ?: throw StageFailure("delete-contents")
                if (inNow.size > 1 || inNow.any { isBaiduDir(it) || it.text("server_filename") != receipt.fileName })
                    throw StageFailure("delete-contents")
            }

            var lastHttp = 0
            var lastCode = 0L
            var okNow = false
            var usedCandidate = 0

            // Candidate 1: official PCS method=delete (urlencoded param, PCS app_id 778750)
            val (p1b, p1t) = form(listOf("param" to paramJson))
            val r1 = send("delete-folder", urlParams("https://pcs.baidu.com/rest/2.0/pcs/file",
                "method" to "delete", "app_id" to 778750), "POST",
                apiHeaders + ("User-Agent" to "softxm;netdisk"), p1b, p1t)
            lastHttp = r1.code; lastCode = parseErrno(r1).toLong()
            if (r1.code in 200..299 && lastCode == 0L) {
                repeat(6) { if (!okNow) { if (gone()) okNow = true else delay(500) } }
                if (okNow) usedCandidate = 1
            }

            // Candidate 2: web filemanager with clienttype=0 (try file first, then empty folder)
            if (!okNow) {
                verifyStillOurs()
                val (f1b, f1t) = form(listOf("filelist" to JSONArray().put("$dirPath/$fileNameLiteral").toString(),
                    "async" to "0", "bdstoken" to btoken))
                val rf1 = send("delete-file", baiduUrl("/api/filemanager", btoken,
                    listOf("opera" to "delete", "async" to 0, "clienttype" to 0)), "POST", apiHeaders, f1b, f1t)
                lastHttp = rf1.code; lastCode = parseErrno(rf1).toLong()
                if (rf1.code in 200..299 && lastCode == 0L) delay(800)
                val (f2b, f2t) = form(listOf("filelist" to JSONArray().put(dirPath).toString(),
                    "async" to "0", "bdstoken" to btoken))
                val rf2 = send("delete-folder", baiduUrl("/api/filemanager", btoken,
                    listOf("opera" to "delete", "async" to 0, "clienttype" to 0)), "POST", apiHeaders, f2b, f2t)
                lastHttp = rf2.code; lastCode = parseErrno(rf2).toLong()
                if (rf2.code in 200..299 && lastCode == 0L) {
                    repeat(6) { if (!okNow) { if (gone()) okNow = true else delay(500) } }
                }
                if (okNow) usedCandidate = 2
            }

            if (!okNow) throw StageFailure("delete-folder", lastHttp, lastCode)
            note("service=BAIDU stage=delete-channel candidate=$usedCandidate ok=true")
            for (attempt in 0 until 8) {
                val goneList = baiduList("/${receipt.dirName}", btoken, allowMissing = true)
                val stillRoot = baiduList("/", btoken)?.any { it.text("server_filename") == receipt.dirName } ?: false
                if (goneList == null && !stillRoot) return true to inside.size
                delay(500)
            }
            throw StageFailure("delete-verify")
        }
    }

    private fun selectedLogin(): LoginSite {
        val login = LoginSite.entries.singleOrNull { it.name == args.getString("service") && it.provider != null }
            ?: throw StageFailure("service-arg")
        check(login in setOf(LoginSite.QUARK, LoginSite.UC, LoginSite.BAIDU)) { throw StageFailure("service-arg") }
        return login
    }

    @Test fun provision() {
        assumeTrue(args.getString("verifyUploadFixture") == "1")
        var stage = "setup"
        var login: LoginSite? = null
        try {
            check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
            login = selectedLogin()
            val provider = requireNotNull(login.provider)
            runBlocking {
                withTimeout(150_000L) {
                    stage = "source"
                    val sourceFile = File(app.cacheDir, "qa-upload-src.mp4")
                    check(sourceFile.isFile && !Files.isSymbolicLink(sourceFile.toPath()))
                    val bytes = sourceFile.readBytes()
                    val digest = sha256Hex(bytes)
                    val expectedSha = args.getString("sourceSha256").orEmpty()
                    check(bytes.size in 1024..8_000_000 && expectedSha.matches(Regex("[0-9a-f]{64}")) && digest == expectedSha) {
                        throw StageFailure("source-sha")
                    }
                    val localSample = sampleFile(login)
                    check(!localSample.exists() && !receiptFile(login).exists()) { throw StageFailure("already-provisioned") }
                    stage = "account"
                    val original = CinemaData.localVault(app)
                    check(!original.flag("private"))
                    val revision = original.siteAccountRevision.value
                    val account = CloudCredentials.preferred(original, provider) ?: throw StageFailure("account")
                    check(account.secret.isNotBlank() && !account.secret.any(Char::isISOControl)) { throw StageFailure("account") }
                    val live = {
                        !original.flag("private") && original.siteAccountRevision.value == revision &&
                            CloudCredentials.preferred(original, provider)?.secret == account.secret
                    }
                    val session = Session(login, account, live)
                    val random = SecureRandom()
                    val suffix = ByteArray(6).also(random::nextBytes)
                        .joinToString("") { "%02x".format(Locale.ROOT, it) }
                    val dirName = "Liuguang-QA-$suffix"
                    val fileName = "qa-upload-src.mp4"
                    stage = "mkdir"
                    val (folderId, token) = session.makeFolder(dirName, bytes.size.toLong())
                    var receipt = Receipt(login.name, dirName, folderId, fileName, "", bytes.size.toLong(),
                        "", "", false, false)
                    saveReceipt(login, receipt)
                    report("service=${login.name} stage=mkdir ok=true unique=true")

                    stage = "upload"
                    val fileId = if (provider != Provider.BAIDU) {
                        session.uploadQuark(folderId, fileName, bytes) { preFid ->
                            receipt = receipt.copy(fileId = preFid)
                            saveReceipt(login, receipt)
                        }
                    } else {
                        session.uploadBaidu(folderId, dirName, token, fileName, bytes)
                    }
                    receipt = receipt.copy(fileId = fileId, uploadComplete = true)
                    saveReceipt(login, receipt)
                    report("service=${login.name} stage=upload ok=true bytes=${bytes.size}")

                    stage = "share-create"
                    val (shareId, publicId) = session.createShare(fileId, fileName, token)
                    receipt = receipt.copy(shareId = shareId, sharePublicId = publicId, shareCreated = true)
                    saveReceipt(login, receipt)
                    if (login == LoginSite.BAIDU)
                        report("service=${login.name} stage=share-create ok=true days=1 sampleNoCode=true")
                    else
                        report("service=${login.name} stage=share-create ok=true days=1 noPassword=true")

                    stage = "sample-write"
                    val firstMatches = if (login == LoginSite.BAIDU) publicId.matches(Regex("1[a-zA-Z0-9_-]{22}"))
                        else publicId.matches(Regex("[a-zA-Z0-9_-]{1,24}"))
                    val secondMatches = if (login == LoginSite.BAIDU) fileId.matches(Regex("[1-9][0-9]{0,23}"))
                        else fileId.matches(Regex("[a-zA-Z0-9_-]{1,160}"))
                    check(firstMatches && secondMatches) { throw StageFailure("sample-format") }
                    val content = "$publicId\n$fileId"
                    check(content.toByteArray(Charsets.UTF_8).size in 3..192) { throw StageFailure("sample-format") }
                    val row = JSONObject().put("provider", login.name.lowercase())
                    if (login == LoginSite.BAIDU) row.put("surl", publicId).put("fs_id", fileId)
                    else row.put("pwd_id", publicId).put("fid", fileId)
                    val episode = CloudEpisode.parse(row.toString(), provider)
                    check(episode != null && episode.link.code.isEmpty() && episode.fileId == fileId) {
                        throw StageFailure("sample-parse")
                    }
                    writeLocal(localSample, content, "sample-write")
                    report("service=${login.name} stage=receipt ok=true sample=true receipt=true")
                }
            }
        } catch (e: StageFailure) {
            throw AssertionError("QA upload fixture provision failed service=${login?.name ?: "none"} stage=${e.stage} http=${e.http} code=${e.code} reason=${e.reason}")
        } catch (_: Exception) {
            throw AssertionError("QA upload fixture provision error service=${login?.name ?: "none"} stage=$stage")
        }
    }

    private fun Receipt.copy(fileId: String = this.fileId, uploadComplete: Boolean = this.uploadComplete,
                             shareId: String = this.shareId, sharePublicId: String = this.sharePublicId,
                             shareCreated: Boolean = this.shareCreated): Receipt =
        Receipt(service, dirName, folderId, fileName, fileId, bytes, shareId, sharePublicId, uploadComplete, shareCreated)

    @Test fun cleanup() {
        assumeTrue(args.getString("verifyUploadFixture") == "1")
        var stage = "setup"
        var login: LoginSite? = null
        try {
            check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
            login = selectedLogin()
            val provider = requireNotNull(login.provider)
            runBlocking {
                withTimeout(150_000L) {
                    val rFile = receiptFile(login)
                    if (!rFile.exists()) {
                        val orphanSample = sampleFile(login)
                        if (orphanSample.exists()) {
                            if (Files.isSymbolicLink(orphanSample.toPath())) throw StageFailure("sample-local")
                            check(orphanSample.delete())
                        }
                        report("service=${login.name} stage=cleanup receiptPresent=false remote=none")
                        return@withTimeout
                    }
                    stage = "receipt-read"
                    if (!rFile.isFile || Files.isSymbolicLink(rFile.toPath())) throw StageFailure("receipt-read")
                    val receipt = Receipt.parse(rFile.readText(Charsets.UTF_8))
                    if (receipt.service != login.name) throw StageFailure("receipt-service")
                    stage = "account"
                    val original = CinemaData.localVault(app)
                    check(!original.flag("private"))
                    val revision = original.siteAccountRevision.value
                    val account = CloudCredentials.preferred(original, provider) ?: throw StageFailure("account")
                    check(account.secret.isNotBlank()) { throw StageFailure("account") }
                    val live = {
                        !original.flag("private") && original.siteAccountRevision.value == revision &&
                            CloudCredentials.preferred(original, provider)?.secret == account.secret
                    }
                    val session = Session(login, account, live)
                    stage = "share-cancel"
                    val token = if (provider == Provider.BAIDU) session.baiduToken() else null
                    val (cancelled, cancelCode) = session.cancelShare(receipt, token)
                    report("service=${login.name} stage=share-cancel ok=true cancelled=${if (receipt.shareCreated) cancelled else false} confirmCode=$cancelCode")
                    stage = "delete-folder"
                    val (deleted, itemsVerified) = session.deleteFolder(receipt, token)
                    report("service=${login.name} stage=delete-folder ok=true deleted=$deleted itemsVerified=$itemsVerified")
                    stage = "local-cleanup"
                    val localSample = sampleFile(login)
                    if (localSample.exists()) {
                        if (!localSample.isFile || Files.isSymbolicLink(localSample.toPath())) throw StageFailure("local-cleanup")
                        check(localSample.delete())
                    }
                    check(rFile.delete() && !rFile.exists())
                    report("service=${login.name} stage=receipt-delete ok=true receiptDeleted=true localSampleDeleted=true")
                }
            }
        } catch (e: StageFailure) {
            throw AssertionError("QA upload fixture cleanup failed service=${login?.name ?: "none"} stage=${e.stage} http=${e.http} code=${e.code} reason=${e.reason}")
        } catch (_: Exception) {
            throw AssertionError("QA upload fixture cleanup error service=${login?.name ?: "none"} stage=$stage")
        }
    }
}
