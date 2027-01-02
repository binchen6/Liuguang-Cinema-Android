package cn.liuguang.cinema.catalog

import android.app.Activity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.platform.insetDarkControls
import cn.liuguang.cinema.data.DirectoryProtocol
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.Site
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Deliberately absent from search, prefetch, linked sessions and automatic playback retries. */
internal class DirectoryGesture private constructor(val local: Boolean, val form: Boolean) :
    AbstractCoroutineContextElement(Key) {
    constructor() : this(true,false)
    companion object Key : CoroutineContext.Key<DirectoryGesture> {
        /** Remote commands can submit a reviewed form, never open a phone Activity. */
        fun remote() = DirectoryGesture(false,false)
        fun card() = DirectoryGesture(true,true)
    }
}

// A menu card can be mixed in with playable content, including a component
// whose class name has no known protocol. This affects presentation only.
internal fun Site.nativeForm(film: Film): Boolean {
    if (film.site != hash || fromPeer || script || !requiresDirectory || film.isCatalogFolder ||
        film.localShelfTitle || film.lines.isNotEmpty()) return false
    if (settingsDirectory || film.isCatalogAction) return true
    val tag = film.vodTag.trim().lowercase(java.util.Locale.ROOT)
    if (tag in setOf("menu","option","form","dialog","button","setting","settings","config","tool")) return true
    if (tag.isNotEmpty() || film.year.isNotBlank() || film.director.isNotBlank() || film.folderDetailKey != null) return false
    val label = film.name.filter(Char::isLetterOrDigit)
    return label.length in 2..32 && (formLabel.matches(label) || formLabel.matches(name.filter(Char::isLetterOrDigit)))
}

private val formLabel = Regex("""(?i)(?:.{0,22}(?:设置|管理|配置|选项|控制台|工具箱|个人中心|用户中心|登录|扫码|夸克|阿里|百度|优汐|115|123|天翼|迅雷|哔哩)|(?:settings?|configuration|preferences|tools?|options?|login|token|cookie))""")

internal fun Site.needsWindow(operation: String, line: String): Boolean {
    if (fromPeer || script || !requiresDirectory) return false
    if (operation == "action") return true
    if (operation == "detail") return settingsDirectory
    return operation == "player" && (protocol == DirectoryProtocol.CloudPlayback ||
        cloudLabel.containsMatchIn(line) || settingsDirectory)
}
private val cloudLabel = Regex("网盘|云盘|夸克|夸父|阿里|百度|迅雷|天翼|移动云|优汐|优视|115|123|(?:^|[^a-z])(?:uc|quark|ali|alipan|baidu|pikpak|pan|drive)(?:$|[^a-z])",RegexOption.IGNORE_CASE)
internal val Site.settingsDirectory get() = protocol.interactive

/** Main process. Only an active foreground gesture can mint a one-request capability.
 * No login payload, secret, URL or Activity crosses the process boundary. */
