@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.common.C
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.exoplayer.DefaultRenderersFactory
import cn.liuguang.cinema.BuildConfig

/** Pure audio-capability grading, stereo downmix matrix and per-item anti-loop fallback policy. */
internal object AudioCompatPolicy {
    const val PATH_NATIVE = "原生硬解"
    const val PATH_CORRECTED = "修正误判"
    const val PATH_SOFT = "兼容软解"
    const val PATH_SOFT_MIX = "兼容软解+降混回退"

    const val LABEL_EXCEEDS = "超出标称规格 · 兼容可播"
    const val LABEL_DRM = "DRM 受限"
    const val LABEL_UNSUPPORTED = "设备不支持此轨道"

    private const val SQRT_HALF = 0.70710677f

    /** Normal hardware prefers MediaCodec and falls back to FFmpeg only when unsupported (ON);
     * explicit "soft" or audioCompatFallback prefers the software/extension renderer (PREFER). */
    fun extensionRendererMode(decoderMode: String, fallbackActive: Boolean): Int =
        if (decoderMode == "soft" || fallbackActive) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON

    fun isTrackSelectable(supportCode: Int, trackType: Int = C.TRACK_TYPE_AUDIO): Boolean = when (supportCode) {
        C.FORMAT_HANDLED -> true
        C.FORMAT_EXCEEDS_CAPABILITIES -> true
        else -> false
    }

    /** Non-null hint overrides the generic description; null keeps the codec details text. */
    fun trackSupportHint(supportCode: Int): String? = when (supportCode) {
        C.FORMAT_HANDLED -> null
        C.FORMAT_EXCEEDS_CAPABILITIES -> LABEL_EXCEEDS
        C.FORMAT_UNSUPPORTED_DRM -> LABEL_DRM
        C.FORMAT_UNSUPPORTED_SUBTYPE, C.FORMAT_UNSUPPORTED_TYPE -> LABEL_UNSUPPORTED
        else -> LABEL_UNSUPPORTED
    }

    fun audioFormatName(mime: String?, codecs: String? = null): String {
        val m = mime.orEmpty().lowercase()
        return when (m) {
            "audio/mp4a-latm", "audio/aac", "audio/mp4" -> "AAC"
            "audio/ac3", "audio/x-ac3" -> "AC-3"
            "audio/eac3", "audio/x-eac3" -> "E-AC-3"
            "audio/eac3-joc" -> "E-AC-3 JOC"
            "audio/vnd.dts", "audio/dts" -> "DTS"
            "audio/vnd.dts.hd", "audio/dts-hd", "audio/vnd.dts.uhd;profile=p2", "audio/vnd.dts.hd;profile=lbr" -> "DTS-HD"
            "audio/true-hd", "audio/truehd", "audio/x-truehd" -> "TrueHD"
            "audio/mlp" -> "MLP"
            "audio/opus" -> "Opus"
            "audio/flac", "audio/x-flac" -> "FLAC"
            "audio/vorbis" -> "Vorbis"
            "audio/wma", "audio/x-ms-wma" -> "WMA"
            "audio/alac" -> "ALAC"
            "audio/mpeg", "audio/mp3" -> "MP3"
            "audio/raw", "audio/pcm", "audio/wav", "audio/x-wav" -> "PCM"
            else -> {
                val c = codecs.orEmpty().lowercase()
                when {
                    c.startsWith("ac-3") || c.startsWith("ac3") -> "AC-3"
                    c.startsWith("ec-3") || c.startsWith("eac3") -> "E-AC-3"
                    c.startsWith("dtsc") || c.startsWith("dts") -> "DTS"
                    c.startsWith("mlpa") || c.startsWith("mlp") -> "TrueHD"
                    c.startsWith("opus") -> "Opus"
                    c.startsWith("flac") -> "FLAC"
                    c.startsWith("vorbis") -> "Vorbis"
                    c.startsWith("alac") -> "ALAC"
                    c.startsWith("wma") -> "WMA"
                    c.startsWith("mp4a") -> "AAC"
                    m.isNotBlank() -> mime.orEmpty().substringAfterLast('/')
                    else -> "音频"
                }
            }
        }
    }

    fun isFfmpegAudioMime(mime: String?): Boolean = when (mime.orEmpty().lowercase()) {
        "audio/ac3", "audio/x-ac3", "audio/eac3", "audio/x-eac3", "audio/eac3-joc",
        "audio/true-hd", "audio/truehd", "audio/mlp", "audio/vnd.dts", "audio/dts",
        "audio/vnd.dts.hd", "audio/dts-hd", "audio/wma", "audio/x-ms-wma",
        "audio/opus", "audio/vorbis", "audio/flac", "audio/alac" -> true
        else -> false
    }

