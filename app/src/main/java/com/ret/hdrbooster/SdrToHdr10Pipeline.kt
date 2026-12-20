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
        onProgress: (Float) -> Unit = {}
    ): Hdr10PipelineResult {
        require(output.parentFile?.exists() == true) { "Output directory does not exist" }
        check(HdrRenderPreflight.inspect().supported) {
            "This device does not expose the required 10-bit BT.2020 PQ EGL path"
        }

        val shader = HdrShaderSource.loadSdrToHdr10(context)
        val encoder = Hdr10EncoderFactory.create(width, height, bitrate, 60)
        var renderer: HdrEglSurfaceRenderer? = null
        var muxer: HdrEncoderMuxer? = null
        try {
            renderer = HdrEglSurfaceRenderer(
                encoder.inputSurface,
                width,
                height,
                shader,
                peakLuminanceNits,
                exposure
            )
            muxer = HdrEncoderMuxer(context, input, encoder, output.absolutePath)
            muxer.start()
            val decoded = HdrSurfaceDecoder.decode(context, input, renderer, onProgress)
            muxer.finish()
            val validation = Hdr10OutputValidator.inspect(output)
            check(validation.valid) { validation.message }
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
