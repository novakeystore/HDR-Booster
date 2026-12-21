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
        // ALL_CODECS is intentional: some vendor codecs are omitted from the
        // regular list even though they can be created by their codec name.
        val candidates = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals("video/hevc", true) } }

        var sawHevc = false
        var sawSurface = false
        val supported = candidates.mapNotNull { codec ->
            val caps = try { codec.getCapabilitiesForType("video/hevc") } catch (_: Exception) { return@mapNotNull null }
            sawHevc = true
            val profiles = caps.profileLevels.map { it.profile }.toSet()
            val main10 = profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) ||
                profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
            val surface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (surface) sawSurface = true
            if (!main10 || !surface) return@mapNotNull null
            val hdrEditing = Build.VERSION.SDK_INT >= 33 && try {
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
            } catch (_: Exception) { false }
            // HDR10 export is hardware-only. Never count a software HEVC encoder as support.
            val hardware = Build.VERSION.SDK_INT >= 29 && try { codec.isHardwareAccelerated } catch (_: Exception) { false }
            if (!hardware) return@mapNotNull null
            Triple(codec, hdrEditing, hardware)
        }.sortedByDescending { it.third }

        val selected = supported.firstOrNull()
        if (selected != null) {
            return Hdr10EncoderCapability(
                selected.first.name, true, selected.second, true, true,
                "Compatible hardware HEVC Main10 surface encoder found. Software encoders are excluded; output metadata is verified after encoding."
            )
        }

        val reason = when {
            !sawHevc -> "Android did not expose any HEVC encoder in the complete codec list."
            !sawSurface -> "HEVC encoders were found, but none advertised surface input."
            else -> "No hardware HEVC Main10 encoder with surface input was found. Software encoders are not accepted for HDR10 export."
        }
        return Hdr10EncoderCapability(null, false, false, sawSurface, false, reason)
    }
}
