package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.catalogPresentation
import cn.liuguang.cinema.ui.SnackbarNoticeGate
import cn.liuguang.cinema.ui.SpiderActionRequest
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RepoInitLifecycleTest {
    private val jarA = "a".repeat(64)
    private val jarB = "b".repeat(64)
    private val scope1 = "scope-one"

    @Test fun firstInitRunsOnceAndRoutineSearchAndSiteSwitchSkipUntilConfigChanges() {
        val lifecycle = RepoInitLifecycle()
        val fp = RepoInitLifecycle.configFingerprint(scope1, mapped = false, isolated = false)

        val first = lifecycle.decide(jarA, scope1, fp, caller = "loader", op = "home")
        assertTrue(first.execute)
        assertEquals("EXECUTE_INIT", first.action)
        assertEquals("first_init", first.reason)
        assertEquals(RepoInitState.INITIALIZING, first.state)
        assertEquals(1L, first.generation)
        assertTrue(first.summary("loader", "home").contains("执行初始化"))

        // Concurrent caller while the first init is still running must not re-run Init.
        val during = lifecycle.decide(jarA, scope1, fp, caller = "loader", op = "search")
        assertFalse(during.execute)
        assertEquals(1L, during.generation)

        assertTrue(lifecycle.markReady(jarA, scope1, fp))
        assertEquals(RepoInitState.READY, lifecycle.snapshot(jarA, scope1)!!.state)

        // Repeated search, home and site switches on the same JAR/scope/config are idempotent.
        for (op in listOf("search", "home", "category", "search", "home")) {
            val again = lifecycle.decide(jarA, scope1, fp, caller = "obtain", op = op)
            assertFalse(again.execute)
            assertEquals("IDEMPOTENT_SKIP", again.action)
            assertEquals("already_initialized", again.reason)
            assertEquals(1L, again.generation)
            assertTrue(again.summary("obtain", op).contains("幂等跳过"))
        }

        // A real settings/config fingerprint change re-initializes with config_changed.
        val fp2 = RepoInitLifecycle.configFingerprint(scope1, mapped = true, isolated = false)
        assertNotEquals(fp, fp2)
        val changed = lifecycle.decide(jarA, scope1, fp2, caller = "loader", op = "search")
        assertTrue(changed.execute)
        assertEquals("config_changed", changed.reason)
        assertEquals(2L, changed.generation)
        assertTrue(lifecycle.markReady(jarA, scope1, fp2))
        assertFalse(lifecycle.decide(jarA, scope1, fp2).execute)

        // A JAR digest change is a separate archive identity -> first_init generation 1.
        val newJar = lifecycle.decide(jarB, scope1, fp2)
        assertTrue(newJar.execute)
        assertEquals("first_init", newJar.reason)
        assertEquals(1L, newJar.generation)

        // Storage/account scope change is tracked independently too.
        val otherScope = lifecycle.decide(jarA, "scope-two", fp)
        assertTrue(otherScope.execute)
        assertEquals(1L, otherScope.generation)
        assertEquals(RepoInitState.READY, lifecycle.snapshot(jarA, scope1)!!.state)
    }

    @Test fun failureDoesNotPoisonLifecycleAndExplicitResetForcesFirstInit() {
        val lifecycle = RepoInitLifecycle()
        val fp = RepoInitLifecycle.configFingerprint(scope1, false, false)
        assertTrue(lifecycle.decide(jarA, scope1, fp).execute)
        assertTrue(lifecycle.markFailed(jarA, scope1, fp))
        assertEquals(RepoInitState.FAILED, lifecycle.snapshot(jarA, scope1)!!.state)
        assertFalse(lifecycle.markReady(jarA, scope1, fp))

        val retry = lifecycle.decide(jarA, scope1, fp)
        assertTrue(retry.execute)
        assertEquals("first_init", retry.reason)
        assertEquals(2L, retry.generation)
        assertTrue(lifecycle.markReady(jarA, scope1, fp))

        lifecycle.reset(jarA, reason = "privacy_changed")
        assertNull(lifecycle.snapshot(jarA, scope1))
        val afterReset = lifecycle.decide(jarA, scope1, fp)
        assertTrue(afterReset.execute)
        assertEquals("first_init", afterReset.reason)
    }

    @Test fun cancellationAndOrdinaryQueryErrorsRetainHealthySessionWhileFatalFaultsDoNot() {
        // Caller job cancelled by switching site or re-searching.
        assertTrue(shouldRetainSession(false, CancellationException("switch site")))
        assertTrue(shouldRetainSession(false, CancellationException("search superseded")))
        assertTrue(shouldRetainSession(false, DirectoryHost.DirectoryDismissed()))
        // Ordinary business / query failures.
        assertTrue(shouldRetainSession(false, UserProblem("站点没有返回作品详情")))
        assertTrue(shouldRetainSession(false, IllegalArgumentException("bad ext")))
        // Fatal transport / startup / call timeout / pipe failures close only the broken connection.
        assertFalse(shouldRetainSession(false, DirectorySessionStartupException()))
        assertFalse(shouldRetainSession(false, DirectorySessionCallTimeoutException()))
        assertFalse(shouldRetainSession(false, DirectoryPipeException(DirectoryFault.PIPE_EMPTY)))
        assertFalse(shouldRetainSession(false, DirectoryPipeException(DirectoryFault.PROCESS)))
        // Privacy mode (ephemeral) or already-dead connections are never retained.
        assertFalse(shouldRetainSession(true, null))
        assertFalse(shouldRetainSession(false, null, connectionAlive = false))
        val timeout = runCatching { kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(10L) { kotlinx.coroutines.delay(2_000L) }
        } }.exceptionOrNull()
        assertTrue(timeout is kotlinx.coroutines.TimeoutCancellationException)
        assertFalse(shouldRetainSession(false, timeout))

        // Timeout crossing CatalogMemo single-flight + nested IO/coroutineScope/withTimeoutOrNull must still drop a hung session.
        var caughtAcrossMemo: Throwable? = null
        val settled = java.util.concurrent.CountDownLatch(1)
        kotlinx.coroutines.runBlocking {
            val memo = cn.liuguang.cinema.data.CatalogMemo()
            val key = cn.liuguang.cinema.data.CatalogMemo.Key("s1", 1L, cn.liuguang.cinema.data.CatalogRequest("category", "hang"))
            val result = kotlinx.coroutines.withTimeoutOrNull(40L) {
                memo.read(key) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        kotlinx.coroutines.coroutineScope {
                            try {
                                kotlinx.coroutines.withTimeoutOrNull(68_000L) {
                                    kotlinx.coroutines.delay(5_000L)
                                    cn.liuguang.cinema.data.CatalogPage()
                                } ?: error("inner timeout")
                            } catch (t: Throwable) {
                                caughtAcrossMemo = t
                                throw t
                            } finally {
                                settled.countDown()
                            }
                        }
                    }
                }
            }
            assertNull(result)
        }
        assertTrue(settled.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("Hung query cancelled by caller timeout across CatalogMemo must discard session: $caughtAcrossMemo",
            shouldRetainSession(false, caughtAcrossMemo))
    }

    @Test fun sessionPoolEvictionClosesDeadFirstThenExactTokenIdleAt24Cap() {
        class Fake(val token: String, var alive: Boolean = true, var active: Int = 0, var closed: Boolean = false)
        val map = LinkedHashMap<String,Fake>(32,1f,true)
        for (i in 0 until 24) map["tok$i"] = Fake("tok$i",active = if (i == 0) 1 else 0)
        // Access tok1 so tok2 is the LRU idle entry.
        map["tok1"]
        val closedTokens = mutableListOf<String>()
        // Helper must make size < limit before the new connection is inserted.
        assertTrue(makeRoomForSessions(map,24,token={it.token},alive={it.alive},idle={it.active==0}) { closedTokens += it.token; it.closed = true })
        assertEquals(23,map.size)
        assertEquals(listOf("tok2"),closedTokens)
        map["tok-in"] = Fake("tok-in")
        assertEquals(24,map.size)
        // A dead entry is reclaimed before evicting any live idle session.
        map.values.first { it.token == "tok5" }.alive = false
        assertTrue(makeRoomForSessions(map,24,token={it.token},alive={it.alive},idle={it.active==0}) { closedTokens += it.token; it.closed = true })
        assertTrue("tok5" in closedTokens)
        assertEquals(23,map.size)
        // All slots occupied by active readers refuses cleanly without closing any.
        map["tok-active"] = Fake("tok-active")
        map.values.forEach { it.active = 1 }
        assertEquals(24,map.size)
        assertFalse(makeRoomForSessions(map,24,token={it.token},alive={it.alive},idle={it.active==0}) { it.closed = true })
        assertEquals(24,map.size)
    }

    @Test fun initStatusNoticeDedupesOnlyNonInteractiveRepeatsAndKeepsLoginAndInteractivePrompts() {
        val gate = RepoInitNoticeGate()
        val key = "$jarA:scope1"
        val status = "组件资源正在初始化，请稍候"
        assertTrue(gate.shouldDeliver(key, status, interactive = false))
        assertFalse(gate.shouldDeliver(key, status, interactive = false))
        // Different JAR/config scope or a genuinely new message still shows.
        assertTrue(gate.shouldDeliver("$jarB:scope1", status, interactive = false))
        assertTrue(gate.shouldDeliver(key, "另一条初始化状态提示", interactive = false))

        // Interactive windows and login/scan prompts are never deduped away.
        assertTrue(gate.shouldDeliver(key, status, interactive = true))
        assertTrue(gate.shouldDeliver(key, status, interactive = true))
        val login = "请扫码登录夸克网盘"
        assertTrue(gate.shouldDeliver(key, login, interactive = false))
        assertTrue(gate.shouldDeliver(key, login, interactive = false))
        assertFalse(gate.shouldDeliver(key, "   ", interactive = false))
    }

    @Test fun blankActionIdOrBlankControlsInTypeMsgAreNotInteractiveDialogs() {
        val initVariants = listOf(
            """{"type":"msg","msg":"仓库初始化中，请稍候","actionId":""}""",
            """{"type":"msg","msg":"正在加载组件","action":""}""",
            """{"type":"msg","msg":"加载中","poll":""}""",
            """{"type":"msg","msg":"初始化资源","imageUrl":"  "}""",
            """{"type":"msg","msg":"初始化二维码占位","qrcode":""}""",
            """{"type":"msg","msg":"正在初始化组件"}"""
        )
        for (raw in initVariants) assertNull("Should not open modal for: $raw", catalogPresentation(raw))

        // Real commands, forms, QR codes and login requests are still preserved verbatim.
        val realPrompts = listOf(
            """{"type":"msg","msg":"请扫码登录夸克网盘"}""",
            """{"type":"msg","msg":"请配置夸克网盘 cookie"}""",
            """{"actionId":"open","type":"msg","msg":"打开配置"}""",
            """{"type":"msg","actionId":"local-only","msg":"请在应用内操作"}""",
            """{"type":"qrcode","msg":"https://qr.example/code.png"}""",
            """{"type":"input","actionId":"save","fields":[{"id":"cookie","name":"Cookie"}]}"""
        )
        for (raw in realPrompts) {
            val payload = catalogPresentation(raw)
            assertNotNull("Expected presentation for: $raw", payload)
            assertTrue(payload!!.length <= 65536)
        }
    }

    @Test fun extensionNoticeIsClaimedOncePerSiteAndCatalogGeneration() {
        val tracker = ExtensionNoticeTracker()
        assertTrue(tracker.claim("site-a", 1L))
        // Switching away and back, or reloading home on the same generation, never repeats.
        assertFalse(tracker.claim("site-a", 1L))
        assertTrue(tracker.claim("site-b", 1L))
        assertFalse(tracker.claim("site-b", 1L))
        // Real catalog config generation change allows one new notice.
        assertTrue(tracker.claim("site-a", 2L))
        assertFalse(tracker.claim("site-a", 2L))
        tracker.reset()
        assertTrue(tracker.claim("site-a", 2L))
    }

    @Test fun snackbarConsumptionDropsConsecutiveDuplicatesWithoutSwallowingDifferentMessages() {
        val gate = SnackbarNoticeGate(repeatWindowMs = 1_500L)
        assertTrue(gate.accept("仓库已初始化", 1_000L))
        assertFalse(gate.accept("仓库已初始化", 1_500L))
        assertTrue(gate.accept("目录缓存已清理", 1_510L))
        assertTrue(gate.accept("仓库已初始化", 1_520L))
        assertTrue(gate.accept("仓库已初始化", 5_000L))
        assertFalse(gate.accept("", 6_000L))
    }

    @Test fun actionDialogTokenAndRuntimeLruDefaultsStayStableAcrossRecomposition() {
        val site = Site("https://repo.example/box", "s1", "示例", 3, "csp_Demo")
        val a = SpiderActionRequest(site, "示例", "{}", onAuthorized = {})
        val b = SpiderActionRequest(site, "示例", "{}", onAuthorized = { a.hashCode() })
        assertNotEquals(a.sessionToken, b.sessionToken)
        assertEquals(a.sessionToken, a.sessionToken)

        var disposed = 0
        val lru = RuntimeLru<String>(24) { disposed++ }
        val leases = (0 until 18).map { i -> lru.acquire("session-$i") { "rt-$i" } }
        leases.forEach { it.release() }
        assertEquals(0, disposed)
        lru.closeAll()
        assertEquals(18, disposed)
    }
}
