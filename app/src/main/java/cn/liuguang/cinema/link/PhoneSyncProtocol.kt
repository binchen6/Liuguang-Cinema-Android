package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLServerSocketFactory

/** Role of this device in a one-time phone session. Never persisted into link.peer. */
internal enum class PhoneSyncRole { HOST, GUEST }

/** Wire direction is named from the HOST/GUEST endpoints, never SyncDirection bits. */
internal enum class PhoneSyncDirection(val wire: String, val hostSends: Boolean, val guestSends: Boolean) {
    BOTH("both", true, true),
    HOST_TO_GUEST("hostToGuest", true, false),
    GUEST_TO_HOST("guestToHost", false, true),
    NONE("none", false, false);

    fun canSend(role: PhoneSyncRole) = if (role == PhoneSyncRole.HOST) hostSends else guestSends
    fun canReceive(role: PhoneSyncRole) = if (role == PhoneSyncRole.HOST) guestSends else hostSends

    fun titleFor(role: PhoneSyncRole): String = when (this) {
        BOTH -> "双向同步"
        HOST_TO_GUEST -> if (role == PhoneSyncRole.HOST) "本机 → 对方手机" else "对方手机 → 本机"
        GUEST_TO_HOST -> if (role == PhoneSyncRole.HOST) "对方手机 → 本机" else "本机 → 对方手机"
        NONE -> "方向不兼容"
    }

    fun subsetOf(other: PhoneSyncDirection): Boolean =
        (!hostSends || other.hostSends) && (!guestSends || other.guestSends)

    companion object {
        val choices = listOf(BOTH, HOST_TO_GUEST, GUEST_TO_HOST)
        fun fromWire(value: String?) = choices.firstOrNull { it.wire == value } ?: NONE
        fun forLocal(role: PhoneSyncRole, localSends: Boolean, localReceives: Boolean): PhoneSyncDirection =
            when {
                localSends && localReceives -> BOTH
                localSends -> if (role == PhoneSyncRole.HOST) HOST_TO_GUEST else GUEST_TO_HOST
                localReceives -> if (role == PhoneSyncRole.HOST) GUEST_TO_HOST else HOST_TO_GUEST
                else -> NONE
            }
    }
}

internal data class PhoneSyncOptions(val scopes: Int = ALL, val direction: PhoneSyncDirection = PhoneSyncDirection.BOTH) {
    init { require(scopes in 0..ALL) }

    /** Symmetric policy intersection: direction fields name HOST and GUEST on both devices. */
    fun agree(other: PhoneSyncOptions): Pair<Int, PhoneSyncDirection>? {
        val scopes = scopes and other.scopes
        val hostSends = direction.hostSends && other.direction.hostSends
        val guestSends = direction.guestSends && other.direction.guestSends
        val merged = when {
            hostSends && guestSends -> PhoneSyncDirection.BOTH
            hostSends -> PhoneSyncDirection.HOST_TO_GUEST
            guestSends -> PhoneSyncDirection.GUEST_TO_HOST
            else -> PhoneSyncDirection.NONE
        }
        if (scopes == 0 || merged == PhoneSyncDirection.NONE) return null
        return scopes to merged
    }
}

internal data class PhoneSyncGrant(val scopes: Int, val direction: PhoneSyncDirection, val role: PhoneSyncRole) {
    init { require(scopes in 1..ALL && direction != PhoneSyncDirection.NONE) }
    val send get() = direction.canSend(role)
    val receive get() = direction.canReceive(role)
}

internal data class PhoneSyncTiming(
    val inviteTtlMs: Long = 120_000L,
    val sessionWindowMs: Long = 90_000L,
    val connectTimeoutMs: Int = 6_000,
    val authTimeoutMs: Int = 12_000,
    val roundTimeoutMs: Int = 30_000
) {
    init {
        require(inviteTtlMs in 1_000L..MAX_INVITE_TTL_MS && sessionWindowMs >= 5_000L &&
            connectTimeoutMs > 0 && authTimeoutMs > 0 && roundTimeoutMs > 0)
    }

    companion object { const val MAX_INVITE_TTL_MS = 5 * 60_000L }
}

internal object PhoneSyncNamespace {
    const val KEY_ACTIVE_SID = "phonesync.activeSid"
    const val KEY_CURSOR = "phonesync.cursor"
    const val KEY_LAST = "phonesync.lastPeer"
    private const val CURSOR_TAG = "phonesync:cursor:"
    val allKeys = setOf(KEY_ACTIVE_SID, KEY_CURSOR, KEY_LAST)

    fun encodeCursor(sid: String, position: String): String {
        require(sid.matches(Regex("[0-9a-f]{32}")))
        require(position.length <= 512)
        return "$CURSOR_TAG$sid:$position"
    }

    fun decodeCursor(sid: String, raw: String): String? =
        if (sid.matches(Regex("[0-9a-f]{32}"))) raw.takeIf { it.startsWith("$CURSOR_TAG$sid:") }?.removePrefix("$CURSOR_TAG$sid:") else null
}