internal object DirectoryForeground {
    @Volatile private var current = WeakReference<MainActivity>(null)
    @Volatile private var mainResumed = false
    private val siteWindows = ConcurrentHashMap.newKeySet<String>()
    private val siteDialogs = ConcurrentHashMap.newKeySet<String>()
    private val windowsLaunchedTotal = java.util.concurrent.atomic.AtomicLong(0)
    private val dialogsShownTotal = java.util.concurrent.atomic.AtomicLong(0)
    fun windowsLaunchedTotal(): Long = windowsLaunchedTotal.get()
    fun dialogsShownTotal(): Long = dialogsShownTotal.get()
    fun windowDialogState(ticket: String, visible: Boolean) {
        if (ticket.isEmpty()) return
        if (visible) {
            if (siteDialogs.add(ticket)) dialogsShownTotal.incrementAndGet()
        } else siteDialogs.remove(ticket)
    }
    fun visibleDialogCount(): Int = siteDialogs.size
    fun resume(activity: MainActivity) {
        current = WeakReference(activity)
        mainResumed = true
    }
    fun pause(activity: MainActivity) {
        if (current.get() === activity) mainResumed = false
    }
    fun destroy(activity: MainActivity) {
        if (current.get() === activity) { current.clear(); mainResumed = false }
        siteWindows.clear()
    }
    fun windowClosed(ticket: String) {
        if (ticket.isNotEmpty()) { siteWindows.remove(ticket); siteDialogs.remove(ticket) }
    }
    fun activeWindowCount(): Int = siteWindows.size
    fun isMainResumed(): Boolean = mainResumed
    fun available(): Boolean {
        val activity = current.get() ?: return false
        if (activity.isFinishing || activity.isDestroyed) return false
        return mainResumed || siteWindows.isNotEmpty()
    }
    fun show(ticket: String, caption: String, provider: LoginSite?, reminders: Boolean, active: () -> Boolean): Boolean {
        val activity = current.get() ?: return false
        fun launch(): Boolean = try {
            if (!active() || current.get() !== activity || activity.isFinishing || activity.isDestroyed ||
                activity.isInPictureInPictureMode) false
            else {
                activity.startActivity(Intent(activity,DirectoryDialogActivity::class.java)
                    .putExtra("reminders",reminders)
                    .putExtra("ticket",ticket).putExtra("provider",provider?.name).putExtra("site",caption.filterNot(Char::isISOControl).take(48)))
                siteWindows.add(ticket)
                windowsLaunchedTotal.incrementAndGet()
                true
            }
        } catch (_: Throwable) { false }
        return try {
            if (Looper.myLooper() == Looper.getMainLooper()) launch()
            else {
                val future = java.util.concurrent.FutureTask { launch() }
                try {
                    activity.runOnUiThread(future)
                    future.get(3, TimeUnit.SECONDS)
                } catch (t: Throwable) {
                    future.cancel(true)
                    siteWindows.remove(ticket)
                    throw t
                }
            }
        } catch (_: Throwable) { false }
    }
}

/** Native directory process. A real, non-exported Activity supplies a window token to
 * implementations that show their own Android dialogs while playerContent is waiting. */
