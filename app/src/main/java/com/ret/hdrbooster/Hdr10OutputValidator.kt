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
            // Android MediaExtractor exposes KEY_HDR_STATIC_INFO as one CTA-861.3
            // structure. It does not expose independent MP4 mdcv/clli box flags.
            // Treat the structure as available evidence only; container/bitstream
            // verification must separately confirm both boxes before final delivery.
            val gateResult = HdrValidationRules.evaluate(
                HdrOutputGate.STRICT_HDR10,
                HdrMetadataEvidence(
                    isHevcMain10 = mime == MediaFormat.MIMETYPE_VIDEO_HEVC && main10,
                    colorStandard = if (bt2020) "bt2020" else null,
                    colorTransfer = if (pq) "smpte2084" else null,
                    hasMdcv = staticHdr,
                    hasClli = staticHdr
                )
            )
            val valid = gateResult.status == HdrValidationStatus.PASS
            val message = when (gateResult.status) {
                HdrValidationStatus.PASS ->
                    "HDR10 (PQ) MediaFormat gate passed. Independent mdcv/clli bitstream/container verification is still required."
                HdrValidationStatus.METADATA_ERROR ->
                    "METADATA_ERROR: Strict HDR10 requires static HDR metadata (mdcv + clli); output must not be labeled HDR10."
                HdrValidationStatus.COLOR_ERROR -> gateResult.detail
                HdrValidationStatus.PROFILE_ERROR -> gateResult.detail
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
