package cn.liuguang.cinema.catalog

import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class RepoPullRefreshDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext

    private fun fixtureJar(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { target ->
            java.util.zip.ZipInputStream(controlledComponentArchive().inputStream()).use { source ->
                while (true) {
                    val entry = source.nextEntry ?: break
                    if (entry.name.matches(Regex("""classes[0-9]*\.dex"""))) {
                        target.putNextEntry(java.util.zip.ZipEntry(entry.name))
                        source.copyTo(target)
                        target.closeEntry()
                    }
                }
            }
        }
        return out.toByteArray()
    }

    @Test(timeout = 180_000) fun pullRefreshSyncsWholeRepositoryInParallelAndIsolatesCancellation() = runBlocking(Dispatchers.IO) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        for (cmd in listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard",
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")) {
            val fd = runner.uiAutomation.executeShellCommand(cmd)
            withContext(Dispatchers.IO) { android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() } }
        }
        withTimeout(25_000L) { while (!DirectoryForeground.available()) delay(100) }
        android.util.Log.i("QaStage", "pull test foreground ok")

        val catalog = CinemaData.catalog
        catalog.load()
        val store = CinemaData.localVault(app)
        val reposBefore = store.array("repos").toString()
        val reposRawBefore = store.string("repos")
        val entriesBefore = catalog.entries.value.toList()
        val activeBefore = store.string("active")
        val jarBytes = fixtureJar()
        val keys = listOf("alpha", "beta", "gamma", "delta", "epsilon")
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val blockLatch = CountDownLatch(1)
        val blockingMode = AtomicBoolean(false)
        val startedBlocks = AtomicInteger()

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    paths.add(path)
                    if (path == "/repo.json") {
                        val sites = JSONArray()
                        keys.forEachIndexed { idx, k ->
                            val apiName = if (idx == 0) "csp_SyncProbe" else "csp_SyncProbe${idx + 1}"
                            sites.put(JSONObject().put("key", k).put("name", "同步站$k").put("type", 3)
                                .put("api", apiName).put("ext", "${server.port}|$k"))
                        }
                        return MockResponse().setBody(JSONObject().put("sites", sites)
                            .put("spider", "http://127.0.0.1:${server.port}/spider.jar").toString())
                    }
                    if (path == "/spider.jar") return MockResponse().setBody(okio.Buffer().write(jarBytes))
                    if (path.startsWith("/hit/")) {
                        val now = inFlight.incrementAndGet()
                        maxInFlight.updateAndGet { maxOf(it, now) }
                        try {
                            if (blockingMode.get()) {
                                startedBlocks.incrementAndGet()
                                blockLatch.await(12, TimeUnit.SECONDS)
                            } else Thread.sleep(250)
                            return MockResponse().setBody("""{"list":[{"vod_id":"x","vod_name":"ok"}]}""")
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = "http://127.0.0.1:${server.port}/repo.json"
            val vmStore = ViewModelStore()
            var tempRepo: Repository? = null
            try {
                val imported = catalog.import(origin)
                assertTrue(imported.entries.isNotEmpty())
                val repo = imported.entries.first { it.origin == origin }
                tempRepo = repo
                val targetSite = repo.sites.first { it.key == keys.first() }
                catalog.ensureLocal(targetSite)
                val model = ViewModelProvider(vmStore,
                    ViewModelProvider.AndroidViewModelFactory.getInstance(app.applicationContext as android.app.Application))[CinemaModel::class.java]
                model.selected = targetSite
                val repoJsonCountBefore = paths.count { it == "/repo.json" }

                model.refreshCurrentRepository()
                withTimeoutOrNull(60_000L) { while (model.repoSync?.running != false || model.repoSync == null) delay(80) }
                    ?: error("run1 not finished: ${model.repoSync} paths=${paths.takeLast(15)}")
                val sync = requireNotNull(model.repoSync)
                assertEquals("All 5 repo sites must have status rows, got ${sync.rows}", keys.size, sync.rows.size)
                assertEquals("All sites home sync succeeded, rows=${sync.rows}", keys.size, sync.successCount)
                assertTrue("home requests must overlap, maxInFlight=${maxInFlight.get()}", maxInFlight.get() >= 2)
                assertTrue("repo config must be re-fetched", paths.count { it == "/repo.json" } > repoJsonCountBefore)
                for (k in keys) assertTrue("missing /hit/$k", paths.contains("/hit/$k"))
                val firstRunId = sync.runId

                blockingMode.set(true)
                android.util.Log.i("QaStage", "pull run1 ok rows=${sync.rows.size}")
                model.selected = catalog.find(targetSite.hash) ?: targetSite
                model.refreshCurrentRepository()
                withTimeoutOrNull(25_000L) { while (startedBlocks.get() < 2) delay(60) }
                    ?: error("run2 blocks not started: started=${startedBlocks.get()} sync=${model.repoSync} paths=${paths.takeLast(20)}")
                model.cancelRepoSync()
                withTimeoutOrNull(20_000L) { while (model.repoSync?.running != false) delay(80) }
                    ?: error("run2 not cancelled: ${model.repoSync}")
                val cancelled = requireNotNull(model.repoSync)
                assertTrue(cancelled.summary.contains("已取消"))
                assertTrue(cancelled.rows.none { it.stage == cn.liuguang.cinema.RepoSyncStage.Running || it.stage == cn.liuguang.cinema.RepoSyncStage.Queued })

                blockingMode.set(false)
                model.selected = catalog.find(targetSite.hash) ?: targetSite
                model.refreshCurrentRepository()
                withTimeoutOrNull(60_000L) { while (model.repoSync?.runId == cancelled.runId || model.repoSync?.running != false) delay(80) }
                    ?: error("run3 not finished: ${model.repoSync}")
                val third = requireNotNull(model.repoSync)
                assertTrue(third.runId > cancelled.runId)
                assertEquals(5, third.successCount)
                assertFalse(third.summary.contains("已取消"))
                runner.sendStatus(0, android.os.Bundle().apply { putString("stream",
                    "\n[RepoPullQA] parallel maxInFlight=${maxInFlight.get()} sync1=${sync.summary} sync2=${cancelled.summary} sync3=${third.summary}\n") })
                vmStore.clear()
            } finally {
                blockingMode.set(false)
                blockLatch.countDown()
                vmStore.clear()
                tempRepo?.let { runCatching { catalog.remove(it) } }
                store.put("repos", reposRawBefore)
                store.flush("repos")
                store.put("active", activeBefore)
                catalog.entries.value = entriesBefore
                kotlinx.coroutines.delay(500)
            }
        }
        val restored = store.array("repos")
        val beforeArr = JSONArray(reposBefore)
        assertEquals(beforeArr.length(), restored.length())
        val beforeMap = (0 until beforeArr.length()).associate { beforeArr.getJSONObject(it).optString("origin") to beforeArr.getJSONObject(it).optString("config") }
        val afterMap = (0 until restored.length()).associate { restored.getJSONObject(it).optString("origin") to restored.getJSONObject(it).optString("config") }
        assertEquals("Original repository definitions must be preserved", beforeMap, afterMap)
        assertEquals(activeBefore, store.string("active"))
    }
}
