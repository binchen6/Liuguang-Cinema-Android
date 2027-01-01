package cn.liuguang.cinema.catalog

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class NativeWindowPolicyDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext

    private fun stubBridge(onCookie: (String, Boolean, String) -> String) = object : IReadPublic.Stub() {
        override fun cookie(key: String?, write: Boolean, value: String?): String = onCookie(key.orEmpty(), write, value.orEmpty())
        override fun readSettings(): String = "{}"
        override fun readNativeCredentials(): String = "{}"
        override fun stageNativeCredentials(changes: String?): Boolean = true
        override fun initializing(active: Boolean) {}
        override fun stageSettings(changes: String?): Boolean = true
        override fun showWindow(ticket: String?): Boolean = false
        override fun windowState(ticket: String?, visible: Boolean) {}
        override fun cancelWindow(ticket: String?) {}
        override fun prepareClient(ticket: String?, provider: Int): Boolean = false
        override fun leaveClient(ticket: String?) {}
        override fun requestStoragePermission() {}
        override fun get(address: String?, headers: String?): ParcelFileDescriptor? = null
        override fun openLive(): ParcelFileDescriptor? = null
        override fun request(method: String?, address: String?, headers: String?, body: ByteArray?): ParcelFileDescriptor? = null
    }

    @Test fun credentialProjectionKeepsLocalWriteReadableOverBridge() {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val archiveKey = "ab".repeat(32)
        val scratch = File(File(app.noBackupFilesDir, "spider-work"), archiveKey)
        scratch.deleteRecursively()
        try {
            val ctx = DirectoryContext(app, false)
            ctx.setArchiveKey(archiveKey)
            val bridge = stubBridge { key, write, _ ->
                if (write) "-" else when (key) {
                    "uc_cookie" -> "bridge-shared-cookie"
                    "baidu_cookie" -> "bridge-baidu-cookie"
                    else -> "-"
                }
            }
            ctx.setCookieBridge(bridge)
            val prefs = ctx.getSharedPreferences("site.settings", Context.MODE_PRIVATE)
            assertEquals("bridge-shared-cookie", prefs.getString("uc_cookie", ""))
            assertEquals("bridge-baidu-cookie", prefs.getString("baidu_cookie", ""))
            prefs.edit().putString("uc_cookie", "local-native-scanned-cookie").apply()
            assertEquals("local-native-scanned-cookie", prefs.getString("uc_cookie", ""))
            assertEquals("local-native-scanned-cookie", prefs.all["uc_cookie"])
            assertTrue(prefs.contains("uc_cookie"))
            assertEquals("bridge-baidu-cookie", prefs.getString("baidu_cookie", ""))
            ctx.restoreNativeCredentials("""{"prefs":{"site.settings":{"baidu_cookie":"stale-local-baidu","quark_cookie":"restored-quark"}}}""")
            assertEquals("bridge-baidu-cookie", prefs.getString("baidu_cookie", ""))
            assertEquals("restored-quark", prefs.getString("quark_cookie", "missing-default"))
            assertEquals("missing-default", prefs.getString("uc_cookie_never", "missing-default"))
            ctx.cleanupScratch()
        } finally {
            check(scratch.parentFile?.canonicalFile == File(app.noBackupFilesDir, "spider-work").canonicalFile)
            scratch.deleteRecursively()
        }
    }

    @Test(timeout = 90_000) fun actionConfigWriteCommitsAndInvalidatesHomeCache() = runBlocking(Dispatchers.IO) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "qa-options-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(root, "nb").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        val store = Vault(local)
        val catalog = Catalog(local, store)
        val site = Site("options-qa", "opt", "选项夹具", 3, "csp_OptionsProbe", "https://test.invalid/opt.jar")
        catalog.entries.value = listOf(Repository(site.source, "QA", JSONObject(), listOf(site), emptyList()))
        try {
            store.put("local.directory.automatic", false)
            catalog.trust(site, catalog.review(site, controlledComponentArchive()))
            val initial = catalog.query(site, CatalogRequest("home")).films.single().id
            assertEquals("1-default-false-false", initial)
            val resp = withContext(DirectoryGesture.card()) { catalog.spiderAction(site, "save") }
            assertEquals("已处理", JSONObject(resp).getString("msg"))
            val afterSave = catalog.query(site, CatalogRequest("home")).films.single().id
            assertTrue("Saved options must invalidate cached home: $afterSave", afterSave.startsWith("7-偏好-true-"))
            val err = runCatching {
                withContext(DirectoryGesture.card()) { catalog.spiderAction(site, "fail") }
            }.exceptionOrNull()
            assertNotNull("Failed action must surface an error, never fake success", err)
        } finally {
            catalog.revoke(site)
            catalog.dispose()
            kotlinx.coroutines.delay(1200)
            root.deleteRecursively()
        }
    }

    @Test(timeout = 40_000) fun lazyPlayerMainPostOpensWindowOnceAndPersistsScannedCredential() = runBlocking(Dispatchers.IO) {
        fun stage(s: String) = android.util.Log.i("QaStage", s)
        stage("lazy begin")
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        for (cmd in listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard",
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")) {
            val fd = runner.uiAutomation.executeShellCommand(cmd)
            withContext(Dispatchers.IO) { android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() } }
        }
        withTimeout(25_000L) { while (!DirectoryForeground.available()) delay(100) }

        val scratchRoot = File(app.noBackupFilesDir, "spider-work")
        val preScratch = scratchRoot.list()?.toSet() ?: emptySet()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "qa-lazy-window-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(root, "nb").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        val store = Vault(local)
        val catalog = Catalog(local, store)
        val site = Site("lazy-window-qa", "lazy", "惰性窗口夹具", 3, "csp_LazyPlaybackProbe", "https://test.invalid/lazy.jar")
        catalog.entries.value = listOf(Repository(site.source, "QA", JSONObject(), listOf(site), emptyList()))
        var dialogButtonClicked = false
        try {
            store.put("local.directory.automatic", false)
            stage("review start")
            catalog.trust(site, catalog.review(site, controlledComponentArchive()))
            assertTrue(catalog.authorized(site))
            stage("trust done; slow-direct start")

            val slow = withContext(DirectoryGesture()) {
                catalog.spiderCall(site, "player", "slow-direct", JSONObject().put("flag", "普通线路"))
            }
            stage("slow-direct done: $slow")
            assertEquals("https://cdn.example.invalid/slow.m3u8", JSONObject(slow).getString("url"))

            val emptyGap = try {
                withContext(DirectoryGesture()) {
                    catalog.spiderCall(site, "player", "genuine-empty", JSONObject().put("flag", "普通线路"))
                }
                null
            } catch (e: DirectoryGapProblem) { e.gap }
            assertEquals(DirectoryGap.EMPTY_PLAYER, emptyGap)
            stage("genuine-empty done; main-qr start")

            val clicker = async(Dispatchers.IO) {
                withTimeout(30_000L) {
                    while (true) {
                        val rootNode = runner.uiAutomation.rootInActiveWindow
                        if (rootNode != null && rootNode.packageName == app.packageName) {
                            val target = rootNode.findAccessibilityNodeInfosByText("Lazy保存并关闭")
                                .firstOrNull { it.isVisibleToUser && it.isEnabled }
                            if (target != null) {
                                val ok = if (target.isClickable) target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    else target.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                                if (ok) { dialogButtonClicked = true; return@withTimeout }
                            }
                        }
                        delay(90)
                    }
                }
            }
            var loginCommitted = false
            try {
                withContext(DirectoryGesture()) {
                    catalog.spiderCall(site, "player", "main-qr", JSONObject().put("flag", "普通线路"))
                }
                throw AssertionError("Native dialog flow must not return a fake playable URL")
            } catch (e: DirectoryHost.DirectoryLoginCommitted) {
                loginCommitted = true
            } catch (_: DirectoryHost.DirectoryDismissed) {
                loginCommitted = false
            }
            stage("main-qr finished loginCommitted=$loginCommitted")
            clicker.await()
            assertTrue(dialogButtonClicked)
            runner.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            delay(500)
            val restoreFd = runner.uiAutomation.executeShellCommand("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")
            withContext(Dispatchers.IO) { android.os.ParcelFileDescriptor.AutoCloseInputStream(restoreFd).use { it.readBytes() } }
            withTimeout(15_000L) { while (!DirectoryForeground.available()) delay(100) }

            val retried = withContext(DirectoryGesture()) {
                catalog.spiderCall(site, "player", "after-login", JSONObject().put("flag", "普通线路"))
            }
            val doc = JSONObject(retried)
            runner.sendStatus(0, Bundle().apply { putString("stream",
                "\nQA lazy window loginCommitted=$loginCommitted runs=${doc.optInt("runs")} nullAct=${doc.optInt("nullActivity")} hasLocal=${doc.optBoolean("hasLocal")}\n") })
            assertEquals("main callback must run exactly once", 1, doc.getInt("runs"))
            assertEquals("getActivity() must be non-null on first main callback", 0, doc.getInt("nullActivity"))
            assertTrue(doc.getBoolean("hasLocal"))
            assertEquals("https://cdn.example.invalid/after-login.m3u8", doc.getString("url"))
            assertTrue(DirectoryNativeCredentials.read(store, site.source).contains("localSavedValue123"))
            assertFalse(CinemaData.localVault(app).string(DirectoryNativeCredentials.vaultKey(site.source))
                .contains("localSavedValue123"))
        } finally {
            runner.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            try { catalog.revoke(site) } catch (_: Throwable) {}
            catalog.dispose()
            delay(1800)
            root.deleteRecursively()
            val afterDirs = scratchRoot.list()?.toSet() ?: emptySet()
            for (created in afterDirs - preScratch) {
                val dir = File(scratchRoot, created)
                if (dir.parentFile?.canonicalFile == scratchRoot.canonicalFile) dir.deleteRecursively()
            }
        }
    }
}
