@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.Episode
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.Line
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.player.Mp3VideoOverride
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Verifies automatic lossless video-container detection for disguised music-extension files
 * on a real device using a tiny loopback HTTP server serving an existing H.264/AAC MP4 fixture
 * under .mp3 and .flac paths with audio Content-Type headers. No account or internet access. */
class Mp3VideoOverrideDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val store get() = CinemaData.vault
    private val service get() = requireNotNull(PlaybackService.instance.value)
    private lateinit var activity: MainActivity

    private fun report(message: String) {
        runner.sendStatus(0, Bundle().apply { putString("stream", "\nQA mp3 $message\n") })
    }

    private suspend fun await(label: String, timeoutMs: Long = 18_000L, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > end) {
                val s = PlaybackService.instance.value
                fail("$label: audio=${s?.current?.audio} forceMp4=${s?.current?.forceMp4} playing=${s?.playing} pos=${s?.player?.currentPosition} size=${s?.player?.videoSize?.width}x${s?.player?.videoSize?.height} frames=${s?.exo?.videoDecoderCounters?.renderedOutputBufferCount} err=${s?.failure} exp=${s?.explanation}")
            }
            delay(80)
        }
    }

    private class DisguisedServer(private val file: File) : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = socket.localPort
        private val worker = thread(isDaemon = true, name = "mp3-qa-server") {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { handle(client) }
            }
        }

        private fun handle(client: Socket) {
            client.use { s ->
                s.soTimeout = 10_000
                val input = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                val line = readLine(input) ?: return
                val parts = line.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1]
                var rangeHeader: String? = null
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                    if (h.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = h.substringAfter(':').trim()
                    }
                }
                val contentType = when {
                    path.endsWith(".flac") -> "audio/flac"
                    path.endsWith(".mp3") -> "audio/mpeg"
                    else -> "application/octet-stream"
                }
                val total = file.length()
                var start = 0L
                var end = total - 1
                var code = "200 OK"
                var rangeReply: String? = null
                if (rangeHeader != null && rangeHeader.startsWith("bytes=", true)) {
                    val spec = rangeHeader.substring(6).substringBefore(',').trim()
                    val first = spec.substringBefore('-')
                    val second = spec.substringAfter('-', "")
                    val parsedStart = first.toLongOrNull() ?: 0L
                    val parsedEnd = second.toLongOrNull() ?: (total - 1)
                    if (parsedStart in 0 until total && parsedEnd >= parsedStart) {
                        start = parsedStart
                        end = minOf(parsedEnd, total - 1)
                        code = "206 Partial Content"
                        rangeReply = "bytes $start-$end/$total"
                    }
                }
                val len = end - start + 1
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(code).append("\r\n")
                sb.append("Content-Type: ").append(contentType).append("\r\n")
                sb.append("Accept-Ranges: bytes\r\n")
                sb.append("Content-Length: ").append(len).append("\r\n")
                if (rangeReply != null) sb.append("Content-Range: ").append(rangeReply).append("\r\n")
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    java.io.RandomAccessFile(file, "r").use { raf ->
                        raf.seek(start)
                        val buf = ByteArray(64 * 1024)
                        var remaining = len
                        while (remaining > 0) {
                            val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            remaining -= read
                        }
                    }
                }
                out.flush()
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().trimEnd('\r')
                if (sb.length < 4096) sb.append(c.toChar())
            }
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { worker.join(500) }
        }
    }

    @Test fun autoDetectsPromotesAndContinuesDisguisedMusicVideos() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("mp3Qa") == "1")
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        val fixture = File(context.cacheDir, "mp3-qa-sample.mp4")
        check(fixture.isFile && fixture.length() > 1024L) { "Missing mp3-qa-sample.mp4 in cacheDir" }
        CinemaData.initialize(context)
        val savedOverride = store.array(Mp3VideoOverride.KEY).toString()
        val hadOverride = store.array(Mp3VideoOverride.KEY).length() > 0
        val settings = PlaybackTestSettings()
        val server = DisguisedServer(fixture)
        try {
            settings.remember(store, "private")
            settings.remember(store, "engine")
            settings.remember(store, "routes")
            settings.remember(store, "next")
            store.put("private", false)
            store.put("engine", "exo")
            store.put("routes", "auto")
            store.put("next", false)
            store.put(Mp3VideoOverride.KEY, null)
            Mp3VideoOverride.clearPrivateForTest()

            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            runBlocking(Dispatchers.Main) {
                await("main-ready", 25_000L) {
                    val host = monitor.getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull { it.hasWindowFocus() && it.model.ready }
                    if (host != null) activity = host
                    host != null
                }
                try {
                    val base = "http://127.0.0.1:${server.port}"
                    // Case 1: Multi-episode non-music series auto-detects without any manual click.
                    val drama = Film(
                        site = "ephemeral:mp3qa",
                        id = "drama-series-001",
                        name = "测试剧集",
                        lines = listOf(
                            Line(
                                "原画",
                                listOf(
                                    Episode("第1集.mp3", "$base/ep01.mp3"),
                                    Episode("第2集.flac", "$base/ep02.flac")
                                )
                            )
                        )
                    )
                    val ep1 = Playback(drama, line = 0, index = 0, audio = true)
                    assertEquals(Mp3VideoOverride.SeriesKind.NON_MUSIC_SERIES, Mp3VideoOverride.classify(ep1))
                    activity.model.play(ep1)
                    await("case1-ep1-video-decode") {
                        val s = PlaybackService.instance.value
                        s != null && s.current?.audio == false && s.current?.forceMp4 == true &&
                            s.playing && s.player.videoSize.width > 0 &&
                            (s.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 &&
                            s.player.currentPosition >= 400L
                    }
                    service.player.volume = 0f
                    report("case1=ok auto=true frames=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} size=${service.player.videoSize.width}x${service.player.videoSize.height}")

                    // Case 2: Next episode (.flac) in the same series continues automatically as lossless video.
                    val ep2 = ep1.selectEpisode(0, 1).copy(audio = true)
                    service.open(ep2, force = true)
                    await("case2-ep2-flac-video-decode") {
                        val s = PlaybackService.instance.value
                        s != null && s.current?.index == 1 && s.current?.audio == false &&
                            s.current?.forceMp4 == true && s.playing && s.player.videoSize.width > 0 &&
                            (s.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 &&
                            s.player.currentPosition >= 400L
                    }
                    report("case2=ok flac=true frames=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} size=${service.player.videoSize.width}x${service.player.videoSize.height}")

                    // Case 3: Uncertain standalone .mp3 auto-promotes to video once container tracks reveal video.
                    val standalone = Playback(
                        singleFilm("standalone_sample.mp3", "$base/ep03.mp3", site = "local", id = "standalone-qa-003"),
                        audio = true
                    )
                    assertEquals(Mp3VideoOverride.SeriesKind.UNCERTAIN, Mp3VideoOverride.classify(standalone))
                    activity.model.play(standalone)
                    await("case3-uncertain-auto-promote") {
                        val s = PlaybackService.instance.value
                        s != null && s.current?.film?.id == "standalone-qa-003" &&
                            s.current?.audio == false && s.current?.forceMp4 == true &&
                            s.playing && s.player.videoSize.width > 0 &&
                            (s.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 &&
                            s.player.currentPosition >= 400L
                    }
                    assertTrue("Expected series promoted to video override", Mp3VideoOverride.isEnabled(store, standalone))
                    report("case3=ok promoted=true frames=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} size=${service.player.videoSize.width}x${service.player.videoSize.height}")

                    // Case 4: Manual opt-out persists forceAudio; private mode stays in-memory only.
                    service.open(ep1, force = true)
                    await("case4-reopen-ep1") { PlaybackService.instance.value?.current?.film?.id == "drama-series-001" }
                    service.setMp3AsMp4(false)
                    await("case4-opt-out-audio") {
                        val s = PlaybackService.instance.value
                        s != null && s.current?.audio == true && s.current?.forceMp4 == false
                    }
                    assertTrue(Mp3VideoOverride.isForceAudio(store, ep1))
                    assertFalse(Mp3VideoOverride.needsManualPrompt(store, standalone.copy(audio = false, forceMp4 = true), failed = false))
                    assertTrue(Mp3VideoOverride.needsManualPrompt(store, ep1.copy(audio = true, forceMp4 = false), failed = false))

                    val beforePrivate = store.array(Mp3VideoOverride.KEY).toString()
                    store.put("private", true)
                    Mp3VideoOverride.clearPrivateForTest()
                    val privateItem = Playback(
                        singleFilm("private_sample.mp3", "$base/ep04.mp3", site = "local", id = "private-qa-004"),
                        audio = true
                    )
                    Mp3VideoOverride.markAutoVideo(store, privateItem)
                    assertTrue(Mp3VideoOverride.isEnabled(store, privateItem))
                    assertEquals(beforePrivate, store.array(Mp3VideoOverride.KEY).toString())
                    report("case4=ok optOut=true privateMemoryOnly=true")
                } finally {
                    activity.model.run {
                        playback = null
                        playingVisible = false
                        if (screen == Screen.Player) back()
                    }
                    PlaybackService.instance.value?.end()
                }
            }
        } finally {
            server.close()
            if (hadOverride) store.put(Mp3VideoOverride.KEY, org.json.JSONArray(savedOverride))
            else store.put(Mp3VideoOverride.KEY, null)
            Mp3VideoOverride.clearPrivateForTest()
            settings.restore()
            runBlocking { store.flush() }
            runCatching { fixture.delete() }
        }
    }
}
