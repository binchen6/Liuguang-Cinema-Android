package cn.liuguang.cinema.player.torrent

import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.UserProblem
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale

internal data class ParsedTorrentInput(
    val canonical: String,
    val v1Hex: String,
    val v2Hex: String,
    val displayName: String,
    val trackers: List<String>,
    val webSeeds: List<String>,
    val selectedIndices: Set<Int>,
    val exactSources: List<String>
) {
    val cacheKey: String get() = v2Hex.ifBlank { v1Hex }
    val isHybrid: Boolean get() = v1Hex.isNotEmpty() && v2Hex.isNotEmpty()
    val isV2Only: Boolean get() = v1Hex.isEmpty() && v2Hex.isNotEmpty()
}

internal object TorrentInputParser {
    private val btihPattern = Regex("""(?i)^urn:btih:([0-9a-f]{40}|[a-z2-7]{32})$""")
    private val btmhPattern = Regex("""(?i)^urn:btmh:1220([0-9a-f]{64})$""")
    private val ipLiteral = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")
    private val privateSuffixes = listOf(".local", ".localhost", ".lan", ".internal", ".arpa", ".home")

    fun decodeThunder(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("thunder://", ignoreCase = true)) return trimmed
        val payload = trimmed.substring(10).trim().replace('-', '+').replace('_', '/')
        val padded = when (payload.length % 4) {
            2 -> "$payload=="
            3 -> "$payload="
            else -> payload
        }
        return runCatching {
            val decoded = String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
            if (decoded.startsWith("AA") && decoded.endsWith("ZZ") && decoded.length > 4) {
                decoded.substring(2, decoded.length - 2).trim()
            } else {
                decoded.trim()
            }
        }.getOrDefault(trimmed)
    }

    fun normalizeRaw(raw: String): String =
        decodeThunder(raw).trim().replace("&amp;", "&", ignoreCase = true)

    fun isMagnet(raw: String): Boolean =
        normalizeRaw(raw).startsWith("magnet:?", ignoreCase = true)

    fun isTorrentUrl(raw: String): Boolean {
        val normalized = normalizeRaw(raw)
        if (normalized.startsWith("content://", ignoreCase = true)) return false
        if (!normalized.startsWith("http://", ignoreCase = true) && !normalized.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val path = normalized.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".torrent")
    }

    fun isTorrentOrMagnet(raw: String): Boolean = isMagnet(raw) || isTorrentUrl(raw)

    fun base32ToHex(input: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val clean = input.uppercase(Locale.ROOT).trimEnd('=')
        var bits = 0
        var value = 0
        val out = StringBuilder(40)
        var byteVal = 0
        var byteBits = 0
        for (ch in clean) {
            val idx = alphabet.indexOf(ch)
            if (idx < 0) return ""
            value = (value shl 5) or idx
            bits += 5
            while (bits >= 8) {
                bits -= 8
                byteVal = (value shr bits) and 0xFF
                out.append(String.format(Locale.ROOT, "%02x", byteVal))
                byteBits += 8
            }
        }
        return if (byteBits == 160 && out.length == 40) out.toString() else ""
    }

    internal fun isPublicHost(hostRaw: String): Boolean {
        val host = hostRaw.trim().trim('[', ']').trimEnd('.').lowercase(Locale.ROOT)
        if (host.isEmpty() || host.length > 253) return false
        if (host == "localhost" || privateSuffixes.any { host.endsWith(it) }) return false
        if (':' in host) {
            // IPv6 literal check
            return runCatching {
                val addr = InetAddress.getByName(host)
                isPublicInetAddress(addr)
            }.getOrDefault(false)
        }
        if (ipLiteral.matches(host)) {
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            val c = octets[2]
            if (a == 0 || a == 10 || a == 127) return false
            if (a == 100 && b in 64..127) return false // CGNAT 100.64.0.0/10
            if (a == 169 && b == 254) return false // Link-local
            if (a == 172 && b in 16..31) return false // RFC 1918
            if (a == 192 && b == 168) return false // RFC 1918
            if (a == 192 && b == 0 && (c == 0 || c == 2)) return false
            if (a >= 224) return false // Multicast / reserved
            return true
        }
        return '.' in host && host.all { it.isLetterOrDigit() || it == '-' || it == '.' }
    }

    private fun isPublicInetAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress) return false
        val bytes = addr.address
        if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return false // fc00::/7 ULA
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false // fe80::/10
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            val mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            if (mapped) {
                val ipv4 = "${bytes[12].toInt() and 0xFF}.${bytes[13].toInt() and 0xFF}.${bytes[14].toInt() and 0xFF}.${bytes[15].toInt() and 0xFF}"
                return isPublicHost(ipv4)
            }
        }
        return true
    }

    fun isSafeTrackerUrl(raw: String): Boolean {
        val decoded = raw.trim()
        if (decoded.length !in 8..512 || decoded.any(Char::isISOControl)) return false
        val authority = decoded.substringAfter("://", "").substringBefore('/')
        if (authority.isEmpty() || '@' in authority) return false
        return when {
            decoded.startsWith("http://", true) || decoded.startsWith("https://", true) ->
                Net.isPublicEndpoint(decoded)
            decoded.startsWith("udp://", true) || decoded.startsWith("wss://", true) -> {
                val host = if (authority.startsWith('[')) {
                    authority.substringBefore(']').removePrefix("[")
                } else {
                    authority.substringBefore(':')
                }
                isPublicHost(host)
            }
            else -> false
        }
    }

    fun isSafeHttpSource(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.length !in 8..1024 || trimmed.any(Char::isISOControl)) return false
        val authority = trimmed.substringAfter("://", "").substringBefore('/')
        if (authority.isEmpty() || '@' in authority) return false
        return (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) &&
            Net.isPublicEndpoint(trimmed)
    }

    private fun decodeSafe(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private fun parseSelectIndices(raw: String): Set<Int> {
        val out = linkedSetOf<Int>()
        for (token in raw.split(',')) {
            val part = token.trim()
            if (part.isEmpty()) continue
            if ('-' in part) {
                val a = part.substringBefore('-').toIntOrNull() ?: continue
                val b = part.substringAfter('-').toIntOrNull() ?: continue
                if (a in 0..9999 && b in a..minOf(9999, a + 200)) {
                    for (i in a..b) out += i
                }
            } else {
                val idx = part.toIntOrNull()
                if (idx != null && idx in 0..9999) out += idx
            }
            if (out.size >= 512) break
        }
        return out
    }

    fun parseDetailed(raw: String): ParsedTorrentInput {
        val normalized = normalizeRaw(raw)
        if (!normalized.startsWith("magnet:?", ignoreCase = true) || normalized.length > 16384) {
            throw UserProblem("请输入有效的磁力链接")
        }
        val query = normalized.substringAfter('?')
        val params = query.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq).lowercase(Locale.ROOT) to part.substring(eq + 1)
        }
        var v1Hex = ""
        var v2Hex = ""
        var dn = ""
        val trackers = linkedSetOf<String>()
        val webSeeds = linkedSetOf<String>()
        val exactSources = linkedSetOf<String>()
        val selected = linkedSetOf<Int>()
        for ((k, rawVal) in params) {
            val v = decodeSafe(rawVal).trim()
            when (k) {
                "xt" -> {
                    btihPattern.matchEntire(v)?.let { m ->
                        val token = m.groupValues[1]
                        val hex = if (token.length == 40) token.lowercase(Locale.ROOT) else base32ToHex(token)
                        if (hex.length == 40 && v1Hex.isEmpty()) v1Hex = hex
                    }
                    btmhPattern.matchEntire(v)?.let { m ->
                        val hex = m.groupValues[1].lowercase(Locale.ROOT)
                        if (hex.length == 64 && v2Hex.isEmpty()) v2Hex = hex
                    }
                }
                "dn" -> if (dn.isEmpty() && v.isNotBlank() && v.length <= 512 && v.none(Char::isISOControl)) dn = v
                "tr" -> if (trackers.size < 40 && isSafeTrackerUrl(v)) trackers += v
                "ws" -> if (webSeeds.size < 8 && isSafeHttpSource(v)) webSeeds += v
                "xs" -> if (exactSources.size < 4 && isSafeHttpSource(v)) exactSources += v
                "so" -> selected.addAll(parseSelectIndices(v))
            }
        }
        if (v1Hex.isEmpty() && v2Hex.isEmpty()) {
            throw UserProblem("需要包含 BTIH (v1) 或 BTMH (v2) 标识的磁力链接")
        }
        val out = StringBuilder("magnet:?")
        var first = true
        fun append(key: String, value: String) {
            if (!first) out.append('&')
            first = false
            out.append(key).append('=').append(value)
        }
        if (v1Hex.isNotEmpty()) append("xt", "urn:btih:$v1Hex")
        if (v2Hex.isNotEmpty()) append("xt", "urn:btmh:1220$v2Hex")
        if (dn.isNotEmpty()) append("dn", URLEncoder.encode(dn, "UTF-8").replace("+", "%20"))
        for (tr in trackers) append("tr", URLEncoder.encode(tr, "UTF-8"))
        for (ws in webSeeds) append("ws", URLEncoder.encode(ws, "UTF-8"))
        for (xs in exactSources) append("xs", URLEncoder.encode(xs, "UTF-8"))
        if (selected.isNotEmpty()) append("so", selected.joinToString(","))
        return ParsedTorrentInput(
            canonical = out.toString(),
            v1Hex = v1Hex,
            v2Hex = v2Hex,
            displayName = dn,
            trackers = trackers.toList(),
            webSeeds = webSeeds.toList(),
            selectedIndices = selected,
            exactSources = exactSources.toList()
        )
    }

    fun parse(raw: String): String = parseDetailed(raw).canonical
}
