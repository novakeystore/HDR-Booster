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

object Hdr10EncoderFactory {
    /**
     * Selects the largest aspect-ratio-preserving even output size that at least
     * one hardware Main10 surface encoder advertises for the requested frame rate.
     */
    fun selectSupportedSize(width: Int, height: Int, frameRate: Int): Pair<Int, Int> {
        require(width >= 2 && height >= 2 && frameRate > 0)
        val scales = listOf(1.0, 0.9, 0.8, 0.7, 0.6, 0.5, 0.4, 0.33, 0.25)
        for (scale in scales) {
            val candidateWidth = ((width * scale).toInt() / 2) * 2
            val candidateHeight = ((height * scale).toInt() / 2) * 2
            if (candidateWidth < 2 || candidateHeight < 2) continue
            if (MediaCodecListCompat.findHdr10Encoders(candidateWidth, candidateHeight, frameRate).isNotEmpty()) {
                return candidateWidth to candidateHeight
            }
        }
        throw IllegalStateException("No hardware HEVC Main10 encoder supports this video size and frame rate")
    }

    fun create(width: Int, height: Int, bitrate: Int, frameRate: Int = 60, includeStaticMetadata: Boolean = true, metadataProfile: AutoHdrCompatibility.MetadataProfile? = null): Hdr10EncoderSession {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        require(bitrate > 0 && frameRate > 0)
        check(Build.VERSION.SDK_INT >= 29) { "HDR10 surface encoding requires Android 10 or later" }
        val codecCandidates = MediaCodecListCompat.findHdr10Encoders(width, height, frameRate)
        if (codecCandidates.isEmpty()) throw IllegalStateException(Hdr10CapabilityProbe.findEncoder().explanation)
        val failures = mutableListOf<Throwable>()
        for (codecInfo in codecCandidates) {
        val profiles = codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).profileLevels.map { it.profile }.toSet()
        val profile = when {
            profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            else -> continue
        }
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PROFILE, profile)
            if (includeStaticMetadata && Build.VERSION.SDK_INT >= 24) {
                val hdrStaticInfo = Hdr10StaticMetadata.create(metadataProfile)
                require(hdrStaticInfo.remaining() == 29) {
                    "CTA-861.3 Type 0 HDR static metadata must be exactly 29 bytes"
                }
                setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo)
            }
        }
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createByCodecName(codecInfo.name)
            // Pass a fresh, rewound CTA-861.3 Type 0 metadata buffer to MediaCodec.
            val configureHdrInfo = format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate()
            if (includeStaticMetadata) {
                val metadata = configureHdrInfo ?: error("HDR10 static metadata was not placed in the configure format")
                metadata.position(0)
                require(metadata.remaining() == 29) { "HDR10 static metadata must be exactly 29 bytes" }
            }
            android.util.Log.i("HDR10_CONFIG", "codec=${codecInfo.name} staticInfoBytes=${configureHdrInfo?.remaining() ?: 0}")

            val activeCodec = codec ?: error("Encoder creation failed")
            activeCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = activeCodec.createInputSurface()
            activeCodec.start()
            android.util.Log.i("HDR10_CONFIG", "codec started; outputFormat static-info is checked on INFO_OUTPUT_FORMAT_CHANGED")
            return Hdr10EncoderSession(activeCodec, format, inputSurface)
        } catch (error: Throwable) {
            failures += error
            try { codec?.release() } catch (_: Exception) { }
        }
        }
        val failure = IllegalStateException("All hardware HEVC Main10 encoders rejected this HDR configuration")
        failures.forEach { failure.addSuppressed(it) }
        throw failure
    }
}

private object MediaCodecListCompat {
    fun findHdr10Encoders(width: Int, height: Int, frameRate: Int): List<MediaCodecInfo> {
        val codecs = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
        return codecs.mapNotNull { info ->
            if (!info.isEncoder || !info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) return@mapNotNull null
            try {
                val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                val profiles = caps.profileLevels.map { it.profile }.toSet()
                val main10 = profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) || profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                val surface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                val sizeAndRate = try {
                    caps.videoCapabilities.areSizeAndRateSupported(width, height, frameRate.toDouble())
                } catch (_: Exception) { false }
                if (!main10 || !surface || !sizeAndRate) null else {
                    // Strict HDR10 policy: reject software encoders entirely.
                    val hardware = Build.VERSION.SDK_INT >= 29 && try { info.isHardwareAccelerated } catch (_: Exception) { false }
                    if (!hardware) null else info to true
                }
            } catch (_: Exception) { null }
        }.sortedByDescending { it.second }.map { it.first }
    }
}

/**
 * Conservative CTA-861.3 Type 0 fallback preset. These values describe the
 * configured target mastering environment; MaxCLL/MaxFALL are preset hints,
 * not measurements of the individual output. Prefer encoder/source-derived
 * metadata whenever the platform supplies verified values.
 *
 * The payload is platform-neutral: MTK and Qualcomm receive the same standards
 * payload. Device-specific compatibility belongs in MediaCodec negotiation,
 * not in changing the meaning of HDR metadata.
 */
internal object Hdr10StaticMetadata {
    private const val PAYLOAD_BYTES = 29
    fun create(profile: AutoHdrCompatibility.MetadataProfile? = null): java.nio.ByteBuffer {
        val selected = profile ?: AutoHdrCompatibility.MetadataProfile(
            "hdr10-1000-400", 1000, 0.005, 1000, 400, "bundled-preset"
        )
        require(selected.masteringMaxNits in 100..10000)
        require(selected.masteringMinNits >= 0.0 && selected.masteringMinNits < selected.masteringMaxNits)
        require(selected.maxCllNits in 1..0xFFFF)
        require(selected.maxFallNits in 1..selected.maxCllNits)
        val maxMastering = (selected.masteringMaxNits.toLong() * 10000L)
        val minMastering = (selected.masteringMinNits * 10000.0).toLong()
        require(maxMastering <= Int.MAX_VALUE && minMastering >= 0L)

        val buffer = java.nio.ByteBuffer.allocate(PAYLOAD_BYTES)
            .order(java.nio.ByteOrder.BIG_ENDIAN)
        buffer.put(0) // CTA-861.3 static metadata descriptor ID 0
        fun xy(x: Double, y: Double) {
            require(x in 0.0..1.0 && y in 0.0..1.0)
            buffer.putShort((x * 50000.0).toInt().toShort())
            buffer.putShort((y * 50000.0).toInt().toShort())
        }
        // Rec.2020 primaries and D65 white point.
        xy(0.708, 0.292)
        xy(0.170, 0.797)
        xy(0.131, 0.046)
        xy(0.3127, 0.3290)
        buffer.putInt(maxMastering.toInt())
        buffer.putInt(minMastering.toInt())
        buffer.putShort(selected.maxCllNits.toShort())
        buffer.putShort(selected.maxFallNits.toShort())
        buffer.flip()
        check(buffer.remaining() == PAYLOAD_BYTES) { "Invalid CTA-861.3 static metadata payload size" }
        return buffer
    }
}