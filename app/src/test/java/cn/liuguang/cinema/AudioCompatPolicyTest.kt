package cn.liuguang.cinema

import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import cn.liuguang.cinema.player.AudioCompatFallbackPolicy
import cn.liuguang.cinema.player.AudioCompatPolicy
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class AudioCompatPolicyTest {
    @Test fun exceedsCapabilitiesCorrectedWhileDrmAndUnsupportedStaySeparate() {
        assertTrue(AudioCompatPolicy.isTrackSelectable(C.FORMAT_HANDLED))
        assertTrue(AudioCompatPolicy.isTrackSelectable(C.FORMAT_EXCEEDS_CAPABILITIES))
        assertFalse(AudioCompatPolicy.isTrackSelectable(C.FORMAT_UNSUPPORTED_DRM))
        assertFalse(AudioCompatPolicy.isTrackSelectable(C.FORMAT_UNSUPPORTED_SUBTYPE))
        assertFalse(AudioCompatPolicy.isTrackSelectable(C.FORMAT_UNSUPPORTED_TYPE))

        assertNull(AudioCompatPolicy.trackSupportHint(C.FORMAT_HANDLED))
        assertEquals("超出标称规格 · 兼容可播", AudioCompatPolicy.trackSupportHint(C.FORMAT_EXCEEDS_CAPABILITIES))
        assertEquals("DRM 受限", AudioCompatPolicy.trackSupportHint(C.FORMAT_UNSUPPORTED_DRM))
        assertEquals("设备不支持此轨道", AudioCompatPolicy.trackSupportHint(C.FORMAT_UNSUPPORTED_SUBTYPE))
        assertEquals("设备不支持此轨道", AudioCompatPolicy.trackSupportHint(C.FORMAT_UNSUPPORTED_TYPE))

        assertEquals("修正误判", AudioCompatPolicy.pathLabel(fallbackActive = false, softRenderer = false, correctedTrack = true))
        assertEquals("原生硬解", AudioCompatPolicy.pathLabel(fallbackActive = false, softRenderer = false, correctedTrack = false))
        assertEquals("兼容软解", AudioCompatPolicy.pathLabel(fallbackActive = false, softRenderer = true, correctedTrack = false))
        assertEquals("兼容软解+降混回退", AudioCompatPolicy.pathLabel(fallbackActive = true, softRenderer = false, correctedTrack = false))
    }

    @Test fun audioFormatNamesCoverSurroundAndLosslessCodecs() {
        assertEquals("AAC", AudioCompatPolicy.audioFormatName("audio/mp4a-latm"))
        assertEquals("AC-3", AudioCompatPolicy.audioFormatName("audio/ac3"))
        assertEquals("E-AC-3", AudioCompatPolicy.audioFormatName("audio/eac3"))
        assertEquals("DTS", AudioCompatPolicy.audioFormatName("audio/vnd.dts"))
        assertEquals("DTS", AudioCompatPolicy.audioFormatName("audio/dts"))
        assertEquals("TrueHD", AudioCompatPolicy.audioFormatName("audio/true-hd"))
        assertEquals("Opus", AudioCompatPolicy.audioFormatName("audio/opus"))
        assertEquals("FLAC", AudioCompatPolicy.audioFormatName("audio/flac"))
        assertEquals("Vorbis", AudioCompatPolicy.audioFormatName("audio/vorbis"))
        assertEquals("WMA", AudioCompatPolicy.audioFormatName("audio/x-ms-wma"))
        assertEquals("ALAC", AudioCompatPolicy.audioFormatName("audio/alac"))
        assertEquals("MP3", AudioCompatPolicy.audioFormatName("audio/mpeg"))
        assertTrue(AudioCompatPolicy.isFfmpegAudioMime("audio/ac3"))
        assertTrue(AudioCompatPolicy.isFfmpegAudioMime("audio/vnd.dts"))
        assertFalse(AudioCompatPolicy.isFfmpegAudioMime("video/avc"))
    }

    private fun assertStereoMatrixNormalized(inputChannels: Int) {
        val flat = AudioCompatPolicy.stereoDownmixCoefficients(inputChannels)
        assertEquals(inputChannels * 2, flat.size)
        var sumL = 0f
        var sumR = 0f
        var energyL = 0.0
        var energyR = 0.0
        for (ch in 0 until inputChannels) {
            val l = flat[ch * 2]
            val r = flat[ch * 2 + 1]
            assertTrue(l >= 0f && r >= 0f)
            sumL += l
            sumR += r
            energyL += l * l
            energyR += r * r
        }
        assertEquals(1f, sumL, 1e-4f)
        assertEquals(1f, sumR, 1e-4f)
        assertEquals(energyL, energyR, 1e-5)
        // Center (index 2 on non-quad layouts) feeds both L and R equally; LFE (index 3 on 5.1/7.1) is dropped.
        if (inputChannels != 4) assertEquals(flat[2 * 2], flat[2 * 2 + 1], 1e-5f)
        assertEquals(flat[0 * 2], flat[1 * 2 + 1], 1e-5f)
        assertEquals(flat[0 * 2 + 1], flat[1 * 2], 1e-5f)
        if (inputChannels == 6 || inputChannels == 8) assertEquals(0f, flat[3 * 2], 1e-5f)
    }

    @Test fun stereoDownmixMatrixNormalizedAndSymmetricAcrossLayouts() {
        assertEquals(0, AudioCompatPolicy.stereoDownmixCoefficients(2).size)
        for (ch in 3..8) assertStereoMatrixNormalized(ch)

        val m51 = AudioCompatPolicy.stereoDownmixCoefficients(6)
        // ITU ratio FC:FL == 1/sqrt(2) preserved after normalization.
        assertEquals(m51[0 * 2] * 0.70710677f, m51[2 * 2], 1e-5f)
        assertEquals(1f, m51[0 * 2] + m51[2 * 2] + m51[4 * 2], 1e-5f)

        // Constant-power sanity: equal-weight phantom center is balanced between L and R.
        val lOut = m51[2 * 2] * 1f
        val rOut = m51[2 * 2 + 1] * 1f
        assertEquals(lOut, rOut, 1e-6f)
        assertTrue(sqrt(0.5) in 0.7..0.71)
    }

    @Test fun audioTrackAndSilentConditionsAndAntiLoopStateMachine() {
        for (code in listOf(5001, 5002, 5003, 5004)) assertTrue(AudioCompatPolicy.isAudioTrackFailureCode(code))
        assertTrue(AudioCompatPolicy.isAudioTrackFailureCode(5999))
        assertFalse(AudioCompatPolicy.isAudioTrackFailureCode(3001))
        assertTrue(AudioCompatPolicy.isAudioDecoderFailureCode(4001, "audio/eac3"))
        assertTrue(AudioCompatPolicy.isAudioDecoderFailureCode(4003, "audio/ac3"))
        assertFalse(AudioCompatPolicy.isAudioDecoderFailureCode(4001, "video/hevc"))
        assertFalse(AudioCompatPolicy.isAudioDecoderFailureCode(4002, "audio/aac"))

        // Single automatic fallback per item shared across error and silent triggers.
        val policy = AudioCompatFallbackPolicy()
        assertTrue(policy.tryAutoFallback("audio_track_5001"))
        assertFalse(policy.tryAutoFallback("silent_audio_track"))
        assertEquals("audio_track_5001", policy.lastTrigger)

        // Silent predicate refuses user-disabled track, zero volume, non-ready or already-in-fallback.
        assertTrue(AudioCompatPolicy.isSilentTrackCondition(1, 0, false, true, 1f, false))
        assertFalse(AudioCompatPolicy.isSilentTrackCondition(1, 0, true, true, 1f, false))
        assertFalse(AudioCompatPolicy.isSilentTrackCondition(1, 0, false, true, 0f, false))
        assertFalse(AudioCompatPolicy.isSilentTrackCondition(1, 0, false, false, 1f, false))
        assertFalse(AudioCompatPolicy.isSilentTrackCondition(1, 0, false, true, 1f, true))
        assertFalse(AudioCompatPolicy.isSilentTrackCondition(1, 1, false, true, 1f, false))

        // Switching episode/source resets both flag and anti-loop token.
        policy.resetForNewItem()
        assertFalse(policy.autoFallbackUsed)
        assertNull(policy.lastTrigger)
        assertTrue(policy.tryAutoFallback("silent_on_new_item"))
    }

    @Test fun normalModeUsesExtensionOnAndFallbackOrSoftUsesPrefer() {
        assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
            AudioCompatPolicy.extensionRendererMode("hardware", false))
        assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
            AudioCompatPolicy.extensionRendererMode("auto", false))
        assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            AudioCompatPolicy.extensionRendererMode("soft", false))
        assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            AudioCompatPolicy.extensionRendererMode("hardware", true))
    }
}
