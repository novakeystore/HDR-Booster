package com.ret.hdrbooster

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/**
 * Runtime gate for a genuine SDR -> HDR10 surface pipeline.
 * This does not perform conversion; it prevents the app from assuming that
 * an HEVC encoder automatically supports 10-bit HDR output.
 */
data class Hdr10EncoderCapability(
    val codecName: String?,
    val supportsMain10Hdr10: Boolean,
    val supportsHdrEditing: Boolean,
    val supportsSurfaceInput: Boolean,
    val supported: Boolean,
    val explanation: String
)

object Hdr10CapabilityProbe {
    fun findEncoder(): Hdr10EncoderCapability {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals("video/hevc", true) } }

        for (codec in candidates) {
            val caps = try { codec.getCapabilitiesForType("video/hevc") } catch (_: Exception) { continue }
            val main10 = caps.profileLevels.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            }
            val surface = caps.colorFormats.contains(
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            val hdrEditing = Build.VERSION.SDK_INT >= 33 &&
                try {
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                } catch (_: Exception) { false }

            if (main10 && surface && hdrEditing) {
                return Hdr10EncoderCapability(
                    codec.name, true, true, true, true,
                    "HEVC Main10 HDR10 + surface input + HDR editing are advertised."
                )
            }
        }

        return Hdr10EncoderCapability(
            null, false, false, false, false,
            "No HEVC encoder advertises all required HDR10 editing capabilities on this device."
        )
    }
}
