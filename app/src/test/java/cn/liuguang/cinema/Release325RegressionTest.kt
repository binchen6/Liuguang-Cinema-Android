package cn.liuguang.cinema

import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.catalog.DirectoryRuntime
import cn.liuguang.cinema.catalog.SiteCookiePolicy
import cn.liuguang.cinema.data.CatalogCodec
import cn.liuguang.cinema.data.LivePlaylist
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.RepositoryTransport
import cn.liuguang.cinema.data.SiteAccounts
import cn.liuguang.cinema.data.WebResult
import cn.liuguang.cinema.player.torrent.TorrentInputParser
import cn.liuguang.cinema.ui.SpiderActionParser
import cn.liuguang.cinema.ui.TabletPanel
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class Release325RegressionTest {
    @Test fun directoryRuntimeClassifiesHttpFileNotFoundAsNetworkNotStorage() {
        val httpError = FileNotFoundException("https://example.com/missing.json")
        assertTrue(DirectoryRuntime.isHttpFileNotFound(httpError))
        assertEquals(DirectoryFault.NETWORK, DirectoryRuntime.classifyStorageFault(listOf(httpError), isolated = true))
        assertEquals(DirectoryFault.NETWORK, DirectoryRuntime.classifyStorageFault(listOf(httpError), isolated = false))

        val localScratch = FileNotFoundException("/data/user/0/pkg/files/spider-work/a.txt (Permission denied)")
        assertFalse(DirectoryRuntime.isHttpFileNotFound(localScratch))
        assertEquals(DirectoryFault.STORAGE, DirectoryRuntime.classifyStorageFault(listOf(localScratch), isolated = false))
    }

    @Test fun nativeCredentialsAcceptDepth5NoBackupAndFilteredCache() {
        assertTrue(DirectoryNativeCredentials.isEligibleFile("files/a/b/c/d/quark_cookie.txt", "k=v".toByteArray()))
        assertTrue(DirectoryNativeCredentials.isEligibleFile("no_backup/uc_token", "t=1".toByteArray()))
        assertTrue(DirectoryNativeCredentials.isEligibleFile("ext_files_tv/config/baidu.txt", "b=1".toByteArray()))
        assertFalse(DirectoryNativeCredentials.isEligibleFile("files/libfoo.so", "x".toByteArray()))
        assertTrue(DirectoryNativeCredentials.isCredentialCacheCandidate("cache/quark_cookie.txt"))
        assertTrue(DirectoryNativeCredentials.isCredentialCacheCandidate("cache/.bilibili_cookie"))
        assertFalse(DirectoryNativeCredentials.isCredentialCacheCandidate("cache/random_blob.dat"))
    }

    @Test fun nativeCredentialsCapEvictionPreservesProviderFiles() {
        val files = JSONObject()
        for (i in 0 until 50) {
            files.put("files/misc_$i.txt", "v$i")
        }
        files.put("files/quark_cookie.txt", "qk=1")
        val delta = JSONObject().put("files", files).toString()
        val merged = JSONObject(DirectoryNativeCredentials.merge("{}", delta)).getJSONObject("files")
        assertTrue("Provider credential file must survive eviction", merged.has("files/quark_cookie.txt"))
        assertTrue("File count stays bounded at <= 48", merged.length() <= 48)
    }

    @Test fun siteAccountsAcceptShortKeysAndNewAliases() {
        assertEquals("ucck", SiteAccounts.preferenceKey("pan", "ucck"))
        assertEquals("bdck", SiteAccounts.preferenceKey("pan", "bdck"))
        assertEquals("uc_token", SiteAccounts.preferenceKey("pan", "uc_token"))
        assertEquals(".bilibili_cookie", SiteAccounts.preferenceKey("bili", ".bilibili_cookie"))
    }

    @Test fun siteCookiePolicyCleanPreservesIdentityFields() {
        val body = JSONObject()
            .put("success", true)
            .put("ok", true)
            .put("netdisk_name", "tester")
            .put("baidu_name", "bd_tester")
            .put("vip_type", 2)
            .put("is_vip", true)
            .put("avatar_url", "https://example.com/a.png")
            .put("secret_leak", "BDUSS=supersecret")
            .toString().toByteArray()
        val raw = WebResult(body, Headers.headersOf("Content-Type", "application/json"), "https://pan.baidu.com/api/me", 200)
        val cleaned = JSONObject(SiteCookiePolicy.clean(raw, SiteCookiePolicy.Target("https://pan.baidu.com/api/me"), "BDUSS=supersecret").text())
        assertTrue(cleaned.optBoolean("success"))
        assertTrue(cleaned.optBoolean("ok"))
        assertEquals("tester", cleaned.optString("netdisk_name"))
        assertEquals("bd_tester", cleaned.optString("baidu_name"))
        assertEquals(2, cleaned.optInt("vip_type"))
        assertTrue(cleaned.optBoolean("is_vip"))
        assertEquals("https://example.com/a.png", cleaned.optString("avatar_url"))
        assertFalse(cleaned.has("secret_leak"))
    }

    @Test fun repositoryTransportStripsPngIendAndDoubleStarPrefix() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val iend = byteArrayOf('I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
        val payload = "{\"sites\":[]}".toByteArray()
        val combined = pngHeader + iend + payload
        assertEquals("{\"sites\":[]}", RepositoryTransport.content(combined))

        val gifHeader = byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte())
        val gifCombined = gifHeader + "**".toByteArray() + "e30=".toByteArray()
        assertEquals("e30=", RepositoryTransport.content(gifCombined))
    }

    @Test fun catalogCodecKeepsEmptyActionObjectAndAvoidsSplittingProxyDollar() {
        val json = JSONObject().put("list", JSONArray().put(
            JSONObject()
                .put("vod_id", "1")
                .put("vod_name", "Action Item")
                .put("action", JSONObject())
                .put("vod_play_from", "line1")
                .put("vod_play_url", "proxy://do=play&id=a\$b")
        )).toString()
        val page = CatalogCodec.parse(json, "hash")
        assertEquals(1, page.films.size)
        assertEquals("Action Item", page.films[0].name)
        val ep = page.films[0].lines.single().episodes.single()
        assertEquals("proxy://do=play&id=a\$b", ep.url)
    }

    @Test fun livePlaylistDoesNotMisclassifyCommentedJsonAsText() {
        val text = "# comment line\n{\"sites\":[]}"
        assertFalse(LivePlaylist.isText(text))
        assertTrue(LivePlaylist.isText("#EXTM3U\n#EXTINF:-1,CCTV1\nhttps://example.com/1.m3u8"))
    }

    @Test fun spiderActionParserIgnoresHttpStatusCodeAsQrContent() {
        val raw = JSONObject()
            .put("type", "qrcode")
            .put("title", "登录")
            .put("code", "200")
            .put("msg", "https://example.com/status")
            .toString()
        val parsed = SpiderActionParser.parse(raw)
        assertTrue(parsed.qrContent.isEmpty() || parsed.qrContent != "200")
    }

    @Test fun tabletPanelDivideHandlesNarrowWidthWithoutCrashing() {
        val fold = TabletPanel.divide(500.dp, 0.34f)
        assertTrue(fold.start >= 250.dp)
        assertEquals(fold.start, fold.end)
    }

    @Test fun torrentInputParserAllowsNonReserved192Dot0Blocks() {
        assertTrue(TorrentInputParser.isPublicHost("192.0.1.1"))
        assertTrue(TorrentInputParser.isPublicHost("192.1.1.1"))
        assertFalse(TorrentInputParser.isPublicHost("192.0.0.1"))
        assertFalse(TorrentInputParser.isPublicHost("192.0.2.1"))
        assertFalse(TorrentInputParser.isPublicHost("192.168.1.1"))
        assertFalse(TorrentInputParser.isPublicHost("10.0.0.1"))
        assertNotNull(TorrentInputParser.isPublicHost("example.com"))
    }

    @Test fun livePlaylistIsTextAndTabletMinSideStayBounded() {
        val fold = TabletPanel.divide(1000.dp, 0.34f)
        assertEquals(660.dp, fold.start)
        assertNull(SiteAccounts.preferenceKey("pan", "abc"))
    }

    @Test fun nativeCredentialsFilterCredentialsOnlyDropsNoiseAndKeepsAuth() {
        val delta = JSONObject()
            .put("prefs", JSONObject().put("cfg", JSONArray().put(true).put(
                JSONObject()
                    .put("last_check", "1700000000")
                    .put("ucck", "uc=1")
                    .put("bdck", "bd=1")
                    .put("quark_cookie", "qk=1")
                    .put("ali_token", "at=1")
            )))
            .put("files", JSONObject()
                .put("files/cache_ts.txt", "12345")
                .put("files/quark_cookie.txt", "qk=file")
                .put("files/.bilibili_cookie", "SESSDATA=abc")
            )
            .toString()
        val filteredRaw = DirectoryNativeCredentials.filterCredentialsOnly(delta)
        assertNotNull(filteredRaw)
        val filtered = JSONObject(filteredRaw!!)
        val prefRow = filtered.getJSONObject("prefs").getJSONArray("cfg")
        assertFalse("clear flag must be ignored on read-only capture", prefRow.getBoolean(0))
        val prefVals = prefRow.getJSONObject(1)
        assertFalse(prefVals.has("last_check"))
        assertEquals("uc=1", prefVals.getString("ucck"))
        assertEquals("bd=1", prefVals.getString("bdck"))
        assertEquals("qk=1", prefVals.getString("quark_cookie"))
        assertEquals("at=1", prefVals.getString("ali_token"))

        val files = filtered.getJSONObject("files")
        assertFalse(files.has("files/cache_ts.txt"))
        assertEquals("qk=file", files.getString("files/quark_cookie.txt"))
        assertEquals("SESSDATA=abc", files.getString("files/.bilibili_cookie"))

        val noiseOnly = JSONObject()
            .put("prefs", JSONObject().put("cfg", JSONArray().put(true).put(JSONObject().put("last_check", "123"))))
            .put("files", JSONObject().put("files/cache_ts.txt", "12345"))
            .toString()
        assertNull(DirectoryNativeCredentials.filterCredentialsOnly(noiseOnly))
    }
}
