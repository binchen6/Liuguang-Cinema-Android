package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryHome
import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.catalog.DirectoryRuntime
import cn.liuguang.cinema.catalog.XbpqEngine
import cn.liuguang.cinema.data.CatalogCodec
import cn.liuguang.cinema.data.CloudShare
import cn.liuguang.cinema.data.LocalHttpRequest
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Provider
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.player.CloudRangeProxy
import cn.liuguang.cinema.player.LoadedCaptions
import cn.liuguang.cinema.player.TimedText
import com.alibaba.fastjson.JSON
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.net.ProtocolException
import java.util.Locale

class Release330RegressionTest {
    @Test fun nativeModeOptionalFileMissingIsNotStorageFault() {
        val missingOptional = FileNotFoundException("/data/user/0/pkg/files/spider-work/token.txt: open failed: ENOENT (No such file or directory)")
        assertNull(DirectoryRuntime.classifyStorageFault(listOf(missingOptional), isolated = false))

        val realPermission = FileNotFoundException("/data/user/0/pkg/files/spider-work/a.txt (Permission denied)")
        assertEquals(DirectoryFault.STORAGE, DirectoryRuntime.classifyStorageFault(listOf(realPermission), isolated = false))

        val isolatedStorage = FileNotFoundException("/data/user/0/pkg/files/spider-work/a.txt (No such file or directory)")
        assertEquals(DirectoryFault.STORAGE, DirectoryRuntime.classifyStorageFault(listOf(isolatedStorage), isolated = true))
    }

    @Test fun fastjsonShimHandlesBomJsonpAndComments() {
        val jsonp = "\uFEFFcb_123({\"class\":[{\"type_id\":\"1\",\"type_name\":\"电影\"}],/*note*/\"list\":[]});"
        val obj = JSON.parseObject(jsonp)
        assertNotNull(obj)
        assertEquals(1, obj.getJSONArray("class").size)
        assertEquals("电影", obj.getJSONArray("class").getJSONObject(0).getString("type_name"))
    }

    @Test fun directoryHomeHandlesJsonpHtmlAndFallback() {
        val merged = DirectoryHome.merge("callback({\"class\":[{\"type_id\":\"1\",\"type_name\":\"剧集\"}]});") { "" }
        val doc = JSONObject(merged)
        assertEquals(1, doc.getJSONArray("class").length())

        val fallback = DirectoryHome.merge("<html><body>502 Bad Gateway</body></html>") { "{\"list\":[{\"vod_id\":\"1\",\"vod_name\":\"回退片\"}]}" }
        assertEquals("回退片", JSONObject(fallback).getJSONArray("list").getJSONObject(0).getString("vod_name"))
    }

    @Test fun catalogCodecRejectsHtmlPageWithFriendlyMessage() {
        val ex = runCatching {
            CatalogCodec.parse("<!doctype html><html><body>Just a moment...</body></html>", "site1", 1, "https://example.invalid")
        }.exceptionOrNull()
        assertTrue("Expected UserProblem for HTML response, got $ex", ex is UserProblem)
        assertFalse(ex!!.message.orEmpty().contains("JSONException"))
    }

    @Test fun nativeCredentialsFilterOutProvidersRemovesOnlyBlockedProvider() {
        val raw = JSONObject()
            .put("files", JSONObject()
                .put("files/quark_cookie.txt", "__puus=secret")
                .put("files/ali_token.txt", "refresh=abc")
                .put("files/uc_token", "uc=1")
                .put("files/misc.txt", "keep"))
            .put("prefs", JSONObject()
                .put("catvod", JSONObject()
                    .put("quark_cookie", "__puus=secret")
                    .put("bili_cookie", "SESSDATA=ok")
                    .put("theme", "dark")))
            .toString()
        val filtered = JSONObject(DirectoryNativeCredentials.filterOutProviders(raw, setOf(LoginSite.QUARK, LoginSite.ALI)))
        val files = filtered.getJSONObject("files")
        assertFalse(files.has("files/quark_cookie.txt"))
        assertFalse(files.has("files/ali_token.txt"))
        assertTrue(files.has("files/uc_token"))
        assertTrue(files.has("files/misc.txt"))
        val prefs = filtered.getJSONObject("prefs").getJSONObject("catvod")
        assertFalse(prefs.has("quark_cookie"))
        assertTrue(prefs.has("bili_cookie"))
        assertEquals("dark", prefs.getString("theme"))
    }

