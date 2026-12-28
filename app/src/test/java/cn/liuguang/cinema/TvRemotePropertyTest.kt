package cn.liuguang.cinema

import cn.liuguang.cinema.player.torrent.TorrentFileCatalog
import cn.liuguang.cinema.testutil.PropertyTest
import cn.liuguang.cinema.ui.SettingsDirectory
import cn.liuguang.cinema.ui.railFraction
import cn.liuguang.cinema.ui.railNumber
import org.junit.Assert.*
import org.junit.Test

class TvRemotePropertyTest {
    @Test fun railFractionIsAlwaysFiniteAndClampedInUnitInterval() {
        val raw = PropertyTest.Gens.oneOf(
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
            -1000f, -0.001f, 0f, 0.5f, 1f, 1.001f, 1000f
        )
        PropertyTest.forAll(raw, label = "rail-fraction-finite-clamped") { value ->
            val f = railFraction(value, 0f..1f)
            assertTrue(f.isFinite())
            assertTrue(f in 0f..1f)
        }
    }

    @Test fun railNumberNeverProducesTrailingDotOrExcessDecimals() {
        val v = PropertyTest.Gens.int(-5000, 5000).map { it / 100f }
        val dec = PropertyTest.Gens.int(0, 3)
        PropertyTest.forAll(v, dec, label = "rail-number-format") { num, d ->
            val text = railNumber(num, d)
            assertFalse(text.endsWith('.'))
            if ('.' in text) assertTrue(text.substringAfter('.').length <= d)
        }
    }

    @Test fun naturalKeyOrdersNumericTokensNumerically() {
        val aGen = PropertyTest.Gens.int(1, 200)
        val bGen = PropertyTest.Gens.int(1, 200)
        PropertyTest.forAll(aGen, bGen, label = "natural-key-monotonic") { a, b ->
            val ka = TorrentFileCatalog.naturalKey("ep$a.mkv")
            val kb = TorrentFileCatalog.naturalKey("ep$b.mkv")
            assertEquals(a.compareTo(b).coerceIn(-1, 1), ka.compareTo(kb).coerceIn(-1, 1))
        }
    }

    @Test fun settingsDirectoryFindsTmdbInTvMode() {
        val hit = SettingsDirectory.destination(Screen.Settings, "TMDB", tv = true)
        assertNotNull(hit)
        assertEquals("discovery", hit!!.id)
    }
}
