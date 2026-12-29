package cn.liuguang.cinema.player.torrent

import cn.liuguang.cinema.data.UserProblem
import org.libtorrent4j.FileStorage
import org.libtorrent4j.TorrentInfo
import java.io.File
import java.util.Locale

internal data class TorrentSubtitleEntry(
    val index: Int,
    val name: String,
    val file: File,
    val offset: Long,
    val length: Long
)

internal data class TorrentMediaEntry(
    val index: Int,
    val name: String,
    val path: String,
    val file: File,
    val offset: Long,
    val length: Long,
    val audio: Boolean,
    val subtitles: List<TorrentSubtitleEntry> = emptyList()
)

internal object TorrentFileCatalog {
    val mediaRegex = Regex(
        """(?i)\.(mp4|mkv|webm|avi|mov|m4v|ts|mts|m2ts|flv|f4v|wmv|asf|rmvb|rm|mpg|mpeg|vob|3gp|3g2|ogv|divx|m4a|mp3|ogg|opus|flac|wav|aac|ape|wma|alac|dsf|dff|mka)$"""
    )
    val audioExt = setOf("mp3", "m4a", "flac", "ogg", "aac", "opus", "wav", "ape", "wma", "alac", "dsf", "dff", "mka")
    val subtitleExt = setOf("srt", "ass", "ssa", "vtt")
    private val sampleRegex = Regex("""(?i)(?:^|[\s._\-\[\(])(?:sample|trailer|preview|teaser|promo|ncop|nced|pv)(?:$|[\s._\-\]\)])""")
    private val digitsRegex = Regex("""\d+""")

    fun naturalKey(text: String): String =
        digitsRegex.replace(text.lowercase(Locale.ROOT)) { it.value.padStart(12, '0') }

    fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi", "divx" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts", "mts", "m2ts" -> "video/mp2t"
        "flv", "f4v" -> "video/x-flv"
        "wmv", "asf" -> "video/x-ms-wmv"
        "mpg", "mpeg", "vob" -> "video/mpeg"
        "rmvb", "rm" -> "application/vnd.rn-realmedia-vbr"
        "mp3" -> "audio/mpeg"
        "m4a", "alac" -> "audio/mp4"
        "flac" -> "audio/flac"
        "ogg", "opus" -> "audio/ogg"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        else -> "application/octet-stream"
    }

    internal data class RawFile(
        val index: Int,
        val name: String,
        val path: String,
        val length: Long
    )

    /** Pure selection/sorting/filtering helper shared by TorrentEngine and property tests. */
    fun filterAndSort(
        rawFiles: List<RawFile>,
        selectedIndices: Set<Int> = emptySet(),
        episodeHint: String = ""
    ): Pair<List<RawFile>, Int> {
        val candidates = rawFiles.filter { it.length > 0 && mediaRegex.containsMatchIn(it.name) }
        if (candidates.isEmpty()) return emptyList<RawFile>() to -1

        val videos = candidates.filter { it.name.substringAfterLast('.', "").lowercase(Locale.ROOT) !in audioExt }
        val videoIndices = videos.mapTo(HashSet()) { it.index }
        val nonSample = if (candidates.size > 1 && videos.size > 1) {
            val sortedSizes = videos.map { it.length }.sorted()
            val median = sortedSizes[sortedSizes.size / 2]
            candidates.filterNot { item ->
                val isSampleName = sampleRegex.containsMatchIn(item.name)
                val tinyExtra = item.length < median / 20 && item.length < 40L * 1024 * 1024
                isSampleName || (videos.size >= 2 && item.index in videoIndices && tinyExtra)
            }.ifEmpty { candidates }
        } else candidates

        val ordered = nonSample.sortedWith(compareBy { naturalKey(it.path) })
        val defaultPos = when {
            selectedIndices.isNotEmpty() -> {
                ordered.indexOfFirst { it.index in selectedIndices }.takeIf { it >= 0 } ?: 0
            }
            episodeHint.isNotBlank() -> {
                val hintKey = episodeHint.lowercase(Locale.ROOT)
                ordered.indexOfFirst { it.name.lowercase(Locale.ROOT).contains(hintKey) }.takeIf { it >= 0 } ?: 0
            }
            else -> {
                // Default to Episode 1 (first natural video), never a random middle episode by largest size.
                ordered.indexOfFirst { it.name.substringAfterLast('.', "").lowercase(Locale.ROOT) !in audioExt }
                    .takeIf { it >= 0 } ?: 0
            }
        }
        return ordered to defaultPos
    }

    fun inspect(
        meta: TorrentInfo,
        directory: File,
        selectedIndices: Set<Int> = emptySet(),
        episodeHint: String = ""
    ): Pair<List<TorrentMediaEntry>, Int> {
        val files = meta.files()
        if (files.numFiles() !in 1..10_000) throw UserProblem("资源文件数超出限制")
        val canonicalRoot = directory.canonicalFile.toPath()
        val rawMedia = ArrayList<RawFile>()
        val rawSubs = ArrayList<TorrentSubtitleEntry>()
        for (i in 0 until files.numFiles()) {
            val relPath = files.filePath(i)
            val resolved = File(directory, relPath).canonicalFile
            if (!resolved.toPath().startsWith(canonicalRoot) ||
                files.fileFlags(i).and_(FileStorage.FLAG_SYMLINK).to_int() != 0) {
                throw UserProblem("资源包含异常路径或符号链接")
            }
            if (files.padFileAt(i)) continue
            val size = files.fileSize(i)
            if (size <= 0) continue
            val name = files.fileName(i)
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (mediaRegex.containsMatchIn(name)) {
                rawMedia += RawFile(i, name, relPath, size)
            } else if (ext in subtitleExt && size <= 16L * 1024 * 1024) {
                rawSubs += TorrentSubtitleEntry(i, name, resolved, files.fileOffset(i), size)
            }
        }
        val (ordered, defaultPos) = filterAndSort(rawMedia, selectedIndices, episodeHint)
        if (ordered.isEmpty()) throw UserProblem("未找到可播放的音视频文件")
        val entries = ordered.map { item ->
            val baseName = item.name.substringBeforeLast('.').lowercase(Locale.ROOT)
            val matchedSubs = rawSubs.filter { sub ->
                val subBase = sub.name.substringBeforeLast('.').lowercase(Locale.ROOT)
                subBase == baseName || subBase.startsWith("$baseName.") || ordered.size == 1
            }.take(12)
            val resolved = File(directory, item.path).canonicalFile
            val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            TorrentMediaEntry(
                index = item.index,
                name = item.name,
                path = item.path,
                file = resolved,
                offset = files.fileOffset(item.index),
                length = item.length,
                audio = ext in audioExt,
                subtitles = matchedSubs
            )
        }
        return entries to defaultPos
    }
}