/** Session-bound cursor ledger. Writes only phonesync.* keys; late writes from an older sid are ignored. */
internal class PhoneSyncCursorLedger(
    private val read: (String) -> String,
    private val write: (String, String) -> Unit,
    private val lock: Any = Any()
) {
    fun begin(sid: String) = synchronized(lock) {
        PhoneSyncNamespace.encodeCursor(sid, "")
        write(PhoneSyncNamespace.KEY_ACTIVE_SID, sid)
        write(PhoneSyncNamespace.KEY_CURSOR, PhoneSyncNamespace.encodeCursor(sid, ""))
    }

    fun advance(sid: String, position: String): Boolean = synchronized(lock) {
        PhoneSyncNamespace.encodeCursor(sid, position)
        if (read(PhoneSyncNamespace.KEY_ACTIVE_SID) != sid) false
        else { write(PhoneSyncNamespace.KEY_CURSOR, PhoneSyncNamespace.encodeCursor(sid, position)); true }
    }

    fun load(sid: String): String = synchronized(lock) {
        if (read(PhoneSyncNamespace.KEY_ACTIVE_SID) != sid) ""
        else PhoneSyncNamespace.decodeCursor(sid, read(PhoneSyncNamespace.KEY_CURSOR)).orEmpty()
    }

    fun finish(sid: String, summary: JSONObject): Boolean = synchronized(lock) {
        if (read(PhoneSyncNamespace.KEY_ACTIVE_SID) != sid) false
        else { write(PhoneSyncNamespace.KEY_LAST, summary.toString()); true }
    }
}

/** Generation guard shared by UI and tests. Superseded or cancelled sessions fail check() before any commit. */
internal class PhoneSyncSessionGuard(
    val sid: String,
    val deadlineMs: Long,
    private val isCurrentFn: () -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val resources = mutableSetOf<Closeable>()
    private var closed = false

    fun alive(): Boolean {
        synchronized(lock) {
            if (closed) return false
        }
        return isCurrentFn() && clock() <= deadlineMs
    }

    fun isOpen(): Boolean = synchronized(lock) { !closed } && isCurrentFn()

    fun check() {
        val externallyCancelled = synchronized(lock) { closed } || !isCurrentFn()
        if (externallyCancelled) throw CancellationException("同步会话已取消或被新会话替代")
        if (clock() > deadlineMs) throw SocketTimeoutException("同步会话超时")
    }

    fun attach(resource: Closeable) {
        if (!isCurrentFn() || clock() > deadlineMs) {
            runCatching { resource.close() }
            throw CancellationException("同步会话已结束")
        }
        val reject = synchronized(lock) {
            if (closed) true else { resources += resource; false }
        }
        if (reject) {
            runCatching { resource.close() }
            throw CancellationException("同步会话已结束")
        }
    }

    fun detach(resource: Closeable) {
        synchronized(lock) { resources.remove(resource) }
    }

    /** Closes sockets/listeners without invalidating the guard, for off-socket post-exchange work. */
    fun closeTransport() {
        val list = synchronized(lock) { resources.toList().also { resources.clear() } }
        list.forEach { runCatching { it.close() } }
    }

    fun closeResources() {
        val list = synchronized(lock) {
            closed = true
            resources.toList().also { resources.clear() }
        }
        list.forEach { runCatching { it.close() } }
    }
}

internal class PhoneSyncSessionManager(private val clock: () -> Long = { System.currentTimeMillis() }) {
    private var generation = 0L
    private var current: PhoneSyncSessionGuard? = null

    fun start(sid: String, deadlineMs: Long): PhoneSyncSessionGuard {
        val old: PhoneSyncSessionGuard?
        val guard: PhoneSyncSessionGuard
        synchronized(this) {
            old = current
            current = null
            generation++
            val gen = generation
            guard = PhoneSyncSessionGuard(sid, deadlineMs, { isCurrent(gen) }, clock)
            current = guard
        }
        old?.closeResources()
        return guard
    }

    @Synchronized private fun isCurrent(gen: Long): Boolean = generation == gen

    fun finish(guard: PhoneSyncSessionGuard) {
        val owned = synchronized(this) {
            if (current === guard) { current = null; true } else false
        }
        if (owned) guard.closeResources()
    }

    fun cancel() {
        val old: PhoneSyncSessionGuard?
        synchronized(this) {
            generation++
            old = current
            current = null
        }
        old?.closeResources()
    }
}

