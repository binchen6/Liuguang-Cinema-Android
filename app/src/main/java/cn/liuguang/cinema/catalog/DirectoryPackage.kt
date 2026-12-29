package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** A declared checksum must match. Local auto-approval and peer confirmation both
 * pin the SHA-256 of the exact bytes that can enter the isolated process. */
internal class DirectoryPackage private constructor(val address: String, val digest: String, private val algorithm: String) {
    val https: String get() {
        if (!address.web() || !Net.isPublicEndpoint(address)) throw UserProblem("此地址不能在线获取，请选择本地 JAR")
        return if (address.startsWith("http://",true)) "https://"+address.substring(7) else address
    }
    /** An explicitly imported local repository may use HTTP. Declared checksums and
     * the pinned SHA-256 still apply before entering the isolated process. */
    fun fetchAddress(allowPlain: Boolean): String {
        if (!address.web() || address.length > 4096) throw UserProblem("此地址不能在线获取，请选择本地 JAR")
        if (allowPlain) return address
        return https
    }

    fun verifyChecksum(bytes: ByteArray): String {
        val sha = bytes.sha256()
        if (algorithm.isNotBlank()) {
            val actual = if (algorithm == "sha256") sha else MessageDigest.getInstance("MD5").digest(bytes).hex()
            if (!actual.equals(digest,true)) throw UserProblem("文件与仓库声明不符，请刷新仓库后重试")
        }
        return sha
    }

    fun verify(bytes: ByteArray): String {
        val offset = zipOffset(bytes)
        if (bytes.size !in 8..DirectoryHost.MAX_JAR || offset < 0)
            throw UserProblem("未读到 Android JAR，请检查组件地址")
        val sha = verifyChecksum(bytes)
        var dex = false
        try {
            // Fast central-directory inspection avoids full-stream decompression on CPU.
            val tmp = File.createTempFile("jarcheck-", ".zip")
            try {
                if (offset > 0) tmp.writeBytes(bytes.copyOfRange(offset, bytes.size))
                else tmp.writeBytes(bytes)
                verifyZipFile(tmp)
                return sha
            } finally { tmp.delete() }
        } catch (bad: UserProblem) {
            throw bad
        } catch (_: Throwable) {
            // Fallback for environments where ZipFile cannot read an archive with streaming data descriptors.
            try {
                ZipInputStream(ByteArrayInputStream(bytes, offset, bytes.size - offset)).use { archive ->
                    var entries = 0
                    var left = 192 * 1024 * 1024
                    val buffer = ByteArray(16384)
                    val names = hashSetOf<String>()
                    val lowerMeta = hashSetOf<String>()
                    while (true) {
                        val entry = archive.nextEntry ?: break
                        val name = entry.name
                        val isMeta = name.startsWith("META-INF/", true) || (name.startsWith("classes", true) && name.endsWith(".dex", true) && '/' !in name)
                        if (++entries > 24000 || name.startsWith('/') || name.length > 512 ||
                            ".." in name.split('/') || '\\' in name) throw UserProblem("组件的文件结构异常")
                        if (!entry.isDirectory && isMeta && !lowerMeta.add(name.lowercase())) throw UserProblem("组件的文件结构异常")
                        names.add(name)
                        var size = 0
                        while (true) {
                            val count = archive.read(buffer)
                            if (count < 0) break
                            size += count
                            left -= count
                            if (left < 0) throw UserProblem("目录组件展开后过大")
                        }
                        if (entry.name == "classes.dex" && size > 64) dex = true
                    }
                }
            } catch (bad: java.io.IOException) { throw UserProblem("目录文件已损坏，请重新获取") }
        }
        if (!dex) throw UserProblem("组件缺少 Android 目录入口")
        return sha
    }

    internal fun verifyZipFile(file: File) {
        var dex = false
        try {
            ZipFile(file).use { zip ->
                var entries = 0
                var unpacked = 0L
                val names = hashSetOf<String>()
                val lowerMeta = hashSetOf<String>()
                val all = zip.entries()
                while (all.hasMoreElements()) {
                    val entry = all.nextElement()
                    val name = entry.name
                    val isMeta = name.startsWith("META-INF/", true) || (name.startsWith("classes", true) && name.endsWith(".dex", true) && '/' !in name)
                    if (++entries > 24000 || name.startsWith('/') || name.length > 512 ||
                        ".." in name.split('/') || '\\' in name) throw UserProblem("组件的文件结构异常")
                    if (!entry.isDirectory && isMeta && !lowerMeta.add(name.lowercase())) throw UserProblem("组件的文件结构异常")
                    names.add(name)
                    val size = entry.size
                    if (size < 0) throw java.io.IOException("Unknown entry size")
                    unpacked += size
                    if (unpacked > 192L * 1024 * 1024) throw UserProblem("目录组件展开后过大")
                    if (name == "classes.dex" && size > 64) dex = true
                }
            }
        } catch (bad: UserProblem) { throw bad }
        catch (bad: java.io.IOException) { throw UserProblem("目录文件已损坏，请重新获取") }
        if (!dex) throw UserProblem("组件缺少 Android 目录入口")
    }

