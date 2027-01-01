package cn.liuguang.cinema

import cn.liuguang.cinema.data.UserProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class RepoSyncEngineTest {
    private data class FakeSite(val id: String, val name: String)

    private fun engine(
        parallel: Int = 4,
        timeoutMs: Long = 5_000L,
        emit: (RepoSyncState) -> Unit = {}
    ) = RepoSyncEngine<FakeSite>(
        parallel = parallel,
        perSiteTimeoutMs = timeoutMs,
        keyOf = { it.id },
        nameOf = { it.name },
        safeError = { e ->
            (e.message ?: "错误").replace(Regex("https?://\\S+"), "远程地址").take(48)
        },
        emit = emit
    )

    @Test fun allSitesLoadInBoundedParallelWithEveryStatusReported() = runBlocking {
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val snapshots = Collections.synchronizedList(mutableListOf<RepoSyncState>())
        val sites = (1..24).map { FakeSite("s$it", "站点$it") }
        var final: RepoSyncState? = null
        engine(parallel = 4, emit = {
            snapshots.add(it)
            if (it.finished) final = it
        }).run(
            runId = 1L, origin = "origin-a", repoName = "测试仓",
            sitesAfterSync = { sites },
            syncRepo = { delay(20); "已同步仓库清单（${sites.size} 站）" }
        ) { site ->
            val now = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, now) }
            try {
                delay(60)
                if (site.id in setOf("s3", "s9")) throw IllegalStateException("上游 503 https://secret.example/x?token=abc")
                "8 部影片"
            } finally {
                active.decrementAndGet()
            }
        }
        val result = requireNotNull(final)
        assertTrue(maxActive.get() >= 2)
        assertTrue(maxActive.get() <= 4)
        assertEquals(24, result.rows.size)
        assertEquals(22, result.successCount)
        assertEquals(2, result.failedCount)
        assertEquals(24, result.done)
        assertEquals(0, active.get())
        assertTrue(result.rows.all { it.stage == RepoSyncStage.Success || it.stage == RepoSyncStage.Failed })
        assertTrue(result.summary.contains("成功 22/24") && result.summary.contains("失败 2"))
        assertFalse(result.rows.filter { it.stage == RepoSyncStage.Failed }.any { it.detail.contains("http") })
        assertTrue(snapshots.size > 10)
    }

    @Test fun repositoryConfigFailureKeepsSitesRefreshingAndIsReportedSeparately() = runBlocking {
        var final: RepoSyncState? = null
        engine(parallel = 3, emit = { if (it.finished) final = it }).run(
            runId = 2L, origin = "origin-b", repoName = "配置失败仓",
            sitesAfterSync = { listOf(FakeSite("a", "A"), FakeSite("b", "B"), FakeSite("c", "C")) },
            syncRepo = { throw UserProblem("没有有效站点，已保留上次的仓库") }
        ) { "已刷新" }
        val result = requireNotNull(final)
        assertEquals(RepoSyncStage.Failed, result.repoStage)
        assertEquals(3, result.successCount)
        assertTrue(result.summary, result.summary.contains("清单未更新") && result.summary.contains("站点 3/3 成功"))
    }

    @Test fun slowSiteTimeoutDoesNotCancelSiblings() = runBlocking {
        var final: RepoSyncState? = null
        val start = System.currentTimeMillis()
        engine(parallel = 3, timeoutMs = 300L, emit = { if (it.finished) final = it }).run(
            runId = 3L, origin = "origin-c", repoName = "超时仓",
            sitesAfterSync = { (1..6).map { FakeSite("t$it", "T$it") } },
            syncRepo = { "清单正常" }
        ) { site ->
            if (site.id == "t1") delay(10_000) else delay(40)
            "ok"
        }
        val elapsed = System.currentTimeMillis() - start
        val result = requireNotNull(final)
        assertEquals(5, result.successCount)
        assertEquals(1, result.failedCount)
        assertEquals("响应超时", result.rows.first { it.key == "t1" }.detail)
        assertTrue("timeout isolation took ${elapsed}ms", elapsed < 3_000L)
    }

    @Test fun cancellationStopsQueuedWorkAndReportsCancelledSummary() = runBlocking {
        val started = Collections.synchronizedList(mutableListOf<String>())
        val snapshots = Collections.synchronizedList(mutableListOf<RepoSyncState>())
        val sites = (1..20).map { FakeSite("c$it", "C$it") }
        val job = launch {
            engine(parallel = 2, timeoutMs = 10_000L, emit = { snapshots.add(it) }).run(
                runId = 4L, origin = "origin-d", repoName = "取消仓",
                sitesAfterSync = { sites },
                syncRepo = { "清单正常" }
            ) { site ->
                started.add(site.id)
                delay(5_000)
                "完成"
            }
        }
        delay(350)
        job.cancelAndJoin()
        assertTrue("cancelled job must finish without hanging", job.isCancelled)
        val last = snapshots.last()
        assertTrue(last.finished)
        assertTrue(last.summary.contains("已取消"))
        assertEquals(0, last.rows.count { it.stage == RepoSyncStage.Running || it.stage == RepoSyncStage.Queued })
        assertTrue("started=${started.size}", started.size < sites.size)
        assertTrue(last.successCount + last.failedCount <= 2)
    }

    @Test fun concurrentRowUpdatesNeverLoseStateAcrossLargeRepositories() = runBlocking {
        val sites = (1..80).map { FakeSite("p$it", "P$it") }
        var final: RepoSyncState? = null
        engine(parallel = 16, timeoutMs = 5_000L, emit = { if (it.finished) final = it }).run(
            runId = 5L, origin = "origin-e", repoName = "大仓",
            sitesAfterSync = { sites },
            syncRepo = { "ok" }
        ) { site ->
            delay((site.id.drop(1).toLong() % 7))
            "ok"
        }
        assertEquals(80, requireNotNull(final).successCount)
        assertEquals(80, requireNotNull(final).rows.distinctBy { it.key }.size)
    }

    @Test fun supersededCallbackFilterDropsOldRunEmissions() {
        var currentId = 1L
        val visible = mutableListOf<String>()
        val filteredEmit: (RepoSyncState) -> Unit = { s -> if (s.runId == currentId) visible.add("run-${s.runId}") }
        currentId = 2L
        filteredEmit(RepoSyncState(runId = 1L, origin = "o", repoName = "旧"))
        filteredEmit(RepoSyncState(runId = 2L, origin = "o", repoName = "新"))
        assertEquals(listOf("run-2"), visible)
    }
}
