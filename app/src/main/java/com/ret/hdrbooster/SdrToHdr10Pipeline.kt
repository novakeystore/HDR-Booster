package com.ret.hdrbooster

import android.content.Context
import android.net.Uri
import java.io.File

data class Hdr10PipelineResult(
    val outputFile: File,
    val decodedFrames: Long,
    val durationUs: Long,
    val validation: Hdr10ValidationResult
)

/**
 * Orchestrates decoder -> external OES shader -> HEVC Main10 surface encoder
 * and original-audio muxing. This remains guarded by strict runtime capability
 * checks and output metadata validation.
 */
object SdrToHdr10Pipeline {
    fun render(
        context: Context,
        input: Uri,
        output: File,
        width: Int,
        height: Int,
        bitrate: Int,
        peakLuminanceNits: Float,
        exposure: Float,
        targetFrameRate: Int = 30,
        onProgress: (Float) -> Unit = {},
        onStage: (String) -> Unit = {}
    ): Hdr10PipelineResult {
        var stage = "Output preparation"
        fun runStage(name: String, block: () -> Unit) {
            stage = name
            onStage(name)
            try { block() } catch (error: Throwable) {
                throw IllegalStateException("$name failed: ${error.message ?: error.javaClass.simpleName}", error)
            }
        }
        require(output.parentFile?.exists() == true) { "Output directory does not exist" }
        require(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0) {
            "Output dimensions must be positive even numbers"
        }
        require(bitrate >= 1_000_000) { "HDR10 bitrate is too low" }
        require(targetFrameRate in 1..120) { "Unsupported target frame rate" }
        require(peakLuminanceNits in 100f..1000f) { "HDR peak brightness must be between 100 and 1000 nits" }
        require(exposure in -2f..2f) { "HDR exposure is outside the supported range" }
        runStage("Source video color inspection") {
            val source = SourceVideoAnalyzer.inspect(context, input)
                ?: error("Could not inspect the selected source video")
            check(source.width > 0 && source.height > 0) { "Source video dimensions are invalid" }
            check(
                source.colorTransfer != android.media.MediaFormat.COLOR_TRANSFER_ST2084 &&
                source.colorTransfer != android.media.MediaFormat.COLOR_TRANSFER_HLG &&
                !source.sourceType.contains("Dolby Vision", ignoreCase = true)
            ) {
                "This source is already HDR / Dolby Vision. SDR-to-HDR10 conversion was stopped to avoid damaging its colors."
            }
        }
        lateinit var compatibility: AutoHdrCompatibility
        lateinit var deviceReport: AutoHdrCompatibility.CompatibilityReport
        runStage("Device HDR preflight") {
            compatibility = AutoHdrCompatibility(context)
            deviceReport = compatibility.inspectDevice()
            check(deviceReport.hevcMain10HardwareEncoders.isNotEmpty()) {
                "No hardware HEVC Main10 surface encoder was found on this device"
            }
            check(HdrRenderPreflight.inspect().supported) {
                "This device does not expose the required 10-bit BT.2020 PQ EGL path"
            }
        }
        lateinit var shader: String
        runStage("HDR shader loading") { shader = HdrExternalShader.load(context) }
        val outputSize = run {
            var selected: Pair<Int, Int>? = null
            runStage("Selecting supported output resolution") {
                selected = Hdr10EncoderFactory.selectSupportedSize(width, height, targetFrameRate)
            }
            selected!!
        }
        val outputWidth = outputSize.first
        val outputHeight = outputSize.second
        lateinit var encoder: Hdr10EncoderSession
        var configuredWithStaticMetadata = true
        var selectedMetadataProfile: AutoHdrCompatibility.MetadataProfile? = null
        runStage("Automatic HDR metadata and encoder profile selection") {
            val profiles = compatibility.loadProfiles()
            val failures = mutableListOf<Throwable>()
            var selected: Hdr10EncoderSession? = null
            for (candidate in profiles) {
                try {
                    onStage("Trying HDR profile: ${candidate.id}")
                    selected = Hdr10EncoderFactory.create(
                        outputWidth, outputHeight, bitrate, targetFrameRate,
                        includeStaticMetadata = true,
                        metadataProfile = candidate
                    )
                    selectedMetadataProfile = candidate
                    break
                } catch (error: Throwable) {
                    failures += error
                    android.util.Log.w("HDR_COMPAT", "HDR profile rejected: ${candidate.id}", error)
                }
            }
            if (selected == null) {
                configuredWithStaticMetadata = false
                onStage("Trying genuine HDR PQ without static metadata")
                try {
                    selected = Hdr10EncoderFactory.create(
                        outputWidth, outputHeight, bitrate, targetFrameRate,
                        includeStaticMetadata = false
                    )
                } catch (fallbackError: Throwable) {
                    failures.forEach { fallbackError.addSuppressed(it) }
                    throw fallbackError
                }
            }
            encoder = selected
                ?: error("No compatible genuine HDR encoder configuration could be created")
            android.util.Log.i(
                "HDR_COMPAT",
                "selectedProfile=${selectedMetadataProfile?.id ?: "pq-limited-metadata"} codec=${encoder.codec.name}"
            )
        }
        if (!configuredWithStaticMetadata) onStage("Using genuine PQ HDR fallback without static metadata")
        val quirkLookup = DeviceMetadataQuirkStore(context).lookup()
        onStage("Device HDR10 encoder capability confirmed")
        var renderer: HdrEglSurfaceRenderer? = null
        var muxer: HdrEncoderMuxer? = null
        try {
            runStage("HDR EGL renderer setup") {
                renderer = HdrEglSurfaceRenderer(
                    encoder.inputSurface, outputWidth, outputHeight, shader, peakLuminanceNits, exposure
                )
            }
            runStage("Encoder and muxer startup") {
                muxer = HdrEncoderMuxer(context, input, encoder, output.absolutePath, quirkLookup.needsMetadataInject)
                muxer.start()
            }
            stage = "Video decoding and HDR rendering"
            onStage(stage)
            val decoded = try {
                HdrSurfaceDecoder.decode(context, input, renderer!!, onProgress)
            } catch (error: Throwable) {
                throw IllegalStateException("$stage failed: ${error.message ?: error.javaClass.simpleName}", error)
            }
            check(decoded.decodedFrames > 0) { "Decoder produced no video frames" }
            runStage("HEVC encoder drain and audio muxing") { muxer!!.finish() }
            lateinit var validation: Hdr10ValidationResult
            runStage("HDR10 output validation") {
                validation = Hdr10OutputValidator.inspect(output)
                check(validation.valid) { validation.message }
                check(output.length() > 0L) { "HDR10 output file is empty" }
            }
            // Persist only an encoder that produced an output which passed the
            // final file validation. Device fingerprint changes after an OTA.
            try { compatibility.rememberVerifiedEncoder(encoder.codec.name) }
            catch (error: Exception) {
                android.util.Log.w("HDR_COMPAT", "Could not persist verified encoder choice", error)
            }
            onStage(if (validation.hasStaticHdrMetadata) "HDR10 validation passed" else "Genuine HDR PQ fallback passed · limited metadata")
            return Hdr10PipelineResult(output, decoded.decodedFrames, decoded.durationUs, validation)
        } catch (error: Throwable) {
            try { output.delete() } catch (_: Exception) { }
            throw error
        } finally {
            try { renderer?.close() } catch (_: Exception) { }
            try { encoder.close() } catch (_: Exception) { }
        }
    }
}
