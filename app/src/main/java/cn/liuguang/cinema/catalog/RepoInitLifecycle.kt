package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.sha256

internal enum class RepoInitState { NOT_STARTED, INITIALIZING, READY, FAILED }

internal data class RepoInitDecision(
    val execute: Boolean,
    val action: String,
    val reason: String,
    val state: RepoInitState,
    val generation: Long,
    val repoTag: String
) {
    fun summary(caller: String, op: String): String {
        val conclusion = if (execute) "EXECUTE_INIT(执行初始化)" else "IDEMPOTENT_SKIP(幂等跳过)"
        return "caller=$caller op=$op repo=$repoTag $conclusion reason=$reason state=${state.name} gen=$generation"
    }
}

internal data class RepoInitSnapshot(
    val archiveDigest: String,
    val storageScope: String,
    val configFingerprint: String,
    val state: RepoInitState,
    val generation: Long
)

/** Tracks archive-level initialization per (archiveDigest, storageScope, configFingerprint).
 * A routine search/site switch on the same fingerprint skips Init; a JAR, storage/account scope
 * or explicit config change advances generation and runs one real initialization. */
internal class RepoInitLifecycle {
    private data class Entry(
        var configFingerprint: String,
        var state: RepoInitState,
        var generation: Long
    )

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_SLOTS
    }

    private fun slotKey(digest: String, scope: String) = "${digest.take(64)}|${scope.take(128)}"

    fun decide(digest: String, scope: String, configFingerprint: String,
               caller: String = "loader", op: String = "init"): RepoInitDecision = synchronized(lock) {
        val slot = slotKey(digest, scope)
        val existing = entries[slot] ?: Entry(configFingerprint, RepoInitState.NOT_STARTED, 0L).also {
            entries[slot] = it
        }
        val tag = digest.take(12)
        val decision = when {
            existing.configFingerprint != configFingerprint -> {
                existing.configFingerprint = configFingerprint
                existing.state = RepoInitState.INITIALIZING
                existing.generation++
                RepoInitDecision(true, "EXECUTE_INIT", "config_changed", existing.state, existing.generation, tag)
            }
            existing.state == RepoInitState.READY -> RepoInitDecision(
                false, "IDEMPOTENT_SKIP", "already_initialized", existing.state, existing.generation, tag)
            existing.state == RepoInitState.INITIALIZING -> RepoInitDecision(
                false, "IDEMPOTENT_SKIP", "initialization_in_progress", existing.state, existing.generation, tag)
            else -> {
                existing.state = RepoInitState.INITIALIZING
                existing.generation++
                RepoInitDecision(true, "EXECUTE_INIT", "first_init", existing.state, existing.generation, tag)
            }
        }
        debugLog(decision.summary(caller, op))
        decision
    }

    fun markReady(digest: String, scope: String, configFingerprint: String): Boolean = synchronized(lock) {
        val entry = entries[slotKey(digest, scope)] ?: return@synchronized false
        if (entry.configFingerprint != configFingerprint || entry.state != RepoInitState.INITIALIZING)
            return@synchronized false
        entry.state = RepoInitState.READY
        true
    }

    fun observeReady(digest: String, scope: String, configFingerprint: String) = synchronized(lock) {
        val slot = slotKey(digest, scope)
        val entry = entries[slot]
        if (entry == null) entries[slot] = Entry(configFingerprint, RepoInitState.READY, 1L)
        else if (entry.configFingerprint == configFingerprint) entry.state = RepoInitState.READY
    }

    fun markFailed(digest: String, scope: String, configFingerprint: String): Boolean = synchronized(lock) {
        val entry = entries[slotKey(digest, scope)] ?: return@synchronized false
        if (entry.configFingerprint != configFingerprint || entry.state != RepoInitState.INITIALIZING)
            return@synchronized false
        entry.state = RepoInitState.FAILED
        true
    }

    fun reset(digest: String? = null, scope: String? = null, reason: String = "config_changed") = synchronized(lock) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val (slot, entry) = it.next()
            val digestMatch = digest == null || slot.substringBefore('|') == digest.take(64)
            val scopeMatch = scope == null || slot.substringAfter('|') == scope.take(128)
            if (digestMatch && scopeMatch) {
                entry.state = RepoInitState.NOT_STARTED
                entry.configFingerprint = ""
                it.remove()
            }
        }
        debugLog("caller=lifecycle op=reset repo=${digest?.take(12) ?: "all"} state=NOT_STARTED reason=$reason")
    }

    fun snapshot(digest: String, scope: String): RepoInitSnapshot? = synchronized(lock) {
        val entry = entries[slotKey(digest, scope)] ?: return@synchronized null
        RepoInitSnapshot(digest, scope, entry.configFingerprint, entry.state, entry.generation)
    }

    companion object {
        private const val MAX_SLOTS = 64
        val processNotices = RepoInitNoticeGate()

        @JvmStatic fun configFingerprint(storageScope: String, mapped: Boolean, isolated: Boolean): String =
            "$storageScope|$mapped|$isolated".sha256()

        @JvmStatic fun debugLog(message: String) {
            if (!BuildConfig.DEBUG) return
            try {
                android.util.Log.d("RepoInit", "[RepoInit] $message")
            } catch (_: Throwable) {
                // Local JVM unit tests use unmocked android.util.Log stubs.
            }
        }

        private val protectedWords = listOf("登录", "扫码", "授权", "二维码", "验证", "失效", "过期")
        fun isProtectedPrompt(message: String): Boolean =
            protectedWords.any { message.contains(it, ignoreCase = true) }
    }
}

/** Dedups repeated non-interactive status/init notices for one repository+JAR+config,
 * while always preserving interactive windows and login/scan prompts. */
internal class RepoInitNoticeGate(private val maxEntries: Int = 128) {
    private val lock = Any()
    private val seen = LinkedHashSet<String>()

    fun shouldDeliver(repoConfigKey: String, message: String, interactive: Boolean): Boolean {
        if (message.isBlank()) return false
        if (interactive || RepoInitLifecycle.isProtectedPrompt(message)) return true
        val key = "${repoConfigKey.sha256().take(24)}:${message.trim().sha256().take(24)}"
        return synchronized(lock) {
            if (!seen.add(key)) {
                RepoInitLifecycle.debugLog(
                    "caller=notice op=dedup repo=${repoConfigKey.take(12)} IDEMPOTENT_SKIP(幂等跳过) reason=duplicate_status"
                )
                return@synchronized false
            }
            while (seen.size > maxEntries) {
                val first = seen.iterator().next()
                seen.remove(first)
            }
            RepoInitLifecycle.debugLog(
                "caller=notice op=dedup repo=${repoConfigKey.take(12)} DELIVER_ONCE(首次透传) reason=first_status"
            )
            true
        }
    }
}
