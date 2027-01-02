package cn.liuguang.cinema.catalog

import android.content.Context
import android.os.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.AuthorizationService
import cn.liuguang.cinema.platform.AuthorizationPhase
import cn.liuguang.cinema.platform.FocusIslandNotifier
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

internal class DirectoryBootstrapWatch {
    @Volatile var active = false
    fun interrupted(otherwise: DirectoryFault): DirectoryFault =
        if (active) DirectoryFault.INIT_INTERRUPTED else otherwise
}

internal class DirectoryPipeException(val fault: DirectoryFault, cause: Throwable? = null) :
    IOException(fault.text, cause), DirectorySessionFatal

internal class DirectoryReadProblem(val fault: DirectoryFault, detail: String? = null) :
    UserProblem(if (detail == null) fault.text else "${fault.text}（$detail）")

class DirectoryHost internal constructor(private val context: Context, private val store: Vault,
                    private val optionsChanged: (Site) -> Unit = {},
                    private val repoSitesFor: (Site) -> List<Site> = { listOf(it) },
                    private val repoAccountCleared: (LoginSite) -> Unit = {},
                    private val onStoragePermissionNeeded: (Site) -> Unit = {}) {
    private val folder = File(context.noBackupFilesDir, "directories").apply { mkdirs() }
    internal val accounts = SiteAccounts(store)
    private val sessions = DirectorySessions(context)
    private val scripts = Semaphore(6)
    private val verify = Semaphore(3)
    private fun grant(site: Site) = site.componentId
    private data class VerifiedStamp(val length: Long, val modified: Long, val hasNative: Boolean)
    private val preparations = Semaphore(6)
    private val checking = java.util.WeakHashMap<DirectoryRequest,MutableSet<File>>()
    private val approvedFiles = java.util.concurrent.ConcurrentHashMap<String,File>()
    private val verifiedFiles = java.util.concurrent.ConcurrentHashMap<String,VerifiedStamp>()
    private val verifiedScriptsLock = Any()
    private val verifiedScripts = object : LinkedHashMap<String,ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 24
    }
    private fun getVerifiedScript(key: String): ByteArray? = synchronized(verifiedScriptsLock) { verifiedScripts[key] }
    private fun putVerifiedScript(key: String, data: ByteArray) = synchronized(verifiedScriptsLock) { verifiedScripts[key] = data }
    private fun removeVerifiedScript(key: String) = synchronized(verifiedScriptsLock) { verifiedScripts.remove(key) }
    private fun approved(site: Site): File? {
        val hash = store.string(grant(site))
        if (!Regex("[0-9a-f]{64}").matches(hash)) return null
        return approvedFiles[hash] ?: File(folder,hash).takeIf { it.isFile }?.also { approvedFiles[hash] = it }
    }

    internal fun trustedDigest(site: Site): String? = approved(site)?.name
    fun isTrusted(site: Site) = trustedDigest(site) != null
    internal suspend fun stage(site: Site, bytes: ByteArray? = null, request: DirectoryRequest? = null): String = withContext(Dispatchers.IO) {
        preparations.withPermit {
            if (!site.requiresDirectory) throw UserProblem("此站点无需目录组件")
            val spec = if (site.script) null else DirectoryPackage.parse(site.jar)
            val data = if (spec == null) ScriptBundle.prepare(site,bytes) else bytes ?: run {
                if (!site.fromPeer && LocalRepositoryStorage.isManagedForSite(site, spec.address)) {
                    LocalRepositoryStorage.readBytes(spec.address, MAX_JAR)
                } else {
                    val allowPlain = !site.fromPeer
                    val url = spec.fetchAddress(allowPlain)
                    val headers = mapOf("User-Agent" to "okhttp/4.12.0")
                    try {
                        Net.read(url,headers,MAX_JAR,publicOnly=site.fromPeer,timeoutSeconds=60,allowAnyPort=true).bytes
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (!allowPlain && spec.address.startsWith("http://",true))
                            throw UserProblem("此来源未能通过 HTTPS 读取，请选择已核对的本地 JAR")
                        throw e
                    }
                }
            }
            ensureActive()
            val sha = spec?.verify(data) ?: data.sha256()
            ensureActive()
            val target = File(folder, sha)
            synchronized(folder) {
                if (request != null) {
                    if (request.closed) throw CancellationException("closed")
                    checking.getOrPut(request) { mutableSetOf() }.add(target)
                }
                val existingStamp = verifiedFiles[sha]
                val alreadyValid = target.isFile && target.length() == data.size.toLong() &&
                    (existingStamp != null && existingStamp.length == target.length() && existingStamp.modified == target.lastModified() ||
                        target.readBytes().sha256() == sha)
                if (!alreadyValid) {
                    val temp = File.createTempFile("check", ".partial", folder)
                    try {
                        temp.writeBytes(data)
                        check(temp.setReadOnly() && temp.renameTo(target))
                    } finally { temp.delete() }
                }
                val hasNative = if (spec != null) DirectoryLibraries.hasNativeEntries(target) else false
                verifiedFiles[sha] = VerifiedStamp(target.length(), target.lastModified(), hasNative)
                if (spec == null && data.size <= ScriptBundle.LIMIT) {
                    putVerifiedScript(sha, data)
                }
            }
            sha
        }
    }

    fun verifyStaged(site: Site,hash: String) {
        if (!hash.matches(Regex("[0-9a-f]{64}"))) throw UserProblem("组件校验值无效")
        val file = File(folder,hash)
        if (!file.isFile || file.length() !in 8L..MAX_JAR.toLong()) throw UserProblem("组件已变化，请重新获取")
        val stamp = verifiedFiles[hash]
        val script = site.scriptSource
        if (stamp != null && stamp.length == file.length() && stamp.modified == file.lastModified()) {
            if (script != null) {
                val cached = getVerifiedScript(hash)
                if (cached != null) {
                    ScriptBundle.restore(script, cached)
                    return
                }
            } else {
                val spec = DirectoryPackage.parse(site.jar)
                if (spec.digest.isEmpty() || spec.digest.length == 64 && spec.digest.equals(hash, true)) return
            }
        }
        val data=file.readBytes()
        if (data.sha256() != hash) throw UserProblem("组件已变化，请重新获取")
        if (script != null) {
            ScriptBundle.restore(script,data)
            if (data.size <= ScriptBundle.LIMIT) putVerifiedScript(hash, data)
        } else DirectoryPackage.parse(site.jar).verify(data)
        val hasNative = if (script == null) DirectoryLibraries.hasNativeEntries(file) else false
        verifiedFiles[hash] = VerifiedStamp(file.length(), file.lastModified(), hasNative)
    }
    fun trust(site: Site, hash: String) {
        require(site.requiresDirectory && hash.matches(Regex("[0-9a-f]{64}")) && File(folder, hash).isFile)
        synchronized(store) {
            if (store.string(grant(site)) != hash) {
                accounts.revoke(grant(site))
                if (site.script) store.put(DirectoryScriptState.key(grant(site)),DirectoryScriptState.fresh(hash))
                else store.put(DirectorySettings.key(grant(site)),null)
            }
            store.put(grant(site), hash)
        }
        approvedFiles[hash] = File(folder,hash)
    }
    fun revoke(site: Site) {
        synchronized(store) {
            accounts.revoke(grant(site))
            store.put(grant(site), null)
            store.put(if (site.script) DirectoryScriptState.key(grant(site)) else DirectorySettings.key(grant(site)),null)
        }
    }
    internal fun prune(remaining: List<Site>, closed: DirectoryRequest? = null) = synchronized(folder) {
        accounts.prune(remaining)
        if (closed != null) checking.remove(closed)
        val keep = remaining.asSequence().filter { it.requiresDirectory }.distinctBy(::grant).mapNotNull(::approved).toMutableSet()
        approvedFiles.entries.removeAll { it.value !in keep }
        val keepNames = keep.mapTo(HashSet()) { it.name }
        verifiedFiles.keys.retainAll(keepNames)
        synchronized(verifiedScriptsLock) { verifiedScripts.keys.retainAll(keepNames) }
        checking.values.forEach(keep::addAll)
        folder.listFiles()?.filter { it.isFile && it !in keep && it.name.length == 64 }?.forEach { it.delete() }
    }

    fun clearSessions(reason: String = "explicit") = sessions.clear(reason)
    fun warmNative() = sessions.warmNative()

    suspend fun read(site: Site, request: CatalogRequest, linked: Boolean = false): String {
        val query = JSONObject().put("op",request.op).put("value",request.value).put("page",request.page)
            .put("filters",JSONObject(request.filters))
        return invoke(site, query, linked)
    }

    /** Player, live, proxy and action operations share the same verified isolated process. */
    suspend fun call(site: Site, operation: String, value: String = "", extra: JSONObject = JSONObject(),
                     linked: Boolean = false, payload: ((ByteArray) -> Unit)? = null): String {
        val query = JSONObject().put("op",operation).put("value",value).put("page",1)
            .put("filters",JSONObject())
        // Parameters can evolve with the component. They must never replace
        // the host-selected operation, gesture, or session boundaries.
        for (key in extra.keys()) {
            if (!key.startsWith('_') && key !in setOf("op","value","session")) query.put(key, extra.opt(key))
        }
        check((query.optString("op") == "proxy") == (payload != null))
        return invoke(site, query, linked,payload)
    }

    // The native Binder pipe polls a file descriptor. A player or an action is
    // commonly requested on Main, which must stay free for service and UI callbacks.
    private suspend fun invoke(site: Site, query: JSONObject, linked: Boolean, payload: ((ByteArray) -> Unit)? = null): String =
        withContext(Dispatchers.IO) { invokeOnWorker(site, query, linked,payload) }

    private suspend fun invokeOnWorker(site: Site, query: JSONObject, linked: Boolean, payload: ((ByteArray) -> Unit)?): String {
        val stamp = sessions.revision
        val accessStamp = store.siteAccountRevision.value
        val operation = query.optString("op")
        val intentWindow = currentCoroutineContext()[DirectoryGesture]
        val gesture = intentWindow != null
        val once = DirectorySubmission.once(operation,gesture)
        val file = approved(site) ?: throw UserProblem("此目录组件尚未授权")
        val script = site.scriptSource
        if (script != null) return scripts.withPermit {
            val data = checked(file,site)
            val bundle = ScriptBundle.restore(script,data)
            if (stamp != sessions.revision) throw UserProblem("片源或授权已变化，请重新选择")
            val value = query.optString("value")
            val privateMode = store.flag("private")
            fun current() = stamp == sessions.revision && privateMode == store.flag("private") &&
                accessStamp == store.siteAccountRevision.value
            val state = DirectoryScriptState(store,grant(site),file.name,site.hash,privateMode || linked || site.fromPeer,
                once,::current)
            val page = query.optInt("page",1)
            val intent = currentCoroutineContext()[ScriptIntent]?.takeIf {
                it.matches(site,accessStamp,operation,value,page,gesture,linked || intentWindow?.local == false,privateMode)
            }
            val bindings = if (intent == null) emptyList() else accounts.bindings(site,file.name)
            val mapped = if (bindings.isEmpty()) null else SiteCookieCall(accounts,store,bindings,
                interactive=false,player=false,episode=value,searchPage=if (intent is ScriptSearch) page else 0)
            val access = if (intent == null || mapped == null) null else {
                val search = intent is ScriptSearch && accounts.allowsPublicSearch(site)
                ScriptAccess(intent,bindings.mapTo(mutableSetOf()) { it.login },search,current={
                    current() && bindings.all { accounts.live(it) == SiteAccess.LINKED } &&
                        (!search || accounts.allowsPublicSearch(site))
                },secrets=store::linkSensitiveValues) { login,address ->
                    mapped.exchangeSelected("GET",address,null,bindings.single { it.login == login },"")
                }
            }
            withTimeoutOrNull(21_000) {
                val result = try {
                    if (operation in setOf("home","category","search","detail")) {
                        val request = CatalogRequest(operation,value,page,
                            query.optJSONObject("filters")?.let { obj ->
                                obj.keys().asSequence().associateWith { obj.optString(it) }
                            } ?: emptyMap())
                        ScriptSandbox.query(context,site,bundle,request,state,access)
                    } else {
                        ScriptSandbox.call(context,site,bundle,operation,value,query.optString("flag"),
                            query,state,access,payload)
                    }
                } catch (error: UserProblem) {
                    currentCoroutineContext().ensureActive()
                    access?.checkActive()
                    mapped?.checkChallenge()
                    throw error
                }
                currentCoroutineContext().ensureActive()
                access?.checkActive()
                mapped?.checkChallenge(result)
                result
            }
                ?: throw UserProblem("目录响应超时，请重试或更换站点")
        }
        val scope = if (linked) "peer" else if (site.fromPeer) "synced" else "local"
        query.put("key",site.key).put("api",site.api)
            .put("site",site.hash).put("ext",site.ext?.toString().orEmpty()).put("jar", file.name)
        // A local import can activate a directory. That is not consent to copy every
        // account into its preferences or plaintext files. Use the site's own challenge.
        query.remove("_creds")
        checkedJar(file, site)
        // Local non-peer sources use the crash-isolated native helper process with normal
        // network and persistent per-JAR private storage. Peer/linked sources stay isolated.
        val native = !linked && !site.fromPeer
        // The native directory lives in a separate process. Only the host's
        // current preference may select a public fallback, never site JSON.
        val dns = if (native) Net.lookup.provider else "system"
        query.put("_directoryDns",dns)
        val foreground = native && intentWindow?.local == true && DirectoryForeground.available()
        val interactive = foreground &&
            (operation == "action" || operation == "detail" && (site.settingsDirectory || intentWindow?.form == true) ||
                operation == "player" && site.needsWindow("player", query.optString("flag")))
        val lazyWindow = foreground && !interactive && operation == "player"
        val windowed = interactive || lazyWindow
        // Never accept a capability from component data.
        query.remove("_window")
        query.remove("_windowLazy")
        query.remove("_cookieMap")
        val privateMode = store.flag("private")
        val bindings = if (native && !privateMode) accounts.bindings(site,file.name) else emptyList()
        val accountScope = accounts.scope(bindings)
        val accessRevision = bindings.firstOrNull()?.accessRevision
        // Refresh executable singletons after human verification, without
        // changing the stable settings namespace for the approved account.
        val proof = bindings.firstOrNull { it.login == LoginSite.BILI }?.proof
        fun currentProof() = proof == null || proof == store.biliDirectory.proofRevision()
        // Never derive these from a component's own query JSON. Private
        // sessions get a temporary scratch root and no persistent settings.
        query.remove("_storage")
        query.remove("_writeOptions")
        val canEdit = gesture && (operation == "action" || intentWindow?.local == true && operation in setOf("detail","player"))
        val interactiveWrite = canEdit || windowed
        val allowMemoInvalidate = operation !in setOf("home", "category", "search")
        val captureNativeCreds = native && !privateMode
        val snapshotFiles = captureNativeCreds && (interactiveWrite || windowed || site.settingsDirectory || operation in setOf("action", "player"))
        query.put("_singleAttempt",once)
        query.put("_allFiles", native && !privateMode && cn.liuguang.cinema.platform.SystemIntegration.hasAllFilesAccess(context))
        if (snapshotFiles) query.put("_snapshotFiles", true) else query.remove("_snapshotFiles")
        val settings = if (!native || privateMode) null else
            DirectorySettings(store,grant(site),file.name,accountScope,canEdit) {
                sessions.revision == stamp && accessStamp == store.siteAccountRevision.value && currentProof()
            }.also {
                query.put("_storage",it.scope)
                if (it.writable) query.put("_writeOptions",true)
                if (captureNativeCreds) query.put("_captureNativeCreds",true)
            }
        fun checkAccount() {
            if (!currentProof() || privateMode != store.flag("private") || accessStamp != store.siteAccountRevision.value ||
                accessRevision != null && accessRevision != store.siteAccountRevision.value)
                throw UserProblem("账号或授权已变化，请重新选择")
        }
        if (bindings.isNotEmpty()) query.put("_cookieMap",true)
        // Drive token refreshes must not fragment sessions: per-request bridges rebind
        // on every call, while accountScope/accessRevision/proof still isolate accounts.
        val key = "${if (native) "native.$dns" else scope}.${grant(site)}.${file.name}" + when {
            privateMode -> ".private"
            accessRevision != null -> ".$accountScope.$accessRevision.${proof ?: 0L}"
            else -> ""
        }
        val optionGroup = settings?.let { "${grant(site)}:${file.name}" }
        var retried = false
        var detailRetried = false
        while (true) {
            var attemptToken: String? = null
            var committedInCall = false
            var clearedInCall = false
            var windowOffered = false
            try {
                val result = sessions.use(key,stamp,privateMode,native = native,interactive = windowed,
                    api = site.api,optionGroup = optionGroup) { remote,token ->
                    attemptToken = token
                    checkAccount()
                    val window = if (windowed) java.util.UUID.randomUUID().toString() else ""
                    if (windowed) {
                        query.put("_window",window)
                        if (lazyWindow) query.put("_windowLazy",true)
                    }
                    val input = query.put("session",token).put("jar",file.name).toString()
                    if (input.toByteArray().size > 192 * 1024) throw UserProblem("站点初始化参数过大")
                    currentCoroutineContext().ensureActive()
                    withTimeoutOrNull(if (windowed) 185_000L else 65_000L) {
                        val onRepoClear: (LoginSite) -> Unit = { provider ->
                            clearedInCall = true
                            synchronized(store) {
                                accounts.detachRepository(site.source, repoSitesFor(site), provider, store.siteAccountRevision.value)
                                DirectoryNativeCredentials.clearProvider(store, site.source, provider)
                            }
                            repoAccountCleared(provider)
                        }
                        val blockedProviders = accounts.blockedNativeProviders(site.source, repoSitesFor(site))
                        val mapped = if (bindings.isEmpty()) null else SiteCookieCall(accounts,store,bindings,
                            windowed,query.optString("op") == "player",query.optString("value"),
                            currentCoroutineContext()[SiteMediaCapture],
                            if (operation == "search") query.optInt("page") else 0,
                            onRepoClear = onRepoClear)
                        exchange(remote,token,file,input,window,site.name,site.source,mapped, if (windowed)
                            cn.liuguang.cinema.ui.SpiderActionParser.detectLoginSite(query.optString("flag")) else null,payload,
                            if (native && payload != null) currentCoroutineContext()[ProxyStream] else null,settings,
                            once, interactiveWrite = interactiveWrite, allowMemoInvalidate = allowMemoInvalidate,
                            blockedNativeProviders = blockedProviders,
                            onWindow = { windowOffered = true },
                            onStorageNeeded = {
                                if (native && !privateMode && !cn.liuguang.cinema.platform.SystemIntegration.hasAllFilesAccess(context)) {
                                    onStoragePermissionNeeded(site)
                                }
                            }) {
                            committedInCall = true
                            // Preserve the writer's native playback proxy and interactive multi-step QR session.
                            // Readers initialized before a settings action must reread even in another account scope.
                            if (optionGroup != null) sessions.optionsChanged(optionGroup,token.takeIf { operation == "player" || windowed })
                            optionsChanged(site)
                        }
                    } ?: throw DirectorySessionCallTimeoutException()
                }
                if (!clearedInCall && !committedInCall) checkAccount()
                val op = query.optString("op")
                val effectiveResult = result
                if (windowed && effectiveResult == DirectoryDetailResult.CLOSED && op in setOf("detail","action","player")) {
                    if (committedInCall && op == "player") throw DirectoryLoginCommitted()
                    throw DirectoryDismissed()
                }
                val retryableDetail = op == "detail" && !once && !canEdit && !interactive && !site.settingsDirectory
                if (op == "detail") {
                    if (effectiveResult == DirectoryDetailResult.EMPTY) {
                        if (native && site.recommendationShelf) return ""
                        if (retryableDetail && !detailRetried) {
                            detailRetried = true
                            delay(150)
                            continue
                        }
                        throw UserProblem("站点没有返回作品详情，请重试或更换来源")
                    }
                }
                if (effectiveResult.startsWith("!directory/")) {
                    val guarded = !native || interactive || site.needsWindow(op,query.optString("flag"))
                    DirectoryGap.identify(op,effectiveResult,guarded)?.let { gap ->
                        if (op == "player" && committedInCall &&
                            gap in setOf(DirectoryGap.EMPTY_PLAYER, DirectoryGap.GUARDED_PLAYER))
                            throw DirectoryLoginCommitted()
                        throw DirectoryGapProblem(gap)
                    }
                    val body = effectiveResult.substringAfter('/')
                    val code = body.substringBefore('/')
                    val detail = body.substringAfter('/', "").takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,48}")) }
                    val fault = DirectoryFault.entries.firstOrNull { value -> value.name == code } ?: DirectoryFault.QUERY
                    if (retryableDetail && !detailRetried &&
                        fault in setOf(DirectoryFault.NETWORK, DirectoryFault.TRANSPORT, DirectoryFault.QUERY)) {
                        detailRetried = true
                        if (fault == DirectoryFault.TRANSPORT) sessions.invalidate(key, attemptToken)
                        delay(150)
                        continue
                    }
                    if (native && !privateMode && fault in setOf(DirectoryFault.STORAGE, DirectoryFault.PERMISSION) &&
                        !cn.liuguang.cinema.platform.SystemIntegration.hasAllFilesAccess(context)) {
                        onStoragePermissionNeeded(site)
                    }
                    throw DirectoryReadProblem(fault,detail)
                }
                return effectiveResult
            } catch (e: CancellationException) {
                if (e is DirectoryDismissed || e is DirectoryLoginCommitted) throw e
                if (!currentCoroutineContext().isActive) throw e
                if (e is TimeoutCancellationException) throw UserProblem("目录响应超时，请重试或更换站点")
                throw DirectoryReadProblem(DirectoryFault.TRANSPORT)
            } catch (e: DirectoryPipeException) {
                if (currentCoroutineContext()[ProxyStream]?.attached == true)
                    throw UserProblem("直播流已中断，请重试")
                if (!retried && !once && !canEdit && !windowOffered && !committedInCall &&
                    e.fault != DirectoryFault.INIT_INTERRUPTED) {
                    retried = true
                    sessions.invalidate(key,attemptToken)
                    continue
                }
                throw DirectoryReadProblem(e.fault,diagnostic(e))
            } catch (e: RemoteException) {
                if (currentCoroutineContext()[ProxyStream]?.attached == true)
                    throw UserProblem("直播流已中断，请重试")
                if (!retried && !once && !canEdit && !windowOffered && !committedInCall) {
                    retried = true
                    sessions.invalidate(key,attemptToken)
                    continue
                }
                throw DirectoryReadProblem(DirectoryFault.PROCESS,diagnostic(e))
            }
        }
    }

    private fun diagnostic(error: Throwable): String {
        val cause = generateSequence(error) { it.cause }.take(5).lastOrNull() ?: error
        val name = cause.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,48}")) }
        return when {
            error is DirectoryPipeException && error.fault == DirectoryFault.PIPE_EMPTY -> "空管道 EOF"
            name != null -> name
            else -> "连接关闭"
        }
    }

    private suspend fun checkedJar(file: File, site: Site): VerifiedStamp {
        if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
        if (!file.isFile || file.length() !in 8L..MAX_JAR.toLong()) {
            approvedFiles.remove(file.name)
            verifiedFiles.remove(file.name)
            if (store.string(grant(site)) == file.name) revoke(site)
            throw UserProblem("目录组件已改变，请重新核对")
        }
        val cached = verifiedFiles[file.name]
        if (cached != null && cached.length == file.length() && cached.modified == file.lastModified()) {
            return cached
        }
        return verify.withPermit {
            val again = verifiedFiles[file.name]
            if (again != null && again.length == file.length() && again.modified == file.lastModified()) {
                return@withPermit again
            }
            val data = if (file.length() in 8L..MAX_JAR.toLong() && file.isFile) file.readBytes() else null
            if (data == null || data.sha256() != file.name) {
                approvedFiles.remove(file.name)
                verifiedFiles.remove(file.name)
                if (store.string(grant(site)) == file.name) revoke(site)
                throw UserProblem("目录组件已改变，请重新核对")
            }
            if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
            VerifiedStamp(file.length(), file.lastModified(), DirectoryLibraries.hasNativeEntries(file)).also {
                verifiedFiles[file.name] = it
            }
        }
    }

    private suspend fun checked(file: File, site: Site): ByteArray {
        if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
        val cached = getVerifiedScript(file.name)
        val stamp = verifiedFiles[file.name]
        if (cached != null && stamp != null && file.isFile &&
            stamp.length == file.length() && stamp.modified == file.lastModified()) {
            return cached
        }
        return verify.withPermit {
            val data = if (file.length() in 8L..MAX_JAR.toLong() && file.isFile) file.readBytes() else null
            if (data == null || data.sha256() != file.name) {
                approvedFiles.remove(file.name)
                verifiedFiles.remove(file.name)
                removeVerifiedScript(file.name)
                if (store.string(grant(site)) == file.name) revoke(site)
                throw UserProblem("目录组件已改变，请重新核对")
            }
            if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
            verifiedFiles[file.name] = VerifiedStamp(file.length(), file.lastModified(), false)
            if (data.size <= ScriptBundle.LIMIT) putVerifiedScript(file.name, data)
            data
        }
    }

    internal class DirectoryDismissed : CancellationException("已关闭站点窗口")
    internal class DirectoryLoginCommitted : CancellationException("站点授权已保存")

    private suspend fun exchange(remote: IDirectory, session: String, file: File, query: String, window: String, caption: String, siteSource: String, mapped: SiteCookieCall?, provider: LoginSite?,payload: ((ByteArray) -> Unit)?, relay: ProxyStream?, settings: DirectorySettings?, action: Boolean,
                                 interactiveWrite: Boolean = false,
                                 allowMemoInvalidate: Boolean = true,
                                 blockedNativeProviders: Set<LoginSite> = emptySet(),
                                 onWindow: () -> Unit = {},
                                 onStorageNeeded: () -> Unit = {},
                                 committed: () -> Unit): String {
        val job = SupervisorJob(currentCoroutineContext()[Job])
        val scope = CoroutineScope(Dispatchers.IO + job)
        val count = AtomicInteger(0)
        val offered = java.util.concurrent.atomic.AtomicBoolean()
        val dismissed = java.util.concurrent.atomic.AtomicBoolean()
        val pendingSettings = java.util.concurrent.atomic.AtomicReference<String?>()
        val pendingNativeCreds = java.util.concurrent.atomic.AtomicReference<String?>()
        val exchangeAccessStamp = store.siteAccountRevision.value
        fun nativeChangesForSave(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return if (interactiveWrite || offered.get()) raw
                else DirectoryNativeCredentials.filterCredentialsOnly(raw)
        }
        fun persistNativeCredsBlocking(): Boolean {
            if (settings == null || siteSource.isBlank() || store.flag("private")) {
                DirectoryNativeCredentials.debugLog("persist skipped private=${store.flag("private")} hasSettings=${settings != null}")
                return false
            }
            val raw = pendingNativeCreds.get()
            val changes = nativeChangesForSave(raw) ?: return false
            val saved = try {
                DirectoryNativeCredentials.save(store, siteSource, changes)
            } catch (e: Exception) {
                DirectoryNativeCredentials.debugLog("native creds save error ex=${e.javaClass.simpleName}")
                false
            }
            try {
                kotlinx.coroutines.runBlocking {
                    withTimeoutOrNull(5_000L) { store.flush(DirectoryNativeCredentials.vaultKey(siteSource)) }
                }
            } catch (e: Exception) {
                DirectoryNativeCredentials.debugLog("native creds flush error ex=${e.javaClass.simpleName}")
            }
            if (saved) DirectoryNativeCredentials.debugLog("persisted staged native creds chars=${changes.length}")
            return saved
        }
        suspend fun persistNativeCredsSuspend(markCommitted: Boolean = false): Boolean {
            if (settings == null || siteSource.isBlank() || store.flag("private")) {
                DirectoryNativeCredentials.debugLog("persist skipped private=${store.flag("private")} hasSettings=${settings != null}")
                return false
            }
            val raw = pendingNativeCreds.get()
            val changes = nativeChangesForSave(raw) ?: return false
            val saved = try {
                DirectoryNativeCredentials.save(store, siteSource, changes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DirectoryNativeCredentials.debugLog("native creds save error ex=${e.javaClass.simpleName}")
                false
            }
            try {
                withContext(NonCancellable) {
                    withTimeoutOrNull(5_000L) { store.flush(DirectoryNativeCredentials.vaultKey(siteSource)) }
                }
            } catch (e: Exception) {
                DirectoryNativeCredentials.debugLog("native creds flush error ex=${e.javaClass.simpleName}")
            }
            if (saved) {
                DirectoryNativeCredentials.debugLog("persisted native creds chars=${changes.length} interactive=${interactiveWrite || offered.get()}")
                if (markCommitted && (interactiveWrite || offered.get()) && (allowMemoInvalidate || offered.get())) committed()
            }
            return saved
        }
        val bootstrap = DirectoryBootstrapWatch()
        val requestId = window.ifEmpty { java.util.UUID.randomUUID().toString() }
        val startAt = android.os.SystemClock.elapsedRealtime()
        val maxInitDeadline = startAt + 60_000L
        val deadline = java.util.concurrent.atomic.AtomicLong(startAt +
            if (window.isNotEmpty()) 185_000L else 25_000L)
        var completed = false
        // Ownership lives in the host process. Neither account material nor a
        // free-form notification message crosses the directory Binder interface.
        val reminder = java.util.concurrent.atomic.AtomicReference<AuthorizationService.Watch?>()
        var handedTo: LoginSite? = null
        val dialogVisible = java.util.concurrent.atomic.AtomicBoolean()
        fun clearReminder() {
            reminder.getAndSet(null)?.close()
            handedTo = null
        }
        try {
            val bridge = object : IReadPublic.Stub() {
                private val reads = AtomicInteger()
                override fun initializing(active: Boolean) {
                    if (job.isActive) {
                        bootstrap.active = active
                        if (window.isEmpty()) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (active) {
                                deadline.updateAndGet { prev -> minOf(maxInitDeadline, maxOf(prev, now + 45_000L)) }
                            } else {
                                deadline.updateAndGet { prev -> minOf(maxInitDeadline + 4_000L, maxOf(prev, now + 18_000L)) }
                            }
                        }
                    }
                }
                override fun readSettings(): String {
                    if (!job.isActive || settings == null || dismissed.get()) return "{}"
                    return settings.read()
                }
                override fun stageSettings(changes: String): Boolean =
                    settings?.writable == true && job.isActive && !dismissed.get() &&
                        changes.length <= DirectoryOptions.LIMIT && pendingSettings.compareAndSet(null,changes)
                override fun readNativeCredentials(): String {
                    if (!job.isActive || settings == null || dismissed.get()) return "{}"
                    val raw = DirectoryNativeCredentials.read(store, siteSource)
                    return DirectoryNativeCredentials.filterOutProviders(raw, blockedNativeProviders)
                }
                override fun stageNativeCredentials(changes: String): Boolean {
                    if (settings == null || siteSource.isBlank() || store.flag("private") ||
                        changes.length > DirectoryNativeCredentials.MAX_TOTAL ||
                        store.siteAccountRevision.value != exchangeAccessStamp)
                        return false
                    pendingNativeCreds.updateAndGet { prev ->
                        if (prev == null) changes else DirectoryNativeCredentials.mergeDeltas(prev, changes)
                    }
                    // Persist immediately: background QR pollers often finish after playerContent/action returns.
                    persistNativeCredsBlocking()
                    return true
                }
                override fun cookie(key: String, write: Boolean, value: String): String {
                    if (!job.isActive || mapped == null || key.length > 48 || value.length > 8192 ||
                        reads.incrementAndGet() > 2048) return ""
                    return mapped.access(key,write,value)
                }
                override fun openLive(): ParcelFileDescriptor? {
                    if (!job.isActive || relay == null || relay.attached) return null
                    return mediaPipe(relay,remote,requestId)
                }
                override fun showWindow(ticket: String): Boolean {
                    if (window.isEmpty() || ticket != window || !job.isActive || dismissed.get()) return false
                    val launched = DirectoryForeground.show(ticket,caption,provider,!store.flag("private")) {
                        job.isActive && !dismissed.get()
                    }
                    if (launched) { offered.set(true); onWindow() }
                    return launched
                }
                override fun windowState(ticket: String, visible: Boolean) {
                    if (window.isNotEmpty() && window == ticket && offered.get() && job.isActive) {
                        DirectoryForeground.windowDialogState(ticket, visible)
                        val previous = dialogVisible.getAndSet(visible)
                        if (visible && !previous) reminder.get()?.update(AuthorizationPhase.SITE_CHANGED)
                        deadline.set(android.os.SystemClock.elapsedRealtime() + if (visible) 180_000L else 21_000L)
                    }
                }
                override fun prepareClient(ticket: String,provider: Int): Boolean {
                    val site = LoginSite.entries.getOrNull(provider) ?: return false
                    if (window.isEmpty() || window != ticket || !offered.get() || !job.isActive ||
                        !dialogVisible.get() || dismissed.get() || store.flag("private")) return false
                    // Called by a worker, not the UI, while the site is still visible.
                    return runBlocking {
                        withTimeoutOrNull(2300) {
                            withContext(Dispatchers.Main.immediate) {
                                if (!job.isActive || dismissed.get() || reminder.get() != null) return@withContext false
                                val watch = AuthorizationService.Watch(context,site,nativeWindow=true)
                                reminder.set(watch)
                                handedTo = site
                                watch.begin(AuthorizationPhase.SITE)
                            }
                        } == true
                    }
                }
                override fun leaveClient(ticket: String) {
                    if (window.isNotEmpty() && window == ticket && offered.get()) {
                        val prior = reminder.get() ?: return
                        scope.launch(Dispatchers.Main.immediate) {
                            if (reminder.get() === prior) clearReminder()
                        }
                    }
                }
                override fun requestStoragePermission() {
                    if (job.isActive) onStorageNeeded()
                }
                override fun cancelWindow(ticket: String) {
                    if (window.isNotEmpty() && ticket == window) dismissed.set(true)
                }
                override fun get(address: String, headers: String): ParcelFileDescriptor? {
                    return bridgeRequest("GET", address, headers, null)
                }
                override fun request(method: String, address: String, headers: String, body: ByteArray?): ParcelFileDescriptor? {
                    return bridgeRequest(method, address, headers, body)
                }
                private fun bridgeRequest(method: String, address: String, headers: String, body: ByteArray?): ParcelFileDescriptor? {
                    val verb = method.uppercase()
                    if (!job.isActive || verb !in setOf("GET", "POST", "PUT", "HEAD", "PATCH", "DELETE") || !address.web() ||
                        address.length > 8192 || address.hasSiteMarker() || headers.length > 8192 || body != null && body.size > 2 * 1024 * 1024 ||
                        count.incrementAndGet() > 48) return null
                    val pipe = ParcelFileDescriptor.createReliablePipe()
                    scope.launch(start=CoroutineStart.UNDISPATCHED) {
                        try {
                            yield()
                            val obj = runCatching { JSONObject(headers) }.getOrNull()
                            val safe = DirectoryWire.safeHeaders(obj, 8192)
                            require(safe.none { !it.key.equals("Cookie",true) && it.value.hasSiteMarker() })
                            val marker = safe.entries.singleOrNull { it.key.equals("Cookie",true) }?.value.orEmpty()
                            val result = if (mapped != null) {
                                // This transport is used only for opaque references. The
                                // ordinary native client still owns all unrelated requests.
                                mapped.exchange(verb,address,marker,body)
                            } else {
                                require(safe.values.none { it.hasSiteMarker() })
                                Net.exchange(address, verb, safe, body, 8 * 1024 * 1024,
                                    publicOnly = true, timeoutSeconds = 12, allowAnyPort = true,
                                    follow = verb in setOf("GET","HEAD") || !action,
                                    singleAttempt = action || verb !in setOf("GET","HEAD"))
                            }
                            val wire = DirectoryWire.encode(result.code, "", result.url, result.headers, result.bytes)
                            DirectoryIo.send(pipe[1],wire)
                        } catch (_: Exception) { runCatching { pipe[1].closeWithError("来源拒绝读取") } }
                    }
                    return pipe[0]
                }
            }
            val pipe = ParcelFileDescriptor.createReliablePipe()
            try {
                pipe[1].use { write ->
                    ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY).use { archive ->
                        currentCoroutineContext().ensureActive()
                        remote.read(session,requestId,archive,query,write,bridge)
                    }
                }
                var dismissedAt = 0L
                val raw = try {
                    receivePipe(pipe[0], 8 * 1024 * 1024,payload) {
                        if (dismissed.get()) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (dismissedAt == 0L) dismissedAt = now
                            else if (now - dismissedAt >= 1800L) throw DirectoryDismissed()
                        }
                        if (android.os.SystemClock.elapsedRealtime() >= deadline.get())
                            throw UserProblem("目录响应超时，请重试或更换站点")
                    }
                }
                catch (e: CancellationException) {
                    if (!store.flag("private")) {
                        val saved = persistNativeCredsSuspend(markCommitted = e is DirectoryDismissed)
                        if (!saved && e is DirectoryDismissed) DirectoryNativeCredentials.debugLog("dismissed without new native creds")
                    }
                    throw e
                }
                catch (e: UserProblem) {
                    persistNativeCredsSuspend()
                    throw e
                }
                catch (e: Exception) {
                    persistNativeCredsSuspend()
                    throw DirectoryPipeException(bootstrap.interrupted(DirectoryFault.PROCESS), e)
                }
                // A Binder pipe may convert an official challenge into an empty
                // response. Preserve it before accepting any component writes.
                if (dismissed.get()) {
                    // A user may press Back immediately after a QR scan succeeded; keep staged native creds.
                    if (!store.flag("private")) persistNativeCredsSuspend(markCommitted = true)
                    throw DirectoryDismissed()
                }
                mapped?.checkChallenge(raw)
                if (raw.isEmpty()) {
                    // The worker may have been killed with several active clients.
                    // Only this request can attest to its own bootstrap. Don't
                    // assign the crash to a library or another active session.
                    throw DirectoryPipeException(bootstrap.interrupted(DirectoryFault.PIPE_EMPTY))
                }
                completed = true
                currentCoroutineContext().ensureActive()
                if (!raw.startsWith("!directory/") || raw == DirectoryDetailResult.CLOSED || offered.get()) {
                    pendingSettings.get()?.let { changes ->
                        if (settings?.save(changes) == true && (allowMemoInvalidate || offered.get())) committed()
                    }
                }
                persistNativeCredsSuspend(markCommitted = true)
                mapped?.finish()
                return raw
            } finally { runCatching { pipe[0].close() } }
        } finally {
            withContext(NonCancellable) {
                try { persistNativeCredsSuspend() }
                catch (e: Exception) {
                    DirectoryNativeCredentials.debugLog("finally native persist failed ex=${e.javaClass.simpleName}")
                }
            }
            DirectoryForeground.windowClosed(window)
            val returning = completed && currentCoroutineContext().isActive
            job.cancel()
            if (!completed) runCatching { remote.cancel(requestId) }
            if (offered.get()) withContext(NonCancellable + Dispatchers.Main.immediate) {
                val client = handedTo
                if (returning && client != null && !dismissed.get() && !DirectoryForeground.available() && !store.flag("private")) {
                    // Only the site can attest to its own account. A returned pipe or
                    // dismissed window by itself is not a verified login.
                    reminder.get()?.complete {
                        FocusIslandNotifier.showSiteResult(context,store,client,FocusIslandNotifier.SiteResult.CHECK)
                    }
                }
                clearReminder()
            }
        }
    }

    /** Binder hands the writer to the producer. The bounded kernel pipe
     * takes over backpressure once the short framed prefix has been checked. */
    private fun mediaPipe(relay: ProxyStream, remote: IDirectory, requestId: String): ParcelFileDescriptor? {
        val ends = ParcelFileDescriptor.createReliablePipe()
        val read = ends[0]
        val accepted = relay.attach(close = {
            runCatching { read.close() }
            runCatching { remote.cancel(requestId) }
        }) { output ->
            val poll = StructPollfd().apply { fd = read.fileDescriptor; events = OsConstants.POLLIN.toShort() }
            ParcelFileDescriptor.AutoCloseInputStream(read).use { stream ->
                val buffer = ByteArray(32*1024)
                var last = android.os.SystemClock.elapsedRealtime()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val available = try { Os.poll(arrayOf(poll),250) }
                    catch (e: android.system.ErrnoException) { throw IOException("Live source closed",e) }
                    if (available == 0) {
                        if (android.os.SystemClock.elapsedRealtime() - last > 21_000L)
                            throw java.net.SocketTimeoutException("Live source stopped")
                        continue
                    }
                    if (poll.revents.toInt() and (OsConstants.POLLIN or OsConstants.POLLHUP) == 0)
                        throw IOException("Live source closed")
                    val count = stream.read(buffer)
                    if (count < 0) break
                    output.write(buffer,0,count)
                    last = android.os.SystemClock.elapsedRealtime()
                }
            }
        }
        if (accepted) return ends[1]
        ends.forEach { runCatching { it.close() } }
        return null
    }

    private suspend fun receivePipe(pipe: ParcelFileDescriptor, limit: Int, payload: ((ByteArray) -> Unit)?,
                                    checkDeadline: () -> Unit): String {
        val binary = if (payload != null) DirectoryProxyFrame.Reader() else null
        val poll = StructPollfd().apply { fd = pipe.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        val out = ByteArrayOutputStream()
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { stream ->
            val buffer = ByteArray(16384)
            while (true) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    checkDeadline()
                    if (Os.poll(arrayOf(poll), 125) == 0) continue
                    val flags = poll.revents.toInt()
                    if (flags and poll.events.toInt() != 0) break
                    if (flags and OsConstants.POLLHUP != 0) break
                    throw IOException("directory closed")
                }
                val count = stream.read(buffer)
                if (count < 0) break
                if (binary != null) { binary.append(buffer,count); continue }
                if (out.size() + count > limit) throw UserProblem("目录内容过大，请切换站点")
                out.write(buffer, 0, count)
            }
        }
        return binary?.finish(requireNotNull(payload)) ?: out.toString(Charsets.UTF_8.name())
    }

    companion object { const val MAX_JAR = 64 * 1024 * 1024 }
}
