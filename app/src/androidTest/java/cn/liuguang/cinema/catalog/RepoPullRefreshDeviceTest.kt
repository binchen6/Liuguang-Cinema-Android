package cn.liuguang.cinema.catalog

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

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

    @Test(timeout = 180_000) fun pullRefreshUpdatesRepoOnlyAndGuardsReentryAndCancelReset() = runBlocking(Dispatchers.IO) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        for (cmd in listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard",
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")) {
            val fd = runner.uiAutomation.executeShellCommand(cmd)
            withContext(Dispatchers.IO) { android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() } }
        }
        withTimeout(25_000L) { while (!DirectoryForeground.available()) delay(100) }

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
        val repoRequests = AtomicInteger()
        val blockRepo = AtomicBoolean(false)
        val repoGate = AtomicReference(CountDownLatch(0))

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    paths.add(path)
                    if (path == "/repo.json") {
                        repoRequests.incrementAndGet()
                        if (blockRepo.get()) repoGate.get().await(15, TimeUnit.SECONDS)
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
                        Thread.sleep(150)
                        return MockResponse().setBody("""{"list":[{"vod_id":"x","vod_name":"ok"}]}""")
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

                // Run 1: pure repository update, reentrant pulls skipped, no sibling site fan-out.
                val repoCountBefore = repoRequests.get()
                blockRepo.set(true)
                repoGate.set(CountDownLatch(1))
                withContext(Dispatchers.Main.immediate) { model.refreshCurrentRepository() }
                withTimeoutOrNull(10_000L) { while (!model.repoRefreshing) delay(50) }
                    ?: error("repoRefreshing did not become true")
                repeat(3) {
                    withContext(Dispatchers.Main.immediate) { model.refreshCurrentRepository() }
                }
                delay(400)
                assertEquals("Reentrant pull must not start another catalog.refresh", repoCountBefore + 1, repoRequests.get())
                repoGate.get().countDown()
                blockRepo.set(false)
                withTimeoutOrNull(30_000L) { while (model.repoRefreshing) delay(60) }
                    ?: error("repoRefreshing stuck true after run 1")
                assertEquals(repoCountBefore + 1, repoRequests.get())
                for (sibling in keys.drop(1)) {
                    assertFalse("Pull refresh must not fan out to sibling site $sibling: ${paths.takeLast(30)}",
                        paths.contains("/hit/$sibling"))
                }

                // Run 2: removing/cancelling the refreshing repository resets the flag immediately.
                withContext(Dispatchers.Main.immediate) { model.selected = catalog.find(targetSite.hash) ?: targetSite }
                blockRepo.set(true)
                repoGate.set(CountDownLatch(1))
                withContext(Dispatchers.Main.immediate) { model.refreshCurrentRepository() }
                withTimeoutOrNull(10_000L) { while (!model.repoRefreshing) delay(50) }
                    ?: error("run 2 repoRefreshing did not become true")
                model.remove(repo)
                withTimeoutOrNull(10_000L) { while (model.repoRefreshing) delay(50) }
                    ?: error("repoRefreshing stuck true after cancel/remove")
                blockRepo.set(false)
                repoGate.get().countDown()
                tempRepo = null
                runner.sendStatus(0, android.os.Bundle().apply { putString("stream",
                    "\n[RepoPullQA] repoOnly repoRequests=${repoRequests.get()} reentrantSkipped=true cancelReset=true\n") })
            } finally {
                blockRepo.set(false)
                repoGate.get().countDown()
                vmStore.clear()
                tempRepo?.let { runCatching { catalog.remove(it) } }
                store.put("repos", reposRawBefore)
                store.flush("repos")
                store.put("active", activeBefore)
                catalog.entries.value = entriesBefore
                kotlinx.coroutines.delay(300)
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
