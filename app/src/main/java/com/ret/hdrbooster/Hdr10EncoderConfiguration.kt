package com.ret.hdrbooster

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * Builds and configures the encoder side of the HDR render pipeline.
 *
 * This class deliberately does not claim to convert video: callers must feed
 * actual 10-bit BT.2020/PQ frames into the returned input Surface. Supplying
 * ordinary SDR frames and only setting these format keys is not HDR conversion.
 */
data class Hdr10EncoderRequest(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val bitrate: Int,
    val iFrameIntervalSeconds: Int = 2
)

data class ConfiguredHdr10Encoder(
    val codec: MediaCodec,
    val inputSurface: android.view.Surface,
    val codecName: String,
    val outputFormat: MediaFormat
) {
    fun release() {
        try { inputSurface.release() } catch (_: Exception) { }
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
    }
}

object Hdr10EncoderConfiguration {
    fun buildFormat(request: Hdr10EncoderRequest): MediaFormat {
        require(request.width > 0 && request.height > 0)
        require(request.frameRate > 0)
        require(request.bitrate > 0)

        return MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_HEVC,
            request.width,
            request.height
        ).apply {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_FRAME_RATE, request.frameRate)
            setInteger(MediaFormat.KEY_BIT_RATE, request.bitrate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, request.iFrameIntervalSeconds)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        }
    }

    /**
     * Configures a real HEVC Main10 encoder with a Surface input. The returned
     * Surface still needs a correctly configured 10-bit BT.2020/PQ EGL producer.
     */
    fun createSurfaceEncoder(request: Hdr10EncoderRequest): ConfiguredHdr10Encoder {
        val format = buildFormat(request)
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } }

        var lastError: Exception? = null
        for (info in candidates) {
            val caps = try {
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            } catch (_: Exception) {
                continue
            }
            val hasMain10 = caps.profileLevels.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            }
            val hasSurface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (!hasMain10 || !hasSurface) continue

            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createByCodecName(info.name)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = codec.createInputSurface()
                codec.start()
                return ConfiguredHdr10Encoder(codec, surface, info.name, format)
            } catch (error: Exception) {
                lastError = error
                try { codec?.release() } catch (_: Exception) { }
            }
        }

        throw IllegalStateException(
            "No usable HEVC Main10 surface encoder found" +
                (lastError?.message?.let { ": $it" } ?: "")
        )
    }
}
