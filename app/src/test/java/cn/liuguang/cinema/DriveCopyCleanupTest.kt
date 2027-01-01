package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DriveCopyCleanupTest {
    private class FakeHttp(val handler: (String, Map<String, String>, RequestBody?) -> WebResult) : ShareTransport {
        val calls = ArrayList<Triple<String, Map<String, String>, String?>>()
        override suspend fun request(url: String, headers: Map<String, String>, body: RequestBody?): WebResult {
            val buffer = Buffer()
            body?.writeTo(buffer)
            calls.add(Triple(url, headers, if (body == null) null else buffer.readUtf8()))
            return handler(url, headers, body)
        }
    }

    private class MemoryLedger(initial: Map<String, String>) : CopyReceiptLedger {
        val rows = initial.toMutableMap()
        override fun fileIds(): Set<String> = rows.values.filter { it != "0" && it.matches(Regex("[a-zA-Z0-9_-]{1,160}")) }.toSet()
        override fun forgetFile(personalId: String): Int {
            val keys = rows.filterValues { it == personalId }.keys.toList()
            keys.forEach { rows.remove(it) }
            return keys.size
        }
    }

    private fun reply(url: String, json: String, code: Int = 200) =
        WebResult(json.toByteArray(Charsets.UTF_8), Headers.Builder().build(), url, code)

    private fun readBody(body: RequestBody?): String? {
        if (body == null) return null
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun bodyText(body: RequestBody?) = readBody(body).orEmpty()

    private fun formMap(body: RequestBody?): Map<String, String> {
        if (body !is FormBody) return emptyMap()
        return (0 until body.size).associate { body.name(it) to body.value(it) }
    }

    @Test fun pureDriveCopyMappingSelectsOnlyMatchingPersonalIds() {
        val rows = JSONObject().put("k1", "fidA").put("k2", "fidA").put("k3", "fidB")
            .put("zero", "0").put("bad", "../escape").put("num", 123)
        assertEquals(setOf("fidA", "fidB"), DriveCopies.recordedIds(rows))
        assertEquals(setOf("k1", "k2"), DriveCopies.keysFor(rows, "fidA").toSet())
        assertTrue(DriveCopies.keysFor(rows, "0").isEmpty())
        assertTrue(DriveCopies.keysFor(rows, "").isEmpty())
    }

    @Test fun quarkAndUcDeleteOnlyVerifiedPersonalFolderFileThenCleanMatchingReceipts() = runBlocking {
        for ((type, host, pr) in listOf(Triple(Provider.QUARK, "drive-pc.quark.cn", "ucpro"),
            Triple(Provider.UC, "pc-api.uc.cn", "UCBrowser"))) {
            val account = Account(type, "我的", secret = "cookie=personal", id = "acct-${type.name}")
            val ledger = MemoryLedger(mapOf("receiptA" to "fid1", "receiptB" to "fid1", "keepOther" to "fidOther"))
            var taskPolls = 0
            val http = FakeHttp { raw, headers, body ->
                val url = raw.toHttpUrl()
                assertEquals(host, url.host)
                assertTrue(url.isHttps)
                assertEquals(pr, url.queryParameter("pr"))
                assertEquals(account.secret, headers["Cookie"])
                val path = url.encodedPath
                when {
                    path.endsWith("/file/sort") -> {
                        val parent = url.queryParameter("pdir_fid")
                        if (parent == "0") reply(raw, """{"code":0,"status":200,"data":{"list":[
                            {"fid":"dirRoot","file_name":"流光影院","dir":true},
                            {"fid":"otherDir","file_name":"普通文件夹","dir":true}
                        ]}}""")
                        else {
                            assertEquals("dirRoot", parent)
                            reply(raw, """{"code":0,"status":200,"data":{"list":[
                                {"fid":"fid1","file_name":"第一集.mkv","dir":false,"size":100},
                                {"fid":"fid2","file_name":"第二集.mp4","dir":false,"size":200},
                                {"fid":"subDir","file_name":"子目录","dir":true}
                            ]}}""")
                        }
                    }
                    path.endsWith("/file/delete") -> {
                        val posted = JSONObject(bodyText(body))
                        assertEquals(2, posted.getInt("action_type"))
                        assertEquals(listOf("fid1"), posted.getJSONArray("filelist").strings())
                        assertEquals(0, posted.getJSONArray("exclude_fids").length())
                        assertFalse(posted.has("pwd_id") || posted.has("stoken"))
                        reply(raw, """{"code":0,"status":200,"data":{"task_id":"task-9"}}""")
                    }
                    path.endsWith("/clouddrive/task") -> {
                        taskPolls++
                        reply(raw, if (taskPolls == 1) """{"code":0,"status":200,"data":{"status":1}}"""
                        else """{"code":0,"status":200,"data":{"status":2}}""")
                    }
                    path.endsWith("/file/info") -> {
                        assertEquals("fid1", url.queryParameter("fids"))
                        reply(raw, """{"status":404,"code":21001,"message":"not found"}""", code = 404)
                    }
                    else -> throw AssertionError("Unexpected endpoint $raw")
                }
            }
            val cleaner = DriveCopyCleaner(account, ledger, http = http, pause = { _ -> })
            val listed = cleaner.list()
            assertEquals(listOf("fid1", "fid2"), listed.map { it.file.id }.sorted())
            assertTrue(listed.first { it.file.id == "fid1" }.recorded)
            assertFalse(listed.first { it.file.id == "fid2" }.recorded)
            assertFalse(listed.any { it.file.id == "otherDir" || it.file.id == "subDir" })
            assertTrue(http.calls.none { it.first.contains("/share/") })

            val removed = cleaner.delete(listed.first { it.file.id == "fid1" })
            assertEquals(2, removed)
            assertEquals(mapOf("keepOther" to "fidOther"), ledger.rows)
            assertTrue(taskPolls >= 2)
            val deletes = http.calls.filter { it.first.contains("/file/delete") }
            assertEquals(1, deletes.size)
        }
    }

    @Test fun quarkKeepsReceiptOnFailureTimeoutOrStillPresentFile() = runBlocking {
        for (mode in listOf("refuse", "taskFail", "taskPending", "stillThere")) {
            val account = Account(Provider.QUARK, "夸克", secret = "kps=x")
            val ledger = MemoryLedger(mapOf("receipt" to "fidKeep"))
            val http = FakeHttp { raw, _, body ->
                when {
                    raw.contains("/file/sort") -> {
                        val pdir = raw.toHttpUrl().queryParameter("pdir_fid")
                        if (pdir == "0") reply(raw, """{"code":0,"data":{"list":[{"fid":"folder1","file_name":"流光影院","dir":true}]}}""")
                        else reply(raw, """{"code":0,"data":{"list":[{"fid":"fidKeep","file_name":"keep.mkv","dir":false,"size":10}]}}""")
                    }
                    raw.contains("/file/delete") -> {
                        assertTrue(bodyText(body).contains("fidKeep"))
                        when (mode) {
                            "refuse" -> reply(raw, """{"code":40301,"status":403,"data":null}""", code = 403)
                            else -> reply(raw, """{"code":0,"data":{"task_id":"t1"}}""")
                        }
                    }
                    raw.contains("/task?") -> reply(raw, when (mode) {
                        "taskFail" -> """{"code":0,"data":{"status":3}}"""
                        "stillThere" -> """{"code":0,"data":{"status":2}}"""
                        else -> """{"code":0,"data":{"status":1}}"""
                    })
                    raw.contains("/file/info") -> reply(raw, """{"code":0,"data":{"fid":"fidKeep"}}""")
                    else -> throw AssertionError(raw)
                }
            }
            val cleaner = DriveCopyCleaner(account, ledger, http = http, pause = { _ -> })
            val target = cleaner.list().single()
            val failure = runCatching { cleaner.delete(target) }.exceptionOrNull()
            assertTrue("Expected failure for $mode", failure is UserProblem)
            assertEquals(mapOf("receipt" to "fidKeep"), ledger.rows)
        }
    }

    @Test fun baiduDeletesByFreshPersonalPathWithBdstokenAndChecksItemResult() = runBlocking {
        for (success in listOf(true, false)) {
            val account = Account(Provider.BAIDU, "百度", secret = "BDUSS=fake", id = "b1")
            val ledger = MemoryLedger(mapOf("r1" to "12345", "r2" to "67890"))
            val http = FakeHttp { raw, headers, body ->
                val url = raw.toHttpUrl()
                assertEquals("pan.baidu.com", url.host)
                assertEquals(account.secret, headers["Cookie"])
                when (url.encodedPath) {
                    "/api/list" -> {
                        assertEquals("/流光影院", url.queryParameter("dir"))
                        assertNull(url.queryParameter("key"))
                        reply(raw, """{"errno":0,"list":[{"fs_id":"12345","server_filename":"百度视频.mkv","isdir":0,"size":512,"path":"/流光影院/百度视频.mkv"}]}""")
                    }
                    "/api/gettemplatevariable" -> {
                        assertTrue(url.queryParameter("fields")!!.contains("bdstoken"))
                        reply(raw, """{"errno":0,"result":{"bdstoken":"tok_abc-1"}}""")
                    }
                    "/api/filemanager" -> {
                        assertEquals("delete", url.queryParameter("opera"))
                        assertEquals("0", url.queryParameter("async"))
                        assertEquals("tok_abc-1", url.queryParameter("bdstoken"))
                        val fields = formMap(body)
                        assertEquals(listOf("/流光影院/百度视频.mkv"), JSONArray(fields["filelist"]).strings())
                        assertEquals("0", fields["async"])
                        reply(raw, if (success)
                            """{"errno":0,"info":[{"errno":0,"path":"/流光影院/百度视频.mkv"}]}"""
                        else """{"errno":0,"info":[{"errno":-9,"path":"/流光影院/百度视频.mkv"}]}""")
                    }
                    else -> throw AssertionError(raw)
                }
            }
            val cleaner = DriveCopyCleaner(account, ledger, http = http)
            val item = cleaner.list().single()
            if (success) {
                assertEquals(1, cleaner.delete(item))
                assertEquals(mapOf("r2" to "67890"), ledger.rows)
            } else {
                assertTrue(runCatching { cleaner.delete(item) }.exceptionOrNull() is UserProblem)
                assertEquals(2, ledger.rows.size)
            }
        }
    }

    @Test fun baiduRejectsUnexpectedDirectoryPathWithoutCallingDeleteEndpoint() = runBlocking {
        val account = Account(Provider.BAIDU, "百度", secret = "BDUSS=fake")
        val ledger = MemoryLedger(mapOf("r1" to "12345"))
        val http = FakeHttp { raw, _, _ ->
            reply(raw, """{"errno":0,"list":[{"fs_id":"12345","server_filename":"x.mkv","isdir":0,"size":1,"path":"/其他目录/x.mkv"}]}""")
        }
        val cleaner = DriveCopyCleaner(account, ledger, http = http)
        assertTrue(runCatching { cleaner.list() }.exceptionOrNull() is UserProblem)
        val item = ManagedDriveCopy(RemoteFile("12345", "x.mkv", path = "/流光影院/x.mkv"), "12345")
        assertTrue(runCatching { cleaner.delete(item) }.exceptionOrNull() is UserProblem)
        assertTrue(http.calls.none { it.first.contains("filemanager") })
        assertEquals(1, ledger.rows.size)
    }

    @Test fun aliTrashUsesOfficialEndpointAndAccountDriveSpaceForBothTokenKinds() = runBlocking {
        for (web in listOf(true, false)) {
            val spaces = AliDriveSet(primary = "driveA", resource = "driveB")
            val account = Account(Provider.ALI, "阿里", secret = "aliyun-token", userId = "driveA",
                refreshToken = if (web) "refresh" else "", aliSpaces = spaces)
            val ledger = MemoryLedger(mapOf("aliReceipt" to "fileB"))
            val expectedTrashHost = if (web) "api.alipan.com" else "openapi.alipan.com"
            val expectedTrashPath = if (web) "/v2/recyclebin/trash" else "/adrive/v1.0/openFile/recyclebin/trash"
            var mismatchResponse = false
            var asyncTask = false
            val http = FakeHttp { raw, headers, body ->
                val url = raw.toHttpUrl()
                assertTrue(url.host == "api.alipan.com" || url.host == "openapi.alipan.com")
                assertEquals("Bearer aliyun-token", headers["Authorization"])
                assertFalse(raw.contains("/share"))
                if (url.encodedPath == expectedTrashPath) {
                    assertEquals(expectedTrashHost, url.host)
                    val posted = JSONObject(bodyText(body))
                    assertEquals("driveB", posted.getString("drive_id"))
                    assertEquals("fileB", posted.getString("file_id"))
                    reply(raw, when {
                        mismatchResponse -> """{"drive_id":"driveB","file_id":"anotherFile","async_task_id":""}"""
                        asyncTask -> """{"drive_id":"driveB","file_id":"fileB","async_task_id":"async-1"}"""
                        else -> """{"drive_id":"driveB","file_id":"fileB","async_task_id":""}"""
                    })
                } else {
                    assertEquals(if (web) "/adrive/v3/file/list" else "/adrive/v1.0/openFile/list", url.encodedPath)
                    val posted = JSONObject(bodyText(body))
                    val drive = posted.getString("drive_id")
                    val parent = posted.getString("parent_file_id")
                    val items = JSONArray()
                    when {
                        drive == "driveA" -> Unit
                        drive == "driveB" && parent == "root" -> items.put(JSONObject()
                            .put("file_id", "folderB").put("name", "流光影院").put("type", "folder").put("drive_id", "driveB"))
                        drive == "driveB" && parent == "folderB" -> items.put(JSONObject()
                            .put("file_id", "fileB").put("name", "阿里视频.mp4").put("type", "file").put("size", 900)
                            .put("drive_id", "driveB").put("parent_file_id", "folderB"))
                        else -> throw AssertionError("Unexpected ali folder $drive $parent")
                    }
                    reply(raw, JSONObject().put("items", items).put("next_marker", "").toString())
                }
            }
            val cleaner = DriveCopyCleaner(account, ledger, http = http)
            val listed = cleaner.list()
            val item = listed.single()
            assertEquals("fileB", item.fileId)
            assertEquals("driveB", item.driveId)
            assertTrue(item.recorded)

            mismatchResponse = true
            assertTrue(runCatching { cleaner.delete(item) }.exceptionOrNull() is UserProblem)
            assertEquals(1, ledger.rows.size)
            mismatchResponse = false
            asyncTask = true
            assertTrue(runCatching { cleaner.delete(item) }.exceptionOrNull() is UserProblem)
            assertEquals(1, ledger.rows.size)
            asyncTask = false

            val wrongSpace = item.copy(driveId = "teamSpaceNotOwned")
            assertTrue(runCatching { cleaner.delete(wrongSpace) }.exceptionOrNull() is UserProblem)
            assertEquals(1, ledger.rows.size)

            assertEquals(1, cleaner.delete(item))
            assertTrue(ledger.rows.isEmpty())
        }
    }

    @Test fun playingFileIsProtectedAndNeverSentToRemoteDelete() = runBlocking {
        val account = Account(Provider.QUARK, "夸克", secret = "cookie=1", id = "acctPlay")
        val target = ManagedDriveCopy(RemoteFile("fidPlaying", "playing.mkv", size = 10), "fidPlaying")
        val play = Playback(singleFilm("playing.mkv", "https://cdn.example/video", account.source, id = "fidPlaying"))
        assertTrue(isDriveFilePlaying(play, account, target))
        assertFalse(isDriveFilePlaying(play.copy(cacheId = "local-cache"), account, target))
        assertFalse(isDriveFilePlaying(play.copy(live = true), account, target))
        assertFalse(isDriveFilePlaying(play, account.copy(id = "different-account"), target))

        val ledger = MemoryLedger(mapOf("r" to "fidPlaying"))
        val http = FakeHttp { raw, _, _ ->
            when {
                raw.contains("/file/sort") -> {
                    val parent = raw.toHttpUrl().queryParameter("pdir_fid")
                    if (parent == "0") reply(raw, """{"code":0,"data":{"list":[{"fid":"pf","file_name":"流光影院","dir":true}]}}""")
                    else reply(raw, """{"code":0,"data":{"list":[{"fid":"fidPlaying","file_name":"playing.mkv","dir":false,"size":10}]}}""")
                }
                else -> throw AssertionError("Delete must not be called for playing file: $raw")
            }
        }
        val cleaner = DriveCopyCleaner(account, ledger, http = http, isPlaying = { true })
        val listed = cleaner.list().single()
        assertTrue(listed.playing)
        val failure = runCatching { cleaner.delete(listed) }.exceptionOrNull()
        assertTrue(failure is UserProblem && failure.message.orEmpty().contains("正在播放"))
        assertEquals(1, ledger.rows.size)
        assertTrue(http.calls.none { it.first.contains("delete") })
    }

    @Test fun changedSessionAndUnknownItemNeverDeleteOrClearRecords() = runBlocking {
        val account = Account(Provider.QUARK, "夸克", secret = "cookie=1")
        val ledger = MemoryLedger(mapOf("r" to "fid1"))
        var sessionOk = false
        val http = FakeHttp { _, _, _ -> throw AssertionError("No HTTP should run when session invalid") }
        val cleaner = DriveCopyCleaner(account, ledger, http = http, current = { sessionOk })
        assertTrue(runCatching { cleaner.list() }.exceptionOrNull() is UserProblem)
        assertTrue(runCatching { cleaner.delete(ManagedDriveCopy(RemoteFile("fid1", "a.mkv"), "fid1")) }.exceptionOrNull() is UserProblem)
        assertTrue(http.calls.isEmpty())

        // Session flips after the remote delete request was submitted: treat outcome as unconfirmed.
        sessionOk = true
        val sessionHttp = FakeHttp { raw, _, _ ->
            if (raw.contains("/file/sort")) reply(raw, if (raw.toHttpUrl().queryParameter("pdir_fid") == "0")
                """{"code":0,"data":{"list":[{"fid":"f0","file_name":"流光影院","dir":true}]}}"""
            else """{"code":0,"data":{"list":[{"fid":"fid1","file_name":"a.mkv","dir":false,"size":5}]}}""")
            else if (raw.contains("/file/delete")) {
                sessionOk = false
                reply(raw, """{"code":0,"data":{"finish":true}}""")
            } else throw AssertionError(raw)
        }
        val racy = DriveCopyCleaner(account, ledger, http = sessionHttp, current = { sessionOk })
        val item = ManagedDriveCopy(RemoteFile("fid1", "a.mkv", size = 5), "fid1")
        assertTrue(runCatching { racy.delete(item) }.exceptionOrNull() is UserProblem)
        assertEquals(1, ledger.rows.size)
    }

    private fun JSONArray.strings() = (0 until length()).map { getString(it) }
}
