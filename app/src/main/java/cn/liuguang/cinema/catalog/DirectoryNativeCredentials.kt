package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.SiteAccounts
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.data.sha256
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Encrypted, strictly repository-scoped storage for native-scanned spider
 * credentials (preferences rejected by DirectoryOptions and small text files).
 * Never synced, never shared across repositories, cleared only for this repo. */
internal object DirectoryNativeCredentials {
    const val MAX_TOTAL = 131072
    const val MAX_PREF_VALUE = 32768
    const val MAX_FILE_BYTES = 65536
    private const val LOG_TAG = "AuthPersist"
    private const val MAX_NAMESPACES = 32
    private const val MAX_PREFS_PER_NS = 48
    private const val MAX_FILES = 48
    private val safeRoot = Regex("""^(?:files|cache|ext_files(?:_[A-Za-z0-9._-]{1,32})?|ext_cache|no_backup|app_[A-Za-z0-9._-]{1,32})$""")
    private val safeSegment = Regex("""^[A-Za-z0-9._() @+=,~\u4E00-\u9FFF-]{1,80}$""")
    private val excludedSuffix = Regex("""(?i)\.(?:so|dex|jar|png|jpe?g|webp|gif|zip|db|sqlite|tmp|part)$""")
    private val cacheCredHint = Regex(
        """(?i)(?:cookie|token|ck|auth|login|session|pan|drive|quark|qk[_-]|uc[_-]|baidu|bduss|bili|ali|alipan|aliyun|115|123|tianyi|ctyun|ecloud|cloud189|xunlei|thunder|pikpak|config|(?:^|[._-])(?:qk|uc|bd)(?:$|[._-]))"""
    )
    private val credPrefHint = Regex(
        """(?i)(?:cookie|token|auth|login|session|sessdata|bduss|__puus|__pus|quark|qk[_-]?ck|baidu|bili|alipan|aliyun|aliyundrive|pikpak|tianyi|ctyun|ecloud|cloud189|xunlei|thunder|uc[_-]|(?:uc|bd|ali|pan)ck|(?:^|[._-])(?:ck|uc|bd|ali|pan)(?:$|[._-])|(?:115|123)(?:[._-]?(?:ck|cookie|token|auth|pan)|pan)|(?:ck|cookie|token)[_-]?(?:115|123)|(?:^|[._-])(?:115|123)(?:$|[._-]))"""
    )
    private val ucMatch = Regex("(?i)(?:^|[._-])uc(?:[._-]|$|cookie|ck|token|pan)")
    private val aliMatch = Regex("(?i)(?:^|[._-])(?:ali|alipan|aliyun|aliyundrive)(?:[._-]|$|token|cookie|ck|drive|pan)")

    fun vaultKey(source: String): String = "local.repoNativeCreds.v1." + source.sha256()

