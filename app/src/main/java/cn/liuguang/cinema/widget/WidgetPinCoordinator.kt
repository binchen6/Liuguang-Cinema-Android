package cn.liuguang.cinema.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class PinTarget(val simpleName: String, val label: String, val requestCode: Int) {
    CONTINUE("ContinueWatchingWidgetProvider", "继续观看", 7801),
    HUB("CinemaHubWidgetProvider", "快捷与联动", 7802);

    fun providerClass(): Class<out AppWidgetProvider> = when (this) {
        PinTarget.CONTINUE -> ContinueWatchingWidgetProvider::class.java
        PinTarget.HUB -> CinemaHubWidgetProvider::class.java
    }
}

data class PinRequestInfo(
    val target: PinTarget,
    val nonce: Long,
    val step: Int,
    val total: Int
)

enum class PinDecisionKind { Idle, RequestNow, Complete }

data class PinDecision(
    val kind: PinDecisionKind,
    val next: PinTarget? = null,
    val nonce: Long = 0L,
    val step: Int = 0,
    val total: Int = 0
)

/** Pure sequential pin queue. One system pin request at a time; stale nonces and
 * mismatched providers never advance the active queue. */
class WidgetPinQueueMachine {
    var nonce: Long = 0L
        private set
    var remaining: List<PinTarget> = emptyList()
        private set
    var inFlight: PinTarget? = null
        private set
    var baselineCount: Int = 0
        private set
    var total: Int = 0
        private set
    var finishedCount: Int = 0
        private set
    var finished: Boolean = true
        private set

    val isActive: Boolean get() = inFlight != null

    fun start(queue: List<PinTarget>, firstBaselineCount: Int, nonceSeed: Long): PinDecision {
        val clean = queue.distinct()
        nonce = nonceSeed
        remaining = clean.drop(1)
        total = clean.size
        finishedCount = 0
        if (clean.isEmpty()) {
            inFlight = null
            baselineCount = 0
            finished = true
            return PinDecision(PinDecisionKind.Idle, nonce = nonce)
        }
        val first = clean.first()
        inFlight = first
        baselineCount = firstBaselineCount
        finished = false
        return PinDecision(PinDecisionKind.RequestNow, first, nonce, step = 1, total = total)
    }

    fun onPinnedCallback(callbackNonce: Long, target: PinTarget?, nextTargetBaseline: Int = 0): PinDecision {
        val active = inFlight ?: return PinDecision(PinDecisionKind.Idle, nonce = nonce)
        if (finished || callbackNonce != nonce) return PinDecision(PinDecisionKind.Idle, nonce = nonce)
        if (target != null && target != active) return PinDecision(PinDecisionKind.Idle, nonce = nonce)
        return advance(nextTargetBaseline)
    }

    fun onObservedCount(target: PinTarget, currentCount: Int, nextTargetBaseline: Int = 0): PinDecision {
        val active = inFlight ?: return PinDecision(PinDecisionKind.Idle, nonce = nonce)
        if (finished || target != active || currentCount <= baselineCount)
            return PinDecision(PinDecisionKind.Idle, nonce = nonce)
        return advance(nextTargetBaseline)
    }

    fun cancel() {
        remaining = emptyList()
        inFlight = null
        finished = true
        finishedCount = 0
    }

    private fun advance(nextTargetBaseline: Int): PinDecision {
        finishedCount++
        val nextTarget = remaining.firstOrNull()
        return if (nextTarget == null) {
            remaining = emptyList()
            inFlight = null
            finished = true
            baselineCount = 0
            PinDecision(PinDecisionKind.Complete, nonce = nonce, step = finishedCount, total = total)
        } else {
            remaining = remaining.drop(1)
            inFlight = nextTarget
            baselineCount = nextTargetBaseline
            PinDecision(PinDecisionKind.RequestNow, nextTarget, nonce, step = finishedCount + 1, total = total)
        }
    }
}

const val WIDGET_PIN_STEP_TIMEOUT_MS = 45_000L

internal fun shouldExpireWidgetPinStep(startedAtMs: Long, nowMs: Long, timeoutMs: Long = WIDGET_PIN_STEP_TIMEOUT_MS): Boolean =
    startedAtMs > 0L && nowMs - startedAtMs >= timeoutMs

