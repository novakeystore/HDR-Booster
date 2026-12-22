package com.ret.hdrbooster

import android.content.Context
import android.net.Uri
import androidx.media3.transformer.Effects
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Simple device-compatible SDR video effect export using AndroidX Media3 Transformer.
 * This applies a visible HDR-style grade and encodes a normal MP4; it does not
 * falsely label SDR pixels as genuine HDR10.
 */
@UnstableApi
object HdrEffectExportPipeline {
    fun render(
        context: Context,
        input: Uri,
        output: File,
        bitrate: Int,
        peakLuminanceNits: Float,
        onProgress: (Float) -> Unit = {},
        onStage: (String) -> Unit = {}
    ) {
        require(peakLuminanceNits in 100f..1000f)
        require(bitrate >= 1_000_000)
        output.parentFile?.mkdirs()
        if (output.exists()) output.delete()

        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    completed.countDown()
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    failure.set(exportException)
                    completed.countDown()
                }
            })
            .build()

        // Smooth highlight lift with restrained contrast; strength follows peak slider.
        val strength = ((peakLuminanceNits - 100f) / 900f).coerceIn(0f, 1f)
        val effects = Effects(
            emptyList(),
            listOf(
                Brightness(0.04f + 0.10f * strength),
                Contrast(0.12f + 0.20f * strength)
            )
        )
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(input))
            .setEffects(effects)
            .build()

        onStage("Applying HDR-style video effect")
        transformer.start(edited, output.absolutePath)
        val progress = ProgressHolder()
        while (!completed.await(250, TimeUnit.MILLISECONDS)) {
            if (transformer.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) {
                onProgress((progress.progress / 100f).coerceIn(0f, 0.99f))
            }
        }
        failure.get()?.let { throw IllegalStateException("Video export failed: ${it.message}", it) }
        check(output.exists() && output.length() > 0L) { "Export produced an empty video" }
        onProgress(1f)
        onStage("Export completed")
    }
}
