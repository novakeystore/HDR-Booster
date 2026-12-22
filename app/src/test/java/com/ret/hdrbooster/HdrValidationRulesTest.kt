package com.ret.hdrbooster

import org.junit.Assert.assertEquals
import org.junit.Test

class HdrValidationRulesTest {
    private val strictHdr10 = HdrMetadataEvidence(
        isHevcMain10 = true, colorStandard = "bt2020", colorTransfer = "smpte2084",
        hasMdcv = true, hasClli = true
    )
    private val hlg = HdrMetadataEvidence(
        isHevcMain10 = true, colorStandard = "bt2020", colorTransfer = "arib-std-b67",
        hasMdcv = false, hasClli = false
    )
    private val metadataStrippedMp4 = HdrMetadataEvidence(
        isHevcMain10 = true, colorStandard = "bt2020", colorTransfer = "smpte2084",
        hasMdcv = false, hasClli = false
    )

    @Test fun strictHdr10FixturePasses() {
        val result = HdrValidationRules.evaluate(HdrOutputGate.STRICT_HDR10, strictHdr10)
        assertEquals(HdrValidationStatus.PASS, result.status)
        assertEquals("HDR10 (PQ)", result.badge)
    }

    @Test fun hlgFixturePassesWithoutHdr10StaticMetadata() {
        val result = HdrValidationRules.evaluate(HdrOutputGate.HLG, hlg)
        assertEquals(HdrValidationStatus.PASS, result.status)
        assertEquals("HLG", result.badge)
    }

    @Test fun metadataStrippedMp4PassesLimitedMetadataHdrOnly() {
        val result = HdrValidationRules.evaluate(HdrOutputGate.PQ_LIMITED_METADATA, metadataStrippedMp4)
        assertEquals(HdrValidationStatus.PASS, result.status)
        assertEquals("HDR PQ · Limited Metadata", result.badge)
    }

    @Test fun metadataStrippedMp4AlwaysFailsStrictHdr10AsMetadataError() {
        repeat(100) {
            val result = HdrValidationRules.evaluate(HdrOutputGate.STRICT_HDR10, metadataStrippedMp4)
            assertEquals(HdrValidationStatus.METADATA_ERROR, result.status)
            assertEquals("SDR-Boosted", result.badge)
        }
    }
}