    @JvmStatic fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(java.util.Locale.ROOT, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    @JvmStatic fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    /** Redacted diagnostic logging: hash prefixes, key/file names, sizes and hit states only. */
    @JvmStatic fun debugLog(message: String) {
        if (!cn.liuguang.cinema.BuildConfig.DEBUG) return
        try {
            android.util.Log.d(LOG_TAG, "[AuthPersist] $message")
        } catch (_: Throwable) {
            // Unit-test Android stubs do not implement Log.
        }
    }

    private fun isSafeRelPath(relPath: String): Boolean {
        if (relPath.isEmpty() || relPath.length > 512 || '\\' in relPath || relPath.any(Char::isISOControl)) return false
        val parts = relPath.split('/')
        if (parts.size < 2 || parts.size > 6 || !safeRoot.matches(parts[0])) return false
        for (i in 1 until parts.size) {
            val part = parts[i]
            if (part == "." || part == ".." || !safeSegment.matches(part)) return false
        }
        return true
    }

    @JvmStatic fun safeRelPath(relPath: String): Boolean = isSafeRelPath(relPath)

    @JvmStatic fun isEligibleFile(relPath: String, bytes: ByteArray?): Boolean {
        if (!isSafeRelPath(relPath) || excludedSuffix.containsMatchIn(relPath)) return false
        if (bytes == null) return true
        if (bytes.size > MAX_FILE_BYTES) return false
        return bytes.none { it == 0.toByte() }
    }

    @JvmStatic fun isCredentialCacheCandidate(relPath: String): Boolean =
        providerForFile(relPath) != null || cacheCredHint.containsMatchIn(relPath.substringAfterLast('/'))

    @JvmStatic fun shouldPreferLocalPref(
        localOverrides: Set<String>, data: Map<String, Any?>, key: String
    ): Boolean = localOverrides.contains(key) && data.containsKey(key)

    /** Applies a Vault-restored preference into a live session map. Cold-start restored
     * entries join localOverrides so the account bridge cannot shadow them, while
     * explicit local writes/clears already made in this session are never regressed. */
    @JvmStatic fun restorePrefEntry(
        data: MutableMap<String, Any>, localOverrides: MutableSet<String>, locallyCleared: Set<String>,
        key: String, value: Any?
    ) {
        if (key.isEmpty() || key in locallyCleared) return
        if (value !is String && value !is Boolean && value !is Number) return
        if (!localOverrides.contains(key)) data[key] = value
        localOverrides.add(key)
    }

    @JvmStatic fun resolvePrefString(
        data: Map<String, Any?>, localOverrides: Set<String>, key: String,
        fallback: String?, bridgeLookup: java.util.function.Function<String, String?>
    ): String? {
        if (!shouldPreferLocalPref(localOverrides, data, key)) {
            val token = bridgeLookup.apply(key)
            if (token != null) return token.ifEmpty { fallback }
        }
        val raw = data[key] ?: return fallback
        return when (raw) {
            is String -> raw
            is Boolean, is Number -> raw.toString()
            else -> fallback
        }
    }

    /** Pure reconciliation decision for disk files vs Vault-persisted hashes.
     * Values in [before] and [after] are content hashes; [persistedHashes] maps a relative
     * path to the hash last known to be stored in Vault. Returns rel -> true (read & save)
     * or rel -> false (record deletion). Host-synced placeholders are never captured. */
    @JvmStatic fun fileRelsToPersist(
        before: Map<String, String>, after: Map<String, String>,
        persistedHashes: Map<String, String>, unmodifiedSyncedRels: Set<String>
    ): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>()
        for (removed in before.keys) {
            if (!after.containsKey(removed) && removed !in unmodifiedSyncedRels) out[removed] = false
        }
        for ((rel, hash) in after) {
            if (rel in unmodifiedSyncedRels || out.containsKey(rel)) continue
            if (hash != persistedHashes[rel]) out[rel] = true
        }
        return out
    }

    /** Filters a staged delta captured during a non-interactive read-only call
     * so internal timestamps/caches never get persisted while real auth writes survive. */
    @JvmStatic fun filterCredentialsOnly(deltaRaw: String): String? {
        if (deltaRaw.isBlank() || deltaRaw.length > MAX_TOTAL) return null
        val delta = runCatching { JSONObject(deltaRaw) }.getOrNull() ?: return null
        val out = JSONObject()

        val prefsOut = JSONObject()
        delta.optJSONObject("prefs")?.let { prefDelta ->
            for (ns in prefDelta.keys()) {
                if (ns.length !in 1..256 || ns.any(Char::isISOControl)) continue
                val row = prefDelta.optJSONArray(ns) ?: continue
                if (row.length() != 2 || row.opt(0) !is Boolean) continue
                val changes = row.optJSONObject(1) ?: continue
                val filtered = JSONObject()
                for (key in changes.keys()) {
                    if (key.length !in 1..256 || key.any(Char::isISOControl)) continue
                    val credentialKey = SiteAccounts.preferenceKey(ns, key) != null || credPrefHint.containsMatchIn(key)
                    if (changes.isNull(key)) {
                        if (credentialKey) filtered.put(key, JSONObject.NULL)
                        continue
                    }
                    val value = changes.opt(key) as? String ?: continue
                    if (value.isBlank() || value.length > MAX_PREF_VALUE || value.contains("lg_site=")) continue
                    if (credentialKey) {
                        filtered.put(key, value)
                    }
                }
                if (filtered.length() > 0) {
                    prefsOut.put(ns, JSONArray().put(false).put(filtered))
                }
            }
        }
        if (prefsOut.length() > 0) out.put("prefs", prefsOut)

        val filesOut = JSONObject()
        delta.optJSONObject("files")?.let { fileDelta ->
            for (rel in fileDelta.keys()) {
                if (!isEligibleFile(rel, null) || !isCredentialCacheCandidate(rel)) continue
                if (fileDelta.isNull(rel)) {
                    filesOut.put(rel, JSONObject.NULL)
                    continue
                }
                val content = fileDelta.opt(rel) as? String ?: continue
                if (content.isBlank() || '\u0000' in content || content.contains("lg_site=")) continue
                if (content.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES) {
                    filesOut.put(rel, content)
                }
            }
        }
        if (filesOut.length() > 0) out.put("files", filesOut)

        if (out.length() == 0) return null
        return out.toString()
    }

