package com.ret.hdrbooster

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build

/**
 * Inspects declared source colorimetry and HDR static metadata.
 * Android's public MediaExtractor API exposes KEY_HDR_STATIC_INFO when available;
 * it does not expose independent MP4 mdcv/clli box-presence flags on all releases.
 */
data class SourceVideoInfo(
    val mime: String,
    val width: Int,
    val height: Int,
    val frameRate: Int?,
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val colorRange: Int?,
    val hasStaticHdrMetadata: Boolean,
    val sourceType: String,
    val description: String
)

object SourceVideoAnalyzer {
    fun inspect(context: Context, uri: Uri): SourceVideoInfo? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue

                val width = format.intOrNull(MediaFormat.KEY_WIDTH) ?: 0
                val height = format.intOrNull(MediaFormat.KEY_HEIGHT) ?: 0
                val frameRate = format.intOrNull(MediaFormat.KEY_FRAME_RATE)
                val standard = format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)
                val transfer = format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)
                val range = format.intOrNull(MediaFormat.KEY_COLOR_RANGE)
                val staticInfo = Build.VERSION.SDK_INT >= 24 &&
                    format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO) &&
                    try { format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.remaining()?.let { it > 0 } == true }
                    catch (_: Exception) { false }

                val sourceType = when {
                    mime.contains("dolby", ignoreCase = true) ||
                        mime.contains("dvhe", ignoreCase = true) ||
                        mime.contains("dvh1", ignoreCase = true) -> "Dolby Vision"
                    transfer == MediaFormat.COLOR_TRANSFER_ST2084 &&
                        standard == MediaFormat.COLOR_STANDARD_BT2020 -> "HDR10 / PQ (declared)"
                    transfer == MediaFormat.COLOR_TRANSFER_HLG -> "HLG (declared)"
                    transfer == MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ transfer (HDR format not fully identified)"
                    standard == null || transfer == null -> "SDR or unspecified (color metadata missing)"
                    else -> "SDR / other"
                }
                val staticText = if (staticInfo) "present" else "not exposed"
                val standardText = standard?.let(::colorStandardName) ?: "missing"
                val transferText = transfer?.let(::colorTransferName) ?: "missing"
                val rangeText = range?.let(::colorRangeName) ?: "missing"
                val fpsText = frameRate?.let { "$it FPS" } ?: "FPS unknown"
                val description = "$width × $height · $fpsText · $sourceType\n" +
                    "Color primaries: $standardText · Transfer: $transferText · Range: $rangeText\n" +
                    "HDR static metadata (MediaFormat): $staticText"
                return SourceVideoInfo(
                    mime, width, height, frameRate, standard, transfer, range,
                    staticInfo, sourceType, description
                )
            }
            return null
        } finally {
            extractor.release()
        }
    }

    private fun colorStandardName(value: Int): String = when (value) {
        MediaFormat.COLOR_STANDARD_BT709 -> "BT.709"
        MediaFormat.COLOR_STANDARD_BT601_PAL -> "BT.601 PAL"
        MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601 NTSC"
        MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
        else -> "unknown ($value)"
    }

    private fun colorTransferName(value: Int): String = when (value) {
        MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
        MediaFormat.COLOR_TRANSFER_ST2084 -> "SMPTE ST 2084 (PQ)"
        MediaFormat.COLOR_TRANSFER_HLG -> "ARIB STD-B67 (HLG)"
        else -> "unknown ($value)"
    }

    private fun colorRangeName(value: Int): String = when (value) {
        MediaFormat.COLOR_RANGE_FULL -> "full"
        MediaFormat.COLOR_RANGE_LIMITED -> "limited"
        else -> "unknown ($value)"
    }

    private fun MediaFormat.intOrNull(key: String): Int? =
        if (containsKey(key)) try { getInteger(key) } catch (_: Exception) { null } else null
}
