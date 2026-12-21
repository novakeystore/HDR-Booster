package com.ret.hdrbooster

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Surface

data class Hdr10EncoderSession(
    val codec: MediaCodec,
    val format: MediaFormat,
    val inputSurface: Surface
) : AutoCloseable {
    override fun close() {
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
        try { inputSurface.release() } catch (_: Exception) { }
    }
}

/** Configures an advertised HEVC Main10 profile. Output validation remains mandatory. */
object Hdr10EncoderFactory {
    fun create(width: Int, height: Int, bitrate: Int, frameRate: Int = 60): Hdr10EncoderSession {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        require(bitrate > 0 && frameRate > 0)
        check(Build.VERSION.SDK_INT >= 29) { "HDR10 surface encoding requires Android 10 or later" }

        val codecInfo = MediaCodecListCompat.findHdr10Encoder()
            ?: throw IllegalStateException("No HEVC Main10 surface encoder is available")
        val profiles = codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            .profileLevels.map { it.profile }.toSet()
        val profile = when {
            profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) ->
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) ->
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            else -> throw IllegalStateException("Encoder does not advertise HEVC Main10")
        }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PROFILE, profile)
        }

        val codec = MediaCodec.createByCodecName(codecInfo.name)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = codec.createInputSurface()
            codec.start()
            return Hdr10EncoderSession(codec, format, inputSurface)
        } catch (error: Throwable) {
            try { codec.release() } catch (_: Exception) { }
            throw error
        }
    }
}

private object MediaCodecListCompat {
    fun findHdr10Encoder(): MediaCodecInfo? {
        val codecs = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
        return codecs.firstOrNull { info ->
            if (!info.isEncoder || !info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) {
                false
            } else try {
                val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                val profiles = caps.profileLevels.map { it.profile }.toSet()
                val main10 = profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) ||
                    profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                val surface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                main10 && surface
            } catch (_: Exception) { false }
        }
    }
}