    @JvmStatic fun providerForFile(relPath: String): LoginSite? {
        val name = relPath.substringAfterLast('/').lowercase()
        return when {
            name.contains("quark") || name.startsWith("qk_") || name.startsWith("qk-") ||
                name == "qk" || name == "qk.txt" || name == "qk.cookie" -> LoginSite.QUARK
            name.contains("uc_") || name.startsWith("uc-") || name == ".uc" || name == "uc.txt" ||
                name == "uc.cookie" || name == "uc_token" || name == "uctvtoken" ||
                name == "uctvtoken.txt" || name == "uc_ck" ||
                name.startsWith("pan_uc") || name.endsWith("_uc.txt") -> LoginSite.UC
            name.contains("baidu") || name.contains("bduss") || name.startsWith("bd_") ||
                name.startsWith("bd-") || name == "bd" || name == "bd.txt" || name == "bd.cookie" -> LoginSite.BAIDU
            name.contains("bili") -> LoginSite.BILI
            name.contains("alipan") || name.contains("aliyun") || name.startsWith("ali_") ||
                name.startsWith("ali-") || name == "ali" || name == "ali.txt" || name == "ali.cookie" ||
                name == "ali_tk" || name == "ali_tk.txt" || name == ".ali" || name == ".aliyun" -> LoginSite.ALI
            else -> null
        }
    }

    fun read(store: Vault, source: String): String = synchronized(store) {
        if (source.isBlank() || store.flag("private")) return@synchronized "{}"
        store.string(vaultKey(source), "{}").ifBlank { "{}" }
    }

    fun merge(raw: String, deltaRaw: String): String {
        if (deltaRaw.isBlank() || deltaRaw.length > MAX_TOTAL) return raw.ifBlank { "{}" }
        val root = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val delta = runCatching { JSONObject(deltaRaw) }.getOrNull() ?: return root.toString()
        val prefs = root.optJSONObject("prefs") ?: JSONObject()
        delta.optJSONObject("prefs")?.let { prefDelta ->
            for (ns in prefDelta.keys()) {
                if (ns.length !in 1..256 || ns.any(Char::isISOControl)) continue
                val row = prefDelta.optJSONArray(ns) ?: continue
                if (row.length() != 2 || row.opt(0) !is Boolean) continue
                val clear = row.getBoolean(0)
                val target = if (clear) JSONObject() else (prefs.optJSONObject(ns) ?: JSONObject())
                val changes = row.optJSONObject(1) ?: JSONObject()
                for (key in changes.keys()) {
                    if (key.length !in 1..256 || key.any(Char::isISOControl)) continue
                    if (changes.isNull(key)) target.remove(key)
                    else {
                        val value = changes.opt(key) as? String ?: continue
                        if (value.length <= MAX_PREF_VALUE && (target.has(key) || target.length() < MAX_PREFS_PER_NS)) {
                            target.put(key, value)
                        }
                    }
                }
                if (target.length() == 0) prefs.remove(ns)
                else if (prefs.has(ns) || prefs.length() < MAX_NAMESPACES) prefs.put(ns, target)
            }
        }
        if (prefs.length() == 0) root.remove("prefs") else root.put("prefs", prefs)

        val files = root.optJSONObject("files") ?: JSONObject()
        delta.optJSONObject("files")?.let { fileDelta ->
            for (rel in fileDelta.keys()) {
                if (!isEligibleFile(rel, null)) continue
                if (fileDelta.isNull(rel)) files.remove(rel)
                else {
                    val content = fileDelta.opt(rel) as? String ?: continue
                    val size = content.toByteArray(Charsets.UTF_8).size
                    if (size <= MAX_FILE_BYTES && '\u0000' !in content) {
                        if (!files.has(rel) && files.length() >= MAX_FILES) {
                            // Prefer evicting an older non-provider cache entry instead of dropping new credentials.
                            val victim = files.keys().asSequence().firstOrNull { providerForFile(it) == null }
                                ?: if (providerForFile(rel) != null) files.keys().asSequence().firstOrNull() else null
                            if (victim != null) files.remove(victim) else continue
                        }
                        files.put(rel, content)
                    }
                }
            }
        }
        if (files.length() == 0) root.remove("files") else root.put("files", files)

        var encoded = root.toString()
        while (encoded.length > MAX_TOTAL && files.length() > 0) {
            val victim = files.keys().asSequence().firstOrNull { providerForFile(it) == null }
                ?: break
            files.remove(victim)
            if (files.length() == 0) root.remove("files") else root.put("files", files)
            encoded = root.toString()
        }
        return if (encoded.length <= MAX_TOTAL) encoded else raw.ifBlank { "{}" }
    }

