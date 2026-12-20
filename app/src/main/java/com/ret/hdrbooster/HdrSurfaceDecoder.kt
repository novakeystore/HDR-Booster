package com.ret.hdrbooster

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class HdrDecodeResult(
    val decodedFrames: Long,
    val durationUs: Long,
    val sourceWidth: Int,
    val sourceHeight: Int
)

/**
 * Synchronous surface decoder. Decoded frames are rendered by HdrEglSurfaceRenderer.
 * The caller must concurrently drain the HEVC encoder to avoid encoder back-pressure,
 * then mux audio and video. This class intentionally does not claim to create a file.
 */
object HdrSurfaceDecoder {
    fun decode(
        context: Context,
        uri: Uri,
        renderer: HdrEglSurfaceRenderer,
        onProgress: (Float) -> Unit = {}
    ): HdrDecodeResult {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var frames = 0L
        var durationUs = 0L
        var sourceWidth = 0
        var sourceHeight = 0
        try {
            extractor.setDataSource(context, uri, null)
            var videoTrack = -1
            var inputFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(index)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = index
                    inputFormat = candidate
                    break
                }
            }
            check(videoTrack >= 0 && inputFormat != null) { "No video track found" }
            val format = inputFormat
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Video MIME missing")
            sourceWidth = format.getInteger(MediaFormat.KEY_WIDTH)
            sourceHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
            durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            extractor.selectTrack(videoTrack)

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, renderer.decoderSurface, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgressAt = 0L
            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                            ?: error("Decoder input buffer unavailable")
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
                if (outputIndex >= 0) {
                    val render = info.size > 0
                    val ptsNs = info.presentationTimeUs * 1_000L
                    val latch = if (render) CountDownLatch(1) else null
                    if (latch != null) {
                        renderer.decoderSurfaceTexture.setOnFrameAvailableListener({ latch.countDown() }, Handler(Looper.getMainLooper()))
                    }
                    decoder.releaseOutputBuffer(outputIndex, render)
                    if (latch != null) {
                        check(latch.await(2, TimeUnit.SECONDS)) { "Timed out waiting for decoded video frame" }
                        renderer.renderLatestFrame(ptsNs)
                        frames++
                        if (durationUs > 0) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastProgressAt > 100) {
                                onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                                lastProgressAt = now
                            }
                        }
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }
            onProgress(1f)
            return HdrDecodeResult(frames, durationUs, sourceWidth, sourceHeight)
        } finally {
            try { decoder?.stop() } catch (_: Exception) { }
            try { decoder?.release() } catch (_: Exception) { }
            extractor.release()
        }
    }
}
