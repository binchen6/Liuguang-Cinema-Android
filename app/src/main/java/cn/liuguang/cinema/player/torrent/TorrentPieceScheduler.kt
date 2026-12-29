package cn.liuguang.cinema.player.torrent

import android.os.SystemClock
import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentHandle
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Event-driven piece scheduler with head+tail container index priority and a sliding
 * read-ahead window. No Thread.sleep polling and no SEQUENTIAL_DOWNLOAD flag. */
internal class TorrentPieceScheduler(
    private val handle: TorrentHandle,
    private val numFiles: Int,
    val pieceLength: Int,
    private val totalPieces: Int,
    val entries: Map<Int, TorrentMediaEntry>,
    val defaultIndex: Int
) {
    private val waitLock = ReentrantLock()
    private val pieceReady = waitLock.newCondition()
    private val scheduleLock = Any()
    @Volatile private var closed = false
    @Volatile private var activeIndex = -1
    @Volatile private var lastScheduledPiece = -1
    private val fileChannels = HashMap<Int, FileChannel>()

    companion object {
        private const val HEAD_PRIORITY_BYTES = 8L * 1024 * 1024
        private const val TAIL_PRIORITY_BYTES = 4L * 1024 * 1024
        private const val WINDOW_AHEAD_BYTES = 16L * 1024 * 1024
        private const val PIECE_WAIT_TIMEOUT_MS = 35_000L
    }

    fun onPieceFinished() {
        waitLock.withLock { pieceReady.signalAll() }
    }

    fun close() {
        closed = true
        waitLock.withLock {
            fileChannels.values.forEach { runCatching { it.close() } }
            fileChannels.clear()
            pieceReady.signalAll()
        }
    }

    fun focusFile(index: Int): TorrentMediaEntry? {
        if (closed || !handle.isValid) return null
        val entry = entries[index] ?: entries[defaultIndex] ?: return null
        synchronized(scheduleLock) {
            if (activeIndex != entry.index) {
                val previous = activeIndex
                activeIndex = entry.index
                lastScheduledPiece = -1
                if (previous >= 0) {
                    waitLock.withLock {
                        fileChannels.remove(previous)?.let { runCatching { it.close() } }
                    }
                }
                val priority = Array(numFiles) {
                    if (it == entry.index || entry.subtitles.any { s -> s.index == it }) Priority.DEFAULT
                    else Priority.IGNORE
                }
                runCatching { handle.prioritizeFiles(priority) }
                prioritizeHeadAndTail(entry)
                for (sub in entry.subtitles) {
                    prioritizeSubtitle(sub)
                }
            }
        }
        return entry
    }

    fun findSubtitle(fileIndex: Int): TorrentSubtitleEntry? {
        for (entry in entries.values) {
            entry.subtitles.firstOrNull { it.index == fileIndex }?.let { return it }
        }
        return null
    }

    private fun prioritizeSubtitle(sub: TorrentSubtitleEntry) {
        if (closed || !handle.isValid || totalPieces <= 0 || pieceLength <= 0 || sub.length <= 0L) return
        val firstPiece = (sub.offset / pieceLength).toInt().coerceIn(0, maxOf(0, totalPieces - 1))
        val lastPiece = ((sub.offset + sub.length - 1) / pieceLength).toInt().coerceIn(firstPiece, maxOf(0, totalPieces - 1))
        runCatching {
            for (p in firstPiece..lastPiece) if (!handle.havePiece(p)) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, 0)
            }
        }
    }

    fun readSubtitle(sub: TorrentSubtitleEntry, maxBytes: Int = 8 * 1024 * 1024): ByteArray {
        if (sub.length <= 0L || sub.length > maxBytes) throw IOException("Subtitle too large")
        if (pieceLength <= 0) throw IOException("Invalid piece length")
        prioritizeSubtitle(sub)
        val firstPiece = (sub.offset / pieceLength).toInt().coerceIn(0, maxOf(0, totalPieces - 1))
        val lastPiece = ((sub.offset + sub.length - 1) / pieceLength).toInt().coerceIn(firstPiece, maxOf(0, totalPieces - 1))
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        for (p in firstPiece..lastPiece) {
            while (!runCatching { handle.havePiece(p) }.getOrDefault(false)) {
                if (closed || !handle.isValid) throw IOException("Stream closed")
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) throw IOException("Subtitle timeout")
                waitLock.withLock {
                    if (closed) throw IOException("Stream closed")
                    if (!runCatching { handle.havePiece(p) }.getOrDefault(false)) {
                        try {
                            pieceReady.await(minOf(remaining, 250L), TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            throw InterruptedIOException()
                        }
                    }
                }
            }
        }
        return RandomAccessFile(sub.file, "r").use { raf ->
            val len = sub.length.toInt()
            val out = ByteArray(len)
            raf.readFully(out)
            out
        }
    }

    private fun pieceRange(entry: TorrentMediaEntry, startOffset: Long, endOffsetInclusive: Long): IntRange {
        if (pieceLength <= 0 || totalPieces <= 0) return 0..0
        val clampedStart = startOffset.coerceIn(0L, maxOf(0L, entry.length - 1))
        val clampedEnd = endOffsetInclusive.coerceIn(clampedStart, maxOf(0L, entry.length - 1))
        val firstPiece = ((entry.offset + clampedStart) / pieceLength).toInt().coerceIn(0, maxOf(0, totalPieces - 1))
        val lastPiece = ((entry.offset + clampedEnd) / pieceLength).toInt().coerceIn(firstPiece, maxOf(0, totalPieces - 1))
        return firstPiece..lastPiece
    }

    private fun prioritizeHeadAndTail(entry: TorrentMediaEntry) {
        if (closed || !handle.isValid || totalPieces <= 0 || pieceLength <= 0) return
        val head = pieceRange(entry, 0L, HEAD_PRIORITY_BYTES - 1)
        val tailStart = maxOf(0L, entry.length - TAIL_PRIORITY_BYTES)
        val tail = pieceRange(entry, tailStart, entry.length - 1)
        runCatching {
            for (p in head) if (!handle.havePiece(p)) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, ((p - head.first) * 50).coerceAtMost(2000))
            }
            for (p in tail) if (!handle.havePiece(p)) {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, 500)
            }
        }
    }

    private fun scheduleWindow(entry: TorrentMediaEntry, position: Long) {
        if (closed || !handle.isValid || totalPieces <= 0 || pieceLength <= 0) return
        val first = ((entry.offset + position) / pieceLength).toInt().coerceIn(0, maxOf(0, totalPieces - 1))
        synchronized(scheduleLock) {
            if (first == lastScheduledPiece) return
            lastScheduledPiece = first
            val window = pieceRange(entry, position, position + WINDOW_AHEAD_BYTES)
            runCatching {
                if (!handle.havePiece(first)) {
                    handle.piecePriority(first, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(first, 0)
                }
                var delayMs = 100
                for (p in (first + 1)..window.last) {
                    if (!handle.havePiece(p)) {
                        handle.piecePriority(p, Priority.SIX)
                        handle.setPieceDeadline(p, delayMs)
                        delayMs = (delayMs + 120).coerceAtMost(5000)
                    }
                }
            }
        }
    }

    fun bufferedPercent(index: Int = activeIndex): Int {
        val entry = entries[index] ?: entries[defaultIndex] ?: return 0
        if (closed || !handle.isValid || entry.length <= 0L) return 0
        val progress = runCatching { handle.fileProgress() }.getOrNull() ?: return 0
        if (entry.index !in progress.indices) return 0
        return ((progress[entry.index].coerceIn(0L, entry.length) * 100L) / entry.length).toInt().coerceIn(0, 100)
    }

    private fun channelFor(entry: TorrentMediaEntry): FileChannel {
        waitLock.withLock {
            if (closed) throw IOException("Stream closed")
            fileChannels[entry.index]?.takeIf { it.isOpen }?.let { return it }
            val channel = RandomAccessFile(entry.file, "r").channel
            fileChannels[entry.index] = channel
            return channel
        }
    }

    fun read(entry: TorrentMediaEntry, position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (pieceLength <= 0) throw IOException("Invalid piece length")
        if (position >= entry.length) return -1
        val cursor = entry.offset + position
        val piece = (cursor / pieceLength).toInt()
        val cap = minOf(length.toLong(), entry.length - position, pieceLength - cursor % pieceLength).toInt()
        if (cap <= 0) return -1
        scheduleWindow(entry, position)
        val deadline = SystemClock.elapsedRealtime() + PIECE_WAIT_TIMEOUT_MS
        while (true) {
            if (closed || !handle.isValid) throw IOException("Stream closed")
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val hasPiece = runCatching { handle.havePiece(piece) }.getOrDefault(false)
            val ready = hasPiece && entry.file.exists() && entry.file.length() >= position + cap
            if (ready) break
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) throw IOException("Piece timeout")
            if (!hasPiece) runCatching { handle.setPieceDeadline(piece, 0) }
            waitLock.withLock {
                if (closed) throw IOException("Stream closed")
                val waitMs = if (hasPiece) minOf(remaining, 25L) else minOf(remaining, 250L)
                try {
                    pieceReady.await(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    throw InterruptedIOException()
                }
            }
        }
        val channel = channelFor(entry)
        val bb = ByteBuffer.wrap(buffer, offset, cap)
        var total = 0
        while (total < cap) {
            val n = channel.read(bb, position + total)
            if (n < 0) {
                if (total == 0) throw EOFException("Unexpected EOF")
                break
            }
            total += n
        }
        return total
    }
}