internal data class PhoneSyncInvite(
    val host: String, val port: Int, val pin: String, val code: String,
    val sid: String, val expiresAt: Long, val name: String
) {
    init {
        require(host == "127.0.0.1" || localV4(host))
        require(port in 1..65535)
        require(pin.isKey() && code.isKey() && sid.matches(Regex("[0-9a-f]{32}")))
        require(name.length in 1..40 && name.none(Char::isISOControl))
    }

    val sas: String get() = ((("$sid:$code:$pin").sha256().take(8).toLong(16) % 1_000_000L + 1_000_000L) % 1_000_000L)
        .toString().padStart(6, '0')

    fun isExpired(now: Long) = now >= expiresAt

    fun uri(): String {
        fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
        return "liuguang://phone-sync/v1?host=${enc(host)}&port=$port&pin=${enc(pin)}&code=${enc(code)}" +
            "&sid=${enc(sid)}&exp=$expiresAt&name=${enc(name)}"
    }

    companion object {
        const val SCHEME = "liuguang"
        const val AUTHORITY = "phone-sync"
        const val PATH = "/v1"

        fun create(host: String, port: Int, pin: String, code: String = randomHex(32), sid: String = randomHex(16),
                   name: String = "Android", now: Long = System.currentTimeMillis(),
                   ttlMs: Long = 120_000L): PhoneSyncInvite {
            val cleanName = name.filter { it.isLetterOrDigit() || it in " .-_()" }.trim().take(40).ifEmpty { "Android" }
            return PhoneSyncInvite(host, port, pin, code, sid.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: randomHex(16),
                now + ttlMs, cleanName)
        }

        fun parse(raw: String, now: Long = System.currentTimeMillis()): PhoneSyncInvite {
            val invalid = UserProblem("请扫描流光影院手机同步二维码，或粘贴有效的手机同步链接")
            return try {
                val text = raw.trim()
                require(text.length in 100..768)
                val uri = URI(text)
                require(uri.scheme == SCHEME && uri.rawAuthority == AUTHORITY && uri.rawPath == PATH && uri.fragment == null)
                val pairs = uri.rawQuery.split("&")
                val values = pairs.associate { pair ->
                    require('=' in pair)
                    pair.substringBefore("=") to URLDecoder.decode(pair.substringAfter("="), "UTF-8")
                }
                require(values.size == pairs.size)
                require(values.keys.all { it in setOf("host", "port", "pin", "code", "sid", "exp", "name") })
                val host = values.getValue("host")
                val port = values.getValue("port").let { it.toIntOrNull() ?: 0 }
                val pin = values.getValue("pin")
                val code = values.getValue("code")
                val sid = values.getValue("sid")
                val exp = values.getValue("exp").toLongOrNull() ?: 0L
                val name = values.getValue("name")
                require((host == "127.0.0.1" || localV4(host)) && port in 1..65535)
                require(pin.isKey() && code.isKey() && sid.matches(Regex("[0-9a-f]{32}")))
                require(exp > now && exp <= now + PhoneSyncTiming.MAX_INVITE_TTL_MS + 60_000L)
                PhoneSyncInvite(host, port, pin, code, sid, exp, name)
            } catch (_: Exception) { throw invalid }
        }
    }
}

internal fun randomHex(bytes: Int): String = ByteArray(bytes).also { SecureRandom().nextBytes(it) }.hex()

internal object PhoneSyncTls {
    private val ecSignOid = byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)

    private fun lengthBytes(n: Int): ByteArray = when {
        n < 128 -> byteArrayOf(n.toByte())
        n < 256 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), ((n ushr 8) and 255).toByte(), (n and 255).toByte())
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + lengthBytes(body.size) + body

    private fun concat(parts: List<ByteArray>): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var at = 0
        for (part in parts) { part.copyInto(out, at); at += part.size }
        return out
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts.toList()))
    private fun setOf(vararg parts: ByteArray) = tlv(0x31, concat(parts.toList()))
    private fun int(value: Int) = tlv(0x02, BigInteger.valueOf(value.toLong()).toByteArray())
    private fun octet(bytes: ByteArray) = tlv(0x04, bytes)
    private fun bitString(bytes: ByteArray, unused: Int = 0) = tlv(0x03, byteArrayOf(unused.toByte()) + bytes)
    private fun boolTrue() = byteArrayOf(0x01, 0x01, 0xFF.toByte())

    internal class Identity(val cert: X509Certificate, val privateKey: java.security.PrivateKey, val pin: String) {
        val serverContext: SSLContext by lazy {
            val password = CharArray(24) { 'x' }
            val ks = KeyStore.getInstance("PKCS12").apply {
                load(null, password)
                setKeyEntry("phone-sync", privateKey, password, arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
            SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, SecureRandom()) }
        }
    }

    fun generate(now: Instant = Instant.now()): Identity {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val commonName = oidName("LG Phone Sync")
        val validity = seq(utc(now.minusSeconds(300)), utc(now.plusSeconds(3600)))
        val algorithm = seq(ecSignOid)
        val basicConstraints = seq(byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13), boolTrue(), octet(seq()))
        val keyUsage = seq(byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x0F), boolTrue(), octet(bitString(byteArrayOf(0x80.toByte()), 7)))
        val eku = seq(
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x25),
            octet(seq(byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01), byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02))))
        val extensions = tlv(0xA3, seq(basicConstraints, keyUsage, eku))
        val serialBytes = BigInteger(159, SecureRandom()).toByteArray()
        val tbs = seq(
            tlv(0xA0, int(2)),
            tlv(0x02, serialBytes),
            algorithm,
            commonName,
            validity,
            commonName,
            keys.public.encoded,
            extensions
        )
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keys.private)
            update(tbs)
        }
        val certBytes = seq(tbs, algorithm, bitString(signer.sign()))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        cert.checkValidity(java.util.Date.from(now))
        val pin = MessageDigest.getInstance("SHA-256").digest(cert.encoded).hex()
        return Identity(cert, keys.private, pin)
    }

    private fun oidName(cn: String) = seq(setOf(seq(
        byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))

    private fun utc(value: Instant): ByteArray {
        val text = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(value)
        return tlv(0x17, text.toByteArray(Charsets.US_ASCII))
    }

    private fun restrictProtocols(tls: SSLSocket) {
        val supported = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
        check(supported.isNotEmpty())
        tls.enabledProtocols = supported.toTypedArray()
    }

    fun serverSocket(identity: Identity, bindHost: String, port: Int): SSLServerSocket {
        val server = identity.serverContext.serverSocketFactory.createServerSocket() as SSLServerSocket
        restrictServerProtocols(server)
        server.bind(InetSocketAddress(bindHost, port))
        return server
    }

    private fun restrictServerProtocols(server: SSLServerSocket) {
        val supported = server.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
        check(supported.isNotEmpty())
        server.enabledProtocols = supported.toTypedArray()
    }

    fun clientSocket(invite: PhoneSyncInvite, timing: PhoneSyncTiming, guard: PhoneSyncSessionGuard? = null): SSLSocket {
        val raw = Socket()
        guard?.attach(raw)
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(invite.host, invite.port), timing.connectTimeoutMs)
            val context = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(PinTrust(invite.pin)), SecureRandom())
            }
            val tls = context.socketFactory.createSocket(raw, invite.host, invite.port, true) as SSLSocket
            guard?.attach(tls)
            try {
                tls.tcpNoDelay = true
                restrictProtocols(tls)
                tls.soTimeout = timing.authTimeoutMs
                tls.startHandshake()
                val leaf = tls.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw IOException("缺少证书")
                if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(leaf.encoded), invite.pin.hexBytes()))
                    throw SecurityException("证书指纹不一致")
                return tls
            } catch (ex: Exception) {
                runCatching { tls.close() }
                throw ex
            }
        } catch (ex: Exception) {
            runCatching { raw.close() }
            throw ex
        }
    }

    fun lanAddresses(): List<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress.orEmpty() }
            .filter { localV4(it) }
            .distinct().sorted()
            .toList()
    }.getOrDefault(emptyList())
}

