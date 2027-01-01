package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.data.sha256
import org.json.JSONArray
import java.util.Locale

/** Per-series detection and local preference for video files disguised with music/audio extensions.
 * Non-music series automatically sniff video containers losslessly before falling back to audio;
 * manual prompts appear only when uncertain, opted out, or playback fails.
 * Stored locally (never synced) and kept in memory only during private browsing. */
internal object Mp3VideoOverride {
    const val KEY = "local.mp3AsMp4.v1"
    private const val AUDIO_PREFIX = "audio:"
    private const val MAX_KEYS = 256
    private const val MAX_CONFIRMED_AUDIO = 128

    val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "flac", "wav", "aac", "ogg", "opus", "wma", "ape", "mka", "amr", "alac", "dsf", "dff"
    )
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "ts", "flv", "mov", "webm", "m3u8", "avi", "rmvb", "wmv", "m4v", "mpg", "mpeg", "f4v"
    )
    private val VIDEO_VISUAL_PATTERN = Regex("""(?:MV|演唱会|concert|\blive\b)""", RegexOption.IGNORE_CASE)
    private val MUSIC_PATTERN = Regex(
        """音乐(?!剧|电影)|歌曲|专辑|唱片|单曲|有声书|有声小说|听书|电台|广播|相声|评书|播客|纯音乐|伴奏|无损音乐|hifi|hi-res|album|podcast|audiobook|soundtrack|\bost\b""",
        RegexOption.IGNORE_CASE
    )
    private val VIDEO_SERIES_PATTERN = Regex(
        """第\s*\d+\s*[集话期回季]|S\d{1,2}E\d{1,3}|(?:^|[^a-z])(?:EP?|SP)\d{1,3}|1080[pi]|2160[pi]|720[pi]|4K|HDR|DV|HEVC|H\.?26[45]|x26[45]|BluRay|BDRip|WEB-?DL|WEBRip|HDTV|国语|粤语|中字|双语|全\s*\d+\s*集|更至""",
        RegexOption.IGNORE_CASE
    )
    private val HEX_64 = Regex("""^[0-9a-f]{64}$""")

    enum class SeriesKind { MUSIC, NON_MUSIC_SERIES, UNCERTAIN }

    private val privateVideoOverrides = LinkedHashSet<String>()
    private val privateAudioOverrides = LinkedHashSet<String>()
    private val confirmedAudioEpisodes = LinkedHashSet<String>()

    fun seriesKey(item: Playback): String {
        val film = item.film
        if (film.site.startsWith("server:") && film.lines.size == 1 && film.lines[0].episodes.size == 1) {
            val id = film.id
            val slash = id.lastIndexOf('/')
            if (slash > 0) return "${film.site}:dir:${id.substring(0, slash).sha256()}"
        }
        return film.identity
    }

    private fun extensionOf(value: String): String {
        if (value.isBlank()) return ""
        val clean = value.substringBefore('?').substringBefore('#').trim().lowercase(Locale.ROOT)
        val dot = clean.lastIndexOf('.')
        if (dot < 0 || dot == clean.length - 1) return ""
        return clean.substring(dot + 1)
    }

    fun isMusicExtensionCandidate(item: Playback): Boolean {
        if (item.live || item.discImage) return false
        if (item.forceMp4) return true
        return extensionOf(item.episode.name) in AUDIO_EXTENSIONS ||
            extensionOf(item.film.name) in AUDIO_EXTENSIONS ||
            extensionOf(item.episode.url) in AUDIO_EXTENSIONS
    }

    fun isMp3Candidate(item: Playback): Boolean = isMusicExtensionCandidate(item)

    fun isMusicExtensionFile(item: Playback): Boolean =
        extensionOf(item.episode.name) in AUDIO_EXTENSIONS ||
            extensionOf(item.film.name) in AUDIO_EXTENSIONS ||
            extensionOf(item.episode.url) in AUDIO_EXTENSIONS

    private fun isHexRepositorySite(site: String): Boolean = HEX_64.matches(site)

    fun classify(item: Playback): SeriesKind {
        if (item.live || item.discImage || item.queue != null) return SeriesKind.MUSIC
        val film = item.film
        val lineName = item.film.lines.getOrNull(item.line)?.name.orEmpty()
        val isSingleLocal = (film.site == "local" || film.site.startsWith("ephemeral:") || film.site.startsWith("server:")) &&
            film.lines.sumOf { it.episodes.size } <= 1
        val remarkForMusic = if (isSingleLocal && film.remark.trim() == "音乐") "" else film.remark
        val musicFields = listOf(film.genre, film.name, lineName, remarkForMusic).filter { it.isNotBlank() }
        val visualMusic = musicFields.any { VIDEO_VISUAL_PATTERN.containsMatchIn(it) }
        if (!visualMusic && musicFields.any { MUSIC_PATTERN.containsMatchIn(it) }) return SeriesKind.MUSIC

        if (!item.audio) return SeriesKind.NON_MUSIC_SERIES
        val hasSiblingVideo = film.lines.any { line ->
            line.episodes.size > 1 && line.episodes.any { ep ->
                extensionOf(ep.name) in VIDEO_EXTENSIONS || extensionOf(ep.url) in VIDEO_EXTENSIONS
            }
        }
        val videoCue = VIDEO_SERIES_PATTERN.containsMatchIn(film.name) ||
            VIDEO_SERIES_PATTERN.containsMatchIn(item.episode.name) ||
            VIDEO_SERIES_PATTERN.containsMatchIn(film.id) ||
            VIDEO_SERIES_PATTERN.containsMatchIn(film.remark)
        val multiEpisodeSeries = film.lines.any { it.episodes.size > 1 }
        return when {
            hasSiblingVideo -> SeriesKind.NON_MUSIC_SERIES
            multiEpisodeSeries && videoCue -> SeriesKind.NON_MUSIC_SERIES
            isHexRepositorySite(film.site) -> SeriesKind.NON_MUSIC_SERIES
            film.site.startsWith("server:") && videoCue -> SeriesKind.NON_MUSIC_SERIES
            videoCue -> SeriesKind.NON_MUSIC_SERIES
            else -> SeriesKind.UNCERTAIN
        }
    }

    @Synchronized fun isEnabled(store: Vault, item: Playback): Boolean {
        val key = seriesKey(item)
        if (store.flag("private")) return key in privateVideoOverrides
        val arr = store.array(KEY)
        for (i in 0 until arr.length()) {
            if (arr.optString(i) == key) return true
        }
        return false
    }

    @Synchronized fun isForceAudio(store: Vault, item: Playback): Boolean {
        val key = seriesKey(item)
        val marker = AUDIO_PREFIX + key
        if (store.flag("private")) return key in privateAudioOverrides
        val arr = store.array(KEY)
        for (i in 0 until arr.length()) {
            if (arr.optString(i) == marker) return true
        }
        return false
    }

    @Synchronized private fun saveState(store: Vault, key: String, mode: String?) {
        if (store.flag("private")) {
            privateVideoOverrides.remove(key)
            privateAudioOverrides.remove(key)
            if (mode == "video") {
                trimSet(privateVideoOverrides)
                privateVideoOverrides.add(key)
            } else if (mode == "audio") {
                trimSet(privateAudioOverrides)
                privateAudioOverrides.add(key)
            }
            return
        }
        val marker = AUDIO_PREFIX + key
        val list = ArrayList<String>()
        val arr = store.array(KEY)
        for (i in 0 until arr.length()) {
            val entry = arr.optString(i)
            if (entry.isNotEmpty() && entry != key && entry != marker) list.add(entry)
        }
        when (mode) {
            "video" -> list.add(key)
            "audio" -> list.add(marker)
        }
        while (list.size > MAX_KEYS) list.removeAt(0)
        store.put(KEY, if (list.isEmpty()) null else JSONArray(list))
    }

    private fun trimSet(set: LinkedHashSet<String>) {
        while (set.size >= MAX_KEYS) {
            val it = set.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
    }

    @Synchronized fun setEnabled(store: Vault, item: Playback, enabled: Boolean) {
        val key = seriesKey(item)
        if (enabled) {
            confirmedAudioEpisodes.remove(item.historyKey)
            saveState(store, key, "video")
        } else {
            val mode = if (classify(item) == SeriesKind.NON_MUSIC_SERIES) "audio" else null
            saveState(store, key, mode)
        }
    }

    @Synchronized fun markAutoVideo(store: Vault, item: Playback) {
        if (!isMusicExtensionCandidate(item) || isForceAudio(store, item)) return
        confirmedAudioEpisodes.remove(item.historyKey)
        if (!isEnabled(store, item)) saveState(store, seriesKey(item), "video")
    }

    @Synchronized fun markConfirmedAudio(item: Playback) {
        val key = item.historyKey
        confirmedAudioEpisodes.remove(key)
        while (confirmedAudioEpisodes.size >= MAX_CONFIRMED_AUDIO) {
            val it = confirmedAudioEpisodes.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
        confirmedAudioEpisodes.add(key)
    }

    @Synchronized fun isConfirmedAudio(item: Playback): Boolean = item.historyKey in confirmedAudioEpisodes

    fun shouldSniffVideoContainer(store: Vault, item: Playback): Boolean {
        if (!isMusicExtensionCandidate(item)) return false
        if (isForceAudio(store, item)) return false
        return item.forceMp4 || isEnabled(store, item) || classify(item) != SeriesKind.MUSIC
    }

    fun needsManualPrompt(store: Vault, item: Playback, failed: Boolean): Boolean {
        if (!isMusicExtensionCandidate(item)) return false
        if (failed) return true
        if (isForceAudio(store, item)) return true
        return item.audio && classify(item) == SeriesKind.UNCERTAIN
    }

    @Synchronized fun apply(store: Vault, item: Playback): Playback {
        if (!isMusicExtensionCandidate(item)) return item
        if (isForceAudio(store, item)) return item.copy(audio = true, forceMp4 = false)
        if (isEnabled(store, item)) return item.copy(audio = false, forceMp4 = true)
        if (item.historyKey in confirmedAudioEpisodes) return item.copy(audio = true, forceMp4 = false)
        if (classify(item) == SeriesKind.NON_MUSIC_SERIES) return item.copy(audio = false, forceMp4 = true)
        return if (item.forceMp4) item.copy(forceMp4 = false) else item
    }

    internal fun clearPrivateForTest() = synchronized(this) {
        privateVideoOverrides.clear()
        privateAudioOverrides.clear()
        confirmedAudioEpisodes.clear()
    }
}
