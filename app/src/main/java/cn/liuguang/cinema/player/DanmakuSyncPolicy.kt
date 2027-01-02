package cn.liuguang.cinema.player

import androidx.media3.common.Player
import cn.liuguang.cinema.BuildConfig
import kotlin.math.abs

/** Pure lifecycle/danmaku-clock policies for unit tests plus [DanmakuSync] debug logging. */
internal object DanmakuSyncPolicy {
    fun shouldPauseOnStop(isChangingConfigurations: Boolean, inPip: Boolean, enteringPip: Boolean,
                          isAudioItem: Boolean, backgroundMode: String?): Boolean =
        !isChangingConfigurations && !inPip && !enteringPip && !isAudioItem && backgroundMode != "audio"

    fun isSeekDiscontinuity(reason: Int): Boolean =
        reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT

    fun isTimelineJump(fromStampMs: Long, toStampMs: Long, thresholdMs: Long = 1_500L): Boolean =
        fromStampMs >= 0L && abs(toStampMs - fromStampMs) >= thresholdMs

    /** Stateless render visibility: after a jump or resume only rows active at stamp are drawn,
     * so background-stalled rows never replay in a burst. */
    fun isLineVisibleAt(cueStartMs: Long, lineEndMs: Long, maxDurationMs: Long, stampMs: Long): Boolean =
        stampMs >= cueStartMs && stampMs < lineEndMs && stampMs - cueStartMs < maxDurationMs

    fun shouldReloadWindowImmediately(slotChanged: Boolean, resumedOrPip: Boolean, jumped: Boolean): Boolean =
        slotChanged || resumedOrPip || jumped

    fun debugLog(message: String) {
        if (!BuildConfig.DEBUG) return
        try {
            android.util.Log.d("DanmakuSync", "[DanmakuSync] $message")
        } catch (_: Throwable) {
            // Local JVM unit tests use unmocked android.util.Log stubs.
        }
    }
}

/** Monotonic epoch tokens: callbacks from retired player/source generations are rejected. */
internal class GenerationGuard {
    private var epoch: Long = 0L
    @Synchronized fun next(): Long { epoch += 1L; return epoch }
    @Synchronized fun current(): Long = epoch
    @Synchronized fun isCurrent(token: Long): Boolean = token == epoch
}

/** Transient audio-focus loss pauses and resumes only if playback was still requested
 * and the user did not explicitly pause during the loss; mix mode never grabs focus. */
internal class AudioFocusResumePolicy(private val mixEnabled: Boolean = false) {
    var resumeOnGain: Boolean = false
        private set

    fun onTransientLoss(playingRequested: Boolean): Boolean {
        if (mixEnabled) return false
        resumeOnGain = playingRequested
        return true
    }

    fun onPermanentLoss(): Boolean {
        if (mixEnabled) return false
        resumeOnGain = false
        return true
    }

    fun onUserPause() { resumeOnGain = false }

    fun onGain(): Boolean {
        val shouldResume = resumeOnGain && !mixEnabled
        resumeOnGain = false
        return shouldResume
    }
}
