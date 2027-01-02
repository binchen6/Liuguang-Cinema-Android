package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLException

class PhoneSyncSessionTest {
    private val siteHash = "7".repeat(64)

    private class TestBackend(
        private val source: List<SyncRow>,
        initialPrefs: Map<String, ChoiceRecord> = emptyMap(),
        private val localSiteHash: String = siteHashConstant(),
        private val mergeGate: (suspend () -> Unit)? = null
    ) : PhoneSyncBackend {
        private val lock = Any()
        private val prefs = initialPrefs.toMutableMap()
        private val repoIds = mutableSetOf<String>().apply {
            source.filter { it.scope == REPOS }.forEach { add(it.id) }
        }
        private var historyItems: List<JSONObject> = emptyList()
        private var favItems: List<JSONObject> = emptyList()
        private val progress = JSONObject()
        @Volatile private var clockOffset: Long = 0L
        @Volatile var mergeCalls = 0
        @Volatile var snapshotCalls = 0
        val received = mutableListOf<SyncRow>()
        val committed = mutableListOf<SyncRow>()

        init {
            val now = System.currentTimeMillis()
            val h = mergeBookmarkBatch(HISTORY, emptyList(), JSONObject(), source.filter { it.scope == HISTORY }, now) {
                PhoneSyncSite(localSiteHash, false)
            }
            historyItems = h.items
            val seededProgress = h.progress
            seededProgress.keys().forEach { k -> progress.put(k, seededProgress.get(k)) }
            favItems = mergeBookmarkBatch(FAVORITES, emptyList(), JSONObject(), source.filter { it.scope == FAVORITES }, now) {
                PhoneSyncSite(localSiteHash, false)
            }.items
        }

        override fun snapshot(scopes: Int): List<SyncRow> {
            snapshotCalls++
            return source.filter { it.scope and scopes != 0 }
        }

        override fun setClockOffset(offsetMs: Long) { clockOffset = offsetMs }

        override suspend fun merge(incoming: List<SyncRow>, scopes: Int, guard: () -> Unit): PhoneSyncMergeResult {
            guard()
            mergeGate?.invoke()
            guard()
            synchronized(lock) {
                mergeCalls++
                received += incoming
                var applied = 0
                for (row in incoming.filter { it.scope == PREFERENCES }) {
                    val old = prefs[row.id]
                    if (old == null || !(old.at > row.at || old == ChoiceRecord(row.value, row.at) ||
                            old.at == row.at && old.value >= row.value)) {
                        prefs[row.id] = ChoiceRecord(row.value, row.at)
                        applied++
                    }
                }
                val now = System.currentTimeMillis() + clockOffset
                val h = mergeBookmarkBatch(HISTORY, historyItems, progress, incoming.filter { it.scope == HISTORY }, now) {
                    PhoneSyncSite(localSiteHash, false)
                }
                if (h.applied > 0) {
                    historyItems = h.items
                    h.changedKeys.forEach { key -> progress.put(key, h.progress.getJSONObject(key)) }
                    applied += h.applied
                    committed += incoming.filter { it.scope == HISTORY }
                }
                val f = mergeBookmarkBatch(FAVORITES, favItems, JSONObject(), incoming.filter { it.scope == FAVORITES }, now) {
                    PhoneSyncSite(localSiteHash, false)
                }
                if (f.applied > 0) {
                    favItems = f.items
                    applied += f.applied
                    committed += incoming.filter { it.scope == FAVORITES }
                }
                for (row in incoming.filter { it.scope == REPOS }) if (repoIds.add(row.id)) applied++
                return PhoneSyncMergeResult(applied)
            }
        }

        fun historyIds(): Set<String> = synchronized(lock) { historyItems.map { it.text("vod_id") }.toSet() }
        fun favIds(): Set<String> = synchronized(lock) { favItems.map { it.text("vod_id") }.toSet() }
        fun repos(): Set<String> = synchronized(lock) { repoIds.toSet() }
        fun prefValue(id: String): String? = synchronized(lock) { prefs[id]?.value }
        fun prefAt(id: String): Long = synchronized(lock) { prefs[id]?.at ?: 0L }
        fun positionOf(id: String): Long? = synchronized(lock) {
            val key = (localSiteHash + "\u0000" + id).sha256()
            progress.optJSONObject(key)?.optLong("position")
        }

        companion object { private fun siteHashConstant() = "7".repeat(64) }
    }

    private class TestHost(
        val invite: PhoneSyncInvite,
        val server: SSLServerSocket,
        val manager: PhoneSyncSessionManager,
        private val scope: CoroutineScope,
        val result: Deferred<Result<PhoneSyncReport>>
    ) : Closeable {
        fun closeHost() {
            manager.cancel()
            result.cancel()
            runCatching { server.close() }
            scope.cancel()
        }
        override fun close() = closeHost()
    }

    private fun timing(authMs: Int = 4_000, roundMs: Int = 5_000) = PhoneSyncTiming(
        inviteTtlMs = 30_000L, sessionWindowMs = 20_000L,
        connectTimeoutMs = 3_000, authTimeoutMs = authMs, roundTimeoutMs = roundMs
    )

    private fun testHost(
        backend: PhoneSyncBackend, options: PhoneSyncOptions = PhoneSyncOptions(ALL, PhoneSyncDirection.BOTH),
        t: PhoneSyncTiming = timing(), cursors: PhoneSyncCursorLedger? = null, code: String? = null
    ): TestHost {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val identity = PhoneSyncTls.generate()
        val server = PhoneSyncTls.serverSocket(identity, "127.0.0.1", 0)
        val port = server.localPort
        val invite = PhoneSyncInvite.create("127.0.0.1", port, identity.pin,
            code = code ?: randomHex(32), name = "测试主机")
        val manager = PhoneSyncSessionManager()
        val guard = manager.start(invite.sid, invite.expiresAt + t.sessionWindowMs)
        val result = scope.async {
            try { Result.success(PhoneSyncWire.runHost(server, invite, options, "测试主机", backend, guard, cursors, t)) }
            catch (e: Throwable) { Result.failure(e) }
        }
        return TestHost(invite, server, manager, scope, result)
    }