internal fun pinIssuedAccepted(issuedTarget: PinTarget, issuedOk: Boolean): List<Pair<String, Boolean>> =
    listOf(issuedTarget.simpleName to issuedOk)

enum class PinStartKind { Requested, AllAlreadyPinned, Unsupported, Rejected }

data class PinStartResult(
    val kind: PinStartKind,
    val targets: List<PinTarget> = emptyList(),
    val accepted: List<Pair<String, Boolean>> = emptyList(),
    val message: String = ""
)

data class WidgetPinUiState(
    val continueCount: Int = 0,
    val hubCount: Int = 0,
    val inFlight: PinTarget? = null,
    val step: Int = 0,
    val total: Int = 0,
    val message: String = "",
    val revision: Long = 0L
)

object WidgetPinCoordinator {
    const val ACTION_PINNED = "cn.liuguang.cinema.action.WIDGET_PINNED"
    const val EXTRA_SESSION_NONCE = "cinema_pin_session_nonce"
    const val EXTRA_PIN_PROVIDER = "cinema_pin_provider"

    private val lock = Any()
    private val machine = WidgetPinQueueMachine()
    private val timeoutScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var stepTimeoutJob: Job? = null
    private var nonceCounter: Long = System.currentTimeMillis()
    private val mutableState = MutableStateFlow(WidgetPinUiState())
    val state: StateFlow<WidgetPinUiState> = mutableState.asStateFlow()

    /** Pure queue planning: both widgets only request missing ones unless forceAdditional;
     * a single entry requests its explicitly named widget. */
    fun planQueue(
        continueCount: Int,
        hubCount: Int,
        both: Boolean = true,
        single: PinTarget? = null,
        forceAdditional: Boolean = false
    ): Pair<PinStartKind, List<PinTarget>> {
        val queue = when {
            single != null -> listOf(single)
            forceAdditional -> listOf(PinTarget.CONTINUE, PinTarget.HUB)
            both -> buildList {
                if (continueCount <= 0) add(PinTarget.CONTINUE)
                if (hubCount <= 0) add(PinTarget.HUB)
            }
            else -> emptyList()
        }
        return if (queue.isEmpty()) PinStartKind.AllAlreadyPinned to emptyList() else PinStartKind.Requested to queue
    }

    private fun countFor(manager: AppWidgetManager, context: Context, target: PinTarget): Int =
        runCatching { manager.getAppWidgetIds(ComponentName(context, target.providerClass())).size }.getOrDefault(0)

    fun refreshCounts(context: Context) {
        val app = context.applicationContext ?: context
        val manager = AppWidgetManager.getInstance(app) ?: return
        val c = countFor(manager, app, PinTarget.CONTINUE)
        val h = countFor(manager, app, PinTarget.HUB)
        synchronized(lock) {
            mutableState.value = mutableState.value.copy(continueCount = c, hubCount = h, revision = mutableState.value.revision + 1)
        }
    }

