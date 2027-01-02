package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.DirectoryReadProblem
import cn.liuguang.cinema.catalog.settingsDirectory
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop

/** Transport selection is explicit. A saved LAN address may be retained for switching back
 * to LAN, but is never dialled in the USB or Bluetooth-only modes. */
enum class LinkPath(val title: String) { LAN("局域网"), USB("数据线"), RADIO("蓝牙") }

data class Peer(
    val host: String, val pin: String, val name: String, val key: String,
    val radio: String = "", val path: LinkPath = LinkPath.LAN, val standby: Boolean = false
) {
    init {
        require((localV4(host) || host.isEmpty() && path!=LinkPath.LAN) && pin.isKey() && key.isKey() && name.length<=80)
        require(radio.isEmpty() || validRadio(radio))
        require(!standby || path!=LinkPath.RADIO && radio.isNotEmpty())
    }

    fun json() = JSONObject().put("host",host).put("pin",pin).put("name",name).put("key",key)
        .put("radio",radio).put("path",path.name).put("standby",standby)
        .put("preferRadio",path==LinkPath.RADIO)
    fun routes(): List<LinkPath> = buildList {
        if (path!=LinkPath.RADIO) add(path)
        if ((path==LinkPath.RADIO || standby) && radio.isNotEmpty()) add(LinkPath.RADIO)
    }
    fun available(lan: Boolean, bluetooth: Boolean) = routes().filter {
        when (it) { LinkPath.LAN -> lan; LinkPath.RADIO -> bluetooth; LinkPath.USB -> true }
    }

    override fun toString() = "Peer($name)"
    companion object {
        fun validRadio(value: String) = value.matches(Regex("[A-F0-9]{2}(:[A-F0-9]{2}){5}"))
        fun read(data: JSONObject): Peer? = runCatching {
            val host=data.getString("host")
            val radio=data.optString("radio")
            // 3.0.1's usb flag labelled an IP adapter. Keep the existing authenticated IP
            // binding as LAN until the user actually selects the dedicated cable transport.
            val path=when {
                data.has("path") -> LinkPath.valueOf(data.getString("path"))
                data.optBoolean("preferRadio") && radio.isNotEmpty() -> LinkPath.RADIO
                else -> LinkPath.LAN
            }
            val fallback=data.optBoolean("standby",!data.has("path") && radio.isNotEmpty() && path==LinkPath.LAN)
            Peer(host,data.getString("pin"),data.getString("name"),data.getString("key"),radio,path,fallback)
                .takeIf { it.routes().isNotEmpty() }
        }.getOrNull()
    }
}

class Invitation(val peer: Peer, val code: String, val offersRadio: Boolean = false) {
    fun withRadio(address: String, primary: Boolean): Invitation {
        require(offersRadio && Peer.validRadio(address))
        val selected=if (primary) LinkPath.RADIO else peer.path
        return Invitation(peer.copy(radio=address,path=selected,standby=selected!=LinkPath.RADIO),code,true)
    }

    companion object {
        fun parse(raw: String): Invitation {
            val invalid = UserProblem("请扫描流光影院电脑端的站点联动码，投屏码不能用于绑定")
            return try {
                require(raw.length in 100..768)
                val uri=URI(raw.trim())
                require(uri.scheme=="liuguang" && uri.rawAuthority=="site" && uri.rawPath=="/v1" && uri.fragment==null)
                val values=uri.rawQuery.split("&").map {
                    require('=' in it)
                    it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="),"UTF-8")
                }
                val fields=values.toMap()
                require(values.size==fields.size && fields.keys.all { it in setOf("host","pin","name","code","bt","usb","cable") })
                require(listOfNotNull(fields["bt"],fields["usb"],fields["cable"]).all { it=="1" })
                val code=fields.getValue("code")
                val host=fields.getValue("host")
                val bt="bt" in fields
                val cable="cable" in fields
                require(code.isKey() && (host.isNotEmpty() || bt || cable))
                require(!cable || host.isEmpty() && "usb" !in fields)
                require("usb" !in fields || host.isNotEmpty())
                val path=when { cable -> LinkPath.USB; host.isEmpty() -> LinkPath.RADIO; else -> LinkPath.LAN }
                val name=fields.getValue("name").filter { it.isLetterOrDigit() || it in " .-_" }.trim().ifEmpty { "Windows" }
                Invitation(Peer(host,fields.getValue("pin"),name,ByteArray(32).apply { SecureRandom().nextBytes(this) }.hex(),
                    path=path),code,bt)
            } catch (_: Exception) { throw invalid }
        }
    }
}

