package cn.liuguang.cinema

import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.player.EpisodeTiming
import cn.liuguang.cinema.player.NextEpisodeRequests
import cn.liuguang.cinema.ui.TvUpKeyAction
import cn.liuguang.cinema.ui.filmChromePolicy
import cn.liuguang.cinema.ui.tvUpKeyAction
import org.junit.Assert.*
import org.junit.Test

class PlaybackChromeAndAdvanceTest {
    private val neighbor: (Int, Int) -> Int? = { index, delta -> (index + delta).takeIf { it in 0..4 } }

    @Test fun rapidNextStepsFromPendingTargetWithoutSwallowingOrReusingStaleIndex() {
        val requests = NextEpisodeRequests()
        val firstTarget = requests.targetIndex(playingIndex = 0, delta = 1, lookupActive = false, neighbor = neighbor)
        assertEquals(1, firstTarget)
        val first = requests.start(firstTarget!!)

        // The playing episode is still index 0 while lookup 1 is in flight.
        val secondTarget = requests.targetIndex(playingIndex = 0, delta = 1, lookupActive = true, neighbor = neighbor)
        assertEquals(2, secondTarget)
        val second = requests.start(secondTarget!!)
        assertFalse(requests.isCurrent(first))
        assertTrue(requests.isCurrent(second))

        val thirdTarget = requests.targetIndex(0, 1, lookupActive = true, neighbor = neighbor)
        assertEquals(3, thirdTarget)
        val third = requests.start(thirdTarget!!)
        assertFalse(requests.isCurrent(second))

        val lastTarget = requests.targetIndex(0, 1, lookupActive = true, neighbor = neighbor)
        assertEquals(4, lastTarget)
        val last = requests.start(lastTarget!!)
        // Beyond the last episode, callers must not cancel the active lookup.
        assertNull(requests.targetIndex(0, 1, lookupActive = true, neighbor = neighbor))
        assertTrue(requests.isCurrent(last))

        // Seeking back from the pending target uses the pending index, not stale index 0.
        assertEquals(3, requests.targetIndex(0, -1, lookupActive = true, neighbor = neighbor))
        // Stale completions never clear the newer pending request.
        requests.finish(first)
        assertTrue(requests.isCurrent(last))
        requests.finish(last)
        assertTrue(requests.isCurrent(third) == false)

        requests.reset()
        assertFalse(requests.isCurrent(third))
        assertEquals(1, requests.targetIndex(0, 1, lookupActive = false, neighbor = neighbor))
    }

    @Test fun currentPositionMarksValidateAndRoundTripWithoutOldTailFallback() {
        val base = EpisodeTiming(intro = 30_000L, tail = 20_000L, own = true)
        val intro = base.markIntroAt(95_000L)
        assertEquals(95_000L, intro.intro)
        assertTrue(intro.introOn)
        assertEquals(95_000L, intro.start(600_000L))
        assertTrue(intro.own)
        assertEquals("", intro.currentMarkIssue(600_000L, forIntro = true))
        assertTrue(base.markIntroAt(0L).currentMarkIssue(600_000L, forIntro = true).isEmpty())
        assertTrue(base.markIntroAt(500L).currentMarkIssue(600_000L, forIntro = true).isNotEmpty())
        assertTrue(base.markIntroAt(595_000L).currentMarkIssue(600_000L, forIntro = true).isNotEmpty())
        assertTrue(base.markIntroAt(90_000L).currentMarkIssue(0L, forIntro = true).isNotEmpty())

        val outro = base.markOutroAt(450_000L)
        assertEquals(450_000L, outro.from)
        assertEquals(0L, outro.tail)
        assertEquals(0.0, outro.percentage, 0.0)
        assertTrue(outro.outroOn)
        assertEquals(450_000L, outro.credits(600_000L))
        assertEquals("", outro.currentMarkIssue(600_000L, forIntro = false))
        val restored = EpisodeTiming.fromJson(outro.json(), own = true, enabled = true)
        assertEquals(outro, restored)

        // Zero or very early timestamps must not silently fall back to the old tail duration.
        val zeroOutro = base.markOutroAt(0L)
        assertEquals(0L, zeroOutro.credits(600_000L))
        assertTrue(zeroOutro.currentMarkIssue(600_000L, forIntro = false).isNotEmpty())
        assertTrue(base.markOutroAt(20_000L).currentMarkIssue(600_000L, forIntro = false).isNotEmpty())
    }