    fun pin(context: Context, both: Boolean = true, single: PinTarget? = null, forceAdditional: Boolean = false): PinStartResult {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            val manager = AppWidgetManager.getInstance(app)
            val supported = manager != null && runCatching { manager.isRequestPinAppWidgetSupported }.getOrDefault(false)
            if (manager == null || !supported) {
                val scopeTargets = single?.let { listOf(it) } ?: listOf(PinTarget.CONTINUE, PinTarget.HUB)
                mutableState.value = mutableState.value.copy(message = "桌面不支持一键固定", revision = mutableState.value.revision + 1)
                return PinStartResult(PinStartKind.Unsupported,
                    accepted = scopeTargets.map { it.simpleName to false },
                    message = "桌面暂不支持一键固定，请长按桌面空白处 → 小部件（澎湃OS 选「安卓小部件」）搜索「流光影院」添加")
            }
            val cCount = countFor(manager, app, PinTarget.CONTINUE)
            val hCount = countFor(manager, app, PinTarget.HUB)
            val (planKind, queue) = planQueue(cCount, hCount, both, single, forceAdditional)
            if (planKind == PinStartKind.AllAlreadyPinned) {
                val msg = "两个小部件均已添加到桌面（继续观看 $cCount 个、快捷与联动 $hCount 个）"
                mutableState.value = mutableState.value.copy(
                    continueCount = cCount, hubCount = hCount, inFlight = null,
                    message = msg, revision = mutableState.value.revision + 1)
                return PinStartResult(PinStartKind.AllAlreadyPinned,
                    accepted = listOf(PinTarget.CONTINUE.simpleName to true, PinTarget.HUB.simpleName to true), message = msg)
            }
            val first = queue.first()
            stepTimeoutJob?.cancel()
            stepTimeoutJob = null
            val decision = machine.start(queue, countFor(manager, app, first), ++nonceCounter)
            val ok = decision.next?.let { issueRequest(app, manager, it, decision.nonce) } ?: false
            return if (ok) {
                val msg = when {
                    queue.size == 1 -> "已拉起「${first.label}」固定确认，请在桌面确认添加"
                    queue.size > 1 -> "正在依次确认添加两个小部件：请先在桌面确认第 1 个「${first.label}」，添加成功后将自动弹出第 2 个"
                    else -> ""
                }
                mutableState.value = WidgetPinUiState(
                    continueCount = countFor(manager, app, PinTarget.CONTINUE),
                    hubCount = countFor(manager, app, PinTarget.HUB),
                    inFlight = machine.inFlight, step = 1, total = queue.size, message = msg,
                    revision = mutableState.value.revision + 1
                )
                scheduleStepTimeout(app, decision.nonce, first)
                PinStartResult(PinStartKind.Requested, queue, pinIssuedAccepted(first, true), msg)
            } else {
                stepTimeoutJob?.cancel()
                stepTimeoutJob = null
                machine.cancel()
                val msg = "当前桌面拒绝了固定请求，请长按桌面空白处手动添加小部件"
                mutableState.value = mutableState.value.copy(
                    continueCount = cCount, hubCount = hCount, inFlight = null, message = msg,
                    revision = mutableState.value.revision + 1)
                PinStartResult(PinStartKind.Rejected, listOf(first), listOf(first.simpleName to false), msg)
            }
        }
    }

    internal fun handlePinnedCallback(context: Context, nonce: Long, target: PinTarget?) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            val manager = AppWidgetManager.getInstance(app) ?: return
            val nextTarget = machine.remaining.firstOrNull()
            val nextBaseline = nextTarget?.let { countFor(manager, app, it) } ?: 0
            val decision = machine.onPinnedCallback(nonce, target, nextBaseline)
            applyDecision(app, manager, decision)
        }
        CinemaWidgets.updateAll(app)
    }

    /** Called from widget provider onEnabled/onUpdate and settings page ON_RESUME. */
    fun onHostResumedOrUpdated(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            val manager = AppWidgetManager.getInstance(app) ?: return
            val c = countFor(manager, app, PinTarget.CONTINUE)
            val h = countFor(manager, app, PinTarget.HUB)
            val active = machine.inFlight
            if (active != null) {
                val nextTarget = machine.remaining.firstOrNull()
                val nextBaseline = nextTarget?.let { countFor(manager, app, it) } ?: 0
                val decision = machine.onObservedCount(active, if (active == PinTarget.CONTINUE) c else h, nextBaseline)
                applyDecision(app, manager, decision)
            } else {
                mutableState.value = mutableState.value.copy(
                    continueCount = c, hubCount = h, revision = mutableState.value.revision + 1)
            }
        }
    }

    fun cancelCurrent(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            stepTimeoutJob?.cancel()
            stepTimeoutJob = null
            machine.cancel()
            val manager = AppWidgetManager.getInstance(app)
            val c = manager?.let { countFor(it, app, PinTarget.CONTINUE) } ?: mutableState.value.continueCount
            val h = manager?.let { countFor(it, app, PinTarget.HUB) } ?: mutableState.value.hubCount
            mutableState.value = WidgetPinUiState(c, h, null, message = "已取消当前小部件添加流程",
                revision = mutableState.value.revision + 1)
        }
    }

    private fun scheduleStepTimeout(context: Context, expectedNonce: Long, target: PinTarget) {
        stepTimeoutJob?.cancel()
        val app = context.applicationContext ?: context
        stepTimeoutJob = timeoutScope.launch {
            delay(WIDGET_PIN_STEP_TIMEOUT_MS)
            synchronized(lock) {
                if (machine.nonce != expectedNonce || machine.inFlight != target) return@launch
                machine.cancel()
                stepTimeoutJob = null
                val manager = AppWidgetManager.getInstance(app)
                val c = manager?.let { countFor(it, app, PinTarget.CONTINUE) } ?: mutableState.value.continueCount
                val h = manager?.let { countFor(it, app, PinTarget.HUB) } ?: mutableState.value.hubCount
                mutableState.value = WidgetPinUiState(c, h, null,
                    message = "「${target.label}」固定确认超时未完成，已自动结束当前流程，可重试或手动添加",
                    revision = mutableState.value.revision + 1)
            }
        }
    }

    private fun applyDecision(context: Context, manager: AppWidgetManager, decision: PinDecision) {
        val c = countFor(manager, context, PinTarget.CONTINUE)
        val h = countFor(manager, context, PinTarget.HUB)
        when (decision.kind) {
            PinDecisionKind.RequestNow -> {
                val target = decision.next ?: return
                val ok = issueRequest(context, manager, target, decision.nonce)
                if (!ok) {
                    stepTimeoutJob?.cancel()
                    stepTimeoutJob = null
                    machine.cancel()
                    mutableState.value = WidgetPinUiState(c, h, null, message = "后续小部件固定请求未获桌面接受，可手动添加",
                        revision = mutableState.value.revision + 1)
                    return
                }
                val msg = if (decision.total > 1 && decision.step < decision.total)
                    "第 ${decision.step - 1}/${decision.total} 个已落地，正在拉起「${target.label}」固定确认（${decision.step}/${decision.total}）"
                else "已拉起「${target.label}」固定确认，请在桌面确认添加"
                mutableState.value = WidgetPinUiState(c, h, machine.inFlight, decision.step, decision.total,
                    msg, mutableState.value.revision + 1)
                scheduleStepTimeout(context, decision.nonce, target)
            }
            PinDecisionKind.Complete -> {
                stepTimeoutJob?.cancel()
                stepTimeoutJob = null
                val msg = if (decision.total > 1) "两个桌面小部件均已确认添加到桌面" else "桌面小部件已确认添加到桌面"
                mutableState.value = WidgetPinUiState(c, h, null, decision.step, decision.total,
                    msg, mutableState.value.revision + 1)
            }
            PinDecisionKind.Idle -> {
                mutableState.value = mutableState.value.copy(continueCount = c, hubCount = h,
                    revision = mutableState.value.revision + 1)
            }
        }
    }

    private fun previewViews(context: Context, target: PinTarget): RemoteViews = when (target) {
        PinTarget.CONTINUE -> CinemaWidgets.continueViews(context, 0, CinemaWidgets.continueSnapshot(context), poster = null)
        PinTarget.HUB -> CinemaWidgets.hubViews(context, 0, CinemaWidgets.hubSnapshot(context))
    }

    private fun issueRequest(context: Context, manager: AppWidgetManager, target: PinTarget, nonce: Long): Boolean {
        val extras = runCatching {
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, previewViews(context, target)) }
        }.getOrNull()
        val mutableFlag = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val callbackIntent = Intent(context, WidgetPinReceiver::class.java).apply {
            action = ACTION_PINNED
            data = "liuguang://widget/pin/$nonce/${target.simpleName}".toUri()
            putExtra(EXTRA_SESSION_NONCE, nonce)
            putExtra(EXTRA_PIN_PROVIDER, target.simpleName)
        }
        val callback = runCatching {
            PendingIntent.getBroadcast(context, target.requestCode, callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag)
        }.getOrNull() ?: return false
        return runCatching {
            manager.requestPinAppWidget(ComponentName(context, target.providerClass()), extras, callback)
        }.getOrDefault(false)
    }
}

class WidgetPinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != WidgetPinCoordinator.ACTION_PINNED) return
        val nonce = intent.getLongExtra(WidgetPinCoordinator.EXTRA_SESSION_NONCE, Long.MIN_VALUE)
        val name = intent.getStringExtra(WidgetPinCoordinator.EXTRA_PIN_PROVIDER)
        val target = PinTarget.entries.firstOrNull { it.simpleName == name }
        runCatching { WidgetPinCoordinator.handlePinnedCallback(context, nonce, target) }
    }
}