internal data class PhoneSyncMergeResult(val applied: Int = 0, val deferred: Int = 0, val skipped: Int = 0)
internal data class PhoneSyncReport(
    val applied: Int, val deferred: Int, val sent: Int, val received: Int, val rounds: Int, val durationMs: Long
)

internal interface PhoneSyncBackend {
    fun snapshot(scopes: Int): List<SyncRow>
    suspend fun merge(incoming: List<SyncRow>, scopes: Int, guard: () -> Unit): PhoneSyncMergeResult
    fun beginSession() {}
    /** Runs after the TLS data exchange and socket close. Non-null result adds applied and supplies final deferred. */
    suspend fun finishDeferred(guard: () -> Unit): PhoneSyncMergeResult? = null
}

/** Pure JVM deferred repository importer. Network fetch never runs inside a round merge/ACK. */
internal class PhoneSyncDeferredLibrary(
    private val fetchBudgetMs: Long = 45_000L,
    private val maxReposPerSession: Int = 24,
    private val maxRepoBytes: Long = 24_000_000L
) {
    private val lock = Any()
    private val repoCandidates = LinkedHashMap<String, SyncRow>()
    private val bookmarkRows = LinkedHashMap<String, SyncRow>()

    init { require(fetchBudgetMs > 0L && maxReposPerSession > 0 && maxRepoBytes > 0L) }

    fun clear() = synchronized(lock) {
        repoCandidates.clear()
        bookmarkRows.clear()
    }

    fun record(incoming: List<SyncRow>) = synchronized(lock) {
        for (row in incoming) {
            when (row.scope) {
                REPOS -> {
                    val address = linkAddress(row.id)
                    val prior = repoCandidates[address]
                    if (prior == null || row.at >= prior.at) repoCandidates[address] = row
                }
                HISTORY, FAVORITES -> {
                    val prior = bookmarkRows[row.key]
                    if (prior == null || row.at >= prior.at) bookmarkRows[row.key] = row
                }
            }
        }
    }

    suspend fun finish(
        existingAddresses: () -> Set<String>,
        fetch: suspend (SyncRow) -> Repository?,
        append: suspend (List<Repository>, () -> Unit) -> Int,
        applyBookmarks: suspend (List<SyncRow>) -> PhoneSyncMergeResult,
        guard: () -> Unit
    ): PhoneSyncMergeResult {
        guard()
        val candidates: List<SyncRow>
        val bookmarks: List<SyncRow>
        synchronized(lock) {
            candidates = repoCandidates.values.toList()
            bookmarks = bookmarkRows.values.toList()
        }
        val initialExisting = existingAddresses()
        val allMissing = candidates.filter { linkAddress(it.id) !in initialExisting }
            .distinctBy { linkAddress(it.id) }.sortedBy { it.identity }
        val toFetch = allMissing.take(maxReposPerSession)
        val loaded = java.util.Collections.synchronizedList(mutableListOf<Repository>())
        // Timed-out fetches only leave unconfirmed repos in deferred; completed siblings stay importable.
        // Plain CancellationException from guard() propagates through withTimeoutOrNull unchanged.
        withTimeoutOrNull(fetchBudgetMs) {
            for (group in toFetch.chunked(3)) {
                guard()
                currentCoroutineContext().ensureActive()
                val jobs = group.map { row ->
                    async {
                        val repo = fetch(row) ?: return@async
                        if (repo.catalogBytes > maxRepoBytes) return@async
                        synchronized(loaded) {
                            val used = loaded.sumOf { it.catalogBytes }
                            if (used + repo.catalogBytes <= maxRepoBytes && loaded.none { linkAddress(it.origin) == linkAddress(repo.origin) })
                                loaded.add(repo)
                        }
                    }
                }
                jobs.awaitAll()
            }
        }
        guard()
        currentCoroutineContext().ensureActive()
        val appendList = synchronized(loaded) { loaded.distinctBy { linkAddress(it.origin) }.toList() }
        val added = if (appendList.isEmpty()) 0 else append(appendList, guard)
        guard()
        currentCoroutineContext().ensureActive()
        val bm = applyBookmarks(bookmarks)
        guard()
        val afterAddresses = existingAddresses()
        val unconfirmedRepos = allMissing.count { linkAddress(it.id) !in afterAddresses }
        return PhoneSyncMergeResult(applied = added + bm.applied, deferred = bm.deferred + unconfirmedRepos)
    }
}

