package cn.liuguang.cinema.player.torrent

import java.io.File
import java.util.Locale

internal object TorrentMetadataCache {
    private const val MAX_ENTRIES = 64
    private const val MAX_ENTRY_BYTES = 4 * 1024 * 1024
    private val safeKey = Regex("^[0-9a-f]{40,64}$")

    private fun dir(cacheDir: File): File = File(cacheDir, "torrent/meta").apply {
        if (!exists()) mkdirs()
    }

    fun get(cacheDir: File, key: String): ByteArray? {
        val normalized = key.lowercase(Locale.ROOT)
        if (!safeKey.matches(normalized)) return null
        val file = File(dir(cacheDir), "$normalized.torrent")
        if (!file.isFile || file.length() !in 32L..MAX_ENTRY_BYTES.toLong()) return null
        return runCatching {
            file.setLastModified(System.currentTimeMillis())
            file.readBytes()
        }.getOrNull()
    }

    fun put(cacheDir: File, key: String, bytes: ByteArray) {
        val normalized = key.lowercase(Locale.ROOT)
        if (!safeKey.matches(normalized) || bytes.size !in 32..MAX_ENTRY_BYTES) return
        runCatching {
            val root = dir(cacheDir)
            val tmp = File(root, "$normalized.tmp")
            val target = File(root, "$normalized.torrent")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            prune(root)
        }
    }

    fun clear(cacheDir: File) {
        runCatching {
            val root = File(cacheDir, "torrent/meta")
            if (root.isDirectory) root.listFiles()?.forEach { it.delete() }
        }
    }

    private fun prune(root: File) {
        val entries = root.listFiles { f -> f.isFile && f.name.endsWith(".torrent") } ?: return
        if (entries.size <= MAX_ENTRIES) return
        entries.sortBy { it.lastModified() }
        val drop = entries.size - MAX_ENTRIES
        for (i in 0 until drop) entries[i].delete()
    }
}
