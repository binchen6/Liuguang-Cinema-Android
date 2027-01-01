package cn.liuguang.cinema.catalog

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

@RunWith(AndroidJUnit4::class)
class TwoRepoInteractiveUiDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext

    private fun log(s: String) = runner.sendStatus(0, Bundle().apply { putString("stream", "\n[RepoUI] $s\n") })

    private fun clean(s: String?, n: Int = 56) = (s.orEmpty().replace(Regex("https?://[^\\s\"']+"), "<url>")
        .replace(Regex("[\\r\\n\\t]+"), " ").trim()).take(n)

    private fun writeOut(key: String, obj: JSONObject) {
        val dir = app.getExternalFilesDir(null) ?: app.filesDir
        File(dir, "two-repo-ui-$key.json").writeText(obj.toString(2), Charsets.UTF_8)
    }

    @Test(timeout = 1_500_000) fun repoInteractiveUiRun() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        val key = args.getString("repoKey")
        val label = args.getString("repoLabel")
        org.junit.Assume.assumeTrue("repoKey/repoLabel required", !key.isNullOrBlank() && !label.isNullOrBlank())
        runUi(requireNotNull(key), requireNotNull(label))
    }

    private suspend fun runUi(key: String, label: String) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        for (cmd in listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard",
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")) {
            val fd = runner.uiAutomation.executeShellCommand(cmd)
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        }
        withTimeout(25_000L) { while (!DirectoryForeground.available()) delay(100) }

        val inputFile = File(app.noBackupFilesDir, "two-repo-input.json").takeIf { it.isFile }
            ?: File(app.getExternalFilesDir(null), "two-repo-input.json")
        val url = JSONObject(inputFile.readText(Charsets.UTF_8)).getString(key)

        val original = CinemaData.localVault(app)
        val origRepos = original.string("repos")
        val scratchBase = File(app.noBackupFilesDir, "spider-work")
        fun listFilesRel(): Set<String> {
            val out = HashSet<String>()
            fun walk(d: File, depth: Int) {
                if (depth > 7 || !d.isDirectory) return
                d.listFiles()?.forEach { f -> if (f.isDirectory) walk(f, depth + 1) else out.add(f.absolutePath) }
            }
            walk(scratchBase, 1)
            return out
        }
        val beforeFiles = listFilesRel()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "qa-two-ui-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(root, "nb").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        val store = Vault(local)
        store.put("accounts", original.string("accounts"))
        if (original.string("account.defaults").isNotBlank()) store.put("account.defaults", original.string("account.defaults"))
        store.replaceBili(BiliVaultRecord(original.string("bili.profile"), original.string("bili.session"), original.string("bili.sync")))
        val catalog = Catalog(local, store)
        val out = JSONObject().put("label", label)
        try {
            val imported = catalog.import(url)
            val sites = imported.entries.flatMap { it.sites }.distinctBy { it.hash }
            // Grant shared credentials so cloud settings forms can show signed-in account state.
            val logins = mutableListOf<LoginSite>()
            for (acc in Account.read(store)) {
                val l = LoginSite.of(acc.type) ?: continue
                if (l !in logins && acc.secret.isNotBlank()) logins.add(l)
            }
            if (store.string("bili.session").isNotBlank()) logins.add(LoginSite.BILI)
            val firstRepo = imported.entries.first { r -> r.sites.any { SiteAccounts.eligible(it) } }
            for (login in logins) {
                val digests = mutableMapOf<String, String>()
                for (s in firstRepo.sites.filter { SiteAccounts.eligible(it) }) {
                    if (catalog.ensureLocal(s)) catalog.siteGrant(s)?.let { digests[s.hash] = it }
                }
                runCatching { catalog.grantRepositoryAccount(firstRepo, login, true, store.loginRevision(login), store.siteAccountRevision.value) }
            }

            val hostToolSites = sites.filter { it.hostTool() != SiteTool.None }
            val namedCandidates = sites.filter {
                it.hostTool() == SiteTool.None && (it.settingsDirectory || it.protocol.interactive ||
                    Regex("设置|配置|菜单|网盘|云盘|中心|市场|登录|切源|片单|目录|文件夹", RegexOption.IGNORE_CASE).containsMatchIn(it.name))
            }
            val extraCandidates = sites.filter { it.hostTool() == SiteTool.None && it !in namedCandidates }
            val candidates = ((namedCandidates.sortedByDescending { it.settingsDirectory }) + extraCandidates)
                .distinctBy { it.hash }.take(12)
            out.put("hostToolEntries", hostToolSites.size).put("hostToolNames", JSONArray(hostToolSites.map { it.name }))

            val results = JSONArray()
            var nativeWinOpened = 0; var nativeDialogShown = 0; var structuredUi = 0; var configSubmits = 0; var submitOkCount = 0
            for (site in candidates) {
                val row = JSONObject().put("site", site.name).put("key", site.key).put("api", site.api)
                    .put("protocol", site.protocol.name).put("settingsDirectory", site.settingsDirectory)
                try {
                    val home = withTimeoutOrNull(18_000) { catalog.query(site, CatalogRequest("home"), reload = true) }
                    val cards = mutableListOf<Film>()
                    if (home != null) {
                        row.put("homeFilms", home.films.size).put("homeCats", home.categories.size)
                        cards += home.films
                        if (cards.count { site.nativeForm(it) || it.isCatalogAction } < 2 && home.categories.isNotEmpty()) {
                            for (cat in home.categories.take(5)) {
                                val catPage = try { withTimeoutOrNull(12_000) { catalog.query(site, CatalogRequest("category", cat.id, 1, emptyMap()), reload = true) } } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                                if (catPage != null && catPage.films.isNotEmpty()) cards += catPage.films
                                if (cards.count { it.isCatalogAction } >= 2) break
                            }
                        }
                    } else row.put("homeTimeout", true)

                    val formCards = (cards.filter { it.isCatalogAction } + cards.filter { site.nativeForm(it) && !it.isCatalogAction })
                        .distinctBy { it.id }.take(3)
                        .ifEmpty { if (site.settingsDirectory && site.hostTool() == SiteTool.None) cards.take(2) else emptyList() }
                    row.put("formCards", formCards.size)
                    val steps = JSONArray()
                    for (card in formCards) {
                        val step = JSONObject().put("cardKind", if (site.nativeForm(card)) "nativeForm" else if (card.isCatalogAction) "actionCard" else "other")
                        val winBefore = DirectoryForeground.windowsLaunchedTotal()
                        val dlgBefore = DirectoryForeground.dialogsShownTotal()
                        val maxDialog = AtomicInteger(0)
                        val nativeDialog = AtomicBoolean(false)
                        val sawWindow = AtomicBoolean(false)
                        val nativeClicked = AtomicBoolean(false)
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        val res: Any? = coroutineScope {
                            val job = launch {
                                var clicked = false
                                var backed = false
                                while (isActive) {
                                    val visible = DirectoryForeground.visibleDialogCount()
                                    if (visible > 0) { nativeDialog.set(true); maxDialog.set(maxOf(maxDialog.get(), visible)) }
                                    val winOpen = visible > 0 || DirectoryForeground.activeWindowCount() > 0
                                    if (DirectoryForeground.activeWindowCount() > 0) sawWindow.set(true)
                                    if (visible > 0 && !clicked && android.os.SystemClock.elapsedRealtime() - t0 > 1800) {
                                        clicked = true
                                        val rootNode = runner.uiAutomation.rootInActiveWindow
                                        val clickable = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
                                        fun collect(n: android.view.accessibility.AccessibilityNodeInfo?) {
                                            if (n == null || clickable.size >= 24) return
                                            if (n.isClickable && n.isVisibleToUser && n.isEnabled) clickable.add(n)
                                            for (i in 0 until n.childCount) collect(n.getChild(i))
                                        }
                                        collect(rootNode)
                                        val target = clickable.firstOrNull { node ->
                                            val label = node.text?.toString().orEmpty().trim()
                                            label !in setOf("取消", "关闭", "返回", "Cancel", "Close") && node.className?.toString()?.contains("Button") == true ||
                                                (label.isNotBlank() && label.length <= 12 && label !in setOf("取消", "关闭", "返回"))
                                        }
                                        if (target != null && target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                                            nativeClicked.set(true)
                                        }
                                    }
                                    if (winOpen && !backed && android.os.SystemClock.elapsedRealtime() - t0 > 6_500) {
                                        backed = true
                                        runner.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                    }
                                    delay(160)
                                }
                            }
                            try {
                                val value: Any? = try {
                                    withTimeoutOrNull(28_000L) {
                                        when {
                                            card.catalogAction != null && card.catalogAction?.payload?.isNotBlank() == true ->
                                                withContext(DirectoryGesture.card()) { catalog.spiderAction(site, card.catalogAction.payload) }
                                            card.isCatalogAction && card.id.trimStart().startsWith("{") ->
                                                withContext(DirectoryGesture.card()) { catalog.spiderAction(site, card.id) }
                                            else -> withContext(DirectoryGesture.card()) { catalog.detail(site, card) }
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    when (e) {
                                        is DirectoryHost.DirectoryDismissed -> "dismissed"
                                        is DirectoryHost.DirectoryLoginCommitted -> "login-committed"
                                        else -> { coroutineContext.ensureActive(); "cancelled" }
                                    }
                                } catch (e: SiteCatalogInteractionException) {
                                    Structured(e.payload)
                                } catch (e: SitePlaybackInteractionException) {
                                    Structured(e.payload)
                                } catch (e: Exception) {
                                    "err:${e.javaClass.simpleName}:${clean(e.message, 36)}"
                                }
                                job.cancel()
                                value
                            } finally { job.cancel() }
                        }
                        step.put("nativeWindowOpened", sawWindow.get())
                            .put("nativeDialogVisible", nativeDialog.get())
                            .put("nativeButtonClicked", nativeClicked.get())
                            .put("maxVisibleDialogs", maxDialog.get())

                        // Extract structured payload if present.
                        var payload: String? = null
                        var rawText: String? = null
                        when (res) {
                            is Film -> {
                                step.put("result", "film").put("lines", res.lines.size)
                                rawText = null
                            }
                            is String -> {
                                if (res.startsWith("{") || res.startsWith("[")) {
                                    rawText = res
                                    payload = res
                                } else step.put("result", res.take(40))
                            }
                            is Structured -> { payload = res.raw }
                        }
                        if (res !is Structured && payload == null && rawText != null && detailNonPlayable(rawText)) payload = rawText

                        if (payload != null) {
                            val parsed = runCatching { SpiderActionParser.parse(payload, site.name) }.getOrNull()
                            if (parsed != null) {
                                structuredUi++
                                step.put("uiType", parsed.type).put("hasQr", parsed.hasQr)
                                    .put("options", parsed.options.size).put("fields", parsed.fields.size)
                                    .put("hasSubmit", parsed.submitAction.isNotBlank())
                                // Non-destructive config submit with site's own current values or first option command.
                                var nextCommand = ""
                                if (!parsed.hasQr) {
                                    nextCommand = SpiderActionParser.submitPayload(parsed, parsed.fields.associate { it.id to it.value })
                                    if (nextCommand.isBlank() && parsed.options.isNotEmpty())
                                        nextCommand = parsed.options.first().action
                                }
                                if (nextCommand.isNotBlank()) {
                                    configSubmits++
                                    var subOk = false
                                    val subRes: String? = try {
                                        val r = withTimeoutOrNull(20_000L) { withContext(DirectoryGesture.card()) { catalog.spiderAction(site, nextCommand) } }
                                        if (r != null) subOk = true
                                        r
                                    } catch (e: CancellationException) {
                                        when (e) {
                                            is DirectoryHost.DirectoryDismissed -> "window-dismissed"
                                            is DirectoryHost.DirectoryLoginCommitted -> "login-committed"
                                            else -> { coroutineContext.ensureActive(); null }
                                        }
                                    } catch (e: SiteCatalogInteractionException) { e.payload }
                                      catch (e: Exception) { "ERR:${e.javaClass.simpleName}" }
                                    if (subOk && subRes != null) {
                                        submitOkCount++
                                        val subParsed = runCatching { SpiderActionParser.parse(subRes, site.name) }.getOrNull()
                                        step.put("submitOk", true)
                                            .put("submitResponseKind", if (subRes.startsWith("{")) subParsed?.type ?: "json" else "text")
                                            .put("submitNextHasQr", subParsed?.hasQr == true)
                                    } else step.put("submitOk", false).put("submitResponseKind", "timeout-or-dismissed")
                                }
                            }
                        }
                        step.put("windowsLaunched", DirectoryForeground.windowsLaunchedTotal() - winBefore)
                            .put("dialogsShown", DirectoryForeground.dialogsShownTotal() - dlgBefore)
                        steps.put(step)
                        runner.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        kotlinx.coroutines.delay(350)
                    }
                    row.put("steps", steps)
                } catch (e: CancellationException) {
                    if (!coroutineContext.isActive) throw e
                    row.put("error", "cancelled")
                } catch (e: Exception) {
                    row.put("error", clean(e.javaClass.simpleName + ":" + e.message, 60))
                }
                val stepArr = row.optJSONArray("steps") ?: JSONArray()
                for (i in 0 until stepArr.length()) {
                    val so = stepArr.optJSONObject(i) ?: continue
                    if (so.optLong("windowsLaunched") > 0) nativeWinOpened++
                    if (so.optLong("dialogsShown") > 0) nativeDialogShown++
                }
                results.put(row)
                log("$label ${row.getString("site")} cards=${row.optInt("formCards")} steps=${row.optJSONArray("steps")?.length() ?: 0} err=${row.optString("error")}")
                writeOut(key, out.put("sites", results).put("nativeWindowOpened", nativeWinOpened)
                    .put("nativeDialogShown", nativeDialogShown).put("structuredUi", structuredUi)
                    .put("configSubmits", configSubmits).put("submitOk", submitOkCount))
            }
            out.put("originalVaultUnchanged", original.string("repos") == origRepos)
            writeOut(key, out)
            log("$label UI summary nativeWin=$nativeWinOpened nativeDialog=$nativeDialogShown structured=$structuredUi submits=$submitOkCount/$configSubmits unchanged=${out.getBoolean("originalVaultUnchanged")}")
        } finally {
            try { catalog.dispose() } catch (_: Throwable) {}
            kotlinx.coroutines.delay(2000)
            // Clean only files added after start.
            val after = listFilesRel()
            val baseCanonical = scratchBase.canonicalFile.path + File.separator
            for (abs in after - beforeFiles) {
                val f = File(abs)
                if (f.canonicalPath.startsWith(baseCanonical)) { f.setWritable(true, true); f.delete() }
            }
            root.deleteRecursively()
        }
        assertEquals("Original Vault must stay unchanged", origRepos, original.string("repos"))
    }

    private class Structured(val raw: String)

    private fun detailNonPlayable(raw: String): Boolean {
        val doc = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        return doc.has("type") || doc.has("actionId") || doc.has("msg") || doc.has("action") || doc.has("options") || doc.has("fields")
    }
}
