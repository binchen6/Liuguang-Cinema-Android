package cn.liuguang.cinema

import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class RepoRefreshTest {
    private val origin = "https://repo.example.org/root.json?token=private-token"

    @Test fun pureRepositoryUpdateRunsOnceWithoutPerSiteFanOut() = runBlocking {
        val coordinator = RepoRefreshCoordinator(timeoutMs = 5_000L)
        val events = Collections.synchronizedList(mutableListOf<Boolean>())
        val messages = mutableListOf<String>()
        var repoUpdates = 0
        var siteReloads = 0
        val siteHomeQueries = AtomicInteger(0)

        val outcome = coordinator.refresh(
            origin = origin,
            onRunning = { events.add(it) },
            onMessage = { messages.add(it) },
            updateRepo = { repoUpdates++ },
            reloadSite = {
                siteReloads++
                // Current selected site reloads at most once; sibling sites are never iterated here.
                siteHomeQueries.incrementAndGet()
            }
        )

        assertEquals(RepoRefreshOutcome.Success, outcome)
        assertEquals(1, repoUpdates)
        assertEquals(1, siteReloads)
        assertEquals(1, siteHomeQueries.get())
        assertEquals(listOf(true, false), events)
        assertTrue(messages.isEmpty())
        assertFalse(coordinator.isRunning)
    }

    @Test fun concurrentReentryIsSkippedIdempotentlyWithoutCancellingOrRestartingActiveRun() = runBlocking {
        val coordinator = RepoRefreshCoordinator(timeoutMs = 5_000L)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val runningHistory = mutableListOf<Boolean>()
        var firstUpdates = 0

        var firstReloads = 0
        val first = async {
            coordinator.refresh(
                origin = origin,
                onRunning = { runningHistory.add(it) },
                onMessage = { error("unexpected message: $it") },
                updateRepo = {
                    firstUpdates++
                    entered.complete(Unit)
                    gate.await()
                },
                reloadSite = { firstReloads++ }
            )
        }
        entered.await()
        assertTrue(coordinator.isRunning)

        // Simulate five rapid repeated pull gestures and a different-origin pull while active.
        val repeats = (1..5).map {
            async { coordinator.refresh(origin, { runningHistory.add(it) }, {}, {}, {}) }
        }.map { it.await() }
        val otherRepo = coordinator.refresh("$origin#other", {}, {}, {}, {})

        assertTrue(repeats.all { it == RepoRefreshOutcome.SkippedReentrant })
        assertEquals(RepoRefreshOutcome.SkippedReentrant, otherRepo)
        assertEquals(1, firstUpdates)
        assertEquals(listOf(true), runningHistory)

        gate.complete(Unit)
        assertEquals(RepoRefreshOutcome.Success, withTimeout(2_000L) { first.await() })
        assertEquals(1, firstReloads)
        assertEquals(listOf(true, false), runningHistory)
        assertFalse(coordinator.isRunning)

        // After completion a fresh pull is accepted normally.
        var secondRan = false
        assertEquals(RepoRefreshOutcome.Success,
            coordinator.refresh(origin, {}, {}, { secondRan = true }, {}))
        assertTrue(secondRan)
    }

    @Test fun networkFailureResetsRunningImmediatelyAndRedactsUrlAndCredentials() = runBlocking {
        val coordinator = RepoRefreshCoordinator(timeoutMs = 5_000L)
        var running = true
        val messages = mutableListOf<String>()
        val outcome = coordinator.refresh(
            origin = origin,
            onRunning = { running = it },
            onMessage = { messages.add(it) },
            updateRepo = { throw java.io.IOException("HTTP 502 from $origin cookie=abc123") },
            reloadSite = { fail("reloadSite must not run after failed repo update") }
        )
        assertEquals(RepoRefreshOutcome.Failed, outcome)
        assertFalse(running)
        assertFalse(coordinator.isRunning)
        assertEquals(1, messages.size)
        assertTrue(messages[0].startsWith("仓库更新失败："))
        assertFalse(messages[0].contains("http://", ignoreCase = true))
        assertFalse(messages[0].contains("https://", ignoreCase = true))
        assertFalse(messages[0].contains("private-token"))
        assertFalse(messages[0].contains("cookie=abc123"))
    }

    @Test fun timeoutResetsRunningImmediatelyAndEmitsLightweightMessage() = runBlocking {
        val coordinator = RepoRefreshCoordinator(timeoutMs = 120L)
        var running = true
        val messages = mutableListOf<String>()
        val outcome = coordinator.refresh(
            origin = origin,
            onRunning = { running = it },
            onMessage = { messages.add(it) },
            updateRepo = { awaitCancellation() },
            reloadSite = { fail("reloadSite must not run on timeout") }
        )
        assertEquals(RepoRefreshOutcome.TimedOut, outcome)
        assertFalse(running)
        assertFalse(coordinator.isRunning)
        assertEquals(listOf("仓库更新超时，请稍后重试"), messages)

        // Subsequent retry after timeout works normally.
        assertEquals(RepoRefreshOutcome.Success,
            coordinator.refresh(origin, { running = it }, {}, {}, {}))
        assertFalse(running)
    }

    @Test fun callerCancellationAndJobCancelResetFlagWithoutFailureToast() = runBlocking {
        val coordinator = RepoRefreshCoordinator(timeoutMs = 10_000L)
        var running = false
        val messages = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            coordinator.refresh(
                origin = origin,
                onRunning = { running = it },
                onMessage = { messages.add(it) },
                updateRepo = { entered.complete(Unit); awaitCancellation() },
                reloadSite = {}
            )
        }
        entered.await()
        assertTrue(running)
        job.cancelAndJoin()
        assertFalse(running)
        assertFalse(coordinator.isRunning)
        assertTrue(messages.isEmpty())

        // Also verify cancellation thrown by a suspending callback directly resets state.
        val direct = async {
            coordinator.refresh(origin, { running = it }, { messages.add(it) }, { throw CancellationException("abort") }, {})
        }
        try {
            direct.await()
            fail("CancellationException should propagate")
        } catch (_: CancellationException) {
        }
        assertFalse(running)
        assertFalse(coordinator.isRunning)
        assertTrue(messages.isEmpty())
    }

    @Test fun originLockSerializesSameRepositoryRefreshesAcrossCallers() = runBlocking {
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val jobs = (1..4).map {
            launch {
                RepoRefreshCoordinator.withOriginLock("same-origin") {
                    val now = active.incrementAndGet()
                    maxConcurrent.updateAndGet { maxOf(it, now) }
                    delay(40)
                    active.decrementAndGet()
                }
            }
        }
        jobs.forEach { it.join() }
        assertEquals(1, maxConcurrent.get())
    }
}
