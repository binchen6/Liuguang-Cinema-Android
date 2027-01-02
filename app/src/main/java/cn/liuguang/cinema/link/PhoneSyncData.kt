package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

internal class VaultPhoneSyncBackend(private val store: Vault, private val catalog: Catalog) : PhoneSyncBackend {
    private val privacy by lazy { LinkedPrivacy(store.linkSensitiveValues()) }
    private val deferredLibrary = PhoneSyncDeferredLibrary()
    private val importedOrigins = mutableSetOf<String>()
    @Volatile private var clockOffset: Long = 0L
    private fun sensitive(row: SyncRow) = row.scope == HISTORY && row.confidential(privacy)

    override fun beginSession() {
        deferredLibrary.clear()
        synchronized(importedOrigins) { importedOrigins.clear() }
    }

    override fun setClockOffset(offsetMs: Long) { clockOffset = offsetMs }

    fun importedRepositories(): List<Repository> {
        val origins = synchronized(importedOrigins) { importedOrigins.toSet() }
        return catalog.entries.value.filter { linkAddress(it.origin) in origins }
    }

    override fun snapshot(scopes: Int): List<SyncRow> {
        if (store.flag("private")) throw UserProblem("隐私模式下不能同步本机数据")
        val now = System.currentTimeMillis()
        val portable = PortableLibrary.capture(store, catalog)
        val rows = portable.rows.asSequence().filter { it.scope and scopes != 0 }
        val prefs = if (scopes and PREFERENCES != 0) {
            store.warmPreferences()
            store.preferenceSnapshot().asSequence()
                .filter { (id, record) -> PortableLibrary.preferenceAllowed(id) && record.at >= 1L &&
                    LinkedChoices.valid(id, record.value) }
                .map { (id, record) -> SyncRow(PREFERENCES, id, record.at, value = record.value) }
        } else emptySequence()
        return (rows + prefs)
            .filter { it.valid(it.scope, now) && !sensitive(it) }
            .filter { it.json().toString().toByteArray(Charsets.UTF_8).size <= PhoneSyncWire.MAX_ROW_BYTES }
            .distinctBy { it.key }
            .toList()
    }

    override suspend fun merge(incoming: List<SyncRow>, scopes: Int, guard: () -> Unit): PhoneSyncMergeResult {
        guard()
        if (store.flag("private")) throw SecurityException("隐私模式已开启")
        val now = System.currentTimeMillis() + clockOffset
        val clean = incoming.filter { row ->
            row.scope and scopes != 0 && row.valid(scopes, now) && !sensitive(row) &&
                (row.scope != PREFERENCES || PortableLibrary.preferenceAllowed(row.id))
        }
        val skipped = incoming.size - clean.size
        // Round merges never fetch network repositories: ACKs stay bounded by roundTimeoutMs.
        deferredLibrary.record(clean)

        var prefApplied = 0
        if (scopes and PREFERENCES != 0) {
            store.warmPreferences()
            synchronized(store) {
                guard()
                val incomingPrefs = clean.filter { it.scope == PREFERENCES }
                    .associate { it.id to ChoiceRecord(it.value, it.at) }
                if (incomingPrefs.isNotEmpty()) prefApplied = store.mergePreferences(incomingPrefs)
            }
            if (prefApplied > 0) store.flush()
        }
        // Fresh site index per merge call; post-import bookmark reconciliation runs again in finishDeferred.
        val sites = catalog.linkedSites()
        val (bookApplied, bookDeferred) = applyBookmarkRows(clean, scopes, sites, guard)
        return PhoneSyncMergeResult(applied = prefApplied + bookApplied, deferred = bookDeferred, skipped = skipped)
    }

    override suspend fun finishDeferred(guard: () -> Unit): PhoneSyncMergeResult {
        if (store.flag("private")) throw SecurityException("隐私模式已开启")
        return deferredLibrary.finish(
            existingAddresses = { catalog.entries.value.mapTo(mutableSetOf()) { linkAddress(it.origin) } },
            fetch = { row -> readSharedRepository(row) },
            append = { repos, check ->
                val added = catalog.appendLinked(repos, announce = false, authorize = check)
                synchronized(importedOrigins) { importedOrigins.addAll(repos.map { linkAddress(it.origin) }) }
                if (added > 0) catalog.linkedRevision.value++
                added
            },
            applyBookmarks = { rows ->
                // Resolve against the index AFTER appendLinked so newly imported sites match immediately.
                val freshSites = catalog.linkedSites()
                val (applied, deferred) = applyBookmarkRows(rows, HISTORY or FAVORITES, freshSites, guard)
                PhoneSyncMergeResult(applied = applied, deferred = deferred)
            },
            guard = guard,
            fetchMany = { row -> readSharedRepositories(row, timeoutSeconds = 8L) },
            hasBookmarkSite = { row -> catalog.linkedSites().incoming(row.site) != null }
        )
    }

