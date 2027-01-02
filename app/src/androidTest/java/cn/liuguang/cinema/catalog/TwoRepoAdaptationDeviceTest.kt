package cn.liuguang.cinema.catalog

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.RepoRefreshCoordinator
import cn.liuguang.cinema.RepoRefreshOutcome
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class TwoRepoAdaptationDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext

    private data class Observed<T>(
        val value: T?,
        val ok: Boolean,
        val kind: String = "",
        val detail: String = "",
        val payload: String? = null,
        val sawWindow: Boolean = false,
        val ms: Long = 0L
    )

    private class Env(val root: File, val local: Context, val store: Vault, val catalog: Catalog)

    private fun cleanText(raw: String?, limit: Int = 56): String =
        (raw.orEmpty().replace(Regex("https?://[^\\s\"']+"), "<url>")
            .replace(Regex("[\\r\\n\\t]+"), " ").trim()).take(limit)

    private fun log(line: String) = runner.sendStatus(0, Bundle().apply { putString("stream", "\n[TwoRepoQA] $line\n") })

    private fun makeEnv(original: Vault): Env {
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "qa-two-repo-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(root, "nb").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getExternalFilesDir(type: String?) = super.getExternalFilesDir(type)
        }
        val store = Vault(local)
        if (!original.array("accounts").let { it.length() == 0 } || original.string("accounts").isNotBlank()) {
            store.put("accounts", original.string("accounts"))
        }
        val defaults = original.string("account.defaults")
        if (defaults.isNotBlank()) store.put("account.defaults", defaults)
        store.replaceBili(BiliVaultRecord(original.string("bili.profile"), original.string("bili.session"), original.string("bili.sync")))
        val catalog = Catalog(local, store)
        return Env(root, local, store, catalog)
    }

    private suspend fun <T> observed(timeoutMs: Long, block: suspend () -> T): Observed<T> {
        val start = System.currentTimeMillis()
        val sawWindow = AtomicBoolean(false)
        return coroutineScope {
            val watch = launch(Dispatchers.IO) {
                while (isActive) {
                    if (DirectoryForeground.activeWindowCount() > 0 && !DirectoryForeground.isMainResumed()) {
                        sawWindow.set(true)
                        delay(2400)
                        if (DirectoryForeground.activeWindowCount() > 0 && !DirectoryForeground.isMainResumed()) {
                            runner.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            delay(450)
                        }
                    }
                    delay(160)
                }
            }
            try {
                val value = withTimeoutOrNull(timeoutMs) { block() }
                if (value == null) Observed(null, false, "timeout", if (sawWindow.get()) "窗口后超时" else "响应超时", sawWindow = sawWindow.get(), ms = System.currentTimeMillis() - start)
                else Observed(value, true, "ok", sawWindow = sawWindow.get(), ms = System.currentTimeMillis() - start)
            } catch (e: DirectoryHost.DirectoryDismissed) {
                Observed(null, false, "window-dismissed", "原生窗口已关闭", sawWindow = sawWindow.get(), ms = System.currentTimeMillis() - start)
            } catch (e: DirectoryHost.DirectoryLoginCommitted) {
                Observed(null, false, "login-committed", "原生授权已保存", sawWindow = sawWindow.get(), ms = System.currentTimeMillis() - start)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                Observed(null, false, "cancelled", "调用取消", sawWindow = sawWindow.get(), ms = System.currentTimeMillis() - start)
            } catch (e: Throwable) {
                val pair = when (e) {
                    is DirectoryGapProblem -> "gap" to e.gap.name
                    is DirectoryReadProblem -> "fault" to e.fault.name
                    is SitePlaybackInteractionException -> "playback-interaction" to
                        (runCatching { JSONObject(e.payload).optString("type") }.getOrDefault("action"))
                    is SiteCatalogInteractionException -> "catalog-interaction" to "ui"
                    is BiliVerificationNeeded -> "bili-verify" to "challenge"
                    is BiliPermissionProblem -> "bili-auth" to (if (e.expired) "expired" else "denied")
                    is UserProblem -> "user" to cleanText(e.message)
                    else -> "exception" to (e.javaClass.simpleName.take(32) + (if (e.message.isNullOrBlank()) "" else ": " + cleanText(e.message, 40)))
                }
                Observed(null, false, pair.first, pair.second, rawOrNull(e), sawWindow.get(), System.currentTimeMillis() - start)
            } finally {
                watch.cancel()
            }
        }
    }

    private fun rawOrNull(e: Throwable): String? = when (e) {
        is SitePlaybackInteractionException -> e.payload
        is SiteCatalogInteractionException -> e.payload
        else -> null
    }

    private fun writeReport(label: String, report: JSONObject) {
        val dir = app.getExternalFilesDir(null) ?: app.filesDir
        File(dir, "two-repo-qa-$label.json").writeText(report.toString(2), Charsets.UTF_8)
    }

    private fun snapshotScratchFiles(): Set<String> {
        val base = File(app.noBackupFilesDir, "spider-work")
        val out = Collections.synchronizedSet(HashSet<String>())
        fun walk(dir: File, depth: Int) {
            if (depth > 7 || !dir.isDirectory) return
            val kids = dir.listFiles() ?: return
            for (f in kids) {
                if (f.isDirectory) walk(f, depth + 1)
                else out.add(f.absolutePath.removePrefix(base.absolutePath + File.separator))
            }
        }
        walk(base, 1)
        return out
    }

    private fun cleanupScratchAddedAfter(before: Set<String>) {
        val base = File(app.noBackupFilesDir, "spider-work")
        if (!base.isDirectory) return
        val after = snapshotScratchFiles()
        for (rel in after - before) {
            val file = File(base, rel)
            val canonical = file.canonicalFile
            if (canonical.path.startsWith(base.canonicalFile.path + File.separator)) {
                file.setWritable(true, true)
                file.delete()
            }
        }
        // Remove empty leaf directories left behind by this run's scopes.
        fun prune(dir: File, depth: Int) {
            if (depth > 7 || !dir.isDirectory) return
            dir.listFiles()?.forEach { if (it.isDirectory) prune(it, depth + 1) }
            if (dir != base && (dir.list()?.isEmpty() == true)) dir.delete()
        }
        prune(base, 1)
    }

    @Test(timeout = 1_800_000) fun repoAdaptationRun() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        val key = args.getString("repoKey")
        val label = args.getString("repoLabel")
        org.junit.Assume.assumeTrue("repoKey/repoLabel required", !key.isNullOrBlank() && !label.isNullOrBlank())
        runRepo(requireNotNull(key), requireNotNull(label))
    }

    private suspend fun runRepo(key: String, label: String) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        assumeWindowPossible()
        val extInput = app.getExternalFilesDir(null)?.let { File(it, "two-repo-input.json") }?.takeIf { it.isFile }
        val inputFile = extInput ?: File(app.noBackupFilesDir, "two-repo-input.json")
        check(inputFile.isFile) { "Missing private input file" }
        val url = JSONObject(inputFile.readText(Charsets.UTF_8)).getString(key)

        val original = CinemaData.localVault(app)
        val originalReposBefore = original.string("repos")
        val originalAccountsBefore = original.string("accounts")
        val originalBiliBefore = original.string("bili.session")
        val beforeScratch = snapshotScratchFiles()
        val startedAt = System.currentTimeMillis()
        val report = JSONObject()
            .put("repoKey", key).put("label", label).put("startedAt", startedAt)
        val env = makeEnv(original)
        val catalog = env.catalog
        val store = env.store
        val allSites = mutableListOf<Site>()
        try {
            val availableLogins = mutableListOf<LoginSite>()
            for (account in Account.read(store)) {
                val login = LoginSite.of(account.type) ?: continue
                if (login !in availableLogins && account.secret.isNotBlank()) availableLogins.add(login)
            }
            if (store.string("bili.session").isNotBlank()) availableLogins.add(LoginSite.BILI)
            report.put("availableQaLogins", JSONArray(availableLogins.map { it.name }))
                .put("availableQaLoginCount", availableLogins.size)
            log("$label start; QA logins=${availableLogins.size}")

            val importRes = observed(120_000L) { catalog.import(url, null, label) }
            val imported = importRes.value
            report.put("import", JSONObject()
                .put("ok", importRes.ok)
                .put("kind", importRes.kind)
                .put("detail", importRes.detail)
                .put("ms", importRes.ms)
                .put("repoCount", imported?.entries?.size ?: 0)
                .put("failedBranches", imported?.failed ?: 0)
                .put("unreadBranches", imported?.unread?.size ?: 0))
            writeReport(key, report)
            if (imported == null || imported.entries.isEmpty()) {
                report.put("fatal", "仓库未导入到站点：${importRes.kind} ${importRes.detail}")
                writeReport(key, report)
                log("$label import failed kind=${importRes.kind} detail=${importRes.detail}")
                return
            }
            allSites += imported.entries.flatMap { it.sites }.distinctBy { it.hash }
            val importedLives = imported.entries.sumOf { it.lives.size }
            report.put("sitesTotal", allSites.size).put("livesTotal", importedLives)
            log("$label imported entries=${imported.entries.size} sites=${allSites.size} lives=$importedLives")

            // 1) Interactive config & built-in UI on settings candidates.
            val settingsCandidates = allSites.filter {
                it.settingsDirectory || it.protocol.interactive ||
                    Regex("设置|配置|菜单|网盘|中心|市场|Cloud|Drive", RegexOption.IGNORE_CASE).containsMatchIn(it.name)
            }.let { list ->
                (list.filter { it.settingsDirectory } + list.filter { !it.settingsDirectory }).distinctBy { it.hash }.take(8)
            }
            val uiRows = JSONArray()
            for (site in settingsCandidates) {
                val home = observed(15_000L) { catalog.query(site, CatalogRequest("home"), reload = true) }
                val cards = home.value?.films.orEmpty()
                val formCard = cards.firstOrNull { site.nativeForm(it) || it.isCatalogAction } ?: cards.firstOrNull()
                val row = JSONObject().put("site", site.name).put("settingsDirectory", site.settingsDirectory)
                    .put("homeOk", home.ok).put("homeFilms", cards.size).put("homeCats", home.value?.categories?.size ?: 0)
                if (home.ok && formCard != null) {
                    val detail = observed(22_000L) { withContext(DirectoryGesture.card()) { catalog.detail(site, formCard) } }
                    row.put("formOk", detail.ok).put("formKind", detail.kind).put("formDetail", detail.detail)
                        .put("nativeWindowSeen", detail.sawWindow).put("ms", detail.ms)
                    if (detail.ok) {
                        val epCount = detail.value?.lines?.sumOf { it.episodes.size } ?: 0
                        row.put("resultLines", detail.value?.lines?.size ?: 0).put("resultEpisodes", epCount)
                    } else {
                        val payload = detail.payload
                        if (payload != null && detail.kind in setOf("catalog-interaction", "playback-interaction")) {
                            val parsed = runCatching {
                                cn.liuguang.cinema.ui.SpiderActionParser.parse(payload, site.name)
                            }.getOrNull()
                            if (parsed != null) {
                                row.put("structuredType", parsed.type).put("hasQr", parsed.hasQr)
                                    .put("options", parsed.options.size).put("fields", parsed.fields.size)
                                // Submit the component's own current field values once for a non-destructive config round-trip.
                                if (!parsed.hasQr && (parsed.fields.isNotEmpty() || parsed.submitAction.isNotBlank())) {
                                    val command = cn.liuguang.cinema.ui.SpiderActionParser.submitPayload(
                                        parsed, parsed.fields.associate { it.id to it.value })
                                    if (command.isNotBlank()) {
                                        val sub = observed(18_000L) { catalog.spiderAction(site, command) }
                                        row.put("submitOk", sub.ok).put("submitKind", sub.kind)
                                            .put("submitDetail", sub.detail).put("submitMs", sub.ms)
                                    }
                                }
                            }
                        }
                    }
                }
                uiRows.put(row)
                log("$label ui ${site.name} home=${home.ok} form=${row.optString("formKind")} win=${row.optBoolean("nativeWindowSeen")}")
            }
            report.put("interactiveUi", uiRows)
            writeReport(key, report)

            // 2) Account credential reuse & cross-process projection.
            val reuseReport = JSONObject()
            val grantSiteRepo = imported.entries.firstOrNull { r -> r.sites.any { SiteAccounts.eligible(it) } }
                ?: imported.entries.first()
            val eligibleSites = grantSiteRepo.sites.filter { SiteAccounts.eligible(it) }
            val canonicalSource = grantSiteRepo.sites.firstOrNull()?.source ?: grantSiteRepo.origin
            val grantedDetails = JSONArray()
            for (login in availableLogins.take(4)) {
                val digests = mutableMapOf<String, String>()
                // Ensure components are staged/approved before pinning digests.
                for (s in eligibleSites.take(12)) {
                    runCatching { catalog.ensureLocal(s) }
                    catalog.siteGrant(s)?.let { digests[s.hash] = it }
                }
                val grantCount = runCatching {
                    catalog.grantRepositoryAccount(grantSiteRepo, login, true,
                        store.loginRevision(login), store.siteAccountRevision.value)
                }
                val statusSample = eligibleSites.firstOrNull { catalog.siteGrant(it) != null }?.let {
                    catalog.siteAccounts.status(it, login).name
                }
                grantedDetails.put(JSONObject().put("login", login.name)
                    .put("granted", grantCount.getOrDefault(0)).put("grantError", grantCount.exceptionOrNull()?.let { cleanText(it.message, 40) } ?: "")
                    .put("sampleStatus", statusSample ?: "none"))
            }
            reuseReport.put("grants", grantedDetails)
            // Verify projected files for a component with SHARED bindings.
            val probeSite = eligibleSites.firstOrNull { catalog.siteGrant(it) != null }
            if (probeSite != null) {
                val jar = requireNotNull(catalog.siteGrant(probeSite))
                val call = observed(25_000L) {
                    withContext(DirectoryGesture()) { catalog.spiderCall(probeSite, "home", "") }
                }
                val bindings = catalog.siteAccounts.bindings(probeSite, jar)
                val scope = DirectorySettings.scope(probeSite.componentId, jar, catalog.siteAccounts.scope(bindings))
                val workDir = File(File(app.noBackupFilesDir, "spider-work"), scope)
                val filesDir = File(workDir, "files")
                val credFiles = mutableListOf<String>()
                if (filesDir.isDirectory) {
                    fun findCred(d: File, depth: Int) {
                        if (depth > 4) return
                        d.listFiles()?.forEach { f ->
                            if (f.isDirectory) findCred(f, depth + 1)
                            else if (DirectoryNativeCredentials.isCredentialCacheCandidate(f.name)) credFiles.add(f.name)
                        }
                    }
                    findCred(filesDir, 1)
                }
                reuseReport.put("projectionProbe", JSONObject().put("site", probeSite.name)
                    .put("bindings", bindings.size).put("statuses", JSONArray(bindings.map { it.login.name }))
                    .put("homeCallOk", call.ok).put("homeCallKind", call.kind)
                    .put("projectedCredFileCount", credFiles.size)
                    .put("projectedFileKinds", JSONArray(credFiles.distinct().take(8).map { File(it).name })))
            }
            // Switch one site back to original repo implementation and verify bridge excludes it.
            val origTestSite = eligibleSites.firstOrNull { catalog.siteGrant(it) != null }
            if (origTestSite != null && availableLogins.isNotEmpty()) {
                val login = availableLogins.first()
                val jar = requireNotNull(catalog.siteGrant(origTestSite))
                val sharedBefore = catalog.siteAccounts.bindings(origTestSite, jar).any { it.login == login }
                catalog.useOriginalSiteImpl(origTestSite, login, true)
                val bindingsOriginal = catalog.siteAccounts.bindings(origTestSite, jar)
                val statusOriginal = catalog.siteAccounts.status(origTestSite, login).name
                catalog.useOriginalSiteImpl(origTestSite, login, false)
                reuseReport.put("originalImplSwitch", JSONObject().put("login", login.name)
                    .put("sharedBefore", sharedBefore).put("excludedWhenOriginal", bindingsOriginal.none { it.login == login })
                    .put("statusWhenOriginal", statusOriginal))
            }
            report.put("credentialReuse", reuseReport)
            writeReport(key, report)
            log("$label credential reuse recorded")

            // 3) Native search across all searchable sites, plus home coverage.
            val searchRows = JSONArray()
            val searchCandidates = Collections.synchronizedMap(HashMap<String, Film>())
            val searchOk = AtomicInteger(); val searchHits = AtomicInteger(); val searchEmpty = AtomicInteger(); val searchFail = AtomicInteger()
            val homeOk = AtomicInteger(); val homeFail = AtomicInteger()
            val kindCounts = Collections.synchronizedMap(mutableMapOf<String, Int>())
            val gate = Semaphore(5)
            val nonSearchSites = allSites.filter { !it.offersSearch }

            suspend fun checkSearch(site: Site) {
                gate.withPermit {
                    val res = observed(22_000L) { catalog.query(site, CatalogRequest("search", "庆余年", 1, emptyMap()), reload = true) }
                    val films = res.value?.films.orEmpty()
                    if (res.ok) {
                        searchOk.incrementAndGet()
                        if (films.isNotEmpty()) {
                            searchHits.incrementAndGet()
                            val chosen = films.firstOrNull { !it.isCatalogAction && it.hostToolSafe() } ?: films.first()
                            searchCandidates.putIfAbsent(site.hash, chosen)
                        } else searchEmpty.incrementAndGet()
                    } else {
                        searchFail.incrementAndGet()
                        val k = "${res.kind}:${cleanText(res.detail, 28)}"
                        synchronized(kindCounts) { kindCounts[k] = (kindCounts[k] ?: 0) + 1 }
                    }
                    synchronized(searchRows) {
                        searchRows.put(JSONObject().put("site", site.name).put("key", site.key).put("api", site.api)
                            .put("ok", res.ok).put("films", films.size).put("kind", res.kind).put("detail", res.detail).put("ms", res.ms))
                    }
                    val done = searchOk.get() + searchFail.get()
                    if (done % 10 == 0) log("$label search $done/${allSites.count { it.offersSearch }} hits=${searchHits.get()} empty=${searchEmpty.get()} fail=${searchFail.get()}")
                }
            }
            val searchable = allSites.filter { it.offersSearch }
            coroutineScope { searchable.map { launch(Dispatchers.IO) { checkSearch(it) } }.forEach { it.join() } }

            // Home coverage on all non-searchable sites and on sites where search failed/empty to find candidates.
            val homeRows = JSONArray()
            val homeGate = Semaphore(5)
            val homeTargets = allSites.filter { !it.settingsDirectory }
            coroutineScope {
                homeTargets.map { site ->
                    launch(Dispatchers.IO) {
                        homeGate.withPermit {
                            val res = observed(18_000L) { catalog.query(site, CatalogRequest("home"), reload = true) }
                            val films = res.value?.films.orEmpty()
                            if (res.ok) homeOk.incrementAndGet() else homeFail.incrementAndGet()
                            if (!searchCandidates.containsKey(site.hash)) {
                                val pick = films.firstOrNull { !it.isCatalogAction && it.hostToolSafe() && it.lines.isNotEmpty() }
                                    ?: films.firstOrNull { !it.isCatalogAction && it.hostToolSafe() }
                                if (pick != null) searchCandidates.putIfAbsent(site.hash, pick)
                            }
                            synchronized(homeRows) {
                                homeRows.put(JSONObject().put("site", site.name).put("key", site.key)
                                    .put("ok", res.ok).put("films", films.size).put("cats", res.value?.categories?.size ?: 0)
                                    .put("kind", res.kind).put("detail", res.detail).put("ms", res.ms))
                            }
                        }
                    }
                }.forEach { it.join() }
            }
            report.put("searchSummary", JSONObject().put("searchableSites", searchable.size)
                .put("nonSearchableSites", nonSearchSites.size)
                .put("ok", searchOk.get()).put("hits", searchHits.get()).put("empty", searchEmpty.get())
                .put("failed", searchFail.get()).put("failureKinds", JSONObject(kindCounts.mapValues { it.value as Any })))
                .put("homeSummary", JSONObject().put("attempted", homeTargets.size).put("ok", homeOk.get()).put("failed", homeFail.get()))
                .put("searchRows", searchRows).put("homeRows", homeRows)
            writeReport(key, report)
            log("$label search done hits=${searchHits.get()} ok=$searchOk fail=$searchFail; home ok=$homeOk/${homeTargets.size}")

            // 4) Detail, playback resolve, episode selection and line switch per site with a candidate.
            val playRows = JSONArray()
            val playKinds = Collections.synchronizedMap(mutableMapOf<String, Int>())
            val resolvedSites = AtomicInteger(); val epSelectOk = AtomicInteger(); val lineSwitchOk = AtomicInteger()
            val epAttempted = AtomicInteger(); val lineAttempted = AtomicInteger()
            val epOrder = AtomicInteger()
            val candidates = allSites.mapNotNull { s -> searchCandidates[s.hash]?.let { s to it } }
            val playGate = Semaphore(4)
            coroutineScope {
                candidates.map { (site, candidate) ->
                    launch(Dispatchers.IO) {
                        playGate.withPermit {
                            val row = JSONObject().put("site", site.name).put("key", site.key).put("api", site.api)
                            val detail = observed(18_000L) { catalog.detail(site, candidate, reload = true) }
                            row.put("detailOk", detail.ok).put("detailKind", detail.kind)
                            val film = if (detail.ok) detail.value else candidate
                            val lines = film?.lines.orEmpty()
                            row.put("lines", lines.size).put("episodes", lines.firstOrNull()?.episodes?.size ?: 0)
                            if (film != null && lines.isNotEmpty() && lines[0].episodes.isNotEmpty()) {
                                val firstEp = lines[0].episodes.first()
                                val req = Playback(film, 0, 0)
                                val resolved = observed(25_000L) { catalog.preparePlayback(req, recoverEmpty = false, gesture = true) }
                                val urlOk = resolved.ok && resolved.value != null && resolved.value.episode.url.isNotBlank()
                                row.put("playOk", resolved.ok).put("playKind", resolved.kind)
                                    .put("playDetail", resolved.detail).put("sawWindow", resolved.sawWindow)
                                    .put("playMs", resolved.ms).put("hasStream", resolved.value?.stream?.isNotBlank() == true)
                                    .put("playUrlWeb", urlOk && resolved.value?.episode?.url?.web() == true)
                                val bucket = if (resolved.ok) "ok" else "${resolved.kind}:${cleanText(resolved.detail, 24)}"
                                synchronized(playKinds) { playKinds[bucket] = (playKinds[bucket] ?: 0) + 1 }
                                if (resolved.ok) resolvedSites.incrementAndGet()

                                // Episode selection on a different episode.
                                val epCount = lines[0].episodes.size
                                val runExtra = resolved.ok || epOrder.getAndIncrement() < 24
                                if (epCount >= 2 && runExtra) {
                                    val targetIndex = if (epCount > 2) 2 else 1
                                    val epReq = req.selectEpisode(0, targetIndex, 0)
                                    val epRes = observed(22_000L) { catalog.preparePlayback(epReq, recoverEmpty = false, gesture = false) }
                                    val matchedIndex = epRes.value?.index == targetIndex
                                    synchronized(playRows) {
                                        row.put("epSelectAttempted", true).put("epSelectOk", epRes.ok && matchedIndex)
                                            .put("epSelectKind", epRes.kind).put("epSelectDetail", epRes.detail)
                                        if (epRes.ok && matchedIndex) epSelectOk.incrementAndGet()
                                    }
                                    epAttempted.incrementAndGet()
                                } else row.put("epSelectAttempted", false)

                                // Line switch on another line with same-episode or index-safe part.
                                if (lines.size >= 2 && lines[1].episodes.isNotEmpty() && runExtra) {
                                    val part = targetPart(lines[0].episodes.first().name, lines[1].episodes, 0)
                                    val lineReq = req.selectEpisode(1, part, 0)
                                    val lineRes = observed(22_000L) { catalog.preparePlayback(lineReq, recoverEmpty = false, gesture = false) }
                                    val keptLine = lineRes.value?.line == 1
                                    row.put("lineSwitchAttempted", true).put("lineSwitchOk", lineRes.ok && keptLine)
                                        .put("lineSwitchKind", lineRes.kind).put("lineSwitchDetail", lineRes.detail)
                                    lineAttempted.incrementAndGet()
                                    if (lineRes.ok && keptLine) lineSwitchOk.incrementAndGet()
                                } else row.put("lineSwitchAttempted", false)
                            } else {
                                row.put("playOk", false).put("playKind", if (detail.ok) "no-episodes" else detail.kind)
                            }
                            row.put("firstEpUrlPresent", lines.firstOrNull()?.episodes?.firstOrNull()?.url?.isNotBlank() == true)
                            row.remove("firstEpUrlPresent")
                            synchronized(playRows) { playRows.put(row) }
                        }
                    }
                }.forEach { it.join() }
            }
            report.put("playbackSummary", JSONObject()
                .put("sitesWithCandidate", candidates.size)
                .put("resolvedSites", resolvedSites).put("resultBuckets", JSONObject(playKinds.mapValues { it.value as Any }))
                .put("episodeSelectAttempted", epAttempted).put("episodeSelectOk", epSelectOk)
                .put("lineSwitchAttempted", lineAttempted).put("lineSwitchOk", lineSwitchOk))
                .put("playRows", playRows)
            writeReport(key, report)
            log("$label playback done candidates=${candidates.size} resolved=${resolvedSites.get()} epSelect=${epSelectOk.get()}/${epAttempted.get()} line=${lineSwitchOk.get()}/${lineAttempted.get()}")

            // 5) Repository-level pull refresh coordinator check (repo-only update + reentrancy guard).
            var refreshRunningFlag = false
            var refreshUpdates = 0
            val outcomes: Pair<RepoRefreshOutcome, RepoRefreshOutcome> = coroutineScope {
                val coordinator = RepoRefreshCoordinator(timeoutMs = 25_000L)
                val refreshGate = kotlinx.coroutines.CompletableDeferred<Unit>()
                val refreshStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
                val firstRun = async {
                    coordinator.refresh(
                        origin = grantSiteRepo.origin,
                        onRunning = { refreshRunningFlag = it },
                        onMessage = {},
                        updateRepo = { refreshUpdates++ },
                        reloadSite = { refreshStarted.complete(Unit); refreshGate.await() }
                    )
                }
                refreshStarted.await()
                val secondRun = coordinator.refresh(grantSiteRepo.origin, {}, {}, {}, {})
                refreshGate.complete(Unit)
                Pair(firstRun.await(), secondRun)
            }
            report.put("repoRefreshCoordinatorDevice", JSONObject()
                .put("first", outcomes.first.name).put("reentrant", outcomes.second.name)
                .put("repoUpdates", refreshUpdates).put("runningReset", !refreshRunningFlag))
            writeReport(key, report)
            log("$label finished repoRefresh first=${outcomes.first.name} reentrant=${outcomes.second.name}")
        } catch (e: Throwable) {
            report.put("fatalException", cleanText(e.javaClass.name + ": " + e.message, 160))
            writeReport(key, report)
            if (e is CancellationException) throw e else throw e
        } finally {
            // Prove original Vault was never touched by temporary imports, settings or credentials.
            val unchanged = original.string("repos") == originalReposBefore &&
                original.string("accounts") == originalAccountsBefore &&
                original.string("bili.session") == originalBiliBefore
            report.put("originalVaultUnchanged", unchanged)
            writeReport(key, report)
            log("$label originalVaultUnchanged=$unchanged cleanup start")
            for (s in allSites.distinctBy { it.componentId }) runCatching { catalog.revoke(s) }
            catalog.dispose()
            try { env.store.flush() } catch (_: Throwable) {}
            kotlinx.coroutines.delay(2200)
            cleanupScratchAddedAfter(beforeScratch)
            env.root.deleteRecursively()
            writeReport(key, report)
        }
    }

    private fun assumeWindowPossible() {
        if (!DirectoryForeground.available()) {
            for (cmd in listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard",
                "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/cn.liuguang.cinema.MainActivity")) {
                val fd = runner.uiAutomation.executeShellCommand(cmd)
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
            }
            runBlocking { withTimeoutOrNull(20_000L) { while (!DirectoryForeground.available()) delay(150) } }
        }
    }

    private fun Site.nativeFormProbeCandidate(): Boolean =
        protocol.interactive || settingsDirectory

    private fun Film.hostToolSafe(): Boolean = !isCatalogAction && !isCatalogFolder && localShelfTitle == null

    private fun targetPart(name: String, episodes: List<Episode>, fallback: Int): Int {
        val idx = episodes.indexOfFirst { episodeKey(it.name) == episodeKey(name) }
        return if (idx >= 0) idx else fallback.coerceAtMost(episodes.lastIndex)
    }
}