internal fun String.isKey() = matches(Regex("[0-9a-f]{64}"))
internal fun localV4(host: String): Boolean {
    val octets = host.split(".")
    if (octets.size != 4 || octets.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return false
    return octets[0] == "10" || octets[0] == "172" && octets[1].toInt() in 16..31 ||
        octets[0] == "192" && octets[1] == "168"
}
internal fun String.hexBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
internal fun proof(key: String, nonce: String): String {
    require(key.isKey() && nonce.isKey())
    return Mac.getInstance("HmacSHA256").apply {
        init(SecretKeySpec(key.hexBytes(), "HmacSHA256"))
    }.doFinal("LGC1:$nonce".toByteArray()).hex()
}

internal class PinTrust(private val expected: String) : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException("client") }
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val cert = chain.singleOrNull() ?: throw CertificateException("chain")
        cert.checkValidity()
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(cert.encoded), expected.hexBytes()))
            throw CertificateException("pin")
    }
}

internal class LinkFrames(input: InputStream, output: OutputStream) {
    private val source = DataInputStream(BufferedInputStream(input))
    private val sink = DataOutputStream(BufferedOutputStream(output))
    fun receive(): JSONObject {
        val length = source.readInt()
        if (length !in 1..MAX) throw IOException("无效帧")
        val data = ByteArray(length)
        source.readFully(data)
        return JSONObject(RepositoryInput.normalizeJson(data.toString(Charsets.UTF_8)))
    }
    @Synchronized fun send(message: JSONObject) {
        val bytes = message.toString().toByteArray()
        if (bytes.size > MAX) throw UserProblem("large")
        sink.writeInt(bytes.size)
        sink.write(bytes)
        sink.flush()
    }
    companion object { const val MAX = 2 * 1024 * 1024 }
}

internal interface SyncEndpoint {
    val options: SyncOptions
    val changes: kotlinx.coroutines.flow.Flow<Long>
    val progressChanges: kotlinx.coroutines.flow.Flow<Long> get() = kotlinx.coroutines.flow.emptyFlow()
    fun negotiated(agreement: SyncGrant)
    fun checkCurrent()
    suspend fun accept(request: JSONObject): JSONObject
    fun delivered()
}

/** Only advance after the TLS peer has proved its identity and read the pairing from us.
 * If the confirmation was lost the computer already knows our new secret. A failed
 * probe can still use the original, unexpired invitation on the following challenge. */
internal class PendingPairing(private val code: String) {
    private var probeKey = false
    fun codeForChallenge(): String? = if (probeKey) null else code
    fun sent() { probeKey = !probeKey }
}

private val LinkSafeUserCodes = setOf(
    "expired", "media", "interaction-permission", "confirmation", "phone", "large",
    "unsupported", "permission", "timeout", "network", "interaction"
)

internal fun directoryFaultCode(fault: DirectoryFault): String = when (fault) {
    DirectoryFault.PIPE_EMPTY -> "dir-pipe-empty"
    DirectoryFault.PROCESS -> "dir-process"
    DirectoryFault.INIT_INTERRUPTED -> "dir-init-interrupted"
    DirectoryFault.TRANSPORT -> "dir-transport"
    DirectoryFault.STARTING -> "dir-starting"
    DirectoryFault.UPDATE -> "dir-update"
    DirectoryFault.VERIFICATION -> "dir-verification"
    DirectoryFault.PROVIDER_DEPENDENCY -> "dir-provider-dependency"
    DirectoryFault.ARCHIVE -> "dir-archive"
    DirectoryFault.NATIVE -> "dir-native"
    DirectoryFault.NATIVE_ABI -> "dir-native-abi"
    DirectoryFault.NATIVE_CONFLICT -> "dir-native-conflict"
    DirectoryFault.NATIVE_VERSION -> "dir-native-version"
    DirectoryFault.NATIVE_MISSING -> "dir-native-missing"
    DirectoryFault.NATIVE_DEPENDENCY -> "dir-native-dependency"
    DirectoryFault.NATIVE_JNI -> "dir-native-jni"
    DirectoryFault.NATIVE_NAMESPACE -> "dir-native-namespace"
    DirectoryFault.NATIVE_FORMAT -> "dir-native-format"
    DirectoryFault.STORAGE -> "dir-storage"
    DirectoryFault.PERMISSION -> "dir-permission"
    DirectoryFault.MISSING -> "dir-missing"
    DirectoryFault.DEPENDENCY -> "dir-dependency"
    DirectoryFault.CONTRACT -> "dir-contract"
    DirectoryFault.NETWORK -> "dir-network"
    DirectoryFault.INIT -> "dir-init"
    DirectoryFault.PARAMETER -> "dir-parameter"
    DirectoryFault.QUERY -> "dir-query"
    DirectoryFault.WINDOW -> "dir-window"
}

