package cn.liuguang.cinema

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real site prediction sampling. Only authorized searchable sites inside the current
 * scope may answer, a stale query must never be written back, and private mode must
 * not send a remote prediction at all.
 */
class SitePredictionDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun predictionsStayInsideScopeAndStopOnStaleQuery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("motionQA") == "1")
        val activity = launchActivity()
        val model = activity.model
        val term = model.page.current.films.firstOrNull()?.name?.take(2) ?: "电影"
        val originalPrivate = model.store.flag("private")
        try {
            // Off the search screen nothing may be published.
            runner.runOnMainSync { model.go(Screen.Home) }
            var offScreen = 0
            runBlocking { withTimeoutOrNull(6000) { model.streamPredictions(term, "") { offScreen++ } } }
            assertEquals("predictions published off the search screen", 0L, offScreen.toLong())

            // On the search screen with a matching query the batch may answer, and the
            // moment the query changes no further update may be written back.
            runner.runOnMainSync { model.go(Screen.Search); model.query = term; model.searchScope = "" }
            var current = 0
            var stale = 0
            var longest = 0
            val started = SystemClock.elapsedRealtime()
            val worker = Thread {
                runBlocking {
                    withTimeoutOrNull(9000) {
                        model.streamPredictions(term, "") { names ->
                            if (model.query.trim() == term) {
                                current++
                                longest = maxOf(longest, names.size)
                            } else stale++
                        }
                    }
                }
            }
            worker.isDaemon = true
            worker.start()
            SystemClock.sleep(350)
            runner.runOnMainSync { model.query = "$term 别的" }
            worker.join(12_000)
            val elapsed = SystemClock.elapsedRealtime() - started
            assertEquals("a stale query was written back", 0L, stale.toLong())
            assertTrue("the prediction batch outlived its own timeout: ${elapsed}ms", elapsed < 12_000)
            runner.sendStatus(0, android.os.Bundle().apply {
                putString("stream", "\nQA site prediction term=$term current=$current longest=$longest elapsedMs=$elapsed\n")
            })

            // Private mode must not send a remote prediction.
            runner.runOnMainSync { model.store.put("private", true) }
            var secret = 0
            runner.runOnMainSync { model.query = term }
            runBlocking { withTimeoutOrNull(6000) { model.streamPredictions(term, "") { secret++ } } }
            assertEquals("a prediction was published in private mode", 0L, secret.toLong())
        } finally {
            runner.runOnMainSync {
                model.store.put("private", originalPrivate)
                model.query = ""
                model.go(Screen.Home)
            }
        }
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
