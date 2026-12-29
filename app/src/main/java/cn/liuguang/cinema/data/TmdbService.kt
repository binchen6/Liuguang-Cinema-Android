package cn.liuguang.cinema.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TmdbSummary(
    val id: Int,
    val mediaType: String, // "movie" or "tv"
    val title: String,
    val originalTitle: String,
    val posterPath: String,   // relative path e.g. "/abc.jpg"
    val backdropPath: String, // relative path e.g. "/xyz.jpg"
    val rating: Float,
    val year: String,
    val genres: List<String>,
    val overview: String
)

data class TmdbCast(
    val name: String,
    val character: String,
    val profilePath: String   // relative path e.g. "/p.jpg"
)

data class TmdbEpisodeMeta(
    val season: Int,
    val episode: Int,
    val name: String,
    val overview: String,
    val stillPath: String,    // relative path e.g. "/s.jpg"
    val runtime: Int
)

data class TmdbDetail(
    val summary: TmdbSummary,
    val runtime: Int,
    val tagline: String,
    val cast: List<TmdbCast>,
    val episodes: Map<Int, TmdbEpisodeMeta>
)

/** Optional, non-destructive TMDB metadata overlay service.
 * NEVER mutates Episode.name, Film.year, Film.area, or Film.director so history keys,
 * resume points, episode ordering, and cross-device WorkMatch remain intact. */
object TmdbService {
    const val KEY_ENABLED = "tmdb.enabled"
    const val KEY_API_KEY = "tmdb.apiKey"
    const val KEY_API_BASE = "tmdb.apiBase"
    const val KEY_IMAGE_BASE = "tmdb.imageBase"
    const val DEFAULT_API_BASE = "https://api.themoviedb.org/3"
    const val DEFAULT_IMAGE_BASE = "https://image.tmdb.org/t/p/"

    private const val POSITIVE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val NEGATIVE_TTL_MS = 6L * 60 * 60 * 1000
    private const val MAX_MEM_ENTRIES = 192
    private const val MAX_DISK_ENTRIES = 384

    private val limiter = Semaphore(4)
    private val seasonPatterns = listOf(
        Regex("""(?:第\s*([0-9一二三四五六七八九十]+)\s*季)"""),
        Regex("""(?i)\bS(?:eason)?\s*0?([1-9][0-9]?)\b""")
    )
    private val noiseTokens = Regex(
        """(?i)(?:\[[^\]]*\]|【[^】]*】|\((?:19|20)\d{2}\)|\b(?:4K|2160p|1080p|720p|HDR|DV|HEVC|H\.?26[45]|HD|BD|TC|TS|CAM|BluRay|WEB-?DL|WEBRip|Remux|AAC|AC3|DTS)\b|更新至\s*\d+\s*集|全\s*\d+\s*集|已完结|完结|国语|粤语|中字|双语|简体|繁体|高清|超清|蓝光|未删减|修复版|导演剪辑版)"""
    )
    private val whitespace = Regex("""\s+""")
    private val yearRegex = Regex("""(19|20)\d{2}""")

    private data class CacheEntry(val expiresAt: Long, val payload: String)

