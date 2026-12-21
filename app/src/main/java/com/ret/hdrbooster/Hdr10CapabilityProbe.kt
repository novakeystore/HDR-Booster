package com.ret.hdrbooster

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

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
            val profiles = caps.profileLevels.map { it.profile }.toSet()
            val main10 = profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) ||
                profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
            val surface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            val hdrEditing = Build.VERSION.SDK_INT >= 33 && try {
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
            } catch (_: Exception) { false }

            if (main10 && surface) {
                return Hdr10EncoderCapability(
                    codec.name, true, hdrEditing, true, true,
                    "HEVC Main10 profile + surface input advertised. Actual HDR10 output is verified after encoding."
                )
            }
        }

        return Hdr10EncoderCapability(
            null, false, false, false, false,
            "No HEVC Main10 encoder with surface input was advertised by this device."
        )
    }
}