    /** Raw ITU-R BS.775 weights in Media3 PCM channel order, then convex-normalized per
     * stereo column so sum(L weights) == sum(R weights) == 1 (never clips above peak input). */
    fun stereoDownmixCoefficients(inputChannels: Int): FloatArray {
        val s = SQRT_HALF
        val raw: Pair<FloatArray, FloatArray> = when (inputChannels) {
            // 3.0: FL, FR, FC
            3 -> floatArrayOf(1f, 0f, s) to floatArrayOf(0f, 1f, s)
            // 4.0: FL, FR, BL, BR
            4 -> floatArrayOf(1f, 0f, s, 0f) to floatArrayOf(0f, 1f, 0f, s)
            // 5.0: FL, FR, FC, SL, SR
            5 -> floatArrayOf(1f, 0f, s, s, 0f) to floatArrayOf(0f, 1f, s, 0f, s)
            // 5.1: FL, FR, FC, LFE, BL, BR (LFE intentionally dropped in stereo fold)
            6 -> floatArrayOf(1f, 0f, s, 0f, s, 0f) to floatArrayOf(0f, 1f, s, 0f, 0f, s)
            // 7.0/6.1 symmetric layout: FL, FR, FC, LFE, BC, BL, BR
            7 -> floatArrayOf(1f, 0f, s, 0f, s, s, 0f) to floatArrayOf(0f, 1f, s, 0f, s, 0f, s)
            // 7.1: FL, FR, FC, LFE, BL, BR, SL, SR
            8 -> floatArrayOf(1f, 0f, s, 0f, s, 0f, s, 0f) to floatArrayOf(0f, 1f, s, 0f, 0f, s, 0f, s)
            else -> return FloatArray(0)
        }
        val lSum = raw.first.sum().coerceAtLeast(1e-6f)
        val rSum = raw.second.sum().coerceAtLeast(1e-6f)
        val scaleL = 1f / lSum
        val scaleR = 1f / rSum
        val out = FloatArray(inputChannels * 2)
        for (ch in 0 until inputChannels) {
            out[ch * 2] = raw.first[ch] * scaleL
            out[ch * 2 + 1] = raw.second[ch] * scaleR
        }
        return out
    }

    /** Processor for DefaultAudioSink. Registers identity matrices for mono/stereo (so they
     * bypass untouched) and 3..8 -> 2 stereo fold-down for surround PCM. */
    fun stereoDownmixProcessor(): ChannelMixingAudioProcessor {
        val processor = ChannelMixingAudioProcessor()
        processor.putChannelMixingMatrix(ChannelMixingMatrix(1, 1, floatArrayOf(1f)))
        processor.putChannelMixingMatrix(ChannelMixingMatrix(2, 2, floatArrayOf(1f, 0f, 0f, 1f)))
        for (channels in 3..8) {
            processor.putChannelMixingMatrix(ChannelMixingMatrix(channels, 2, stereoDownmixCoefficients(channels)))
        }
        return processor
    }

    fun isAudioTrackFailureCode(errorCode: Int): Boolean =
        errorCode in 5001..5004 || errorCode / 1000 == 5

    fun isAudioDecoderFailureCode(errorCode: Int, mime: String?): Boolean =
        (errorCode == 4001 || errorCode == 4003) && (mime == null || mime.startsWith("audio/"))

    fun isSilentTrackCondition(audioGroupCount: Int, selectedAudioTracks: Int, trackTypeDisabled: Boolean,
                               playbackReady: Boolean, playerVolume: Float, fallbackActive: Boolean): Boolean =
        audioGroupCount > 0 && selectedAudioTracks == 0 && !trackTypeDisabled &&
            playbackReady && playerVolume > 0f && !fallbackActive

    fun pathLabel(fallbackActive: Boolean, softRenderer: Boolean, correctedTrack: Boolean): String = when {
        fallbackActive -> PATH_SOFT_MIX
        softRenderer -> PATH_SOFT
        correctedTrack -> PATH_CORRECTED
        else -> PATH_NATIVE
    }

    fun debugLog(message: String) {
        if (!BuildConfig.DEBUG) return
        try {
            android.util.Log.d("AudioDecode", "[AudioDecode] $message")
        } catch (_: Throwable) {
            // Local JVM unit tests use unmocked android.util.Log stubs.
        }
    }
}

/** Per-item single automatic fallback token shared by AudioTrack errors, decoder init
 * errors and silent-unselected-track detection. Reset only when the item/source changes. */
internal class AudioCompatFallbackPolicy {
    var autoFallbackUsed: Boolean = false
        private set
    var lastTrigger: String? = null
        private set

    fun tryAutoFallback(trigger: String): Boolean {
        if (autoFallbackUsed) return false
        autoFallbackUsed = true
        lastTrigger = trigger
        return true
    }

    fun resetForNewItem() {
        autoFallbackUsed = false
        lastTrigger = null
    }
}