internal data class PhoneSyncSite(val hash: String, val publicOnly: Boolean)

internal data class BookmarkMerge(
    val items: List<JSONObject>, val progress: JSONObject,
    val applied: Int, val deferred: Int, val changedKeys: Set<String>
)

/** Pure bookmark/progress conflict rules mirroring DeviceSync without link.seen or link cursors. */
internal fun mergeBookmarkBatch(
    kind: Int, current: List<JSONObject>, progress: JSONObject, incoming: List<SyncRow>,
    now: Long, resolve: (String) -> PhoneSyncSite?
): BookmarkMerge {
    require(kind == HISTORY || kind == FAVORITES)
    val nextProgress = JSONObject(progress.toString())
    val bookmarks = current.associateBy { it.text("identity") }.toMutableMap()
    val edits = linkedMapOf<String, SyncRow>()
    var pending = 0
    for (row in incoming) {
        if (row.scope != kind || !row.valid(kind, now)) continue
        val site = resolve(row.site)
        if (site == null) { pending++; continue }
        val key = row.copy(site = site.hash).filmId
        val old = bookmarks[key]
        if (old != null && (kind == FAVORITES || old.optLong("updated", 1) >= row.at)) continue
        val item = old ?: Film(site.hash, row.id, row.title, publicOnly = site.publicOnly).bookmark().put("identity", key)
        if (site.publicOnly) item.put("publicOnly", true)
        bookmarks[key] = item.put("updated", row.at)
        edits[key] = row
    }
    val ordered = bookmarks.values.sortedByDescending { it.optLong("updated", 1) }
    val list = if (kind == HISTORY) ordered.take(300) else ordered
    val retained = list.mapTo(mutableSetOf()) { it.text("identity") }
    val changedKeys = mutableSetOf<String>()
    var applied = 0
    for ((key, row) in edits) {
        if (key !in retained) continue
        val last = Resume(row.line, row.episode, row.position, row.duration).json().put("updated", row.at)
        nextProgress.put(key, last)
        if (row.episode.isNotBlank()) {
            val episodeKey = key + ":" + row.episode.sha256()
            if (nextProgress.optJSONObject(episodeKey).let { it == null || it.optLong("updated") < row.at })
                nextProgress.put(episodeKey, last)
        }
        changedKeys += key
        applied++
    }
    pending += edits.size - applied
    return BookmarkMerge(list, nextProgress, applied, pending, changedKeys)
}

private class PhoneSyncNoOverlap : IOException("no-overlap")

internal object PhoneSyncWire {
    const val MAX_ROW_BYTES = 64 * 1024
    private const val MAX_ROUNDS = 64
    private const val CLOCK_TOLERANCE_MS = 120_000L
    private val protocols = listOf("TLSv1.3", "TLSv1.2")

