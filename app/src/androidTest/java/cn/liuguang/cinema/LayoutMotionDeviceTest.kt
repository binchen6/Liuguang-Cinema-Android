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
import android.view.Window
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.data.LayoutMode
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LayoutMotionDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private fun report(text: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })

    @Test fun heroAndCardPathsAtSimulatedLayout() {
        assumeTrue(args.getString("motionQA") == "1")
        val mode = when (args.getString("layoutMode")) {
            "tv" -> LayoutMode.Tv
            "tablet" -> LayoutMode.Tablet
            else -> LayoutMode.Phone
        }
        val activity = awaitActivity()
        val original = activity.model.layoutMode
        val frames = ConcurrentLinkedQueue<FrameMetrics>()
        val thread = HandlerThread("qa-layout-motion").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, info, _ -> frames.add(FrameMetrics(info)) }
        runner.runOnMainSync {
            activity.window.addOnFrameMetricsAvailableListener(listener,Handler(thread.looper))
            activity.model.layoutMode = mode
            activity.model.go(Screen.Home)
        }
        if (mode != LayoutMode.Phone) {
            runner.uiAutomation.executeShellCommand("cmd window user-rotation lock 1").close()
        }
        try {
            SystemClock.sleep(if (mode == LayoutMode.Phone) 900 else 1800)
            var films = activity.model.page.current.films
            val deadline = SystemClock.elapsedRealtime()+45_000L
            while (films.size < 2 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(200)
                films = activity.model.page.current.films
            }
            report("catalog films=${films.size} loading=${activity.model.page.loading} " +
                "problem=${activity.model.page.problem.isNotBlank()} selected=${activity.model.selected != null}")
            check(films.size >= 2)
            val config = activity.resources.configuration
            report("layout=$mode widthDp=${config.screenWidthDp} heightDp=${config.screenHeightDp} " +
                "density=${activity.resources.displayMetrics.densityDpi} orientation=${config.orientation} " +
                "simulation=Redmi-${Build.MODEL}")
            val hero = films.first().name
            measure(activity,frames,"hero-open",Screen.Detail) { tap(activity,entry(activity,hero)) }
            measure(activity,frames,"hero-back",Screen.Home) { runner.runOnMainSync { activity.model.back() } }
            capture(activity,"hero-open",Screen.Detail) { tap(activity,entry(activity,hero)) }
            capture(activity,"hero-back",Screen.Home) { runner.runOnMainSync { activity.model.back() } }
            measure(activity,frames,"card-open",Screen.Detail) { tap(activity,entryLast(activity,"评分：")) }
            measure(activity,frames,"card-back",Screen.Home) { runner.runOnMainSync { activity.model.back() } }
            capture(activity,"card-open",Screen.Detail) { tap(activity,entryLast(activity,"评分：")) }
            capture(activity,"card-back",Screen.Home) { runner.runOnMainSync { activity.model.back() } }
        } finally {
            if (mode != LayoutMode.Phone) runner.uiAutomation.executeShellCommand("cmd window user-rotation lock 0").close()
            runner.runOnMainSync {
                activity.model.layoutMode = original
                activity.window.removeOnFrameMetricsAvailableListener(listener)
            }
            thread.quitSafely()
            thread.join(2000)
        }
    }

    private fun awaitActivity(): MainActivity {
        val app = runner.targetContext
        runCatching {
            runner.uiAutomation.executeShellCommand("am start -W -n ${app.packageName}/cn.liuguang.cinema.MainActivity").close()
        }.getOrElse { app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        var host: MainActivity? = null
        val deadline = SystemClock.elapsedRealtime()+25_000L
        while (host == null && SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync {
                host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it.model.ready && it.hasWindowFocus() }
            }
            if (host == null) SystemClock.sleep(100)
        }
        return requireNotNull(host)
    }

    private fun root(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) root(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun find(node: SemanticsNode, labels: Array<out String>): Rect? {
        val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        if (labels.any { label -> texts.any { label in it } } && SemanticsActions.OnClick in node.config && !node.boundsInWindow.isEmpty) {
            val b = node.boundsInWindow
            return Rect(b.left.toInt(),b.top.toInt(),b.right.toInt(),b.bottom.toInt())
        }
        return node.children.firstNotNullOfOrNull { find(it,labels) }
    }

    private fun entry(host: MainActivity, vararg labels: String): Rect {
        val deadline = SystemClock.elapsedRealtime()+3500L
        do {
            var result: Rect? = null
            runner.runOnMainSync {
                result = root(host.window.decorView)?.semanticsOwner?.rootSemanticsNode?.let { find(it,labels) }
                result?.let { rect ->
                    val at = IntArray(2)
                    host.window.decorView.getLocationOnScreen(at)
                    rect.offset(at[0],at[1])
                }
            }
            result?.let { return it }
            SystemClock.sleep(70)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No entry ${labels.first()}")
    }

    private fun findLast(node: SemanticsNode, labels: Array<out String>): Rect? {
        node.children.asReversed().forEach { child -> findLast(child,labels)?.let { return it }
        }
        val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        if (labels.any { label -> texts.any { label in it } } && SemanticsActions.OnClick in node.config && !node.boundsInWindow.isEmpty) {
            val b = node.boundsInWindow
            return Rect(b.left.toInt(),b.top.toInt(),b.right.toInt(),b.bottom.toInt())
        }
        return null
    }

    private fun entryLast(host: MainActivity, vararg labels: String): Rect {
        val deadline = SystemClock.elapsedRealtime()+3500L
        do {
            var result: Rect? = null
            runner.runOnMainSync {
                result = root(host.window.decorView)?.semanticsOwner?.rootSemanticsNode?.let { findLast(it,labels) }
                result?.let { rect ->
                    val at = IntArray(2)
                    host.window.decorView.getLocationOnScreen(at)
                    rect.offset(at[0],at[1])
                }
            }
            result?.let { return it }
            SystemClock.sleep(70)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No visible card ${labels.first()}")
    }

    private fun tap(host: MainActivity, point: Rect) {
        val at = IntArray(2)
        runner.runOnMainSync { host.window.decorView.getLocationOnScreen(at) }
        val start = SystemClock.uptimeMillis()
        val x = point.exactCenterX()-at[0]
        val y = point.exactCenterY()-at[1]
        send(host,start,MotionEvent.ACTION_DOWN,x,y)
        SystemClock.sleep(62)
        send(host,start,MotionEvent.ACTION_UP,x,y)
    }

    private fun send(host: MainActivity, start: Long, action: Int, x: Float, y: Float) {
        runner.runOnMainSync {
            val event = MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,x,y,0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { host.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun measure(host: MainActivity, frames: ConcurrentLinkedQueue<FrameMetrics>, key: String, target: Screen, action: () -> Unit) {
        frames.clear()
        val start = System.nanoTime()
        action()
        SystemClock.sleep(1050)
        check(host.model.screen == target) { "$key ended at ${host.model.screen}" }
        val collected = frames.filter { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) >= start }
            .distinctBy { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
        val work = collected.map { it.getMetric(FrameMetrics.TOTAL_DURATION)/1000 }.sorted()
        val intervals = collected.map { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
            .zipWithNext { a,b -> (b-a)/1000 }.filter { it in 1000L..250_000L }.sorted()
        val cpu = collected.map { f -> (f.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)+f.getMetric(FrameMetrics.ANIMATION_DURATION)+
            f.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)+f.getMetric(FrameMetrics.DRAW_DURATION))/1000 }.sorted()
        val gpu = if (Build.VERSION.SDK_INT >= 31) collected.map { it.getMetric(FrameMetrics.GPU_DURATION)/1000 }.sorted() else emptyList()
        fun List<Long>.pct(n: Int) = if (isEmpty()) 0L else this[lastIndex*n/100]
        report("path=$key frames=${work.size} workP50Us=${work.pct(50)} workP95Us=${work.pct(95)} workP99Us=${work.pct(99)} " +
            "cpuP50Us=${cpu.pct(50)} gpuP50Us=${gpu.pct(50)} intervalP50Us=${intervals.pct(50)} " +
            "intervalP95Us=${intervals.pct(95)} intervalP99Us=${intervals.pct(99)} over20ms=${work.count { it > 20_000 }}")
    }

    private fun capture(host: MainActivity, key: String, target: Screen, action: () -> Unit) {
        val mode = host.model.layoutMode.name.lowercase()
        action()
        SystemClock.sleep(120)
        photo(host,"$mode-$key-120ms")
        SystemClock.sleep(300)
        photo(host,"$mode-$key-420ms")
        SystemClock.sleep(1100)
        check(host.model.screen == target) { "$key ended at ${host.model.screen}" }
        photo(host,"$mode-$key-settled")
    }

    private fun photo(host: MainActivity, name: String) {
        val image = runner.uiAutomation.takeScreenshot()
        try {
            val folder = File(host.getExternalFilesDir(null),"motion-layout").apply { mkdirs() }
            File(folder,"$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        } finally { image.recycle() }
    }
}