    private suspend fun pair(
        hostBackend: PhoneSyncBackend, guestBackend: PhoneSyncBackend,
        hostOptions: PhoneSyncOptions = PhoneSyncOptions(ALL, PhoneSyncDirection.BOTH),
        guestOptions: PhoneSyncOptions = PhoneSyncOptions(ALL, PhoneSyncDirection.BOTH),
        hostCursors: PhoneSyncCursorLedger? = null, guestCursors: PhoneSyncCursorLedger? = null,
        t: PhoneSyncTiming = timing()
    ): Pair<PhoneSyncReport, PhoneSyncReport> = coroutineScope {
        val host = testHost(hostBackend, hostOptions, t, hostCursors)
        try {
            val managerG = PhoneSyncSessionManager()
            val guardG = managerG.start(host.invite.sid, host.invite.expiresAt + t.sessionWindowMs)
            val guestDeferred = async(Dispatchers.IO) {
                try {
                    Result.success(PhoneSyncWire.runGuest(host.invite, guestOptions, "测试访客", guestBackend,
                        guardG, guestCursors, t))
                } catch (e: Throwable) { Result.failure(e) } finally { managerG.finish(guardG) }
            }
            val hr = host.result.await()
            val gr = guestDeferred.await()
            assertTrue("Host failed: ${hr.exceptionOrNull()}", hr.isSuccess)
            assertTrue("Guest failed: ${gr.exceptionOrNull()}", gr.isSuccess)
            hr.getOrThrow() to gr.getOrThrow()
        } finally { host.closeHost() }
    }

    private fun cursorLedger(values: MutableMap<String, String>) =
        PhoneSyncCursorLedger({ values[it].orEmpty() }, { k, v -> values[k] = v })

    @Test fun realTlsBidirectionalSyncMergesAllCategoriesAndKeepsPcStateUntouched() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val hostPrefs = mapOf("motion" to ChoiceRecord("true", now - 1_000))
        val guestPrefs = mapOf("motion" to ChoiceRecord("false", now - 500))
        val hostBackend = TestBackend(listOf(
            SyncRow(HISTORY, "host-only", now - 1_000, siteHash, "主机新片", "主线", "第1集", 12_000, 60_000),
            SyncRow(HISTORY, "shared", now - 1_000, siteHash, "共享片", "主线", "第2集", 25_000, 90_000),
            SyncRow(FAVORITES, "fav-host", now - 2_000, siteHash, "主机收藏"),
            SyncRow(REPOS, "https://example.org/host-box.json", 10L, title = "主机仓库"),
            SyncRow(PREFERENCES, "motion", now - 1_000, value = "true")
        ), hostPrefs)
        val guestBackend = TestBackend(listOf(
            SyncRow(HISTORY, "guest-only", now - 1_500, siteHash, "客人新片", "副线", "第3集", 31_000, 80_000),
            SyncRow(HISTORY, "shared", now - 500, siteHash, "共享片", "副线", "第4集", 45_000, 90_000),
            SyncRow(FAVORITES, "fav-guest", now - 2_000, siteHash, "客人收藏"),
            SyncRow(REPOS, "https://example.org/guest-box.json", 10L, title = "客人仓库"),
            SyncRow(PREFERENCES, "motion", now - 500, value = "false")
        ), guestPrefs)

        val hostStore = mutableMapOf("link.peer" to "{\"host\":\"192.168.1.9\"}", "link.enabled" to "true",
            "link.sendCursor" to "pc-send", "link.importCursor" to "pc-import", "link.seen" to "{}")
        val guestStore = hostStore.toMutableMap()
        val beforeHostPc = hostStore.toMap()
        val reports = pair(hostBackend, guestBackend, hostCursors = cursorLedger(hostStore), guestCursors = cursorLedger(guestStore))

