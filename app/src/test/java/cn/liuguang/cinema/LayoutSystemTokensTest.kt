package cn.liuguang.cinema

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.liuguang.cinema.data.LayoutMode
import cn.liuguang.cinema.ui.FocusAnchor
import cn.liuguang.cinema.ui.Layout
import cn.liuguang.cinema.ui.LiveBackAction
import cn.liuguang.cinema.ui.TV_DEFAULT_FONT_BOOST
import cn.liuguang.cinema.ui.TvFocusMemory
import cn.liuguang.cinema.ui.UiControlMetrics
import cn.liuguang.cinema.ui.UiRadius
import cn.liuguang.cinema.ui.UiSpacing
import cn.liuguang.cinema.ui.UiTypeSpec
import cn.liuguang.cinema.ui.Drawer
import cn.liuguang.cinema.ui.episodeDrawerPlan
import cn.liuguang.cinema.ui.episodeShelfFocusPosition
import cn.liuguang.cinema.ui.liveBackAction
import cn.liuguang.cinema.ui.playbackDrawerAutoFocus
import cn.liuguang.cinema.ui.tvEpisodePageTarget
import cn.liuguang.cinema.ui.liveFocusBucket
import cn.liuguang.cinema.ui.liveStationOkPlays
import cn.liuguang.cinema.ui.playerTopOverlayPlan
import cn.liuguang.cinema.ui.transportVisibleCount
import cn.liuguang.cinema.ui.phoneCategoryBarTopPx
import cn.liuguang.cinema.ui.TvSearchLeftRoute
import cn.liuguang.cinema.ui.sheetDialogMaxWidth
import cn.liuguang.cinema.ui.shouldInterceptFeedBackToTop
import cn.liuguang.cinema.ui.tvSearchLeftRoute
import cn.liuguang.cinema.ui.syncedTvEpisodeIndex
import cn.liuguang.cinema.ui.tabletDockSpace
import cn.liuguang.cinema.ui.tvBarHeight
import cn.liuguang.cinema.ui.tvTopBarInset
import cn.liuguang.cinema.ui.tvTopBarTopOffset
import cn.liuguang.cinema.ui.wrapKeyTarget
import java.util.Collections
import java.util.concurrent.CountDownLatch
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LayoutSystemTokensTest {
    @Test fun tokenTokensReadGeometryAndTypeWithSafeFallbacks() {
        val json = JSONObject(
            """
            {
              "geometry": {
                "SpaceTiny": 6, "SpaceMedium": 20, "RadiusCard": 16, "RadiusControl": 10,
                "PrimaryButtonHeight": 40, "SecondaryButtonHeight": 56, "ListRowHeight": 58, "IconButtonSize": 52
              },
              "type": { "Body": { "size": 17, "line": 25 } }
            }
            """.trimIndent()
        )
        val spacing = UiSpacing.fromTokens(json)
        assertEquals(6.dp, spacing.tiny)
        assertEquals(20.dp, spacing.medium)
        assertEquals(12.dp, spacing.small) // falls back to default for missing key

        val radius = UiRadius.fromTokens(json)
        assertEquals(16.dp, radius.card)
        assertEquals(10.dp, radius.control)

        val metrics = UiControlMetrics.fromTokens(json)
        assertEquals(48.dp, metrics.actionMinHeight) // 40 floored to accessible 48 minimum
        assertEquals(56.dp, metrics.tagMinHeight)
        assertTrue(metrics.entryMinHeight >= 58.dp)

        assertEquals(17, UiTypeSpec.tokenSize(json, "Body", 15))
        assertEquals(15, UiTypeSpec.tokenSize(json, "MissingRole", 15))
        assertEquals(UiSpacing.Default, UiSpacing.fromGeometry(null))

        val bad = JSONObject("""{"geometry":{"SpaceTiny":0,"SpaceMedium":-4}}""")
        assertEquals(4.dp, UiSpacing.fromGeometry(bad).tiny)
        assertEquals(16.dp, UiSpacing.fromGeometry(bad).medium)
    }

    @Test fun threeModeOverscanFontAndMetricsStayBoundedWithoutDoubleBoost() {
        val tvRail = Layout(1280.dp, 720.dp, LayoutMode.Tv, false, "中")
        val tvSmall = Layout(500.dp, 480.dp, LayoutMode.Tv, false, "中")
        val tablet = Layout(1000.dp, 700.dp, LayoutMode.Tablet, false, "中")
        val phone = Layout(390.dp, 840.dp, LayoutMode.Phone, false, "中")

        assertFalse(tvSmall.rail)
        assertEquals(16.dp, tvSmall.safeTv) // tv && !rail must still have non-zero overscan
        assertTrue(tvRail.safeTv >= 24.dp && tvRail.safeTv <= 64.dp)
        assertEquals(0.dp, tablet.safeTv)
        assertEquals(0.dp, phone.safeTv)
        assertTrue(tvRail.edge >= 16.dp && phone.edge >= 12.dp)

        assertTrue(TV_DEFAULT_FONT_BOOST > 1f)
        val scaleTv = UiTypeSpec.effectiveFontScale(1f, true)
        assertEquals(TV_DEFAULT_FONT_BOOST, scaleTv, 1e-5f)
        // Base TextStyle stays 15sp (no +4sp additive bump on top of the 1.18 density boost).
        assertEquals(15.sp, UiTypeSpec.fontSize(15, true))
        assertEquals(22.sp, UiTypeSpec.lineHeight(22, true))
        val effectiveBodySp = 15f * scaleTv
        assertTrue(effectiveBodySp in 16f..18.5f) // ~17.7sp, not (15+4)*1.18 = 22.42sp
        assertEquals(1f, UiTypeSpec.effectiveFontScale(1f, false), 1e-5f)
        assertEquals(15.sp, UiTypeSpec.fontSize(15, false))

        val metrics = UiControlMetrics.Default
        assertTrue(metrics.actionMinHeight >= 48.dp && metrics.tagMinHeight >= 48.dp && metrics.entryMinHeight >= 64.dp)
    }

    @Test fun tvTopBarInsetAndTabletDockSpaceAreUniformAndNonDuplicated() {
        for (layout in listOf(Layout(1280.dp, 720.dp, LayoutMode.Tv, false, "中"),
                             Layout(960.dp, 540.dp, LayoutMode.Tv, false, "中"),
                             Layout(500.dp, 480.dp, LayoutMode.Tv, false, "中"))) {
            assertEquals(layout.tvBarHeight + layout.tvTopBarTopOffset, layout.tvTopBarInset)
            assertTrue(layout.tvTopBarTopOffset >= 6.dp)
            assertTrue(layout.tvTopBarInset > layout.tvBarHeight)
            assertTrue(layout.tvBarHeight >= 72.dp)
        }

        assertEquals(0.dp, tabletDockSpace(false, 96.dp))
        assertEquals(0.dp, tabletDockSpace(false, 0.dp))
        assertEquals(96.dp, tabletDockSpace(true, 96.dp))
        assertEquals(80.dp, tabletDockSpace(true, 0.dp, fallback = 80.dp))
    }

    @Test fun focusMemoryStoresRecallsLruEvictsAndResolvesPreciseFallback() {
        val memory = TvFocusMemory(capacity = 3)
        memory.remember("home", "film-A", 0, "shelf-main")
        memory.remember("live", "ch-12", 11, "group-news")
        memory.remember("search", "result-9", 9)

        val anchor = memory.recall("live")!!
        assertEquals(FocusAnchor("ch-12", 11, "group-news"), anchor)
        assertEquals("ch-12", memory.recall("live")!!.itemKey) // touch MRU

        // Touch home again, then insert a fourth bucket: least-recently used ("search") evicts.
        memory.remember("home", "film-A", 2, "shelf-main")
        memory.remember("detail", "ep-3", 2)
        assertEquals(3, memory.size)
        assertNull(memory.recall("search"))
        assertNotNull(memory.recall("live"))
        assertEquals(2, memory.recall("home")!!.index)

        // Exact key match wins even when stored index is stale; otherwise index clamps (precise fallback).
        assertEquals(1, TvFocusMemory.resolveAnchorIndex(FocusAnchor("item-B", 99), listOf("item-A", "item-B")))
        assertEquals(2, TvFocusMemory.resolveAnchorIndex(FocusAnchor("missing", 8), listOf("a", "b", "c")))
        assertEquals(0, TvFocusMemory.resolveAnchorIndex(FocusAnchor("missing", 0), listOf("a", "b")))
        assertEquals(1, TvFocusMemory.resolveAnchorIndex(null, listOf("a", "b"), defaultIndex = 1))
        assertEquals(-1, TvFocusMemory.resolveAnchorIndex(anchor, emptyList()))
        assertEquals(2, memory.resolveIndex("home", listOf("x", "y", "film-A"), defaultIndex = 0))

        memory.clear("home")
        assertNull(memory.recall("home"))
        memory.clearAll()
        assertEquals(0, memory.size)
        assertSame(TvFocusMemory.shared, TvFocusMemory.shared)
    }

    @Test fun phoneCategoryBarOffsetMatchesGridSpacerWithoutTwelveDpDrift() {
        val heroPx = 800
        val navPx = 120
        val gapPx = 14 // matches LazyVerticalGrid verticalArrangement 14.dp slot spacing

        // Before scrolling, floating bar top equals exact spacer top (hero bottom + grid spacing).
        val restTop = phoneCategoryBarTopPx(true, heroPx, navPx, gapPx, 0, 0)
        assertEquals(heroPx + gapPx, restTop)
        assertEquals(gapPx, restTop - heroPx)

        // During unpinned scroll floating bar tracks spacer 1:1 (zero overlap).
        for (offset in listOf(0, 50, 200, 450)) {
            assertEquals(heroPx + gapPx - offset, phoneCategoryBarTopPx(true, heroPx, navPx, gapPx, 0, offset))
        }
        // Pinned position sits flush below HomeBar and never rises above it.
        assertEquals(navPx, phoneCategoryBarTopPx(true, heroPx, navPx, gapPx, 0, heroPx + gapPx - navPx))
        assertEquals(navPx, phoneCategoryBarTopPx(true, heroPx, navPx, gapPx, 0, heroPx + gapPx))
        assertEquals(navPx, phoneCategoryBarTopPx(false, heroPx, navPx, gapPx, 0, 0))
        assertEquals(navPx, phoneCategoryBarTopPx(true, heroPx, navPx, gapPx, 2, 10))

        var previous = Int.MAX_VALUE
        for (offset in 0..900 step 7) {
            val top = phoneCategoryBarTopPx(true, heroPx, navPx, gapPx, 0, offset)
            assertTrue(top <= previous && top >= navPx)
            previous = top
        }
    }

    @Test fun tvHomeBucketFocusMemoryRestoresExactCardAcrossShelfRefresh() {
        val memory = TvFocusMemory(capacity = 8)
        val bucket = "home:repo-hash-1"
        memory.remember(bucket, "film-42", 7, "site:action")

        // Shelf refreshed/reordered: exact identity match moves to new position rather than top.
        val refreshedIds = listOf("film-1", "film-42", "film-7")
        assertEquals(1, memory.resolveIndex(bucket, refreshedIds, defaultIndex = 0))

        // Category lookup from sectionKey resolves original shelf index.
        val categories = listOf("all", "action", "comedy")
        val section = memory.recall(bucket)!!.sectionKey.removePrefix("site:")
        assertEquals(1, categories.indexOf(section))

        // Anchor item removed from shelf -> nearest index fallback inside bounds, never -1/out-of-range.
        memory.remember(bucket, "gone", 12, "site:action")
        val fallback = memory.resolveIndex(bucket, listOf("a", "b"), defaultIndex = 0)
        assertTrue(fallback in 0..1)

        // Different site uses a separate bucket and does not clobber home focus.
        memory.remember("home:repo-hash-2", "other-9", 1, "site:all")
        assertEquals("gone", memory.recall(bucket)!!.itemKey)
    }

    @Test fun detailEpisodeSyncAndFocusMemoryNeverDivergeFromPlaybackIndex() {
        assertEquals(6, syncedTvEpisodeIndex(10, 6))
        assertEquals(9, syncedTvEpisodeIndex(10, 99))
        assertEquals(0, syncedTvEpisodeIndex(10, -3))
        assertEquals(0, syncedTvEpisodeIndex(0, 4))
        assertEquals(7, syncedTvEpisodeIndex(10, 3, preferredIndex = 7))
        assertEquals(9, syncedTvEpisodeIndex(10, 3, preferredIndex = 50))

        val memory = TvFocusMemory(capacity = 8)
        val bucket = "detail:film-identity-1"
        // User focused episode index 5 (第6集) then opened player and switched to index 8 (第9集).
        memory.remember(bucket, "ep:第6集", 5, "episodes")
        val episodeNames = (1..12).map { "ep:第${it}集" }
        // Synced target index follows real playback state.index = 8, never stale choice 5.
        val playingIndex = 8
        val syncedFocus = syncedTvEpisodeIndex(episodeNames.size, playingIndex, preferredIndex = playingIndex)
        assertEquals(8, syncedFocus)
        assertEquals(8, episodeNames.indexOfFirst { it == "ep:第9集" })

        // Button anchor recall roundtrip (for non-episode focus paths).
        memory.remember(bucket, "tool:Sources", 0, "Sources")
        val recalled = memory.recall(bucket)!!
        assertEquals("tool:Sources", recalled.itemKey)
        assertEquals("Sources", recalled.sectionKey)
        assertTrue(UiSpacing.Default.small >= 12.dp)
    }

    @Test fun landscapePlayerTopOverlaysNeverOverlapShareTopBarOrCutout() {
        for (width in listOf(480f, 568f, 640f, 800f, 960f, 1280f)) {
            for (compact in listOf(true, false)) {
                for (controls in listOf(true, false)) {
                    val shareVisible = controls
                    val plan = playerTopOverlayPlan(width, compact, controls, shareVisible)
                    // Status stack always starts below top control bar when controls are shown.
                    assertTrue(plan.stackTopDp >= plan.topBarBottomDp)
                    if (controls) assertTrue(plan.stackTopDp >= 60f) else assertEquals(10f, plan.stackTopDp)
                    if (shareVisible) {
                        // Column right edge = innerW - sideMargin; share left edge = innerW - (end + button).
                        val shareLeftFromEnd = plan.shareEndDp + plan.shareButtonDp
                        assertTrue(plan.sideMarginDp >= shareLeftFromEnd + 8f)
                        assertTrue(plan.sideMarginDp * 2 < width)
                    } else assertEquals(16f, plan.sideMarginDp)
                }
            }
        }
    }

    @Test fun transportOverflowKeepsPriorityPrefixAndReservesMoreButton() {
        // Widths in priority order: [选集100, 画质80, 倍速70, 字幕70, 弹幕60].
        val widths = listOf(100, 80, 70, 70, 60)
        // Narrow strip: must leave room for More button (50px) + gaps (4px) and never overflow.
        val narrow = transportVisibleCount(widths, maxWidth = 170, gapPx = 4, moreWidth = 50)
        assertTrue(narrow in 0 until widths.size)
        val shownSum = widths.take(narrow).sum() + (narrow) * 4 + 50 // narrow items + n gaps + more gap
        assertTrue(shownSum <= 170)
        // Wide strip shows every item and no overflow needed.
        assertEquals(widths.size, transportVisibleCount(widths, maxWidth = 600, gapPx = 4, moreWidth = 50))
        assertEquals(0, transportVisibleCount(emptyList(), 400, 4, 50))
        assertEquals(0, transportVisibleCount(widths, 0, 4, 50))
    }

    @Test fun sheetDialogWidthsAndMultiListBackOwnershipAreBounded() {
        assertEquals(760.dp, sheetDialogMaxWidth(tv = true, rail = true))
        assertEquals(620.dp, sheetDialogMaxWidth(tv = false, rail = true))
        assertEquals(640.dp, sheetDialogMaxWidth(tv = false, rail = false))
        assertTrue(sheetDialogMaxWidth(tv = true, rail = true) < 960.dp) // never full-width stretch on TV

        // Back-to-top only fires for the list owning focus, never parallel lists that merely set onTop.
        assertTrue(shouldInterceptFeedBackToTop(true, true, true, false, true, true, false))
        assertFalse(shouldInterceptFeedBackToTop(true, true, true, false, true, false, false))
        assertTrue(shouldInterceptFeedBackToTop(true, true, true, false, true, false, true)) // held loading viewport
        assertFalse(shouldInterceptFeedBackToTop(true, true, true, true, true, true, true))  // IME open
        assertFalse(shouldInterceptFeedBackToTop(true, true, true, false, false, true, false)) // not scrolled
        assertFalse(shouldInterceptFeedBackToTop(true, true, false, false, true, true, false)) // child owns Back
        assertFalse(shouldInterceptFeedBackToTop(false, true, true, false, true, true, false))
    }

    @Test fun tvSearchLeftKeyRoutesInputSuggestionsToKeypadAndResultsToScope() {
        assertEquals(TvSearchLeftRoute.KeypadField, tvSearchLeftRoute(inputMode = true, firstColumn = true))
        assertEquals(TvSearchLeftRoute.ScopeChip, tvSearchLeftRoute(inputMode = false, firstColumn = true))
        assertEquals(TvSearchLeftRoute.Stay, tvSearchLeftRoute(inputMode = true, firstColumn = false))
        assertEquals(TvSearchLeftRoute.Stay, tvSearchLeftRoute(inputMode = false, firstColumn = false))
    }

    @Test fun focusMemoryConcurrentReadsWritesNeverExceedBoundOrCorrupt() {
        val memory = TvFocusMemory(capacity = 16)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val latch = CountDownLatch(1)
        val threads = (0 until 8).map { t ->
            Thread {
                latch.await()
                try {
                    for (i in 0 until 500) {
                        val b = "bucket-${(i + t) % 24}"
                        memory.remember(b, "item-${t * 500 + i}", i % 40, "sec-${i % 3}")
                        val recalled = memory.recall(b)
                        if (recalled != null) assertTrue(recalled.index in 0 until 40)
                    }
                } catch (e: Throwable) { errors.add(e) }
            }.apply { start() }
        }
        latch.countDown()
        threads.forEach { it.join(5_000L) }
        assertTrue("concurrency errors: $errors", errors.isEmpty())
        assertTrue(memory.size <= 16)
    }

    @Test fun liveTvConfirmAndBackMappingsSeparatePreviewFromPlayback() {
        // TV dual-pane OK uniformly plays the focused station; non-split OK opens single guide.
        assertTrue(liveStationOkPlays(tv = true, split = true))
        assertFalse(liveStationOkPlays(tv = true, split = false))
        assertFalse(liveStationOkPlays(tv = false, split = true))
        assertFalse(liveStationOkPlays(tv = false, split = false))

        // Split-pane focus preview never leaves a pending selection that eats Back.
        assertEquals(LiveBackAction.None, liveBackAction(search = false, hasSelection = false, dual = true))
        assertEquals(LiveBackAction.None, liveBackAction(search = false, hasSelection = false, dual = false))
        assertEquals(LiveBackAction.ExitSearch, liveBackAction(search = true, hasSelection = false, dual = true))
        assertEquals(LiveBackAction.ExitSearch, liveBackAction(search = true, hasSelection = true, dual = true))
        // Non-split single guide closes before exiting search and restores the station focus.
        assertEquals(LiveBackAction.CloseGuide, liveBackAction(search = false, hasSelection = true, dual = false))
        assertEquals(LiveBackAction.CloseGuide, liveBackAction(search = true, hasSelection = true, dual = false))

        assertEquals("live:src-1", liveFocusBucket("src-1"))
        assertEquals("", liveFocusBucket(""))
    }

    @Test fun liveFocusMemoryRestoresChannelAndGroupAcrossPlayerAndGuideReturns() {
        val memory = TvFocusMemory(capacity = 8)
        val bucket = liveFocusBucket("srcA")
        memory.remember(bucket, "ch-20", 20, "新闻")
        memory.remember("live:srcB", "other-ch", 1, "全部")

        // Playlist refreshed/reordered: exact key match wins instead of stale index or top item.
        val refreshed = (0 until 30).map { "ch-$it" }.filter { it != "ch-20" }.toMutableList().apply { add(25, "ch-20") }
        assertEquals(25, memory.resolveIndex(bucket, refreshed))
        assertNotEquals(0, memory.resolveIndex(bucket, refreshed))

        // Group stored in sectionKey restores original group before resolving the channel.
        val anchor = memory.recall(bucket)!!
        assertEquals("新闻", anchor.sectionKey)
        val newsGroup = listOf("全部", "收藏", "新闻", "电影")
        assertEquals(2, newsGroup.indexOf(anchor.sectionKey))

        // Anchor temporarily filtered out (e.g. group/favorites filter): index fallback stays in bounds.
        val filteredKeys = listOf("ch-1", "ch-2", "ch-3")
        val fallback = memory.resolveIndex(bucket, filteredKeys, defaultIndex = 0)
        assertTrue(fallback in filteredKeys.indices)

        // Per-source buckets stay isolated and blank buckets are ignored.
        assertEquals("other-ch", memory.recall("live:srcB")!!.itemKey)
        memory.remember("", "ignored", 0)
        assertNull(memory.recall(""))
    }

    @Test fun liveStationWrapConfigWrapsFocusBothWaysWithoutMutatingSelection() {
        val count = 6
        // Symmetric wrap at both ends; boundary indices 1 and count-2 do not wrap.
        assertEquals(5, wrapKeyTarget(Key.DirectionUp, 0, count, horizontal = false, wrapStart = true, wrapEnd = true))
        assertEquals(0, wrapKeyTarget(Key.DirectionDown, count - 1, count, horizontal = false, wrapStart = true, wrapEnd = true))
        assertNull(wrapKeyTarget(Key.DirectionUp, 1, count, horizontal = false, wrapStart = true, wrapEnd = true))
        assertNull(wrapKeyTarget(Key.DirectionDown, count - 2, count, horizontal = false, wrapStart = true, wrapEnd = true))
        assertNull(wrapKeyTarget(Key.DirectionUp, 0, 1, horizontal = false, wrapStart = true, wrapEnd = true))
    }

    @Test fun tvEpisodePagingFocusIndexClampsToRowsAndInitialCellBeatsToolbar() {
        assertEquals(51, tvEpisodePageTarget(current = 45, direction = 1, visibleCount = 6, total = 100))
        assertEquals(39, tvEpisodePageTarget(current = 45, direction = -1, visibleCount = 6, total = 100))
        assertEquals(99, tvEpisodePageTarget(current = 97, direction = 1, visibleCount = 6, total = 100))
        assertEquals(99, tvEpisodePageTarget(current = 99, direction = 1, visibleCount = 6, total = 100))
        assertEquals(0, tvEpisodePageTarget(current = 2, direction = -1, visibleCount = 6, total = 100))
        assertEquals(0, tvEpisodePageTarget(current = 0, direction = -1, visibleCount = 6, total = 100))
        assertEquals(46, tvEpisodePageTarget(current = 45, direction = 1, visibleCount = 0, total = 100))
        assertEquals(45, tvEpisodePageTarget(current = 45, direction = 0, visibleCount = 6, total = 100))
        assertEquals(0, tvEpisodePageTarget(current = 5, direction = 1, visibleCount = 6, total = 0))
        assertEquals(0, tvEpisodePageTarget(current = -4, direction = -1, visibleCount = 3, total = 10))

        // Position inside the rendered page resolves to a real episode cell source index, never a toolbar slot.
        val pageTwo = (60 until 90).toList()
        assertEquals(6, episodeShelfFocusPosition(pageTwo, current = 66))
        assertEquals(66, pageTwo[episodeShelfFocusPosition(pageTwo, current = 66)])
        assertEquals(0, episodeShelfFocusPosition(pageTwo, current = -1))
        assertEquals(60, pageTwo[episodeShelfFocusPosition(pageTwo, current = -1)])
        assertEquals(0, episodeShelfFocusPosition(listOf(7, 8), current = 7))
        assertEquals(-1, episodeShelfFocusPosition(emptyList(), current = 3))
        assertNull(pageTwo.getOrNull(episodeShelfFocusPosition(emptyList(), 3)))
    }

    @Test fun episodeDrawerBranchesKeepLiveVideoAudioSectionsExclusive() {
        val live = episodeDrawerPlan(live = true, audio = false, lineCount = 3, stationCount = 40)
        assertFalse(live.showVideoChoices)
        assertTrue(live.showLineTags)
        assertTrue(live.showChannelSearch)
        assertTrue(live.showChannels)
        assertFalse(live.showAudioEpisodes)

        val fewChannels = episodeDrawerPlan(live = true, audio = false, lineCount = 2, stationCount = 4)
        assertFalse(fewChannels.showChannelSearch)
        assertTrue(fewChannels.showChannels)
        assertTrue(fewChannels.showLineTags)

        val noStations = episodeDrawerPlan(live = true, audio = false, lineCount = 2, stationCount = 0)
        assertFalse(noStations.showChannels)
        assertFalse(noStations.showChannelSearch)
        assertTrue(noStations.showAudioEpisodes)
        assertFalse(noStations.showVideoChoices)

        val video = episodeDrawerPlan(live = false, audio = false, lineCount = 3, stationCount = 0)
        assertTrue(video.showVideoChoices)
        assertFalse(video.showLineTags)
        assertFalse(video.showChannels)
        assertFalse(video.showAudioEpisodes)

        val audio = episodeDrawerPlan(live = false, audio = true, lineCount = 2, stationCount = 0)
        assertFalse(audio.showVideoChoices)
        assertTrue(audio.showLineTags)
        assertFalse(audio.showChannels)
        assertTrue(audio.showAudioEpisodes)

        for (isLive in listOf(false, true)) for (isAudio in listOf(false, true))
            for (lines in listOf(0, 1, 4)) for (stations in listOf(0, 1, 9, 50)) {
                val plan = episodeDrawerPlan(isLive, isAudio, lines, stations)
                assertEquals("one primary episode section", 1, plan.primarySectionCount)
                assertTrue(!plan.showChannelSearch || plan.showChannels)
                assertTrue(!plan.showLineTags || !plan.showVideoChoices)
            }

        // TV auto-focus enters the focus group for list drawers, never for episode/video/more drawers that own focus.
        for (menu in listOf(Drawer.Tracks, Drawer.Info, Drawer.Queue, Drawer.Sources, Drawer.Text))
            assertTrue(playbackDrawerAutoFocus(true, menu, audio = menu == Drawer.Text, openDrawer = menu))
        assertFalse(playbackDrawerAutoFocus(true, Drawer.Text, audio = false, openDrawer = Drawer.Text))
        for (menu in listOf(Drawer.More, Drawer.Speed, Drawer.Video, Drawer.Timing, Drawer.Match, Drawer.Episodes))
            assertFalse(playbackDrawerAutoFocus(true, menu, audio = false, openDrawer = menu))
        assertFalse(playbackDrawerAutoFocus(false, Drawer.Tracks, audio = false, openDrawer = Drawer.Tracks))
        assertFalse(playbackDrawerAutoFocus(true, Drawer.Tracks, audio = false, openDrawer = Drawer.More))
    }
}
