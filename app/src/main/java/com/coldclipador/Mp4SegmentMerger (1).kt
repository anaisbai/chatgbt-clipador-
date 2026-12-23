package com.coldclipador

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Remuxa segmentos MP4 gravados em sequência para uma única linha do tempo.
 * Não decodifica/re-encoda: preserva os pacotes H.264/AAC originais.
 */
object Mp4SegmentMerger {
    private fun hasVideo(file: File): Boolean {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            (0 until ex.trackCount).any {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) {
            false
        } finally {
            try { ex.release() } catch (_: Exception) { }
        }
    }

    fun merge(segments: List<File>, destination: File) {
        // Ignora segmentos vazios ou quebrados (sem faixa de vídeo).
        val inputs = segments.filter { it.exists() && it.length() > 0L && hasVideo(it) }
        require(inputs.isNotEmpty()) { "Ainda não há vídeo válido no buffer. Espere alguns segundos e tente de novo." }
        destination.parentFile?.mkdirs()

        val first = MediaExtractor()
        var muxer: MediaMuxer? = null
        val extractors = mutableListOf<MediaExtractor>()
        try {
            first.setDataSource(inputs.first().absolutePath)
            val trackFormats = mutableListOf<MediaFormat>()
            val trackMimes = mutableListOf<String>()
            for (i in 0 until first.trackCount) {
                val format = first.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    trackFormats.add(format)
                    trackMimes.add(mime)
                }
            }
            require(trackFormats.any { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }) {
                "Os segmentos não contêm vídeo."
            }

            muxer = MediaMuxer(destination.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outputTracks = trackFormats.map { muxer.addTrack(it) }
            muxer.start()
            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var timelineOffsetUs = 0L

            for (file in inputs) {
                val extractor = MediaExtractor()
                extractors.add(extractor)
                extractor.setDataSource(file.absolutePath)
                var declaredSegmentDurationUs = 0L
                for (trackIndex in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(trackIndex)
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        declaredSegmentDurationUs = maxOf(
                            declaredSegmentDurationUs,
                            runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                        )
                    }
                }
                val inputByMime = mutableMapOf<String, Int>()
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime in trackMimes && !inputByMime.containsKey(mime)) inputByMime[mime] = i
                }

                var segmentDurationUs = 0L
                for (mimeIndex in trackMimes.indices) {
                    val inputTrack = inputByMime[trackMimes[mimeIndex]] ?: continue
                    extractor.selectTrack(inputTrack)
                    extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    while (true) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val pts = extractor.sampleTime
                        if (pts >= 0L) {
                            segmentDurationUs = maxOf(segmentDurationUs, pts)
                            info.set(0, size, pts + timelineOffsetUs, extractor.sampleFlags)
                            muxer.writeSampleData(outputTracks[mimeIndex], buffer, info)
                        }
                        if (!extractor.advance()) break
                    }
                    extractor.unselectTrack(inputTrack)
                }
                timelineOffsetUs += maxOf(segmentDurationUs + 16_667L, declaredSegmentDurationUs)
            }

            muxer.stop()
            muxer.release()
            muxer = null
        } catch (error: Exception) {
            destination.delete()
            throw error
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            extractors.forEach { try { it.release() } catch (_: Exception) { } }
            first.release()
        }
        check(destination.exists() && destination.length() > 0L) {
            "A junção dos segmentos não gerou um MP4 válido."
        }
    }
}