    @Test fun baidu22CharSurlStartingWithOneIsNormalizedTo23Chars() {
        val share = CloudShare.parse("https://pan.baidu.com/share/init?surl=1AbCdEfGhIjKlMnOpQrStU&pwd=abcd")
        assertNotNull(share)
        assertEquals(Provider.BAIDU, share!!.provider)
        assertEquals("11AbCdEfGhIjKlMnOpQrStU", share.id)
        assertEquals("abcd", share.code)

        val already23 = CloudShare.parse("https://pan.baidu.com/share/init?surl=1AbCdEfGhIjKlMnOpQrStUV")
        assertEquals("1AbCdEfGhIjKlMnOpQrStUV", already23!!.id)
    }

    @Test fun loadedCaptionsNextBoundaryMsTracksExactCueEdges() {
        val cues = listOf(
            TimedText.Cue(1000L, 3000L, "第一句", 0xFFFFFF),
            TimedText.Cue(5000L, 8000L, "第二句", 0xFFFFFF)
        )
        val loaded = LoadedCaptions("k", "title", cues)
        assertEquals(1000L, loaded.nextBoundaryMs(0L))
        assertEquals(3000L, loaded.nextBoundaryMs(1500L))
        assertEquals(5000L, loaded.nextBoundaryMs(3000L))
        assertEquals(8000L, loaded.nextBoundaryMs(6000L))
        assertNull(loaded.nextBoundaryMs(8000L))
    }

    @Test fun xbpqSubstituteIsSinglePassAndImmuneToQueryTokens() {
        val url = XbpqEngine.substitute(
            template = "https://example.invalid/search?wd=**&pg={pg}&t={cateId}",
            key = "{pg}fyclass**",
            page = 2,
            id = "cat1",
            filters = emptyMap()
        )
        assertTrue("Query tokens must be URL-encoded once and never substituted",
            url.contains("wd=%7Bpg%7Dfyclass**") || url.contains("wd=%7Bpg%7Dfyclass%2A%2A"))
        assertTrue(url.endsWith("&pg=2&t=cat1"))
    }

    @Test fun localHttpRequestNormalizesCaseUnderTurkishLocale() {
        val prev = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            val raw = "get /media/1 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-10\r\n\r\n"
            val headers = mutableMapOf<String, String>()
            val req = LocalHttpRequest.read(ByteArrayInputStream(raw.toByteArray()), headers = headers)
            assertNotNull(req)
            assertEquals("GET", req!!.method)
            assertEquals("bytes=0-10", req.range)
            assertEquals("127.0.0.1", headers["host"])
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test fun cloudRangeProxyVerifyRejects206MissingStrongEtag() {
        val probe = CloudRangeProxy.Probe(size = 1000L, partial = true, etag = "\"abc123\"")
        val ok206 = Response.Builder()
            .request(Request.Builder().url("https://example.invalid/video.mkv").build())
            .protocol(Protocol.HTTP_1_1)
            .code(206)
            .message("Partial Content")
            .header("ETag", "\"abc123\"")
            .body(ByteArray(0).toResponseBody())
            .build()
        probe.verify(ok206, 1000L)

        val missingEtag206 = ok206.newBuilder().removeHeader("ETag").build()
        val err = runCatching { probe.verify(missingEtag206, 1000L) }.exceptionOrNull()
        assertTrue("Expected ProtocolException when 206 omits expected ETag, got $err", err is ProtocolException)
    }
}
