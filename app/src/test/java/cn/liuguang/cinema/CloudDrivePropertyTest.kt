package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.testutil.PropertyTest
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudDrivePropertyTest {
    @Test fun baiduHttpDlinkIsUpgradedToHttpsAndAccepted() {
        val fileId = PropertyTest.Gens.long(1L, 999_999_999_999L).map { it.toString() }
        val host = PropertyTest.Gens.oneOf("d.pcs.baidu.com", "qdall01.baidupcs.com", "bjbgp01.baidupcs.com")
        PropertyTest.forAll(fileId, host, label = "baidu-dlink-https-upgrade") { fsId, cdn ->
            val doc = JSONObject()
                .put("errno", 0)
                .put("list", JSONArray().put(JSONObject().put("fs_id", fsId).put("dlink", "http://$cdn/file/video.mp4")))
            val rows = DrivePlayerReply.rows(Provider.BAIDU, fsId, doc, "/api/filemetas")
            assertEquals(1, rows.size)
            assertTrue(rows[0].url.startsWith("https://$cdn/"))
            val wire = JSONObject().put("errno", 0)
                .put("info", JSONArray().put(JSONObject().put("fs_id", fsId).put("dlink", "http://$cdn/file/video.mp4")))
            assertEquals(rows.map { it.url }, DrivePlayerReply.rows(Provider.BAIDU, fsId, wire, "/api/filemetas").map { it.url })
        }
    }

    @Test fun drivePlayerReplySortsQuarkRenditionsHighestFirst() {
        val qualities = listOf("low", "normal", "high", "super", "2k", "4k")
        val rank = mapOf("4k" to 0, "2k" to 1, "super" to 2, "high" to 3, "normal" to 4, "low" to 5)
        val genList = PropertyTest.Gens.int(1, 6).map { count ->
            qualities.shuffled().take(count)
        }
        PropertyTest.forAll(genList, trials = 120, label = "quark-rendition-order") { chosen ->
            val videos = JSONArray()
            chosen.forEachIndexed { i, q ->
                videos.put(JSONObject()
                    .put("resolution", q)
                    .put("video_info", JSONObject().put("url", "https://dl-pc.quark.cn/media/$i.mp4")))
            }
            val doc = JSONObject()
                .put("code", 0)
                .put("status", 200)
                .put("data", JSONObject().put("fid", "fid123").put("status", "1").put("video_list", videos))
            val rows = DrivePlayerReply.rows(Provider.QUARK, "fid123", doc, "/1/clouddrive/file/v2/play")
            val ranks = rows.map { rank[it.name.lowercase()] ?: 9 }
            assertEquals(ranks.sorted(), ranks)
        }
    }

    @Test fun allowDriveCookieEnforcesHttpsPublicAndProviderDomains() {
        val host = PropertyTest.Gens.oneOf(
            "https://dl.uc.cn/a.mp4",
            "https://cdn.ucweb.com/a.mp4",
            "https://dl.quark.cn/a.mp4",
            "https://d.pcs.baidu.com/a.mp4",
            "http://dl.uc.cn/a.mp4",
            "https://evil.example.org/a.mp4",
            "https://uc.cn:8443/a.mp4",
            "https://user:pass@dl.uc.cn/a.mp4"
        )
        PropertyTest.forAll(host, label = "allow-drive-cookie-domains") { url ->
            val ucOk = Servers.allowDriveCookie(Provider.UC, url)
            val expectedUc = url == "https://dl.uc.cn/a.mp4" || url == "https://cdn.ucweb.com/a.mp4"
            assertEquals("UC check for $url", expectedUc, ucOk)
        }
    }

    @Test fun loginHttpDeduplicatesCookiesBySpecificity() {
        val http = LoginHttp(LoginSite.BAIDU) { _ ->
            false to WebResult(
                code = 200,
                url = "https://pan.baidu.com/",
                headers = Headers.Builder()
                    .add("Set-Cookie", "STOKEN=old_wildcard; Domain=.baidu.com; Path=/; Secure")
                    .add("Set-Cookie", "STOKEN=specific_disk; Domain=pan.baidu.com; Path=/disk; Secure")
                    .build(),
                bytes = ByteArray(0)
            )
        }
        val header = kotlinx.coroutines.runBlocking {
            http.load("https://pan.baidu.com/disk/main")
            http.header("https://pan.baidu.com/disk/main")
        }
        val stokenCount = header.split(';').count { it.trim().startsWith("STOKEN=") }
        assertEquals(1, stokenCount)
        assertTrue(header.contains("STOKEN=specific_disk"))
    }
}
