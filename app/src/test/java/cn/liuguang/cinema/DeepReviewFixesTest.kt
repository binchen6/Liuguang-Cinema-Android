package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.player.UserSeekProgress
import cn.liuguang.cinema.player.isIndirectResolvedStream
import cn.liuguang.cinema.player.planProgressCommit
import cn.liuguang.cinema.player.retryShouldOpenDirect
import cn.liuguang.cinema.player.MANUAL_RETRY_RECOVER_EMPTY
import cn.liuguang.cinema.widget.PinDecisionKind
import cn.liuguang.cinema.widget.PinTarget
import cn.liuguang.cinema.widget.WidgetPinQueueMachine
import cn.liuguang.cinema.widget.pinIssuedAccepted
import cn.liuguang.cinema.widget.shouldExpireWidgetPinStep
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class DeepReviewFixesTest {
    private fun source(vararg paths: String): String =
        paths.map(::File).firstOrNull(File::exists)?.readText(Charsets.UTF_8)
            ?: error("Missing source: " + paths.joinToString())

    private fun realTimeoutFailure(): Throwable = runCatching {
        kotlinx.coroutines.runBlocking { withTimeout(5L) { delay(500L) } }
    }.exceptionOrNull()!!

    private val routeSite = Site("https://catalog.example/repo", "test", "源", 4, "https://catalog.example/api")
    private val routeLines = listOf(
        Line("原线路", listOf(Episode("第2集", "id-2"))),
        Line("错集", listOf(Episode("第1集", "wrong"))),
        Line("备用A", listOf(Episode("第2集", "alt-a"))),
        Line("备用B", listOf(Episode("第2集", "alt-b"))),
        Line("备用C", listOf(Episode("第2集", "alt-c")))
    )
    private val routeItem = Playback(Film(routeSite.hash, "show", "测试", lines = routeLines))

    @Test fun h1ProbeStopErrorsRethrowOriginalFailureInsteadOfCandidateError() = runBlocking {
        val candidates = listOf<Throwable>(
            SitePlaybackInteractionException(routeSite, routeItem, "{}", false),
            BiliPermissionProblem("权限受限", expired = false),
            DirectoryGapProblem(DirectoryGap.MISSING_PLAYER)
        )
        for (candidateFailure in candidates) {
            val original = EmptyPlaybackAddress()
            val visited = mutableListOf<Int>()
            val thrown = try {
                resolveSameEpisode(routeItem, routeSite, true, {}) { value ->
                    visited += value.line
                    if (value === routeItem) throw original
                    if (value.line == 3) throw candidateFailure
                    delay(2_000)
                    value.copy(stream = "https://cdn.example/slow.mp4", resolvedIndex = value.index)
                }
                null
            } catch (t: Throwable) { t }
            assertTrue("must rethrow original EmptyPlaybackAddress, not candidate $candidateFailure (got $thrown)",
                thrown is EmptyPlaybackAddress && thrown.message == original.message)
        }

        // Caller budget / lane queue timeout keeps healthy shared session, while session RPC timeout closes it.
        val tce = realTimeoutFailure()
        assertTrue(shouldRetainSession(false, tce, connectionAlive = true, callerTimeout = true))
        assertFalse(shouldRetainSession(false, tce, connectionAlive = true, callerTimeout = false))
        assertFalse(shouldRetainSession(false, tce, connectionAlive = false, callerTimeout = true))
        assertFalse(shouldRetainSession(false, DirectorySessionCallTimeoutException(), callerTimeout = true))
        assertTrue(shouldRetainSession(false, CancellationException("caller switched line")))
    }

    @Test fun m1IsWarmIsLockFreeAndQueueAndCallerBudgetNeverDestroySession() {
        val src = source("src/main/java/cn/liuguang/cinema/catalog/DirectorySessions.kt",
            "app/src/main/java/cn/liuguang/cinema/catalog/DirectorySessions.kt",
            "../app/src/main/java/cn/liuguang/cinema/catalog/DirectorySessions.kt")
        val warmBody = src.substringAfter("fun isWarm(").substringBefore("fun clear(")
        assertFalse(warmBody.contains("synchronized"))
        assertTrue(warmBody.contains("warmSnapshot"))
        assertFalse(src.contains("it.open(); live"))
        assertFalse(src.contains("live.remove(previous.token)?.close()"))
        assertFalse(src.contains("live.remove(key)?.close()"))
        assertTrue(src.contains("connection.open()"))

        // makeRoomForSessions evicts LRU idle entry cleanly and defers close outside the map lock.
        val live = linkedMapOf<String, String>()
        repeat(4) { live["t$it"] = "k$it" }
        val toClose = mutableListOf<String>()
        synchronized(live) {
            assertTrue(makeRoomForSessions(live, 4, token = { "t" + it.substring(1) }, alive = { true }, idle = { true }) { evicted ->
                toClose += evicted
            })
        }
        assertEquals(listOf("k0"), toClose)
        assertEquals(setOf("k1", "k2", "k3"), live.values.toSet())
    }

    @Test fun m2GlobalSlotsIncludeScriptsAndColdRetryGatedToSmallFanOut() = runBlocking {
        val slots = Semaphore(3)
        val scriptSlots = Semaphore(2)
        val activeTotal = java.util.concurrent.atomic.AtomicInteger()
        val peakTotal = java.util.concurrent.atomic.AtomicInteger()
        val activeScript = java.util.concurrent.atomic.AtomicInteger()
        val peakScript = java.util.concurrent.atomic.AtomicInteger()
        coroutineScope {
            repeat(18) { index ->
                launch {
                    withSearchConcurrencyPermits(slots, scriptSlots, script = index % 2 == 0) {
                        val total = activeTotal.incrementAndGet()
                        peakTotal.updateAndGet { maxOf(it, total) }
                        if (index % 2 == 0) {
                            val cur = activeScript.incrementAndGet()
                            peakScript.updateAndGet { maxOf(it, cur) }
                        }
                        try { delay(15) } finally {
                            activeTotal.decrementAndGet()
                            if (index % 2 == 0) activeScript.decrementAndGet()
                        }
                    }
                }
            }
        }
        assertTrue(peakTotal.get() <= 3)
        assertTrue(peakScript.get() <= 2)
        assertTrue(peakTotal.get() >= 2)

        val page: CatalogPage? = null
        assertTrue(allowColdSearchRetry(page, false, 1, true, false, false, false, false, false, 2))
        assertFalse(allowColdSearchRetry(page, false, 1, true, false, false, false, false, false, 3))
        assertFalse(allowColdSearchRetry(page, false, 1, true, true, false, false, false, false, 2))
    }

    @Test fun h2AckCursorPureTransitions() {
        val c = PhoneSyncAckCursor("c0")
        c.recordPageSent("c1")
        assertEquals("c0", c.ackedCursor)
        assertEquals("c1", c.sentCursor)
        val persisted = c.confirmNextPeerFrame()
        assertEquals("c1", persisted)
        assertEquals("c1", c.ackedCursor)
        assertNull(c.confirmNextPeerFrame())
        c.recordPageSent("c2")
        assertEquals("c1", c.ackedCursor)
        assertEquals("c2", c.confirmDone())
    }

    @Test fun h3InviteExpiryOnlyGatesPreAuthWindowAndGuardStillBoundsSession() {
        val now = 10_000L
        assertTrue(phoneSyncListenWindowOpen(guardAlive = true, nowMs = now + 1, inviteExpiresAt = now, authenticatedOnce = true))
        assertFalse(phoneSyncListenWindowOpen(guardAlive = true, nowMs = now + 1, inviteExpiresAt = now, authenticatedOnce = false))
        assertFalse(phoneSyncListenWindowOpen(guardAlive = false, nowMs = now - 1, inviteExpiresAt = now, authenticatedOnce = true))
        assertTrue(phoneSyncShouldReconnect(IOException("drop"), reconnects = 0, maxReconnects = 1, guardAlive = true))
        assertFalse(phoneSyncShouldReconnect(IOException("drop"), reconnects = 1, maxReconnects = 1, guardAlive = true))
        assertFalse(phoneSyncShouldReconnect(SecurityException("bad proof"), reconnects = 0, maxReconnects = 1, guardAlive = true))

        var fakeNow = 50_000L
        val guard = PhoneSyncSessionGuard("s".repeat(32), deadlineMs = 60_000L, isCurrentFn = { true }, clock = { fakeNow })
        assertTrue(guard.alive())
        fakeNow = 95_000L // past initial 60s deadline AND past invite expiry, but inside revised sessionWindow deadline
        guard.reviseDeadline(140_000L)
        assertTrue(guard.alive() && phoneSyncListenWindowOpen(guard.alive(), fakeNow, 60_000L, authenticatedOnce = true))
        fakeNow = 141_000L
        assertFalse(guard.alive())
    }

    @Test fun m5DeferredLibraryInternalCeDropsOnlyThatRowAndNeverBreaksSiblings() = runBlocking {
        val base = "https://example.org/repo"
        val rows = (1..5).map { SyncRow(REPOS, "$base-$it.json", it.toLong(), title = "仓$it") }
        val library = PhoneSyncDeferredLibrary(fetchBudgetMs = 5_000L)
        library.record(rows)
        val tce = realTimeoutFailure()
        val appended = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun repo(url: String) = Repository(url, "R", JSONObject().put("vod", "[]"), emptyList(), emptyList())

        var pendingBookmarks = 2
        val result = library.finish(
            existingAddresses = { appended.toSet() },
            fetch = { row -> repo(row.id) },
            fetchMany = { row ->
                if (row.id.endsWith("-2.json") || row.id.endsWith("-4.json")) {
                    delay(20)
                    throw tce
                }
                delay(40)
                listOf(repo(row.id))
            },
            append = { repos, check -> check(); appended += repos.map { linkAddress(it.origin) }; repos.size },
            applyBookmarks = {
                val appliedNow = pendingBookmarks
                pendingBookmarks = 0
                PhoneSyncMergeResult(applied = appliedNow, deferred = 1)
            },
            guard = { }
        )
        assertEquals(3, appended.size)
        assertEquals(3 + 2, result.applied)
        // Two failed repos remain unconfirmed, plus bookmark deferred count.
        assertEquals(2 + 1, result.deferred)
    }

    @Test fun h4PinStepTimeoutDecisionAndCancelResetQueueState() {
        val m = WidgetPinQueueMachine()
        m.start(listOf(PinTarget.CONTINUE, PinTarget.HUB), firstBaselineCount = 0, nonceSeed = 42L)
        assertTrue(m.isActive)
        assertFalse(shouldExpireWidgetPinStep(startedAtMs = 1_000L, nowMs = 45_999L, timeoutMs = 45_000L))
        assertTrue(shouldExpireWidgetPinStep(startedAtMs = 1_000L, nowMs = 46_000L, timeoutMs = 45_000L))
        assertFalse(shouldExpireWidgetPinStep(startedAtMs = 0L, nowMs = 999_999L))
        m.cancel()
        assertFalse(m.isActive)
        assertNull(m.inFlight)
        assertEquals(PinDecisionKind.Idle, m.onPinnedCallback(42L, PinTarget.CONTINUE).kind)

        val accepted = pinIssuedAccepted(PinTarget.CONTINUE, true)
        assertEquals(listOf("ContinueWatchingWidgetProvider" to true), accepted)
        assertEquals(1, accepted.size)
    }

    @Test fun h5PausedUpdateNotificationIsNotOngoingAndDeadTargetOpensAbout() {
        val downloading = FocusIslandNotifier.updateDownloadPayload("v3.4.0", UpdateStage.Download, 20)
        val verify = FocusIslandNotifier.updateDownloadPayload("v3.4.0", UpdateStage.Verify)
        val paused = FocusIslandNotifier.updateDownloadPayload("v3.4.0", UpdateStage.Paused, 20)
        val ready = FocusIslandNotifier.updateDownloadPayload("v3.4.0", UpdateStage.Ready)
        val error = FocusIslandNotifier.updateDownloadPayload("v3.4.0", UpdateStage.Error, message = "失败")
        assertTrue(FocusIslandNotifier.isUpdateNotificationOngoing(downloading))
        assertTrue(FocusIslandNotifier.isUpdateNotificationOngoing(verify))
        assertFalse(FocusIslandNotifier.isUpdateNotificationOngoing(paused))
        assertFalse(FocusIslandNotifier.isUpdateNotificationOngoing(ready))
        assertFalse(FocusIslandNotifier.isUpdateNotificationOngoing(error))

        assertTrue(AndroidUpdates.deadUpdateActionOpensAbout(UpdateDownloadActionReceiver.ACTION_PAUSE, hasTarget = false))
        assertTrue(AndroidUpdates.deadUpdateActionOpensAbout(UpdateDownloadActionReceiver.ACTION_RESUME, hasTarget = false))
        assertFalse(AndroidUpdates.deadUpdateActionOpensAbout(UpdateDownloadActionReceiver.ACTION_RESUME, hasTarget = true))
        assertFalse(AndroidUpdates.deadUpdateActionOpensAbout("other", hasTarget = false))
    }

    @Test fun m3ManualRetryOpensDirectHttpAndDoesNotAutoSwitchLines() {
        val film = Film("demo", "m1", "影片", lines = listOf(Line("L", listOf(Episode("第1集", "https://cdn.example.org/a.mp4")))))
        val directHttp = Playback(film, stream = "https://cdn.example.org/a.mp4")
        val directBlankStream = Playback(film, stream = "")
        val indirectResolved = Playback(film, stream = "https://cdn.example.org/signed-abc.mp4")
        val indirectToken = Playback(film.copy(lines = listOf(Line("L", listOf(Episode("第1集", "play-token"))))), stream = "https://cdn.example.org/a.mp4")

        assertFalse(isIndirectResolvedStream(directHttp))
        assertFalse(isIndirectResolvedStream(directBlankStream))
        assertTrue(retryShouldOpenDirect(directHttp))
        assertTrue(retryShouldOpenDirect(directBlankStream))
        assertTrue(isIndirectResolvedStream(indirectResolved))
        assertFalse(retryShouldOpenDirect(indirectResolved))
        assertTrue(isIndirectResolvedStream(indirectToken))
        assertFalse(retryShouldOpenDirect(indirectToken))
        assertFalse(MANUAL_RETRY_RECOVER_EMPTY)

        val svc = source("src/main/java/cn/liuguang/cinema/player/PlaybackService.kt",
            "app/src/main/java/cn/liuguang/cinema/player/PlaybackService.kt",
            "../app/src/main/java/cn/liuguang/cinema/player/PlaybackService.kt")
        val retryBlock = svc.substringAfter("fun retry() = current?.let { item ->").substringBefore("internal fun seekFromUser")
        assertTrue(retryBlock.contains("retryJob = scope.launch"))
        assertTrue(retryBlock.contains("buffering = true"))
    }

    @Test fun m4ProgressCommitKeepsTicketAndLastSavedAtomicUntilRecordSucceeds() {
        val userSeeks = UserSeekProgress()
        val ticket = userSeeks.begin(7L, 2_500L, grant = 3L, account = 9L)
        var lastSaved = 1_000L

        // Revision mismatch: nothing taken, lastSaved unchanged.
        val revisionMatches = false
        if (revisionMatches) {
            val t = ticket.targetFor(7L, 3L, 9L)
            planProgressCommit(2_600L, lastSaved, false, t, periodic = false)
            userSeeks.take(ticket, 7L, 3L, 9L)
        }
        assertEquals(1_000L, lastSaved)
        assertSame(ticket, userSeeks.current)
        assertEquals(2_500L, ticket.targetFor(7L, 3L, 9L))

        // Atomic commit block: check revisions -> plan -> take -> record -> advance lastSaved.
        var recorded: Long? = null
        val plan = planProgressCommit(2_600L, lastSaved, false, ticket.targetFor(7L, 3L, 9L), periodic = false)
        userSeeks.take(ticket, 7L, 3L, 9L)
        recorded = plan?.position
        lastSaved = plan?.position ?: lastSaved
        assertEquals(2_500L, recorded ?: -1L)
        assertEquals(2_500L, lastSaved)
        assertNull(userSeeks.current)
        assertNull(planProgressCommit(2_500L, 2_500L, ended = false, ticketTarget = null, periodic = true))

        val svc = source("src/main/java/cn/liuguang/cinema/player/PlaybackService.kt",
            "app/src/main/java/cn/liuguang/cinema/player/PlaybackService.kt",
            "../app/src/main/java/cn/liuguang/cinema/player/PlaybackService.kt")
        val tail = svc.substringAfter("override fun onDestroy()")
        assertTrue(tail.contains("runBlocking") && tail.contains("withTimeoutOrNull(1_500L)"))
    }

    @Test fun m6SyncQueueFullKeepsLastSyncAndRepliesBusyWhileInternalCeDoesNotCloseConnection() = runBlocking {
        val ch = Channel<JSONObject>(capacity = 16)
        var lastSync = 0L
        repeat(16) { idx ->
            val id = (idx + 1).toLong()
            val (next, ok) = enqueueLinkSyncFrame(ch, JSONObject().put("id", id), id, lastSync)
            assertTrue(ok)
            lastSync = next
        }
        assertEquals(16L, lastSync)
        val (fullCursor, fullOk) = enqueueLinkSyncFrame(ch, JSONObject().put("id", 17L), 17L, lastSync)
        assertFalse(fullOk)
        assertEquals(16L, fullCursor)
        // Duplicate id is deduplicated, failed 17th can still be retried once capacity frees.
        assertFalse(enqueueLinkSyncFrame(ch, JSONObject().put("id", 16L), 16L, lastSync).second)
        ch.receive()
        val (retryCursor, retryOk) = enqueueLinkSyncFrame(ch, JSONObject().put("id", 17L), 17L, lastSync)
        assertTrue(retryOk)
        assertEquals(17L, retryCursor)
        ch.close()

        val grant = SyncGrant(HISTORY, SyncDirection.BOTH, legacy = false, progress = true)
        val req = JSONObject().put("id", 5L).put("scopes", HISTORY)
            .put("syncDirection", grant.direction.bits).put("rows", JSONArray())
        val tce = realTimeoutFailure()
        val timeoutEndpoint = object : SyncEndpoint {
            override val options = SyncOptions(HISTORY, SyncDirection.BOTH)
            override val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
            override fun negotiated(agreement: SyncGrant) = Unit
            override fun checkCurrent() = Unit
            override fun delivered() = Unit
            override suspend fun accept(request: JSONObject): JSONObject { throw tce }
        }
        val internalReply = runLinkSyncAccept(grant, timeoutEndpoint, req)
        assertEquals("sync", internalReply.optString("error"))

        val selfCancelEndpoint = object : SyncEndpoint {
            override val options = SyncOptions(HISTORY, SyncDirection.BOTH)
            override val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
            override fun negotiated(agreement: SyncGrant) = Unit
            override fun checkCurrent() = Unit
            override fun delivered() = Unit
            override suspend fun accept(request: JSONObject): JSONObject {
                currentCoroutineContext().cancel()
                throw CancellationException("cancelled during accept")
            }
        }
        var threwCe = false
        val child = launch {
            threwCe = try {
                runLinkSyncAccept(grant, selfCancelEndpoint, req)
                false
            } catch (_: CancellationException) { true }
        }
        child.join()
        assertTrue("outer coroutine cancellation must still cancel worker", threwCe)
    }

    @Test fun qrAssistPlacementNeverOverlapsQrOrCompactDialog() {
        // 1. Typical 1080p TV centered compact dialog (like Quark QR dialog).
        val tvScreen = cn.liuguang.cinema.catalog.QrBounds(0, 0, 1920, 1080)
        val tvQr = cn.liuguang.cinema.catalog.QrBounds(810, 390, 1110, 690)
        val tvRoot = cn.liuguang.cinema.catalog.QrBounds(790, 370, 1130, 710)
        val tvPos = cn.liuguang.cinema.catalog.computeQrAssistPlacement(tvScreen, tvRoot, tvQr, 240, 72, 24, 18)
        assertNotNull(tvPos)
        val tvPopup = cn.liuguang.cinema.catalog.QrBounds(tvPos!!.first, tvPos.second, tvPos.first + 240, tvPos.second + 72)
        assertTrue("button must sit strictly below compact dialog border", tvPopup.top >= tvRoot.bottom + 24)
        assertFalse(cn.liuguang.cinema.catalog.boundsOverlap(tvPopup, tvQr))

        // 2. QR near bottom of screen -> falls back cleanly ABOVE QR with zero overlap.
        val lowQr = cn.liuguang.cinema.catalog.QrBounds(810, 740, 1110, 1040)
        val lowPos = cn.liuguang.cinema.catalog.computeQrAssistPlacement(tvScreen, lowQr, lowQr, 240, 72, 24, 18)
        assertNotNull(lowPos)
        assertTrue(lowPos!!.second + 72 <= lowQr.top - 24)

        // 3. Fullscreen vertical fill -> falls back cleanly to RIGHT of QR on landscape TV.
        val tallQr = cn.liuguang.cinema.catalog.QrBounds(460, 40, 1460, 1040)
        val sidePos = cn.liuguang.cinema.catalog.computeQrAssistPlacement(tvScreen, tallQr, tallQr, 240, 72, 24, 18)
        assertNotNull(sidePos)
        assertTrue(sidePos!!.first >= tallQr.right + 24)

        // 4. Impossible tight screen returns null instead of obscuring QR.
        val tightScreen = cn.liuguang.cinema.catalog.QrBounds(0, 0, 320, 320)
        val fullQr = cn.liuguang.cinema.catalog.QrBounds(10, 10, 310, 310)
        assertNull(cn.liuguang.cinema.catalog.computeQrAssistPlacement(tightScreen, fullQr, fullQr, 200, 60, 20, 12))

        val qrSrc = source("src/main/java/cn/liuguang/cinema/catalog/DirectoryQrAssist.kt",
            "app/src/main/java/cn/liuguang/cinema/catalog/DirectoryQrAssist.kt",
            "../app/src/main/java/cn/liuguang/cinema/catalog/DirectoryQrAssist.kt")
        assertTrue(qrSrc.contains("isAttachedInDecor = false"))
        assertTrue(qrSrc.contains("setIsClippedToScreen(true)"))
        assertTrue(qrSrc.contains("Gravity.TOP or Gravity.START"))
    }

    @Test fun tvSecondaryMenuOptionsRequireExplicitConfirmNeverAutoSelectOnFocus() {
        val designSrc = source("src/main/java/cn/liuguang/cinema/ui/Design.kt",
            "app/src/main/java/cn/liuguang/cinema/ui/Design.kt",
            "../app/src/main/java/cn/liuguang/cinema/ui/Design.kt")
        assertFalse("Tags default must not auto-select on TV focus", designSrc.contains("Tags(labels,index,Modifier,true,onClick)"))
        assertFalse("Tags modifier overload must not auto-select on TV focus", designSrc.contains("Tags(labels,index,modifier,true,onClick)"))
        assertTrue(designSrc.contains("Tags(labels,index,Modifier,false,onClick)"))
        assertTrue(designSrc.contains("Tags(labels,index,modifier,false,onClick)"))

        val tvPlaybackSrc = source("src/main/java/cn/liuguang/cinema/ui/TvPlayback.kt",
            "app/src/main/java/cn/liuguang/cinema/ui/TvPlayback.kt",
            "../app/src/main/java/cn/liuguang/cinema/ui/TvPlayback.kt")
        assertFalse("TvCaptionTabs must not auto-select on focus", tvPlaybackSrc.contains(".tvFocusSelect("))

        val settingsSrc = source("src/main/java/cn/liuguang/cinema/ui/SettingsPage.kt",
            "app/src/main/java/cn/liuguang/cinema/ui/SettingsPage.kt",
            "../app/src/main/java/cn/liuguang/cinema/ui/SettingsPage.kt")
        assertFalse("SettingsPage topics must not auto-select on focus", settingsSrc.contains(".tvFocusSelect("))

        val phoneHomeSrc = source("src/main/java/cn/liuguang/cinema/ui/PhoneHome.kt",
            "app/src/main/java/cn/liuguang/cinema/ui/PhoneHome.kt",
            "../app/src/main/java/cn/liuguang/cinema/ui/PhoneHome.kt")
        assertFalse("PhoneHome category tabs must not auto-select on focus", phoneHomeSrc.contains(".tvFocusSelect("))
    }
}
