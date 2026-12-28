package cn.liuguang.cinema

import cn.liuguang.cinema.player.torrent.TorrentFileCatalog
import cn.liuguang.cinema.player.torrent.TorrentInputParser
import cn.liuguang.cinema.testutil.PropertyTest
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class MagnetPropertyTest {
    private val hexChars = "0123456789abcdef"

    @Test fun magnetBtihHexAndThunderAndAmpEntitiesNormalizeEqually() {
        val hashGen = PropertyTest.Gens.string(hexChars, minLen = 40, maxLen = 40)
        PropertyTest.forAll(hashGen, trials = 120, label = "magnet-normalize-thunder-amp") { hash ->
            val plain = "magnet:?xt=urn:btih:$hash&dn=TestShow"
            val htmlAmp = "magnet:?xt=urn:btih:${hash.uppercase()}&amp;dn=TestShow"
            val thunder = "thunder://" + Base64.getEncoder().encodeToString("AA${plain}ZZ".toByteArray(Charsets.UTF_8))
            val p1 = TorrentInputParser.parseDetailed(plain)
            val p2 = TorrentInputParser.parseDetailed(htmlAmp)
            val p3 = TorrentInputParser.parseDetailed(thunder)
            assertEquals(hash, p1.v1Hex)
            assertEquals(p1.v1Hex, p2.v1Hex)
            assertEquals(p1.v1Hex, p3.v1Hex)
        }
    }

    @Test fun magnetAcceptsV2AndHybridBtInfoHashes() {
        val v1Gen = PropertyTest.Gens.string(hexChars, minLen = 40, maxLen = 40)
        val v2Gen = PropertyTest.Gens.string(hexChars, minLen = 64, maxLen = 64)
        PropertyTest.forAll(v1Gen, v2Gen, trials = 100, label = "magnet-v2-and-hybrid") { v1, v2 ->
            val v2Only = TorrentInputParser.parseDetailed("magnet:?xt=urn:btmh:1220$v2")
            assertTrue(v2Only.isV2Only)
            assertEquals(v2, v2Only.v2Hex)
            val hybrid = TorrentInputParser.parseDetailed("magnet:?xt=urn:btih:$v1&xt=urn:btmh:1220$v2")
            assertTrue(hybrid.isHybrid)
            assertEquals(v1, hybrid.v1Hex)
            assertEquals(v2, hybrid.v2Hex)
        }
    }

    @Test fun trackerSsrfFilterBlocksPrivateIpv4Ipv6CgnatAndLocalHosts() {
        val bad = PropertyTest.Gens.oneOf(
            "udp://127.0.0.1:6969/announce",
            "udp://10.0.0.1:6969/announce",
            "udp://172.16.5.4:6969/announce",
            "udp://172.31.255.1:6969/announce",
            "udp://192.168.1.1:6969/announce",
            "udp://169.254.1.1:6969/announce",
            "udp://100.64.0.1:6969/announce",
            "udp://0.0.0.0:6969/announce",
            "udp://[::1]:6969/announce",
            "udp://[fc00::1]:6969/announce",
            "udp://[fe80::1]:6969/announce",
            "udp://localhost:6969/announce",
            "udp://tracker.lan:6969/announce",
            "https://user:pass@tracker.example.org/announce"
        )
        PropertyTest.forAll(bad, label = "tracker-ssrf-blocks-private") { tr ->
            assertFalse("Should block $tr", TorrentInputParser.isSafeTrackerUrl(tr))
        }
    }

    @Test fun fileCatalogSortsNaturallyFiltersSamplesAndDefaultsToEpisode1() {
        val epCount = PropertyTest.Gens.int(2, 24)
        PropertyTest.forAll(epCount, trials = 100, label = "torrent-natural-sort-ep1-default") { n ->
            val files = mutableListOf<TorrentFileCatalog.RawFile>()
            for (ep in (1..n).shuffled()) {
                // Make a middle episode the largest to ensure Episode 1 still wins by default.
                val size = if (ep == n / 2 + 1) 900_000_000L else 500_000_000L
                files += TorrentFileCatalog.RawFile(ep, "Show.E$ep.mkv", "Show/Show.E$ep.mkv", size)
            }
            files += TorrentFileCatalog.RawFile(999, "sample.mkv", "Show/sample.mkv", 10_000_000L)
            val (ordered, defaultIdx) = TorrentFileCatalog.filterAndSort(files)
            assertEquals(n, ordered.size)
            assertTrue(ordered.none { it.name.contains("sample", true) })
            assertEquals("Show.E1.mkv", ordered[defaultIdx].name)
            if (n >= 10) {
                val e2 = ordered.indexOfFirst { it.name == "Show.E2.mkv" }
                val e10 = ordered.indexOfFirst { it.name == "Show.E10.mkv" }
                assertTrue("E2 ($e2) must precede E10 ($e10)", e2 < e10)
            }
        }
    }
}