    companion object {
        private val marker = Regex(""";\s*(md5|sha256)\s*;""", RegexOption.IGNORE_CASE)
        /** Finds the PK\x03\x04 ZIP header offset, supporting standard JARs and image-prefixed TVBox JARs. */
        fun zipOffset(bytes: ByteArray): Int {
            if (bytes.size < 8) return -1
            if (isLocalZipHeader(bytes, 0)) return 0
            // Allow PNG, JPEG, GIF, WebP, or BMP disguised TVBox JARs up to 2 MiB prefix.
            val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
            val isJpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
            val isGif = bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()
            val isWebp = bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
                bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() && bytes[8] == 0x57.toByte() &&
                bytes[9] == 0x45.toByte() && bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
            val isBmp = bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte()
            val limit = minOf(bytes.size - 4, 2 * 1024 * 1024)
            // Prefer exact EOCD calculation unconditionally so non-image disguised TVBox JARs also work
            // while embedded PK\x03\x04 bytes inside metadata cannot spoof the start.
            eocdZipStart(bytes, limit)?.let { return it }
            if (!isPng && !isJpeg && !isGif && !isWebp && !isBmp) return -1
            for (i in 4..limit) {
                if (isLocalZipHeader(bytes, i)) return i
            }
            return -1
        }
        private fun isLocalZipHeader(bytes: ByteArray, index: Int): Boolean =
            index >= 0 && index + 3 < bytes.size &&
                bytes[index] == 80.toByte() && bytes[index + 1] == 75.toByte() &&
                bytes[index + 2] == 3.toByte() && bytes[index + 3] == 4.toByte()
        private fun u32le(bytes: ByteArray, offset: Int): Long =
            (bytes[offset].toLong() and 0xFF) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFF) shl 24)
        private fun eocdZipStart(bytes: ByteArray, maxStart: Int): Int? {
            if (bytes.size < 22) return null
            val minEocd = maxOf(0, bytes.size - 65557)
            for (eocd in bytes.size - 22 downTo minEocd) {
                if (bytes[eocd] == 80.toByte() && bytes[eocd + 1] == 75.toByte() &&
                    bytes[eocd + 2] == 5.toByte() && bytes[eocd + 3] == 6.toByte()) {
                    val commentLen = (bytes[eocd + 20].toInt() and 0xFF) or ((bytes[eocd + 21].toInt() and 0xFF) shl 8)
                    if (eocd + 22 + commentLen != bytes.size) continue
                    val cdSize = u32le(bytes, eocd + 12)
                    val cdOffset = u32le(bytes, eocd + 16)
                    if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) return null
                    val start = eocd.toLong() - cdSize - cdOffset
                    if (start in 0..maxStart.toLong() && isLocalZipHeader(bytes, start.toInt())) return start.toInt()
                }
            }
            return null
        }
        fun parse(raw: String): DirectoryPackage {
            val value = raw.trim()
            val match = marker.find(value) ?: return DirectoryPackage(value,"","")
            // Some published checksums are pasted from rich text with LRM/RLM at
            // the boundary. Never strip inner characters or weaken the hash comparison.
            val digest = value.substring(match.range.last+1).trim {
                it.isWhitespace() || it == '\u200e' || it == '\u200f' || it == '\ufeff'
            }
            val addr = value.substring(0,match.range.first).trim()
            if (digest.isEmpty()) return DirectoryPackage(addr,"","")
            val algorithm = match.groupValues[1].lowercase()
            val length = if (algorithm == "md5") 32 else 64
            if (digest.length != length || !digest.all { it in "abcdefABCDEF0123456789" })
                throw UserProblem("仓库的组件摘要格式不正确，请刷新仓库")
            return DirectoryPackage(addr,digest,algorithm)
        }
    }
}

internal val Site.componentId get() = directoryId
internal val Site.requiresDirectory get() = (isSpider || script) && !builtIn
internal class DirectoryGroup(val owner: Repository, val sites: List<Site>) {
    val first = sites.first()
    val id = first.componentId
    val count = sites.size
    private val script = first.scriptSource
    val addresses = (script?.addresses ?: listOf(first.jar)).map { it.substringBefore(';').trim() }
    val address = addresses.first()
    val online = addresses.all {
        Net.isPublicEndpoint(it) || script != null && Net.sameRepositoryFile(first,it) ||
            LocalRepositoryStorage.isManagedForSite(first,it)
    }
    val typeName = script?.typeName ?: "Android JAR"
    val fileType = if (script == null) "JAR" else if (script.python) "PY" else "JS"
    val manualOnly = script != null && addresses.any { it.startsWith("http://",true) }
    val title = if (script != null) first.name else owner.name
}

/** One prompt per import. Never widen an existing grant into another subscription. */
internal fun directoryGroups(owners: List<Repository>, trusted: (Site) -> Boolean): List<DirectoryGroup> =
    owners.flatMap { owner ->
        owner.sites.filter { it.requiresDirectory }.groupBy { it.componentId }.values
            .filterNot { trusted(it.first()) }.map { DirectoryGroup(owner,it) }
    }

internal class DirectoryRequest(val groups: List<DirectoryGroup>,val target: Site?,val imported: Boolean) {
    @Volatile var closed = false
}
