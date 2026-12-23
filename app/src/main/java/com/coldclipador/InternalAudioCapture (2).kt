package com.coldclipador

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.AudioPlaybackCaptureConfiguration
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captura o áudio reproduzido pelo próprio aparelho (Android 10/API 29+)
 * e o codifica em AAC para posterior mux com o vídeo.
 */
class InternalAudioCapture(
    private val projection: MediaProjection,
    private val output: File,
    private val ringWindowMs: Long = 0L,
    private val keepFullRecording: Boolean = false
) {
    private class EncodedSample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val ring = java.util.ArrayDeque<EncodedSample>()
    private val ringLock = Any()
    @Volatile private var ringFormat: MediaFormat? = null
    @Volatile private var startNs = 0L
    private val sampleRate = 44100

    fun nowUs(): Long = (System.nanoTime() - startNs) / 1000L
    fun startNanos(): Long = startNs
    fun isHealthy(): Boolean = running.get() && failure == null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var encoder: MediaCodec? = null
    private var worker: Thread? = null
    @Volatile private var failure: Exception? = null

    fun start() {
        check(Build.VERSION.SDK_INT >= 29) { "Áudio interno requer Android 10 ou superior." }
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )
        require(minBuffer > 0) { "Formato de captura de áudio não suportado." }

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()
        val audioRecord = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuffer * 4, sampleRate * 4))
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .build()
        val codec = try {
            check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
                "Não foi possível inicializar a captura de áudio interno."
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        } catch (e: Exception) {
            try { audioRecord.release() } catch (_: Exception) { }
            throw e
        }

        try {
            val codecFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2)
            codecFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            codecFormat.setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            codecFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            codec.configure(codecFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

            recorder = audioRecord
            encoder = codec
            if (ringWindowMs <= 0L || keepFullRecording) output.parentFile?.mkdirs()
            startNs = System.nanoTime()
            running.set(true)
            audioRecord.startRecording()
            check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "O Android não iniciou a captura de áudio interno."
            }
            codec.start()
            worker = Thread({ encodeLoop(audioRecord, codec, sampleRate) }, "ColdClip-InternalAudio").apply {
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            try { audioRecord.release() } catch (_: Exception) { }
            try { codec.release() } catch (_: Exception) { }
            recorder = null
            encoder = null
            throw e
        }
    }

    private fun encodeLoop(audio: AudioRecord, codec: MediaCodec, sampleRate: Int) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        var framesQueued = 0L
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(8192)
        val ringMode = ringWindowMs > 0L
        val writeFullRecording = !ringMode || keepFullRecording
        var muxer: MediaMuxer? = null
        var audioTrack = -1
        var muxerStarted = false
        var inputEnded = false
        try {
            if (writeFullRecording) {
                muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            while (running.get() || !inputEnded) {
                if (running.get()) {
                    val read = audio.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        val inputIndex = codec.dequeueInputBuffer(10000)
                        if (inputIndex >= 0) {
                            val input = codec.getInputBuffer(inputIndex)!!
                            input.clear()
                            val n = minOf(read, input.remaining())
                            input.put(pcm, 0, n)
                            codec.queueInputBuffer(inputIndex, 0, n,
                                framesQueued * 1_000_000L / sampleRate, 0)
                            framesQueued += n / 4
                        }
                        // só preenche com silêncio após um buraco maior que o buffer de captura (~1 s)
                        val silence = ByteArray(8192)
                        var guard = 0
                        while (guard++ < 8 &&
                            nowUs() - framesQueued * 1_000_000L / sampleRate > 1_500_000L) {
                            val idx = codec.dequeueInputBuffer(0)
                            if (idx < 0) break
                            val input = codec.getInputBuffer(idx)!!
                            input.clear()
                            input.put(silence, 0, 8192)
                            codec.queueInputBuffer(idx, 0, 8192,
                                framesQueued * 1_000_000L / sampleRate, 0)
                            framesQueued += 8192 / 4
                        }
                    } else if (read < 0 && !stopped.get()) {
                        failure = IllegalStateException("Leitura do áudio interno falhou (código $read)")
                        running.set(false)
                    }
                } else if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(10000)
                    if (inputIndex >= 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    }
                }

                var outputIndex = codec.dequeueOutputBuffer(info, 10000)
                while (outputIndex >= 0) {
                    val encoded = codec.getOutputBuffer(outputIndex)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && encoded != null) {
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        encoded.get(bytes)
                        if (ringMode) {
                            if (ringFormat == null) ringFormat = codec.outputFormat
                            synchronized(ringLock) {
                                ring.addLast(EncodedSample(bytes, info.presentationTimeUs, info.flags))
                                val maxUs = ringWindowMs * 1000L
                                while (ring.size > 1 &&
                                    ring.peekLast()!!.ptsUs - ring.peekFirst()!!.ptsUs > maxUs) {
                                    ring.removeFirst()
                                }
                            }
                        }
                        if (writeFullRecording) {
                            if (!muxerStarted) {
                                audioTrack = muxer!!.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                            val muxInfo = MediaCodec.BufferInfo()
                            muxInfo.set(0, bytes.size, info.presentationTimeUs, info.flags)
                            muxer!!.writeSampleData(audioTrack, ByteBuffer.wrap(bytes), muxInfo)
                        }
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (eos) break
                    outputIndex = codec.dequeueOutputBuffer(info, 0)
                }
                if (inputEnded && outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            }
        } catch (e: Exception) {
            failure = e
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
        }
    }

    fun exportRecent(target: File, windowUs: Long, endUs: Long) {
        check(ringWindowMs > 0L) { "Exportação só existe no modo buffer." }
        val format = ringFormat
            ?: throw IllegalStateException("O áudio interno ainda não capturou nada.")
        val snapshot = synchronized(ringLock) { ring.toList() }
        val windowStart = endUs - windowUs
        android.util.Log.i("ColdClip", "export: amostras=${snapshot.size} " +
            "primeiro=${snapshot.firstOrNull()?.ptsUs} ultimo=${snapshot.lastOrNull()?.ptsUs} " +
            "janela=$windowStart..$endUs")
        val selected = snapshot.filter { it.ptsUs in windowStart..endUs }
        check(selected.isNotEmpty()) {
            "Sem áudio interno nos últimos segundos (nada tocando ou o app bloqueia a captura)."
        }
        target.parentFile?.mkdirs()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val track = muxer.addTrack(format)
            muxer.start()
            started = true
            val info = MediaCodec.BufferInfo()
            var lastPts = -1L
            for (sample in selected) {
                var pts = sample.ptsUs - windowStart
                if (pts <= lastPts) pts = lastPts + 1
                lastPts = pts
                info.set(0, sample.data.size, pts, sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
            }
        } finally {
            try { if (started) muxer?.stop() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running.set(false)
        try { recorder?.stop() } catch (_: Exception) { }
        try { worker?.join(3000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { encoder?.stop() } catch (_: Exception) { }
        try { encoder?.release() } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        encoder = null
        recorder = null
        worker = null
        failure?.let { throw it }
    }
}

object Mp4AudioMuxer {
    fun merge(video: File, audio: File, audioWindowUs: Long = 0L, audioShiftUs: Long = 0L) {
        check(video.exists() && video.length() > 0L) { "Arquivo de vídeo vazio ou ausente." }
        check(audio.exists() && audio.length() > 0L) { "A captura de áudio interno gerou um arquivo vazio." }
        val temp = File(video.parentFile, video.nameWithoutExtension + "_mux.mp4")
        val videoExtractor = android.media.MediaExtractor()
        val audioExtractor = android.media.MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(video.absolutePath)
            audioExtractor.setDataSource(audio.absolutePath)
            muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val extractors = listOf(videoExtractor, audioExtractor)
            val trackMap = mutableMapOf<Pair<Int, Int>, Int>()
            var videoTracks = 0
            var audioTracks = 0
            for ((extractorIndex, extractor) in extractors.withIndex()) {
                for (track in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(track)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (extractorIndex == 0 && mime.startsWith("video/")) {
                        trackMap[extractorIndex to track] = muxer.addTrack(format)
                        videoTracks++
                    } else if (extractorIndex == 1 && mime.startsWith("audio/")) {
                        trackMap[extractorIndex to track] = muxer.addTrack(format)
                        audioTracks++
                    }
                }
            }
            check(videoTracks > 0) { "O vídeo não contém uma faixa de vídeo." }
            check(audioTracks > 0) { "O arquivo capturado não contém uma faixa de áudio AAC." }
            var audioOffsetUs = audioShiftUs
            if (audioWindowUs > 0L) {
                val videoDurationUs = (0 until videoExtractor.trackCount)
                    .map { videoExtractor.getTrackFormat(it) }
                    .filter { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true &&
                              it.containsKey(MediaFormat.KEY_DURATION) }
                    .maxOfOrNull { it.getLong(MediaFormat.KEY_DURATION) } ?: 0L
                audioOffsetUs = videoDurationUs - audioWindowUs
            }
            fun timeOf(i: Int) =
                extractors[i].sampleTime + if (i == 1) audioOffsetUs else 0L

            muxer.start()

            // MediaMuxer recebe amostras intercaladas pela ordem dos timestamps.
            // Escrever todo o vídeo e depois todo o áudio pode invalidar o MP4.
            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            for ((extractorIndex, extractor) in extractors.withIndex()) {
                for (track in 0 until extractor.trackCount) {
                    if (trackMap.containsKey(extractorIndex to track)) extractor.selectTrack(track)
                }
            }
            while (true) {
                val idx = extractors.indices
                    .filter { extractors[it].sampleTrackIndex >= 0 }
                    .minByOrNull { timeOf(it) } ?: break
                val extractor = extractors[idx]
                val t = timeOf(idx)
                if (t < 0L) {
                    extractor.advance()
                    continue
                }
                val inputTrack = extractor.sampleTrackIndex
                val outputTrack = trackMap[idx to inputTrack]
                    ?: throw IllegalStateException("Faixa sem destino durante a montagem.")
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.set(0, size, t, extractor.sampleFlags)
                muxer.writeSampleData(outputTrack, buffer, info)
                extractor.advance()
            }
            muxer.stop()
            muxer.release()
            muxer = null
            if (!temp.renameTo(video)) {
                video.delete()
                check(temp.renameTo(video)) { "Não foi possível finalizar o vídeo com áudio." }
            }
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            videoExtractor.release()
            audioExtractor.release()
            audio.delete()
            if (temp.exists()) temp.delete()
        }
    }
}