        for (backend in listOf(hostBackend, guestBackend)) {
            assertTrue(backend.historyIds().containsAll(setOf("host-only", "guest-only", "shared")))
            assertEquals(45_000L, backend.positionOf("shared"))
            assertEquals(setOf("fav-host", "fav-guest"), backend.favIds())
            assertEquals(setOf("https://example.org/host-box.json", "https://example.org/guest-box.json"), backend.repos())
            assertEquals("false", backend.prefValue("motion"))
            assertEquals(now - 500, backend.prefAt("motion"))
        }
        assertTrue(reports.first.sent > 0 && reports.first.received > 0 && reports.first.applied > 0)
        assertTrue(reports.second.sent > 0 && reports.second.received > 0 && reports.second.applied > 0)
        assertTrue(hostStore.getValue("phonesync.lastPeer").contains("applied"))
        assertEquals(beforeHostPc, hostStore.filterKeys { it.startsWith("link.") })
        assertEquals(beforeHostPc, guestStore.filterKeys { it.startsWith("link.") })
    }

    @Test fun oneWayDirectionMapsByExplicitRoleOnEachSide() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val hostBackend = TestBackend(listOf(SyncRow(HISTORY, "host-to-guest", now - 1_000, siteHash, "只发给客人")))
        val guestBackend = TestBackend(listOf(SyncRow(HISTORY, "guest-private", now - 1_000, siteHash, "客人本地片")))
        val reports = pair(
            hostBackend, guestBackend,
            hostOptions = PhoneSyncOptions(HISTORY, PhoneSyncDirection.HOST_TO_GUEST),
            guestOptions = PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH)
        )
        assertEquals(setOf("host-to-guest", "guest-private"), guestBackend.historyIds())
        assertEquals(setOf("host-to-guest"), hostBackend.historyIds())
        assertEquals(0, reports.second.sent)
        assertEquals(0, reports.first.received)
        assertTrue(reports.first.sent > 0 && reports.second.received > 0)
        assertTrue(hostBackend.committed.isEmpty())

        val host2 = TestBackend(listOf(SyncRow(HISTORY, "host-incoming", now - 1_000, siteHash, "主机收到")))
        val guest2 = TestBackend(listOf(SyncRow(HISTORY, "guest-sent", now - 1_000, siteHash, "客人发出")))
        val reverse = PhoneSyncDirection.forLocal(PhoneSyncRole.GUEST, localSends = true, localReceives = false)
        val reports2 = pair(host2, guest2,
            hostOptions = PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH),
            guestOptions = PhoneSyncOptions(HISTORY, reverse))
        assertEquals(setOf("host-incoming", "guest-sent"), host2.historyIds())
        assertEquals(setOf("guest-sent"), guest2.historyIds())
        assertEquals(1, reports2.first.received)
        assertEquals(1, reports2.second.sent)
        assertEquals(0, reports2.second.received)
    }

    @Test fun multiPageLibrarySyncsEveryRowWithoutReplayingCompletedSweep() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val pageCount = MAX_ROWS
        assertEquals("", SyncPage(emptyList(), 0).nextCursor)
        val rows = (1..(pageCount + 120)).map { i ->
            SyncRow(FAVORITES, "fav-$i", now - 1_000 + i, siteHash, "收藏作品$i")
        }
        val hostBackend = TestBackend(rows)
        val guestBackend = TestBackend(emptyList())
        val reports = pair(hostBackend, guestBackend,
            hostOptions = PhoneSyncOptions(FAVORITES, PhoneSyncDirection.HOST_TO_GUEST),
            guestOptions = PhoneSyncOptions(FAVORITES, PhoneSyncDirection.BOTH))
        assertEquals(rows.size, guestBackend.favIds().size)
        assertEquals(rows.size, reports.second.received)
        assertEquals(rows.size, reports.first.sent)
        assertTrue(reports.first.rounds >= 3)
    }

    @Test fun disjointScopesOrOppositeDirectionsFailWithoutFakeSuccess() = runBlocking<Unit> {
        for ((hostOpt, guestOpt) in listOf(
            PhoneSyncOptions(HISTORY, PhoneSyncDirection.HOST_TO_GUEST) to PhoneSyncOptions(HISTORY, PhoneSyncDirection.GUEST_TO_HOST),
            PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH) to PhoneSyncOptions(FAVORITES, PhoneSyncDirection.BOTH)
        )) {
            val hb = TestBackend(listOf(SyncRow(HISTORY, "h", 10, siteHash, "H")))
            val gb = TestBackend(listOf(SyncRow(FAVORITES, "g", 10, siteHash, "G")))
            val failures = coroutineScope {
                val host = testHost(hb, hostOpt)
                try {
                    val mg = PhoneSyncSessionManager()
                    val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
                    val gd = async(Dispatchers.IO) {
                        try { PhoneSyncWire.runGuest(host.invite, guestOpt, "G", gb, gg, timing = timing()); null }
                        catch (e: Throwable) { e }
                        finally { mg.finish(gg) }
                    }
                    val ge = withTimeout(5_000) { gd.await() }
                    val listening = host.result.isActive
                    host.manager.cancel()
                    withTimeout(3_000) { host.result.await() }
                    listening to ge
                } finally { host.closeHost() }
            }
            assertTrue(failures.first)
            assertNotNull(failures.second)
            assertTrue(failures.second!!.message.orEmpty().contains("没有交集"))
            assertEquals(0, hb.mergeCalls)
            assertEquals(0, gb.mergeCalls)
            assertEquals(0, hb.snapshotCalls)
        }
    }

    @Test fun plaintextHttpAndBadProofCannotReadOrWriteAndDoNotConsumeInvite() = runBlocking<Unit> {
        val backend = TestBackend(listOf(SyncRow(HISTORY, "secret-local", System.currentTimeMillis(), siteHash, "本机历史")))
        val host = testHost(backend)
        try {
            Socket("127.0.0.1", host.invite.port).use { raw ->
                raw.soTimeout = 2_000
                raw.getOutputStream().write("POST /?t=plain HTTP/1.1\r\nContent-Length: 11\r\n\r\n{\"rows\":[]}".toByteArray())
                raw.getOutputStream().flush()
                val response = ByteArray(256)
                val n = runCatching { raw.getInputStream().read(response) }.getOrDefault(-1)
                if (n > 0) assertFalse(String(response, 0, n).contains("phoneChallenge"))
            }
            assertEquals(0, backend.snapshotCalls)
            assertEquals(0, backend.mergeCalls)

            val tls = PhoneSyncTls.clientSocket(host.invite, timing())
            val io = LinkFrames(tls.inputStream, tls.outputStream)
            val challenge = io.receive()
            assertEquals("phoneChallenge", challenge.text("kind"))
            tls.use {
                io.send(JSONObject().put("kind", "phoneAuth").put("v", 1).put("sid", host.invite.sid)
                    .put("nonce", "5".repeat(64)).put("name", "bad").put("scopes", ALL)
                    .put("dir", "both").put("clock", System.currentTimeMillis()).put("proof", "0".repeat(64)))
                val error = runCatching { io.receive() }.getOrNull()
                assertTrue(error == null || error.text("kind") == "phoneError")
            }
            assertEquals(0, backend.snapshotCalls)
            assertEquals(0, backend.mergeCalls)

            val guestBackend = TestBackend(emptyList())
            val reports = coroutineScope {
                val mg = PhoneSyncSessionManager()
                val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
                val gd = async(Dispatchers.IO) {
                    try { PhoneSyncWire.runGuest(host.invite, PhoneSyncOptions(ALL, PhoneSyncDirection.BOTH), "真机访客", guestBackend, gg, timing = timing()) }
                    finally { mg.finish(gg) }
                }
                val hr = host.result.await()
                val gr = gd.await()
                hr to gr
            }
            assertEquals("secret-local", guestBackend.historyIds().single())
            assertTrue(reports.second.sent == 0 && reports.second.received > 0)
        } finally { host.closeHost() }
    }

    @Test fun wrongCodeAndWrongCertificatePinFailClosed() = runBlocking<Unit> {
        val backend = TestBackend(listOf(SyncRow(HISTORY, "w", 10, siteHash, "W")))
        val host = testHost(backend)
        try {
            val wrongCode = host.invite.copy(code = "9".repeat(64))
            val mg = PhoneSyncSessionManager()
            val gg = mg.start(wrongCode.sid, wrongCode.expiresAt + 20_000)
            val error = try {
                PhoneSyncWire.runGuest(wrongCode, PhoneSyncOptions(ALL), "访客", TestBackend(emptyList()), gg, timing = timing())
                null
            } catch (e: Throwable) { e } finally { mg.finish(gg) }
            assertTrue("Expected auth failure, got $error", error is SecurityException || error is IOException)
            assertEquals(0, backend.mergeCalls)
            assertEquals(0, backend.snapshotCalls)
        } finally { host.closeHost() }

        val pinBackend = TestBackend(emptyList())
        val pinHost = testHost(pinBackend)
        try {
            val wrongPin = pinHost.invite.copy(pin = "e".repeat(64))
            val mg = PhoneSyncSessionManager()
            val gg = mg.start(wrongPin.sid, wrongPin.expiresAt + 20_000)
            val error = try {
                PhoneSyncWire.runGuest(wrongPin, PhoneSyncOptions(ALL), "访客", TestBackend(emptyList()), gg, timing = timing())
                null
            } catch (e: Throwable) { e } finally { mg.finish(gg) }
            assertTrue("Expected TLS pin failure, got $error", error is SSLException)
            assertEquals(0, pinBackend.mergeCalls)
            assertEquals(0, pinBackend.snapshotCalls)
        } finally { pinHost.closeHost() }
    }

    @Test fun consumedSessionRejectsBadSidUnscopedRowsPcFieldsAndNeverReopensListener() = runBlocking<Unit> {
        val badFrames: List<(String, PhoneSyncGrant) -> JSONObject> = listOf(
            { _, g -> basePsync("", g).put("sid", "9".repeat(32)) },
            { sid, g -> basePsync(sid, g).put("syncDirection", 3) },
            { sid, g -> basePsync(sid, g).put("seq", 99) },
            { sid, g -> basePsync(sid, g).put("rows", JSONArray().put(SyncRow(FAVORITES, "fav", 10, siteHash, "越权收藏").json())) }
        )
        for (mutate in badFrames) {
            val backend = TestBackend(listOf(SyncRow(HISTORY, "h-only", System.currentTimeMillis(), siteHash, "仅发送")))
            val values = mutableMapOf<String, String>()
            val host = testHost(backend, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH), cursors = cursorLedger(values))
            try {
                val tls = PhoneSyncTls.clientSocket(host.invite, timing())
                tls.use { socket ->
                    val mg = PhoneSyncSessionManager()
                    val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
                    val (io, grant) = PhoneSyncWire.clientHandshake(socket, host.invite, PhoneSyncOptions(HISTORY), "恶意测试", timing(), gg)
                    io.send(mutate(host.invite.sid, grant))
                    runCatching { io.receive() }
                }
                val hr = withTimeout(4_000) { host.result.await() }
                assertTrue(hr.isFailure)
                assertEquals(0, backend.mergeCalls)
                assertEquals("", PhoneSyncCursorLedger({ values[it].orEmpty() }, { k, v -> values[k] = v }).load(host.invite.sid))

                val retryManager = PhoneSyncSessionManager()
                val retryGuard = retryManager.start(host.invite.sid, host.invite.expiresAt + 20_000)
                val retryError = try {
                    PhoneSyncWire.runGuest(host.invite, PhoneSyncOptions(HISTORY), "二次连接", TestBackend(emptyList()), retryGuard, timing = timing())
                    null
                } catch (e: Throwable) { e } finally { retryManager.finish(retryGuard) }
                assertTrue("Consumed invite must not accept a second peer, got $retryError", retryError != null)
                assertEquals(0, backend.mergeCalls)
            } finally { host.closeHost() }
        }
    }

    @Test fun replayedAuthFromOlderSessionCannotAuthenticateAgainstFreshNonceOrSid() = runBlocking<Unit> {
        val code = "4".repeat(64)
        val backend1 = TestBackend(emptyList())
        val host1 = testHost(backend1, code = code)
        val sid1 = host1.invite.sid
        val auth1: JSONObject
        try {
            val tls = PhoneSyncTls.clientSocket(host1.invite, timing())
            val io = LinkFrames(tls.inputStream, tls.outputStream)
            val challenge = io.receive()
            val nonceH = challenge.text("nonce")
            val nonceG = randomHex(32)
            val scopes = ALL
            val dir = PhoneSyncDirection.BOTH.wire
            val proof = testProof(code, "guest|$sid1|$nonceG|$nonceH|$scopes|$dir|${host1.invite.pin}")
            auth1 = JSONObject().put("kind", "phoneAuth").put("v", 1).put("sid", sid1)
                .put("nonce", nonceG).put("name", "重放源").put("scopes", scopes).put("dir", dir)
                .put("clock", System.currentTimeMillis()).put("proof", proof)
            io.send(auth1)
            assertEquals("phoneReady", io.receive().text("kind"))
            tls.close()
            delay(200)
            assertTrue("Host stays available for authenticated reconnect within invite window", host1.result.isActive)
            host1.manager.cancel()
            withTimeout(3_000) { host1.result.await() }
        } finally { host1.closeHost() }

        val backend2 = TestBackend(emptyList())
        val host2 = testHost(backend2, code = code)
        try {
            // Exact frame replay (stale sid and nonce).
            replayOne(host2.invite, auth1)
            // Replace sid with the new session but keep old proof (nonce and sid are bound by HMAC).
            val altered = JSONObject(auth1.toString()).put("sid", host2.invite.sid).put("clock", System.currentTimeMillis())
            replayOne(host2.invite, altered)
            assertEquals(0, backend2.mergeCalls)
            assertEquals(0, backend2.snapshotCalls)
            assertTrue(host2.result.isActive)
        } finally { host2.closeHost() }
    }

    private suspend fun replayOne(invite: PhoneSyncInvite, frameToSend: JSONObject) {
        val tls = PhoneSyncTls.clientSocket(invite, timing())
        val io = LinkFrames(tls.inputStream, tls.outputStream)
        val challenge = io.receive()
        assertEquals(invite.sid, challenge.text("sid"))
        tls.use {
            io.send(frameToSend)
            val reply = runCatching { io.receive() }.getOrNull()
            assertTrue(reply == null || reply.text("kind") == "phoneError")
        }
    }

    @Test fun supersessionClosesOldServerWithoutCancellingNewSession() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = PhoneSyncSessionManager()
        try {
            val first = startPhoneSyncHost(scope, PhoneSyncOptions(ALL), "第一台", "127.0.0.1",
                TestBackend(emptyList()), manager, timing = timing(), bindHost = "127.0.0.1")
            val second = startPhoneSyncHost(scope, PhoneSyncOptions(ALL), "第二台", "127.0.0.1",
                TestBackend(listOf(SyncRow(HISTORY, "new-host", System.currentTimeMillis(), siteHash, "新会话"))),
                manager, timing = timing(), bindHost = "127.0.0.1")
            withTimeout(3_000) { first.job.join() }
            assertFalse(first.job.isActive)
            assertTrue(second.job.isActive)

            // Closing the old handle after a newer session started must not cancel the new one.
            first.close()
            assertTrue(second.job.isActive)

            val guestManager = PhoneSyncSessionManager()
            val guestGuard = guestManager.start(second.invite.sid, second.invite.expiresAt + 20_000)
            val guestBackend = TestBackend(emptyList())
            val report = PhoneSyncWire.runGuest(second.invite, PhoneSyncOptions(ALL), "新访客", guestBackend,
                guestGuard, timing = timing())
            assertTrue(report.applied >= 0)
            assertTrue(guestBackend.historyIds().contains("new-host"))
            second.close()
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test fun cancellationDuringMergePreventsLateCommitAndClosesSockets() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val now = System.currentTimeMillis()
        val hostBackend = TestBackend(listOf(SyncRow(HISTORY, "cancel-me", now, siteHash, "触发接收")))
        val guestBackend = TestBackend(emptyList(), mergeGate = { entered.complete(Unit); awaitCancellation() })
        val host = testHost(hostBackend)
        val guestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mg = PhoneSyncSessionManager()
        try {
            val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val guestJob = guestScope.launch(Dispatchers.IO) {
                try {
                    PhoneSyncWire.runGuest(host.invite, PhoneSyncOptions(ALL), "将取消", guestBackend, gg, timing = timing())
                } catch (_: CancellationException) {
                } catch (_: Exception) {
                } finally { mg.finish(gg) }
            }
            withTimeout(2_000) { entered.await() }
            mg.cancel()
            withTimeout(3_000) { guestJob.cancelAndJoin() }
            assertTrue("Host remains listening for same-session reconnect after transport drop", host.result.isActive)
            host.manager.cancel()
            withTimeout(4_000) { host.result.await() }
            assertFalse(guestJob.isActive)
            assertEquals(0, guestBackend.committed.size)
            assertFalse(hostBackend.committed.any { it.id == "guest-phantom" })
        } finally {
            guestScope.cancel()
            host.closeHost()
        }
    }

    @Test fun stalledTlsPeerTimesOutAndHostKeepsAcceptingValidGuestAfterwards() = runBlocking<Unit> {
        // Guest read timeout against a TLS server that never sends phoneChallenge.
        val silentIdentity = PhoneSyncTls.generate()
        val silentServer = PhoneSyncTls.serverSocket(silentIdentity, "127.0.0.1", 0)
        val silentInvite = PhoneSyncInvite.create("127.0.0.1", silentServer.localPort, silentIdentity.pin)
        val silentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val silentJob = silentScope.launch {
            runCatching {
                val s = silentServer.accept() as SSLSocket
                try { s.startHandshake(); delay(2_000) } finally { s.close() }
            }
        }
        try {
            val mg = PhoneSyncSessionManager()
            val gg = mg.start(silentInvite.sid, silentInvite.expiresAt + 20_000)
            val backend = TestBackend(emptyList())
            val start = System.currentTimeMillis()
            val error = try {
                PhoneSyncWire.runGuest(silentInvite, PhoneSyncOptions(ALL), "G", backend, gg, timing = timing(authMs = 350))
                null
            } catch (e: Throwable) { e } finally { mg.finish(gg) }
            assertTrue("Expected timeout, got $error", error is SocketTimeoutException || error is SocketException)
            assertTrue(System.currentTimeMillis() - start < 3_000)
            assertEquals(0, backend.mergeCalls)
        } finally {
            runCatching { silentServer.close() }
            silentScope.cancel()
            silentJob.cancelAndJoin()
        }

        // Stalled pre-TLS client on host times out without poisoning the pending invite.
        val hostBackend = TestBackend(listOf(SyncRow(HISTORY, "after-stall", System.currentTimeMillis(), siteHash, "恢复后同步")))
        val host = testHost(hostBackend, t = timing(authMs = 300))
        try {
            Socket("127.0.0.1", host.invite.port).use { stalled ->
                stalled.getOutputStream().write(ByteArray(4) { 0x16 })
                delay(600)
            }
            val guestBackend = TestBackend(emptyList())
            val mg = PhoneSyncSessionManager()
            val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
            try {
                PhoneSyncWire.runGuest(host.invite, PhoneSyncOptions(ALL), "恢复访客", guestBackend, gg, timing = timing())
            } finally { mg.finish(gg) }
            assertTrue(withTimeout(3_000) { host.result.await() }.isSuccess)
            assertTrue(guestBackend.historyIds().contains("after-stall"))
        } finally { host.closeHost() }
    }

    private class WireRepoBackend(
        private val source: List<SyncRow>, budgetMs: Long,
        private val fetchImpl: suspend (SyncRow) -> Repository?
    ) : PhoneSyncBackend {
        private val library = PhoneSyncDeferredLibrary(fetchBudgetMs = budgetMs)
        val appended = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val present = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var firstFetchAt = 0L
        @Volatile var lastMergeAt = 0L

        override fun beginSession() = library.clear()
        override fun snapshot(scopes: Int): List<SyncRow> = source.filter { it.scope and scopes != 0 }
        override suspend fun merge(incoming: List<SyncRow>, scopes: Int, guard: () -> Unit): PhoneSyncMergeResult {
            library.record(incoming)
            guard()
            lastMergeAt = System.currentTimeMillis()
            return PhoneSyncMergeResult(0, 0)
        }
        override suspend fun finishDeferred(guard: () -> Unit): PhoneSyncMergeResult =
            library.finish(
                existingAddresses = { present.toSet() },
                fetch = { row ->
                    if (firstFetchAt == 0L) firstFetchAt = System.currentTimeMillis()
                    fetchImpl(row)
                },
                append = { repos, check ->
                    check()
                    var added = 0
                    for (repo in repos) if (present.add(linkAddress(repo.origin))) {
                        appended.add(repo.origin)
                        added++
                    }
                    added
                },
                applyBookmarks = { PhoneSyncMergeResult(0, 0) },
                guard = guard
            )
    }

    private fun repoFixture(url: String) = Repository(url, "仓库", JSONObject().put("vod", "[]"), emptyList(), emptyList())

    @Test fun hostStarterInvokesOnFinishedOnSuccessAndFailureAndSilentOnManualClose() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manager = PhoneSyncSessionManager()
            val busy = java.util.concurrent.atomic.AtomicBoolean(true)
            val finished = CompletableDeferred<Pair<PhoneSyncReport?, Throwable?>>()
            val hostBackend = TestBackend(listOf(SyncRow(HISTORY, "hs", System.currentTimeMillis(), siteHash, "主机")))
            val handle = startPhoneSyncHost(scope, PhoneSyncOptions(HISTORY, PhoneSyncDirection.HOST_TO_GUEST), "Host",
                "127.0.0.1", hostBackend, manager, timing = timing(), bindHost = "127.0.0.1",
                onFinished = { report, failure -> busy.set(false); finished.complete(report to failure) })
            val guestBackend = TestBackend(emptyList())
            val mgG = PhoneSyncSessionManager()
            val gg = mgG.start(handle.invite.sid, handle.invite.expiresAt + 20_000)
            try {
                PhoneSyncWire.runGuest(handle.invite, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH), "Guest", guestBackend, gg, timing = timing())
            } finally { mgG.finish(gg) }
            val okResult = withTimeout(5_000) { finished.await() }
            assertNotNull(okResult.first)
            assertNull(okResult.second)
            assertFalse("Host busy flag must clear on completion", busy.get())
            withTimeout(3_000) { handle.job.join() }
            assertTrue(guestBackend.historyIds().contains("hs"))

            val managerF = PhoneSyncSessionManager()
            val busyF = java.util.concurrent.atomic.AtomicBoolean(true)
            val finishedF = CompletableDeferred<Pair<PhoneSyncReport?, Throwable?>>()
            val failingBackend = object : PhoneSyncBackend by TestBackend(emptyList()) {
                override suspend fun merge(incoming: List<SyncRow>, scopes: Int, guard: () -> Unit): PhoneSyncMergeResult =
                    throw UserProblem("simulated-merge-failure")
            }
            val handleF = startPhoneSyncHost(scope, PhoneSyncOptions(HISTORY), "Host", "127.0.0.1",
                failingBackend, managerF, timing = timing(), bindHost = "127.0.0.1",
                onFinished = { report, failure -> busyF.set(false); finishedF.complete(report to failure) })
            val mgGF = PhoneSyncSessionManager()
            val ggF = mgGF.start(handleF.invite.sid, handleF.invite.expiresAt + 20_000)
            try {
                PhoneSyncWire.runGuest(handleF.invite, PhoneSyncOptions(HISTORY), "Guest",
                    TestBackend(listOf(SyncRow(HISTORY, "in", System.currentTimeMillis(), siteHash, "传入"))), ggF, timing = timing())
            } catch (_: Throwable) { } finally { mgGF.finish(ggF) }
            val failResult = withTimeout(5_000) { finishedF.await() }
            assertNull(failResult.first)
            assertNotNull(failResult.second)
            assertFalse("Host busy flag must clear on failure too", busyF.get())
            withTimeout(3_000) { handleF.job.join() }

            val managerC = PhoneSyncSessionManager()
            val finishedC = CompletableDeferred<Pair<PhoneSyncReport?, Throwable?>>()
            val handleC = startPhoneSyncHost(scope, PhoneSyncOptions(HISTORY), "Host", "127.0.0.1",
                TestBackend(emptyList()), managerC, timing = timing(), bindHost = "127.0.0.1",
                onFinished = { report, failure -> finishedC.complete(report to failure) })
            handleC.close()
            withTimeout(3_000) { handleC.job.join() }
            delay(150)
            assertFalse("Manual cancel must not emit a late finish callback", finishedC.isCompleted)
        } finally { scope.cancel() }
    }

    @Test fun wireAcksStayFastWhenDeferredRepoFetchExceedsRoundTimeout() = runBlocking<Unit> {
        val urlA = "https://example.org/fast-box.json"
        val urlB = "https://example.org/slow-b-box.json"
        val urlC = "https://example.org/slow-c-box.json"
        val hostBackend = TestBackend(
            listOf(SyncRow(REPOS, urlA, 10, title = "A"), SyncRow(REPOS, urlB, 11, title = "B"), SyncRow(REPOS, urlC, 12, title = "C"))
        )
        val guestBackend = WireRepoBackend(emptyList(), budgetMs = 600L) { row ->
            if (row.id == urlA) { delay(50); repoFixture(row.id) } else { delay(30_000); null }
        }
        val startedAt = System.nanoTime()
        val reports = pair(
            hostBackend, guestBackend,
            hostOptions = PhoneSyncOptions(REPOS, PhoneSyncDirection.BOTH),
            guestOptions = PhoneSyncOptions(REPOS, PhoneSyncDirection.BOTH),
            t = timing(authMs = 4_000, roundMs = 1_200)
        )
        val elapsed = (System.nanoTime() - startedAt) / 1_000_000L
        assertTrue("Session must not block on slow repo fetch (took ${elapsed}ms)", elapsed in 300L..4_000L)
        assertTrue(guestBackend.lastMergeAt > 0L)
        assertTrue("Repo fetch must start after the final merge/ACK phase", guestBackend.firstFetchAt >= guestBackend.lastMergeAt)
        assertEquals(listOf(urlA), guestBackend.appended)
        assertEquals("Only the actually appended repo counts as applied", 1, reports.second.applied)
        assertEquals("Two unconfirmed slow repos must be reported deferred, never as success", 2, reports.second.deferred)
    }

    private fun basePsync(sid: String, g: PhoneSyncGrant) = JSONObject().put("kind", "psync").put("v", 1)
        .put("sid", sid).put("seq", 1).put("scopes", g.scopes).put("dir", g.direction.wire)
        .put("clock", System.currentTimeMillis()).put("rows", JSONArray()).put("remaining", 0).put("done", true)

    @Test fun ninetySecondClockSkewStillSyncsFreshRowsAndRejectsBeyondTolerance() = runBlocking<Unit> {
        val guestClock = { System.currentTimeMillis() + 90_000L }
        val skewedRow = SyncRow(HISTORY, "skewed-90s-row", guestClock(), siteHash, "偏快设备新片", "主线", "第1集", 20_000, 90_000)
        val hostBackend = TestBackend(emptyList())
        val guestBackend = TestBackend(listOf(skewedRow))
        val host = testHost(hostBackend, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH))
        try {
            val managerG = PhoneSyncSessionManager()
            val guardG = managerG.start(host.invite.sid, System.currentTimeMillis() + 180_000L)
            guardG.boundRemaining(60_000L)
            val guestReport = PhoneSyncWire.runGuest(host.invite, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH),
                "偏快访客", guestBackend, guardG, timing = timing(), clock = guestClock)
            val hostReport = withTimeout(5_000) { host.result.await() }
            assertTrue(hostReport.isSuccess)
            assertTrue(hostBackend.historyIds().contains("skewed-90s-row"))
            assertEquals(1, guestReport.sent)
            managerG.finish(guardG)
        } finally { host.closeHost() }

        val tooFarBackend = TestBackend(emptyList())
        val tooFarHost = testHost(tooFarBackend, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH))
        try {
            val managerG = PhoneSyncSessionManager()
            val guardG = managerG.start(tooFarHost.invite.sid, System.currentTimeMillis() + 180_000L)
            val error = try {
                PhoneSyncWire.runGuest(tooFarHost.invite, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH),
                    "超容差访客", TestBackend(emptyList()), guardG, timing = timing(),
                    clock = { System.currentTimeMillis() + 150_000L })
                null
            } catch (e: Throwable) { e } finally { managerG.finish(guardG) }
            assertTrue("150s skew must fail handshake, got $error", error is SecurityException || error is UserProblem || error is IOException)
            assertEquals(0, tooFarBackend.mergeCalls)
            tooFarHost.manager.cancel()
            withTimeout(3_000) { tooFarHost.result.await() }
        } finally { tooFarHost.closeHost() }
    }

    @Test fun malformedIndividualRowsAreSkippedAndCountedWithoutKillingSession() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val good = SyncRow(HISTORY, "good-kept", now - 500, siteHash, "正常影片", "主线", "第1集", 1_000, 10_000)
        val credentialTitle = SyncRow(HISTORY, "bad-cookie", now - 400, siteHash, "Cookie: secret", "主线", "1", 0, 100)
        val tooFuture = SyncRow(HISTORY, "bad-future", now + 90_000, siteHash, "远超时间", "主线", "1", 0, 100)
        val backend = TestBackend(emptyList())
        val hostOptions = PhoneSyncOptions(HISTORY, PhoneSyncDirection.GUEST_TO_HOST)
        val host = testHost(backend, hostOptions)
        try {
            val tls = PhoneSyncTls.clientSocket(host.invite, timing())
            val mg = PhoneSyncSessionManager()
            val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val (io, grant) = PhoneSyncWire.clientHandshake(tls, host.invite, hostOptions, "测试客", timing(), gg)
            fun frame(seq: Int, rows: JSONArray, remaining: Int, done: Boolean) = JSONObject()
                .put("kind", "psync").put("v", 1).put("sid", host.invite.sid).put("seq", seq)
                .put("scopes", grant.scopes).put("dir", grant.direction.wire).put("clock", System.currentTimeMillis())
                .put("rows", rows).put("remaining", remaining).put("done", done)
            tls.soTimeout = 5_000
            io.send(frame(1, JSONArray().put(good.json()).put(credentialTitle.json()).put(tooFuture.json()), 1, false))
            val ack1 = io.receive()
            assertEquals("psyncAck", ack1.text("kind"))
            io.send(frame(2, JSONArray(), 0, true))
            val ack2 = io.receive()
            assertTrue(ack2.optBoolean("done"))
            tls.close()
            mg.finish(gg)

            val hr = withTimeout(5_000) { host.result.await() }
            assertTrue("Host should complete after skipping invalid rows, got ${hr.exceptionOrNull()}", hr.isSuccess)
            assertEquals(1, backend.received.size)
            assertEquals("good-kept", backend.received.single().id)
            assertEquals(1, hr.getOrThrow().received)
            assertTrue("Expected skipped rows in report, got $hr", hr.getOrThrow().skipped >= 2)
        } finally { host.closeHost() }
    }

    @Test fun badProofNoiseAboveOldThreeFailureCapDoesNotCloseListener() = runBlocking<Unit> {
        val backend = TestBackend(listOf(SyncRow(HISTORY, "survives-noise", System.currentTimeMillis(), siteHash, "噪声后同步")))
        val host = testHost(backend)
        try {
            repeat(6) {
                val tls = PhoneSyncTls.clientSocket(host.invite, timing())
                val io = LinkFrames(tls.inputStream, tls.outputStream)
                io.receive()
                io.send(JSONObject().put("kind", "phoneAuth").put("v", 1).put("sid", host.invite.sid)
                    .put("nonce", "6".repeat(64)).put("name", "杂包").put("scopes", HISTORY)
                    .put("dir", "both").put("clock", System.currentTimeMillis()).put("proof", "0".repeat(64)))
                runCatching { io.receive() }
                tls.close()
            }
            assertTrue(host.result.isActive)
            assertEquals(PhoneSyncWire.MAX_UNAUTH_FAILURES, 15)
            val guestBackend = TestBackend(emptyList())
            pairRunOnHost(host, guestBackend)
            assertTrue(withTimeout(5_000) { host.result.await() }.isSuccess)
            assertTrue(guestBackend.historyIds().contains("survives-noise"))
        } finally { host.closeHost() }
    }

    private suspend fun pairRunOnHost(host: TestHost, guestBackend: TestBackend): PhoneSyncReport {
        val mg = PhoneSyncSessionManager()
        val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
        return try {
            PhoneSyncWire.runGuest(host.invite, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH), "正常访客", guestBackend, gg, timing = timing())
        } finally { mg.finish(gg) }
    }

    @Test fun authenticatedDropReconnectsWithSameSidAndResumesCursor() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val hostRows = (1..(MAX_ROWS + 10)).map { SyncRow(FAVORITES, "fav-$it", now - 1_000, siteHash, "收藏$it") }
        val values = mutableMapOf<String, String>()
        val hostLedger = cursorLedger(values)
        val hostBackend = TestBackend(hostRows)
        val hostOptions = PhoneSyncOptions(FAVORITES, PhoneSyncDirection.HOST_TO_GUEST)
        val host = testHost(hostBackend, hostOptions, cursors = hostLedger)
        try {
            val firstTls = PhoneSyncTls.clientSocket(host.invite, timing())
            val mg1 = PhoneSyncSessionManager()
            val gg1 = mg1.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val (io1, grant1) = PhoneSyncWire.clientHandshake(firstTls, host.invite, hostOptions, "先掉线访客", timing(), gg1)
            firstTls.soTimeout = 5_000
            io1.send(JSONObject().put("kind", "psync").put("v", 1).put("sid", host.invite.sid).put("seq", 1)
                .put("scopes", grant1.scopes).put("dir", grant1.direction.wire).put("clock", System.currentTimeMillis())
                .put("rows", JSONArray()).put("remaining", 0).put("done", true))
            val firstAck = io1.receive()
            assertEquals("psyncAck", firstAck.text("kind"))
            assertEquals(MAX_ROWS, firstAck.getJSONArray("rows").length())
            delay(100)
            // Host just sent psyncAck; without the next inbound psync the persisted acked cursor stays unadvanced.
            assertEquals("", hostLedger.load(host.invite.sid))
            firstTls.close()
            mg1.cancel()

            val guestReconnectBackend = TestBackend(emptyList())
            val mg2 = PhoneSyncSessionManager()
            val gg2 = mg2.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val guestReport = withTimeout(15_000) {
                PhoneSyncWire.runGuest(host.invite, hostOptions, "重连访客", guestReconnectBackend, gg2, null, timing())
            }
            mg2.finish(gg2)
            val hostReport = withTimeout(5_000) { host.result.await() }

            assertTrue("Host reconnect report should succeed: ${hostReport.exceptionOrNull()}", hostReport.isSuccess)
            assertEquals(hostRows.size, guestReport.received)
            assertEquals(hostRows.size, guestReconnectBackend.favIds().size)
            val orderedIdentities = hostRows.map { it.identity }.sorted()
            assertEquals(orderedIdentities.last(), hostLedger.load(host.invite.sid))
        } finally { host.closeHost() }
    }

    @Test fun hostCommitsAckedCursorOnlyAfterNextPeerFrameAndResendsUnackedTail() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val hostRows = (1..(MAX_ROWS * 2 + 20)).map { SyncRow(FAVORITES, "tail-$it", now - 1_000, siteHash, "尾$it") }
        val values = mutableMapOf<String, String>()
        val hostLedger = cursorLedger(values)
        val hostBackend = TestBackend(hostRows)
        val hostOptions = PhoneSyncOptions(FAVORITES, PhoneSyncDirection.HOST_TO_GUEST)
        val host = testHost(hostBackend, hostOptions, cursors = hostLedger)
        try {
            val firstTls = PhoneSyncTls.clientSocket(host.invite, timing())
            val mg1 = PhoneSyncSessionManager()
            val gg1 = mg1.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val (io1, grant1) = PhoneSyncWire.clientHandshake(firstTls, host.invite, hostOptions, "部分确认访客", timing(), gg1)
            firstTls.soTimeout = 5_000
            fun guestFrame(seq: Int) = JSONObject().put("kind", "psync").put("v", 1).put("sid", host.invite.sid)
                .put("seq", seq).put("scopes", grant1.scopes).put("dir", grant1.direction.wire)
                .put("clock", System.currentTimeMillis()).put("rows", JSONArray()).put("remaining", 0).put("done", true)

            io1.send(guestFrame(1))
            val ack1 = io1.receive()
            assertEquals(MAX_ROWS, ack1.getJSONArray("rows").length())
            assertEquals("", hostLedger.load(host.invite.sid))

            // Second psync acknowledges page 1; ack2 carries page 2 which remains unacknowledged on drop.
            io1.send(guestFrame(2))
            val ack2 = io1.receive()
            assertEquals(MAX_ROWS, ack2.getJSONArray("rows").length())
            assertFalse(ack2.optBoolean("done"))
            val orderedIdentities = hostRows.map { it.identity }.sorted()
            val expectedAcked = orderedIdentities[MAX_ROWS - 1]
            withTimeout(3_000) {
                while (hostLedger.load(host.invite.sid) != expectedAcked) delay(15)
            }
            assertEquals(expectedAcked, hostLedger.load(host.invite.sid))
            firstTls.close()
            mg1.cancel()

            val guestBackend = TestBackend(emptyList())
            val mg2 = PhoneSyncSessionManager()
            val gg2 = mg2.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val guestReport = withTimeout(15_000) {
                PhoneSyncWire.runGuest(host.invite, hostOptions, "续传访客", guestBackend, gg2, null, timing())
            }
            mg2.finish(gg2)
            assertTrue(withTimeout(5_000) { host.result.await() }.isSuccess)
            // Reconnect resumes from acked end of page 1, resending unacknowledged page 2 + page 3 via LWW merge.
            assertEquals(hostRows.size - MAX_ROWS, guestReport.received)
            assertEquals(hostRows.size - MAX_ROWS, guestBackend.favIds().size)
            assertEquals(orderedIdentities.last(), hostLedger.load(host.invite.sid))
        } finally { host.closeHost() }
    }

    @Test fun guestFallsBackToCandidateIpWhenPrimaryAddressFails() = runBlocking<Unit> {
        val hostBackend = TestBackend(listOf(SyncRow(HISTORY, "candidate-ok", System.currentTimeMillis(), siteHash, "备用地址片")))
        val host = testHost(hostBackend)
        val guestBackend = TestBackend(emptyList())
        try {
            val candidateInvite = host.invite.copy(host = "10.255.255.1", candidates = listOf("127.0.0.1"))
            assertEquals(listOf("10.255.255.1", "127.0.0.1"), candidateInvite.candidateHosts())
            val fastTiming = PhoneSyncTiming(inviteTtlMs = 30_000L, sessionWindowMs = 20_000L,
                connectTimeoutMs = 800, authTimeoutMs = 4_000, roundTimeoutMs = 5_000)
            val mg = PhoneSyncSessionManager()
            val gg = mg.start(host.invite.sid, host.invite.expiresAt + 20_000)
            val report = try {
                PhoneSyncWire.runGuest(candidateInvite, PhoneSyncOptions(HISTORY, PhoneSyncDirection.BOTH),
                    "候选回退客", guestBackend, gg, timing = fastTiming)
            } finally { mg.finish(gg) }
            assertTrue(guestBackend.historyIds().contains("candidate-ok"))
            assertTrue(report.received >= 1)
            assertTrue(withTimeout(5_000) { host.result.await() }.isSuccess)
        } finally { host.closeHost() }
    }

    private fun testProof(code: String, message: String): String {
        val key = code.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            .doFinal("LGPS1:$message".toByteArray())
        return mac.joinToString("") { "%02x".format(it) }
    }
}
