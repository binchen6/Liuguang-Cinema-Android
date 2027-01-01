package cn.liuguang.cinema

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Measures the first submitted frame containing real Settings content, not an old-page frame. */
class SettingsMotionDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private fun report(text: String) = runner.sendStatus(0, Bundle().apply { putString("stream", "\nQA $text\n") })

    @Test fun repeatedSettingsFirstFrames() {
        assumeTrue(args.getString("motionQA") == "1")
        check(BuildConfig.BUILD_TYPE == "debug" && app.packageName == "cn.liuguang.cinema.qa.debug")
        runCatching {
            runner.uiAutomation.executeShellCommand(
                "am start -W -n ${app.packageName}/cn.liuguang.cinema.MainActivity"
            ).close()
        }.getOrElse { app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        var host: MainActivity? = null
        val deadline = SystemClock.elapsedRealtime() + 25_000L
        while (host == null && SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync {
                host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it.model.ready && it.hasWindowFocus() }
            }
            if (host == null) SystemClock.sleep(100)
        }
        val activity = requireNotNull(host)
        val cold = args.getString("coldOpen") == "1"
        val repeats = if (cold) 1 else args.getString("repeats")?.toIntOrNull()?.coerceIn(2, 20) ?: 8
        check(!activity.model.reduced && android.animation.ValueAnimator.areAnimatorsEnabled())
        report("debuggable=${app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0} cold=$cold repeats=$repeats")

        val frames = ConcurrentLinkedQueue<FrameMetrics>()
        val thread = HandlerThread("qa-settings-motion").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, info, _ -> frames.add(FrameMetrics(info)) }
        runner.runOnMainSync {
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        }
        try {
            if (!cold) {
                runner.runOnMainSync { activity.model.go(Screen.Mine) }
                SystemClock.sleep(650)
                tap(activity, settingsEntry(activity))
                SystemClock.sleep(500)
                runner.runOnMainSync { activity.model.back() }
                SystemClock.sleep(450)
            }
            repeat(repeats) { index ->
                runner.runOnMainSync { if (activity.model.screen != Screen.Mine) activity.model.go(Screen.Mine) }
                SystemClock.sleep(700)
                val point = settingsEntry(activity)
                frames.clear()
                val contentAt = AtomicLong()
                val view = activity.window.decorView
                val preDraw = object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (contentAt.get() == 0L && activity.model.screen == Screen.Settings && hasSettingsList(view)) {
                            contentAt.compareAndSet(0L, System.nanoTime())
                        }
                        return true
                    }
                }
                runner.runOnMainSync { view.viewTreeObserver.addOnPreDrawListener(preDraw) }
                val release = tap(activity, point)
                val visibleDeadline = SystemClock.elapsedRealtime() + 2500L
                while (contentAt.get() == 0L && SystemClock.elapsedRealtime() < visibleDeadline) SystemClock.sleep(5)
                check(contentAt.get() > 0L) { "Settings content was never submitted" }
                SystemClock.sleep(360)
                runner.runOnMainSync { view.viewTreeObserver.removeOnPreDrawListener(preDraw) }
                val collected = frames.filter {
                    it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) >= release &&
                        it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) <= contentAt.get() + 260_000_000L
                }.distinctBy { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
                val work = collected.map { it.getMetric(FrameMetrics.TOTAL_DURATION) / 1000 }.sorted()
                val cpu = collected.map { f ->
                    (f.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) + f.getMetric(FrameMetrics.ANIMATION_DURATION) +
                        f.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) + f.getMetric(FrameMetrics.DRAW_DURATION)) / 1000
                }.sorted()
                val gpu = if (Build.VERSION.SDK_INT >= 31)
                    collected.map { it.getMetric(FrameMetrics.GPU_DURATION) / 1000 }.sorted() else emptyList()
                val intervals = collected.map { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
                    .zipWithNext { a, b -> (b - a) / 1000 }.filter { it in 1000L..250_000L }.sorted()
                fun List<Long>.pct(n: Int) = if (isEmpty()) 0L else this[(lastIndex * n) / 100]
                val late = if (Build.VERSION.SDK_INT >= 31) collected.count {
                    val limit = it.getMetric(FrameMetrics.DEADLINE)
                    limit > 0 && it.getMetric(FrameMetrics.TOTAL_DURATION) > limit
                } else -1
                val contentUs = (contentAt.get() - release) / 1000
                report("open=${if (cold) "cold" else "warm"} run=${index + 1} contentUs=$contentUs frames=${work.size} " +
                    "workP50Us=${work.pct(50)} workP95Us=${work.pct(95)} workP99Us=${work.pct(99)} " +
                    "cpuP50Us=${cpu.pct(50)} cpuP95Us=${cpu.pct(95)} cpuP99Us=${cpu.pct(99)} " +
                    "gpuP50Us=${gpu.pct(50)} gpuP95Us=${gpu.pct(95)} gpuP99Us=${gpu.pct(99)} " +
                    "intervalP50Us=${intervals.pct(50)} intervalP95Us=${intervals.pct(95)} intervalP99Us=${intervals.pct(99)} " +
                    "over20ms=${work.count { it > 20_000 }} over32ms=${work.count { it > 32_000 }} late=$late")
                check(work.isNotEmpty()) { "No frame metrics for Settings open" }
                runner.runOnMainSync { activity.model.back() }
                SystemClock.sleep(380)
            }
        } finally {
            runner.runOnMainSync {
                activity.window.removeOnFrameMetricsAvailableListener(listener)
                activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            thread.quitSafely()
            thread.join(2000)
        }
    }

    private fun root(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) root(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun find(node: SemanticsNode, predicate: (SemanticsNode) -> Boolean): SemanticsNode? {
        if (predicate(node)) return node
        return node.children.firstNotNullOfOrNull { find(it, predicate) }
    }

    private fun hasSettingsList(view: View): Boolean =
        root(view)?.semanticsOwner?.rootSemanticsNode?.let { root ->
            find(root) {
                it.config.getOrNull(SemanticsProperties.TestTag) == "settings-list" &&
                    it.layoutInfo.isPlaced && !it.boundsInWindow.isEmpty
            } != null
        } == true

    private fun settingsEntry(host: MainActivity): Rect {
        val limit = SystemClock.elapsedRealtime() + 2500L
        do {
            var result: Rect? = null
            runner.runOnMainSync {
                result = root(host.window.decorView)?.semanticsOwner?.rootSemanticsNode?.let { root ->
                    find(root) { node ->
                        val text = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                        Screen.Settings.title in text && SemanticsActions.OnClick in node.config && !node.boundsInWindow.isEmpty
                    }
                }?.let { node ->
                    val b = node.boundsInWindow
                    val at = IntArray(2)
                    host.window.decorView.getLocationOnScreen(at)
                    Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt()).apply { offset(at[0], at[1]) }
                }
            }
            result?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < limit)
        error("No Settings entry")
    }

    private fun tap(host: MainActivity, point: Rect): Long {
        val origin = IntArray(2)
        runner.runOnMainSync { host.window.decorView.getLocationOnScreen(origin) }
        val start = SystemClock.uptimeMillis()
        val x = point.exactCenterX() - origin[0]
        val y = point.exactCenterY() - origin[1]
        send(host, start, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(62)
        val release = System.nanoTime()
        send(host, start, MotionEvent.ACTION_UP, x, y)
        return release
    }

    private fun send(host: MainActivity, start: Long, action: Int, x: Float, y: Float) {
        runner.runOnMainSync {
            val view = host.window.decorView
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { host.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }
}
