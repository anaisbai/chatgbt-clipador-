package com.coldclipador

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gravador próprio: a tela passa por uma textura OpenGL e é redesenhada em ritmo
 * fixo (ex.: 60 FPS) direto no codificador H.264, no tamanho e bitrate pedidos.
 */
class ScreenRecorder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val withMic: Boolean,
    private val maxFileBytes: Long,
    firstFile: File
) {
    private class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    /** Chamado quando começa um novo pedaço; nextFile fornece o arquivo. */
    var nextFile: (() -> File)? = null
    var onSegmentStarted: ((File) -> Unit)? = null

    lateinit var surface: Surface
        private set

    private lateinit var videoCodec: MediaCodec
    private lateinit var encoderSurface: Surface
    private var audioCodec: MediaCodec? = null
    private var mic: AudioRecord? = null

    private val ready = CountDownLatch(1)
    private val go = CountDownLatch(1)
    private val running = AtomicBoolean(false)
    private val newFrames = AtomicInteger(0)
    @Volatile private var initError: Exception? = null
    @Volatile private var stopped = false
    @Volatile private var released = false
    @Volatile private var paused = false
    @Volatile private var rotationRequested = false
    @Volatile private var startNs = 0L
    @Volatile private var pausedNs = 0L
    private var pauseStartNs = 0L

    private var glThread: Thread? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    // Tudo abaixo é protegido por "lock".
    private val lock = Any()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var file: File = firstFile
    private var videoTrack = -1
    private var audioTrack = -1
    private var fileStartUs = -1L
    private var fileBytes = 0L
    private var lastVideoUs = -1L
    private var lastAudioOutUs = -1L
    private val pendingVideo = ArrayList<Sample>()
    private val pendingAudio = java.util.ArrayDeque<Sample>()

    private fun clockUs(): Long = (System.nanoTime() - startNs - pausedNs) / 1000L

    /** Solicita fechar o segmento atual no próximo keyframe, sem parar o encoder. */
    fun requestSegmentRotation() {
        rotationRequested = true
    }

    fun prepare() {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            format.setInteger("max-bframes", 0)
            // Tenta todos os encoders H.264 que declaram suportar o tamanho/FPS.
            // Alguns aparelhos anunciam suporte mas falham no configure(); nesse caso
            // seguimos para o próximo encoder em vez de encerrar a gravação imediatamente.
            val candidates = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
                .codecInfos.filter { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
                        try {
                            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                                .videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble())
                        } catch (_: Exception) { false }
                }
            var configured = false
            var lastEncoderError: Exception? = null
            for (candidateInfo in candidates) {
                var candidate: MediaCodec? = null
                try {
                    candidate = MediaCodec.createByCodecName(candidateInfo.name)
                    val caps = candidateInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).encoderCapabilities
                    if (caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    }
                    candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val input = candidate.createInputSurface()
                    candidate.start()
                    videoCodec = candidate
                    encoderSurface = input
                    configured = true
                    android.util.Log.i("ColdClip", "Encoder H.264 selecionado: ${candidateInfo.name}")
                    break
                } catch (e: Exception) {
                    lastEncoderError = e
                    try { candidate?.stop() } catch (_: Exception) { }
                    try { candidate?.release() } catch (_: Exception) { }
                    android.util.Log.w("ColdClip", "Encoder ${candidateInfo.name} recusou ${width}x${height}@${fps}: ${e.message}")
                }
            }
            check(configured) {
                "Nenhum encoder H.264 conseguiu iniciar ${width}x${height} a ${fps} FPS. ${lastEncoderError?.message ?: ""}"
            }
            if (withMic) prepareMic()
            glThread = Thread({ renderLoop() }, "ColdClip-GL").apply { start() }
            check(ready.await(3, TimeUnit.SECONDS)) { "O vídeo demorou demais para iniciar." }
            initError?.let { throw it }
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    private fun prepareMic() {
        val rate = 44100
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, rate))
        mic = record
        check(record.state == AudioRecord.STATE_INITIALIZED) { "Não foi possível abrir o microfone." }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioCodec = codec
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    fun start() {
        startNs = System.nanoTime()
        running.set(true)
        mic?.startRecording()
        go.countDown()
        videoThread = Thread({ drainVideo() }, "ColdClip-Video").apply { start() }
        if (withMic) audioThread = Thread({ audioLoop() }, "ColdClip-Mic").apply { start() }
    }

    fun pause() {
        if (paused) return
        pauseStartNs = System.nanoTime()
        paused = true
    }

    fun resume() {
        if (!paused) return
        pausedNs += System.nanoTime() - pauseStartNs
        paused = false
    }

    fun stop() {
        if (stopped) return
        stopped = true
        val wasRunning = running.getAndSet(false)
        go.countDown()
        glThread?.join(3000)
        if (!wasRunning) return
        videoThread?.join(3000)
        audioThread?.join(3000)
        synchronized(lock) {
            flushAudio(lastVideoUs)
            closeMuxer()
        }
    }

    fun release() {
        if (released) return
        released = true
        try { stop() } catch (_: Exception) { }
        try { mic?.stop() } catch (_: Exception) { }
        try { mic?.release() } catch (_: Exception) { }
        try { audioCodec?.stop() } catch (_: Exception) { }
        try { audioCodec?.release() } catch (_: Exception) { }
        if (::videoCodec.isInitialized) {
            try { videoCodec.stop() } catch (_: Exception) { }
            try { videoCodec.release() } catch (_: Exception) { }
        }
        if (::encoderSurface.isInitialized) encoderSurface.release()
    }

    private fun renderLoop() {
        var display = EGL14.EGL_NO_DISPLAY
        var context = EGL14.EGL_NO_CONTEXT
        var window = EGL14.EGL_NO_SURFACE
        var texture: SurfaceTexture? = null
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "Falha no OpenGL." }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            EGL14.eglChooseConfig(display, intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE), 0, configs, 0, 1, count, 0)
            check(count[0] > 0) { "Aparelho sem configuração OpenGL para gravação." }
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, window, window, context)) { "Falha ao ativar o OpenGL." }

            val program = createProgram()
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
            GLES20.glBindTexture(target, ids[0])
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val source = SurfaceTexture(ids[0])
            texture = source
            source.setDefaultBufferSize(width, height)
            source.setOnFrameAvailableListener({ newFrames.incrementAndGet() }, Handler(Looper.getMainLooper()))
            surface = Surface(source)

            val quad = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quad.put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
            val position = GLES20.glGetAttribLocation(program, "aPosition")
            val coord = GLES20.glGetAttribLocation(program, "aCoord")
            val matrixHandle = GLES20.glGetUniformLocation(program, "uMatrix")
            val matrix = FloatArray(16)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(program)
            ready.countDown()

            go.await()
            // Mantém os timestamps em uma sequência fixa. Usar o relógio atual
            // diretamente como número do quadro fazia o PTS saltar quando o Moto G20
            // atrasava um ciclo de OpenGL/encoder, produzindo quadros pulados no MP4.
            val periodUs = 1_000_000L / fps
            var frameIndex = 0L
            var hasImage = false
            while (running.get()) {
                if (paused) { Thread.sleep(5); continue }

                val targetUs = frameIndex * periodUs
                val waitUs = targetUs - clockUs()
                if (waitUs > 0L) {
                    Thread.sleep(waitUs / 1000L, ((waitUs % 1000L) * 1000L).toInt())
                }

                val pendingFrames = newFrames.getAndSet(0)
                if (pendingFrames > 0) {
                    // Atualiza a textura para o quadro mais recente disponível.
                    repeat(pendingFrames) { source.updateTexImage() }
                    source.getTransformMatrix(matrix)
                    hasImage = true
                }
                if (!hasImage && clockUs() < 500_000L) continue

                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                if (hasImage) {
                    quad.position(0)
                    GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glEnableVertexAttribArray(position)
                    quad.position(2)
                    GLES20.glVertexAttribPointer(coord, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glEnableVertexAttribArray(coord)
                    GLES20.glUniformMatrix4fv(matrixHandle, 1, false, matrix, 0)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                }

                // Não pula o índice quando um quadro atrasa: preserva a cadência
                // temporal do arquivo em vez de gravar saltos no timestamp.
                EGLExt.eglPresentationTimeANDROID(display, window, frameIndex * periodUs * 1000L)
                EGL14.eglSwapBuffers(display, window)
                frameIndex++
            }
        } catch (e: Exception) {
            initError = e
            android.util.Log.e("ColdClip", "Falha no desenho do vídeo", e)
        } finally {
            ready.countDown()
            if (startNs != 0L) try { videoCodec.signalEndOfInputStream() } catch (_: Exception) { }
            if (::surface.isInitialized) surface.release()
            texture?.release()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            }
        }
    }

    private fun createProgram(): Int {
        fun shader(type: Int, code: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, code)
            GLES20.glCompileShader(id)
            return id
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
            "attribute vec4 aPosition; attribute vec4 aCoord; uniform mat4 uMatrix; varying vec2 vCoord;" +
                "void main() { gl_Position = aPosition; vCoord = (uMatrix * aCoord).xy; }"))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float; varying vec2 vCoord; uniform samplerExternalOES uTexture;" +
                "void main() { gl_FragColor = texture2D(uTexture, vCoord); }"))
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "Falha ao preparar o desenho do vídeo." }
        return program
    }

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        var idleAfterStop = 0
        try {
            while (true) {
                val index = videoCodec.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) { videoFormat = videoCodec.outputFormat }
                } else if (index >= 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        val sample = copy(videoCodec.getOutputBuffer(index)!!, info)
                        synchronized(lock) { addVideo(sample) }
                    }
                    videoCodec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (!running.get() && ++idleAfterStop > 100) {
                    break
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha ao codificar vídeo", e)
        }
    }

    private fun audioLoop() {
        val record = mic ?: return
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(4096)
        var anchorUs = -1L
        var samples = 0L
        var ended = false
        try {
            while (!ended) {
                if (running.get()) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read > 0 && !paused) {
                        val chunkUs = read / 2 * 1_000_000L / 44100
                        var pts = anchorUs + samples * 1_000_000L / 44100
                        val real = maxOf(0L, clockUs() - chunkUs)
                        if (anchorUs < 0 || kotlin.math.abs(real - pts) > 150_000L) {
                            anchorUs = real
                            samples = 0L
                            pts = real
                        }
                        val input = codec.dequeueInputBuffer(10_000)
                        if (input >= 0) {
                            codec.getInputBuffer(input)!!.apply { clear(); put(pcm, 0, read) }
                            codec.queueInputBuffer(input, 0, read, pts, 0)
                            samples += read / 2
                        }
                    }
                } else {
                    val input = codec.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        codec.queueInputBuffer(input, 0, 0, clockUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        ended = true
                    }
                }
                var index = codec.dequeueOutputBuffer(info, 0)
                while (index != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { audioFormat = codec.outputFormat }
                    } else if (index >= 0) {
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) {
                            val sample = copy(codec.getOutputBuffer(index)!!, info)
                            synchronized(lock) { pendingAudio.addLast(sample) }
                        }
                        codec.releaseOutputBuffer(index, false)
                    }
                    index = codec.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha no microfone", e)
        }
    }

    private fun copy(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Sample {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val bytes = ByteArray(info.size)
        buffer.get(bytes)
        return Sample(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
    }

    private fun addVideo(sample: Sample) {
        if (muxer == null) {
            pendingVideo.add(sample)
            val video = videoFormat ?: return
            if (withMic && audioFormat == null && pendingVideo.size < fps * 2) return
            openMuxer(video, pendingVideo.first().ptsUs)
            val waiting = ArrayList(pendingVideo)
            pendingVideo.clear()
            waiting.forEach { writeVideo(it) }
            return
        }
        val isKey = sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val provider = nextFile
        // A rotação é também limitada por tempo: em cenas estáticas o arquivo
        // pode ficar pequeno demais para atingir maxFileBytes, deixando o buffer
        // com menos de 30 segundos. Girar a cada ~5 s mantém pelo menos 35 s
        // disponíveis nos oito segmentos, independentemente da complexidade da imagem.
        val segmentAgeUs = if (fileStartUs >= 0L) sample.ptsUs - fileStartUs else 0L
        val reachedByteLimit = maxFileBytes > 0L && fileBytes >= maxFileBytes
        val reachedTimeLimit = maxFileBytes > 0L && segmentAgeUs >= 5_000_000L
        if (isKey && provider != null && (rotationRequested || reachedByteLimit || reachedTimeLimit)) {
            rotationRequested = false
            closeMuxer()
            file = provider()
            openMuxer(videoFormat!!, sample.ptsUs)
            onSegmentStarted?.invoke(file)
        }
        writeVideo(sample)
    }

    private fun openMuxer(video: MediaFormat, startUs: Long) {
        val output = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrack = output.addTrack(video)
        audioTrack = audioFormat?.let { output.addTrack(it) } ?: -1
        output.start()
        muxer = output
        fileStartUs = startUs
        fileBytes = 0L
        lastAudioOutUs = -1L
    }

    private fun writeVideo(sample: Sample) {
        write(videoTrack, sample, maxOf(0L, sample.ptsUs - fileStartUs))
        lastVideoUs = sample.ptsUs
        flushAudio(sample.ptsUs)
    }

    /** O som só é escrito até o último quadro, para os pedaços emendarem sem sobra. */
    private fun flushAudio(untilUs: Long) {
        if (muxer == null || audioTrack < 0) return
        while (pendingAudio.isNotEmpty() && pendingAudio.peekFirst()!!.ptsUs <= untilUs) {
            val sample = pendingAudio.removeFirst()
            val pts = maxOf(sample.ptsUs - fileStartUs, lastAudioOutUs + 1)
            write(audioTrack, sample, pts)
            lastAudioOutUs = pts
        }
    }

    private fun write(track: Int, sample: Sample, ptsUs: Long) {
        val info = MediaCodec.BufferInfo()
        info.set(0, sample.data.size, ptsUs, sample.flags)
        muxer?.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
        fileBytes += sample.data.size
    }

    private fun closeMuxer() {
        val output = muxer ?: return
        muxer = null
        try { output.stop() } catch (e: Exception) { android.util.Log.e("ColdClip", "Falha ao fechar o vídeo", e) }
        try { output.release() } catch (_: Exception) { }
    }
}
