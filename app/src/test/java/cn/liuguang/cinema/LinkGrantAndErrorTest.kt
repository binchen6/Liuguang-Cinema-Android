package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.DirectoryReadProblem
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HeldCertificate
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinkGrantAndErrorTest {
    private val codePattern = Regex("[a-z][a-z0-9-]{1,63}")

    @Test fun directoryFaultsMapToFixedEnglishCodesWithoutDetails() {
        assertEquals(28, DirectoryFault.entries.size)
        val codes = DirectoryFault.entries.map(::directoryFaultCode)
        assertEquals(codes.toSet().size, codes.size)
        for ((fault, code) in DirectoryFault.entries.zip(codes)) {
            assertTrue("Unexpected code $code", codePattern.matches(code))
            val secret = "Cookie=SESSIONID=private99 路径 /storage/emulated/0/secret ${fault.text}"
            val mapped = linkErrorCode(DirectoryReadProblem(fault, secret))
            assertEquals(code, mapped)
            assertFalse(mapped.contains(fault.text))
        }
        assertEquals("dir-network", linkErrorCode(DirectoryReadProblem(DirectoryFault.NETWORK, "io")))
        assertEquals("dir-permission", linkErrorCode(DirectoryReadProblem(DirectoryFault.PERMISSION, "denied")))
        assertEquals("dir-native-abi", linkErrorCode(DirectoryReadProblem(DirectoryFault.NATIVE_ABI, "lib.so")))
        assertEquals("dir-query", linkErrorCode(DirectoryReadProblem(DirectoryFault.QUERY)))
    }

    @Test fun directoryGapsMapToFixedEnglishCodes() {
        assertEquals(6, DirectoryGap.entries.size)
        val codes = DirectoryGap.entries.map(::directoryGapCode)
        assertEquals(codes.toSet().size, codes.size)
        val expected = mapOf(
            DirectoryGap.MISSING_SEARCH to "missing-search",
            DirectoryGap.EMPTY_SEARCH to "empty-search",
            DirectoryGap.MISSING_PLAYER to "missing-player",
            DirectoryGap.PROXY_ONLY to "proxy-only",
            DirectoryGap.EMPTY_PLAYER to "empty-player",
            DirectoryGap.GUARDED_PLAYER to "guarded-player"
        )
        for (gap in DirectoryGap.entries) {
            assertEquals(expected.getValue(gap), linkErrorCode(DirectoryGapProblem(gap)))
        }
    }

    @Test fun userProblemsAndCrashesOnlyEmitFixedCodes() {
        for (safe in listOf("expired", "media", "interaction-permission", "confirmation", "phone", "large",
                "unsupported", "permission", "timeout", "network", "interaction"))
            assertEquals(safe, linkErrorCode(UserProblem(safe)))

        assertEquals("not-shared", linkErrorCode(UserProblem("站点未授权共享")))
        assertEquals("not-shared", linkErrorCode(UserProblem("站点未授权")))
        assertEquals("untrusted", linkErrorCode(UserProblem("此目录组件尚未授权")))
        assertEquals("untrusted", linkErrorCode(UserProblem("目录组件已改变，请重新核对")))
        assertEquals("changed", linkErrorCode(UserProblem("站点或账号已变化")))
        assertEquals("changed", linkErrorCode(UserProblem("片源已更新，请重新选择")))
        assertEquals("unsupported", linkErrorCode(UserProblem("本站不提供搜索")))

        for (message in listOf("读取失败 /storage/emulated/0/token.txt Cookie=a1b2",
                "登录失效，密码 p@ssw0rd", BiliDirectory.verification + " 附带中文"))
            assertEquals("site-read-failed", linkErrorCode(UserProblem(message)))

        assertEquals("bili-expired", linkErrorCode(BiliPermissionProblem("私密原因", expired = true)))
        assertEquals("bili-denied", linkErrorCode(BiliPermissionProblem("私密原因", expired = false)))

        for (crash in listOf(IllegalStateException("崩溃 /data/data/cn.liuguang 秘密"),
                IllegalArgumentException("bad arg token=secret"), JSONException("解析失败 C:\\private\\a.txt"),
                NullPointerException("路径 /sdcard/x"), RuntimeException("未知错误"))) {
            val code = linkErrorCode(crash)
            assertEquals("read-failed", code)
            assertNotEquals("unsupported", code)
            assertTrue(codePattern.matches(code))
        }
        assertEquals("permission", linkErrorCode(SecurityException("permission denied /sdcard")))
        assertEquals("timeout", linkErrorCode(SocketTimeoutException("timeout /10.0.0.8")))
        assertEquals("network", linkErrorCode(java.io.IOException("failed to connect to 192.168.1.66:8080")))
    }

    @Test fun linkClientSendsOnlyFixedCodesOverTls() = runBlocking<Unit> {
        withTimeout(30_000) {
            val held = HeldCertificate.Builder().commonName("localhost").build()
            val keyStore = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            keyStore.setKeyEntry("server", held.keyPair.private, "pass".toCharArray(), arrayOf(held.certificate))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, "pass".toCharArray())
            }
            val serverContext = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, SecureRandom()) }
            val serverSocket = serverContext.serverSocketFactory.createServerSocket(
                0, 4, InetAddress.getByName("127.0.0.1"))
            val pin = MessageDigest.getInstance("SHA-256").digest(held.certificate.encoded).hex()
            val peer = Peer("10.0.0.2", pin, "QA-PC", "a".repeat(64))
            val site = Site("https://example.org/box.json", "link-fixture", "目录验收", 3, "csp_NiuLai",
                "https://example.org/example.jar", ext = "fixture-ext")

            val cases = listOf(
                Triple("dir-network", null, "dir-network"),
                Triple("dir-abi", null, "dir-native-abi"),
                Triple("gap-empty", null, "empty-search"),
                Triple("gap-proxy", null, "proxy-only"),
                Triple("user-free", null, "site-read-failed"),
                Triple("user-not-shared", null, "not-shared"),
                Triple("user-crash", null, "read-failed"),
                Triple("user-illegal", null, "read-failed"),
                Triple("user-json", null, "read-failed"),
                Triple("io-error", null, "network"),
                Triple("sock-timeout", null, "timeout"),
                Triple("explicit-unsupported", null, "unsupported"),
                Triple("x".repeat(1), "play", "unsupported")
            )
            val caseValues = mapOf(
                "dir-network" to { DirectoryReadProblem(DirectoryFault.NETWORK, "Socket /storage/secret Cookie=abc") },
                "dir-abi" to { DirectoryReadProblem(DirectoryFault.NATIVE_ABI, "lib /sdcard/a.so 中文") },
                "gap-empty" to { DirectoryGapProblem(DirectoryGap.EMPTY_SEARCH) },
                "gap-proxy" to { DirectoryGapProblem(DirectoryGap.PROXY_ONLY) },
                "user-free" to { UserProblem("手机读取异常，路径 /storage/emulated/0/private 凭据 sess=xyz") },
                "user-not-shared" to { UserProblem("站点未授权共享") },
                "user-crash" to { IllegalStateException("空指针或状态损坏，密码=hunter2") },
                "user-illegal" to { IllegalArgumentException("参数含路径 /data/data/cn.liuguang/cinema") },
                "user-json" to { JSONException("JSON 解析失败 file:///sdcard/secret.json") },
                "io-error" to { java.io.IOException("connect to 10.8.8.8 failed") },
                "sock-timeout" to { SocketTimeoutException("Read timed out") },
                "explicit-unsupported" to { UserProblem("unsupported") }
            )

            val query: suspend (Site, CatalogRequest) -> CatalogPage = { _, req ->
                val maker = caseValues[req.value]
                if (maker != null) throw maker()
                CatalogPage(listOf(Category("cinema", "电影")), listOf(Film(site.hash, "42", "星光")))
            }

            val server = async(Dispatchers.IO) {
                val socket = serverSocket.accept()
                val tls = socket as SSLSocket
                tls.startHandshake()
                val frames = LinkFrames(tls.inputStream, tls.outputStream)
                try {
                    val nonce = MessageDigest.getInstance("SHA-256").digest(ByteArray(32) { it.toByte() }).hex()
                    frames.send(JSONObject().put("kind", "hello").put("version", 1).put("nonce", nonce))
                    val auth = frames.receive()
                    assertEquals("auth", auth.text("kind"))
                    assertEquals(site.hash, auth.getJSONArray("sites").getJSONObject(0).getString("hash"))
                    frames.send(JSONObject().put("kind", "ready").put("scopes", 0))

                    val received = mutableListOf<Pair<String, JSONObject>>()
                    for ((index, item) in cases.withIndex()) {
                        val (key, opOverride, expected) = item
                        val id = (index + 1).toLong()
                        val op = opOverride ?: "search"
                        val value = if (op == "play") "v".repeat(32) else key
                        val queryFrame = JSONObject().put("kind", "query").put("id", id)
                            .put("hash", site.hash).put("op", op).put("value", value).put("page", 1)
                        if (op != "play") queryFrame.put("filters", JSONObject.NULL)
                        frames.send(queryFrame)
                        val reply = frames.receive()
                        assertEquals("result", reply.text("kind"))
                        assertEquals(id, reply.getLong("id"))
                        assertEquals(site.hash, reply.text("hash"))
                        assertEquals("case=$key error=${reply.text("error")}", expected, reply.text("error"))
                        val raw = reply.toString()
                        if (reply.has("error")) {
                            assertTrue("Wire error leaked non-ASCII: $raw", raw.all { it.code < 128 })
                            for (secret in listOf("/storage", "/data", "Cookie", "sess=", "hunter2", "10.8.8.8", "密码", "私密")) {
                                assertFalse("Wire error leaked $secret: $raw", raw.contains(secret))
                            }
                        }
                        received.add(key to reply)
                    }
                    received.size
                } finally {
                    runCatching { socket.close() }
                }
            }

            val client = LinkClient(peer, mapOf(site.hash to site), Socket("127.0.0.1", serverSocket.localPort), query = query)
            val clientJob = launch(Dispatchers.IO) {
                try { client.run(null, "QA") { } } catch (_: Exception) { }
            }
            try {
                assertEquals(cases.size, server.await())
            } finally {
                client.close()
                clientJob.cancel()
                runCatching { serverSocket.close() }
            }
        }
    }

    @Test fun unifiedGrantPolicyBindsPeerAndOnlyEligibleSites() {
        val dirSite = Site("https://example.org/repo.json", "dir-a", "目录A", 3, "csp_Demo",
            "https://example.org/demo.jar", ext = "fixture-ext")
        val t4Site = Site("https://example.org/t4.json", "t4-a", "T4A", 4, "https://example.org/t4/api",
            ext = "fixture-ext")
        val plainSite = Site("https://example.org/plain.json", "plain-a", "普通A", 1, "https://example.org/plain/api")
        assertTrue(LinkGrantPolicy.interactionEligible(dirSite, true, false, true, true))
        assertTrue(LinkGrantPolicy.interactionEligible(t4Site, true, false, true, true))
        assertFalse(LinkGrantPolicy.interactionEligible(plainSite, true, false, true, true))
        assertFalse(LinkGrantPolicy.interactionEligible(dirSite, false, false, true, true))
        assertFalse(LinkGrantPolicy.interactionEligible(dirSite, true, true, true, true))
        assertFalse(LinkGrantPolicy.interactionEligible(dirSite, true, false, false, true))
        assertFalse(LinkGrantPolicy.interactionEligible(dirSite, true, false, true, false))
        assertFalse(LinkGrantPolicy.interactionEligible(dirSite.copy(fromPeer = true), true, false, true, true))

        val base = LinkGrantPolicy.scope("key-1", "pin-1", "hash-1", "comp-1", "digest-1")
        assertEquals(listOf("key-1", "pin-1", "hash-1", "comp-1", "digest-1").joinToString("|").sha256(), base)
        assertNotEquals(base, LinkGrantPolicy.scope("key-2", "pin-1", "hash-1", "comp-1", "digest-1"))
        assertNotEquals(base, LinkGrantPolicy.scope("key-1", "pin-2", "hash-1", "comp-1", "digest-1"))
        assertNotEquals(base, LinkGrantPolicy.scope("key-1", "pin-1", "hash-2", "comp-1", "digest-1"))
        assertNotEquals(base, LinkGrantPolicy.scope("key-1", "pin-1", "hash-1", "comp-1", "digest-2"))

        val relay = LinkGrantPolicy.relayScope(base, 10, 20)
        assertEquals(relay, LinkGrantPolicy.relayScope(base, 10, 20))
        assertNotEquals(relay, LinkGrantPolicy.relayScope(base, 11, 20))
        assertNotEquals(relay, LinkGrantPolicy.relayScope(base, 10, 21))

        assertNull(LinkGrantPolicy.unifiedToken(emptyMap()))
        assertNull(LinkGrantPolicy.unifiedToken(mapOf("h1" to base, "h2" to null)))
        val one = LinkGrantPolicy.unifiedToken(mapOf("h1" to base, "h2" to relay))
        assertEquals(one, LinkGrantPolicy.unifiedToken(mapOf("h2" to relay, "h1" to base)))
        assertNotEquals(one, LinkGrantPolicy.unifiedToken(mapOf("h1" to base)))
        assertNotEquals(one, LinkGrantPolicy.unifiedToken(mapOf("h1" to base, "h2" to base)))
    }

    @Test fun sessionMediaGrantsDefaultOffAndRespectRevocation() {
        val store = LinkMediaGrantStore()
        assertFalse(store.shared("a", "scope-a"))
        val scopeA = LinkGrantPolicy.relayScope("base-a", 1, 1)
        val scopeB = LinkGrantPolicy.relayScope("base-b", 1, 1)
        store.put("a", scopeA)
        store.put("b", scopeB)
        assertTrue(store.shared("a", scopeA))
        assertTrue(store.shared("b", scopeB))
        assertFalse(store.shared("a", scopeB))

        store.remove("a")
        assertFalse(store.shared("a", scopeA))
        assertTrue(store.shared("b", scopeB))

        assertTrue(store.clear())
        assertFalse(store.clear())
        assertFalse(store.shared("b", scopeB))
    }
}
