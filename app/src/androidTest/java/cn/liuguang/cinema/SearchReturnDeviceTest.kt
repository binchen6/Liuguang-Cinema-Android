package cn.liuguang.cinema

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.PixelCopy
import android.view.Window
import android.view.WindowManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assume.assumeTrue
import org.junit.Test
import cn.liuguang.cinema.data.LayoutMode
import cn.liuguang.cinema.data.hostTool
import cn.liuguang.cinema.catalog.requiresDirectory
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Detail -> "搜索相关片源" -> back must land on a drawn detail page without a blank frame. */
class SearchReturnDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun detailSearchReturnStaysDrawn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("motionQA") == "1")
        val activity = launchActivity()
        val frames = ConcurrentLinkedQueue<FrameMetrics>()
        val thread = HandlerThread("qa-search-return").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, info, _ -> frames.add(FrameMetrics(info)) }
        val originalOrientation = activity.requestedOrientation
        val originalMode = activity.model.layoutMode
        val originalReduced = activity.model.reduced
        runner.runOnMainSync {
            activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            activity.model.layoutMode = LayoutMode.Phone
            activity.model.reduced = false
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
            activity.model.go(Screen.Home)
        }
        val dir = File(activity.getExternalFilesDir(null), "search-return").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val screenHandler = Handler(thread.looper)
        val originalSite = activity.model.selected
        try {
            SystemClock.sleep(1500)
            if (activity.model.page.current.films.isEmpty()) {
                val site = activity.model.catalog.sites().firstOrNull {
                    it.hostTool() == cn.liuguang.cinema.data.SiteTool.None && !it.requiresDirectory
                } ?: activity.model.catalog.sites().firstOrNull()
                if (site != null) runner.runOnMainSync { activity.model.select(site) }
            }
            var films = activity.model.page.current.films
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            while (films.isEmpty() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(250)
                films = activity.model.page.current.films
            }
            check(films.isNotEmpty()) { "No film to open, screen=${activity.model.screen} site=${activity.model.selected?.name}" }
            val film = films.first()
            runner.runOnMainSync { activity.model.open(film) }
            val detailDeadline = SystemClock.elapsedRealtime() + 8000
            while (activity.model.screen != Screen.Detail && SystemClock.elapsedRealtime() < detailDeadline) SystemClock.sleep(30)
            check(activity.model.screen == Screen.Detail) { "Detail did not open" }
            SystemClock.sleep(2500)
            runner.runOnMainSync { activity.model.searchFor(film.name, "") }
            val searchDeadline = SystemClock.elapsedRealtime() + 8000
            while (activity.model.screen != Screen.Search && SystemClock.elapsedRealtime() < searchDeadline) SystemClock.sleep(30)
            check(activity.model.screen == Screen.Search) { "Search did not open" }
            val settle = SystemClock.elapsedRealtime() + 40_000L
            while (activity.model.search.loading && SystemClock.elapsedRealtime() < settle) SystemClock.sleep(250)
            SystemClock.sleep(2500)
            frames.clear()
            val shots = mutableListOf<Pair<Long, Bitmap>>()
            val start = SystemClock.elapsedRealtime()
            runner.runOnMainSync { activity.model.back() }
            listOf(0L, 1300L, 1500L, 1800L, 2400L).forEach { ms ->
                while (SystemClock.elapsedRealtime() - start < ms) SystemClock.sleep(1)
                shots.add(SystemClock.elapsedRealtime() - start to capture(activity, screenHandler))
            }
            shots.forEachIndexed { index, (ms, bitmap) -> bitmap.writeTo(File(dir, "back-$index-$ms.webp")) }
            val homeDeadline = SystemClock.elapsedRealtime() + 5000
            while (activity.model.screen == Screen.Search && SystemClock.elapsedRealtime() < homeDeadline) SystemClock.sleep(30)
            check(activity.model.screen == Screen.Detail) { "Back did not return to detail, screen=${activity.model.screen}" }
            SystemClock.sleep(600)
            val metrics = frames.toList()
            // Control: the same round trip from Home must not be slower.
            runner.runOnMainSync { activity.model.go(Screen.Home) }
            SystemClock.sleep(2500)
            runner.runOnMainSync { activity.model.searchFor(film.name, "") }
            SystemClock.sleep(3000)
            frames.clear()
            runner.runOnMainSync { activity.model.back() }
            SystemClock.sleep(2500)
            val controlMetrics = frames.toList()
            runner.sendStatus(0, Bundle().apply { putString("stream",
                "\nQA search return dir=$dir\nQA backFrames=${summary(metrics)}\n" +
                    "QA controlHomeBack=${summary(controlMetrics)}\n") })
        } finally {
            runner.runOnMainSync {
                activity.window.removeOnFrameMetricsAvailableListener(listener)
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity.requestedOrientation = originalOrientation
                activity.model.layoutMode = originalMode
                activity.model.reduced = originalReduced
                activity.model.go(Screen.Home)
                if (originalSite != null) activity.model.select(originalSite)
            }
            thread.quitSafely()
            thread.join(2000)
        }
    }

    private fun summary(values: List<FrameMetrics>): String {
        val intervals = values.map { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
            .zipWithNext { a, b -> (b - a) / 1_000_000.0 }.filter { it in 1.0..400.0 }.sorted()
        val work = values.map { it.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0 }.sorted()
        fun List<Double>.pct(n: Int) = if (isEmpty()) 0.0 else this[(lastIndex * n) / 100]
        val base = values.firstOrNull()?.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) ?: 0L
        val slow = values.distinctBy { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
            .map { (it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) - base) / 1_000_000.0 to
                it.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0 }
            .filter { it.second > 30.0 }.take(12)
            .joinToString(",") { "${"%.0f".format(it.first)}/${"%.0f".format(it.second)}" }
        val worst = values.distinctBy { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
            .maxByOrNull { it.getMetric(FrameMetrics.TOTAL_DURATION) }
        val breakdown = worst?.let {
            fun part(m: Int) = "%.0f".format(it.getMetric(m) / 1_000_000.0)
            "worst=[total=${part(FrameMetrics.TOTAL_DURATION)} input=${part(FrameMetrics.INPUT_HANDLING_DURATION)} " +
                "anim=${part(FrameMetrics.ANIMATION_DURATION)} layout=${part(FrameMetrics.LAYOUT_MEASURE_DURATION)} " +
                "draw=${part(FrameMetrics.DRAW_DURATION)} sync=${part(FrameMetrics.SYNC_DURATION)} " +
                "issue=${part(FrameMetrics.COMMAND_ISSUE_DURATION)}]"
        }.orEmpty()
        return "frames=${work.size} intervalP50=${"%.2f".format(intervals.pct(50))} " +
            "intervalP95=${"%.2f".format(intervals.pct(95))} intervalMax=${"%.2f".format(intervals.lastOrNull() ?: 0.0)} " +
            "workP95=${"%.2f".format(work.pct(95))} workMax=${"%.2f".format(work.lastOrNull() ?: 0.0)} " +
            "slow=[$slow] $breakdown"
    }

    private fun Bitmap.writeTo(file: File) {
        FileOutputStream(file).use { compress(Bitmap.CompressFormat.WEBP, 88, it) }
        recycle()
    }

    private fun capture(host: MainActivity, handler: Handler): Bitmap {
        val latch = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        val bitmap = Bitmap.createBitmap(host.window.decorView.width, host.window.decorView.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(host.window, bitmap, { copyResult -> result = copyResult; latch.countDown() }, handler)
        check(latch.await(500, TimeUnit.MILLISECONDS) && result == PixelCopy.SUCCESS) { "PixelCopy failed $result" }
        return bitmap
    }

    private fun launchActivity(): MainActivity {
        val app = runner.targetContext
        runCatching {
            runner.uiAutomation.executeShellCommand("am start -W -n ${app.packageName}/cn.liuguang.cinema.MainActivity").close()
        }
        var host: MainActivity? = null
        val deadline = SystemClock.elapsedRealtime() + 25_000L
        while (host == null && SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync {
                host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it.model.ready && it.hasWindowFocus() }
            }
            if (host == null) SystemClock.sleep(100)
        }
        return requireNotNull(host)
    }
}
