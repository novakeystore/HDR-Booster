package com.ret.hdrbooster

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import java.io.File

/**
 * Checks the metadata of a rendered file before the app can label it HDR10.
 * Metadata validation is necessary but does not prove that the pixel values
 * were genuinely transformed; the renderer must also be a real 10-bit PQ path.
 */
data class Hdr10ValidationResult(
    val valid: Boolean,
    val videoMime: String?,
    val profile: Int?,
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val hasStaticHdrMetadata: Boolean,
    val message: String
)

object Hdr10OutputValidator {
    fun inspect(file: File): Hdr10ValidationResult {
        if (!file.exists() || file.length() <= 0L) {
            return failure("Output file is missing or empty")
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var video: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    video = format
                    break
                }
            }
            val format = video ?: return failure("No video track found")
            val mime = format.getString(MediaFormat.KEY_MIME)
            val profile = if (format.containsKey(MediaFormat.KEY_PROFILE))
                format.getInteger(MediaFormat.KEY_PROFILE) else null
            val standard = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD))
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else null
            val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else null
            val staticHdr = Build.VERSION.SDK_INT >= 24 &&
                format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)

            val main10 = profile == MediaCodecProfile.main10Hdr10() ||
                profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            val bt2020 = standard == MediaFormat.COLOR_STANDARD_BT2020
            val pq = transfer == MediaFormat.COLOR_TRANSFER_ST2084
            val valid = mime == MediaFormat.MIMETYPE_VIDEO_HEVC && main10 && bt2020 && pq
            val message = if (valid && staticHdr) {
                "HDR10 signaling checks passed. Pixel-path validation is still required."
            } else if (valid) {
                "HDR10-compatible HEVC Main10 BT.2020 PQ output created. Static mastering metadata was not exposed by the MP4 reader; playback compatibility may vary."
            } else {
                val profileText = profile?.toString() ?: "missing"
                val standardText = standard?.toString() ?: "missing"
                val transferText = transfer?.toString() ?: "missing"
                val failed = buildList {
                    if (mime != MediaFormat.MIMETYPE_VIDEO_HEVC) add("codec is ${mime ?: "missing"}, expected HEVC")
                    if (!main10) add("Main10 profile missing/unsupported (profile=$profileText)")
                    if (!bt2020) add("BT.2020 missing (colorStandard=$standardText)")
                    if (!pq) add("ST2084 PQ missing (colorTransfer=$transferText)")
                    // Android MediaExtractor may omit the static-info key even when the encoder/muxer wrote HDR signalling.\n                    // Keep this as a warning rather than rejecting an otherwise valid Main10 BT.2020 PQ stream.
                }.joinToString("; ")
                "HDR10 output validation failed: $failed"
            }
            return Hdr10ValidationResult(valid, mime, profile, standard, transfer, staticHdr, message)
        } catch (error: Exception) {
            return failure("Could not inspect output: ${error.message ?: "unknown error"}")
        } finally {
            extractor.release()
        }
    }

    private fun failure(message: String) = Hdr10ValidationResult(
        false, null, null, null, null, false, message
    )
}

/** Isolates the platform profile constant from the validation flow. */
private object MediaCodecProfile {
    fun main10Hdr10(): Int = android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
}
