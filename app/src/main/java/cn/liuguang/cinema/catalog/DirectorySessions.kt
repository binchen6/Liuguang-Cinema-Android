package cn.liuguang.cinema.catalog

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import cn.liuguang.cinema.data.UserProblem
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** One service connection per verified repository / JAR and caller scope. Queries
 * for a single API are serial. Private and peer sessions serialize the entire JAR. */
internal interface DirectorySessionFatal

internal class DirectorySessionStartupException : UserProblem("目录组件启动超时，请重试"), DirectorySessionFatal

internal class DirectorySessionCallTimeoutException : UserProblem("目录响应超时，请重试或更换站点"), DirectorySessionFatal

/** Pure retention rule: cancelling a caller job (switch site / re-search) or a normal
 * query/business exception never tears down a healthy initialized runtime. */
internal fun shouldRetainSession(ephemeral: Boolean, failure: Throwable?, connectionAlive: Boolean = true,
                                 callerTimeout: Boolean = false): Boolean {
    if (ephemeral || !connectionAlive) return false
    if (failure == null) return true
    // An outer caller budget / lane queue timeout must not tear down a shared healthy
    // runtime; real session-level RPC timeouts surface as DirectorySessionCallTimeoutException.
    if (callerTimeout && failure is TimeoutCancellationException) return true
    if (generateSequence(failure) { it.cause }.take(8).any { it is TimeoutCancellationException }) return false
    if (failure is DirectorySessionFatal || failure is android.os.RemoteException) return false
    if (failure is kotlinx.coroutines.CancellationException) return true
    return true
}

/** Keep at most [limit] live sessions by dropping dead entries first, then the
 * least-recently-used idle session. Never closes a connection with active callers. */
internal fun <T> makeRoomForSessions(
    live: MutableMap<String, T>, limit: Int,
    token: (T) -> String, alive: (T) -> Boolean, idle: (T) -> Boolean,
    close: (T) -> Unit
): Boolean {
    live.entries.filterNot { alive(it.value) }.toList().forEach { entry ->
        val removed = live.remove(entry.key) ?: live.remove(token(entry.value))
        if (removed != null) close(removed)
    }
    while (live.size >= limit) {
        val entry = live.entries.firstOrNull { idle(it.value) } ?: return false
        val removed = live.remove(entry.key) ?: live.remove(token(entry.value)) ?: return false
        close(removed)
    }
    return true
}

internal class DirectorySessions(private val context: Context) {
    private val limit = 24
    private val slots = Semaphore(limit)
    private val locks = Array(127) { Mutex() }
    private val byComponent = Array(59) { Semaphore(8) }
    private val live = LinkedHashMap<String,Connection>(limit,1f,true)
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var warmSnapshot: List<Connection> = emptyList()
    @Volatile private var warmConn: ServiceConnection? = null
    @Volatile var revision = 0L
        private set

    private fun publishSnapshotLocked() {
        warmSnapshot = live.values.toList()
    }

