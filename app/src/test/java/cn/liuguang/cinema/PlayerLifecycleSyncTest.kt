package cn.liuguang.cinema

import android.media.AudioManager
import androidx.media3.common.Player
import cn.liuguang.cinema.player.DanmakuPlan
import cn.liuguang.cinema.player.DanmakuStyle
import cn.liuguang.cinema.player.DanmakuSyncPolicy
import cn.liuguang.cinema.player.PlaybackArtworkCache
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
        // PlaybackService's live epoch guard used by its listeners/coroutines.
        assertTrue(DanmakuSyncPolicy.isCurrentEpoch(4L, 4L, closing = false))
        assertFalse(DanmakuSyncPolicy.isCurrentEpoch(3L, 4L, closing = false))
        assertFalse(DanmakuSyncPolicy.isCurrentEpoch(4L, 4L, closing = true))

        // Wired PlaybackArtworkCache generation tokens reject callbacks from retired loads.
        val cache = PlaybackArtworkCache(maxEntries = 4)
        val applied = mutableListOf<String>()
        val firstToken = cache.begin(setOf("k"))
        for (i in 1..25) {
            val token = cache.begin(setOf("k"))
            if (cache.putIfCurrent(firstToken, "k", byteArrayOf(1))) applied.add("stale-$i")
            if (cache.putIfCurrent(token, "k", byteArrayOf(i.toByte()))) applied.add("current-$i")
        }
        assertEquals(25, applied.size)
        assertTrue(applied.none { it.startsWith("stale-") })
        val retired = cache.begin(setOf("k"))
        cache.invalidate()
        assertFalse(cache.putIfCurrent(retired, "k", byteArrayOf(9)))
        assertFalse(cache.isCurrent(retired, "k"))
    }

    @Test fun ijkAudioFocusWiredPolicyPausesAndResumesOnlyWhenPlaybackStillRequested() {
        // Mirrors the state fields read/updated by IjkEngine.focusChanged on each decision.
        var resumeOnGain = false
        var requested = true
        var playing = true

        fun applyFocus(change: Int, mix: Boolean = false): Boolean {
            val d = DanmakuSyncPolicy.audioFocusAction(
                change, mix, released = false, hasCore = true,
                prepared = true, requested = requested, resumeOnGain = resumeOnGain)
            if (!d.handled) return false
            if (d.restoreVolume) { /* volume restored by IjkEngine */ }
            if (d.setResumeFlag) resumeOnGain = d.resumeFlagValue
            if (d.usePauseMethod) { playing = false; requested = false }
            if (d.pauseCore || d.clearRequested) {
                if (d.pauseCore) playing = false
                requested = false
            }
            if (d.play) { playing = true; requested = true }
            return true
        }

        // Transient loss pauses and arms resume because playback was requested.
        assertTrue(applyFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT))
        assertTrue(resumeOnGain)
        assertFalse(playing)
        assertFalse(requested)
        assertTrue(applyFocus(AudioManager.AUDIOFOCUS_GAIN))
        assertTrue(playing)
        assertFalse(resumeOnGain)
        // A second gain does not re-trigger play.
        applyFocus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("gain only resumes once per transient loss", resumeOnGain)

        // User pause during transient loss: IjkEngine.handleSetPlayWhenReady(false) calls abandon(),
        // which clears resumeOnGain as well as requested -> subsequent GAIN must not resume.
        requested = true; playing = true
        applyFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        requested = false
        resumeOnGain = false // IjkEngine.abandon() on user pause
        applyFocus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("user pause during transient loss must not surprise-resume", playing)

        // Permanent loss pauses without auto-resume; mix mode never handles focus.
        requested = true; playing = true
        applyFocus(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(playing)
        assertFalse(resumeOnGain)
        assertFalse(applyFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, mix = true))
        assertFalse(applyFocus(AudioManager.AUDIOFOCUS_GAIN, mix = true))
    }
}