internal fun directoryGapCode(gap: DirectoryGap): String = when (gap) {
    DirectoryGap.MISSING_SEARCH -> "missing-search"
    DirectoryGap.EMPTY_SEARCH -> "empty-search"
    DirectoryGap.MISSING_PLAYER -> "missing-player"
    DirectoryGap.PROXY_ONLY -> "proxy-only"
    DirectoryGap.EMPTY_PLAYER -> "empty-player"
    DirectoryGap.GUARDED_PLAYER -> "guarded-player"
}

// Only fixed ASCII codes cross the wire. Details, paths, credentials and free text stay on the phone.
internal fun linkErrorCode(ex: Throwable): String = when (ex) {
    is DirectoryReadProblem -> directoryFaultCode(ex.fault)
    is DirectoryGapProblem -> directoryGapCode(ex.gap)
    is BiliPermissionProblem -> if (ex.expired) "bili-expired" else "bili-denied"
    is UserProblem -> ex.message?.let { message ->
        if (message in LinkSafeUserCodes) message else when (message) {
            "站点未授权共享", "站点未授权" -> "not-shared"
            "此目录组件尚未授权", "目录组件已改变，请重新核对", "站点组件尚未授权，请刷新仓库后重新核对",
            "启用仓库组件后可读取本站和共用该组件的其他站点。" -> "untrusted"
            "站点或账号已变化", "片源或授权已变化，请重新选择站点", "片源或授权已变化，请重新选择",
            "账号或站点已变化，请重新选择", "片源已更新，请重新选择", "仓库已更新，请重新核对" -> "changed"
            "本站不提供搜索", "本站没有可读的原生目录，请切换站点" -> "unsupported"
            else -> "site-read-failed"
        }
    } ?: "site-read-failed"
    is SecurityException -> "permission"
    is SocketTimeoutException -> "timeout"
    is IOException -> "network"
    else -> "read-failed"
}

/** Runs a PC sync request; an internal CancellationException while this worker is still
 * active is treated as an ordinary sync failure rather than closing the connection. */
internal suspend fun runLinkSyncAccept(grant: SyncGrant, sync: SyncEndpoint, request: JSONObject): JSONObject =
    try {
        grant.checkRequest(request)
        sync.accept(request)
    } catch (ex: CancellationException) {
        currentCoroutineContext().ensureActive()
        JSONObject().put("error", "sync")
    } catch (_: Exception) { JSONObject().put("error", "sync") }

/** Non-blocking queue hand-off. Only a successful trySend advances lastSync so a retry
 * of an unqueued id is never deduplicated away. */
internal fun enqueueLinkSyncFrame(syncQueue: Channel<JSONObject>, frame: JSONObject, id: Long, lastSync: Long): Pair<Long, Boolean> {
    if (id <= lastSync) return lastSync to false
    val ok = syncQueue.trySend(frame).isSuccess
    return (if (ok) id else lastSync) to ok
}

/** Transport keeps its handshake identity while additive repository imports refresh sites live;
 * revocations are enforced per request and by the service's authorization signals. */