    /** Pre-spawn the native helper process ahead of the first JAR spider query. */
    @Synchronized fun warmNative() {
        if (warmConn != null) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) { warmConn = null }
        }
        val bound = runCatching {
            context.bindService(Intent(context, NativeDirectoryService::class.java), conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (bound) warmConn = conn
    }

    /** Lock-free read of an immutable snapshot; safe to call on the main thread. */
    fun isWarm(component: String): Boolean =
        warmSnapshot.any { it.alive && !it.retired && it.key.contains(".$component.") }

    fun clear(reason: String = "explicit") {
        val warm: ServiceConnection?
        val active: List<Connection>
        synchronized(live) {
            revision++
            warm = warmConn
            warmConn = null
            // Cancelling a live reader may synchronously release its own lease.
            active = live.values.toList()
            live.clear()
            publishSnapshotLocked()
        }
        RepoInitLifecycle.debugLog("caller=sessions op=clear count=${active.size} reason=$reason")
        warm?.let { conn -> runCatching { context.unbindService(conn) } }
        active.forEach { it.close() }
    }

    fun invalidate(key: String, token: String?) {
        val target = synchronized(live) {
            // A failed call releases its lease before the caller sees the error.
            // Another lane may already have opened a new connection for this key.
            val removed = if (token != null && live[token]?.key == key) live.remove(token) else null
            if (removed != null) { removed.retired = true; publishSnapshotLocked() }
            removed
        }
        RepoInitLifecycle.debugLog("caller=sessions op=invalidate hit=${target != null}")
        target?.close()
    }

    /** The archive may have copied preferences into static fields during init().
     * Retire that generation after a real write. Live streams finish on their
     * original connection and still participate in revocation and the slot cap. */
    fun optionsChanged(group: String, keep: String?) {
        val toClose = synchronized(live) {
            val readers = live.values.filter { it.optionGroup == group && it.token != keep }
            val removed = mutableListOf<Connection>()
            for (reader in readers) {
                reader.retired = true
                if (reader.active.isEmpty()) live.remove(reader.token)?.let(removed::add)
            }
            if (removed.isNotEmpty()) publishSnapshotLocked()
            removed
        }
        if (toClose.isNotEmpty()) RepoInitLifecycle.debugLog("caller=sessions op=optionsChanged retired=${toClose.size}")
        toClose.forEach { it.close() }
    }

    suspend fun <T> use(key: String, stamp: Long, ephemeral: Boolean, native: Boolean = false,
                        interactive: Boolean = false, api: String = "", optionGroup: String? = null,
                        call: suspend (IDirectory,String) -> T): T {
        // Only reviewed, non-private native components may run different spider APIs
        // at once. A slow catalog must not hold a playback slot while waiting its turn.
        val share = native && !ephemeral && api.isNotEmpty()
        val lane = if (share) "$key:$api" else key
        val outerCallerJob = currentCoroutineContext()[Job]
        val lock = locks[(lane.hashCode() and Int.MAX_VALUE) % locks.size]
        return lock.withLock {
            if (share && !interactive) byComponent[(key.hashCode() and Int.MAX_VALUE)%byComponent.size].withPermit {
                connected(key,stamp,ephemeral,native,interactive,optionGroup,outerCallerJob,call)
            } else connected(key,stamp,ephemeral,native,interactive,optionGroup,outerCallerJob,call)
        }
    }

    private suspend fun <T> connected(key: String,stamp: Long,ephemeral: Boolean,native: Boolean,
                                      interactive: Boolean,optionGroup: String?,outerCallerJob: Job?,
                                      call: suspend (IDirectory,String) -> T): T =
        slots.withPermit {
            coroutineScope {
                // coroutineScope owns a child Job distinct from the caller's outer Job.
                val job = currentCoroutineContext().job
                var openedNew = false
                val toClose = mutableListOf<Connection>()
                val expiryToCancel = mutableListOf<Job>()
                var capacityOk = true
                val connection: Connection? = synchronized(live) {
                    if (stamp != revision) throw UserProblem("片源或授权已变化，请重新选择")
                    // Index by token so a draining generation can coexist with its successor.
                    val previous = live.values.firstOrNull { !it.retired && it.key == key }
                    val reusable = previous?.takeIf { it.alive }?.let { live[it.token] }
                    if (reusable != null) {
                        reusable.expiry?.let(expiryToCancel::add)
                        reusable.expiry = null
                        reusable.active.add(job)
                        reusable
                    } else {
                        if (previous != null) live.remove(previous.token)?.let { it.retired = true; toClose.add(it) }
                        capacityOk = makeRoomForSessions(live, limit,
                            token = { it.token }, alive = { it.alive },
                            idle = { it.active.isEmpty() }) { evicted -> toClose.add(evicted) }
                        if (capacityOk) {
                            Connection(native,key,optionGroup).also { fresh ->
                                live[fresh.token] = fresh
                                fresh.active.add(job)
                                openedNew = true
                                publishSnapshotLocked()
                            }
                        } else null
                    }
                }
                if (toClose.isNotEmpty()) toClose.forEach { it.close() }
                if (!capacityOk || connection == null) throw UserProblem("正在使用的目录过多，请关闭其他播放后重试")
                expiryToCancel.forEach { it.cancel() }
                if (openedNew) {
                    try {
                        connection.open()
                    } catch (t: Throwable) {
                        synchronized(live) {
                            if (live[connection.token] === connection) { live.remove(connection.token); connection.retired = true }
                            publishSnapshotLocked()
                        }
                        connection.close()
                        throw t
                    }
                    if (stamp != revision) {
                        synchronized(live) {
                            if (live[connection.token] === connection) { live.remove(connection.token); connection.retired = true }
                            publishSnapshotLocked()
                        }
                        connection.close()
                        throw UserProblem("片源或授权已变化，请重新选择")
                    }
                    RepoInitLifecycle.debugLog("caller=sessions op=connect EXECUTE_INIT(执行初始化) scope=new_connection")
                }
                var failure: Throwable? = null
                try {
                    withTimeoutOrNull(if (interactive) 198_000L else 68_000L) {
                        val remote = withTimeoutOrNull(12_000L) { connection.remote.await() }
                            ?: throw DirectorySessionStartupException()
                        call(remote, connection.token)
                    } ?: throw DirectorySessionCallTimeoutException()
                } catch (t: Throwable) {
                    failure = t
                    throw t
                } finally {
                    val outerBudgetTimeout = failure is TimeoutCancellationException && outerCallerJob?.isActive == true
                    val reusable = shouldRetainSession(ephemeral, failure, connection.alive,
                        callerTimeout = outerBudgetTimeout)
                    if (failure != null) RepoInitLifecycle.debugLog(
                        "caller=sessions op=release keepConnection=$reusable cause=${failure.javaClass.simpleName}")
                    val media = currentCoroutineContext()[ProxyStream]
                    var watchLease: Job? = null
                    var cancelLease: Job? = null
                    synchronized(live) {
                        if (media != null && media.attached && media.lease.isActive) {
                            // The producer no longer occupies the API mutex.
                            // Keep its connection alive until the HTTP reader
                            // leaves, and cancel it on a session change.
                            if (live[connection.token] === connection && connection.alive) {
                                connection.active.add(media.lease)
                                watchLease = media.lease
                            } else cancelLease = media.lease
                        }
                    }
                    watchLease?.invokeOnCompletion { release(connection, watchLease, !ephemeral) }
                    cancelLease?.cancel(CancellationException("Directory connection released"))
                    release(connection,job,reusable)
                }
            }
        }

    private fun release(connection: Connection, job: Job, reusable: Boolean) {
        val toClose: Connection?
        synchronized(live) {
            val key = connection.token
            connection.active.remove(job)
            if (live[key] !== connection || connection.active.isNotEmpty()) return
            if (!reusable || connection.retired || !connection.alive) {
                toClose = live.remove(key)
                connection.retired = true
                publishSnapshotLocked()
            } else {
                toClose = null
                connection.expiry = cleanup.launch {
                    delay(300_000)
                    val expired = synchronized(live) {
                        if (connection.expiry === coroutineContext.job && live[key] === connection)
                            live.remove(key).also { connection.retired = true; publishSnapshotLocked() } else null
                    }
                    expired?.close()
                }
            }
        }
        toClose?.close()
    }

    private inner class Connection(private val native: Boolean, val key: String, val optionGroup: String?) : ServiceConnection {
        @Volatile var retired = false
        val token = "catalog" + UUID.randomUUID().toString().replace("-", "")
        val remote = CompletableDeferred<IDirectory>()
        @Volatile private var service: IDirectory? = null
        @Volatile var alive = true
        val active = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
        var expiry: Job? = null

        fun open() {
            val bound = if (native) {
                context.bindService(Intent(context,NativeDirectoryService::class.java),this,Context.BIND_AUTO_CREATE)
            } else {
                val intent = Intent(context,DirectoryService::class.java)
                if (Build.VERSION.SDK_INT >= 29)
                    context.bindIsolatedService(intent,Context.BIND_AUTO_CREATE,token,context.mainExecutor,this)
                else context.bindService(intent,this,Context.BIND_AUTO_CREATE)
            }
            if (!bound) {
                close()
                throw UserProblem("无法启动独立目录进程")
            }
        }
        fun close() {
            alive = false
            expiry?.cancel()
            active.toList().forEach { it.cancel(CancellationException("Directory closed")) }
            runCatching { service?.closeSession(token) }
            service = null
            runCatching { context.unbindService(this) }
        }
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!alive) return
            val bound = IDirectory.Stub.asInterface(binder)
            service = bound
            if (alive) remote.complete(bound) else service = null
        }
        private fun stopped(reason: String) {
            alive = false
            remote.completeExceptionally(UserProblem(reason))
        }
        override fun onServiceDisconnected(name: ComponentName) = stopped("目录组件已中断，请重试")
        override fun onBindingDied(name: ComponentName) = stopped("目录组件已停止，请重试")
        override fun onNullBinding(name: ComponentName) = stopped("设备不支持此目录")
    }
}