    private fun hmac(code: String, message: String): String {
        require(code.isKey())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.hexBytes(), "HmacSHA256"))
        return mac.doFinal("LGPS1:$message".toByteArray(Charsets.UTF_8)).hex()
    }

    private fun proofMatches(code: String, message: String, candidate: String): Boolean =
        candidate.isKey() && MessageDigest.isEqual(hmac(code, message).hexBytes(), candidate.hexBytes())

    private fun clientProof(invite: PhoneSyncInvite, nonceG: String, nonceH: String, options: PhoneSyncOptions) =
        hmac(invite.code, "guest|${invite.sid}|$nonceG|$nonceH|${options.scopes}|${options.direction.wire}|${invite.pin}")

    private fun serverProof(invite: PhoneSyncInvite, nonceG: String, nonceH: String, grant: Pair<Int, PhoneSyncDirection>) =
        hmac(invite.code, "host|${invite.sid}|$nonceG|$nonceH|${grant.first}|${grant.second.wire}|${invite.pin}")

    private fun cleanName(value: String) = value.filter { it.isLetterOrDigit() || it in " .-_()" }
        .filter { !it.isISOControl() }.trim().take(40).ifEmpty { "Android" }

    private fun openServerIO(tls: SSLSocket): LinkFrames = LinkFrames(tls.inputStream, tls.outputStream)

    private fun openClientIO(tls: SSLSocket): LinkFrames = LinkFrames(tls.inputStream, tls.outputStream)

    /** Host side of challenge-response authentication. No library data is sent before this succeeds. */
    internal suspend fun hostAuthenticate(
        tls: SSLSocket, invite: PhoneSyncInvite, options: PhoneSyncOptions, deviceName: String,
        timing: PhoneSyncTiming, guard: PhoneSyncSessionGuard, clock: () -> Long = { System.currentTimeMillis() }
    ): Pair<LinkFrames, PhoneSyncGrant> = withContext(Dispatchers.IO) {
        guard.attach(tls)
        tls.tcpNoDelay = true
        tls.soTimeout = timing.authTimeoutMs
        tls.startHandshake()
        val io = openServerIO(tls)
        val nonceH = randomHex(32)
        io.send(JSONObject().put("kind", "phoneChallenge").put("v", 1).put("sid", invite.sid)
            .put("nonce", nonceH).put("exp", invite.expiresAt))
        val auth = io.receive()
        guard.check()
        if (auth.optString("kind") != "phoneAuth" || auth.optInt("v") != 1 || auth.text("sid") != invite.sid || auth.has("syncDirection")) {
            sendError(io, invite.sid, "protocol")
            throw SecurityException("认证帧不匹配")
        }
        val nonceG = auth.text("nonce")
        val scopes = (auth.opt("scopes") as? Int)?.takeIf { it in 0..ALL } ?: -1
        val dir = PhoneSyncDirection.fromWire(auth.optString("dir"))
        val name = auth.optString("name")
        val wireOptions = PhoneSyncOptions(scopes.coerceAtLeast(0), dir)
        val authClock = auth.optLong("clock", 0L)
        val valid = nonceG.isKey() && scopes >= 0 && dir != PhoneSyncDirection.NONE &&
            name.length <= 40 && name.none(Char::isISOControl) && kotlin.math.abs(clock() - authClock) <= CLOCK_TOLERANCE_MS &&
            proofMatches(invite.code, "guest|${invite.sid}|$nonceG|$nonceH|$scopes|${dir.wire}|${invite.pin}", auth.text("proof"))
        if (!valid) {
            sendError(io, invite.sid, "auth")
            throw SecurityException("对方身份验证失败")
        }
        guard.check()
        if (clock() > invite.expiresAt) {
            sendError(io, invite.sid, "expired")
            throw SocketTimeoutException("配对已过期")
        }
        val agreed = options.agree(wireOptions)
        if (agreed == null) {
            sendError(io, invite.sid, "no-overlap")
            throw PhoneSyncNoOverlap()
        }
        io.send(JSONObject().put("kind", "phoneReady").put("v", 1).put("sid", invite.sid)
            .put("scopes", agreed.first).put("dir", agreed.second.wire)
            .put("name", cleanName(deviceName))
            .put("proof", serverProof(invite, nonceG, nonceH, agreed)))
        val grant = PhoneSyncGrant(agreed.first, agreed.second, PhoneSyncRole.HOST)
        Pair(io, grant)
    }

    /** Guest handshake. Returns the verified TLS socket's frame stream and negotiated phone grant. */
    internal suspend fun clientHandshake(
        tls: SSLSocket, invite: PhoneSyncInvite, options: PhoneSyncOptions, deviceName: String,
        timing: PhoneSyncTiming, guard: PhoneSyncSessionGuard, clock: () -> Long = { System.currentTimeMillis() }
    ): Pair<LinkFrames, PhoneSyncGrant> = withContext(Dispatchers.IO) {
        guard.attach(tls)
        tls.soTimeout = timing.authTimeoutMs
        val io = openClientIO(tls)
        val challenge = io.receive()
        if (challenge.text("kind") != "phoneChallenge" || challenge.optInt("v") != 1 ||
            challenge.text("sid") != invite.sid || challenge.optLong("exp") != invite.expiresAt) {
            throw SecurityException("服务端挑战不匹配")
        }
        val nonceH = challenge.text("nonce")
        if (!nonceH.isKey()) throw SecurityException("无效挑战")
        guard.check()
        val nonceG = randomHex(32)
        val auth = JSONObject().put("kind", "phoneAuth").put("v", 1).put("sid", invite.sid)
            .put("nonce", nonceG).put("name", cleanName(deviceName))
            .put("scopes", options.scopes).put("dir", options.direction.wire)
            .put("clock", clock())
            .put("proof", clientProof(invite, nonceG, nonceH, options))
        io.send(auth)
        val ready = io.receive()
        if (ready.text("kind") == "phoneError") throw peerFailure(ready.text("code"))
        if (ready.text("kind") != "phoneReady" || ready.optInt("v") != 1 || ready.text("sid") != invite.sid || ready.has("syncDirection"))
            throw SecurityException("未完成认证")
        val scopes = ready.opt("scopes") as? Int ?: throw SecurityException("无效范围")
        val dir = PhoneSyncDirection.fromWire(ready.text("dir"))
        val agreed = scopes to dir
        if (scopes !in 1..options.scopes || dir == PhoneSyncDirection.NONE || !dir.subsetOf(options.direction) ||
            !proofMatches(invite.code, "host|${invite.sid}|$nonceG|$nonceH|$scopes|${dir.wire}|${invite.pin}", ready.text("proof"))) {
            throw SecurityException("服务端授权证明不匹配")
        }
        Pair(io, PhoneSyncGrant(scopes, dir, PhoneSyncRole.GUEST))
    }

    suspend fun runHost(
        server: SSLServerSocket, invite: PhoneSyncInvite, options: PhoneSyncOptions, deviceName: String,
        backend: PhoneSyncBackend, guard: PhoneSyncSessionGuard, cursors: PhoneSyncCursorLedger? = null,
        timing: PhoneSyncTiming = PhoneSyncTiming(), clock: () -> Long = { System.currentTimeMillis() },
        onProgress: (String) -> Unit = {}
    ): PhoneSyncReport = withContext(Dispatchers.IO) {
        guard.attach(server)
        var active: SSLSocket? = null
        try {
            var failures = 0
            while (guard.alive() && clock() <= invite.expiresAt) {
                guard.check()
                server.soTimeout = 500
                val accepted = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                val tls = if (accepted is SSLSocket) accepted else { runCatching { accepted.close() }; continue }
                active = tls
                guard.attach(tls)
                var authenticated = false
                try {
                    val (io, grant) = hostAuthenticate(tls, invite, options, deviceName, timing, guard, clock)
                    authenticated = true
                    cursors?.begin(invite.sid)
                    tls.soTimeout = timing.roundTimeoutMs
                    onProgress("已验证对方身份，正在核对数据")
                    val report = exchange(tls, io, grant, backend, guard, cursors, clock, onProgress)
                    guard.closeTransport()
                    active = null
                    return@withContext finishDeferredWork(backend, report, guard, cursors, invite.sid, clock, onProgress)
                } catch (cancel: CancellationException) {
                    runCatching { tls.close() }
                    throw cancel
                } catch (ex: Exception) {
                    runCatching { tls.close() }
                    if (authenticated || !guard.alive() || clock() > invite.expiresAt) throw ex
                    if (ex is PhoneSyncNoOverlap) {
                        onProgress("对方同步范围或方向与本机无交集，仍在等待新的配对")
                        continue
                    }
                    failures++
                    if (failures >= 3) throw UserProblem("配对验证多次失败，请重新生成二维码")
                    onProgress("忽略未通过身份验证的连接")
                }
            }
            guard.check()
            throw UserProblem("配对超时，二维码已失效，请重新生成")
        } catch (ex: Exception) {
            if (!guard.alive()) {
                guard.check()
            }
            throw ex
        } finally {
            active?.let { runCatching { it.close() } }
            runCatching { server.close() }
            guard.closeTransport()
        }
    }

    suspend fun runGuest(
        invite: PhoneSyncInvite, options: PhoneSyncOptions, deviceName: String,
        backend: PhoneSyncBackend, guard: PhoneSyncSessionGuard, cursors: PhoneSyncCursorLedger? = null,
        timing: PhoneSyncTiming = PhoneSyncTiming(), clock: () -> Long = { System.currentTimeMillis() },
        onProgress: (String) -> Unit = {}
    ): PhoneSyncReport = withContext(Dispatchers.IO) {
        val tls = PhoneSyncTls.clientSocket(invite, timing, guard)
        guard.attach(tls)
        try {
            val (io, grant) = clientHandshake(tls, invite, options, deviceName, timing, guard, clock)
            cursors?.begin(invite.sid)
            tls.soTimeout = timing.roundTimeoutMs
            onProgress("已建立加密通道，正在核对数据")
            val report = exchange(tls, io, grant, backend, guard, cursors, clock, onProgress)
            guard.closeTransport()
            finishDeferredWork(backend, report, guard, cursors, invite.sid, clock, onProgress)
        } catch (cancel: CancellationException) {
            runCatching { tls.close() }
            throw cancel
        } catch (ex: Exception) {
            runCatching { tls.close() }
            guard.check()
            throw ex
        } finally {
            guard.detach(tls)
            runCatching { tls.close() }
            guard.closeTransport()
        }
    }

    private suspend fun finishDeferredWork(
        backend: PhoneSyncBackend, report: PhoneSyncReport, guard: PhoneSyncSessionGuard,
        cursors: PhoneSyncCursorLedger?, sid: String, clock: () -> Long, onProgress: (String) -> Unit
    ): PhoneSyncReport {
        guard.check()
        currentCoroutineContext().ensureActive()
        onProgress("数据已核对，正在完成收尾…")
        val tailStart = System.currentTimeMillis()
        val tail = backend.finishDeferred { guard.check() }
        guard.check()
        val finalReport = if (tail != null) report.copy(
            applied = report.applied + tail.applied, deferred = tail.deferred,
            durationMs = report.durationMs + (System.currentTimeMillis() - tailStart)
        ) else report
        cursors?.finish(sid, JSONObject().put("sid", sid).put("at", clock())
            .put("applied", finalReport.applied).put("sent", finalReport.sent)
            .put("received", finalReport.received).put("deferred", finalReport.deferred))
        return finalReport
    }

    private suspend fun exchange(
        tls: SSLSocket, io: LinkFrames, grant: PhoneSyncGrant, backend: PhoneSyncBackend,
        guard: PhoneSyncSessionGuard, cursors: PhoneSyncCursorLedger?,
        clock: () -> Long, onProgress: (String) -> Unit
    ): PhoneSyncReport {
        backend.beginSession()
        val startedAt = System.currentTimeMillis()
        val sid = guard.sid
        var cursor = cursors?.load(sid).orEmpty()
        val now = clock()
        val snapshot = if (grant.send) backend.snapshot(grant.scopes)
            .asSequence()
            .filter { it.scope and grant.scopes != 0 && it.valid(grant.scopes, now) }
            .filter { it.json().toString().toByteArray(Charsets.UTF_8).size <= MAX_ROW_BYTES }
            .distinctBy { it.key }.toList()
        else emptyList()
        var applied = 0
        var deferred = 0
        var sent = 0
        var received = 0
        var round = 0
        try {
            while (round < MAX_ROUNDS) {
                round++
                guard.check()
                currentCoroutineContext().ensureActive()
                val page = if (grant.send) batchRows(snapshot, cursor) else SyncPage(emptyList(), 0)
                if (grant.role == PhoneSyncRole.GUEST) {
                    val guestEmpty = page.rows.isEmpty() && page.remaining == 0
                    io.send(JSONObject().put("kind", "psync").put("v", 1).put("sid", sid)
                        .put("seq", round).put("scopes", grant.scopes).put("dir", grant.direction.wire)
                        .put("clock", clock()).put("rows", JSONArray(page.rows.map { it.json() }))
                        .put("remaining", page.remaining).put("done", guestEmpty))
                    sent += page.rows.size
                    val reply = receive(io, sid, PhoneSyncFrame.PSYNC_ACK)
                    requireFrameHeader(reply, sid, round, grant)
                    val incoming = readIncomingRows(reply, grant, clock())
                    if (!guestEmpty && reply.optBoolean("done", false)) throw IOException("过早完成")
                    if (grant.receive && incoming.isNotEmpty()) {
                        val merged = backend.merge(incoming, grant.scopes) { guard.check() }
                        applied += merged.applied
                        deferred += merged.deferred
                    }
                    received += incoming.size
                    cursor = page.rows.lastOrNull()?.identity ?: cursor
                    cursors?.advance(sid, cursor)
                    val done = reply.optBoolean("done", false)
                    onProgress(if (done) "同步已完成，正在保存" else "双向核对中（第 $round 批）")
                    if (done) return PhoneSyncReport(applied, deferred, sent, received, round, System.currentTimeMillis() - startedAt)
                } else {
                    val frame = receive(io, sid, PhoneSyncFrame.PSYNC)
                    requireFrameHeader(frame, sid, round, grant)
                    if (frame.optLong("clock", 0L).let { kotlin.math.abs(clock() - it) > CLOCK_TOLERANCE_MS })
                        throw SecurityException("对方时钟偏差过大")
                    val remainingIn = frame.opt("remaining") as? Int ?: throw IOException("无效分页")
                    if (remainingIn !in 0..100_000) throw IOException("无效分页")
                    val guestDone = frame.opt("done") as? Boolean ?: throw IOException("无效完成标记")
                    val guestRowsJson = frame.getJSONArray("rows")
                    if (guestDone != (guestRowsJson.length() == 0 && remainingIn == 0))
                        throw SecurityException("分页完成标记不一致")
                    val guestRows = readIncomingRows(frame, grant, clock())
                    if (!grant.receive && guestRows.isNotEmpty()) throw SecurityException("对方发送了未授权的数据")
                    var localMerged = PhoneSyncMergeResult()
                    if (grant.receive && guestRows.isNotEmpty()) {
                        localMerged = backend.merge(guestRows, grant.scopes) { guard.check() }
                        applied += localMerged.applied
                        deferred += localMerged.deferred
                    }
                    received += guestRows.size
                    val hostPage = if (grant.send) batchRows(snapshot, cursor) else SyncPage(emptyList(), 0)
                    val hostEmpty = hostPage.rows.isEmpty() && hostPage.remaining == 0
                    val done = guestDone && hostEmpty
                    io.send(JSONObject().put("kind", "psyncAck").put("v", 1).put("sid", sid)
                        .put("seq", round).put("scopes", grant.scopes).put("dir", grant.direction.wire)
                        .put("rows", JSONArray(hostPage.rows.map { it.json() }))
                        .put("remaining", hostPage.remaining).put("done", done)
                        .put("merged", localMerged.applied).put("deferred", localMerged.deferred))
                    sent += hostPage.rows.size
                    cursor = hostPage.rows.lastOrNull()?.identity ?: cursor
                    cursors?.advance(sid, cursor)
                    onProgress(if (done) "同步已完成，正在保存" else "双向核对中（第 $round 批）")
                    if (done) return PhoneSyncReport(applied, deferred, sent, received, round, System.currentTimeMillis() - startedAt)
                }
            }
            throw IOException("同步批次超过上限")
        } catch (ex: Exception) {
            if (ex !is CancellationException) sendError(io, sid, if (ex is SecurityException) "auth" else "sync-failed")
            throw ex
        }
    }

    private enum class PhoneSyncFrame(val wire: String) { PSYNC("psync"), PSYNC_ACK("psyncAck") }

    private fun receive(io: LinkFrames, sid: String, expected: PhoneSyncFrame): JSONObject {
        val frame = io.receive()
        if (frame.optString("kind") == "phoneError") throw peerFailure(frame.text("code"))
        if (frame.text("kind") != expected.wire || frame.optInt("v") != 1 || frame.text("sid") != sid)
            throw SecurityException("收到非本会话的数据帧")
        return frame
    }

    private fun requireFrameHeader(frame: JSONObject, sid: String, round: Int, grant: PhoneSyncGrant) {
        if (frame.optInt("seq") != round || frame.optInt("scopes") != grant.scopes ||
            frame.text("dir") != grant.direction.wire || frame.has("syncDirection"))
            throw SecurityException("同步帧授权或序号不匹配")
    }

    private fun readIncomingRows(frame: JSONObject, grant: PhoneSyncGrant, now: Long): List<SyncRow> {
        val array = frame.getJSONArray("rows")
        if (array.length() > MAX_ROWS) throw IOException("单页记录过多")
        if (!grant.receive && array.length() > 0) throw SecurityException("收到未授权的写入记录")
        return (0 until array.length()).map { index ->
            val json = array.getJSONObject(index)
            val row = SyncRow.read(json)
            if (!row.valid(grant.scopes, now) || row.json().toString().toByteArray(Charsets.UTF_8).size > MAX_ROW_BYTES)
                throw SecurityException("记录不符合安全同步范围")
            row
        }
    }

    private fun sendError(io: LinkFrames, sid: String, code: String) {
        runCatching { io.send(JSONObject().put("kind", "phoneError").put("sid", sid).put("code", code.take(24))) }
    }

    private fun peerFailure(code: String): Exception = when (code) {
        "no-overlap" -> UserProblem("两端同步范围或方向没有交集，请调整同步范围或方向")
        "auth" -> SecurityException("手机双向认证未通过")
        "expired" -> UserProblem("配对二维码已过期，请重新生成")
        "cancelled" -> UserProblem("对方已取消本次同步")
        else -> UserProblem("对方未能完成本次同步，请重新配对后重试")
    }
}