    /** Merges two staged delta JSON strings while preserving the delta schema
     * (`prefs[ns] = [clear: Boolean, {k: v | null}]` and `files[rel] = text | null`). */
    fun mergeDeltas(firstRaw: String, secondRaw: String): String {
        if (firstRaw.isBlank()) return secondRaw.ifBlank { "{}" }
        if (secondRaw.isBlank() || secondRaw.length > MAX_TOTAL) return firstRaw
        val first = runCatching { JSONObject(firstRaw) }.getOrNull() ?: return secondRaw
        val second = runCatching { JSONObject(secondRaw) }.getOrNull() ?: return firstRaw
        val out = JSONObject()

        val prefs = JSONObject()
        first.optJSONObject("prefs")?.let { p1 ->
            for (ns in p1.keys()) {
                val row = p1.optJSONArray(ns) ?: continue
                if (row.length() == 2 && row.opt(0) is Boolean) {
                    val vals = row.optJSONObject(1)?.let { JSONObject(it.toString()) } ?: JSONObject()
                    prefs.put(ns, JSONArray().put(row.getBoolean(0)).put(vals))
                }
            }
        }
        second.optJSONObject("prefs")?.let { p2 ->
            for (ns in p2.keys()) {
                if (ns.length !in 1..256 || ns.any(Char::isISOControl)) continue
                val row = p2.optJSONArray(ns) ?: continue
                if (row.length() != 2 || row.opt(0) !is Boolean) continue
                val clear2 = row.getBoolean(0)
                val existing = prefs.optJSONArray(ns)
                val clear1 = existing?.optBoolean(0) == true
                val target = if (clear2) JSONObject() else (existing?.optJSONObject(1) ?: JSONObject())
                val changes = row.optJSONObject(1) ?: JSONObject()
                for (key in changes.keys()) {
                    if (key.length !in 1..256 || key.any(Char::isISOControl)) continue
                    if (changes.isNull(key)) target.put(key, JSONObject.NULL)
                    else {
                        val value = changes.opt(key) as? String ?: continue
                        if (value.length <= MAX_PREF_VALUE && (target.has(key) || target.length() < MAX_PREFS_PER_NS)) {
                            target.put(key, value)
                        }
                    }
                }
                if (clear1 || clear2 || target.length() > 0) {
                    if (prefs.has(ns) || prefs.length() < MAX_NAMESPACES) {
                        prefs.put(ns, JSONArray().put(clear1 || clear2).put(target))
                    }
                }
            }
        }
        if (prefs.length() > 0) out.put("prefs", prefs)

        val files = JSONObject()
        first.optJSONObject("files")?.let { f1 ->
            for (rel in f1.keys()) {
                if (!isEligibleFile(rel, null)) continue
                if (f1.isNull(rel)) files.put(rel, JSONObject.NULL)
                else (f1.opt(rel) as? String)?.let { files.put(rel, it) }
            }
        }
        second.optJSONObject("files")?.let { f2 ->
            for (rel in f2.keys()) {
                if (!isEligibleFile(rel, null)) continue
                if (f2.isNull(rel)) files.put(rel, JSONObject.NULL)
                else {
                    val content = f2.opt(rel) as? String ?: continue
                    val size = content.toByteArray(Charsets.UTF_8).size
                    if (size <= MAX_FILE_BYTES && '\u0000' !in content &&
                        (files.has(rel) || files.length() < MAX_FILES)) {
                        files.put(rel, content)
                    }
                }
            }
        }
        if (files.length() > 0) out.put("files", files)

        val encoded = out.toString()
        return if (encoded.length <= MAX_TOTAL) encoded else firstRaw
    }

