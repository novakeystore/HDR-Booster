package com.ret.hdrbooster

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build

data class Hdr10EncoderSession(
    val codec: MediaCodec,
    val format: MediaFormat,
    val inputSurface: android.view.Surface
) : AutoCloseable {
    override fun close() {
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
        try { inputSurface.release() } catch (_: Exception) { }
    }
}

/**
 * Creates a surface-input HEVC Main10 encoder configured for BT.2020 / ST2084.
 * This configures the encoder only; caller must feed actual PQ-rendered frames
 * and must not treat the resulting file as valid HDR10 until metadata/pixels
 * have been validated.
 */
object Hdr10EncoderFactory {
    fun create(width: Int, height: Int, bitrate: Int, frameRate: Int = 60): Hdr10EncoderSession {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        require(bitrate > 0)
        require(frameRate > 0)
        check(Build.VERSION.SDK_INT >= 29) { "HDR10 surface encoding requires Android 10 or later" }

        val codecInfo = MediaCodecListCompat.findHdr10Encoder()
            ?: throw IllegalStateException("No HEVC Main10 HDR editing encoder is available")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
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
            } else {
                try {
                    val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    val main10 = caps.profileLevels.any {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                    }
                    val surface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    val hdrEditing = Build.VERSION.SDK_INT >= 33 &&
                        caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                    main10 && surface && hdrEditing
                } catch (_: Exception) { false }
            }
        }
    }
}
