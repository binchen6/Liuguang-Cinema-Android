package cn.liuguang.cinema.data

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.SystemClock
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.platform.FocusIslandNotifier
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class UpdateStage { Idle, Check, Current, Offer, Download, Paused, Ready, Verify, Error }
internal const val AUTO_UPDATE_KEY = "updates.autoCheck"
internal const val SKIPPED_UPDATE_KEY = "updates.skippedVersion"
internal const val NEVER_CHECK_UPDATE_KEY = "updates.neverCheck"
internal fun autoCheckAllowed(enabled: Boolean, privateMode: Boolean, online: Boolean, neverCheck: Boolean = false): Boolean =
    enabled && !neverCheck && !privateMode && online
internal fun shouldPromptUpdate(
    offer: UpdateOffer?,
    currentCode: Int,
    skippedCode: Int,
    neverCheck: Boolean,
    manual: Boolean
): Boolean {
    if (offer == null || offer.version.code <= currentCode) return false
    if (manual) return true
    return !neverCheck && offer.version.code > skippedCode
}
internal data class UpdateState(
    val stage: UpdateStage = UpdateStage.Idle, val offer: UpdateOffer? = null, val message: String = "",
    val progress: UpdateProgress? = null, val direct: Boolean = false, val file: File? = null,
    val dnsProblem: Boolean = false, val manual: Boolean = false
) {
    val busy get() = stage==UpdateStage.Check || stage==UpdateStage.Download || stage==UpdateStage.Verify
}

/** Own the download above the About composition. A paused job must finish closing its
 * calls and files before a retry, and returning to About can't start a second job. */
