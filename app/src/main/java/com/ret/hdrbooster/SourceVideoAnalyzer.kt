package com.ret.hdrbooster

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/**
 * Reads the source video's declared stream properties before conversion.
 * This is input inspection only; it does not alter pixels or create HDR output.
 */
data class SourceVideoInfo(
    val mime: String,
    val width: Int,
    val height: Int,
    val frameRate: Int?,
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val colorRange: Int?,
    val isHdr10: Boolean,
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
                val hdr10 = standard == MediaFormat.COLOR_STANDARD_BT2020 &&
                    transfer == MediaFormat.COLOR_TRANSFER_ST2084
                val profile = when {
                    hdr10 -> "HDR10 / BT.2020 PQ (declared)"
                    transfer == MediaFormat.COLOR_TRANSFER_HLG -> "HLG (declared)"
                    else -> "SDR or unspecified color metadata"
                }
                return SourceVideoInfo(
                    mime, width, height, frameRate, standard, transfer, range, hdr10,
                    "$width × $height · ${frameRate?.let { "$it FPS" } ?: "FPS unknown"} · $profile"
                )
            }
            return null
        } finally {
            extractor.release()
        }
    }

    private fun MediaFormat.intOrNull(key: String): Int? =
        if (containsKey(key)) getInteger(key) else null
}
