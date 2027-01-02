package cn.liuguang.cinema

import cn.liuguang.cinema.data.Episode
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.Line
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.player.MediaNotificationMeta
import cn.liuguang.cinema.player.PlaybackArtworkCache
import cn.liuguang.cinema.platform.CinemaShare
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.FocusPayload
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.widget.WidgetSnapshot
import cn.liuguang.cinema.widget.PinDecisionKind
import cn.liuguang.cinema.widget.PinStartKind
import cn.liuguang.cinema.widget.PinTarget
import cn.liuguang.cinema.widget.WidgetPinCoordinator
import cn.liuguang.cinema.widget.WidgetPinQueueMachine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Step5PlatformWidgetTest {
    private fun source(vararg paths: String): String =
        paths.map(::File).firstOrNull(File::exists)?.readText(Charsets.UTF_8)
            ?: error("Missing fixture: " + paths.joinToString())

    @Test fun focusIslandJsonHasRequiredProtocolAndStaysUnderLimit() {
        val payload = FocusPayload(
            id = "playback",
            title = "很长很长的测试影片标题\nCookie: SESSDATA=secret; token=abc",
            content = "第 12 集 · 正在播放 https://10.0.0.2/private?token=abc /storage/emulated/0/video.mp4",
            state = "正在播放",
            progress = 150,
            progressMax = 200,
            smallText = "播放中",
            shareTitle = "分享标题 Authorization: Bearer secret",
            shareContent = "file:///data/user/0/cn.liuguang.cinema/cache/private.mp4",
            shareText = "《测试》来自流光影院 token=secret"
        )
        val json = FocusIslandNotifier.buildParamJson(payload)
        assertTrue("island JSON must stay <= 3072 UTF-8 bytes",
            json.toByteArray(Charsets.UTF_8).size <= FocusIslandNotifier.MAX_JSON_BYTES)
        val root = JSONObject(json)
        val v2 = root.getJSONObject("param_v2")
        assertTrue(v2.has("baseInfo"))
        assertTrue(v2.has("progressInfo"))
        val island = v2.getJSONObject("param_island")
        assertTrue(island.has("bigIslandArea"))
        assertTrue(island.has("smallIslandArea"))
        assertTrue(island.has("shareData"))
        assertEquals(75, v2.getJSONObject("progressInfo").getInt("progress"))
        assertTrue(root.has("baseInfo") && root.has("progressInfo") && root.has("param_island"))
        assertFalse(json.contains("SESSDATA"))
        assertFalse(json.contains("Bearer"))
        assertFalse(json.contains("/storage/"))
        assertFalse(json.contains("/data/user/"))
        assertFalse(json.contains("token=abc"))
        assertEquals(100, FocusIslandNotifier.percent(payload.copy(progress = 500, progressMax = 100)))
        assertEquals(-1, FocusIslandNotifier.percent(payload.copy(progress = -1)))
        val huge = payload.copy(
            title = "超长标题".repeat(2000),
            content = "超长内容".repeat(3000),
            shareText = "分享".repeat(3000)
        )
        val limited = FocusIslandNotifier.buildParamJson(huge)
        assertTrue(limited.toByteArray(Charsets.UTF_8).size <= 3072)
        assertNotNull(JSONObject(limited).getJSONObject("param_v2"))
        assertEquals("播放中", FocusIslandNotifier.pillText(payload))
        assertEquals("下载 75%", FocusIslandNotifier.pillText(FocusIslandNotifier.downloadPayload("测试", 75, 100)))
        val castFilm = cn.liuguang.cinema.data.singleFilm("投屏影片", "http://192.168.1.2/v.mp4", "cast")
        val castPayload = FocusIslandNotifier.playbackPayload(
            cn.liuguang.cinema.data.Playback(castFilm, cast = cn.liuguang.cinema.data.CastStart(paused = false, level = 100)),
            playing = true, position = 42_000L, duration = 100_000L
        )
        assertEquals("投屏 42%", FocusIslandNotifier.pillText(castPayload))
        assertEquals("正在接收投屏", castPayload.state)
        assertEquals(listOf("media_playback", "site_link", "downloads", "updates", "live_island_v2", "auth_waiting", "auth_complete"), NotificationChannels.all)
    }

    @Test fun focusBudgetIncludesEscapedMetadataAndSupplementaryCharacters() {
        for (text in listOf("长标题", "\uD840\uDC00", "\"\\", "\u2028\u2029", "汉\uD840\uDC00\"\\")) {
            for (validIdentifiers in listOf(true, false)) {
                val payload = FocusPayload(
                    id = if (validIdentifiers) "i".repeat(48) else text.repeat(1000),
                    channel = if (validIdentifiers) "c".repeat(64) else text.repeat(1000),
                    title = text.repeat(1000), content = text.repeat(1000), state = text.repeat(1000),
                    progress = 42, smallText = text.repeat(1000),
                    shareTitle = text.repeat(1000), shareContent = text.repeat(1000), shareText = text.repeat(1000)
                )
                val json = FocusIslandNotifier.buildParamJson(payload, "p".repeat(128))
                assertTrue("oversized escaped focus payload", json.toByteArray(Charsets.UTF_8).size <= 3072)
                val root = JSONObject(json)
                assertNotNull(root.getJSONObject("param_v2").getJSONObject("param_island"))
                assertEquals(42, root.getJSONObject("progressInfo").getInt("progress"))
                assertTrue(FocusIslandNotifier.pillText(payload).length <= 11)
                val pill = FocusIslandNotifier.pillText(payload)
                assertFalse("pill must not end in half a supplementary character", pill.last().isHighSurrogate())
            }
        }
    }

    @Test fun focusProgressColorsAndUnknownVisibilityFollowRealState() {
        val downloading = FocusIslandNotifier.downloadPayload("测试", 42, 100)
        val paused = downloading.copy(state = "已暂停")
        val complete = FocusIslandNotifier.downloadPayload("测试", 100, 100)
        val link = FocusIslandNotifier.linkPayload(true, "已连接 测试电脑")
        val auth = FocusIslandNotifier.authCompletePayload("测试客户端")
        val waiting = FocusIslandNotifier.authPendingPayload("")
        val failed = FocusIslandNotifier.authFailurePayload("测试客户端",false)
        val expired = FocusIslandNotifier.authFailurePayload("测试客户端",true)
        for (result in listOf(failed,expired)) {
            assertTrue(result.floatOnUpdate && !result.indeterminate)
            assertEquals(auth.channel,result.channel)
            assertEquals("",result.shareText)
            assertEquals(FocusIslandNotifier.Tone.ACTION,FocusIslandNotifier.tone(result))
            assertTrue(JSONObject(FocusIslandNotifier.buildParamJson(result)).toString().contains("\"enableFloat\":true"))
        }
        assertTrue(failed.title.contains("失败"))
        assertTrue(expired.title.contains("过期"))
        assertTrue(auth.channel != waiting.channel)
        assertTrue(waiting.indeterminate)
        assertFalse(waiting.floatOnUpdate)
        assertTrue(auth.floatOnUpdate)
        assertTrue(JSONObject(FocusIslandNotifier.buildParamJson(auth)).toString().contains("\"enableFloat\":true"))
        for ((payload, color) in listOf(downloading to "#FF7464", paused to "#B6BDC9",
            complete to "#6AD9B8", link to "#A2BCFF", auth to "#6AD9B8")) {
            val root = JSONObject(FocusIslandNotifier.buildParamJson(payload))
            val info = root.getJSONObject("progressInfo")
            assertEquals(color, info.getString("colorProgress"))
            assertEquals(color, info.getString("colorProgressEnd"))
            assertEquals(FocusIslandNotifier.percent(payload) >= 0, info.getBoolean("show"))
        }
        for (payload in listOf(FocusIslandNotifier.downloadPayload("测试", 10, 0),
            downloading.copy(indeterminate = true), link, auth)) {
            val root = JSONObject(FocusIslandNotifier.buildParamJson(payload))
            val info = root.getJSONObject("progressInfo")
            assertFalse(info.getBoolean("show"))
            val big = root.getJSONObject("param_island").getJSONObject("bigIslandArea")
            assertEquals(-1, big.getInt("progress"))
            val small = root.getJSONObject("param_island").getJSONObject("smallIslandArea")
                .getJSONObject("combinePicInfo").getJSONObject("progressInfo")
            assertFalse(small.getBoolean("show"))
        }
        val demo = FocusIslandNotifier.buildParamJson(FocusIslandNotifier.previewPayload(100))
        assertTrue(demo.contains("演示结束"))
        assertFalse(demo.contains("更新正常"))
        val authJson = FocusIslandNotifier.buildParamJson(auth)
        assertFalse(authJson.contains("账号"))
        assertEquals("", JSONObject(authJson).getJSONObject("param_island")
            .getJSONObject("shareData").getString("shareContent"))
    }

    @Test fun offlineDownloadIslandChannelPromotionAndSessionFloatAreConsistent() {
        val live = FocusIslandNotifier.downloadPayload("测试影片", 42, 100, liveIsland = true)
        assertEquals(NotificationChannels.LIVE_ISLAND, live.channel)
        assertTrue(FocusIslandNotifier.requestPromotion(live))
        assertEquals("下载 42%", live.smallText)
        val json = JSONObject(FocusIslandNotifier.buildParamJson(live))
        assertEquals(NotificationChannels.LIVE_ISLAND, json.getJSONObject("param_v2").getJSONObject("baseInfo").getString("channelId"))

        val fallback = FocusIslandNotifier.downloadPayload("测试影片", 42, 100, liveIsland = false)
        assertEquals(NotificationChannels.DOWNLOADS, fallback.channel)
        assertEquals(NotificationChannels.LIVE_ISLAND,
            FocusIslandNotifier.resolveDownloadChannel(liveIsland = true, privateMode = false, islandEnabled = true))
        assertEquals(NotificationChannels.DOWNLOADS,
            FocusIslandNotifier.resolveDownloadChannel(liveIsland = true, privateMode = true, islandEnabled = true))
        assertEquals(NotificationChannels.DOWNLOADS,
            FocusIslandNotifier.resolveDownloadChannel(liveIsland = true, privateMode = false, islandEnabled = false))
        assertEquals(NotificationChannels.DOWNLOADS,
            FocusIslandNotifier.resolveDownloadChannel(liveIsland = false, privateMode = false, islandEnabled = true))

        FocusIslandNotifier.resetDownloadFloat()
        try {
            assertTrue(FocusIslandNotifier.consumeDownloadFloat(active = true))
            assertFalse(FocusIslandNotifier.consumeDownloadFloat(active = true))
            assertFalse(FocusIslandNotifier.consumeDownloadFloat(active = false))
            assertFalse("pause/resume within one session must not re-float",
                FocusIslandNotifier.consumeDownloadFloat(active = true))
            FocusIslandNotifier.resetDownloadFloat()
            assertTrue(FocusIslandNotifier.consumeDownloadFloat(active = true))
        } finally {
            FocusIslandNotifier.resetDownloadFloat()
        }
    }

    @Test fun nativeMediaNotificationAndBrandResourceRemainTheSinglePlaybackSurface() {
        val playback = source("src/main/java/cn/liuguang/cinema/player/PlaybackService.kt",
            "app/src/main/java/cn/liuguang/cinema/player/PlaybackService.kt",
            "../app/src/main/java/cn/liuguang/cinema/player/PlaybackService.kt")
        val provider = playback.substringAfter("private inner class CinemaNotificationProvider")
            .substringBefore("override fun onTaskRemoved")
        assertTrue(provider.contains("return base.createNotification(session, mediaButtonPreferences, actionFactory, callback)"))
        assertFalse(provider.contains("FocusIslandNotifier.augment"))
        assertFalse(playback.contains("updatePlaybackIsland("))
        assertTrue(playback.contains("MediaNotificationMeta.metadata("))
        assertTrue(playback.contains("setArtworkData(artwork,"))
        assertTrue(playback.contains("setBitmapLoader(PlaybackArtworkBitmapLoader())"))
        assertTrue(playback.contains("override fun loadBitmapFromMetadata("))
        assertTrue(playback.contains("coverCache.putIfCurrent(request.token"))
        assertFalse(playback.contains("replaceMediaItem("))
        assertFalse(playback.contains(".setArtist(item.film.actor"))
        val focus = source("src/main/java/cn/liuguang/cinema/platform/FocusIslandNotifier.kt",
            "app/src/main/java/cn/liuguang/cinema/platform/FocusIslandNotifier.kt",
            "../app/src/main/java/cn/liuguang/cinema/platform/FocusIslandNotifier.kt")
        assertTrue(focus.contains("ContextCompat.getDrawable(context, R.drawable.notification)"))
        assertFalse(focus.contains("setColorized(true)"))
        assertFalse(focus.contains("setCustomContentView("))
    }

    @Test fun mediaNotificationTitlesUseFilmAndEpisodeWithoutActors() {
        val film = Film("demo", "f1", "流浪地球2 [HD中字] 更新至第1集",
            picture = "https://i0.hdslb.com/bfs/archive/cover.jpg@Referer=https://www.bilibili.com/",
            actor = "演员甲, 演员乙",
            lines = listOf(Line("主线A", listOf(Episode("第 3 集", "https://example.org/ep3.m3u8")))))
        val item = Playback(film, line = 0, index = 0)
        val title = MediaNotificationMeta.title(item)
        val subtitle = MediaNotificationMeta.subtitle(item, "来源站点")
        assertEquals("流浪地球2", title)
        assertFalse(title.contains("第 3 集"))
        assertEquals("第 3 集 · 来源站点", subtitle)
        assertFalse(title.contains("演员"))
        assertFalse(subtitle.contains("演员"))

        val movie = Playback(cn.liuguang.cinema.data.singleFilm("同名片", "https://example.org/a.mp4", "demo"))
        assertEquals("来源站点", MediaNotificationMeta.subtitle(movie, "来源站点"))
        assertEquals("流光影院", MediaNotificationMeta.subtitle(movie, ""))
        val blank = Playback(cn.liuguang.cinema.data.singleFilm(" ", "https://example.org/b.mp4", "demo").copy(name = " "))
        assertEquals("流光影院", MediaNotificationMeta.title(blank))
    }

    @Test fun mediaArtworkCandidatesFitSizeAndBoundedCacheGeneration() {
        val film = Film("demo", "f1", "片名",
            picture = "https://i0.hdslb.com/bfs/archive/cover.jpg@Referer=https://www.bilibili.com/",
            lines = listOf(Line("主线", listOf(Episode("第1集", "https://example.org/1.mp4")))))
        val candidates = MediaNotificationMeta.coverCandidates(Playback(film))
        assertTrue(candidates.isNotEmpty() && candidates.size <= 4)
        assertEquals(candidates.size, candidates.map { it.first }.distinct().size)
        assertTrue(candidates.all { it.first.isNotBlank() && !it.second.url.contains("@Referer") })
        assertTrue(candidates.any { it.second.referer == "https://www.bilibili.com/" })
        val privateFilm = film.copy(publicOnly = true, picture = "http://127.0.0.1/private.jpg", wide = "")
        assertTrue(MediaNotificationMeta.coverCandidates(Playback(privateFilm)).isEmpty())

        assertEquals(512 to 288, MediaNotificationMeta.fitSize(1920, 1080))
        assertEquals(288 to 512, MediaNotificationMeta.fitSize(1080, 1920))
        assertEquals(100 to 200, MediaNotificationMeta.fitSize(100, 200))
        assertNull(MediaNotificationMeta.fitSize(0, 100))
        assertNull(MediaNotificationMeta.fitSize(100, 100, 0))

        val cache = PlaybackArtworkCache(maxEntries = 4, maxTotalBytes = 10_000, maxEntryBytes = 300)
        val firstToken = cache.begin(setOf("a", "b"))
        assertFalse(cache.putIfCurrent(firstToken - 1, "a", ByteArray(50) { 1 }))
        assertFalse(cache.putIfCurrent(firstToken, "outside", ByteArray(50) { 1 }))
        assertFalse(cache.putIfCurrent(firstToken, "a", ByteArray(301) { 1 }))
        assertTrue(cache.putIfCurrent(firstToken, "a", ByteArray(250) { 1 }))

        cache.invalidate()
        assertFalse(cache.putIfCurrent(firstToken, "a", ByteArray(10)))

        val nextToken = cache.begin(setOf("b", "c"))
        assertFalse(cache.putIfCurrent(firstToken, "a", ByteArray(10) { 9 }))
        assertNull(cache.findCached(listOf("otherFilmKey")))
        assertTrue(cache.putIfCurrent(nextToken, "b", ByteArray(240) { 3 }))
        val bEntry = cache.findCached(listOf("b"))
        assertEquals("b", bEntry?.first)
        assertEquals(240, bEntry?.second?.size)

        val byteCapCache = PlaybackArtworkCache(maxEntries = 3, maxTotalBytes = 500, maxEntryBytes = 300)
        val capToken = byteCapCache.begin(setOf("k1", "k2", "k3", "k4"))
        assertTrue(byteCapCache.putIfCurrent(capToken, "k1", ByteArray(250) { 1 }))
        assertTrue(byteCapCache.putIfCurrent(capToken, "k2", ByteArray(250) { 2 }))
        assertTrue(byteCapCache.putIfCurrent(capToken, "k3", ByteArray(200) { 3 }))
        assertNull(byteCapCache.findCached(listOf("k1")))
        assertNotNull(byteCapCache.findCached(listOf("k2")))
        assertNotNull(byteCapCache.findCached(listOf("k3")))
        assertFalse(byteCapCache.putIfCurrent(capToken, "k4", ByteArray(301)))

        val twoEntries = PlaybackArtworkCache(maxEntries = 2, maxTotalBytes = 10_000, maxEntryBytes = 1000)
        val t = twoEntries.begin(setOf("k1", "k2", "k3"))
        twoEntries.putIfCurrent(t, "k1", byteArrayOf(1))
        twoEntries.putIfCurrent(t, "k2", byteArrayOf(2))
        assertNotNull(twoEntries.findCached(listOf("k1")))
        twoEntries.putIfCurrent(t, "k3", byteArrayOf(3))
        assertNull("least-recently-used cover evicted", twoEntries.findCached(listOf("k2")))
        assertNotNull(twoEntries.findCached(listOf("k1", "k3")))
    }

    @Test fun currentArtworkLoaderScopeMatchesOnlyActiveEpisodeAndGeneration() {
        val ep1 = Film("demo", "s1", "剧集",
            picture = "https://img9.doubanio.com/view/photo/m_ratio_poster/public/p1.jpg",
            lines = listOf(Line("主线", listOf(Episode("第1集", "https://example.org/1.m3u8")))))
        val ep2 = ep1.copy(id = "s2", name = "另一部剧",
            picture = "https://img9.doubanio.com/view/photo/m_ratio_poster/public/p2.jpg",
            lines = listOf(Line("主线", listOf(Episode("第2集", "https://example.org/2.m3u8")))))
        val item1 = Playback(ep1, index = 0)
        val item2 = Playback(ep2, index = 0)
        val list1 = MediaNotificationMeta.coverCandidates(item1)
        val list2 = MediaNotificationMeta.coverCandidates(item2)
        assertTrue(list1.isNotEmpty() && list2.isNotEmpty())
        assertNotEquals(list1.first().second.url, list2.first().second.url)
        val title = MediaNotificationMeta.title(item1)
        val title2 = MediaNotificationMeta.title(item2)
        val sub1 = MediaNotificationMeta.subtitle(item1, "站点")
        val sub2 = MediaNotificationMeta.subtitle(item2, "站点")

        val byUri = MediaNotificationMeta.matchingCandidates(title, sub1,
            list1.first().second.url, title, sub1, list1)
        assertEquals(1, byUri.size)
        assertEquals(list1.first().first, byUri.first().first)

        val staleUri = MediaNotificationMeta.matchingCandidates(title2, sub2,
            list1.first().second.url, title2, sub2, list2)
        assertTrue("old metadata artworkUri must never resolve to a new episode cover", staleUri.isEmpty())

        val withoutUri = MediaNotificationMeta.matchingCandidates(title2, sub2, null, title2, sub2, list2)
        assertEquals(list2, withoutUri)
        val wrongTitle = MediaNotificationMeta.matchingCandidates("别的片", sub2, null, title2, sub2, list2)
        assertTrue(wrongTitle.isEmpty())

        val cache = PlaybackArtworkCache()
        val token1 = cache.begin(setOf(list1.first().first))
        assertTrue(cache.isCurrent(token1, list1.first().first))
        assertFalse(cache.isCurrent(token1, list2.first().first))
        val token2 = cache.begin(setOf(list2.first().first))
        assertFalse(cache.isCurrent(token1, list1.first().first))
        assertTrue(cache.isCurrent(token2, list2.first().first))
        assertFalse(cache.putIfCurrent(token1, list1.first().first, ByteArray(100)))
        cache.invalidate()
        assertFalse(cache.isCurrent(token2, list2.first().first))
    }

    @Test fun shareSanitizesCredentialsLocalPathsAndClassifiesInbound() {
        val raw = "《片名》 Cookie: SESSDATA=abc; token=xyz Authorization: Bearer qwerty " +
            "file:///storage/emulated/0/a.mp4 /data/user/0/app/cache/x https://example.org/private?token=abc"
        val clean = CinemaShare.sanitizeText(raw)
        assertTrue(clean.contains("片名"))
        assertFalse(clean.contains("SESSDATA"))
        assertFalse(clean.contains("Bearer"))
        assertFalse(clean.contains("/storage/"))
        assertFalse(clean.contains("/data/user/"))
        assertFalse(clean.contains("token=abc"))
        assertNull(CinemaShare.safePublicLink("https://example.org/a?token=abc"))
        assertNull(CinemaShare.safePublicLink("https://user:pass@example.org/a"))
        assertNull(CinemaShare.safePublicLink("http://127.0.0.1/a"))
        assertEquals("https://example.org/movie/1",
            CinemaShare.safePublicLink("https://example.org/movie/1?utm=ok#frag"))

        val film = Film("demo", "1", "测试影片", year = "2024",
            webPage = "https://example.org/movie/1?token=secret")
        val filmShare = CinemaShare.filmText(film)
        assertTrue(filmShare.contains("测试影片"))
        assertFalse(filmShare.contains("secret"))
        assertFalse(filmShare.contains("http://"))

        assertEquals(CinemaShare.Kind.REPOSITORY,
            CinemaShare.inbound("看这个仓库 https://example.org/config.json")?.kind)
        assertEquals("https://example.org/config.json",
            CinemaShare.inbound("看这个仓库 https://example.org/config.json")?.target)
        assertEquals(CinemaShare.Kind.MEDIA,
            CinemaShare.inbound("https://media.example.org/index.m3u8")?.kind)
        assertEquals(CinemaShare.Kind.MAGNET,
            CinemaShare.inbound("magnet:?xt=urn:btih:abcdef&dn=demo")?.kind)
        assertEquals(CinemaShare.Kind.CLOUD,
            CinemaShare.inbound("https://pan.quark.cn/s/abc123")?.kind)
        val search = CinemaShare.inbound("  流浪地球 2  ")
        assertEquals(CinemaShare.Kind.SEARCH, search?.kind)
        assertEquals("流浪地球 2", search?.target)
        assertNull(CinemaShare.inbound("ftp://example.org/a"))
        val share = CinemaShare.notificationShareText("片名", "第 1 集")
        assertTrue(share.contains("片名") && share.contains("第 1 集"))
        assertFalse(share.contains("http"))
    }

    @Test fun widgetSnapshotsComputeProgressAndLinkState() {
        val history = JSONArray()
            .put(JSONObject().put("identity", "id1").put("vod_name", "测试影片").put("site", "demo"))
        val progress = JSONObject().put("id1", JSONObject()
            .put("line", "主线").put("episode", "第 2 集").put("position", 60_000L).put("duration", 120_000L))
        val normal = WidgetSnapshot.continueState(history, progress)
        assertTrue(normal.hasHistory)
        assertFalse(normal.playing)
        assertEquals("测试影片", normal.title)
        assertEquals("第 2 集", normal.episode)
        assertEquals(50, normal.percent)
        assertTrue("expected 01:00 in '${normal.statusText}'", normal.statusText.contains("01:00") && normal.statusText.contains("50%"))

        val playing = WidgetSnapshot.continueState(history, progress,
            liveTitle = "测试影片", liveEpisode = "第 3 集", livePosition = 30_000L,
            liveDuration = 120_000L, playing = true)
        assertTrue(playing.playing)
        assertEquals("第 3 集", playing.episode)
        assertEquals(25, playing.percent)
        assertTrue(playing.statusText.contains("正在播放"))

        assertFalse(WidgetSnapshot.continueState(JSONArray(), progress).hasHistory)
        assertFalse(WidgetSnapshot.continueState(history, progress, privateMode = true).hasHistory)
        assertEquals(0, WidgetSnapshot.progressPercent(10, 0))
        assertEquals(100, WidgetSnapshot.progressPercent(500, 120))
        assertEquals(0, WidgetSnapshot.progressPercent(-10, 120))
        assertEquals("02:00", WidgetSnapshot.formatClock(120))
        assertEquals("1:02:03", WidgetSnapshot.formatClock(3723))

        val connected = WidgetSnapshot.hubState(true, "已连接 电脑 · 蓝牙 · 3 个站点")
        assertTrue(connected.connected)
        assertEquals("已连接", connected.shortStatus)
        val waiting = WidgetSnapshot.hubState(true, "等待扫码 · 剩余 100 秒")
        assertFalse(waiting.connected)
        assertEquals("等待扫码", waiting.shortStatus)
        val off = WidgetSnapshot.hubState(false, "已连接")
        assertFalse(off.connected)
        assertTrue(off.status.contains("已关闭"))
        val privateLink = WidgetSnapshot.hubState(true, "已连接 测试设备 · 蓝牙 · 3 个站点", privateMode = true)
        assertTrue(privateLink.connected)
        assertEquals("站点联动 · 已连接", privateLink.status)
        assertEquals("站点联动 · 等待扫码", WidgetSnapshot.hubState(true,"等待扫码 · 剩余 100 秒",true).status)
    }

    @Test fun widgetPinQueueMachineHandlesChainingSkipsNonceAndResume() {
        val empty = WidgetPinQueueMachine()
        assertEquals(PinDecisionKind.Idle, empty.start(emptyList(), 0, 1L).kind)
        assertFalse(empty.isActive)
        assertNull(empty.inFlight)

        assertEquals(listOf(PinTarget.CONTINUE, PinTarget.HUB),
            WidgetPinCoordinator.planQueue(0, 0).second)
        assertEquals(listOf(PinTarget.HUB), WidgetPinCoordinator.planQueue(1, 0).second)
        assertEquals(listOf(PinTarget.CONTINUE), WidgetPinCoordinator.planQueue(0, 1).second)
        assertEquals(PinStartKind.AllAlreadyPinned, WidgetPinCoordinator.planQueue(1, 1).first)
        assertEquals(PinStartKind.AllAlreadyPinned,
            WidgetPinCoordinator.planQueue(0, 1, both = false).first)
        assertEquals(listOf(PinTarget.HUB),
            WidgetPinCoordinator.planQueue(1, 0, single = PinTarget.HUB).second)
        assertEquals(listOf(PinTarget.CONTINUE, PinTarget.HUB),
            WidgetPinCoordinator.planQueue(1, 1, forceAdditional = true).second)

        val chain = WidgetPinQueueMachine()
        val first = chain.start(listOf(PinTarget.CONTINUE, PinTarget.HUB), 0, 500L)
        assertEquals(PinDecisionKind.RequestNow, first.kind)
        assertEquals(PinTarget.CONTINUE, first.next)
        assertEquals(1, first.step)
        assertEquals(2, first.total)

        assertEquals(PinDecisionKind.Idle, chain.onPinnedCallback(499L, PinTarget.CONTINUE).kind)
        assertEquals(PinTarget.CONTINUE, chain.inFlight)
        assertEquals(PinDecisionKind.Idle, chain.onPinnedCallback(500L, PinTarget.HUB).kind)
        assertEquals(PinTarget.CONTINUE, chain.inFlight)

        val second = chain.onPinnedCallback(500L, PinTarget.CONTINUE, 0)
        assertEquals(PinDecisionKind.RequestNow, second.kind)
        assertEquals(PinTarget.HUB, second.next)
        assertEquals(2, second.step)
        assertEquals(listOf<PinTarget>(), chain.remaining)

        val done = chain.onPinnedCallback(500L, PinTarget.HUB, 0)
        assertEquals(PinDecisionKind.Complete, done.kind)
        assertNull(chain.inFlight)
        assertTrue(chain.finished)

        val onlyHub = WidgetPinCoordinator.planQueue(1, 0).second
        val skipMachine = WidgetPinQueueMachine()
        assertEquals(PinTarget.HUB, skipMachine.start(onlyHub, 0, 600L).next)
        assertEquals(PinDecisionKind.Complete, skipMachine.onPinnedCallback(600L, PinTarget.HUB).kind)

        val resumeMachine = WidgetPinQueueMachine()
        resumeMachine.start(listOf(PinTarget.CONTINUE, PinTarget.HUB), 2, 700L)
        assertEquals(PinDecisionKind.Idle, resumeMachine.onObservedCount(PinTarget.CONTINUE, 2).kind)
        assertEquals(PinDecisionKind.Idle, resumeMachine.onObservedCount(PinTarget.HUB, 5).kind)
        val resumed = resumeMachine.onObservedCount(PinTarget.CONTINUE, 3, 0)
        assertEquals(PinDecisionKind.RequestNow, resumed.kind)
        assertEquals(PinTarget.HUB, resumed.next)
        assertEquals(PinDecisionKind.Idle, resumeMachine.onObservedCount(PinTarget.CONTINUE, 4).kind)
        assertEquals(PinTarget.HUB, resumeMachine.inFlight)
    }

    @Test fun continueAndHubSnapshotsCarryPosterBadgeAndPrivacySafeFields() {
        val history = JSONArray().put(JSONObject()
            .put("identity", "id1").put("vod_name", "测试影片").put("vod_pic", "https://img.example.org/p.jpg"))
        val progress = JSONObject().put("id1", JSONObject()
            .put("line", "主线").put("episode", "第 2 集").put("position", 60_000L).put("duration", 120_000L))
        val normal = WidgetSnapshot.continueState(history, progress)
        assertTrue(normal.hasHistory)
        assertEquals("https://img.example.org/p.jpg", normal.posterUrl)
        assertEquals("继续观看", normal.badgeText)
        assertEquals("立即续播", normal.actionLabel)
        assertEquals("继续观看", WidgetSnapshot.emptyContinue().badgeText)

        val live = WidgetSnapshot.continueState(history, progress, liveTitle = "测试影片",
            liveEpisode = "第 3 集", livePosition = 20_000L, liveDuration = 120_000L, playing = true)
        assertTrue(live.playing)
        assertEquals("正在播放", live.badgeText)
        assertEquals("暂停", live.actionLabel)

        val privateSnap = WidgetSnapshot.continueState(history, progress, privateMode = true)
        assertFalse(privateSnap.hasHistory)
        assertEquals("", privateSnap.posterUrl)
        assertEquals("", privateSnap.title)

        assertEquals(128 to 192, WidgetSnapshot.posterFitSize(1080, 1620))
        assertEquals(80 to 120, WidgetSnapshot.posterFitSize(80, 120))
        assertEquals(144 to 72, WidgetSnapshot.posterFitSize(4000, 2000))
        assertEquals(0 to 0, WidgetSnapshot.posterFitSize(0, 100))
        assertTrue(WidgetSnapshot.posterFitSize(3000, 3000).first <= 144)

        val connected = WidgetSnapshot.hubState(true, "已连接 电脑 · 蓝牙", hint = "4 个快捷入口")
        assertEquals("connected", connected.badgeKind)
        assertEquals("4 个快捷入口", connected.subtitle)
        val wait = WidgetSnapshot.hubState(true, "等待扫码 · 剩余 90 秒")
        assertEquals("wait", wait.badgeKind)
        assertEquals("等待扫码", wait.shortStatus)
        assertTrue(wait.subtitle.isNotBlank())
        val off = WidgetSnapshot.hubState(false, "已连接")
        assertEquals("off", off.badgeKind)
        val privateHub = WidgetSnapshot.hubState(true, "已连接 电脑 · 蓝牙", privateMode = true)
        assertEquals("站点联动 · 已连接", privateHub.status)
        assertFalse(privateHub.subtitle.contains("蓝牙"))

        val manifest = source("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml",
            "../app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains(".widget.WidgetPinReceiver\" android:exported=\"false\""))
        assertFalse(manifest.contains("\"miuiWidget\""))
        val previewContinue = source("src/main/res/drawable/widget_preview_continue.xml",
            "app/src/main/res/drawable/widget_preview_continue.xml", "../app/src/main/res/drawable/widget_preview_continue.xml")
        assertTrue(previewContinue.contains("android:width=\"196dp\"") && previewContinue.contains("android:height=\"90dp\""))
    }

    @Test fun systemProfileAndManifestDeclareDualWidgets() {
        val hyper = SystemIntegration.profileFrom("OS3.0.2.0", "20260300", "", "Xiaomi", "Xiaomi",
            "23127PN0CC", "16", 36)
        assertTrue(hyper.hyperOs)
        assertFalse(hyper.miui)
        assertTrue(hyper.osLabel.contains("澎湃OS"))
        val miui = SystemIntegration.profileFrom("", "", "V14.0.1", "Xiaomi", "Redmi",
            "M2102", "13", 33)
        assertTrue(miui.miui)
        assertFalse(miui.hyperOs)
        assertTrue(miui.osLabel.contains("MIUI"))
        val native = SystemIntegration.profileFrom("", "", "", "Google", "Google",
            "Pixel 8", "15", 35)
        assertFalse(native.hyperOs)
        assertFalse(native.miui)
        assertTrue(native.osLabel.contains("Android"))
        assertFalse("Do not label every non-Xiaomi OEM as stock Android", native.osLabel.contains("原生"))

        val manifest = source("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml",
            "../app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("POST_PROMOTED_NOTIFICATIONS"))
        assertTrue(manifest.contains("READ_MEDIA_VIDEO"))
        assertTrue(manifest.contains("READ_MEDIA_AUDIO"))
        assertTrue(manifest.contains("READ_MEDIA_IMAGES"))
        assertTrue(manifest.contains("READ_MEDIA_VISUAL_USER_SELECTED"))
        assertTrue(manifest.contains("enableOnBackInvokedCallback=\"true\""))
        assertTrue(manifest.contains(".widget.ContinueWatchingWidgetProvider"))
        assertTrue(manifest.contains(".widget.CinemaHubWidgetProvider"))
        assertTrue(manifest.contains("ContinueWatchingWidgetProvider\" android:exported=\"true\""))
        assertTrue(manifest.contains("CinemaHubWidgetProvider\" android:exported=\"true\""))
        assertTrue(manifest.contains("android.appwidget.action.APPWIDGET_UPDATE"))
        assertTrue(manifest.contains("android.appwidget.provider"))
        assertFalse("miuiWidget=true hides unregistered apps from HyperOS Android Widgets picker", manifest.contains("\"miuiWidget\""))
        assertFalse(manifest.contains(".widgets.WidgetEngine"))
        val continueInfo = source("src/main/res/xml/widget_continue_info.xml",
            "app/src/main/res/xml/widget_continue_info.xml", "../app/src/main/res/xml/widget_continue_info.xml")
        val hubInfo = source("src/main/res/xml/widget_hub_info.xml",
            "app/src/main/res/xml/widget_hub_info.xml", "../app/src/main/res/xml/widget_hub_info.xml")
        assertTrue(continueInfo.contains("appwidget-provider") && continueInfo.contains("resizeMode") && continueInfo.contains("previewImage"))
        assertTrue(hubInfo.contains("appwidget-provider") && hubInfo.contains("resizeMode") && hubInfo.contains("previewImage"))
        assertTrue(source("src/main/res/values-night/colors.xml",
            "app/src/main/res/values-night/colors.xml", "../app/src/main/res/values-night/colors.xml")
            .contains("widget_bg"))
        assertNotNull(source("src/main/res/layout/widget_continue.xml",
            "app/src/main/res/layout/widget_continue.xml", "../app/src/main/res/layout/widget_continue.xml"))
        assertNotNull(source("src/main/res/layout/widget_hub.xml",
            "app/src/main/res/layout/widget_hub.xml", "../app/src/main/res/layout/widget_hub.xml"))
    }
}
