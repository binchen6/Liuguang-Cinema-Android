package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryInitPolicy
import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.catalog.DirectoryPlaceholder
import cn.liuguang.cinema.catalog.DirectoryTransport
import cn.liuguang.cinema.catalog.JarFirstClassLoader
import cn.liuguang.cinema.data.CatalogCodec
import cn.liuguang.cinema.data.CloudEpisode
import cn.liuguang.cinema.data.CloudSettings
import cn.liuguang.cinema.data.Episode
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.Line
import cn.liuguang.cinema.data.LinkedChoices
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Provider
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.data.SiteAccounts
import cn.liuguang.cinema.data.SubscriptionManifest
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.player.CloudRangeProxy
import cn.liuguang.cinema.player.Mp3VideoOverride
import cn.liuguang.cinema.ui.tvBarHeight
import org.json.JSONArray
import org.json.JSONObject
import com.github.catvod.utils.Path
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class Release331RegressionTest {
    private val fid = "2".repeat(32)
    private val parent = "3".repeat(32)
    private val shareCode = "abcde1234567"
    private val token = "fixture_".repeat(5) + "abcd"
    private fun ucRow() = listOf(fid, "b".repeat(32), shareCode, token, parent).joinToString("++")

    @Test fun cloudEpisodeLinkedRespectsAllowUcFlag() {
        val site = Site("https://catalog.example/box", "id", "测试", 3, "csp_Media")
        val film = singleFilm("测试", ucRow(), site.hash).let {
            it.copy(lines = listOf(it.lines.single().copy(name = "UC 网盘 · 原画")))
        }
        val play = Playback(film)

        // Default remains conservative (allowUc = false).
        assertNull(CloudEpisode.linked(site, play, authorized = true, privateMode = false) { it == Provider.UC })

        // Repository-level app-direct mode opts in with allowUc = true.
        val allowed = CloudEpisode.linked(site, play, authorized = true, privateMode = false, allowUc = true) { it == Provider.UC }
        assertNotNull(allowed)
        assertEquals(Provider.UC, allowed!!.link.provider)
        assertEquals(fid, allowed.fileId)

        // Private mode and unauthorized site still stay blocked even when allowUc = true.
        assertNull(CloudEpisode.linked(site, play, authorized = false, privateMode = false, allowUc = true) { true })
        assertNull(CloudEpisode.linked(site, play, authorized = true, privateMode = true, allowUc = true) { true })
        assertNull(CloudEpisode.linked(site.copy(fromPeer = true), play, authorized = true, privateMode = false, allowUc = true) { true })
    }

    @Test fun newLocalPreferenceKeysStayOutOfLinkedChoices() {
        assertFalse(LinkedChoices.keys.contains(Mp3VideoOverride.KEY))
        assertFalse(LinkedChoices.keys.any { it.startsWith("local.playback.repoFiles.") })
        assertFalse(LinkedChoices.valid(Mp3VideoOverride.KEY, "[]"))
        assertFalse(LinkedChoices.valid("local.playback.repoFiles." + "a".repeat(64), "1"))
    }

    @Test fun nativeCredentialAliasesAndWordBoundaries() {
        assertEquals(LoginSite.QUARK, DirectoryNativeCredentials.providerForFile("files/sdcard/TVBox/.quark"))
        assertEquals(LoginSite.UC, DirectoryNativeCredentials.providerForFile("files/.uc"))
        assertEquals(LoginSite.UC, DirectoryNativeCredentials.providerForFile("files/uctvtoken"))
        assertEquals(LoginSite.UC, DirectoryNativeCredentials.providerForFile("files/uctvtoken.txt"))
        assertEquals(LoginSite.BAIDU, DirectoryNativeCredentials.providerForFile("files/TVBox/.baidu"))
        assertEquals(LoginSite.ALI, DirectoryNativeCredentials.providerForFile("files/.ali"))
        assertEquals(LoginSite.ALI, DirectoryNativeCredentials.providerForFile("files/.aliyun"))
        assertNull(DirectoryNativeCredentials.providerForFile("files/quality.txt"))
        assertNull(DirectoryNativeCredentials.providerForFile("files/validity.txt"))
        assertNull(DirectoryNativeCredentials.providerForFile("files/normalize.json"))
        assertEquals(LoginSite.UC, SiteAccounts.alias("uctvtoken"))
    }

    @Test fun writableDclFailureMatchesReadOnlyAndReadableMessagesWithoutErofs() {
        assertTrue(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("native library must be read-only"), 34))
        assertTrue(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("native library must be a readable file"), 35))
        assertTrue(DirectoryInitPolicy.isWritableDclFailure(SecurityException("Writable dex file '/tmp/a.dex' is not allowed."), 34))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("Read-only file system"), 36))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("native library must be read-only"), 33))
    }

    @Test fun directoryPlaceholderRecognizesInitAndDownloadStatuses() {
        assertEquals(DirectoryFault.STARTING, DirectoryPlaceholder.status("jar not initialized"))
        assertEquals(DirectoryFault.STARTING, DirectoryPlaceholder.status("正在更新中"))
        assertEquals(DirectoryFault.STARTING, DirectoryPlaceholder.status("正在下载中…"))
        assertEquals(DirectoryFault.STARTING, DirectoryPlaceholder.status("""{"msg":"jar not initialized"}"""))
        assertNull(DirectoryPlaceholder.status("""{"list":[{"vod_id":"1","vod_name":"正在下载中","vod_pic":"https://example.invalid/a.jpg"}]}"""))
    }

    @Test fun pathAllFilesAllowedIsThreadLocalAndIsolated() {
        assertFalse(Path.isAllFilesAllowed())
        val workerSawTrue = AtomicBoolean(true)
        val latch = CountDownLatch(1)
        try {
            Path.setAllFilesAllowed(true)
            assertTrue(Path.isAllFilesAllowed())
            Thread {
                workerSawTrue.set(Path.isAllFilesAllowed())
                latch.countDown()
            }.start()
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertFalse(workerSawTrue.get())
        } finally {
            Path.setAllFilesAllowed(false)
        }
        assertFalse(Path.isAllFilesAllowed())
    }

    @Test fun downloadClientUsesNativeFallbackAndBlocksSiteMarkers() {
        val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        val loader = object : ClassLoader(javaClass.classLoader) {}
        val prevLoader = Thread.currentThread().contextClassLoader
        try {
            server.enqueue(MockResponse().setBody("ok-bytes"))
            Thread.currentThread().contextClassLoader = loader
            DirectoryTransport.registerNativeFallback(loader, base)
            val dl = DirectoryTransport.downloadClient()
            dl.newCall(Request.Builder().url(server.url("/lib.so")).build()).execute().use { resp ->
                assertTrue(resp.isSuccessful)
                assertEquals("ok-bytes", resp.body!!.string())
            }
            val markerErr = runCatching {
                dl.newCall(Request.Builder().url(server.url("/leak")).header("Cookie", "lg_site=${"a".repeat(32)}").build()).execute()
            }.exceptionOrNull()
            assertTrue("Expected ExpiredCall for lg_site marker, got $markerErr", markerErr is DirectoryTransport.ExpiredCall)
        } finally {
            DirectoryTransport.clearNativeFallback(loader)
            Thread.currentThread().contextClassLoader = prevLoader
            server.shutdown()
        }
    }

    @Test fun mp3VideoOverrideGroupsSeriesAndCloudFolders() {
        val ep1 = Playback(Film("repo:1", "show-100", "测试剧集", lines = listOf(Line("线路", listOf(Episode("第01集.mp3", "https://cdn.example/1.mp3"))))))
        val ep2 = ep1.selectEpisode(0, 1.coerceAtMost(0)).copy(
            film = ep1.film.copy(lines = listOf(Line("线路", listOf(Episode("第01集.mp3", "https://cdn.example/1.mp3"), Episode("第02集.mp3", "https://cdn.example/2.mp3"))))),
            index = 1
        )
        assertEquals(Mp3VideoOverride.seriesKey(ep1), Mp3VideoOverride.seriesKey(ep2))
        assertTrue(Mp3VideoOverride.isMp3Candidate(ep1))
        assertTrue(Mp3VideoOverride.isMp3Candidate(ep2))

        val folderEp1 = Playback(singleFilm("01.mp3", "https://cdn.example/a.mp3?token=1", site = "server:quark", id = "/series/s01/01.mp3"))
        val folderEp2 = Playback(singleFilm("02.mp3", "https://cdn.example/b.mp3?token=2", site = "server:quark", id = "/series/s01/02.mp3"))
        val otherFolder = Playback(singleFilm("01.mp3", "https://cdn.example/c.mp3", site = "server:quark", id = "/series/s02/01.mp3"))
        assertEquals(Mp3VideoOverride.seriesKey(folderEp1), Mp3VideoOverride.seriesKey(folderEp2))
        assertFalse(Mp3VideoOverride.seriesKey(folderEp1) == Mp3VideoOverride.seriesKey(otherFolder))
        assertTrue(Mp3VideoOverride.isMp3Candidate(folderEp1))

        val mp4Item = Playback(singleFilm("01.mp4", "https://cdn.example/01.mp4"))
        assertFalse(Mp3VideoOverride.isMp3Candidate(mp4Item))
        assertTrue(Mp3VideoOverride.isMp3Candidate(mp4Item.copy(forceMp4 = true)))
    }

    @Test fun cloudRangeProxyOverridesContentTypeToVideoMp4() {
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val upstream = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val proxy = CloudRangeProxy()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(6, TimeUnit.SECONDS).build()
        try {
            upstream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")
                    return if (range == "bytes=0-0") {
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Type", "audio/mpeg")
                            .setHeader("Content-Range", "bytes 0-0/${payload.size}")
                            .setBody(Buffer().write(payload, 0, 1))
                    } else {
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "audio/mpeg")
                            .setBody(Buffer().write(payload))
                    }
                }
            }
            val url = proxy.register(
                "http://127.0.0.1:${upstream.port}/episode.mp3",
                emptyMap(),
                CloudSettings.Accel(true, 1, 1),
                hintName = "media.mp4",
                forceContentType = "video/mp4"
            )
            assertTrue(url.endsWith("/media.mp4"))
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("video/mp4", resp.header("Content-Type"))
                assertArrayEquals(payload, resp.body!!.bytes())
            }
        } finally {
            proxy.stop()
            upstream.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun jarFirstClassLoaderBreaksDelegateRecursionWithoutStackOverflow() {
        val outer = JarFirstClassLoader(javaClass.classLoader!!)
        val bootstrap = outer.bootstrapParent()
        // Exercise the exact outer -> lookup -> bootstrapParent -> loadOwnOrFallback cycle on JVM (where java.lang is closed).
        outer.installJarLookup { name ->
            if (name == "com.github.catvod.spider.LoopProbe") bootstrap.loadClass(name)
            else throw ClassNotFoundException(name)
        }
        val err = runCatching { outer.loadClass("com.github.catvod.spider.LoopProbe") }.exceptionOrNull()
        assertTrue("Expected ClassNotFoundException without StackOverflowError, got $err", err is ClassNotFoundException)
    }

    @Test fun musicExtensionAutoClassificationCoversExtensionsAndPromptRules() {
        assertTrue(Mp3VideoOverride.AUDIO_EXTENSIONS.containsAll(
            listOf("mp3", "m4a", "flac", "wav", "aac", "ogg", "opus", "wma", "ape", "mka", "amr", "alac", "dsf", "dff")
        ))
        val musicAlbum = Playback(
            Film("repo:m", "alb-1", "精选专辑", genre = "流行音乐", lines = listOf(Line("无损", listOf(Episode("01.flac", "https://cdn.example/1.flac"))))),
            audio = true
        )
        assertEquals(Mp3VideoOverride.SeriesKind.MUSIC, Mp3VideoOverride.classify(musicAlbum))

        val concert = Playback(
            Film("local", "mv-1", "某歌手演唱会.mp3", remark = "音乐", lines = listOf(Line("原画", listOf(Episode("某歌手演唱会.mp3", "https://cdn.example/c.mp3"))))),
            audio = true
        )
        assertFalse(Mp3VideoOverride.classify(concert) == Mp3VideoOverride.SeriesKind.MUSIC)

        val singleLocalBareRemark = Playback(
            Film("local", "s-1", "sample.mp3", remark = "音乐", lines = listOf(Line("原画", listOf(Episode("sample.mp3", "https://cdn.example/s.mp3"))))),
            audio = true
        )
        assertEquals(Mp3VideoOverride.SeriesKind.UNCERTAIN, Mp3VideoOverride.classify(singleLocalBareRemark))

        val dramaSeries = Playback(
            Film("server:quark", "d-1", "示例剧集", lines = listOf(
                Line("原画", listOf(Episode("第01集.mp3", "https://cdn.example/1.mp3"), Episode("第02集.flac", "https://cdn.example/2.flac")))
            )),
            audio = true
        )
        assertEquals(Mp3VideoOverride.SeriesKind.NON_MUSIC_SERIES, Mp3VideoOverride.classify(dramaSeries))

        val siblingVideo = Playback(
            Film("server:uc", "d-2", "混装文件夹", lines = listOf(
                Line("原画", listOf(Episode("a.mp4", "https://cdn.example/a.mp4"), Episode("b.m4a", "https://cdn.example/b.m4a")))
            )),
            index = 1,
            audio = true
        )
        assertEquals(Mp3VideoOverride.SeriesKind.NON_MUSIC_SERIES, Mp3VideoOverride.classify(siblingVideo))

        val hexSite = "a".repeat(64)
        val repoVideoSite = Playback(
            singleFilm("01.opus", "https://cdn.example/01.opus", site = hexSite, id = "vid-9"),
            audio = true
        )
        assertEquals(Mp3VideoOverride.SeriesKind.NON_MUSIC_SERIES, Mp3VideoOverride.classify(repoVideoSite))

        val confirmed = dramaSeries.copy(index = 0)
        Mp3VideoOverride.clearPrivateForTest()
        try {
            Mp3VideoOverride.markConfirmedAudio(confirmed)
            assertTrue(Mp3VideoOverride.isConfirmedAudio(confirmed))
        } finally {
            Mp3VideoOverride.clearPrivateForTest()
        }
    }

    @Test fun uzSevenTypeManifestParsesCleanlyWithoutPrivateUrls() {
        val base = "https://example.invalid/uz/index.json"
        val rows = JSONArray()
            .put(JSONObject().put("name", "CMS").put("api", "https://example.invalid/api/vod").put("order", 1).put("type", 0))
            .put(JSONObject().put("name", "Live").put("api", "https://example.invalid/live.m3u").put("remark", "tv").put("type", 10))
            .put(JSONObject().put("name", "LegacyUz").put("api", "https://example.invalid/ext/legacy.js")
                .put("webSite", "https://example.invalid").put("instance", "legacyInst").put("version", "1").put("type", 100))
            .put(JSONObject().put("name", "ModernUz").put("api", "https://example.invalid/ext/modern.js")
                .put("webSite", "https://example.invalid").put("version", "2").put("type", 101))
            .put(JSONObject().put("name", "Mod200").put("api", "https://example.invalid/ext/m200.js").put("version", "1").put("type", 200))
            .put(JSONObject().put("name", "Mod300").put("api", "https://example.invalid/ext/m300.js").put("version", "1").put("type", 300))
            .put(JSONObject().put("name", "Mod400").put("api", "https://example.invalid/ext/m400.js").put("version", "1").put("type", 400))
        val normalized = SubscriptionManifest.array(rows, base)
        val repo = CatalogCodec.repository(base, "UZ Synthetic", normalized)
        assertEquals(3, repo.sites.size) // 1 CMS + type 100 + type 101
        assertEquals(1, repo.lives.size)
        assertTrue(repo.uzModules.size >= 5)
    }

    @Test fun cookieAndAliTkAliasesMatchProvidersWithoutFalsePositives() {
        assertEquals(LoginSite.QUARK, DirectoryNativeCredentials.providerForFile("files/aowu/quark.cookie"))
        assertEquals(LoginSite.QUARK, DirectoryNativeCredentials.providerForFile("files/qk.cookie"))
        assertEquals(LoginSite.UC, DirectoryNativeCredentials.providerForFile("files/uc.cookie"))
        assertEquals(LoginSite.BAIDU, DirectoryNativeCredentials.providerForFile("files/baidu.cookie"))
        assertEquals(LoginSite.BAIDU, DirectoryNativeCredentials.providerForFile("files/bd.cookie"))
        assertEquals(LoginSite.BILI, DirectoryNativeCredentials.providerForFile("files/bili.cookie"))
        assertEquals(LoginSite.BILI, DirectoryNativeCredentials.providerForFile("files/bilibili.cookie"))
        assertEquals(LoginSite.ALI, DirectoryNativeCredentials.providerForFile("files/Pizazz/ali.cookie"))
        assertEquals(LoginSite.ALI, DirectoryNativeCredentials.providerForFile("files/Pizazz/ali_tk"))
        assertEquals(LoginSite.ALI, DirectoryNativeCredentials.providerForFile("files/Pizazz/ali_tk.txt"))
        assertEquals(LoginSite.ALI, SiteAccounts.alias("ali_tk"))
        assertNull(SiteAccounts.alias("token"))
        assertNull(SiteAccounts.alias("refresh_token"))
    }

    @Test fun tvWrapFocusIndexAndScaleDefaults() {
        assertEquals(0, cn.liuguang.cinema.ui.wrapFocusIndex(0, 1, 0))
        assertEquals(0, cn.liuguang.cinema.ui.wrapFocusIndex(0, 1, 1))
        assertEquals(0, cn.liuguang.cinema.ui.wrapFocusIndex(4, 1, 5))
        assertEquals(4, cn.liuguang.cinema.ui.wrapFocusIndex(0, -1, 5))
        assertEquals(2, cn.liuguang.cinema.ui.wrapFocusIndex(1, 1, 5))
        assertTrue(cn.liuguang.cinema.ui.TV_DEFAULT_FONT_BOOST > 1.0f)
        val tvLayout = cn.liuguang.cinema.ui.Layout(
            androidx.compose.ui.unit.Dp(1280f),
            androidx.compose.ui.unit.Dp(720f),
            cn.liuguang.cinema.data.LayoutMode.Tv,
            false,
            "中"
        )
        val phoneLayout = tvLayout.copy(mode = cn.liuguang.cinema.data.LayoutMode.Phone)
        assertTrue(tvLayout.minPoster > phoneLayout.minPoster)
        assertTrue(tvLayout.tvBarHeight >= androidx.compose.ui.unit.Dp(80f))
    }
}