    fun save(store: Vault, source: String, deltaRaw: String): Boolean = synchronized(store) {
        if (source.isBlank() || store.flag("private") || deltaRaw.isBlank()) {
            debugLog("save skipped private=${store.flag("private")} chars=${deltaRaw.length}")
            return@synchronized false
        }
        val key = vaultKey(source)
        val before = store.string(key, "{}").ifBlank { "{}" }
        val after = merge(before, deltaRaw)
        if (after == before) return@synchronized false
        store.put(key, if (after == "{}") null else after)
        val root = runCatching { JSONObject(after) }.getOrNull()
        val prefCount = root?.optJSONObject("prefs")?.let { p -> p.keys().asSequence().count { ns -> (p.optJSONObject(ns)?.length() ?: 0) > 0 } } ?: 0
        val fileCount = root?.optJSONObject("files")?.length() ?: 0
        debugLog("saved vault=${key.takeLast(12)} deltaSha=${sha256Hex(deltaRaw).take(12)} deltaChars=${deltaRaw.length} prefs=$prefCount files=$fileCount")
        true
    }

    /** Clears only credentials belonging to [login] within this single repository. */
    fun clearProvider(store: Vault, source: String, login: LoginSite): Boolean = synchronized(store) {
        if (source.isBlank()) return@synchronized false
        val key = vaultKey(source)
        val raw = store.string(key)
        if (raw.isBlank()) return@synchronized false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@synchronized false
        var changed = false
        root.optJSONObject("prefs")?.let { prefs ->
            val namespaces = prefs.keys().asSequence().toList()
            for (ns in namespaces) {
                val obj = prefs.optJSONObject(ns) ?: continue
                val keys = obj.keys().asSequence().toList()
                for (k in keys) {
                    val mapped = SiteAccounts.preferenceKey(ns, k)?.let(SiteAccounts::alias)
                        ?: SiteAccounts.alias(k)
                    val matchesName = when (login) {
                        LoginSite.QUARK -> k.contains("quark", true) || k.contains("qk_", true)
                        LoginSite.UC -> ucMatch.containsMatchIn(k)
                        LoginSite.BAIDU -> k.contains("baidu", true) || k.contains("bduss", true) || k.contains("bd_ck", true) || k.contains("bd_cookie", true)
                        LoginSite.BILI -> k.contains("bili", true) || k.equals("SESSDATA", true)
                        LoginSite.ALI -> aliMatch.containsMatchIn(k)
                    }
                    if (mapped == login || matchesName) {
                        obj.remove(k)
                        changed = true
                    }
                }
                if (obj.length() == 0) prefs.remove(ns)
            }
            if (prefs.length() == 0) root.remove("prefs")
        }
        root.optJSONObject("files")?.let { files ->
            val paths = files.keys().asSequence().toList()
            for (rel in paths) {
                if (providerForFile(rel) == login) {
                    files.remove(rel)
                    changed = true
                }
            }
            if (files.length() == 0) root.remove("files")
        }
        if (changed) store.put(key, if (root.length() == 0) null else root.toString())
        changed
    }

    fun clearRepository(store: Vault, source: String) = synchronized(store) {
        if (source.isNotBlank()) store.put(vaultKey(source), null)
    }

    /** Clears [login] native-scanned credentials across every stored repository. */
    fun clearProviderAllRepos(store: Vault, login: LoginSite): Boolean = synchronized(store) {
        val sources = LinkedHashSet<String>()
        val rawKeys = LinkedHashSet<String>(store.loadedKeys("local.repoNativeCreds.v1."))
        val repos = store.array("repos")
        for (i in 0 until repos.length()) {
            val origin = repos.optJSONObject(i)?.optString("origin").orEmpty()
            if (origin.isNotBlank()) {
                sources.add(origin)
                rawKeys.add(vaultKey(origin))
                if (origin.startsWith("file:")) {
                    val localSource = "local:" + origin.removePrefix("file:")
                    sources.add(localSource)
                    rawKeys.add(vaultKey(localSource))
                }
            }
        }
        var changed = false
        for (key in rawKeys) {
            if (clearProviderByKey(store, key, login)) changed = true
        }
        changed
    }