internal class DirectoryWindow private constructor(
    val ticket: String, val owner: DirectoryContext, private val bridge: IReadPublic,
    private val cookies: Boolean, private val edits: DirectoryOptions.Edits?,
    private val nativeCreds: DirectoryNativeCredentials.Edits?,
    private val fileSnapshot: Map<String, String> = emptyMap()
) : AutoCloseable {
    private val networkScope = DirectoryTransport.current()
    @Volatile private var ready = CountDownLatch(1)
    private val closed = AtomicBoolean()
    private val openLock = Any()
    private val openInFlight = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile var openFailed = false
        private set
    @Volatile var activity: DirectoryDialogActivity? = null
        private set
    @Volatile var dialog = false
    @Volatile var presented = false
        private set
    @Volatile var touched = false
        private set
    private val openedAt = SystemClock.elapsedRealtime()
    private val pendingMainPosts = java.util.concurrent.atomic.AtomicInteger(0)
    private fun logQa(event: String) {
        if (cn.liuguang.cinema.BuildConfig.DEBUG) {
            android.util.Log.d("DirectoryWindowQA", "$event +${SystemClock.elapsedRealtime() - openedAt}ms activity=${activity != null} touched=$touched dialog=$dialog presented=$presented pending=${pendingMainPosts.get()}")
        }
    }
    private var obscured = false
    private var customContent = false
    private var offeredQr = false
    @Volatile private var retainUntil = 0L
    fun qrObserved() { offeredQr = true }
    fun isLiveActivity(): Boolean = activity?.let { !it.isFinishing && !it.isDestroyed } == true
    fun focusChanged(focused: Boolean) {
        obscured = !focused
        changed()
    }

    fun contentChanged(visible: Boolean) {
        customContent = visible
        changed()
    }

    private fun changed() {
        if (!active) return
        // A component can replace the Activity's content instead of showing
        // a Dialog. Focus can also return briefly between two posted menus.
        val visible = obscured || customContent
        if (dialog == visible) return
        if (visible) {
            presented = true
            dialog = true
            logQa("dialog-visible obscured=$obscured custom=$customContent")
        } else {
            retainUntil = SystemClock.elapsedRealtime() + if (offeredQr) 2_000L else 950L
            dialog = false
            logQa("dialog-hidden qr=$offeredQr")
        }
        runCatching { bridge.windowState(ticket,visible) }
    }
    val active get() = !closed.get()

    fun attach(value: DirectoryDialogActivity, state: Bundle?) {
        activity = value
        openFailed = false
        owner.attachWindow(value,state)
        logQa("activity-attached")
    }
    fun detached(value: DirectoryDialogActivity) {
        if (activity === value) {
            // A touched window finished by the site or its button between steps has
            // presented UI to the user, even if the layout/focus callback lagged.
            if (value.isFinishing && touched && !closed.get()) presented = true
            activity = null
            obscured = false
            customContent = false
            dialog = false
            runCatching { bridge.windowState(ticket, false) }
            logQa("activity-detached")
        }
    }
    fun resumed() {
        ready.countDown()
        logQa("activity-resumed")
    }

    private var waitingForClient = false

    suspend fun beforeClient(site: LoginSite) {
        if (!active || !dialog) return
        waitingForClient = true
        withContext(Dispatchers.IO) {
            runCatching { bridge.prepareClient(ticket,site.ordinal) }
        }
    }

    fun leaveClient() {
        if (!waitingForClient) return
        waitingForClient = false
        runCatching { bridge.leaveClient(ticket) }
    }

    /** While another app is on top the underlying activity may never receive a
     * focus event between the site's first and second dialogs. */
    fun clientDialogAttached(attached: Boolean) {
        if (active && waitingForClient && dialog != attached) focusChanged(!attached)
    }

    fun cancelled() {
        if (!closed.compareAndSet(false,true)) return
        windows.remove(ticket,this)
        ready.countDown()
        runCatching { bridge.cancelWindow(ticket) }
        activity?.let { view -> view.runOnUiThread { if (!view.isFinishing) view.finish() } }
        // Disk scan/hash and Binder staging never run on the main thread.
        val flushCreds: () -> Unit = {
            nativeCreds?.let { edits ->
                runCatching { owner.diffNativeCredentialFiles(fileSnapshot, edits) }
                    .onFailure { DirectoryNativeCredentials.debugLog("window cancel diff failed ex=${it.javaClass.simpleName}") }
                edits.changes()?.let { delta -> runCatching { bridge.stageNativeCredentials(delta) } }
            }
        }
        try {
            com.github.catvod.Init.executor().execute { flushCreds() }
        } catch (_: Throwable) {
            Thread({ flushCreds() }, "directory-cancel-creds").apply { isDaemon = true }.start()
        }
    }

    fun awaitDialog(hasResult: Boolean = false) {
        val start = SystemClock.elapsedRealtime()
        var lastChange = start
        var lastDialog = dialog
        var lastPosts = pendingMainPosts.get()
        var lastActivity = activity != null
        while (active) {
            val now = SystemClock.elapsedRealtime()
            val posts = pendingMainPosts.get()
            val inflight = openInFlight.get()
            val hasActivity = isLiveActivity()
            val d = dialog
            if (d != lastDialog || posts != lastPosts || hasActivity != lastActivity) {
                lastChange = now
                lastDialog = d
                lastPosts = posts
                lastActivity = hasActivity
            }
            val busyOpening = posts > 0 || inflight > 0
            if (!d && !busyOpening) {
                val grace = when {
                    hasResult && !touched -> 0L
                    hasResult -> 500L
                    !hasActivity && !touched -> 450L
                    !hasActivity -> 900L
                    else -> if (offeredQr) 2_200L else 1_100L
                }
                if (now - lastChange >= grace && now >= retainUntil) {
                    logQa("await-exit done")
                    return
                }
            }
            if (now - start >= 175_000L) break
            Thread.sleep(40)
        }
        logQa("await-exit expired")
        if (active) cancelled()
    }

    fun ensure(): Boolean {
        if (!active) return false
        val existing = activity
        if (existing != null && !existing.isFinishing && !existing.isDestroyed) return true
        synchronized(openLock) {
            if (!active) return false
            val attached = activity
            if (attached != null && !attached.isFinishing && !attached.isDestroyed) return true
            touched = true
            openFailed = false
            openInFlight.incrementAndGet()
            logQa("ensure-start")
            try {
                ready = CountDownLatch(1)
                val launched = try { bridge.showWindow(ticket) } catch (_: Throwable) { false }
                if (!launched) {
                    openFailed = true
                    logQa("ensure-rejected")
                    return false
                }
                val deadline = SystemClock.elapsedRealtime() + 15_000L
                while (active) {
                    val act = activity
                    if (act != null && !act.isFinishing && !act.isDestroyed && ready.count == 0L) {
                        openFailed = false
                        logQa("ensure-ready")
                        return true
                    }
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) break
                    try { ready.await(minOf(250L, remaining), TimeUnit.MILLISECONDS) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                }
                if (!active) return false
                val act = activity
                if (act != null && !act.isFinishing && !act.isDestroyed) {
                    openFailed = false
                    return true
                }
                openFailed = true
                logQa("ensure-incomplete")
                return false
            } finally {
                openInFlight.decrementAndGet()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        windows.remove(ticket,this)
        ready.countDown()
        // Credential diff/stage is owned by DirectoryWindow.cancelled() (async) and the
        // request worker's try/finally, never repeated here on window teardown.
        activity?.let { view -> view.runOnUiThread { if (!view.isFinishing) view.finish() } }
    }

    companion object {
        private val windows = ConcurrentHashMap<String,DirectoryWindow>()
        private val thread = ThreadLocal<DirectoryWindow>()
        private val mainWindow = ThreadLocal<DirectoryWindow>()
        fun find(ticket: String) = windows[ticket]?.takeIf { it.active }
        fun release(ticket: String) { windows[ticket]?.close() }
        fun leave() { thread.remove() }

        private fun onMain(): Boolean = try {
            Looper.myLooper() == Looper.getMainLooper()
        } catch (_: Throwable) { false }

        private fun matchScope(): DirectoryWindow? {
            val current = DirectoryTransport.current() ?: return null
            return windows.values.firstOrNull { it.active && it.networkScope === current }
        }

        private fun pendingLazy(): DirectoryWindow? {
            if (onMain()) mainWindow.get()?.takeIf { it.active && it.activity == null }?.let { return it }
            matchScope()?.let { return it.takeIf { w -> w.activity == null } }
            thread.get()?.takeIf { it.active }?.let { return it.takeIf { w -> w.activity == null } }
            if (onMain()) {
                val open = windows.values.filter { it.active && it.activity == null }
                return open.singleOrNull()
            }
            return null
        }

        private fun currentWindowMatch(): DirectoryWindow? {
            if (onMain()) mainWindow.get()?.takeIf { it.active }?.let { return it }
            matchScope()?.let { return it }
            thread.get()?.takeIf { it.active }?.let { return it }
            if (onMain()) {
                val live = windows.values.filter { it.active }
                return live.singleOrNull()
            }
            return null
        }

        @JvmStatic fun wrapMainWindow(task: Runnable): Runnable = Runnable {
            val scopeWindow = matchScope()
            val chosen = if (scopeWindow != null) scopeWindow else {
                val unattached = windows.values.filter { it.active && it.activity == null }
                unattached.singleOrNull() ?: windows.values.filter { it.active }.singleOrNull()
            }
            if (chosen != null) chosen.pendingMainPosts.incrementAndGet()
            val prev = mainWindow.get()
            if (chosen != null) mainWindow.set(chosen) else mainWindow.remove()
            try { task.run() } finally {
                if (chosen != null) chosen.pendingMainPosts.decrementAndGet()
                if (prev != null) mainWindow.set(prev) else mainWindow.remove()
            }
        }

        /** For a lazy player window that has not been created yet, hold a short main-thread
         * UI post until the Activity is attached so getActivity() is non-null on first use.
         * The callback runs once; it is never replayed after side effects. */
        @JvmStatic fun scheduleMainPost(task: Runnable, delayMs: Long): Boolean {
            if (delayMs > 2_000L) return false
            val window = pendingLazy() ?: return false
            window.pendingMainPosts.incrementAndGet()
            Thread({
                try {
                    if (delayMs > 0L) Thread.sleep(delayMs)
                    if (window.active) runCatching { window.ensure() }
                    Handler(Looper.getMainLooper()).post {
                        try {
                            if (window.active) DirectoryTransport.dispatch(window.networkScope) { task.run() }
                        } finally {
                            window.pendingMainPosts.decrementAndGet()
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    window.pendingMainPosts.decrementAndGet()
                }
            }, "directory-window-post").apply { isDaemon = true }.start()
            return true
        }

        @JvmStatic fun ensureAsync() {
            val window = pendingLazy() ?: return
            Thread({ runCatching { window.ensure() } }, "directory-window-open").apply {
                isDaemon = true
            }.start()
        }

        @JvmStatic fun ensureOpen(): Activity? {
            if (onMain()) ensureAsync()
            else {
                val window = currentWindowMatch()
                runCatching { window?.ensure() }
            }
            return currentActivity()
        }

        @JvmStatic fun dispatchNetwork(owner: DirectoryContext, activity: Activity, task: Runnable) {
            val window = windows.values.filter { it.active && it.owner === owner && it.activity === activity }.firstOrNull()
            DirectoryTransport.dispatch(window?.networkScope) {
                val previous = com.github.catvod.Init.context()
                val prevMain = mainWindow.get()
                if (window != null) mainWindow.set(window) else mainWindow.remove()
                val loader = Thread.currentThread().contextClassLoader
                try {
                    com.github.catvod.Init.init(owner)
                    Thread.currentThread().contextClassLoader = owner.classLoader
                    task.run()
                } finally {
                    com.github.catvod.Init.init(previous)
                    Thread.currentThread().contextClassLoader = loader
                    if (prevMain != null) mainWindow.set(prevMain) else mainWindow.remove()
                }
            }
        }

        // Dialog click listeners are called by Android after the posted
        // runnable has returned. Bind work scheduled from that callback to
        // its exact loaded archive and ticket, never to the next active site.
        @JvmStatic fun bindCallback(callback: Runnable): Runnable? {
            if (windows.isEmpty() || DirectoryTransport.current() != null ||
                Looper.myLooper() != Looper.getMainLooper() || com.github.catvod.Init.context() != null) return null
            val window = windows.values.filter {
                it.active && (it.owner.classLoader as? JarFirstClassLoader)?.owns(callback.javaClass) == true
            }.firstOrNull() ?: return null
            val view = window.activity ?: return null
            return Runnable {
                if (window.active && windows[window.ticket] === window && window.networkScope?.active == true &&
                    !view.isFinishing && !view.isDestroyed)
                    dispatchNetwork(window.owner,view,callback)
            }
        }

        @JvmStatic fun currentActivity(): Activity? {
            val value = currentWindowMatch()
            if (value != null && value.active && !value.isLiveActivity() && !onMain())
                runCatching { value.ensure() }
            return value?.takeIf { it.active }?.activity?.takeUnless { it.isDestroyed || it.isFinishing }
        }

        private fun matchingWindow(owner: DirectoryContext, predicate: (DirectoryWindow) -> Boolean): DirectoryWindow? {
            val current = DirectoryTransport.current()
            val candidates = windows.values.filter { it.active && it.owner === owner && predicate(it) }
            val match = when {
                current != null -> candidates.firstOrNull { it.networkScope === current } ?: candidates.singleOrNull()
                onMain() -> mainWindow.get()?.takeIf { it in candidates } ?: candidates.singleOrNull()
                else -> thread.get()?.takeIf { it in candidates } ?: candidates.singleOrNull()
            }
            return match?.takeIf { it.activity?.let { act -> !act.isDestroyed && !act.isFinishing } != false }
        }

        @JvmStatic fun currentCookieBridge(owner: DirectoryContext): IReadPublic? =
            matchingWindow(owner) { it.cookies }?.bridge

        @JvmStatic fun currentNativeSink(owner: DirectoryContext): IReadPublic? =
            matchingWindow(owner) { it.nativeCreds != null }?.bridge

        @JvmStatic fun currentEdits(owner: DirectoryContext): DirectoryOptions.Edits? =
            matchingWindow(owner) { it.edits != null }?.edits

        @JvmStatic fun currentNativeCreds(owner: DirectoryContext): DirectoryNativeCredentials.Edits? =
            matchingWindow(owner) { it.nativeCreds != null }?.nativeCreds

        fun open(ticket: String, owner: DirectoryContext, bridge: IReadPublic, cookies: Boolean,
                 edits: DirectoryOptions.Edits?, nativeCreds: DirectoryNativeCredentials.Edits? = null,
                 fileSnapshot: Map<String, String> = emptyMap(), deferred: Boolean = false): DirectoryWindow? {
            if (ticket.isEmpty()) return null
            val window = DirectoryWindow(ticket,owner,bridge,cookies,edits,nativeCreds,fileSnapshot)
            if (windows.putIfAbsent(ticket,window) != null) return null
            if (deferred) {
                window.logQa("open lazy=true")
                thread.set(window)
                return window
            }
            window.logQa("open lazy=false")
            if (window.ensure()) {
                thread.set(window)
                return window
            }
            window.close()
            return null
        }
    }
}

class DirectoryDialogActivity : ComponentActivity() {
    private var request: DirectoryWindow? = null
    private var focused = false
    private var body: ViewGroup? = null
    private val layout = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        val base = body ?: return@OnGlobalLayoutListener
        val root = findViewById<ViewGroup>(android.R.id.content) ?: return@OnGlobalLayoutListener
        // Only the host progress view existed before attaching the archive.
        val visible = (0 until root.childCount).any { index ->
            root.getChildAt(index).let { child -> child !== base && child.isShown }
        } || (base.isShown && (1 until base.childCount).any { base.getChildAt(it).isShown })
        request?.contentChanged(visible)
    }

    // Preferences and filesystem storage opened from an Activity or its Dialog must reach the
    // very same archive, never the application's unscoped storage.
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        request?.owner?.getSharedPreferences(name,mode) ?: super.getSharedPreferences(name,mode)
    override fun deleteSharedPreferences(name: String?): Boolean =
        request?.owner?.deleteSharedPreferences(name) ?: super.deleteSharedPreferences(name)
    override fun getFilesDir(): java.io.File = request?.owner?.filesDir ?: super.getFilesDir()
    override fun getCacheDir(): java.io.File = request?.owner?.cacheDir ?: super.getCacheDir()
    override fun getCodeCacheDir(): java.io.File = request?.owner?.codeCacheDir ?: super.getCodeCacheDir()
    override fun getExternalFilesDir(type: String?): java.io.File? = request?.owner?.getExternalFilesDir(type) ?: super.getExternalFilesDir(type)
    override fun getExternalCacheDir(): java.io.File? = request?.owner?.externalCacheDir ?: super.getExternalCacheDir()
    override fun getNoBackupFilesDir(): java.io.File = request?.owner?.noBackupFilesDir ?: super.getNoBackupFilesDir()
    override fun getDir(name: String?, mode: Int): java.io.File = request?.owner?.getDir(name, mode) ?: super.getDir(name, mode)
    override fun getDataDir(): java.io.File = request?.owner?.dataDir ?: super.getDataDir()
    override fun openFileInput(name: String?): java.io.FileInputStream =
        request?.owner?.openFileInput(name) ?: super.openFileInput(name)
    override fun openFileOutput(name: String?, mode: Int): java.io.FileOutputStream =
        request?.owner?.openFileOutput(name, mode) ?: super.openFileOutput(name, mode)
    override fun getFileStreamPath(name: String?): java.io.File =
        request?.owner?.getFileStreamPath(name) ?: super.getFileStreamPath(name)
    override fun fileList(): Array<String> = request?.owner?.fileList() ?: super.fileList()
    override fun deleteFile(name: String?): Boolean = request?.owner?.deleteFile(name) ?: super.deleteFile(name)
    override fun getDatabasePath(name: String?): java.io.File =
        request?.owner?.getDatabasePath(name) ?: super.getDatabasePath(name)
    override fun openOrCreateDatabase(name: String?, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?): android.database.sqlite.SQLiteDatabase =
        request?.owner?.openOrCreateDatabase(name, mode, factory) ?: super.openOrCreateDatabase(name, mode, factory)
    override fun openOrCreateDatabase(name: String?, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?, errorHandler: android.database.DatabaseErrorHandler?): android.database.sqlite.SQLiteDatabase =
        request?.owner?.openOrCreateDatabase(name, mode, factory, errorHandler) ?: super.openOrCreateDatabase(name, mode, factory, errorHandler)
    override fun databaseList(): Array<String> = request?.owner?.databaseList() ?: super.databaseList()
    override fun deleteDatabase(name: String?): Boolean = request?.owner?.deleteDatabase(name) ?: super.deleteDatabase(name)
    override fun getApplicationContext(): android.content.Context = request?.owner ?: super.getApplicationContext()
    private var assistant: DirectoryQrAssist? = null
    private val timer = Handler(Looper.getMainLooper())
    private val expire = Runnable { request?.cancelled() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val entry = DirectoryWindow.find(intent.getStringExtra("ticket").orEmpty())
        if (entry == null || entry.activity != null) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        request = entry
        if (Build.VERSION.SDK_INT >= 29) {
            val provider = LoginSite.entries.firstOrNull { it.name == intent.getStringExtra("provider") }
            assistant = DirectoryQrAssist(this,provider,entry,intent.getBooleanExtra("reminders",false))
        }
        val density = resources.displayMetrics.density
        fun px(v: Int) = (v * density).toInt()
        val content = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16),px(8),px(8),px(8))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(0xf5222730.toInt())
            }
            addView(ProgressBar(context),px(23),px(23))
            addView(TextView(context).apply {
                text = context.getString(cn.liuguang.cinema.R.string.directory_waiting, intent.getStringExtra("site").orEmpty())
                textSize = 14f
                maxLines = 2
                setTextColor(Color.WHITE)
                setPadding(px(12),0,px(4),0)
            },LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f))
            addView(Button(context,null,android.R.attr.borderlessButtonStyle).apply {
                text = "取消"
                setTextColor(Color.WHITE)
                setOnClickListener { entry.cancelled() }
            })
        }
        content.addView(bar,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply {
            setMargins(px(20),0,px(20),px(32))
        })
        setContentView(content)
        body = content
        window.decorView.viewTreeObserver.addOnGlobalLayoutListener(layout)
        window.insetDarkControls(content)
        onBackPressedDispatcher.addCallback(this) { entry.cancelled() }
        timer.postDelayed(expire,180_000)
        entry.attach(this,savedInstanceState)
    }

    override fun onStart() { super.onStart(); request?.owner?.windowStarted(this) }
    override fun onResume() {
        super.onResume()
        request?.leaveClient()
        request?.owner?.windowResumed(this)
        request?.resumed()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val entry = request ?: return
        if (hasFocus) { focused = true; entry.resumed() }
        if (!focused || !entry.active) return
        entry.focusChanged(hasFocus)
        if (Build.VERSION.SDK_INT >= 29) {
            if (hasFocus) assistant?.stop() else assistant?.watch()
        }
    }
    override fun onPause() { request?.owner?.windowPaused(this); super.onPause() }
    override fun onStop() { request?.owner?.windowStopped(this); super.onStop() }
    override fun onDestroy() {
        timer.removeCallbacks(expire)
        if (Build.VERSION.SDK_INT >= 29) assistant?.stop()
        window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
        body = null
        request?.let {
            it.owner.detachWindow(this)
            // A site may finish one Activity between steps and request another one
            // on the same ticket. Keep the ticket alive until host close or explicit
            // user cancellation; only detach this view instance here.
            it.detached(this)
            if (!it.active) { }
            else if (!isFinishing) it.cancelled()
        }
        request = null
        super.onDestroy()
    }
}
