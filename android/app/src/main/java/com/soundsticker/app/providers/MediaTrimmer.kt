package com.soundsticker.app.providers

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Ultra-fast lossless MP4 trimmer using Android's built-in MediaExtractor + MediaMuxer.
 * Copies video + audio packets in the requested [startSec, endSec] range without re-encoding (~0.2s).
 */
object MediaTrimmer {

    fun trimMp4(inputFile: File, outputFile: File, startSec: Double, endSec: Double): File {
        require(inputFile.exists() && inputFile.length() > 0) { "Source video file not found" }
        val startUs = maxOf(0L, (startSec * 1_000_000.0).toLong())
        val endUs = maxOf(startUs + 300_000L, (endSec * 1_000_000.0).toLong())

        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // Preserve video rotation metadata if present
            try {
                val mmr = MediaMetadataRetriever()
                mmr.setDataSource(inputFile.absolutePath)
                val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
                mmr.release()
                if (rot != null && rot in setOf(0, 90, 180, 270)) {
                    muxer.setOrientationHint(rot)
                }
            } catch (_: Exception) { /* ignore */ }

            val trackMap = mutableMapOf<Int, Int>()
            var maxBufferSize = 256 * 1024
            var hasVideo = false

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val dstIdx = muxer.addTrack(fmt)
                    trackMap[i] = dstIdx
                    if (mime.startsWith("video/")) hasVideo = true
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxBufferSize = maxOf(maxBufferSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }

            if (trackMap.isEmpty()) {
                throw IllegalStateException("No compatible MP4 video/audio tracks found")
            }

            val buffer = ByteBuffer.allocate(maxBufferSize)
            val info = MediaCodec.BufferInfo()

            // Seek to sync frame at or just before startUs so the video starts cleanly
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var basePtsUs = -1L
            var started = false
            val lastPtsByTrack = mutableMapOf<Int, Long>()

            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break

                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs > endUs) {
                    if (!hasVideo || (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0 || sampleTimeUs > endUs + 500_000L) {
                        break
                    }
                }

                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = trackMap[srcTrack]
                if (dstTrack != null) {
                    if (!started) {
                        muxer.start()
                        started = true
                    }
                    if (basePtsUs < 0L) basePtsUs = sampleTimeUs
                    val rawPts = maxOf(0L, sampleTimeUs - basePtsUs)
                    val prevPts = lastPtsByTrack[dstTrack]
                    val safePts = if (prevPts != null && rawPts <= prevPts) prevPts + 1L else rawPts
                    lastPtsByTrack[dstTrack] = safePts
                    info.presentationTimeUs = safePts
                    info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    muxer.writeSampleData(dstTrack, buffer, info)
                }
                extractor.advance()
            }

            if (!started) {
                throw IllegalStateException("Could not extract any frames from this video range")
            }

            muxer.stop()
            return outputFile
        } catch (e: Exception) {
            outputFile.delete()
            throw e
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}
