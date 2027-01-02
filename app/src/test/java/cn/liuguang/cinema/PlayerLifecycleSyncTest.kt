package cn.liuguang.cinema

import androidx.media3.common.Player
import cn.liuguang.cinema.player.AudioFocusResumePolicy
import cn.liuguang.cinema.player.DanmakuPlan
import cn.liuguang.cinema.player.DanmakuStyle
import cn.liuguang.cinema.player.DanmakuSyncPolicy
import cn.liuguang.cinema.player.GenerationGuard
import cn.liuguang.cinema.player.TimedText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlayerLifecycleSyncTest {
    @Test fun enteringPipProtectsAgainstOnStopPauseAndResetsOnCallbackOrResume() {
        // Step 1: before enterPictureInPictureMode -> enteringPip=true, inPip still false on API 26-30.
        val entering = DanmakuSyncPolicy.shouldPauseOnStop(
            isChangingConfigurations = false, inPip = false, enteringPip = true,
            isAudioItem = false, backgroundMode = "pip")
        assertFalse("onStop during PiP transition must not pause entering video", entering)

        // Step 2: onPictureInPictureModeChanged(true) resets enteringPip and sets inPip -> still playing.
        val inPipAfterCallback = DanmakuSyncPolicy.shouldPauseOnStop(false, true, false, false, "pip")
        assertFalse(inPipAfterCallback)

        // Step 3: failed PiP entry (or onResume reset) clears enteringPip -> real background onStop pauses.
        val realBackground = DanmakuSyncPolicy.shouldPauseOnStop(false, false, false, false, "pip")
        assertTrue("non-audio background must still pause once protection cleared", realBackground)

        // Lockscreen/background rules for audio items, audio background mode and config rotation unchanged.
        assertFalse(DanmakuSyncPolicy.shouldPauseOnStop(false, false, false, true, "pip"))
        assertFalse(DanmakuSyncPolicy.shouldPauseOnStop(false, false, false, false, "audio"))
        assertFalse(DanmakuSyncPolicy.shouldPauseOnStop(true, false, false, false, "pip"))
    }

    @Test fun resumeAndSeekResyncRendersOnlyCurrentActiveRowsWithoutBacklogBurst() = runBlocking {
        // 600 comments at 50ms intervals -> dense comments from earlier minute must not burst after jump.
        val items = (0 until 600).map { i ->
            TimedText.Cue(i * 50L, i * 50L + 6_000L, "row-$i", 0xffffffff.toInt(), 1)
        }
        val plan = DanmakuPlan.build(items, DanmakuStyle(coverage = 1f, density = 3), 1920, 360, 34f, 2f) { 90f }
        assertTrue(plan.rows.size > 50)

        // Before jump at t=2s vs after jump to t=60s (simulating background catch-up / seek / resume).
        val now = 60_000L
        val rendered = mutableListOf<Int>()
        val bucket = plan.activeRows(now)
        for (i in bucket.indices) {
            val idx = bucket[i]
            val line = plan.rows[idx]
            if (DanmakuSyncPolicy.isLineVisibleAt(line.cue.start, line.end, plan.maxDuration, now)) rendered.add(idx)
        }
        val expected = plan.rows.indices.filter { i ->
            val l = plan.rows[i]
            DanmakuSyncPolicy.isLineVisibleAt(l.cue.start, l.end, plan.maxDuration, now)
        }
        assertEquals(expected.toSet(), rendered.toSet())
        // Every rendered row belongs to current clock window; none from pre-jump 1-10s era remain.
        assertTrue(rendered.none { plan.rows[it].cue.start < now - 20_000L })
        assertEquals(rendered.size, rendered.toSet().size) // no duplicated draw after realign

        assertTrue(DanmakuSyncPolicy.isTimelineJump(2_000L, 60_000L))
        assertFalse(DanmakuSyncPolicy.isTimelineJump(60_000L, 60_016L))
        assertTrue(DanmakuSyncPolicy.isSeekDiscontinuity(Player.DISCONTINUITY_REASON_SEEK))
        assertFalse(DanmakuSyncPolicy.isSeekDiscontinuity(0))
        assertTrue(DanmakuSyncPolicy.shouldReloadWindowImmediately(false, resumedOrPip = true, jumped = false))
        assertTrue(DanmakuSyncPolicy.shouldReloadWindowImmediately(true, resumedOrPip = false, jumped = false))
        assertFalse(DanmakuSyncPolicy.shouldReloadWindowImmediately(false, false, false))
    }

    @Test fun rapidSourceSwitchEpochGuardRejectsAllStaleCallbacks() {
        val guard = GenerationGuard()
        val applied = mutableListOf<Pair<Long, String>>()
        var lastToken = guard.next()

        fun callback(token: Long, source: String) {
            if (guard.isCurrent(token)) applied.add(token to source)
        }

        for (i in 1..25) {
            val token = guard.next()
            lastToken = token
            callback(lastToken - 2, "stale-A-$i")
            callback(lastToken - 1, "stale-B-$i")
        }
        callback(lastToken, "winner-C")
        assertEquals(listOf(lastToken to "winner-C"), applied)
    }

    @Test fun audioFocusTransientLossResumesOnlyWhenPlaybackStillRequested() {
        val focus = AudioFocusResumePolicy(mixEnabled = false)
        assertTrue(focus.onTransientLoss(playingRequested = true))
        assertTrue(focus.resumeOnGain)
        assertTrue("gain after transient loss while playing resumes", focus.onGain())
        assertFalse("focus gain resumes at most once", focus.onGain())

        // User pauses during a phone call -> focus regain must not surprise-start playback.
        assertTrue(focus.onTransientLoss(playingRequested = true))
        focus.onUserPause()
        assertFalse(focus.onGain())

        assertTrue(focus.onPermanentLoss())
        assertFalse(focus.onGain())

        // User-initiated pause before transient loss (playingRequested=false) never auto-resumes.
        assertTrue(focus.onTransientLoss(playingRequested = false))
        assertFalse(focus.onGain())

        // Mix-with-others mode never takes over focus or pauses playback.
        val mixing = AudioFocusResumePolicy(mixEnabled = true)
        assertFalse(mixing.onTransientLoss(playingRequested = true))
        assertFalse(mixing.onGain())
        assertFalse(mixing.onPermanentLoss())
    }
}
