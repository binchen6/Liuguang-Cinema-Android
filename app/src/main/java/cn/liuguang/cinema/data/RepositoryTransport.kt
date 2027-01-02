package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A config request uses the OkHttp client identity. The generic web UA often returns a
 * landing page. Leave the DNS, redirect, public-only and response-size checks in Net. */
internal object RepositoryTransport {
    // Match the desktop subscription identity. Some multi-warehouse servers route
    // newer generic clients to a different, single-repository landing document.
    private val headers = mapOf("User-Agent" to "okhttp/3.12.11")

    internal const val PLAIN_HTTP_LIMIT = 6 * 1024 * 1024
    internal const val IMAGE_HTTP_LIMIT = 32 * 1024 * 1024

    suspend fun fetch(address: String, publicOnly: Boolean, timeoutSeconds: Long = 23) =
        Net.read(address,headers,limit=IMAGE_HTTP_LIMIT,publicOnly=publicOnly,timeoutSeconds=timeoutSeconds,allowAnyPort=true)

    /** Only a DNS failure on an explicitly typed public server may switch the
     * existing retry to the configured public client. LAN imports keep their route. */
    internal fun usePublicRetry(address: String, cause: Throwable?, provider: String): Boolean {
        if (cause !is UnknownHostException || PublicLookup.canonical(provider) == "system") return false
        val target = address.toHttpUrlOrNull() ?: return false
        return Net.publicEndpoint(target) && PublicLookup.allowedName(target.host.trimEnd('.'))
    }

    /** Retry a directly entered GET once within its remaining budget. Never retry a
     * status response, a TLS or parsing error, a child URL, a peer request or a refresh. */
    suspend fun fetchImport(address: String, publicOnly: Boolean, timeoutSeconds: Long = 23): WebResult {
        if (publicOnly) return fetch(address,true,timeoutSeconds)
        val started = System.nanoTime()
        return try { fetch(address,false,timeoutSeconds) }
        catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            // OkHttp wraps a dropped connection before the response headers in a plain
            // IOException. Never traverse a TLS, policy or protocol exception to retry it.
            val cause = generateSequence<Throwable>(failure) { it.cause }.take(4)
                .firstOrNull { it.javaClass != IOException::class.java }
            if (cause !is SocketException && cause !is SocketTimeoutException &&
                cause !is UnknownHostException && cause !is EOFException) throw failure
            val remaining = timeoutSeconds * 1000L - (System.nanoTime() - started) / 1_000_000L
            if (remaining < 1500L) throw failure
            withTimeoutOrNull(minOf(8000L,remaining)) {
                delay(360)
                fetch(address,usePublicRetry(address,cause,Net.lookup.provider),minOf(timeoutSeconds,8L))
            } ?: throw failure
        }
    }

    fun content(response: WebResult): String {
        val contentType = response.headers["Content-Type"].orEmpty()
        if (response.bytes.size <= PLAIN_HTTP_LIMIT) return content(response.bytes,contentType)
        val payload = imagePayload(response.bytes) ?: throw UserProblem("单次响应过大")
        if (payload.size > RepositoryInput.LIMIT) throw UserProblem("文件超过容量限制")
        return RepositoryInput.text(payload,"",RepositoryInput.LIMIT)
    }

    /** Keep the binary prefix out of charset detection. Image-disguised TVBox configs
     * (JPEG, PNG, GIF, WebP, BMP) append JSON, AES envelope, or "**" + Base64 after the image. */
    fun content(bytes: ByteArray, hint: String = ""): String {
        if (bytes.size > RepositoryInput.LIMIT) throw UserProblem("文件超过容量限制")
        imagePayload(bytes)?.let { return RepositoryInput.text(it) }
        return RepositoryInput.text(bytes,hint)
    }

    private fun imagePayload(bytes: ByteArray): ByteArray? {
        if (bytes.size <= 8) return null
        if (bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()) {
            for (i in bytes.size - 3 downTo 2) {
                if (bytes[i] == 0xff.toByte() && bytes[i + 1] == 0xd9.toByte())
                    return bytes.copyOfRange(i + 2, bytes.size)
            }
        }
        val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4e.toByte() && bytes[3] == 0x47.toByte()
        if (isPng) {
            for (i in bytes.size - 9 downTo 8) {
                if (bytes[i] == 0x49.toByte() && bytes[i + 1] == 0x45.toByte() &&
                    bytes[i + 2] == 0x4e.toByte() && bytes[i + 3] == 0x44.toByte()) {
                    val after = i + 8
                    if (after < bytes.size) return bytes.copyOfRange(after, bytes.size)
                }
            }
        }
        val isGif = bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()
        val isWebp = bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() && bytes[8] == 0x57.toByte() &&
            bytes[9] == 0x45.toByte() && bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
        val isBmp = bytes[0] == 0x42.toByte() && bytes[1] == 0x4d.toByte()
        if (isPng || isGif || isWebp || isBmp) {
            for (i in bytes.size - 3 downTo 4) {
                if (bytes[i] == '*'.code.toByte() && bytes[i + 1] == '*'.code.toByte()) {
                    return bytes.copyOfRange(i + 2, bytes.size)
                }
            }
        }
        return null
    }

    /** TVBox data envelope, not authentication. Both parameters are in the document.
     * No external key, network fallback, execution or recursive decoding. */
    fun unpack(value: String): String? {
        val binaryHeader = value.startsWith("2423")
        if (!binaryHeader && !value.startsWith("$#")) return null
        if (value.length > RepositoryInput.LIMIT) throw invalid()
        try {
            val raw = if (binaryHeader) value.filterNot(Char::isWhitespace) else value
            val start = if (binaryHeader) 4 else 2
            val end = if (binaryHeader) raw.indexOf("2324",start) else raw.indexOf("#$",start)
            val trailer = if (binaryHeader) 26 else 13
            if (end !in (start+1)..(start+512) || end + start + trailer + 32 > raw.length) throw invalid()
            val label = raw.substring(start,end)
            val suffix = raw.takeLast(trailer)
            val key = if (binaryHeader) utf8(unhex(label)) else label
            // The field is 13 bytes, not necessarily an epoch timestamp.
            val iv = if (binaryHeader) unhex(suffix) else suffix.toByteArray()
            if (key.isBlank() || iv.size != 13) throw invalid()
            val payload = raw.substring(end + start,raw.length-trailer).trim()
            if (payload.isEmpty() || payload.length % 32 != 0) throw invalid()
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(field(key),"AES"),IvParameterSpec(iv + byteArrayOf(48,48,48)))
            val decrypted = cipher.doFinal(unhex(payload))
            val decoded = try {
                utf8(decrypted)
            } catch (_: java.nio.charset.CharacterCodingException) {
                String(decrypted, java.nio.charset.Charset.forName("GB18030"))
            }
            return decoded.trimStart('\uFEFF').trim()
        } catch (_: GeneralSecurityException) { throw invalid() }
        catch (_: java.nio.charset.CharacterCodingException) { throw invalid() }
    }

    private fun invalid() = UserProblem("仓库配置封装不完整或格式不支持，请检查地址或重新获取配置")
    private fun field(value: String) = value.take(16).padEnd(16,'0').toByteArray().copyOf(16)
    private fun utf8(bytes: ByteArray) = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    private fun unhex(value: String): ByteArray {
        if (value.length % 2 != 0) throw invalid()
        return ByteArray(value.length/2) { i ->
            val high = value[i*2].digitToIntOrNull(16) ?: throw invalid()
            val low = value[i*2+1].digitToIntOrNull(16) ?: throw invalid()
            ((high shl 4) or low).toByte()
        }
    }
}
