package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.HlsBreak
import cn.liuguang.cinema.player.HlsTimeline
import cn.liuguang.cinema.testutil.PropertyTest
import org.junit.Assert.*
import org.junit.Test

class CoreInvariantsPropertyTest {
    @Test fun webUrlRejectsPortZeroAndAllowsQueryBrackets() {
        assertFalse("http://example.org:0/path".web())
        assertFalse("https://example.org:0/".web())
        assertTrue("https://example.org/watch?ids=[1,2]&meta={a:b}".web())
    }

    @Test fun hlsTimelineToOriginalIsMonotonicAndClamped() {
        val timeline = HlsTimeline(originalMs = 60_000L, cuts = listOf(HlsBreak(10_000L, 20_000L)), segments = 6)
        val p1 = PropertyTest.Gens.long(-5000L, 100_000L)
        val p2 = PropertyTest.Gens.long(-5000L, 100_000L)
        PropertyTest.forAll(p1, p2, label = "hls-timeline-monotonic-clamped") { a, b ->
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            val oLo = timeline.toOriginal(lo)
            val oHi = timeline.toOriginal(hi)
            assertTrue("toOriginal($lo)=$oLo <= toOriginal($hi)=$oHi", oLo <= oHi)
            assertTrue(oLo in 0L..timeline.originalMs)
            assertTrue(oHi in 0L..timeline.originalMs)
        }
    }

    @Test fun broadcastAtMatchesChannelNameAndTvgIdCaseInsensitively() {
        val ch = Channel("组", "CCTV-1", listOf("https://example.org/live.m3u8"), tvgId = "cctv1")
        val prog = Programme("CCTV1", "新闻联播", 1000L, 2000L)
        val b = Broadcast(listOf(ch), "src", mapOf("CCTV1" to listOf(prog)))
        assertEquals(prog, b.at(0, 1500L))
        assertNull(b.at(0, 2500L))
    }
}