    @Test fun filmChromePolicyReducesPhoneOcclusionAndKeepsTabletRich() {
        val landscapePhone = filmChromePolicy(portrait = false, small = false, tablet = false,
            widthDp = 844f, heightDp = 390f, fontScale = 1f)
        assertTrue(landscapePhone.compactPhone)
        assertFalse(landscapePhone.showSideMute)
        assertFalse(landscapePhone.showClock)
        assertFalse(landscapePhone.showInfo)
        assertTrue(landscapePhone.playSmall)
        assertEquals(42.dp, landscapePhone.actionMinHeight)
        assertFalse(landscapePhone.richTablet)

        val portraitPhone = filmChromePolicy(portrait = true, small = false, tablet = false,
            widthDp = 390f, heightDp = 844f, fontScale = 1f)
        assertFalse(portraitPhone.compactPhone)
        assertEquals(48.dp, portraitPhone.actionMinHeight)
        assertFalse(portraitPhone.richTablet)

        val landscapeTablet = filmChromePolicy(portrait = false, small = false, tablet = true,
            widthDp = 1280f, heightDp = 800f, fontScale = 1f)
        assertFalse(landscapeTablet.compactPhone)
        assertTrue(landscapeTablet.showSideMute)
        assertTrue(landscapeTablet.showClock)
        assertTrue(landscapeTablet.richTablet)
        assertEquals(48.dp, landscapeTablet.actionMinHeight)
    }

    @Test fun tvUpOpensTimingOnlyWhenChromeHiddenAndNotBusy() {
        // Hidden chrome on VOD opens Drawer.Timing directly on first press.
        assertEquals(TvUpKeyAction.OpenTiming, tvUpKeyAction(tv = true, controls = false, previewActive = false,
            drawerOpen = false, locked = false, liveMultiStation = false, canTiming = true))
        // Live channel surfing and non-timing media keep their existing hidden-chrome behavior.
        assertEquals(TvUpKeyAction.TuneChannel, tvUpKeyAction(tv = true, controls = false, previewActive = false,
            drawerOpen = false, locked = false, liveMultiStation = true, canTiming = false))
        assertEquals(TvUpKeyAction.Summon, tvUpKeyAction(tv = true, controls = false, previewActive = false,
            drawerOpen = false, locked = false, liveMultiStation = false, canTiming = false))
        // Visible chrome, seek preview, open drawer, lock and non-TV keep their existing contracts.
        assertEquals(TvUpKeyAction.None, tvUpKeyAction(tv = true, controls = true, previewActive = false,
            drawerOpen = false, locked = false, liveMultiStation = false, canTiming = true))
        assertEquals(TvUpKeyAction.None, tvUpKeyAction(tv = true, controls = false, previewActive = true,
            drawerOpen = false, locked = false, liveMultiStation = false, canTiming = true))
        assertEquals(TvUpKeyAction.None, tvUpKeyAction(tv = true, controls = false, previewActive = false,
            drawerOpen = true, locked = false, liveMultiStation = false, canTiming = true))
        assertEquals(TvUpKeyAction.None, tvUpKeyAction(tv = true, controls = false, previewActive = false,
            drawerOpen = false, locked = true, liveMultiStation = false, canTiming = true))
        assertEquals(TvUpKeyAction.None, tvUpKeyAction(tv = false, controls = false, previewActive = false,
            drawerOpen = false, locked = false, liveMultiStation = false, canTiming = true))
    }
}