internal class AndroidUpdates(
    private val app: Application, private val scope: CoroutineScope,
    private val http: UpdateHttp = UpdateHttp(), private val vault: Vault? = null
) {
    companion object {
        @Volatile internal var notificationTarget: AndroidUpdates? = null

        internal fun deadUpdateActionOpensAbout(action: String?, hasTarget: Boolean): Boolean =
            !hasTarget && (action == UpdateDownloadActionReceiver.ACTION_PAUSE ||
                action == UpdateDownloadActionReceiver.ACTION_RESUME)
    }

    private val source = ReleaseSource(http)
    private val transfer = UpdateTransfer(app.cacheDir,http) { file,offer ->
        UpdateInstaller.verifyUpgrade(app,file,offer)
    }
    private val mutable = MutableStateFlow(UpdateState())
    val state = mutable.asStateFlow()
    private var active: Job? = null
    private var lastNoticeAt = 0L
    private var lastNoticePct = -1
    private var lastNoticeStage: UpdateStage? = null
    private var lastNoticeMessage = ""
    private var suppressReadyNotice = false

    init {
        notificationTarget = this
        scope.launch {
            state.collect { syncDownloadNotification(it) }
        }
    }

    private fun storeOrVault(): Vault? = vault ?: runCatching { CinemaData.vault }.getOrNull()

    private fun syncDownloadNotification(s: UpdateState) {
        val stage = s.stage
        if (stage != UpdateStage.Download && stage != UpdateStage.Verify && stage != UpdateStage.Paused &&
            stage != UpdateStage.Ready && stage != UpdateStage.Error) {
            lastNoticeAt = 0L; lastNoticePct = -1; lastNoticeStage = null; lastNoticeMessage = ""
            FocusIslandNotifier.cancelUpdateDownloadNotification(app)
            return
        }
        if (stage == UpdateStage.Ready && suppressReadyNotice) {
            lastNoticeAt = 0L; lastNoticePct = -1; lastNoticeStage = stage; lastNoticeMessage = s.message
            FocusIslandNotifier.cancelUpdateDownloadNotification(app)
            return
        }
        val progress = s.progress
        val pct = when {
            stage == UpdateStage.Ready -> 100
            progress != null && progress.total > 0L -> ((progress.saved.coerceAtLeast(0L) * 100L / progress.total).coerceIn(0L, 100L)).toInt()
            else -> -1
        }
        val now = SystemClock.elapsedRealtime()
        val messageChanged = stage == UpdateStage.Error && s.message != lastNoticeMessage
        if (!messageChanged && !FocusIslandNotifier.shouldPostUpdateNotice(
                lastNoticeAt, lastNoticePct, lastNoticeStage?.name.orEmpty(), now, pct, stage.name)) return
        lastNoticeAt = now; lastNoticePct = pct; lastNoticeStage = stage; lastNoticeMessage = s.message
        val store = storeOrVault()
        val live = store?.flag("private") != true && FocusIslandNotifier.isEnabled(store)
        val payload = FocusIslandNotifier.updateDownloadPayload(
            versionName = s.offer?.version?.name ?: BuildConfig.VERSION_NAME,
            stage = stage,
            progress = pct,
            route = progress?.route.orEmpty(),
            bytesPerSecond = if (stage == UpdateStage.Download) progress?.bytesPerSecond ?: 0L else 0L,
            message = s.message,
            liveIsland = live
        )
        runCatching { FocusIslandNotifier.showUpdateDownloadNotification(app, store, payload) }
    }

    fun check(silent: Boolean = false) {
        if (active != null || state.value.busy) return
        if (!silent) mutable.value = UpdateState(UpdateStage.Check, manual = true)
        active = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val offer = source.latest()
                mutable.value = if (offer.version.code > BuildConfig.VERSION_CODE)
                    UpdateState(UpdateStage.Offer,offer,"有新版本 ${offer.version.name}", manual = !silent)
                else if (silent) UpdateState()
                else UpdateState(UpdateStage.Current,message="已是最新正式版", manual = true)
            } catch (e: CancellationException) {
                mutable.value=UpdateState()
                throw e
            } catch (e: Exception) {
                if (silent) mutable.value = UpdateState()
                else failed(e,null)
            }
            finally { active = null }
        }
        active?.start()
    }

    /** Cold-start silent check; callers enforce private/offline/opt-out policy. */
    fun autoCheck(enabled: Boolean, privateMode: Boolean, online: Boolean, neverCheck: Boolean = false) {
        if (autoCheckAllowed(enabled, privateMode, online, neverCheck)) check(silent = true)
    }

    fun download(direct: Boolean) {
        val old = state.value
        val published = old.offer ?: return
        if (active != null || old.busy || published.version.code <= BuildConfig.VERSION_CODE) return
        suppressReadyNotice = false
        mutable.value = UpdateState(UpdateStage.Download,published,"读取官方校验信息",direct=direct)
        active = scope.launch(start = CoroutineStart.LAZY) {
            var offer = published
            try {
                offer = source.verifiedOffer(published)
                val saved = offer
                val metered = app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false
                val current = coroutineContext.job
                val file = transfer.download(saved,direct,if (metered) 2 else 3) { progress ->
                    if (current.isActive) mutable.value=UpdateState(UpdateStage.Download,saved,progress.route,progress,direct)
                }
                ensureActive()
                mutable.value = UpdateState(UpdateStage.Ready,saved,"安装包和发布签名已核对",file=file)
            } catch (e: CancellationException) {
                mutable.value = mutable.value.copy(stage=UpdateStage.Paused,offer=offer,message="已暂停，完整分段已保留")
                throw e
            } catch (e: Exception) { failed(e,offer) }
            finally { active = null }
        }
        active?.start()
    }

    fun pause() {
        if (state.value.stage == UpdateStage.Download || state.value.stage == UpdateStage.Check) active?.cancel()
    }

    fun resumeDownload() {
        val s = state.value
        if (s.stage != UpdateStage.Paused) return
        val current = active
        if (current != null) {
            scope.launch {
                current.join()
                if (state.value.stage == UpdateStage.Paused) download(s.direct)
            }
        } else download(s.direct)
    }

    private fun failed(e: Exception, offer: UpdateOffer?) {
        val dns = e is java.net.UnknownHostException
        mutable.value = UpdateState(UpdateStage.Error,offer,
            if (dns) "地址解析失败，可更换下方的备用解析后重试" else e.forUser(),dnsProblem=dns)
    }

    /** Called from a visible page after the user chooses Install. No background launches. */
    suspend fun verifiedFile(): File? {
        val old = state.value
        val file = old.file ?: return null
        val offer = old.offer ?: return null
        if (old.stage != UpdateStage.Ready || active != null) return null
        mutable.value=old.copy(stage=UpdateStage.Verify,message="正在复核安装包")
        return try {
            withContext(Dispatchers.IO) {
                if (!UpdateTransfer.matches(file,offer)) throw UserProblem("文件已变化或被清理，请重新下载")
                UpdateInstaller.verifyUpgrade(app,file,offer)
            }
            suppressReadyNotice = true
            FocusIslandNotifier.cancelUpdateDownloadNotification(app)
            mutable.value=old
            file
        } catch (e: CancellationException) {
            mutable.value=old
            throw e
        } catch (e: Exception) { failed(e,offer); null }
    }
}

class UpdateDownloadActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_PAUSE = "cn.liuguang.cinema.action.UPDATE_DOWNLOAD_PAUSE"
        const val ACTION_RESUME = "cn.liuguang.cinema.action.UPDATE_DOWNLOAD_RESUME"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: context ?: return
        val target = AndroidUpdates.notificationTarget
        if (target == null) {
            FocusIslandNotifier.cancelUpdateDownloadNotification(appContext)
            if (AndroidUpdates.deadUpdateActionOpensAbout(intent?.action, hasTarget = false)) {
                runCatching {
                    appContext.startActivity(Intent(appContext, MainActivity::class.java).apply {
                        action = "widget_open"
                        putExtra("widget_target", "about")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                }
            }
            return
        }
        when (intent?.action) {
            ACTION_PAUSE -> target.pause()
            ACTION_RESUME -> target.resumeDownload()
        }
    }
}
