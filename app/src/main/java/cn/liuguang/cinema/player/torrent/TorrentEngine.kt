@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player.torrent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.remove_flags_t
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class MagnetProgress(
    val phase: String,
    val peers: Int = 0,
    val seeds: Int = 0,
    val downloadRateBps: Long = 0L,
    val metadataReady: Boolean = false,
    val bufferedPercent: Int = 0
)

/** Warm singleton BitTorrent engine using libtorrent4j with POSIX disk I/O (safe on 32-bit ARM),
 * persisted DHT state, event-driven alerts, BT v1/v2/hybrid support, metadata disk cache,
 * and a loopback HTTP/1.1 Range server so both EXO and IJK stream natively. */
internal object TorrentEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpServer = TorrentHttpServer()
    private val sessionLock = Any()
    @Volatile private var session: SessionManager? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var live: Stream? = null
    @Volatile private var previous: Stream? = null
    private val pendingMetadata = ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableDeferred<TorrentHandle>>>()
    private val activeSchedulers = ConcurrentHashMap<String, TorrentPieceScheduler>()
    private val dirNamePattern = Regex("""^p2p-[0-9a-f-]{36}$""")
    private val localHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false)
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
    }
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var idleShutdownJob: Job? = null
    private val removalLock = Any()

    private val _progress = MutableStateFlow<MagnetProgress?>(null)
    val progress: StateFlow<MagnetProgress?> = _progress.asStateFlow()

    private val alertListener = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.METADATA_RECEIVED.swig(),
            AlertType.ADD_TORRENT.swig(),
            AlertType.PIECE_FINISHED.swig()
        )

        override fun alert(alert: Alert<*>) {
            when (alert) {
                is MetadataReceivedAlert -> {
                    val h = alert.handle()
                    if (h != null && h.isValid && h.torrentFile()?.isValid == true) {
                        val legacy = runCatching { h.infoHash().toHex().lowercase() }.getOrDefault("")
                        val v2 = runCatching {
                            val ih = h.swig().info_hashes()
                            if (ih.has_v2()) ih.getV2().to_hex().lowercase() else ""
                        }.getOrDefault("")
                        if (legacy.isNotEmpty()) pendingMetadata.remove(legacy)?.forEach { it.complete(h) }
                        if (v2.isNotEmpty()) pendingMetadata.remove(v2)?.forEach { it.complete(h) }
                    }
                }
                is PieceFinishedAlert -> {
                    val key = alert.handle()?.infoHash()?.toHex()?.lowercase() ?: return
                    activeSchedulers[key]?.onPieceFinished()
                }
                else -> Unit
            }
        }
    }

    fun sharedLoopbackClient(): okhttp3.OkHttpClient = localHttpClient

    private fun dhtStateFile(cacheDir: File): File = File(cacheDir, "torrent/dht.state").apply {
        parentFile?.mkdirs()
    }

    private fun buildSettings(): SettingsPack {
        val settings = SettingsPack()
            .setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
            .setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
            .setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
            .setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(), true)
            .setInteger(settings_pack.int_types.connections_limit.swigValue(), 200)
            .setInteger(settings_pack.int_types.active_downloads.swigValue(), 4)
            .setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), TrackerCatalog.DHT_ROUTERS)
        settings.setEnableDht(true)
        return settings
    }

    private fun ensureSession(context: Context): SessionManager {
        idleShutdownJob?.cancel()
        idleShutdownJob = null
        val ctx = context.applicationContext
        appContext = ctx
        session?.let { if (it.isRunning) return it }
        synchronized(sessionLock) {
            session?.let { if (it.isRunning) return it }
            val manager = try {
                SessionManager()
            } catch (_: LinkageError) {
                throw UserProblem("设备不支持此磁力播放组件")
            }
            val settings = buildSettings()
            val params = SessionParams(settings)
            // CRITICAL: prevents mmap OOM / SIGBUS crashes on 32-bit ARM Android.
            params.setPosixDiskIO()
            manager.addListener(alertListener)
            val stateFile = dhtStateFile(ctx.cacheDir)
            if (stateFile.isFile && stateFile.length() in 8L..256 * 1024L) {
                runCatching {
                    val vec = Vectors.bytes2byte_vector(stateFile.readBytes())
                    val node = org.libtorrent4j.swig.bdecode_node()
                    val ec = org.libtorrent4j.swig.error_code()
                    if (org.libtorrent4j.swig.bdecode_node.bdecode(vec, node, ec) == 0) {
                        val restored = org.libtorrent4j.swig.session_params.read_session_params(node)
                        val restoredParams = SessionParams(restored).apply {
                            setSettings(settings)
                            setPosixDiskIO()
                        }
                        manager.start(restoredParams)
                    }
                }
            }
            if (!manager.isRunning) manager.start(params)
            registerNetworkCallback(ctx)
            session = manager
            return manager
        }
    }

    private fun scheduleIdleShutdown() {
        idleShutdownJob?.cancel()
        idleShutdownJob = scope.launch {
            delay(60_000L)
            val empty = synchronized(this@TorrentEngine) { activeOpens.get() == 0 && live == null && previous == null }
            if (!empty) return@launch
            saveDhtState()
            synchronized(sessionLock) {
                if (synchronized(this@TorrentEngine) { activeOpens.get() > 0 || live != null || previous != null }) return@launch
                val s = session
                session = null
                runCatching { s?.stop() }
                unregisterNetworkCallback()
                httpServer.stop()
            }
        }
    }

    private val activeOpens = java.util.concurrent.atomic.AtomicInteger(0)

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        networkCallbackRegistered = false
        runCatching {
            val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    private fun registerNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runCatching { session?.reopenNetworkSockets() }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
            networkCallbackRegistered = true
        }
    }

    private fun saveDhtState() {
        val ctx = appContext ?: return
        val mgr = session ?: return
        runCatching {
            val state = mgr.saveState()
            if (state != null && state.size in 8..256 * 1024) {
                dhtStateFile(ctx.cacheDir).writeBytes(state)
            }
        }
    }

    private fun erase(cacheDir: File, root: File) {
        if (!dirNamePattern.matches(root.name)) return
        // Android maps /data/data -> /data/user/0; compare canonical parent against cacheDir.canonicalFile.
        val parentCanon = runCatching { root.canonicalFile.parentFile }.getOrNull() ?: return
        val cacheCanon = runCatching { cacheDir.canonicalFile }.getOrNull() ?: return
        if (parentCanon != cacheCanon) return
        fun drop(file: File) {
            if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) file.listFiles()?.forEach(::drop)
            file.delete()
        }
        runCatching { drop(root) }
    }

    suspend fun openMagnet(
        context: Context,
        raw: String,
        preferredTitle: String = "",
        preferredPicture: String = "",
        episodeHint: String = ""
    ): Playback = withContext(Dispatchers.IO) {
        val parsed = TorrentInputParser.parseDetailed(raw)
        val cachedBytes = TorrentMetadataCache.get(context.cacheDir, parsed.cacheKey)
        val cachedInfo = cachedBytes?.let { runCatching { TorrentInfo.bdecode(it) }.getOrNull()?.takeIf { t -> t.isValid } }
        if (cachedInfo != null) {
            return@withContext openWithInfo(
                context = context,
                info = cachedInfo,
                trackers = TrackerCatalog.merge(parsed.trackers),
                selectedIndices = parsed.selectedIndices,
                preferredTitle = preferredTitle.ifBlank { parsed.displayName },
                preferredPicture = preferredPicture,
                episodeHint = episodeHint
            )
        }
        val manager = ensureSession(context)
        val directory = File(context.cacheDir, "p2p-" + UUID.randomUUID())
        if (!directory.mkdir()) throw UserProblem("无法创建临时缓存")
        var published = false
        var handle: TorrentHandle? = null
        val key = parsed.cacheKey
        val metadataWaiter = CompletableDeferred<TorrentHandle>()
        pendingMetadata.compute(key) { _, existing ->
            (existing ?: CopyOnWriteArrayList()).apply { add(metadataWaiter) }
        }
        val enriched = buildString {
            append(parsed.canonical)
            for (tr in TrackerCatalog.PUBLIC_TRACKERS) {
                if (tr !in parsed.trackers) append("&tr=").append(java.net.URLEncoder.encode(tr, "UTF-8"))
            }
        }
        try {
            _progress.value = MagnetProgress(phase = "正在连接节点并获取元数据…")
            manager.download(enriched, directory, TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            val deadline = SystemClock.elapsedRealtime() + 80_000L
            var info: TorrentInfo? = null
            while (info == null && SystemClock.elapsedRealtime() < deadline) {
                currentCoroutineContext().ensureActive()
                val signaled = withTimeoutOrNull(450L) { metadataWaiter.await() }
                if (signaled != null && signaled.isValid) {
                    handle = signaled
                    info = signaled.torrentFile()?.takeIf { it.isValid }
                }
                if (info == null) {
                    val found = if (parsed.v1Hex.isNotEmpty()) {
                        manager.find(Sha1Hash.parseHex(parsed.v1Hex))
                    } else if (parsed.v2Hex.isNotEmpty()) {
                        runCatching { manager.find(org.libtorrent4j.Sha1Hash.parseHex(parsed.v2Hex.take(40))) }.getOrNull()
                    } else null
                    if (found != null && found.isValid) {
                        handle = found
                        val st = runCatching { found.status() }.getOrNull()
                        _progress.value = MagnetProgress(
                            phase = "正在获取元数据…",
                            peers = st?.numPeers() ?: 0,
                            seeds = st?.numSeeds() ?: 0,
                            downloadRateBps = st?.downloadRate()?.toLong() ?: 0L,
                            metadataReady = false
                        )
                        info = found.torrentFile()?.takeIf { it.isValid }
                    }
                }
            }
            val meta = info ?: throw UserProblem("没有收到资源信息，可能没有在线节点")
            val torrent = handle ?: throw UserProblem("节点已断开")
            runCatching {
                val atp = AddTorrentParams().apply { setTorrentInfo(meta) }
                val buf = org.libtorrent4j.swig.libtorrent.write_torrent_file_buf_ex(atp.swig())
                val bytes = Vectors.byte_vector2bytes(buf)
                TorrentMetadataCache.put(context.cacheDir, key, bytes)
            }
            val result = buildPlayback(
                context = context,
                manager = manager,
                torrent = torrent,
                meta = meta,
                directory = directory,
                selectedIndices = parsed.selectedIndices,
                preferredTitle = preferredTitle.ifBlank { parsed.displayName },
                preferredPicture = preferredPicture,
                episodeHint = episodeHint
            )
            published = true
            saveDhtState()
            result
        } finally {
            pendingMetadata.compute(key) { _, existing ->
                if (existing == null) null
                else {
                    existing.remove(metadataWaiter)
                    if (existing.isEmpty()) null else existing
                }
            }
            if (!published) {
                handle?.let { h -> runCatching { if (h.isValid) manager.remove(h, remove_flags_t()) } }
                erase(context.cacheDir, directory)
                _progress.value = null
            }
        }
    }

    suspend fun openTorrentBytes(
        context: Context,
        bytes: ByteArray,
        preferredTitle: String = "",
        preferredPicture: String = "",
        episodeHint: String = ""
    ): Playback = withContext(Dispatchers.IO) {
        if (bytes.size !in 32..8 * 1024 * 1024) throw UserProblem("种子文件无效或过大")
        val info = runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid }
            ?: throw UserProblem("无法解析种子文件")
        openWithInfo(
            context = context,
            info = info,
            trackers = TrackerCatalog.PUBLIC_TRACKERS,
            selectedIndices = emptySet(),
            preferredTitle = preferredTitle,
            preferredPicture = preferredPicture,
            episodeHint = episodeHint
        )
    }

    suspend fun openTorrentUrl(
        context: Context,
        url: String,
        preferredTitle: String = "",
        preferredPicture: String = "",
        episodeHint: String = ""
    ): Playback = withContext(Dispatchers.IO) {
        val normalized = TorrentInputParser.normalizeRaw(url)
        if (!TorrentInputParser.isSafeHttpSource(normalized)) throw UserProblem("不支持的种子链接")
        val res = Net.read(normalized, limit = 8 * 1024 * 1024, publicOnly = true, timeoutSeconds = 15)
        if (res.code !in 200..299) throw UserProblem("下载种子文件失败 (${res.code})")
        openTorrentBytes(context, res.bytes, preferredTitle, preferredPicture, episodeHint)
    }

    private fun retireSameHashSync(hashKey: String) {
        val victims = mutableListOf<Stream>()
        synchronized(this) {
            if (live?.hashKey == hashKey) { victims += live!!; live = null }
            if (previous?.hashKey == hashKey) { victims += previous!!; previous = null }
        }
        victims.forEach { it.stopSync() }
    }

    fun isOwnSubtitleUrl(raw: String): Boolean {
        val port = httpServer.port
        if (port <= 0) return false
        return raw.startsWith("http://127.0.0.1:$port/torrent/") && "/sub/" in raw
    }

    fun readOwnSubtitle(raw: String, limit: Int): ByteArray {
        check(isOwnSubtitleUrl(raw)) { "Invalid torrent subtitle URL" }
        val conn = (java.net.URL(raw).openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 15000
            instanceFollowRedirects = false
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw UserProblem("读取磁力字幕失败 ($code)")
            conn.inputStream.use { it.bounded(limit) }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun openWithInfo(
        context: Context,
        info: TorrentInfo,
        trackers: List<String>,
        selectedIndices: Set<Int>,
        preferredTitle: String,
        preferredPicture: String,
        episodeHint: String
    ): Playback {
        activeOpens.incrementAndGet()
        try {
            val hashKey = info.infoHash().toHex().lowercase()
            retireSameHashSync(hashKey)
            val manager = ensureSession(context)
            val directory = File(context.cacheDir, "p2p-" + UUID.randomUUID())
            if (!directory.mkdir()) throw UserProblem("无法创建临时缓存")
            var published = false
            var handle: TorrentHandle? = null
            try {
                val priority = Array(info.files().numFiles()) { Priority.IGNORE }
                synchronized(removalLock) {
                    manager.find(info.infoHash())?.takeIf { it.isValid }?.let { stale ->
                        runCatching { manager.remove(stale, remove_flags_t()) }
                    }
                    manager.download(info, directory, null, priority, emptyList(), TorrentFlags.DEFAULT_DONT_DOWNLOAD)
                }
                val deadline = SystemClock.elapsedRealtime() + 5_000L
                while (handle == null && SystemClock.elapsedRealtime() < deadline) {
                    val found = manager.find(info.infoHash())
                    if (found != null && found.isValid) handle = found else delay(50)
                }
                val torrent = handle ?: throw UserProblem("无法添加种子任务")
                runCatching {
                    for (tr in trackers) torrent.addTracker(AnnounceEntry(tr))
                }
                val result = buildPlayback(
                    context = context,
                    manager = manager,
                    torrent = torrent,
                    meta = info,
                    directory = directory,
                    selectedIndices = selectedIndices,
                    preferredTitle = preferredTitle,
                    preferredPicture = preferredPicture,
                    episodeHint = episodeHint
                )
                published = true
                return result
            } finally {
                if (!published) {
                    handle?.let { h ->
                        synchronized(removalLock) { runCatching { if (h.isValid) manager.remove(h, remove_flags_t()) } }
                    }
                    erase(context.cacheDir, directory)
                    if (synchronized(this) { live == null && previous == null }) scheduleIdleShutdown()
                }
            }
        } finally {
            activeOpens.decrementAndGet()
        }
    }

    private suspend fun buildPlayback(
        context: Context,
        manager: SessionManager,
        torrent: TorrentHandle,
        meta: TorrentInfo,
        directory: File,
        selectedIndices: Set<Int>,
        preferredTitle: String,
        preferredPicture: String,
        episodeHint: String
    ): Playback {
        val (entries, defaultPos) = TorrentFileCatalog.inspect(meta, directory, selectedIndices, episodeHint)
        val defaultEntry = entries[defaultPos]
        if (defaultEntry.length > directory.usableSpace - 256L * 1024 * 1024) {
            throw UserProblem("本机剩余空间不足以缓存所选媒体")
        }
        val entryMap = entries.associateBy { it.index }
        val scheduler = TorrentPieceScheduler(
            handle = torrent,
            numFiles = meta.files().numFiles(),
            pieceLength = meta.pieceLength(),
            totalPieces = meta.numPieces(),
            entries = entryMap,
            defaultIndex = defaultEntry.index
        )
        val hashKey = torrent.infoHash().toHex().lowercase()
        activeSchedulers[hashKey] = scheduler
        scheduler.focusFile(defaultEntry.index)
        lateinit var stream: Stream
        val httpToken = httpServer.register(scheduler) {
            var retire: Stream? = null
            synchronized(this@TorrentEngine) {
                stream.adopted = true
                val old = previous
                if (old != null && old !== stream) {
                    previous = null
                    retire = old
                }
            }
            retire?.stopAsync()
        }
        currentCoroutineContext().ensureActive()

        val episodes = entries.map { entry ->
            Episode(entry.name, httpServer.urlFor(httpToken, entry))
        }
        val title = preferredTitle.ifBlank {
            meta.name()?.takeIf { it.isNotBlank() } ?: defaultEntry.name
        }
        val film = Film(
            id = directory.name,
            site = "ephemeral:magnet",
            name = title,
            picture = preferredPicture,
            remark = if (episodes.size > 1) "磁力 · ${episodes.size} 个文件" else "磁力播放",
            lines = listOf(Line("磁力文件", episodes))
        )
        stream = Stream(context.cacheDir, manager, torrent, hashKey, directory, scheduler, httpToken)
        stream.startTelemetry { p -> _progress.value = p }
        val drop = ArrayList<Stream>()
        synchronized(this) {
            val old = live
            val oldPrev = previous
            val keep: Stream?
            if (old != null && old.adopted) {
                keep = old
                oldPrev?.let(drop::add)
            } else {
                keep = oldPrev
                old?.let(drop::add)
            }
            live = stream
            previous = keep
        }
        drop.forEach { it.stopAsync() }
        val subUrl = defaultEntry.subtitles.firstOrNull()?.let { httpServer.subtitleUrlFor(httpToken, it) }.orEmpty()
        return Playback(
            film = film,
            line = 0,
            index = defaultPos,
            audio = defaultEntry.audio,
            subtitle = subUrl
        )
    }

    fun close(id: String) {
        val target = synchronized(this) {
            val cur = live
            val old = previous
            when {
                cur?.directory?.name == id -> {
                    live = old
                    previous = null
                    cur
                }
                old?.directory?.name == id -> {
                    previous = null
                    old
                }
                else -> null
            }
        }
        target?.stopAsync()
    }

    fun clearStale(context: Context) {
        scope.launch {
            val keep = synchronized(this@TorrentEngine) { setOfNotNull(live?.directory?.name, previous?.directory?.name) }
            context.cacheDir.listFiles()?.filter { it.name.startsWith("p2p-") && it.name !in keep }?.forEach {
                erase(context.cacheDir, it)
            }
        }
    }

    fun source(id: String) = DataSource.Factory { Reader(id) }

    private class Stream(
        val cacheDir: File,
        val manager: SessionManager,
        val torrent: TorrentHandle,
        val hashKey: String,
        val directory: File,
        val scheduler: TorrentPieceScheduler,
        val httpToken: String
    ) {
        @Volatile var adopted = false
        @Volatile private var closed = false
        private var telemetryJob: Job? = null

        fun startTelemetry(onUpdate: (MagnetProgress) -> Unit) {
            telemetryJob = scope.launch {
                while (!closed && isActive) {
                    val st = runCatching { torrent.status() }.getOrNull()
                    onUpdate(
                        MagnetProgress(
                            phase = if (st?.numSeeds() ?: 0 > 0) "正在高速缓冲" else "正在连接节点",
                            peers = st?.numPeers() ?: 0,
                            seeds = st?.numSeeds() ?: 0,
                            downloadRateBps = st?.downloadRate()?.toLong() ?: 0L,
                            metadataReady = true,
                            bufferedPercent = scheduler.bufferedPercent()
                        )
                    )
                    delay(1000L)
                }
            }
        }

        fun stopSync() {
            if (closed) return
            closed = true
            telemetryJob?.cancel()
            activeSchedulers.remove(hashKey, scheduler)
            httpServer.unregister(httpToken)
            scheduler.close()
            synchronized(removalLock) {
                runCatching {
                    if (torrent.isValid) manager.remove(torrent, remove_flags_t())
                }
                erase(cacheDir, directory)
            }
            saveDhtState()
        }

        fun stopAsync() {
            if (closed) return
            closed = true
            telemetryJob?.cancel()
            activeSchedulers.remove(hashKey, scheduler)
            httpServer.unregister(httpToken)
            scheduler.close()
            if (synchronized(this@TorrentEngine) { live == null && previous == null }) {
                _progress.value = null
                scheduleIdleShutdown()
            }
            scope.launch {
                synchronized(removalLock) {
                    runCatching {
                        if (torrent.isValid) manager.remove(torrent, remove_flags_t())
                    }
                    erase(cacheDir, directory)
                }
                saveDhtState()
            }
        }
    }

    private class Reader(private val id: String) : BaseDataSource(true) {
        private var stream: Stream? = null
        private var entry: TorrentMediaEntry? = null
        private var uri: Uri? = null
        private var position = 0L
        private var remaining = 0L

        override fun getUri() = uri

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            var retire: Stream? = null
            val item = synchronized(this@TorrentEngine) {
                val active = live?.takeIf { it.directory.name == id } ?: throw IOException("No active stream")
                active.adopted = true
                val old = previous
                if (old != null && old !== active) {
                    previous = null
                    retire = old
                }
                active
            }
            retire?.stopAsync()
            val requestedIndex = dataSpec.uri.pathSegments.getOrNull(1)?.toIntOrNull()
                ?: dataSpec.uri.pathSegments.getOrNull(2)?.toIntOrNull()
                ?: item.scheduler.defaultIndex
            val target = item.scheduler.focusFile(requestedIndex) ?: throw IOException("File unavailable")
            position = dataSpec.position
            if (position > target.length) throw java.io.EOFException()
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) target.length - position
            else minOf(target.length - position, dataSpec.length)
            uri = dataSpec.uri
            stream = item
            entry = target
            transferStarted(dataSpec)
            return remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val input = stream ?: throw IOException("Stream closed")
            val target = entry ?: throw IOException("Stream closed")
            val n = input.scheduler.read(target, position, buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (n <= 0) return C.RESULT_END_OF_INPUT
            position += n
            remaining -= n
            bytesTransferred(n)
            return n
        }

        override fun close() {
            uri = null
            entry = null
            if (stream != null) {
                stream = null
                transferEnded()
            }
        }
    }
}
