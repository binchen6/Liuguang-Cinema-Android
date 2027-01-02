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

    /** PlaybackService coroutine/callback epoch guard against retired source generations. */
    @JvmStatic fun isCurrentEpoch(epoch: Long, current: Long, closing: Boolean): Boolean =
        !closing && epoch == current

    /** Pure IJK audio-focus decision wired into [IjkEngine.focusChanged]. */
    @JvmStatic fun audioFocusAction(change: Int, mixEnabled: Boolean, released: Boolean, hasCore: Boolean,
                                   prepared: Boolean, requested: Boolean, resumeOnGain: Boolean): AudioFocusDecision {
        if (mixEnabled || released || !hasCore) return AudioFocusDecision()
        return when (change) {
            android.media.AudioManager.AUDIOFOCUS_LOSS -> AudioFocusDecision(
                handled = true, setResumeFlag = true, resumeFlagValue = false, usePauseMethod = true)
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioFocusDecision(
                handled = true, setResumeFlag = true, resumeFlagValue = requested,
                pauseCore = prepared, clearRequested = true)
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> AudioFocusDecision(
                handled = true, duckVolume = true)
            android.media.AudioManager.AUDIOFOCUS_GAIN -> AudioFocusDecision(
                handled = true, restoreVolume = true,
                setResumeFlag = resumeOnGain, resumeFlagValue = false, play = resumeOnGain)
            else -> AudioFocusDecision()
        }
    }

    fun debugLog(message: String) {
        if (!BuildConfig.DEBUG) return
        try {
            android.util.Log.d("DanmakuSync", "[DanmakuSync] $message")
        } catch (_: Throwable) {
            // Local JVM unit tests use unmocked android.util.Log stubs.
        }
    }
}

internal data class AudioFocusDecision(
    val handled: Boolean = false,
    val setResumeFlag: Boolean = false,
    val resumeFlagValue: Boolean = false,
    val usePauseMethod: Boolean = false,
    val pauseCore: Boolean = false,
    val clearRequested: Boolean = false,
    val duckVolume: Boolean = false,
    val restoreVolume: Boolean = false,
    val play: Boolean = false
)
