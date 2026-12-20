package com.ret.hdrbooster

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.nio.ByteBuffer

/**
 * Drains the surface HEVC encoder and muxes the original audio track.
 * Run on a worker thread while the decoder/GPU renderer feeds encoder frames.
 * Call finish() only after EGL rendering has ended and the encoder EOS is signaled.
 */
class HdrEncoderMuxer(
    private val context: Context,
    private val sourceUri: Uri,
    private val session: Hdr10EncoderSession,
    private val outputPath: String
) {
    @Volatile private var muxer: MediaMuxer? = null
    @Volatile private var videoTrack = -1
    @Volatile private var audioTrack = -1
    @Volatile private var muxerStarted = false
    @Volatile private var failure: Throwable? = null
    @Volatile private var finished = false
    private var worker: Thread? = null

    fun start() {
        check(worker == null) { "Encoder drain already started" }
        worker = Thread({ drainLoop() }, "HDR10-EncoderDrain").also { it.start() }
    }

    fun finish() {
        check(worker != null) { "Encoder drain has not been started" }
        session.codec.signalEndOfInputStream()
        worker?.join()
        failure?.let { throw IllegalStateException("HDR encoder/muxer failed", it) }
        check(finished) { "Encoder drain did not finish" }
    }

    private fun drainLoop() {
        val extractor = MediaExtractor()
        var localMuxer: MediaMuxer? = null
        try {
            extractor.setDataSource(context, sourceUri, null)
            var audioFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    extractor.selectTrack(index)
                    audioFormat = format
                    break
                }
            }

            val info = MediaCodec.BufferInfo()
            var outputEos = false
            while (!outputEos) {
                val index = session.codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(localMuxer == null) { "Encoder output format changed more than once" }
                        localMuxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        videoTrack = localMuxer.addTrack(session.codec.outputFormat)
                        if (audioFormat != null) audioTrack = localMuxer.addTrack(audioFormat)
                        localMuxer.start()
                        muxerStarted = true
                        muxer = localMuxer
                    }
                    index >= 0 -> {
                        val output = session.codec.getOutputBuffer(index)
                        if (info.size > 0 && output != null) {
                            check(muxerStarted && localMuxer != null) { "Muxer not started before encoded samples" }
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            localMuxer.writeSampleData(videoTrack, output, info)
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        session.codec.releaseOutputBuffer(index, false)
                    }
                }
            }

            if (audioTrack >= 0 && localMuxer != null) {
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val audioIndex = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
                }
                if (audioIndex != null) {
                    // Keep only the selected audio track active for the copy pass.
                    for (i in 0 until extractor.trackCount) if (i != audioIndex) {
                        try { extractor.unselectTrack(i) } catch (_: Exception) { }
                    }
                    val buffer = ByteBuffer.allocate(1024 * 1024)
                    val audioInfo = MediaCodec.BufferInfo()
                    while (true) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        audioInfo.set(0, size, extractor.sampleTime, extractor.sampleFlags)
                        localMuxer.writeSampleData(audioTrack, buffer, audioInfo)
                        extractor.advance()
                    }
                }
            }
            finished = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            try { extractor.release() } catch (_: Exception) { }
            try { localMuxer?.stop() } catch (_: Exception) { }
            try { localMuxer?.release() } catch (_: Exception) { }
            muxer = null
        }
    }
}
