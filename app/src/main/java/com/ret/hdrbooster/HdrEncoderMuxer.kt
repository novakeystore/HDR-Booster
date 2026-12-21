package com.ret.hdrbooster

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.nio.ByteBuffer

/**
 * Copies every source audio track without decoding or re-encoding it, preserving
 * its original encoded samples, codec, channel layout, sample rate and timestamps.
 * The HEVC video track is written from the HDR10 surface encoder.
 */
class HdrEncoderMuxer(
    private val context: Context,
    private val sourceUri: Uri,
    private val session: Hdr10EncoderSession,
    private val outputPath: String,
    private val needsMetadataInject: Boolean = false
) {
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
        var videoTrack = -1
        val audioTrackMap = linkedMapOf<Int, Int>()
        try {
            android.util.Log.i("HDR_DEVICE_QUIRK", "muxer_fallback_requested=$needsMetadataInject")
            extractor.setDataSource(context, sourceUri, null)
            val audioSourceTracks = mutableListOf<Int>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    extractor.selectTrack(index)
                    audioSourceTracks += index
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
                        // Cached quirk selects the metadata restoration path; first-run exports also
                        // restore configured metadata when the encoder omits it.
                        if (needsMetadataInject) {
                            android.util.Log.i("HDR_DEVICE_QUIRK", "cache_hit=true path=metadata_restore_before_mux")
                        } else {
                            android.util.Log.i("HDR_DEVICE_QUIRK", "cache_hit=false path=normal_mux_with_metadata_restore_check")
                        }
                        // Some encoders omit HDR keys from the output format even when
                        // they were supplied during configure(). Restore the requested
                        // HDR10 signalling before the MP4 track is created.
                        val encodedFormat = session.codec.outputFormat
                        val rawOutputHasHdrStaticInfo = android.os.Build.VERSION.SDK_INT >= 24 &&
                            encodedFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                        android.util.Log.i(
                            "HDR10_CONFIG",
                            "encoder_output_format_has_hdr_static_info=$rawOutputHasHdrStaticInfo codec=${session.codec.name}"
                        )
                        if (!encodedFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                            encodedFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                        }
                        if (!encodedFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            encodedFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                        }
                        if (!encodedFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                            encodedFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        }
                        if (!encodedFormat.containsKey(MediaFormat.KEY_PROFILE)) {
                            encodedFormat.setInteger(
                                MediaFormat.KEY_PROFILE,
                                session.format.getInteger(MediaFormat.KEY_PROFILE)
                            )
                        }
                        if (android.os.Build.VERSION.SDK_INT >= 24) {
                            val currentInfo = if (encodedFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
                                encodedFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate()
                            else null
                            val currentBytes = currentInfo?.remaining() ?: 0
                            if (currentBytes < 29) {
                                val requestedInfo = session.format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)
                                    ?: error("HDR10 static metadata was not configured on the encoder")
                                val metadataCopy = requestedInfo.duplicate()
                                metadataCopy.position(0)
                                check(metadataCopy.remaining() == 29) {
                                    "CTA-861.3 Type 0 HDR static info must be exactly 29 bytes"
                                }
                                encodedFormat.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, metadataCopy)
                                android.util.Log.i("HDR10_MUXER", "restored hdr-static-info bytes=29 before addTrack")
                            }
                        }
                        // Verify the final encoder output MediaFormat before adding the MP4 track.
                        // CTA-861.3 HDR static metadata contains mastering display and MaxCLL/MaxFALL data.
                        check(encodedFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT2020) {
                            "Encoder output is missing BT.2020 color standard"
                        }
                        check(encodedFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_ST2084) {
                            "Encoder output is missing ST2084 PQ transfer"
                        }
                        check(encodedFormat.getInteger(MediaFormat.KEY_PROFILE) == session.format.getInteger(MediaFormat.KEY_PROFILE)) {
                            "Encoder output profile does not match configured HEVC Main10 profile"
                        }
                        val outputHdrInfo = encodedFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)
                            ?: error("Encoder output MediaFormat is missing HDR10 static metadata")
                        check(outputHdrInfo.remaining() >= 29) {
                            "Encoder output HDR10 static metadata is incomplete"
                        }
                        check(encodedFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                            "Refusing addTrack: hdr-static-info is missing"
                        }
                        videoTrack = localMuxer.addTrack(encodedFormat)
                        android.util.Log.i("HDR10_MUXER", "addTrack received hdr-static-info")
                        for (sourceTrack in audioSourceTracks) {
                            audioTrackMap[sourceTrack] = localMuxer.addTrack(extractor.getTrackFormat(sourceTrack))
                        }
                        localMuxer.start()
                    }
                    index >= 0 -> {
                        val output = session.codec.getOutputBuffer(index)
                        if (info.size > 0 && output != null) {
                            check(localMuxer != null && videoTrack >= 0) { "Muxer not started before encoded samples" }
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            localMuxer.writeSampleData(videoTrack, output, info)
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        session.codec.releaseOutputBuffer(index, false)
                    }
                }
            }

            // Audio is stream-copied byte-for-byte from the original container.
            // No AAC/Opus re-encode is performed, so source audio quality is retained.
            if (audioTrackMap.isNotEmpty()) {
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                while (true) {
                    val sourceTrack = extractor.sampleTrackIndex
                    if (sourceTrack < 0) break
                    val destinationTrack = audioTrackMap[sourceTrack]
                    if (destinationTrack != null) {
                        val sampleSize = extractor.sampleSize
                        check(sampleSize in 1..Int.MAX_VALUE.toLong()) { "Invalid audio sample size: $sampleSize" }
                        val buffer = ByteBuffer.allocate(sampleSize.toInt())
                        val read = extractor.readSampleData(buffer, 0)
                        check(read == sampleSize.toInt()) { "Could not read complete original audio sample" }
                        val audioInfo = MediaCodec.BufferInfo().apply {
                            set(0, read, extractor.sampleTime, extractor.sampleFlags)
                        }
                        localMuxer?.writeSampleData(destinationTrack, buffer, audioInfo)
                    }
                    extractor.advance()
                }
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            try { extractor.release() } catch (_: Exception) { }
            try { localMuxer?.stop() } catch (_: Exception) { }
            try { localMuxer?.release() } catch (_: Exception) { }
        }

        // Verify the finalized MP4 through MediaExtractor, not just the in-memory format.
        if (failure == null) {
            val verify = MediaExtractor()
            try {
                verify.setDataSource(outputPath)
                var videoVerified = false
                for (track in 0 until verify.trackCount) {
                    val trackFormat = verify.getTrackFormat(track)
                    if (trackFormat.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                        val info = if (android.os.Build.VERSION.SDK_INT >= 24 &&
                            trackFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                        ) trackFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate() else null
                        val bytes = info?.remaining() ?: 0
                        android.util.Log.i("HDR10_MUXER", "final_mp4_hdr_static_info_bytes=$bytes")
                        check(bytes >= 29) { "Final MP4 does not expose complete hdr-static-info" }
                        videoVerified = true
                        break
                    }
                }
                check(videoVerified) { "Final MP4 video track was not found" }
                finished = true
            } catch (verifyError: Throwable) {
                failure = verifyError
            } finally {
                try { verify.release() } catch (_: Exception) { }
            }
        }
    }
}
