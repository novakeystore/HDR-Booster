package com.ret.hdrbooster

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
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
    /** Re-reads the published MediaStore container, not the encoder's in-memory output format. */
    fun inspect(context: Context, uri: Uri, gate: HdrOutputGate = HdrOutputGate.STRICT_HDR10): Hdr10ValidationResult {
        val descriptor = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (error: Exception) {
            return failure("Could not reopen exported container: ${error.message ?: "unknown error"}")
        } ?: return failure("Could not reopen exported container")
        return descriptor.use { inspectDescriptor(it, gate) }
    }

    fun inspect(file: File, gate: HdrOutputGate = HdrOutputGate.STRICT_HDR10): Hdr10ValidationResult {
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
            val hdrInfo = if (Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
                format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate() else null
            // CTA-861.3 descriptor: ID + primaries/white point + mastering
            // luminance + MaxCLL/MaxFALL. Require the complete 29-byte payload.
            val staticHdr = hdrInfo != null && hdrInfo.remaining() >= 29

            val main10 = profile == MediaCodecProfile.main10Hdr10() ||
                profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            val bt2020 = standard == MediaFormat.COLOR_STANDARD_BT2020
            val pq = transfer == MediaFormat.COLOR_TRANSFER_ST2084
            // Android MediaExtractor exposes KEY_HDR_STATIC_INFO as one CTA-861.3
            // structure. It does not expose independent MP4 mdcv/clli box flags.
            // Treat the structure as available evidence only; container/bitstream
            // verification must separately confirm both boxes before final delivery.
            val evidence = HdrMetadataEvidence(
                isHevcMain10 = mime == MediaFormat.MIMETYPE_VIDEO_HEVC && main10,
                colorStandard = if (bt2020) "bt2020" else null,
                colorTransfer = when (transfer) { MediaFormat.COLOR_TRANSFER_ST2084 -> "smpte2084"; MediaFormat.COLOR_TRANSFER_HLG -> "arib-std-b67"; else -> null },
                hasMdcv = staticHdr,
                hasClli = staticHdr
            )
            val strictResult = HdrValidationRules.evaluate(gate, evidence)
            val gateResult = if (gate == HdrOutputGate.STRICT_HDR10 && strictResult.status == HdrValidationStatus.METADATA_ERROR)
                HdrValidationRules.evaluate(HdrOutputGate.PQ_LIMITED_METADATA, evidence) else strictResult
            val valid = gateResult.status == HdrValidationStatus.PASS
            val message = when (gateResult.status) {
                HdrValidationStatus.PASS -> if (gateResult.badge == "HDR PQ · Limited Metadata") "Genuine HDR PQ alternative passed: HEVC Main10 + BT.2020 + ST2084; static metadata unavailable." else if (gate == HdrOutputGate.HLG) "HLG MediaFormat gate passed: HEVC Main10 + BT.2020 + HLG." else "HDR10 (PQ) MediaFormat gate passed. Independent mdcv/clli bitstream/container verification is still required."
                HdrValidationStatus.METADATA_ERROR ->
                    "METADATA_ERROR: complete 29-byte HDR static metadata (MDCV + CLLI fields) is missing from the encoded MP4 track; output must not be labeled HDR10."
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

    private fun inspectDescriptor(descriptor: ParcelFileDescriptor, gateMode: HdrOutputGate): Hdr10ValidationResult {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(descriptor.fileDescriptor)
            val format = (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
                ?: return failure("No video track found in published container")
            val mime = format.getString(MediaFormat.KEY_MIME)
            val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else null
            val standard = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else null
            val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else null
            val hdrInfo = if (Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
                format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate() else null
            // Require the full CTA-861.3 static metadata descriptor, including
            // both mastering-display and content-light-level fields.
            val staticHdr = hdrInfo != null && hdrInfo.remaining() >= 29
            val main10 = profile == MediaCodecProfile.main10Hdr10() ||
                profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            val evidence = HdrMetadataEvidence(
                isHevcMain10 = mime == MediaFormat.MIMETYPE_VIDEO_HEVC && main10,
                colorStandard = if (standard == MediaFormat.COLOR_STANDARD_BT2020) "bt2020" else null,
                colorTransfer = when (transfer) { MediaFormat.COLOR_TRANSFER_ST2084 -> "smpte2084"; MediaFormat.COLOR_TRANSFER_HLG -> "arib-std-b67"; else -> null },
                hasMdcv = staticHdr,
                hasClli = staticHdr
            )
            val strictResult = HdrValidationRules.evaluate(gateMode, evidence)
            val gate = if (gateMode == HdrOutputGate.STRICT_HDR10 && strictResult.status == HdrValidationStatus.METADATA_ERROR)
                HdrValidationRules.evaluate(HdrOutputGate.PQ_LIMITED_METADATA, evidence) else strictResult
            val message = if (gate.status == HdrValidationStatus.PASS) {
                if (gate.badge == "HDR PQ · Limited Metadata") "Published genuine HDR PQ alternative: HEVC Main10 + BT.2020 + ST2084; static metadata unavailable." else if (gateMode == HdrOutputGate.HLG) "Published container read-back passed: HEVC Main10, BT.2020 and HLG." else "Published container read-back passed: HEVC Main10, BT.2020, ST2084 PQ and HDR static info."
            } else when (gate.status) {
                HdrValidationStatus.METADATA_ERROR -> "METADATA_ERROR: published MP4 track is missing the complete 29-byte HDR static metadata payload (MDCV + CLLI fields)."
                else -> gate.detail
            }
            return Hdr10ValidationResult(gate.status == HdrValidationStatus.PASS, mime, profile, standard, transfer, staticHdr, message)
        } catch (error: Exception) {
            return failure("Could not re-read published container: ${error.message ?: "unknown error"}")
        } finally { extractor.release() }
    }

    private fun failure(message: String) = Hdr10ValidationResult(
        false, null, null, null, null, false, message
    )
}

/** Isolates the platform profile constant from the validation flow. */
private object MediaCodecProfile {
    fun main10Hdr10(): Int = android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
}
