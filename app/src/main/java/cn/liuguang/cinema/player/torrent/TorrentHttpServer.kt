package cn.liuguang.cinema.player.torrent

import cn.liuguang.cinema.data.LocalHttpRequest
import cn.liuguang.cinema.player.CloudRangeRequest
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Loopback HTTP/1.1 Range server so BOTH ExoPlayer and IJK (FFmpeg) can stream
 * torrent media files seamlessly with random seeking and random per-session tokens. */
internal class TorrentHttpServer {
    private class Route(val scheduler: TorrentPieceScheduler, val onAdopted: () -> Unit)
    private val routes = ConcurrentHashMap<String, Route>()
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val pool = ThreadPoolExecutor(
        0, 16, 30L, TimeUnit.SECONDS, SynchronousQueue()
    ) { r -> Thread(r, "torrent-http").apply { isDaemon = true } }
    @Volatile private var socket: ServerSocket? = null
    val port: Int get() = socket?.localPort ?: 0

    @Synchronized fun start(): Int {
        socket?.let { if (!it.isClosed) return it.localPort }
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        socket = server
        Thread({
            while (socket === server && !server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                activeSockets.add(client)
                try {
                    pool.execute {
                        try {
                            handle(client)
                        } finally {
                            activeSockets.remove(client)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    activeSockets.remove(client)
                    runCatching {
                        client.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        client.getOutputStream().flush()
                    }
                    runCatching { client.close() }
                } catch (_: Throwable) {
                    activeSockets.remove(client)
                    runCatching { client.close() }
                }
            }
        }, "torrent-http-accept").apply { isDaemon = true }.start()
        return server.localPort
    }

    @Synchronized fun stop() {
        val server = socket
        socket = null
        runCatching { server?.close() }
        routes.clear()
        val snapshot = activeSockets.toList()
        activeSockets.clear()
        snapshot.forEach { runCatching { it.close() } }
    }

    fun register(scheduler: TorrentPieceScheduler, onAdopted: () -> Unit = {}): String {
        start()
        val token = UUID.randomUUID().toString().replace("-", "")
        routes[token] = Route(scheduler, onAdopted)
        return token
    }

    fun unregister(token: String) {
        routes.remove(token)
    }

    fun urlFor(token: String, entry: TorrentMediaEntry): String {
        val safeName = URLEncoder.encode(entry.name.take(80), "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$port/torrent/$token/${entry.index}/$safeName"
    }

    fun subtitleUrlFor(token: String, sub: TorrentSubtitleEntry): String {
        val safeName = URLEncoder.encode(sub.name.take(80), "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$port/torrent/$token/sub/${sub.index}/$safeName"
    }

    private fun handle(client: Socket) {
        client.use { conn ->
            conn.soTimeout = 15_000
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream(), 64 * 1024)
            fun sendError(code: Int, label: String, contentRange: String? = null) {
                val sb = StringBuilder("HTTP/1.1 $code $label\r\nContent-Type: text/plain\r\nContent-Length: 0\r\n")
                if (contentRange != null) sb.append("Content-Range: $contentRange\r\n")
                sb.append("Connection: close\r\n\r\n")
                runCatching {
                    output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                }
            }
            val request = LocalHttpRequest.read(input) ?: return sendError(400, "Bad Request")
            if (request.method != "GET" && request.method != "HEAD") return sendError(405, "Method Not Allowed")
            val path = request.target.substringBefore('?')
            if (!path.startsWith("/torrent/")) return sendError(404, "Not Found")
            val segments = path.removePrefix("/torrent/").split('/')
            val token = segments.getOrNull(0).orEmpty()
            val route = routes[token] ?: return sendError(404, "Not Found")
            val scheduler = route.scheduler
            if (segments.getOrNull(1) == "sub") {
                val subIndex = segments.getOrNull(2)?.toIntOrNull() ?: return sendError(400, "Bad Request")
                val sub = scheduler.findSubtitle(subIndex) ?: return sendError(404, "Not Found")
                val bytes = try {
                    scheduler.readSubtitle(sub)
                } catch (_: IOException) {
                    return sendError(504, "Gateway Timeout")
                }
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                output.write(header.toByteArray(Charsets.ISO_8859_1))
                if (request.method != "HEAD") output.write(bytes)
                output.flush()
                return
            }
            val fileIndex = segments.getOrNull(1)?.toIntOrNull() ?: return sendError(400, "Bad Request")
            route.onAdopted()
            val entry = scheduler.focusFile(fileIndex) ?: return sendError(404, "Not Found")
            val total = entry.length
            val range = request.range?.let {
                CloudRangeRequest.parse(it) ?: return sendError(416, "Range Not Satisfiable", "bytes */$total")
            }
            val resolved = if (range == null) null else (range.resolve(total) ?: return sendError(416, "Range Not Satisfiable", "bytes */$total"))
            val start = resolved?.first ?: 0L
            val length = resolved?.length ?: total
            val status = if (resolved == null) "200 OK" else "206 Partial Content"
            val mime = TorrentFileCatalog.mimeFor(entry.name)
            val header = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $mime\r\n")
                append("Content-Length: $length\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (resolved != null) append("Content-Range: ${resolved.contentRange}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            if (request.method == "HEAD" || length == 0L) return

            conn.soTimeout = 0
            val worker = Thread.currentThread()
            val closedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
            val watcher = Thread {
                try {
                    while (!closedFlag.get() && !conn.isClosed) {
                        val b = input.read()
                        if (b < 0) break
                    }
                } catch (_: IOException) {
                    // Socket closed by player during seek/teardown.
                } finally {
                    if (closedFlag.compareAndSet(false, true)) worker.interrupt()
                }
            }.apply { isDaemon = true; name = "torrent-disconnect" }
            watcher.start()
            val buf = ByteArray(64 * 1024)
            var pos = start
            var left = length
            try {
                while (left > 0L) {
                    val toRead = minOf(left, buf.size.toLong()).toInt()
                    val n = scheduler.read(entry, pos, buf, 0, toRead)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    pos += n
                    left -= n
                }
                output.flush()
            } catch (_: IOException) {
                // Client disconnected or stream closed during seek/teardown.
            } finally {
                closedFlag.set(true)
                runCatching { watcher.interrupt() }
                Thread.interrupted()
            }
        }
    }
}
