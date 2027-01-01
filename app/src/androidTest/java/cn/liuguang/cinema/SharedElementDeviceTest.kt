package cn.liuguang.cinema

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.ServerSocket
import java.net.InetAddress
import androidx.activity.BackEventCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assume.assumeTrue
import org.junit.Test
import cn.liuguang.cinema.data.hostTool
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.data.LayoutMode

class SharedElementDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun recommendationLargeCoverSharedJourney() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("motionQA") == "1")
        val activity = launchActivity()
        val frames = ConcurrentLinkedQueue<FrameMetrics>()
        val thread = HandlerThread("qa-cover-motion").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, info, _ -> frames.add(FrameMetrics(info)) }
        val originalOrientation = activity.requestedOrientation
        val originalMode = activity.model.layoutMode
        val originalReduced = activity.model.reduced
        val originalSite = activity.model.selected
        runner.runOnMainSync {
            activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            activity.model.layoutMode = LayoutMode.Phone
            activity.model.reduced = false
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
            activity.model.go(Screen.Home)
        }
        val dir = File(activity.getExternalFilesDir(null), "cover-motion").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val screenHandler = Handler(thread.looper)
        val artServer = startArtServer(activity)
        try {
            SystemClock.sleep(1200)
            val site = activity.model.catalog.sites().firstOrNull {
                it.hostTool() == cn.liuguang.cinema.data.SiteTool.None && !it.requiresDirectory
            } ?: activity.model.catalog.sites().first()
            val scenes = listOf("coast", "grove", "lagoon", "metro", "orbit", "ridge", "coast", "grove")
            val films = scenes.mapIndexed { index, scene ->
                val art = artServer.second + scene + ".svg"
                cn.liuguang.cinema.data.Film("qa-motion-local","qa-motion-$index","Motion Fixture ${index + 1}",
                    picture = art,wide = art,remark = "4K",year = "2026",score = "9.${index}",
                    lines = listOf(cn.liuguang.cinema.data.Line("Fixture",listOf(cn.liuguang.cinema.data.Episode("E1","https://example.com/motion.mp4")))))
            }
            runner.runOnMainSync {
                activity.model.select(site)
                cancelListing(activity)
                activity.model.selected = site
                activity.model.page = PageState(
                    current = cn.liuguang.cinema.data.CatalogPage(films = films),
                    home = cn.liuguang.cinema.data.CatalogPage(films = films), loading = false)
            }
            SystemClock.sleep(1000)
            val source = findNode(activity) { it.config.getOrNull(SemanticsProperties.TestTag) == "vod-featured" }
                ?: error("No vod-featured with fixture films on screen=${activity.model.screen} stack=${activity.model.stack}")
            val b = source.boundsInWindow
            if (args.getString("externalRecording") == "1") {
                SystemClock.sleep(1200)
                touch(activity, b.left + b.width * .5f, b.top + b.height * .5f)
                SystemClock.sleep(2600)
                runner.runOnMainSync { activity.model.back() }
                SystemClock.sleep(2000)
                return
            }
            frames.clear()
            val release = touch(activity, b.left + b.width * .5f, b.top + b.height * .5f)
            val openTargets = longArrayOf(0, 60, 120, 200, 300, 450, 700)
            val openShots = mutableListOf<Pair<Long, Bitmap>>()
            val start = SystemClock.elapsedRealtime()
            openTargets.forEach { ms ->
                while (SystemClock.elapsedRealtime() - start < ms) SystemClock.sleep(1)
                if (args.getString("captureFrames") != "0") {
                    val elapsed = SystemClock.elapsedRealtime() - start
                    openShots.add(elapsed to capture(activity, screenHandler))
                }
            }
            openShots.forEachIndexed { index, (ms, bitmap) -> bitmap.writeTo(File(dir, "open-$index-$ms.webp")) }
            val detailDeadline = SystemClock.elapsedRealtime() + 5000
            while (activity.model.screen != Screen.Detail && SystemClock.elapsedRealtime() < detailDeadline) SystemClock.sleep(30)
            check(activity.model.screen == Screen.Detail) { "Large cover click did not reach detail" }
            val openedId = activity.model.detail?.film?.identity
            SystemClock.sleep(700)
            val openMetrics = frames.toList()

            frames.clear()
            runner.runOnMainSync { activity.model.back() }
            val returnTargets = longArrayOf(0, 60, 120, 200, 300, 450, 700)
            val backShots = mutableListOf<Pair<Long, Bitmap>>()
            val backStart = SystemClock.elapsedRealtime()
            returnTargets.forEach { ms ->
                while (SystemClock.elapsedRealtime() - backStart < ms) SystemClock.sleep(1)
                if (args.getString("captureFrames") != "0") {
                    val elapsed = SystemClock.elapsedRealtime() - backStart
                    backShots.add(elapsed to capture(activity, screenHandler))
                }
            }
            backShots.forEachIndexed { index, (ms, bitmap) -> bitmap.writeTo(File(dir, "back-$index-$ms.webp")) }
            val homeDeadline = SystemClock.elapsedRealtime() + 5000
            while (activity.model.screen == Screen.Detail && SystemClock.elapsedRealtime() < homeDeadline) SystemClock.sleep(30)
            check(activity.model.screen == Screen.Home)
            SystemClock.sleep(600)
            val backMetrics = frames.toList()
            runner.sendStatus(0, Bundle().apply { putString("stream",
                "\nQA cover film=$openedId dir=$dir\nQA openFrames=${summary(openMetrics)}\nQA backFrames=${summary(backMetrics)}\n") })
        } finally {
            artServer.first.close()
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

    private fun startArtServer(activity: MainActivity): Pair<ServerSocket, String> {
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}/"
        Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        var line: String? = reader.readLine()
                        var path = ""
                        while (!line.isNullOrEmpty()) {
                            if (line.startsWith("GET ")) path = line.substringAfter("GET ").substringBefore(" ").trimStart('/')
                            line = reader.readLine()
                        }
                        val bytes = runCatching { activity.assets.open("scenes/$path").use { it.readBytes() } }.getOrNull()
                        val out = socket.getOutputStream()
                        if (bytes != null) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: image/svg+xml\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(bytes)
                        } else out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                } catch (_: Exception) {
                    if (server.isClosed) break
                }
            }
        }.apply { isDaemon = true; start() }
        return server to base
    }

    private fun cancelListing(activity: MainActivity) {
        runCatching {
            val field = activity.model.javaClass.getDeclaredField("listing")
            field.isAccessible = true
            (field.get(activity.model) as? kotlinx.coroutines.Job)?.cancel()
        }
    }

    private fun summary(values: List<FrameMetrics>): String {
        val intervals = values.map { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
            .zipWithNext { a, b -> (b - a) / 1_000_000.0 }.filter { it in 1.0..250.0 }.sorted()
        val work = values.map { it.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0 }.sorted()
        fun List<Double>.pct(n: Int) = if (isEmpty()) 0.0 else this[(lastIndex * n) / 100]
        val late = values.count {
            val limit = it.getMetric(FrameMetrics.DEADLINE)
            limit > 0 && it.getMetric(FrameMetrics.TOTAL_DURATION) > limit
        }
        val long = intervals.count { it > 20.0 }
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
            "intervalP95=${"%.2f".format(intervals.pct(95))} intervalP99=${"%.2f".format(intervals.pct(99))} " +
            "intervalMax=${"%.2f".format(intervals.lastOrNull() ?: 0.0)} over20ms=$long " +
            "workP95=${"%.2f".format(work.pct(95))} workMax=${"%.2f".format(work.lastOrNull() ?: 0.0)} late=$late " +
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

    private fun findNode(host: MainActivity, predicate: (SemanticsNode) -> Boolean): SemanticsNode? {
        var found: SemanticsNode? = null
        runner.runOnMainSync {
            fun visit(node: SemanticsNode): Boolean {
                if (predicate(node)) { found = node; return true }
                return node.children.any(::visit)
            }
            fun rootView(v: View): ViewRootForTest? {
                if (v is ViewRootForTest) return v
                if (v is ViewGroup) for (i in 0 until v.childCount) rootView(v.getChildAt(i))?.let { return it }
                return null
            }
            rootView(host.window.decorView)?.semanticsOwner?.rootSemanticsNode?.let(::visit)
        }
        return found
    }

    private fun touch(host: MainActivity, x: Float, y: Float): Long {
        val origin = IntArray(2)
        runner.runOnMainSync { host.window.decorView.getLocationOnScreen(origin) }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int) = runner.runOnMainSync {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { host.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        SystemClock.sleep(42)
        val release = System.nanoTime()
        send(MotionEvent.ACTION_UP)
        return release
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

    @Test fun detailPredictiveBackCancelsAndCommitsOnTheSameFilm() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("motionQA") == "1")
        val app = runner.targetContext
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
        var films = activity.model.page.current.films
        val filmsDeadline = SystemClock.elapsedRealtime() + 15_000L
        while (films.isEmpty() && SystemClock.elapsedRealtime() < filmsDeadline) {
            SystemClock.sleep(200)
            films = activity.model.page.current.films
        }
        val film = films.first()
        repeat(2) { iteration ->
            runner.runOnMainSync { activity.model.open(film) }
            SystemClock.sleep(900)
            check(activity.model.screen == Screen.Detail && activity.model.detail?.film?.identity == film.identity)
            val dispatcher = activity.onBackPressedDispatcher
            fun event(fraction: Float) = BackEventCompat(fraction * 240f, 520f, fraction, BackEventCompat.EDGE_LEFT)
            runner.runOnMainSync { dispatcher.dispatchOnBackStarted(event(0f)) }
            for (n in 1..14) {
                SystemClock.sleep(12)
                runner.runOnMainSync { dispatcher.dispatchOnBackProgressed(event(n / 20f)) }
            }
            if (iteration == 0) {
                runner.runOnMainSync { dispatcher.dispatchOnBackCancelled() }
                SystemClock.sleep(700)
                check(activity.model.screen == Screen.Detail && activity.model.detail?.film?.identity == film.identity)
            } else {
                runner.runOnMainSync { dispatcher.onBackPressed() }
                SystemClock.sleep(900)
                check(activity.model.screen == Screen.Home)
            }
        }
    }
}
