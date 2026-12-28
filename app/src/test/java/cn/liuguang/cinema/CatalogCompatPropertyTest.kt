package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryPackage
import cn.liuguang.cinema.catalog.LocalProxyEndpoint
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.testutil.PropertyTest
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CatalogCompatPropertyTest {
    private fun minimalJar(): ByteArray = ByteArrayOutputStream().use { bos ->
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(ByteArray(128) { it.toByte() })
            zos.closeEntry()
        }
        bos.toByteArray()
    }

    @Test fun zipOffsetLocatesExactZipStartAcrossImagePrefixes() {
        val jar = minimalJar()
        val prefixes = PropertyTest.Gens.oneOf(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x50, 0x4B, 0x03, 0x04), // PNG with spoofed PK\x03\x04
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10), // JPEG
            byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61), // GIF
            byteArrayOf(0x42, 0x4D, 0x00, 0x00, 0x00, 0x00), // BMP
            byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50) // WebP
        )
        PropertyTest.forAll(prefixes, trials = 30, label = "directory-package-eocd-zip-offset") { prefix ->
            val combined = prefix + jar
            assertEquals(prefix.size, DirectoryPackage.zipOffset(combined))
        }
    }

    @Test fun directoryPackageAcceptsEmptyMd5Placeholder() {
        val url = "https://example.org/spider.jar"
        val parsed = DirectoryPackage.parse("$url;md5;")
        assertEquals(url, parsed.address)
        assertEquals("", parsed.digest)
    }

    @Test fun localProxyEndpointAllowsMultiParamAndHeadersAndBlocksZeroPortAndSsrf() {
        val endpoint = LocalProxyEndpoint.split()
        val mapped = endpoint.route("http://127.0.0.1:9978/proxy?do=live&id=1")
        assertEquals("proxy://do=live&id=1", mapped)
        val rejectedZero = endpoint.route("http://127.0.0.1:0/proxy?do=live&id=1")
        assertEquals("http://127.0.0.1:0/proxy?do=live&id=1", rejectedZero)
        val withHeader = endpoint.route("""http://127.0.0.1:9978/proxy?do=play&header=%7B%22Referer%22%3A%22https%3A%2F%2Fcdn.example.org%2F%22%7D""")
        assertTrue(withHeader.startsWith("proxy://do=play&"))
        val badSsrf = endpoint.route("http://127.0.0.1:9978/proxy?do=play&url=http://127.0.0.1/secret")
        assertTrue(badSsrf.startsWith("http://"))
    }

    @Test fun repositoryInputStripsHashCommentsAndNbsp() {
        val raw = "# header comment\n{\u00A0\"a\": 1, # inline comment\n\"b\": \"keep # hash\"\n}"
        val clean = RepositoryInput.normalizeJson(raw)
        val json = org.json.JSONObject(clean)
        assertEquals(1, json.getInt("a"))
        assertEquals("keep # hash", json.getString("b"))
    }

    @Test fun catalogContainersFindsExtendedListKeys() {
        val key = PropertyTest.Gens.oneOf("items", "rows", "records", "video_list", "vodlist", "searchList")
        PropertyTest.forAll(key, label = "catalog-containers-extended-keys") { k ->
            val doc = org.json.JSONObject().put(k, org.json.JSONArray().put(org.json.JSONObject().put("vod_id", "1")))
            assertNotNull(CatalogContainers.rows(doc))
        }
    }

    @Test fun livePlaylistPreservesVlcoptAndInlineHeaders() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1",CCTV-1
            #EXTVLCOPT:http-user-agent=CustomUA/1.0
            #EXTVLCOPT:http-referrer=https://example.org/ref
            #EXTVLCOPT:http-origin=https://example.org
            https://cdn.example.org/live.m3u8
            #EXTINF:-1,InlineChan
            https://cdn.example.org/live2.m3u8|User-Agent=PipeUA/2.0&Referer=https://ref.example.org/p
        """.trimIndent()
        val parsed = LivePlaylist("https://example.org/").parse(m3u)
        assertEquals(2, parsed.channels.size)
        assertEquals("CustomUA/1.0", parsed.channels[0].userAgent)
        assertEquals("https://example.org/ref", parsed.channels[0].referer)
        assertEquals("https://example.org", parsed.channels[0].origin)
        assertEquals("PipeUA/2.0", parsed.channels[1].userAgent)
        assertEquals("https://ref.example.org/p", parsed.channels[1].referer)
    }

    @Test fun linkAddressEscapesBracketsAndPipesInQuery() {
        val raw = "https://EXAMPLE.org:443/api?ids=[1,2]&sep=a|b"
        val out = linkAddress(raw)
        assertFalse("[" in out)
        assertFalse("]" in out)
        assertFalse("|" in out)
        assertTrue(out.startsWith("https://example.org/api?"))
    }

    @Test fun parserHealthPlacesCoolingDownParsersAfterHealthy() {
        ParserHealth.clear()
        val bad = ParseItem("bad", 1, "https://bad.example.org/api?url=")
        val good = ParseItem("good", 1, "https://good.example.org/api?url=")
        val now = 1_000_000L
        ParserHealth.failure(bad.url, now)
        ParserHealth.failure(bad.url, now)
        assertTrue(ParserHealth.isCoolingDown(bad, now + 1000L))
        assertFalse(ParserHealth.isCoolingDown(good, now + 1000L))
        val ordered = ParserHealth.order(listOf(bad, good), now + 1000L)
        assertEquals(good.url, ordered.first().url)
        ParserHealth.clear()
    }

    @Test fun truncatedZipEocdFailsClosedInSymlinkCheck() {
        val len = PropertyTest.Gens.int(22, 64)
        val tmp = java.io.File.createTempFile("bad-zip-", ".zip")
        try {
            PropertyTest.forAll(len, trials = 40, label = "local-repo-truncated-eocd-fail-closed") { n ->
                tmp.writeBytes(ByteArray(n) { (it * 31).toByte() })
                assertTrue(LocalRepositoryStorage.hasSymlinkEntry(tmp))
            }
        } finally {
            tmp.delete()
        }
    }
}