    private val memCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > MAX_MEM_ENTRIES
    }

    // System-proxy-aware client (intentionally NOT Proxy.NO_PROXY) so Clash/v2ray/Fake-IP work in China.
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Net.fastDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun isEnabled(store: Vault): Boolean =
        !store.flag("private") && store.flag(KEY_ENABLED, false) && store.string(KEY_API_KEY).isNotBlank()

    fun apiBase(store: Vault): String = sanitizeBase(store.string(KEY_API_BASE), DEFAULT_API_BASE, trailingSlash = false)
    fun imageBase(store: Vault): String = sanitizeBase(store.string(KEY_IMAGE_BASE), DEFAULT_IMAGE_BASE, trailingSlash = true)

    fun sanitizeBase(raw: String, fallback: String, trailingSlash: Boolean): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        val candidate = if (trimmed.endsWith('/')) trimmed else "$trimmed/"
        if (!candidate.startsWith("https://", ignoreCase = true) || !Net.isPublicEndpoint(candidate)) return fallback
        val clean = candidate.substringBefore('?').substringBefore('#')
        return if (trailingSlash) clean else clean.trimEnd('/')
    }

    fun imageUrl(store: Vault, relativePath: String, size: String = "w500"): String {
        val path = relativePath.trim()
        if (!path.startsWith('/') || path.length !in 5..128 || ".." in path || '?' in path || '#' in path) return ""
        val safeSize = size.takeIf { it in setOf("w185", "w300", "w342", "w500", "w780", "w1280", "original") } ?: "w500"
        return "${imageBase(store)}$safeSize$path"
    }

    fun clearMemoryCache() {
        synchronized(memCache) { memCache.clear() }
    }

    fun clearCache(context: Context) {
        clearMemoryCache()
        runCatching {
            val dir = File(context.cacheDir, "tmdb")
            if (dir.isDirectory) dir.listFiles()?.forEach { it.delete() }
        }
    }

    internal data class ParsedTitle(val title: String, val season: Int?, val year: String)

    internal fun parseTitle(rawTitle: String, rawYear: String = ""): ParsedTitle {
        var working = rawTitle.trim()
        var season: Int? = null
        for (pat in seasonPatterns) {
            val m = pat.find(working)
            if (m != null) {
                season = chineseOrArabicInt(m.groupValues[1])
                working = working.removeRange(m.range)
                break
            }
        }
        val year = yearRegex.find(rawYear)?.value
            ?: yearRegex.find(working)?.value.orEmpty()
        working = noiseTokens.replace(working, " ")
        working = working.replace(Regex("""[·•:：/\\|]+$"""), "")
        working = whitespace.replace(working, " ").trim()
        return ParsedTitle(working.ifBlank { rawTitle.trim() }, season, year)
    }

    private fun chineseOrArabicInt(raw: String): Int? {
        raw.toIntOrNull()?.let { return it.takeIf { n -> n in 1..50 } }
        val map = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10)
        return when {
            raw == "十" -> 10
            raw.length == 1 -> map[raw[0]]
            raw.length == 2 && raw[0] == '十' -> 10 + (map[raw[1]] ?: return null)
            raw.length == 2 && raw[1] == '十' -> (map[raw[0]] ?: return null) * 10
            raw.length == 3 && raw[1] == '十' -> {
                val tens = map[raw[0]] ?: return null
                val ones = map[raw[2]] ?: return null
                (tens * 10 + ones).takeIf { it in 1..50 }
            }
            else -> null
        }
    }

    private fun matchConfidence(query: String, queryYear: String, candidateTitle: String, origTitle: String, candidateYear: String, preferTv: Boolean, isTv: Boolean): Int {
        val q = query.lowercase(Locale.ROOT).replace(Regex("""[\s:：·\-_.,!?！？，。]+"""), "")
        val c1 = candidateTitle.lowercase(Locale.ROOT).replace(Regex("""[\s:：·\-_.,!?！？，。]+"""), "")
        val c2 = origTitle.lowercase(Locale.ROOT).replace(Regex("""[\s:：·\-_.,!?！？，。]+"""), "")
        if (q.isEmpty()) return 0
        var score = when {
            q == c1 || q == c2 -> 90
            c1.startsWith(q) || q.startsWith(c1) || (c2.isNotEmpty() && (c2.startsWith(q) || q.startsWith(c2))) -> 72
            c1.contains(q) || q.contains(c1) -> 55
            else -> 0
        }
        if (queryYear.isNotEmpty() && candidateYear.isNotEmpty()) {
            val qy = queryYear.toIntOrNull()
            val cy = candidateYear.toIntOrNull()
            if (qy != null && cy != null) {
                score += when (kotlin.math.abs(qy - cy)) {
                    0 -> 20
                    1 -> 8
                    else -> -25
                }
            }
        }
        if (preferTv == isTv) score += 5
        return score.coerceAtLeast(0)
    }

    private fun cacheDir(context: Context): File = File(context.cacheDir, "tmdb").apply {
        if (!exists()) mkdirs()
    }

    private fun readCache(context: Context, key: String, allowDisk: Boolean): String? {
        val now = System.currentTimeMillis()
        synchronized(memCache) {
            memCache[key]?.let { entry ->
                if (entry.expiresAt > now) return entry.payload
                memCache.remove(key)
            }
        }
        if (!allowDisk) return null
        val file = File(cacheDir(context), "$key.json")
        if (!file.isFile || file.length() > 512 * 1024L) return null
        return runCatching {
            val doc = JSONObject(file.readText(Charsets.UTF_8))
            val exp = doc.optLong("exp", 0L)
            if (exp <= now) { file.delete(); return null }
            val payload = doc.optString("payload")
            synchronized(memCache) { memCache[key] = CacheEntry(exp, payload) }
            payload
        }.getOrNull()
    }

    private val diskLock = Any()

    private fun writeCache(context: Context, key: String, payload: String, positive: Boolean, allowDisk: Boolean) {
        val exp = System.currentTimeMillis() + if (positive) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
        synchronized(memCache) { memCache[key] = CacheEntry(exp, payload) }
        if (!allowDisk) return
        synchronized(diskLock) {
            runCatching {
                val dir = cacheDir(context)
                val file = File(dir, "$key.json")
                val tmp = File(dir, "$key.json.tmp")
                tmp.writeText(JSONObject().put("exp", exp).put("payload", payload).toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmp.delete()
                }
                val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
                if (all.size > MAX_DISK_ENTRIES) {
                    all.sortBy { it.lastModified() }
                    for (i in 0 until (all.size - MAX_DISK_ENTRIES)) all[i].delete()
                }
            }
        }
    }

    private suspend fun getJson(store: Vault, path: String, params: Map<String, String> = emptyMap()): JSONObject? {
        val apiKey = store.string(KEY_API_KEY).trim()
        if (apiKey.isEmpty() || store.flag("private")) return null
        val isBearer = apiKey.length > 48 || '.' in apiKey
        val base = apiBase(store)
        val url = buildString {
            append(base).append(path)
            var first = true
            fun addParam(k: String, v: String) {
                append(if (first) '?' else '&')
                first = false
                append(URLEncoder.encode(k, "UTF-8")).append('=').append(URLEncoder.encode(v, "UTF-8"))
            }
            if (!isBearer) addParam("api_key", apiKey)
            addParam("language", "zh-CN")
            params.forEach { (k, v) -> if (v.isNotBlank()) addParam(k, v) }
        }
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val retryWaitMs = java.util.concurrent.atomic.AtomicLong(0L)
            val result = limiter.withPermit {
                currentCoroutineContext().ensureActive()
                val req = Request.Builder().url(url).apply {
                    header("Accept", "application/json")
                    if (isBearer) header("Authorization", "Bearer $apiKey")
                }.build()
                val call = client.newCall(req)
                kotlinx.coroutines.suspendCancellableCoroutine<JSONObject?> { cont ->
                    cont.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : okhttp3.Callback {
                        override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                            if (cont.isActive) cont.resume(null) {}
                        }
                        override fun onResponse(call: okhttp3.Call, resp: okhttp3.Response) {
                            resp.use {
                                if (it.code == 429 && attempt == 1) {
                                    retryWaitMs.set((it.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 5L) ?: 2L) * 1000L)
                                    if (cont.isActive) cont.resume(null) {}
                                    return
                                }
                                if (it.code !in 200..299) {
                                    if (cont.isActive) cont.resume(null) {}
                                    return
                                }
                                val body = it.body?.string()
                                val parsed = body?.let { s -> runCatching { JSONObject(s) }.getOrNull() }
                                if (cont.isActive) cont.resume(parsed) {}
                            }
                        }
                    })
                }
            }
            if (result != null) return result
            val wait = retryWaitMs.get()
            if (wait > 0L) {
                kotlinx.coroutines.delay(wait)
                if (store.flag("private")) return null
                continue
            }
            return null
        }
        return null
    }

    suspend fun testConnection(store: Vault): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val apiKey = store.string(KEY_API_KEY).trim()
        if (apiKey.isEmpty()) return@withContext false to "请先填写 TMDB API Key 或 Read Access Token"
        val prevPrivate = store.flag("private")
        if (prevPrivate) return@withContext false to "无痕模式下暂停外部请求，请先关闭无痕浏览"
        val res = getJson(store, "/configuration")
        if (res != null && res.has("images")) true to "TMDB 连接成功"
        else false to "无法连接 TMDB，请检查密钥、网络或镜像地址"
    }

    /** Memory-only synchronous cache lookup safe for Compose composition (zero disk I/O). */
    fun cachedSummaryInMemory(store: Vault, film: Film): TmdbSummary? {
        if (!isEnabled(store) || film.name.isBlank()) return null
        val parsed = parseTitle(film.name, film.year)
        val key = "sum_" + "${parsed.title}|${parsed.year}".sha256().take(24)
        val now = System.currentTimeMillis()
        val raw = synchronized(memCache) {
            memCache[key]?.takeIf { it.expiresAt > now }?.payload
        } ?: return null
        if (raw.isEmpty() || raw == "{}") return null
        return runCatching { parseSummaryJson(JSONObject(raw)) }.getOrNull()
    }

    fun cachedSummary(context: Context, store: Vault, film: Film): TmdbSummary? {
        if (!isEnabled(store) || film.name.isBlank()) return null
        val parsed = parseTitle(film.name, film.year)
        val key = "sum_" + "${parsed.title}|${parsed.year}".sha256().take(24)
        val raw = readCache(context, key, allowDisk = !store.flag("private")) ?: return null
        if (raw.isEmpty() || raw == "{}") return null
        return runCatching { parseSummaryJson(JSONObject(raw)) }.getOrNull()
    }

    suspend fun searchSummary(context: Context, store: Vault, film: Film): TmdbSummary? = withContext(Dispatchers.IO) {
        if (!isEnabled(store) || film.name.isBlank() || store.flag("private")) return@withContext null
        val parsed = parseTitle(film.name, film.year)
        val key = "sum_" + "${parsed.title}|${parsed.year}".sha256().take(24)
        val allowDisk = !store.flag("private")
        readCache(context, key, allowDisk)?.let { cached ->
            return@withContext if (cached.isEmpty() || cached == "{}") null
            else runCatching { parseSummaryJson(JSONObject(cached)) }.getOrNull()
        }
        val preferTv = parsed.season != null || film.lines.any { it.episodes.size > 1 }
        val doc = getJson(store, "/search/multi", mapOf("query" to parsed.title, "include_adult" to "false"))
            ?: return@withContext null
        val results = doc.optJSONArray("results") ?: JSONArray()
        var best: Pair<TmdbSummary, Int>? = null
        for (i in 0 until minOf(10, results.length())) {
            val row = results.optJSONObject(i) ?: continue
            val type = row.text("media_type")
            if (type != "movie" && type != "tv") continue
            val title = row.text("title").ifBlank { row.text("name") }
            val orig = row.text("original_title").ifBlank { row.text("original_name") }
            val date = row.text("release_date").ifBlank { row.text("first_air_date") }
            val year = date.take(4)
            val conf = matchConfidence(parsed.title, parsed.year, title, orig, year, preferTv, type == "tv")
            if (conf >= 80 && (best == null || conf > best.second)) {
                val sum = TmdbSummary(
                    id = row.optInt("id"),
                    mediaType = type,
                    title = title,
                    originalTitle = orig,
                    posterPath = row.text("poster_path"),
                    backdropPath = row.text("backdrop_path"),
                    rating = row.optDouble("vote_average", 0.0).toFloat(),
                    year = year,
                    genres = emptyList(),
                    overview = row.text("overview")
                )
                best = sum to conf
            }
        }
        if (store.flag("private")) return@withContext null
        val chosen = best?.first
        writeCache(context, key, chosen?.toJson()?.toString() ?: "{}", positive = chosen != null, allowDisk = allowDisk)
        chosen
    }

    suspend fun detail(context: Context, store: Vault, film: Film): TmdbDetail? = withContext(Dispatchers.IO) {
        if (!isEnabled(store) || film.name.isBlank() || film.publicOnly) return@withContext null
        val parsed = parseTitle(film.name, film.year)
        val allowDisk = !store.flag("private")
        val detKey = "det_" + "${parsed.title}|${parsed.year}|${parsed.season ?: 0}".sha256().take(24)
        readCache(context, detKey, allowDisk)?.let { cached ->
            return@withContext if (cached.isEmpty() || cached == "{}") null
            else runCatching { parseDetailJson(JSONObject(cached)) }.getOrNull()
        }
        val summary = searchSummary(context, store, film) ?: return@withContext null
        val path = if (summary.mediaType == "tv") "/tv/${summary.id}" else "/movie/${summary.id}"
        val doc = getJson(store, path, mapOf("append_to_response" to "credits")) ?: return@withContext null
        val genres = mutableListOf<String>()
        doc.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.text("name")?.takeIf { it.isNotBlank() }?.let(genres::add)
        }
        val enriched = summary.copy(
            genres = genres,
            overview = doc.text("overview").ifBlank { summary.overview },
            posterPath = doc.text("poster_path").ifBlank { summary.posterPath },
            backdropPath = doc.text("backdrop_path").ifBlank { summary.backdropPath },
            rating = doc.optDouble("vote_average", summary.rating.toDouble()).toFloat()
        )
        val cast = mutableListOf<TmdbCast>()
        doc.optJSONObject("credits")?.optJSONArray("cast")?.let { arr ->
            for (i in 0 until minOf(18, arr.length())) {
                val c = arr.optJSONObject(i) ?: continue
                val name = c.text("name")
                if (name.isBlank()) continue
                cast += TmdbCast(name, c.text("character"), c.text("profile_path"))
            }
        }
        val episodes = linkedMapOf<Int, TmdbEpisodeMeta>()
        if (summary.mediaType == "tv") {
            val seasonNo = parsed.season ?: 1
            val seasonDoc = getJson(store, "/tv/${summary.id}/season/$seasonNo")
            seasonDoc?.optJSONArray("episodes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val num = e.optInt("episode_number", -1)
                    if (num > 0) {
                        episodes[num] = TmdbEpisodeMeta(
                            season = seasonNo,
                            episode = num,
                            name = e.text("name"),
                            overview = e.text("overview"),
                            stillPath = e.text("still_path"),
                            runtime = e.optInt("runtime", 0)
                        )
                    }
                }
            }
        }
        val runtime = doc.optInt("runtime", 0).takeIf { it > 0 }
            ?: doc.optJSONArray("episode_run_time")?.optInt(0, 0) ?: 0
        val result = TmdbDetail(enriched, runtime, doc.text("tagline"), cast, episodes)
        if (store.flag("private")) return@withContext null
        writeCache(context, detKey, result.toJson().toString(), positive = true, allowDisk = allowDisk)
        result
    }

    private fun TmdbSummary.toJson() = JSONObject()
        .put("id", id).put("type", mediaType).put("title", title).put("orig", originalTitle)
        .put("poster", posterPath).put("backdrop", backdropPath).put("rating", rating.toDouble())
        .put("year", year).put("genres", JSONArray(genres)).put("overview", overview)

    private fun parseSummaryJson(o: JSONObject): TmdbSummary {
        val g = mutableListOf<String>()
        o.optJSONArray("genres")?.let { arr -> for (i in 0 until arr.length()) g += arr.optString(i) }
        return TmdbSummary(
            o.optInt("id"), o.text("type"), o.text("title"), o.text("orig"),
            o.text("poster"), o.text("backdrop"), o.optDouble("rating", 0.0).toFloat(),
            o.text("year"), g, o.text("overview")
        )
    }

    private fun TmdbDetail.toJson(): JSONObject {
        val castArr = JSONArray()
        cast.forEach { castArr.put(JSONObject().put("n", it.name).put("c", it.character).put("p", it.profilePath)) }
        val epObj = JSONObject()
        episodes.forEach { (num, ep) ->
            epObj.put(num.toString(), JSONObject()
                .put("s", ep.season).put("e", ep.episode).put("n", ep.name)
                .put("o", ep.overview).put("i", ep.stillPath).put("r", ep.runtime))
        }
        return JSONObject().put("sum", summary.toJson()).put("rt", runtime).put("tag", tagline)
            .put("cast", castArr).put("eps", epObj)
    }

    private fun parseDetailJson(o: JSONObject): TmdbDetail {
        val sum = parseSummaryJson(o.getJSONObject("sum"))
        val cast = mutableListOf<TmdbCast>()
        o.optJSONArray("cast")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                cast += TmdbCast(c.text("n"), c.text("c"), c.text("p"))
            }
        }
        val eps = linkedMapOf<Int, TmdbEpisodeMeta>()
        o.optJSONObject("eps")?.let { obj ->
            for (k in obj.keys()) {
                val e = obj.optJSONObject(k) ?: continue
                val num = k.toIntOrNull() ?: continue
                eps[num] = TmdbEpisodeMeta(e.optInt("s"), e.optInt("e"), e.text("n"), e.text("o"), e.text("i"), e.optInt("r"))
            }
        }
        return TmdbDetail(sum, o.optInt("rt"), o.text("tag"), cast, eps)
    }
}
