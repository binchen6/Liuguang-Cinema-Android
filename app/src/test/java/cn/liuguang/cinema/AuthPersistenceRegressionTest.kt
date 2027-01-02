package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.SiteAccounts
import com.github.catvod.net.OkCookieJar
import com.github.catvod.utils.Local
import com.github.catvod.utils.Path
import com.github.catvod.utils.Prefers
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuthPersistenceRegressionTest {
    @Test fun sha256DetectsSameLengthOverwriteAndVaultHashReconciliation() {
        val oldContent = "BDUSS=111122223333"
        val newContent = "BDUSS=999988887777"
        assertEquals(oldContent.length, newContent.length)
        val oldHash = DirectoryNativeCredentials.sha256Hex(oldContent)
        val newHash = DirectoryNativeCredentials.sha256Hex(newContent)
        assertNotEquals(oldHash, newHash)

        val rel = "files/TV/baidu_cookie.txt"
        // Normal diff between snapshots.
        assertEquals(
            mapOf(rel to true),
            DirectoryNativeCredentials.fileRelsToPersist(mapOf(rel to oldHash), mapOf(rel to newHash), mapOf(rel to oldHash), emptySet())
        )
        // Async write finished before `before` snapshot was taken (before == after), but Vault still holds oldHash.
        assertEquals(
            mapOf(rel to true),
            DirectoryNativeCredentials.fileRelsToPersist(mapOf(rel to newHash), mapOf(rel to newHash), mapOf(rel to oldHash), emptySet())
        )
        // New disk file never persisted in Vault at all (persistedHashes empty).
        assertEquals(
            mapOf(rel to true),
            DirectoryNativeCredentials.fileRelsToPersist(emptyMap(), mapOf(rel to newHash), emptyMap(), emptySet())
        )
        // Already persisted identical content is not re-captured.
        assertTrue(
            DirectoryNativeCredentials.fileRelsToPersist(emptyMap(), mapOf(rel to newHash), mapOf(rel to newHash), emptySet()).isEmpty()
        )
        // Unmodified host-synced placeholders are never captured nor deleted.
        assertTrue(
            DirectoryNativeCredentials.fileRelsToPersist(mapOf(rel to oldHash), mapOf(rel to newHash), mapOf(rel to oldHash), setOf(rel)).isEmpty()
        )
        // Real deletion of a previously persisted native file is recorded as null in the delta Edits.
        assertEquals(
            mapOf(rel to false),
            DirectoryNativeCredentials.fileRelsToPersist(mapOf(rel to oldHash), emptyMap(), mapOf(rel to oldHash), emptySet())
        )
        val edits = DirectoryNativeCredentials.Edits().apply { recordFile(rel, null) }
        val delta = JSONObject(edits.changes()!!)
        assertTrue(delta.getJSONObject("files").isNull(rel))
        val merged = JSONObject(DirectoryNativeCredentials.merge(JSONObject().put("files", JSONObject().put(rel, oldContent)).toString(), delta.toString()))
        assertFalse(merged.has("files"))
    }

    @Test fun restoredNativePrefsJoinLocalOverridesAndAreNotShadowedByBridgeOrMarker() {
        val data = mutableMapOf<String, Any>()
        val overrides = mutableSetOf<String>()
        val locallyCleared = setOf<String>()
        val bridgeReads = AtomicInteger(0)
        val bridge: (String) -> String? = { key ->
            bridgeReads.incrementAndGet()
            when (key) {
                "quark_cookie" -> "lg_site=0123456789abcdef0123456789abcdef"
                "uc_cookie" -> "__puus=old_uc"
                else -> null
            }
        }

        // Before restore, bridge value would win for getString and getAll.
        assertEquals("lg_site=0123456789abcdef0123456789abcdef",
            DirectoryNativeCredentials.resolvePrefString(data, overrides, "quark_cookie", "") { bridge(it) })
        assertFalse(DirectoryNativeCredentials.shouldPreferLocalPref(overrides, data, "quark_cookie"))

        DirectoryNativeCredentials.restorePrefEntry(data, overrides, locallyCleared, "quark_cookie", "__puus=fresh_native")
        DirectoryNativeCredentials.restorePrefEntry(data, overrides, locallyCleared, "uc_cookie", "__puus=fresh_uc")
        assertTrue(DirectoryNativeCredentials.shouldPreferLocalPref(overrides, data, "quark_cookie"))

        bridgeReads.set(0)
        assertEquals("__puus=fresh_native",
            DirectoryNativeCredentials.resolvePrefString(data, overrides, "quark_cookie", "") { bridge(it) })
        assertEquals(0, bridgeReads.get())
        // contains() / getAll() semantics keep local entries whenever localOverrides has them and data contains them.
        val visibleAll = HashMap(data).apply {
            for (key in listOf("quark_cookie", "uc_cookie")) {
                if (DirectoryNativeCredentials.shouldPreferLocalPref(overrides, data, key)) continue
                val v = bridge(key)
                if (v != null) put(key, v)
            }
        }
        assertEquals("__puus=fresh_native", visibleAll["quark_cookie"])
        assertEquals("__puus=fresh_uc", visibleAll["uc_cookie"])
        assertTrue(overrides.contains("quark_cookie"))

        // Explicit local deletion is never resurrected by a repeated Vault restore in the same session.
        overrides.remove("uc_cookie")
        data.remove("uc_cookie")
        DirectoryNativeCredentials.restorePrefEntry(data, overrides, setOf("uc_cookie"), "uc_cookie", "__puus=stale")
        assertFalse(data.containsKey("uc_cookie"))

        // Live local write keeps its override against subsequent restore callbacks.
        data["quark_cookie"] = "__puus=even_newer_local"
        DirectoryNativeCredentials.restorePrefEntry(data, overrides, locallyCleared, "quark_cookie", "__puus=vault_stale")
        assertEquals("__puus=even_newer_local",
            DirectoryNativeCredentials.resolvePrefString(data, overrides, "quark_cookie", "") { bridge(it) })
    }

    @Test fun pathWriteAndNativeFilesBeatBridgePlaceholderWhileSharedStillWorks() {
        val dir = Files.createTempDirectory("auth-persist-path").toFile()
        val nativeFile = File(dir, "quark_cookie.txt")
        val restoredOnlyFile = File(File(dir, "sub"), "uc_cookie.txt")
        restoredOnlyFile.parentFile?.mkdirs()
        Files.write(restoredOnlyFile.toPath(), "__puus=vault_restored_file".toByteArray())
        val placeholderFile = File(dir, "baidu_cookie.txt")
        Files.write(placeholderFile.toPath(), "BDUSS=synced_placeholder_file".toByteArray())

        val bridgeCalls = AtomicInteger(0)
        Path.setCredentialBridge { key ->
            bridgeCalls.incrementAndGet()
            when (key) {
                "quark_cookie" -> "__puus=bridge_quark_placeholder"
                "uc_cookie" -> "lg_site=abcdef0123456789abcdef0123456789"
                "baidu_cookie" -> "BDUSS=bridge_baidu_shared"
                "ali_access_token" -> "ali_bridge_token"
                else -> null
            }
        }
        val hookCalls = AtomicInteger(0)
        val hook = object : Path.NativeCredentialHook {
            override fun preferLocalFile(file: File): Boolean = file.absolutePath == restoredOnlyFile.absolutePath
            override fun onNativeFileWritten(file: File, bytes: ByteArray) { hookCalls.incrementAndGet() }
            override fun onNativeFileDeleted(file: File) {}
        }
        Path.addNativeCredentialHook(hook)
        try {
            assertEquals("__puus=bridge_quark_placeholder", Path.read(nativeFile.absolutePath))
            assertTrue(Path.exists(nativeFile.absolutePath))

            // 1. Path.write beats bridge for read / readByte / exists and notifies hook.
            Path.write(nativeFile, "__puus=fresh_qr_cookie")
            assertEquals(1, hookCalls.get())
            assertEquals("__puus=fresh_qr_cookie", Path.read(nativeFile.absolutePath))
            assertArrayEquals("__puus=fresh_qr_cookie".toByteArray(), Path.readByte(nativeFile))
            assertTrue(Path.exists(nativeFile.absolutePath))

            // 2. Vault-restored / direct native file with hook ownership beats lg_site marker and bridge value.
            assertEquals("__puus=vault_restored_file", Path.read(restoredOnlyFile.absolutePath))
            assertArrayEquals("__puus=vault_restored_file".toByteArray(), Path.readByte(restoredOnlyFile))

            // 3. Host-synced placeholder file not owned by native still follows SHARED bridge.
            assertEquals("BDUSS=bridge_baidu_shared", Path.read(placeholderFile.absolutePath))

            // 4. Path.write(File, byte[]) also notifies and wins.
            val aliFile = File(dir, "ali_token.txt")
            Path.write(aliFile, "ali_native_bearer".toByteArray())
            assertEquals("ali_native_bearer", Path.read(aliFile.absolutePath))
            assertEquals("ali_bridge_token", Path.read("ali_token.txt"))

            // 5. Explicit empty Path.write clears local credential and suppresses stale bridge placeholder.
            Path.write(nativeFile.absolutePath, "")
            assertFalse(Path.exists(nativeFile.absolutePath))
            assertEquals("", Path.read(nativeFile.absolutePath))
        } finally {
            Path.removeNativeCredentialHook(hook)
            Path.setCredentialBridge(null)
            dir.deleteRecursively()
        }
        assertFalse(Path.exists("/sdcard/TV/nonexistent_quark_probe/quark_cookie.txt"))
    }

    @Test fun allDrivePrefAndFileHintsSurviveReadOnlyCredentialFiltering() {
        val prefKeys = listOf(
            "quark_cookie", "quark_ck", "quark_token", "qk_ck",
            "uc_cookie", "uc_ck", "uc_token", "uctvtoken",
            "baidu_cookie", "bd_ck", "bduss", "BDUSS",
            "ali_access_token", "ali_token", "alipan_token",
            "115_cookie", "115_ck", "115pan_token", "123_cookie", "123pan_token",
            "tianyi_token", "ctyun_cookie", "cloud189_token", "ecloud_token",
            "xunlei_token", "thunder_cookie", "pikpak_token", "pikpak_refresh_token"
        )
        val prefObj = JSONObject()
        for (k in prefKeys) prefObj.put(k, "secret_value_for_${k.hashCode()}")
        prefObj.put("last_check", "1700000000")
        prefObj.put("theme", "dark")
        prefObj.put("marker_pref", "lg_site=0123456789abcdef0123456789abcdef")

        val filePaths = listOf(
            "files/quark_cookie.txt", "cache/qk.txt", "files/.quark",
            "files/uc_cookie.txt", "files/uctvtoken", "files/.uc",
            "files/bduss.txt", "files/pan_baidu.txt", "files/.baidu",
            "files/ali_token.txt", "files/alipan_token", "files/.aliyun",
            "files/115_cookie.txt", "files/115_token.json", "files/123pan_cookie.txt", "cache/123_token",
            "files/tianyi_cookie.txt", "cache/ctyun_token.json", "files/cloud189_session",
            "files/xunlei_cookie.txt", "files/thunder_token.txt", "files/pikpak_token.json",
            "files/cookie_jar.quark.cn"
        )
        val fileObj = JSONObject()
        for (p in filePaths) fileObj.put(p, "auth_payload")
        fileObj.put("cache/random_blob.dat", "noise")
        fileObj.put("files/libnative.so", "x")
        fileObj.put("files/marker_cookie.txt", "lg_site=0123456789abcdef0123456789abcdef")

        val delta = JSONObject()
            .put("prefs", JSONObject().put("pan", JSONArray().put(true).put(prefObj)))
            .put("files", fileObj)
            .toString()
        val filtered = JSONObject(DirectoryNativeCredentials.filterCredentialsOnly(delta)!!)
        val outPrefs = filtered.getJSONObject("prefs").getJSONArray("pan").getJSONObject(1)
        for (k in prefKeys) assertTrue("Expected pref credential key kept: $k", outPrefs.has(k))
        assertFalse(outPrefs.has("last_check"))
        assertFalse(outPrefs.has("theme"))
        assertFalse(outPrefs.has("marker_pref"))
        assertFalse(filtered.getJSONObject("prefs").getJSONArray("pan").getBoolean(0))

        val outFiles = filtered.getJSONObject("files")
        for (p in filePaths) assertTrue("Expected credential file kept: $p", outFiles.has(p))
        assertFalse(outFiles.has("cache/random_blob.dat"))
        assertFalse(outFiles.has("files/libnative.so"))
        assertFalse(outFiles.has("files/marker_cookie.txt"))
    }

    @Test fun safeRelPathAndProviderCoverageBoundariesHold() {
        assertTrue(DirectoryNativeCredentials.safeRelPath("files/.quark"))
        assertTrue(DirectoryNativeCredentials.safeRelPath("files/sdcard/TVBox/.uc"))
        assertTrue(DirectoryNativeCredentials.safeRelPath("app_data/cfg/token.json"))
        assertFalse(DirectoryNativeCredentials.safeRelPath("../escape/quark.txt"))
        assertFalse(DirectoryNativeCredentials.safeRelPath("files\\quark.txt"))
        assertFalse(DirectoryNativeCredentials.safeRelPath("files/\u0000bad/quark.txt"))
        assertFalse(DirectoryNativeCredentials.safeRelPath("files/a/b/c/d/e/quark.txt"))

        assertEquals(LoginSite.QUARK, DirectoryNativeCredentials.providerForFile("files/qk.txt"))
        assertEquals(LoginSite.BAIDU, DirectoryNativeCredentials.providerForFile("files/bd"))
        assertEquals(LoginSite.BAIDU, DirectoryNativeCredentials.providerForFile("files/pan_baidu.txt"))
        assertEquals(LoginSite.ALI, DirectoryNativeCredentials.providerForFile("files/aliyun_token.txt"))
        assertEquals(LoginSite.UC, DirectoryNativeCredentials.providerForFile("files/pan_uc.txt"))

        assertNull(SiteAccounts.alias("refresh_token"))
        assertNull(SiteAccounts.alias("token"))
        assertNull(SiteAccounts.alias("cookie"))
        assertNull(SiteAccounts.alias("ali_token"))
        assertEquals(LoginSite.QUARK, SiteAccounts.alias("qk_ck"))
    }

    @Test fun refreshedTokenAndPrefsRoundTripThroughMergeAndColdRestore() {
        val source = "https://repo.example.org/config.json#"
        val key = DirectoryNativeCredentials.vaultKey(source)
        assertTrue(key.startsWith("local.repoNativeCreds.v1."))
        val delta1 = JSONObject()
            .put("prefs", JSONObject().put("pan", JSONArray().put(false).put(JSONObject().put("ali_token", "atk_old_111"))))
            .put("files", JSONObject().put("files/ali_token.txt", "atk_old_111"))
            .toString()
        val once = DirectoryNativeCredentials.merge("{}", delta1)
        val delta2 = JSONObject()
            .put("prefs", JSONObject().put("pan", JSONArray().put(false).put(JSONObject().put("ali_token", "atk_new_222"))))
            .put("files", JSONObject().put("files/ali_token.txt", "atk_new_222"))
            .toString()
        val twice = DirectoryNativeCredentials.merge(once, delta2)
        val root = JSONObject(twice)
        assertEquals("atk_new_222", root.getJSONObject("prefs").getJSONObject("pan").getString("ali_token"))
        assertEquals("atk_new_222", root.getJSONObject("files").getString("files/ali_token.txt"))

        val data = mutableMapOf<String, Any>()
        val overrides = mutableSetOf<String>()
        val fields = root.getJSONObject("prefs").getJSONObject("pan")
        for (k in fields.keys()) DirectoryNativeCredentials.restorePrefEntry(data, overrides, emptySet(), k, fields.opt(k))
        assertEquals("atk_new_222", DirectoryNativeCredentials.resolvePrefString(data, overrides, "ali_token", "") { "stale_bridge" })
    }

    @Test fun okCookieJarPersistsAndRestoresCookiesAcrossInstances() {
        val url = "https://drive.quark.cn/1/clouddrive/file".toHttpUrl()
        val value = "puus_jar_${UUID.randomUUID().toString().replace("-", "")}"
        val cookie = Cookie.Builder()
            .name("__puus").value(value).domain("quark.cn")
            .expiresAt(System.currentTimeMillis() + 3_600_000L).build()
        OkCookieJar(null).saveFromResponse(url, listOf(cookie))
        try {
            val restored = OkCookieJar(null).loadForRequest(url)
            assertTrue(restored.any { it.name == "__puus" && it.value == value })
            assertEquals(value, restored.first { it.name == "__puus" }.value)
        } finally {
            val expired = Cookie.Builder()
                .name("__puus").value(value).domain("quark.cn")
                .expiresAt(System.currentTimeMillis() - 10_000L).build()
            OkCookieJar(null).saveFromResponse(url, listOf(expired))
            Prefers.clear()
        }
        assertFalse(OkCookieJar(null).loadForRequest(url).any { it.value == value })
    }

    @Test fun localMirrorsCredentialKeysAcrossMemoryResetButNotMarkers() {
        val site = "auth-local-" + UUID.randomUUID().toString().take(8)
        val local = Local(site)
        try {
            local.set("cookie", "__puus=local_mirrored_cookie")
            local.set("lg_ref", "lg_site=0123456789abcdef0123456789abcdef")
            // Simulate cold start where in-memory Local map is gone (persistent mirror survives).
            Local.clearInMemory()
            assertEquals("__puus=local_mirrored_cookie", Local(site).get("cookie"))
            local.delete("cookie")
            Local.clearInMemory()
            assertNull(Local(site).get("cookie"))
        } finally {
            Local.clearAll()
            Prefers.clear()
        }
    }
}
