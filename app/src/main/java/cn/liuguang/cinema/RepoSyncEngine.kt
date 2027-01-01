package cn.liuguang.cinema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal enum class RepoSyncStage { Queued, Running, Success, Failed, Cancelled }

internal data class RepoSyncRow(
    val key: String,
    val name: String,
    val stage: RepoSyncStage = RepoSyncStage.Queued,
    val detail: String = ""
)

internal data class RepoSyncState(
    val runId: Long,
    val origin: String,
    val repoName: String,
    val repoStage: RepoSyncStage = RepoSyncStage.Queued,
    val repoDetail: String = "",
    val rows: List<RepoSyncRow> = emptyList(),
    val finished: Boolean = false,
    val summary: String = ""
) {
    val running: Boolean get() = !finished
    val done: Int get() = rows.count {
        it.stage == RepoSyncStage.Success || it.stage == RepoSyncStage.Failed || it.stage == RepoSyncStage.Cancelled
    }
    val successCount: Int get() = rows.count { it.stage == RepoSyncStage.Success }
    val failedCount: Int get() = rows.count { it.stage == RepoSyncStage.Failed }

    fun compactReason(raw: String, limit: Int = 48): String =
        raw.replace(Regex("https?://\\S+"), "远程地址").replace(Regex("[\\r\\n\\t]+"), " ").trim().take(limit)

    fun summaryText(): String {
        if (repoStage == RepoSyncStage.Cancelled && !finished) return "已取消仓库同步（已完成 $done/${rows.size}）"
        val sitePart = when {
            rows.isEmpty() -> "没有可同步的站点"
            failedCount == 0 -> "站点 $successCount/${rows.size} 成功"
            else -> "站点成功 $successCount/${rows.size}，失败 $failedCount"
        }
        val repoPart = when (repoStage) {
            RepoSyncStage.Success -> "清单已更新"
            RepoSyncStage.Failed -> "清单未更新（${compactReason(repoDetail)}）"
            else -> ""
        }
        return "仓库同步结束：$sitePart" + if (repoPart.isNotEmpty()) "；$repoPart" else ""
    }
}

/** Pure orchestration for pull-to-refresh whole-repository sync. Every callback is
 * awaited inside a bounded pool; cancellation marks unfinished work cancelled and
 * rethrows, while per-site timeouts and errors stay isolated to that site's row. */
internal class RepoSyncEngine<T>(
    private val parallel: Int = 4,
    private val perSiteTimeoutMs: Long = 25_000L,
    private val keyOf: (T) -> String,
    private val nameOf: (T) -> String,
    private val safeError: (Throwable) -> String,
    private val emit: (RepoSyncState) -> Unit
) {
    private val lock = Any()

    suspend fun run(
        runId: Long,
        origin: String,
        repoName: String,
        sitesAfterSync: () -> List<T>,
        syncRepo: suspend () -> String,
        loadSite: suspend (T) -> String
    ) {
        var state = RepoSyncState(runId = runId, origin = origin, repoName = repoName)
        fun publish(update: (RepoSyncState) -> RepoSyncState) = synchronized(lock) {
            state = update(state)
            emit(state)
        }
        publish { it }

        try {
            try {
                syncRepo().also {
                    publish { s -> s.copy(repoStage = RepoSyncStage.Success, repoDetail = it) }
                }
            } catch (e: TimeoutCancellationException) {
                publish { s -> s.copy(repoStage = RepoSyncStage.Failed, repoDetail = "响应超时") }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw e
            } catch (e: Exception) {
                val reason = safeError(e)
                publish { s -> s.copy(repoStage = RepoSyncStage.Failed, repoDetail = reason) }
            }

            val sites = sitesAfterSync().distinctBy { keyOf(it) }
            publish { s -> s.copy(rows = sites.map { RepoSyncRow(keyOf(it), nameOf(it)) }) }
            val gate = Semaphore(parallel.coerceAtLeast(1))
            supervisorScope {
                sites.mapIndexed { index, item ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            currentCoroutineContext().ensureActive()
                            publish { s -> s.copy(rows = s.rows.mapIndexed { i, row ->
                                if (i == index) row.copy(stage = RepoSyncStage.Running) else row
                            }) }
                            try {
                                val detail = withTimeout(perSiteTimeoutMs) { loadSite(item) }
                                publish { s -> s.copy(rows = s.rows.mapIndexed { i, row ->
                                    if (i == index) row.copy(stage = RepoSyncStage.Success, detail = detail) else row
                                }) }
                            } catch (e: TimeoutCancellationException) {
                                publish { s -> s.copy(rows = s.rows.mapIndexed { i, row ->
                                    if (i == index) row.copy(stage = RepoSyncStage.Failed, detail = "响应超时") else row
                                }) }
                            } catch (e: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                throw e
                            } catch (e: Exception) {
                                val reason = safeError(e)
                                publish { s -> s.copy(rows = s.rows.mapIndexed { i, row ->
                                    if (i == index) row.copy(stage = RepoSyncStage.Failed, detail = reason) else row
                                }) }
                            }
                        }
                    }
                }.awaitAll()
            }
            publish { s -> s.copy(finished = true, summary = s.summaryText()) }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                publish { s ->
                    val marked = s.copy(
                        repoStage = if (s.repoStage == RepoSyncStage.Queued) RepoSyncStage.Cancelled else s.repoStage,
                        rows = s.rows.map { row ->
                            if (row.stage == RepoSyncStage.Queued || row.stage == RepoSyncStage.Running)
                                row.copy(stage = RepoSyncStage.Cancelled, detail = "已取消") else row
                        },
                        finished = true
                    )
                    marked.copy(summary = "已取消仓库同步：站点完成 ${marked.successCount + marked.failedCount}/${marked.rows.size}" +
                        "，成功 ${marked.successCount}，取消 ${marked.rows.size - marked.successCount - marked.failedCount}")
                }
            }
            throw cancel
        }
    }
}