internal class LinkClient(
    private val peer: Peer,
    private val sites: Map<String, Site>,
    private val socket: Socket = Socket(),
    private val playback: LinkedPlayback? = null,
    private val resolve: (suspend (Site, String, Boolean) -> JSONObject)? = null,
    private val interaction: LinkedInteraction? = null,
    private val relay: LinkedMedia? = null,
    private val selected: (suspend (Site, CatalogRequest, Film) -> CatalogPage)? = null,
    private val verification: ((Site, String, String) -> Boolean)? = null,
    private val query: suspend (Site, CatalogRequest) -> CatalogPage,
    private val sitesProvider: (() -> Map<String, Site>)? = null
) : Closeable {
    @Volatile private var closing = false
    override fun close() { closing = true; runCatching { socket.close() } }
    suspend fun run(pairing: PendingPairing?, device: String, sync: SyncEndpoint? = null, route: LinkPath = peer.path, ready: suspend () -> Unit) = withContext(Dispatchers.IO) {
        require(sites.size <= 4096 && route in peer.routes())
        val radio=route==LinkPath.RADIO
        val port=if (route==LinkPath.USB) CABLE_PORT else PORT
        val endpoint=if (route==LinkPath.LAN) peer.host else "site-link.invalid"
        socket.tcpNoDelay = true
        if (!socket.isConnected) {
            when (route) {
                LinkPath.LAN -> {
                    require(localV4(peer.host))
                    socket.connect(InetSocketAddress(peer.host,PORT),3500)
                }
                LinkPath.USB -> socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127,0,0,1)),CABLE_PORT),USB_PROBE_MS)
                LinkPath.RADIO -> throw IOException("蓝牙通道尚未建立")
            }
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(PinTrust(peer.pin)), SecureRandom()) }
        (context.socketFactory.createSocket(socket, endpoint, port, true) as SSLSocket).use { tls ->
            tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            tls.soTimeout = if (radio) 28_000 else 11_000
            tls.startHandshake()
            val io = LinkFrames(tls.inputStream, tls.outputStream)
            val hello = io.receive()
            require(hello.text("kind") == "hello" && hello.optInt("version") == 1)
            val code = pairing?.codeForChallenge()
            val directional = hello.opt("directionalSync") == true
            val progress = directional && hello.opt("progressSync") == true
            val play = hello.opt("playback") == true && playback != null && resolve != null
            val split = play && hello.opt("splitAudio") == true
            val browse = if (selected != null && hello.opt("browseCards") == true) LinkedBrowse() else null
            val ranges = if (play && !radio && hello.opt("mediaRange") == true)
                sites.filterValues { relay?.available(it) == true }.keys else emptySet()
            val interactive = if (hello.opt("interaction") == true)
                sites.filterValues { interaction?.available(it) == true }.keys else emptySet()
            val localEntry = interactive.isNotEmpty() && hello.opt("phoneEntry") == true && interaction?.supportsLocalEntry == true
            val options = sync?.options ?: SyncOptions()
            val auth = JSONObject().put("kind", "auth").put("version", 1).put("name", device.take(40))
                .put("proof", proof(code ?: peer.key, hello.getString("nonce")))
                .put("sites", JSONArray(sites.map { (hash, site) ->
                    JSONObject().put("hash", hash).put("search", site.offersSearch)
                        .put("playback",play).put("interaction",hash in interactive)
                        .apply { if (browse != null) put("browseCards",true) }
                        .apply { if (hash in ranges) put("mediaRange",true) }
                }))
            options.authorize(auth, directional, progress)
            if (localEntry) auth.put("phoneEntry",true)
            if (code != null) auth.put("key", peer.key)
            io.send(auth)
            pairing?.sent()
            val confirmed = io.receive()
            if (confirmed.text("kind") != "ready") throw IOException("绑定失败")
            val grant = options.agree(confirmed, directional, progress)
            sync?.negotiated(grant)
            tls.soTimeout = 48_000
            ready()
            loop(io, sync, grant, play, split, interactive, browse, ranges, localEntry)
        }
    }
    @OptIn(FlowPreview::class)
    private suspend fun loop(io: LinkFrames, sync: SyncEndpoint?, grant: SyncGrant,
                             play: Boolean, split: Boolean, interactive: Set<String>, browse: LinkedBrowse?,
                             ranges: Set<String>, localEntry: Boolean) = coroutineScope {
        var lastSync = 0L
        val syncQueue = Channel<JSONObject>(capacity = 16)
        val exchange: Job? = if (sync != null && grant.enabled) launch {
            try {
                for (request in syncQueue) {
                    val id = request.optLong("id", -1L)
                    val response = runLinkSyncAccept(grant, sync, request)
                    ensureActive()
                    try {
                        sync.checkCurrent()
                        if (!grant.legacy) response.put("syncDirection", grant.direction.bits)
                        val recent = grant.progress && request.opt("progress") == true
                        if (recent) response.put("progress",true).put("clock",System.currentTimeMillis())
                        io.send(response.put("id", id).put("kind", "synced")
                            .put("scopes", if (recent) HISTORY else grant.scopes))
                        ensureActive()
                        if (!response.has("error")) sync.delivered()
                    } catch (cancelled: CancellationException) { close(); throw cancelled }
                    catch (_: Exception) { close(); break }
                }
            } finally {
                syncQueue.close()
            }
        } else null
        val progress = if (sync != null && grant.history) launch {
            try {
                sync.progressChanges.debounce(300).collect {
                    sync.checkCurrent()
                    val message = JSONObject().put("kind","syncNow")
                    if (grant.progress) message.put("progress",true)
                    io.send(message)
                }
            } catch (_: IOException) { close() }
            catch (cancelled: CancellationException) {
                if (!closing) close()
                throw cancelled
            }
        } else null
        val changed = if (sync != null && grant.enabled) launch {
            try {
                sync.changes.drop(1).debounce(300).collect {
                    sync.checkCurrent()
                    io.send(JSONObject().put("kind", "syncNow"))
                }
            } catch (_: IOException) { close() }
            catch (cancelled: CancellationException) {
                if (!closing) close()
                throw cancelled
            }
        } else null
        val pending = java.util.concurrent.ConcurrentHashMap<Long, Job>()
        val heartbeat = launch {
            try {
                while (isActive) { delay(12_000); io.send(JSONObject().put("kind", "ping")) }
            } catch (_: IOException) { close() }
        }
        try {
            while (isActive) {
                val frame = io.receive()
                when (frame.text("kind")) {
                    "pong" -> Unit
                    "sync" -> {
                        val id = frame.optLong("id", -1L)
                        if (id > 0L && id <= lastSync) continue
                        if (sync == null || !grant.enabled || id <= 0L) {
                            val recent = grant.progress && frame.opt("progress") == true
                            val rejected = JSONObject().put("error", "sync").put("id", id)
                                .put("kind", "synced").put("scopes", if (recent) HISTORY else grant.scopes)
                            if (!grant.legacy) rejected.put("syncDirection", grant.direction.bits)
                            if (recent) rejected.put("progress", true)
                            io.send(rejected)
                        } else {
                            val (nextLastSync, queued) = enqueueLinkSyncFrame(syncQueue, frame, id, lastSync)
                            if (queued) lastSync = nextLastSync
                            else {
                                val recent = grant.progress && frame.opt("progress") == true
                                val busy = JSONObject().put("error", "busy").put("id", id)
                                    .put("kind", "synced").put("scopes", if (recent) HISTORY else grant.scopes)
                                if (!grant.legacy) busy.put("syncDirection", grant.direction.bits)
                                if (recent) busy.put("progress", true)
                                try { io.send(busy) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { close(); break }
                            }
                        }
                    }
                    "cancel" -> pending.remove(frame.getLong("id"))?.cancel()
                    "query" -> {
                        val id = frame.getLong("id")
                        val hash = frame.getString("hash")
                        require(id > 0 && !pending.containsKey(id) && pending.size < 8)
                        val job = launch(start = CoroutineStart.LAZY) {
                            val result = JSONObject().put("kind", "result").put("id", id).put("hash", hash)
                            var search = ""
                            var video = ""
                            val site = sites[hash] ?: sitesProvider?.invoke()?.get(hash)
                            try {
                                if (site == null) throw UserProblem("unsupported")
                                val operation = frame.opt("op") as? String ?: throw UserProblem("unsupported")
                                val value = frame.opt("value") as? String ?: throw UserProblem("unsupported")
                                val opts = frame.optJSONObject("filters")
                                if (opts == null && !frame.isNull("filters") || (opts?.length() ?: 0) > 32 ||
                                    value.length > 8192 || value.any(Char::isISOControl)) throw UserProblem("unsupported")
                                val fields = opts?.keys()?.asSequence()?.associateWith { key ->
                                    val text = opts.opt(key) as? String ?: throw UserProblem("unsupported")
                                    if (key.length !in 1..128 || text.length > 2048 ||
                                        key.any(Char::isISOControl) || text.any(Char::isISOControl)) throw UserProblem("unsupported")
                                    text
                                }.orEmpty()
                                val actions = interaction?.takeIf { hash in interactive && it.available(site) }
                                val card = frame.opt("card") as? String
                                if (frame.has("card") && (card == null || browse == null || operation != "detail"))
                                    throw UserProblem("unsupported")
                                // Only the phone's own one-use entry may wait for
                                // a local tap. Ordinary actions retain their budget.
                                val waiting = frame.opt("phoneEntry") == true
                                if (waiting && (!localEntry || operation != "action" || actions == null) ||
                                    operation == "action" && localEntry && actions != null &&
                                    actions.awaitsPhone(site,value) != waiting) throw UserProblem("unsupported")
                                val data = withTimeout(if (waiting) LinkedLocalEntry.LIFETIME + 3000 else 22_000L) {
                                    when (operation) {
                                        "action" -> (actions ?: throw UserProblem("interaction-permission")).execute(site,value,fields,localEntry)
                                        "play" -> {
                                            if (!play || fields.isNotEmpty()) throw UserProblem("unsupported")
                                            if (hash in ranges && relay != null && playback != null)
                                                playback.resolve(relay.catalog,site,value,split,relay,interaction)
                                            else (resolve ?: throw UserProblem("unsupported"))(site,value,split)
                                        }
                                        "range" -> {
                                            if (hash !in ranges || relay == null || frame.opt("page") != 1)
                                                throw UserProblem("unsupported")
                                            relay.read(site,value,fields)
                                        }
                                        else -> {
                                            if (operation == "search" && !site.offersSearch) throw UserProblem("unsupported")
                                            if (site.settingsDirectory && !site.offersSearch && operation != "home" && actions == null)
                                                throw UserProblem("interaction-permission")
                                            val number = frame.getInt("page")
                                            val choice = browse?.select(site,operation,value,number,fields,card)
                                            val req = choice?.request ?: CatalogRequest(operation,value,number,fields)
                                            val listing = choice?.listing
                                            if (req.op == "search" && operation == "search" && req.value == value)
                                                search = value
                                            if (req.op == "detail" && listing != null) video = listing.id
                                            val page = if (listing == null) query(site,req)
                                                else (selected ?: throw UserProblem("expired"))(site,req,listing)
                                            ensureActive()
                                            val episode: ((Film,Int,Int) -> String)? = playback?.takeIf { play }?.let {
                                                handles -> { film,line,index -> handles.remember(site,film,line,index) } }
                                            val action: ((Film) -> String?)? = actions?.let { controller -> { film -> controller.card(site,film) } }
                                            if (browse != null && choice != null) browse.project(site,choice,page,episode,action)
                                            else page.linkedCards(site,action != null)
                                                .wire(req.op == "detail",site,req.op == "search",episode,action)
                                        }
                                    }
                                }
                                ensureActive()
                                result.put("data",data)
                            } catch (_: TimeoutCancellationException) { result.put("error", "timeout") }
                            catch (ex: CancellationException) { throw ex }
                            catch (_: BiliVerificationNeeded) {
                                ensureActive()
                                val op = frame.opt("op")
                                if (op == "play" && site != null && playback != null) {
                                    video = runCatching { playback.request(site,frame.getString("value")).film.id }.getOrDefault("")
                                }
                                val offered = site != null && op in setOf("home","category","search","detail","play") &&
                                    verification?.invoke(site,search,video) == true
                                result.put("error",if (offered) "bili-verification" else "bili-local")
                            }
                            catch (ex: BiliPermissionProblem) {
                                result.put("error",if (ex.expired) "bili-expired" else "bili-denied")
                            }
                            catch (_: LinkedPlayback.MissingEpisode) { result.put("error","episode-expired") }
                            catch (_: SitePlaybackInteractionException) { result.put("error", "interaction") }
                            catch (ex: SiteCatalogInteractionException) {
                                val actions = interaction?.takeIf { hash in interactive && sites[hash] === ex.site && it.available(ex.site) }
                                val notice = actions?.let { runCatching { it.notice(ex.site,ex.payload) }.getOrNull() }
                                if (notice != null && frame.opt("op") == "detail" && browse != null)
                                    result.put("data",JSONObject().put("detailNotice",notice.getJSONArray("list").getJSONObject(0)))
                                else if (notice != null && frame.opt("op") != "detail") result.put("data",notice)
                                else result.put("error", "interaction")
                            }
                            catch (ex: UserProblem) { result.put("error",linkErrorCode(ex)) }
                            catch (_: SocketTimeoutException) { result.put("error","timeout") }
                            catch (ex: IOException) { result.put("error",linkErrorCode(ex)) }
                            catch (ex: Exception) { result.put("error",linkErrorCode(ex)) }
                            ensureActive()
                            try {
                                result.optJSONObject("data")?.let { data ->
                                    if (site != null) interaction?.validate(site, data, relay)
                                }
                                ensureActive()
                                io.send(result)
                            } catch (problem: UserProblem) {
                                result.remove("data")
                                val reason = problem.message.takeIf { it in setOf("large","expired","phone") } ?: "expired"
                                io.send(result.put("error", reason))
                            } catch (_: IOException) { close() }
                        }
                        pending[id] = job
                        job.invokeOnCompletion { pending.remove(id, job) }
                        job.start()
                    }
                    else -> throw IOException("未知消息")
                }
            }
        } finally {
            close()
            syncQueue.close()
            heartbeat.cancel()
            exchange?.cancel()
            changed?.cancel()
            progress?.cancel()
            pending.values.forEach { it.cancel() }
        }
    }
    companion object {
        const val PORT = 41765
        const val CABLE_PORT = 41767
        const val USB_PROBE_MS = 900
        const val DISCOVER_WINDOW_MS = 1_800L
        internal fun isDiscoveryAnnouncement(data: ByteArray, length: Int, expected: String) =
            length == expected.length && String(data, 0, length, Charsets.US_ASCII) == expected

        private fun subnetBroadcast(host: String): String? {
            val octets = host.split(".")
            if (octets.size != 4 || octets.any { it.toIntOrNull() !in 0..255 }) return null
            return "${octets[0]}.${octets[1]}.${octets[2]}.255"
        }

        private fun sendDiscoveryProbe(peer: Peer, payload: ByteArray) {
            runCatching {
                DatagramSocket().use { sender ->
                    sender.broadcast = true
                    val targets = setOf("255.255.255.255", listOfNotNull(subnetBroadcast(peer.host)).firstOrNull().orEmpty())
                    for (address in targets.filter { it.isNotEmpty() }) {
                        sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName(address), PORT + 1))
                    }
                }
            }
        }

        suspend fun discover(peer: Peer, timeoutMs: Long = DISCOVER_WINDOW_MS): String? = withContext(Dispatchers.IO) {
            val expected = "LGC1:" + peer.pin.take(16)
            val probe = ("LGC1Q:" + peer.pin.take(16)).toByteArray(Charsets.US_ASCII)
            val window = timeoutMs.coerceIn(200L, 5_500L)
            val deadline = System.nanoTime() + window * 1_000_000L
            runCatching {
                DatagramSocket(null).use { udp ->
                    udp.reuseAddress = true
                    udp.bind(InetSocketAddress(PORT + 1))
                    val cancel = currentCoroutineContext()[Job]?.invokeOnCompletion { runCatching { udp.close() } }
                    try {
                        sendDiscoveryProbe(peer, probe)
                        val buffer = ByteArray(64)
                        while (isActive) {
                            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                            if (remainingMs <= 0) return@use null
                            udp.soTimeout = minOf(remainingMs, 300).coerceAtLeast(1)
                            val packet = DatagramPacket(buffer, buffer.size)
                            try {
                                udp.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                continue
                            }
                            val ip = packet.address.hostAddress.orEmpty()
                            if (localV4(ip) && isDiscoveryAnnouncement(packet.data, packet.length, expected)) {
                                return@use ip
                            }
                        }
                        null
                    } finally {
                        cancel?.dispose()
                    }
                }
            }.getOrNull()
        }
    }
}
