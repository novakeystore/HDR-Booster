package com.ret.hdrbooster

enum class HdrOutputGate { STRICT_HDR10, PQ_LIMITED_METADATA, HLG, SDR_BOOSTED }
enum class HdrValidationStatus { PASS, METADATA_ERROR, COLOR_ERROR, PROFILE_ERROR }

data class HdrMetadataEvidence(
    val isHevcMain10: Boolean,
    val colorStandard: String?,
    val colorTransfer: String?,
    val hasMdcv: Boolean,
    val hasClli: Boolean
)

data class HdrGateResult(
    val status: HdrValidationStatus,
    val badge: String,
    val detail: String
)

/** Pure rules so real extractor evidence and fixture evidence use identical gates. */
object HdrValidationRules {
    fun evaluate(gate: HdrOutputGate, evidence: HdrMetadataEvidence): HdrGateResult {
        val bt2020 = evidence.colorStandard.equals("bt2020", ignoreCase = true)
        return when (gate) {
            HdrOutputGate.STRICT_HDR10 -> when {
                !evidence.isHevcMain10 -> HdrGateResult(HdrValidationStatus.PROFILE_ERROR, "SDR-Boosted", "HEVC Main10 profile missing")
                !bt2020 || !evidence.colorTransfer.equals("smpte2084", ignoreCase = true) ->
                    HdrGateResult(HdrValidationStatus.COLOR_ERROR, "SDR-Boosted", "HDR10 requires bt2020 + smpte2084")
                !evidence.hasMdcv || !evidence.hasClli ->
                    HdrGateResult(HdrValidationStatus.METADATA_ERROR, "SDR-Boosted", "HDR10 requires both mdcv and clli metadata")
                else -> HdrGateResult(HdrValidationStatus.PASS, "HDR10 (PQ)", "Strict HDR10 metadata checks passed")
            }
            HdrOutputGate.PQ_LIMITED_METADATA -> when {
                !evidence.isHevcMain10 -> HdrGateResult(HdrValidationStatus.PROFILE_ERROR, "HDR-ERROR", "HEVC Main10 profile missing")
                !bt2020 || !evidence.colorTransfer.equals("smpte2084", ignoreCase = true) ->
                    HdrGateResult(HdrValidationStatus.COLOR_ERROR, "HDR-ERROR", "PQ HDR requires bt2020 + smpte2084")
                else -> HdrGateResult(HdrValidationStatus.PASS, "HDR PQ · Limited Metadata", "Genuine HEVC Main10 + BT.2020 + ST2084 PQ passed; static HDR metadata is unavailable")
            }
            HdrOutputGate.HLG -> if (evidence.isHevcMain10 && bt2020 &&
                evidence.colorTransfer.equals("arib-std-b67", ignoreCase = true)
            ) HdrGateResult(HdrValidationStatus.PASS, "HLG", "HLG color signaling checks passed")
            else HdrGateResult(HdrValidationStatus.COLOR_ERROR, "SDR-Boosted", "HLG requires HEVC Main10 + bt2020 + arib-std-b67")
            HdrOutputGate.SDR_BOOSTED ->
                HdrGateResult(HdrValidationStatus.PASS, "SDR-Boosted", "SDR enhancement only; not HDR")
        }
    }
}