    private fun clearProviderByKey(store: Vault, key: String, login: LoginSite): Boolean {
        val raw = store.string(key)
        if (raw.isBlank()) return false
        val filtered = filterOutProviders(raw, setOf(login))
        if (filtered == raw) return false
        store.put(key, if (filtered == "{}") null else filtered)
        return true
    }

    /** Removes prefs/files belonging to any provider in [excluded] from a stored native-creds JSON blob. */
    fun filterOutProviders(raw: String, excluded: Set<LoginSite>): String {
        if (raw.isBlank() || raw == "{}" || excluded.isEmpty()) return raw.ifBlank { "{}" }
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return "{}"
        var changed = false
        root.optJSONObject("prefs")?.let { prefs ->
            val namespaces = prefs.keys().asSequence().toList()
            for (ns in namespaces) {
                val obj = prefs.optJSONObject(ns) ?: continue
                val keys = obj.keys().asSequence().toList()
                for (k in keys) {
                    val mapped = SiteAccounts.preferenceKey(ns, k)?.let(SiteAccounts::alias)
                        ?: SiteAccounts.alias(k)
                    val hit = excluded.any { login ->
                        mapped == login || when (login) {
                            LoginSite.QUARK -> k.contains("quark", true) || k.contains("qk_", true)
                            LoginSite.UC -> ucMatch.containsMatchIn(k)
                            LoginSite.BAIDU -> k.contains("baidu", true) || k.contains("bduss", true) || k.contains("bd_ck", true) || k.contains("bd_cookie", true)
                            LoginSite.BILI -> k.contains("bili", true) || k.equals("SESSDATA", true)
                            LoginSite.ALI -> aliMatch.containsMatchIn(k)
                        }
                    }
                    if (hit) {
                        obj.remove(k)
                        changed = true
                    }
                }
                if (obj.length() == 0) prefs.remove(ns)
            }
            if (prefs.length() == 0) root.remove("prefs")
        }
        root.optJSONObject("files")?.let { files ->
            val paths = files.keys().asSequence().toList()
            for (rel in paths) {
                if (providerForFile(rel) in excluded) {
                    files.remove(rel)
                    changed = true
                }
            }
            if (files.length() == 0) root.remove("files")
        }
        return if (!changed) raw else if (root.length() == 0) "{}" else root.toString()
    }

    /** Thread-safe delta collector attached to an interactive or editable native request. */
    class Edits {
        private val prefDelta = JSONObject()
        private val fileDelta = JSONObject()

        @Synchronized fun recordPref(namespace: String, clear: Boolean, key: String?, value: String?) {
            if (namespace.length !in 1..256 || namespace.any(Char::isISOControl)) return
            val existing = prefDelta.optJSONArray(namespace)
            val prevClear = existing?.optBoolean(0) == true
            val values = if (clear) JSONObject() else (existing?.optJSONObject(1) ?: JSONObject())
            if (key != null && key.length in 1..256 && key.none(Char::isISOControl)) {
                if (value == null) values.put(key, JSONObject.NULL)
                else if (value.length <= MAX_PREF_VALUE) values.put(key, value)
            }
            if (clear || values.length() > 0) {
                prefDelta.put(namespace, JSONArray().put(clear || prevClear).put(values))
            }
        }

        @Synchronized fun recordTypedPref(namespace: String, key: String, value: Any?) {
            when (value) {
                null -> recordPref(namespace, false, key, null)
                is String -> recordPref(namespace, false, key, value)
                is Boolean, is Int, is Long, is Float -> recordPref(namespace, false, key, value.toString())
            }
        }

        @Synchronized fun recordFile(relPath: String, content: String?) {
            if (!isEligibleFile(relPath, null)) return
            if (content == null) {
                fileDelta.put(relPath, JSONObject.NULL)
            } else if (content.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES && '\u0000' !in content) {
                fileDelta.put(relPath, content)
            }
        }

        @Synchronized fun changes(): String? {
            if (prefDelta.length() == 0 && fileDelta.length() == 0) return null
            val out = JSONObject()
            if (prefDelta.length() > 0) out.put("prefs", prefDelta)
            if (fileDelta.length() > 0) out.put("files", fileDelta)
            val raw = out.toString()
            return raw.takeIf { it.length <= MAX_TOTAL }
        }
    }
}
