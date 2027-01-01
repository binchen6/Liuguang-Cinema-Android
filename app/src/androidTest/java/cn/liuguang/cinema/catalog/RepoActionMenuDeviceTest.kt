package cn.liuguang.cinema.catalog

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.ui.SpiderActionParser
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class RepoActionMenuDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext

    private data class Reply(val value: String?, val ok: Boolean, val state: String = "")

    private suspend fun attempt(timeoutMs: Long, block: suspend () -> String): Reply = coroutineScope {
        val t0 = SystemClock.elapsedRealtime()
        val watch = launch(Dispatchers.IO) {
            var clicked = false
            var backed = false
            while (isActive) {
                val win = DirectoryForeground.activeWindowCount() > 0
                val dlg = DirectoryForeground.visibleDialogCount() > 0
                if (dlg && !clicked && SystemClock.elapsedRealtime() - t0 > 1600) {
                    clicked = true
                    val rootNode = runner.uiAutomation.rootInActiveWindow
                    val list = mutableListOf<AccessibilityNodeInfo>()
                    fun collect(n: AccessibilityNodeInfo?) {
                        if (n == null || list.size >= 20) return
                        if (n.isClickable && n.isVisibleToUser && n.isEnabled) list.add(n)
                        for (i in 0 until n.childCount) collect(n.getChild(i))
                    }
                    collect(rootNode)
                    val target = list.firstOrNull {
                        val s = it.text?.toString().orEmpty().trim()
                        s !in setOf("取消", "关闭", "返回") && s.length <= 12
                    }
                    target?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                if ((win || dlg) && !backed && SystemClock.elapsedRealtime() - t0 > 6500) {
                    backed = true
                    runner.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }
                delay(160)
            }
        }
        try {
            val v = withTimeoutOrNull(timeoutMs) { withContext(DirectoryGesture.card()) { block() } }
            if (v == null) Reply(null, false, "timeout") else Reply(v, true, "")
        } catch (_: DirectoryHost.DirectoryDismissed) {
            Reply(null, false, "dismissed")
        } catch (_: DirectoryHost.DirectoryLoginCommitted) {
            Reply("login-committed", true, "login-committed")
        } catch (e: SiteCatalogInteractionException) {
            Reply(e.payload, true, "interaction")
        } catch (e: SitePlaybackInteractionException) {
            Reply(e.payload, true, "interaction")
        } catch (e: CancellationException) {
            coroutineContext.ensureActive()
            Reply(null, false, "cancelled")
        } catch (e: Exception) {
            Reply(null, false, "err:" + e.javaClass.simpleName)
        } finally {
            watch.cancel()
        }
    }

    @Test(timeout = 1_800_000) fun repoActionRoundTrip() = runBlocking(Dispatchers.IO) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val key = InstrumentationRegistry.getArguments().getString("repoKey")
        org.junit.Assume.assumeTrue("repoKey required", !key.isNullOrBlank())
        val repoKey = requireNotNull(key)

        for (cmd in listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard",
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")) {
            val fd = runner.uiAutomation.executeShellCommand(cmd)
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        }
        withTimeout(25_000L) { while (!DirectoryForeground.available()) delay(100) }

        val inputFile = File(app.noBackupFilesDir, "two-repo-input.json").takeIf { it.isFile }
            ?: File(app.getExternalFilesDir(null), "two-repo-input.json")
        val url = JSONObject(inputFile.readText(Charsets.UTF_8)).getString(repoKey)

        val original = CinemaData.localVault(app)
        val origRepos = original.string("repos")
        val scratchBase = File(app.noBackupFilesDir, "spider-work")
        fun listFiles(): Set<String> {
            val out = HashSet<String>()
            fun walk(d: File, depth: Int) {
                if (depth > 7 || !d.isDirectory) return
                d.listFiles()?.forEach { f -> if (f.isDirectory) walk(f, depth + 1) else out.add(f.absolutePath) }
            }
            walk(scratchBase, 1)
            return out
        }
        val beforeFiles = listFiles()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "qa-action-menu-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(root, "nb").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        val store = Vault(local)
        store.put("accounts", original.string("accounts"))
        if (original.string("account.defaults").isNotBlank()) store.put("account.defaults", original.string("account.defaults"))
        store.replaceBili(BiliVaultRecord(original.string("bili.profile"), original.string("bili.session"), original.string("bili.sync")))
        val catalog = Catalog(local, store)
        val report = JSONObject().put("repoKey", repoKey)
        try {
            val imported = catalog.import(url)
            val sites = imported.entries.flatMap { it.sites }.distinctBy { it.hash }
            val settingsFirst = sites.sortedWith(compareByDescending<Site> { it.settingsDirectory }.thenBy { it.hostTool() != SiteTool.None })
            val targetSites = settingsFirst.filter { it.hostTool() == SiteTool.None }.take(10)

            val cards = mutableListOf<Pair<Site, Film>>()
            for (site in targetSites) {
                val home = try { withTimeoutOrNull(15_000) { catalog.query(site, CatalogRequest("home"), reload = true) } } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                if (home != null) {
                    cards += home.films.map { site to it }
                    for (cat in home.categories.take(6)) {
                        if (cards.count { it.first.hash == site.hash } >= 40) break
                        val cp = try { withTimeoutOrNull(12_000) { catalog.query(site, CatalogRequest("category", cat.id, 1, emptyMap()), reload = true) } }
                            catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                        if (cp != null) cards += cp.films.map { site to it }
                    }
                }
            }
            val prioritized = cards.sortedWith(
                compareByDescending<Pair<Site, Film>> { it.second.isCatalogAction }
                    .thenByDescending { card -> card.second.name.any { ch -> "设置配置菜单账号登录选项切换".contains(ch) } }
                    .thenByDescending { card -> card.first.nativeForm(card.second) }
            ).distinctBy { it.first.hash to it.second.id }.take(40)

            val results = JSONArray()
            var actionNonBlank = 0; var menusOrFormsFound = 0; var dispatches = 0; var dispatchOk = 0
            var nativeWindowSteps = 0; var nativeDialogSteps = 0

            for ((site, card) in prioritized) {
                val winBefore = DirectoryForeground.windowsLaunchedTotal()
                val dlgBefore = DirectoryForeground.dialogsShownTotal()
                val row = JSONObject().put("site", site.name).put("cardKind", if (card.isCatalogAction) "action" else "menu")
                val first = attempt(15_000) { catalog.spiderAction(site, card.catalogAction?.payload ?: card.id) }
                val winDelta = DirectoryForeground.windowsLaunchedTotal() - winBefore
                val dlgDelta = DirectoryForeground.dialogsShownTotal() - dlgBefore
                if (winDelta > 0) nativeWindowSteps++
                if (dlgDelta > 0) nativeDialogSteps++
                row.put("windowsLaunched", winDelta).put("dialogsShown", dlgDelta).put("actionOk", first.ok)
                if (!first.ok) row.put("state", first.state)

                val rawStr = first.value?.takeIf { first.ok && it.isNotBlank() && it != "login-committed" }
                if (rawStr != null) {
                    actionNonBlank++
                    val view = runCatching { SpiderActionParser.parse(rawStr, site.name) }.getOrNull()
                    if (view != null) {
                        row.put("uiType", view.type).put("options", view.options.size).put("fields", view.fields.size)
                            .put("hasSubmit", view.submitAction.isNotBlank() || view.actionId.isNotBlank()).put("hasQr", view.hasQr)
                        var follow: Reply? = null
                        var followType = ""
                        when {
                            view.options.isNotEmpty() -> {
                                menusOrFormsFound++; followType = "option"
                                follow = attempt(15_000) { catalog.spiderAction(site, view.options.first().action) }
                            }
                            view.fields.isNotEmpty() && (view.actionId.isNotBlank() || view.submitAction.isNotBlank()) && !view.hasQr -> {
                                menusOrFormsFound++; followType = "field-submit"
                                val cmd = SpiderActionParser.submitPayload(view, view.fields.associate { it.id to it.value })
                                follow = attempt(15_000) { catalog.spiderAction(site, cmd) }
                            }
                            (view.actionId.isNotBlank() || view.submitAction.isNotBlank()) && !view.hasQr -> {
                                menusOrFormsFound++; followType = "action-submit"
                                val cmd = SpiderActionParser.submitPayload(view, emptyMap())
                                if (cmd.isNotBlank()) follow = attempt(15_000) { catalog.spiderAction(site, cmd) }
                            }
                        }
                        if (followType.isNotEmpty()) {
                            val ok = follow?.ok == true && !follow?.value.isNullOrBlank()
                            if (followType != "option" || ok) { if (ok) dispatchOk++ } else if (ok) dispatchOk++
                            dispatches++
                            row.put("dispatchType", followType).put("dispatchOk", ok)
                                .put("followState", follow?.state ?: "no-command")
                                .put("followNonBlank", !follow?.value.isNullOrBlank())
                        }
                    }
                }
                results.put(row)
                writeOut(repoKey, report.put("rows", results).put("actionAttempts", results.length())
                    .put("actionNonBlank", actionNonBlank).put("menusOrFormsFound", menusOrFormsFound)
                    .put("dispatches", dispatches).put("dispatchOk", dispatchOk)
                    .put("nativeWindowSteps", nativeWindowSteps).put("nativeDialogSteps", nativeDialogSteps))
            }
            report.put("originalVaultUnchanged", original.string("repos") == origRepos)
            writeOut(repoKey, report)
            runner.sendStatus(0, Bundle().apply { putString("stream", "\n[ActionMenu] $repoKey attempts=${results.length()} nonBlank=$actionNonBlank menus/forms=$menusOrFormsFound dispatchOk=$dispatchOk/$dispatches winSteps=$nativeWindowSteps dlgSteps=$nativeDialogSteps unchanged=${report.getBoolean("originalVaultUnchanged")}\n") })
            assertTrue(original.string("repos") == origRepos)
        } finally {
            catalog.dispose()
            kotlinx.coroutines.delay(2000)
            val after = listFiles()
            val baseCanonical = scratchBase.canonicalFile.path + File.separator
            for (abs in after - beforeFiles) {
                val f = File(abs)
                if (f.canonicalPath.startsWith(baseCanonical)) { f.setWritable(true, true); f.delete() }
            }
            root.deleteRecursively()
        }
    }

    private fun writeOut(key: String, obj: JSONObject) {
        val dir = app.getExternalFilesDir(null) ?: app.filesDir
        File(dir, "repo-action-menu-$key.json").writeText(obj.toString(2), Charsets.UTF_8)
    }
}
