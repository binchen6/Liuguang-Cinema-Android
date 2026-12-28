@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.content.Context
import androidx.media3.datasource.DataSource
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.player.torrent.TorrentEngine
import cn.liuguang.cinema.player.torrent.TorrentInputParser
import kotlinx.coroutines.flow.StateFlow

typealias MagnetProgress = cn.liuguang.cinema.player.torrent.MagnetProgress

/** Public compatibility facade backed by the modular warm-session [TorrentEngine]. */
object MagnetStream {
    val progress: StateFlow<MagnetProgress?> get() = TorrentEngine.progress

    fun decodeThunder(raw: String): String = TorrentInputParser.decodeThunder(raw)
    fun isMagnet(raw: String): Boolean = TorrentInputParser.isMagnet(raw)
    fun isTorrent(raw: String): Boolean = TorrentInputParser.isTorrentUrl(raw)
    fun isTorrentOrMagnet(raw: String): Boolean = TorrentInputParser.isTorrentOrMagnet(raw)
    fun parse(raw: String): String = TorrentInputParser.parse(raw)

    suspend fun open(
        context: Context,
        raw: String,
        preferredTitle: String = "",
        preferredPicture: String = "",
        episodeHint: String = ""
    ): Playback = if (isTorrent(raw)) {
        TorrentEngine.openTorrentUrl(context, raw, preferredTitle, preferredPicture)
    } else {
        TorrentEngine.openMagnet(context, raw, preferredTitle, preferredPicture, episodeHint)
    }

    suspend fun openTorrentBytes(
        context: Context,
        bytes: ByteArray,
        preferredTitle: String = "",
        preferredPicture: String = "",
        episodeHint: String = ""
    ): Playback = TorrentEngine.openTorrentBytes(context, bytes, preferredTitle, preferredPicture, episodeHint)

    fun close(id: String) = TorrentEngine.close(id)
    fun clearStale(context: Context) = TorrentEngine.clearStale(context)
    fun source(id: String): DataSource.Factory = TorrentEngine.source(id)
}
