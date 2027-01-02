package cn.liuguang.cinema

import cn.liuguang.cinema.data.sha256
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal enum class RepoRefreshOutcome { Success, SkippedReentrant, TimedOut, Failed }

/** Pure repository-level pull-to-refresh orchestration: single-flight (reentrant calls
 * skip instead of cancelling/restarting), per-repository serialization with background
 * refreshes, bounded timeout, and guaranteed running-flag reset in finally. */
internal class RepoRefreshCoordinator(
    private val timeoutMs: Long = 25_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private var activeOrigin: String? = null

    val isRunning: Boolean get() = synchronized(lock) { activeOrigin != null }

    suspend fun refresh(
        origin: String,
        onRunning: (Boolean) -> Unit,
        onMessage: (String) -> Unit,
        updateRepo: suspend () -> Unit,
        reloadSite: suspend () -> Unit
    ): RepoRefreshOutcome {
        val startedAt = clock()
        val repoTag = redactKey(origin)
        val acquired = synchronized(lock) {
            if (activeOrigin != null) false
            else { activeOrigin = origin; true }
        }
        if (!acquired) {
            log("skip_reentrant", repoTag, clock() - startedAt)
            return RepoRefreshOutcome.SkippedReentrant
        }
        try {
            onRunning(true)
            log("start", repoTag, clock() - startedAt)
            withTimeout(timeoutMs) {
                updateRepo()
                log("repo_updated", repoTag, clock() - startedAt)
                reloadSite()
                log("site_reloaded", repoTag, clock() - startedAt)
            }
            log("success", repoTag, clock() - startedAt)
            return RepoRefreshOutcome.Success
        } catch (timeout: TimeoutCancellationException) {
            log("timeout", repoTag, clock() - startedAt)
            onMessage("仓库更新超时，请稍后重试")
            return RepoRefreshOutcome.TimedOut
        } catch (cancelled: CancellationException) {
            log("cancelled", repoTag, clock() - startedAt)
            throw cancelled
        } catch (error: Exception) {
            log("failed", repoTag, clock() - startedAt, "reason=" + shortReason(error))
            onMessage("仓库更新失败：" + shortReason(error))
            return RepoRefreshOutcome.Failed
        } finally {
            synchronized(lock) { activeOrigin = null }
            onRunning(false)
        }
    }

    companion object {
        private val originLocks = ConcurrentHashMap<String, Mutex>()

        /** Serializes catalog.refresh for one origin across pull-to-refresh, Sources
         * refresh and idle auto-refresh so Repository reference identity never collides. */
        suspend fun <T> withOriginLock(origin: String, block: suspend () -> T): T =
            originLocks.computeIfAbsent(origin) { Mutex() }.withLock { block() }

        fun redactKey(origin: String): String = origin.sha256().take(12)

        fun shortReason(error: Throwable): String {
            val raw = error.message.orEmpty()
                .replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "[url]")
                .replace(Regex("(?i)(token|cookie|secret|password|sign)=\\S*"), "$1=[redacted]")
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .trim()
            return raw.ifBlank { "网络或服务异常" }.take(40)
        }

        fun log(event: String, repoTag: String, elapsedMs: Long, extra: String = "") {
            if (!BuildConfig.DEBUG) return
            try {
                val suffix = if (extra.isBlank()) "" else " $extra"
                android.util.Log.d("RepoRefresh", "[RepoRefresh] event=$event repo=$repoTag elapsedMs=${elapsedMs.coerceAtLeast(0)}$suffix")
            } catch (_: Throwable) {
                // Local JVM unit tests use unmocked android.util.Log stubs.
            }
        }
    }
}