    private suspend fun applyBookmarkRows(
        rows: List<SyncRow>, mask: Int, sites: LinkedSiteIndex, guard: () -> Unit
    ): Pair<Int, Int> {
        if (rows.isEmpty()) return 0 to 0
        val now = System.currentTimeMillis() + clockOffset
        var applied = 0
        var deferred = 0
        var changed = false
        synchronized(store) {
            guard()
            for ((kind, name) in listOf(HISTORY to "history", FAVORITES to "favorites")) {
                if (mask and kind == 0) continue
                val result = mergeBookmarkBatch(
                    kind, store.array(name).objects(),
                    if (kind == HISTORY) store.json("progress") else JSONObject(),
                    rows, now
                ) { id -> sites.incoming(id)?.let { PhoneSyncSite(it.hash, it.publicOnly) } }
                deferred += result.deferred
                if (result.changedKeys.isNotEmpty()) {
                    guard()
                    if (kind == HISTORY) {
                        store.trimProgress(result.progress, result.items, result.changedKeys)
                        store.stage("progress", result.progress.toString())
                    }
                    store.stage(name, JSONArray(result.items).toString())
                    applied += result.applied
                    changed = true
                }
            }
        }
        if (changed) store.flush()
        return applied to deferred
    }
}

internal fun vaultPhoneSyncCursors(store: Vault) = PhoneSyncCursorLedger(
    read = { store.string(it) },
    write = { key, value -> store.put(key, value) },
    lock = store
)

internal class PhoneSyncHostHandle(
    val invite: PhoneSyncInvite,
    internal val job: Job,
    private val onStop: () -> Unit
) : Closeable {
    override fun close() = onStop()
}

internal suspend fun startPhoneSyncHost(
    scope: CoroutineScope, options: PhoneSyncOptions, deviceName: String, advertiseHost: String,
    backend: PhoneSyncBackend, manager: PhoneSyncSessionManager,
    cursors: PhoneSyncCursorLedger? = null, timing: PhoneSyncTiming = PhoneSyncTiming(),
    bindHost: String = "0.0.0.0", port: Int = 0,
    onProgress: (String) -> Unit = {}, onFinished: (PhoneSyncReport?, Throwable?) -> Unit = { _, _ -> },
    candidateHosts: List<String> = emptyList()
): PhoneSyncHostHandle = withContext(Dispatchers.IO) {
    val identity = PhoneSyncTls.generate()
    val server = PhoneSyncTls.serverSocket(identity, bindHost, port)
    val boundPort = try { server.localPort } catch (ex: Exception) { server.close(); throw ex }
    val invite = try {
        PhoneSyncInvite.create(advertiseHost, boundPort, identity.pin, name = deviceName,
            now = System.currentTimeMillis(), ttlMs = timing.inviteTtlMs, candidates = candidateHosts)
    } catch (ex: Exception) { server.close(); throw ex }
    val guard = manager.start(invite.sid, invite.expiresAt + timing.sessionWindowMs)
    guard.boundRemaining(timing.inviteTtlMs + timing.sessionWindowMs)
    val job = scope.launch(Dispatchers.IO) {
        var report: PhoneSyncReport? = null
        var failure: Throwable? = null
        try {
            report = PhoneSyncWire.runHost(server, invite, options, deviceName, backend, guard, cursors, timing,
                onProgress = onProgress)
        } catch (e: CancellationException) {
            failure = e
        } catch (ex: Throwable) {
            failure = ex
        } finally {
            runCatching { server.close() }
            val notify = guard.isOpen()
            manager.finish(guard)
            if (notify) {
                if (report != null && failure == null) onFinished(report, null)
                else onFinished(null, failure ?: UserProblem("同步已结束，未完成全部数据核对"))
            }
        }
    }
    PhoneSyncHostHandle(invite, job) {
        guard.closeResources()
        job.cancel()
        runCatching { server.close() }
        manager.finish(guard)
    }
}
