package com.coldclipador

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.content.pm.PackageManager
import java.io.File
import java.io.FileInputStream

class RecorderService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: ScreenRecorder? = null
    private var internalAudioCapture: InternalAudioCapture? = null
    private var internalAudioFile: File? = null
    private var display: VirtualDisplay? = null
    private var outputFile: File? = null
    // Gravação manual finalizada, aguardando salvar ou excluir pela bolinha.
    private var pendingManualFile: File? = null
    private var paused = false
    private var isRecordingStarted = false
    private var clipMode = CLIP_MANUAL
    private var selectedAudioMode = AUDIO_MIC
    private var recoveryEnabled = true
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val supabaseExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val supabaseMonitor = object : Runnable {
        override fun run() {
            if (projection == null) return
            supabaseExecutor.execute {
                val active = SupabaseAppControl.isAppActive(this@RecorderService)
                mainHandler.post {
                    if (active != true) {
                        android.util.Log.w("ColdClip", "Controle Supabase indisponível ou Inactive; encerrando gravador.")
                        Toast.makeText(this@RecorderService, "Gravador desativado pelo Supabase.", Toast.LENGTH_LONG).show()
                        stopRecording()
                    } else if (projection != null) {
                        mainHandler.postDelayed(this, 5_000L)
                    }
                }
            }
        }
    }

    private fun startSupabaseMonitoring() {
        mainHandler.removeCallbacks(supabaseMonitor)
        mainHandler.post(supabaseMonitor)
    }
    private var overlayRoot: View? = null
    private var overlayControls: LinearLayout? = null
    private var overlayTimer: TextView? = null
    private var recordingStartedAt = 0L
    private var pausedDuration = 0L
    private var pauseStartedAt = 0L
    private var timerRunnable: Runnable? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoFps = 30
    private var videoBitrate = 5_000_000
    private var outputDirectory: File? = null
    private val rollingSegments = java.util.concurrent.CopyOnWriteArrayList<File>()
    private val pendingClipAudioFiles = java.util.concurrent.ConcurrentLinkedQueue<File>()
    private val rollingFilesInUse = java.util.concurrent.ConcurrentHashMap.newKeySet<File>()
    private var rollingSequence = 0L
    private var pendingSaves = 0
    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var resetBubble: Runnable? = null
    private var manualAudioShiftUs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_ALL -> stopRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_START -> {
                startForeground(NOTIFICATION_ID, notification("Preparando gravação"))
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data != null) startCapture(code, data, intent)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent, config: Intent) {
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)

            val requestedHeight = config.getIntExtra(EXTRA_HEIGHT, 720)
            val requestedFps = config.getIntExtra(EXTRA_FPS, 60)
            val requestedBitrate = config.getIntExtra(EXTRA_BITRATE, 6)
            val lowPower = config.getBooleanExtra(EXTRA_LOW_POWER, true)
            val audioMode = config.getStringExtra(EXTRA_AUDIO) ?: AUDIO_MIC
            selectedAudioMode = audioMode
            clipMode = config.getStringExtra(EXTRA_CLIP_MODE) ?: CLIP_MANUAL
            require(audioMode != AUDIO_INTERNAL || Build.VERSION.SDK_INT >= 29) { "Áudio interno requer Android 10 ou superior." }
            if (audioMode == AUDIO_INTERNAL) {
                check(checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    "Permissão de áudio não concedida. Autorize o acesso ao microfone/áudio."
                }
                android.util.Log.i("ColdClip", "Iniciando captura de áudio interno; SDK=${Build.VERSION.SDK_INT}")
            }
                        val showThermalWarnings = config.getBooleanExtra(EXTRA_TEMP_WARNING, true)
            recoveryEnabled = config.getBooleanExtra(EXTRA_RECOVERY, true)
            val effectiveHeight = if (lowPower) minOf(requestedHeight, 720) else requestedHeight
            val effectiveFps = if (lowPower) minOf(requestedFps, 30) else requestedFps
            val effectiveBitrate = requestedBitrate.coerceIn(2, 8)

            // Sempre grava em paisagem; 720p/1080p é o lado menor
            val longSide = maxOf(metrics.widthPixels, metrics.heightPixels)
            val shortSide = minOf(metrics.widthPixels, metrics.heightPixels)
            val (width, height, supportedFps) = pickVideoConfig(longSide, shortSide, effectiveHeight, effectiveFps)
            if (height < effectiveHeight || supportedFps < effectiveFps) {
                Toast.makeText(this, "Seu aparelho não suporta essa opção. Gravando em ${width}x$height a $supportedFps FPS.", Toast.LENGTH_LONG).show()
            }

            val outputDir = getExternalFilesDir("Recordings") ?: filesDir
            outputDirectory = outputDir
            videoWidth = width.coerceAtLeast(2)
            videoHeight = height.coerceAtLeast(2)
            videoFps = supportedFps
            videoBitrate = effectiveBitrate * 1_000_000
            outputFile = File(outputDir, "coldclip_${System.currentTimeMillis()}.mp4")
            getSharedPreferences("recording", MODE_PRIVATE).edit()
                .putString("last_output_path", if (recoveryEnabled) outputFile?.absolutePath else null)
                .putBoolean("recording_was_active", recoveryEnabled).apply()

            val rollingMode = clipMode == CLIP_30_SECONDS || clipMode == CLIP_BOTH
            recorder = createPreparedRecorder(outputFile!!, rollingMode)
            if (rollingMode) configureRollingRecorder(recorder!!, outputFile!!)

            val surface: Surface = recorder!!.surface
            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() { stopRecording() }
            }
            projection?.registerCallback(projectionCallback!!, mainHandler)
            display = projection?.createVirtualDisplay(
                "ColdClipador", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )
            paused = false
            isRecordingStarted = false
            pausedDuration = 0L
            pauseStartedAt = 0L
            if (rollingMode) {
                recorder?.start()
                isRecordingStarted = true
                recordingStartedAt = SystemClock.elapsedRealtime()
                if (audioMode == AUDIO_INTERNAL) startInternalAudioSafely(outputDir)
            }
            // Attach the floating control after capture has started. Some devices
            // need more time before WindowManager accepts an application overlay.
            showFloatingControls()
            if (rollingMode) {
                listOf(500L, 1200L, 2500L, 5000L, 8000L).forEachIndexed { index, delay ->
                    mainHandler.postDelayed({
                        if (overlayRoot == null && projection != null && isRecordingStarted &&
                            Build.VERSION.SDK_INT >= 23 && android.provider.Settings.canDrawOverlays(this)) {
                            showFloatingControls()
                            if (overlayRoot == null && index == 3) {
                                updateNotification("Bolinha CLIP não apareceu • tente parar e iniciar a captura novamente")
                            }
                        }
                    }, delay)
                }
            }
            if (showThermalWarnings) monitorThermalState()
            updateNotification(if (rollingMode) "Gravação contínua • CLIP salva os últimos 30 s" else "Pronto • toque em REC para começar")
            startSupabaseMonitoring()
        } catch (error: Exception) {
            android.util.Log.e("ColdClip", "Falha ao iniciar captura", error)
            val detail = error.message ?: error.javaClass.simpleName
            mainHandler.post {
                Toast.makeText(this, "Falha ao iniciar CLIP: $detail", Toast.LENGTH_LONG).show()
                updateNotification("Falha ao iniciar captura: $detail")
            }
            stopRecording()
        }
    }


    /** Escolhe o primeiro tamanho/FPS que o codificador H.264 declara suportar. */
    private fun pickVideoConfig(longSide: Int, shortSide: Int, wanted: Int, fps: Int): Triple<Int, Int, Int> {
        fun native(h: Int) = Pair((longSide * h / shortSide) / 2 * 2, h)
        fun standard(h: Int) = when {
            h >= 1080 -> Pair(1920, 1080)
            h >= 720 -> Pair(1280, 720)
            else -> Pair(854, 480)
        }
        val sizes = listOf(wanted, 720, 480).filter { it <= wanted }
            .flatMap { listOf(native(it), standard(it)) }
            .filter { it.first <= 1920 }
        val encoders = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals("video/avc", true) } }
            .mapNotNull { it.getCapabilitiesForType("video/avc").videoCapabilities }
        for (rate in listOf(fps, 30).filter { it <= fps }) {
            for ((w, h) in sizes) {
                if (encoders.any { it.areSizeAndRateSupported(w, h, rate.toDouble()) }) return Triple(w, h, rate)
            }
        }
        return Triple(1280, 720, 30)
    }

    /**
     * O modo de 30 segundos usa uma única View circular como janela flutuante.
     * Não inclui cronômetro nem controles de pausa/parada: cada toque salva o clipe.
     */
    private fun showClipFloatingBubble() {
        if ((clipMode != CLIP_30_SECONDS && clipMode != CLIP_BOTH) || !isRecordingStarted || projection == null) return
        if (Build.VERSION.SDK_INT < 23 || !android.provider.Settings.canDrawOverlays(this)) {
            updateNotification("Permissão de sobreposição indisponível para mostrar CLIP")
            return
        }

        // Remove qualquer janela antiga do modo de clipe antes de criar a nova bolinha.
        try {
            overlayRoot?.let { oldView ->
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(oldView)
            }
        } catch (_: Exception) { }
        overlayRoot = null
        overlayControls = null
        overlayTimer = null

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val size = (58 * density).toInt()
            val bubble = TextView(this).apply {
                text = "CLIP"
                textSize = 13f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(111, 76, 180))
                    setStroke((2 * density).toInt(), Color.WHITE)
                }
                elevation = 8 * density
                contentDescription = "Salvar os últimos 30 segundos"
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    // Resposta imediata; o salvamento começa logo após desenhar.
                    setBubble("...", Color.rgb(111, 76, 180))
                    mainHandler.postDelayed({ saveRollingClip() }, 32L)
                }
            }

            val windowType = if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                size,
                size,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (14 * density).toInt()
                y = (220 * density).toInt()
            }

            var downX = 0f
            var downY = 0f
            var initialX = 0
            var initialY = 0
            var dragging = false
            val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
            bubble.setOnTouchListener { view, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        initialX = params.x
                        initialY = params.y
                        dragging = false
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) dragging = true
                        if (dragging) {
                            params.x = (initialX - dx.toInt()).coerceAtLeast(0)
                            params.y = (initialY + dy.toInt()).coerceAtLeast(0)
                            try { wm.updateViewLayout(view, params) } catch (_: Exception) { }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (!dragging) view.performClick()
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> true
                    else -> true
                }
            }

            wm.addView(bubble, params)
            overlayRoot = bubble
            updateNotification("CLIP ativo • toque na bolinha para salvar os últimos 30 segundos")
        } catch (error: Exception) {
            overlayRoot = null
            val detail = error.message ?: error.javaClass.simpleName
            Toast.makeText(this, "Falha ao criar a nova bolinha CLIP: $detail", Toast.LENGTH_LONG).show()
            updateNotification("Falha ao exibir CLIP: $detail")
        }
    }

    /** Mostra o estado na bolinha; com resetAfter > 0, volta para CLIP depois. */
    private fun setBubble(label: String, color: Int, resetAfter: Long = 0L) {
        val bubble = overlayRoot as? TextView ?: return
        resetBubble?.let { mainHandler.removeCallbacks(it) }
        resetBubble = null
        bubble.text = label
        bubble.textSize = if (label == "CLIP") 13f else 26f
        (bubble.background as? GradientDrawable)?.setColor(color)
        if (resetAfter > 0L) {
            resetBubble = Runnable { setBubble("CLIP", Color.rgb(111, 76, 180)) }
                .also { mainHandler.postDelayed(it, resetAfter) }
        }
    }

    private fun showClipResult(saved: Boolean) {
        // Atualiza diretamente a bolinha de CLIP na thread principal. Isso evita
        // perder o indicador verde quando o salvamento termina no executor em segundo plano.
        val bubble = overlayRoot as? TextView ?: return
        resetBubble?.let { mainHandler.removeCallbacks(it) }
        resetBubble = null

        bubble.text = if (saved) "✓" else "✕"
        bubble.textSize = 30f
        bubble.setTextColor(Color.WHITE)
        (bubble.background as? GradientDrawable)?.setColor(
            if (saved) Color.rgb(30, 160, 70) else Color.rgb(200, 40, 40)
        )
        bubble.contentDescription = if (saved) "Clipe de 30 segundos salvo" else "Falha ao salvar clipe"

        val reset = Runnable {
            if (overlayRoot === bubble) {
                bubble.text = "CLIP"
                bubble.textSize = 13f
                bubble.contentDescription = "Salvar os últimos 30 segundos"
                (bubble.background as? GradientDrawable)?.setColor(Color.rgb(111, 76, 180))
            }
        }
        resetBubble = reset
        mainHandler.postDelayed(reset, if (saved) 3000L else 2500L)
    }

    private fun showFloatingControls() {
        if (overlayRoot != null) return
        if (clipMode == CLIP_30_SECONDS || clipMode == CLIP_BOTH) {
            showClipFloatingBubble()
            return
        }
        if (Build.VERSION.SDK_INT < 23 || !android.provider.Settings.canDrawOverlays(this)) {
            if (clipMode == CLIP_30_SECONDS) {
                Toast.makeText(this, "Ative a permissão 'Sobrepor a outros apps' para mostrar a bolinha CLIP.", Toast.LENGTH_LONG).show()
            }
            return
        }
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding((6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
                setBackgroundColor(Color.argb(210, 25, 25, 25))
            }
            val bubble = TextView(this).apply {
                text = if (clipMode == CLIP_MANUAL) "REC" else "CLIP"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(190, 35, 45))
                }
                contentDescription = "Controles de gravação"
                setOnClickListener {
                    if (clipMode == CLIP_MANUAL && !isRecordingStarted) {
                        if (pendingManualFile != null) {
                            overlayControls?.visibility = View.VISIBLE
                        } else {
                            startManualRecording()
                        }
                    } else if (clipMode == CLIP_30_SECONDS) {
                        saveRollingClip()
                    } else {
                        overlayControls?.let { controls ->
                            controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                        }
                    }
                }
            }
            val timer = TextView(this).apply {
                text = "00:00"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(4, 6, 4, 6)
            }
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val buttonWidth = (96 * density).toInt()
            val buttonHeight = (32 * density).toInt()
            val buttonParams = LinearLayout.LayoutParams(buttonWidth, buttonHeight).apply {
                topMargin = (1 * density).toInt()
                bottomMargin = (1 * density).toInt()
            }
            val pause = Button(this).apply {
                text = "Pausar"
                textSize = 11f
                isAllCaps = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                maxLines = 1
                includeFontPadding = false
                setPadding((10 * density).toInt(), 0, (4 * density).toInt(), 0)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setOnClickListener {
                    if (paused) resumeRecording() else pauseRecording()
                    updateOverlayPauseButton()
                }
            }
            val stop = Button(this).apply {
                text = "Parar"
                textSize = 11f
                isAllCaps = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                maxLines = 1
                includeFontPadding = false
                setPadding((10 * density).toInt(), 0, (4 * density).toInt(), 0)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setOnClickListener {
                    if (clipMode == CLIP_MANUAL) stopAndSaveManualTake() else stopRecording()
                }
            }
            val deleteTake = Button(this).apply {
                text = "Excluir"
                textSize = 11f
                isAllCaps = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                maxLines = 1
                includeFontPadding = false
                setPadding((10 * density).toInt(), 0, (4 * density).toInt(), 0)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setOnClickListener { discardCurrentManualTake() }
            }
            if (clipMode == CLIP_MANUAL) {
                controls.addView(pause, buttonParams)
                controls.addView(stop, buttonParams)
                controls.addView(deleteTake, buttonParams)
            }
            val bubbleSize = (40 * density).toInt()
            root.addView(bubble, LinearLayout.LayoutParams(bubbleSize, bubbleSize))
            root.addView(timer)
            if (clipMode == CLIP_MANUAL) root.addView(controls)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 16
                y = 180
            }
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            bubble.setOnTouchListener { view, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        params.x = (startX - (event.rawX - touchX).toInt()).coerceAtLeast(0)
                        params.y = (startY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                        try { wm.updateViewLayout(root, params) } catch (_: Exception) { }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (kotlin.math.abs(event.rawX - touchX) < 8f && kotlin.math.abs(event.rawY - touchY) < 8f) view.performClick()
                        true
                    }
                    else -> true
                }
            }
            wm.addView(root, params)
            overlayRoot = root
            overlayControls = controls
            overlayTimer = timer
            if (isRecordingStarted) startOverlayTimer()
        } catch (error: Exception) {
            removeFloatingControls()
            if (clipMode == CLIP_30_SECONDS) {
                Toast.makeText(this, "Não foi possível exibir a bolinha CLIP: ${error.message ?: "erro do Android"}", Toast.LENGTH_LONG).show()
                updateNotification("Falha ao exibir a bolinha CLIP • verifique a permissão de sobreposição")
            }
        }
    }

    private fun startOverlayTimer() {
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val activePause = if (paused && pauseStartedAt > 0L) now - pauseStartedAt else 0L
                val elapsed = ((now - recordingStartedAt - pausedDuration - activePause) / 1000L).coerceAtLeast(0L)
                val minutes = elapsed / 60L
                val seconds = elapsed % 60L
                overlayTimer?.text = String.format(java.util.Locale.getDefault(), "%02d:%02d", minutes, seconds)
                mainHandler.postDelayed(this, 500L)
            }
        }
        timerRunnable = task
        mainHandler.post(task)
    }

    private fun updateOverlayPauseButton() {
        val controls = overlayControls ?: return
        if (controls.childCount > 0 && controls.getChildAt(0) is Button) {
            (controls.getChildAt(0) as Button).text = if (paused) "Continuar" else "Pausar"
        }
        if (controls.childCount > 1 && controls.getChildAt(1) is Button) {
            (controls.getChildAt(1) as Button).text = if (paused) "Parar e salvar" else "Parar"
        }
    }

    private fun removeFloatingControls() {
        try {
            overlayRoot?.let { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) }
        } catch (_: Exception) { }
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
        overlayRoot = null
        overlayControls = null
        overlayTimer = null
    }

    private fun monitorThermalState() {
        if (Build.VERSION.SDK_INT < 29) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                updateNotification("Temperatura alta: considere pausar a gravação")
            } else if (status >= PowerManager.THERMAL_STATUS_MODERATE) {
                updateNotification("Aparelho aquecendo • monitore o desempenho")
            }
        }
        power.addThermalStatusListener(mainExecutor, thermalListener!!)
    }

    private fun pauseRecording() {
        if (Build.VERSION.SDK_INT >= 24 && recorder != null && isRecordingStarted && !paused && clipMode == CLIP_MANUAL) {
            try {
                recorder?.pause()
                paused = true
                pauseStartedAt = SystemClock.elapsedRealtime()
                updateOverlayPauseButton()
                updateNotification("Gravação pausada")
                Toast.makeText(this, "Gravação pausada", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Não foi possível pausar a gravação neste dispositivo.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun resumeRecording() {
        if (Build.VERSION.SDK_INT >= 24 && recorder != null && isRecordingStarted && paused && clipMode == CLIP_MANUAL) {
            try {
                recorder?.resume()
                pausedDuration += (SystemClock.elapsedRealtime() - pauseStartedAt).coerceAtLeast(0L)
                pauseStartedAt = 0L
                paused = false
                updateOverlayPauseButton()
                updateNotification("Gravação em andamento")
                Toast.makeText(this, "Gravação continuada", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Não foi possível continuar a gravação.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun createPreparedRecorder(file: File, rolling: Boolean = false): ScreenRecorder {
        val result = ScreenRecorder(
            videoWidth, videoHeight, videoFps, videoBitrate,
            selectedAudioMode == AUDIO_MIC,
            if (rolling) maxOf(2L * 1024L * 1024L, videoBitrate.toLong() * 5L / 8L) else 0L,
            file
        )
        result.prepare()
        return result
    }

    /**
     * Finaliza apenas a tomada manual atual. Mantém a projeção e a bolinha
     * ativas, preparando um novo arquivo para a próxima gravação.
     */
    private fun stopAndSaveManualTake() {
        finishManualTake(saveToGallery = true)
    }

    /** Exclui a tomada atual sem publicá-la e deixa o REC pronto para outra. */
    private fun discardCurrentManualTake() {
        finishManualTake(saveToGallery = false)
    }

    private fun finishManualTake(saveToGallery: Boolean) {
        if (clipMode != CLIP_MANUAL || recorder == null || !isRecordingStarted) return
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
        val finishedVideo = outputFile
        val finishedAudio = internalAudioFile
        try { internalAudioCapture?.stop() } catch (error: Exception) {
            android.util.Log.e("ColdClip", "Falha ao finalizar áudio manual", error)
        }
        internalAudioCapture = null
        try { recorder?.stop() } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null

        if (saveToGallery && finishedVideo != null && finishedVideo.exists() && finishedVideo.length() > 0L) {
            if (finishedAudio != null && finishedAudio.exists() && finishedAudio.length() > 0L) {
                try {
                    Mp4AudioMuxer.merge(finishedVideo, finishedAudio, 0L, manualAudioShiftUs)
                } catch (error: Exception) {
                    android.util.Log.e("ColdClip", "Falha ao juntar áudio manual", error)
                    Toast.makeText(this, "Vídeo salvo sem a faixa de áudio: ${error.message ?: "erro"}", Toast.LENGTH_LONG).show()
                }
            }
            val saved = publishToGallery(finishedVideo)
            Toast.makeText(
                this,
                if (saved) "Gravação salva na galeria." else "Não foi possível salvar a gravação.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            finishedVideo?.delete()
            Toast.makeText(this, "Gravação excluída. Toque em REC para começar outra.", Toast.LENGTH_SHORT).show()
        }
        finishedAudio?.delete()
        internalAudioFile = null
        manualAudioShiftUs = 0L
        paused = false
        isRecordingStarted = false
        pausedDuration = 0L
        pauseStartedAt = 0L

        try {
            val nextFile = File(outputDirectory ?: filesDir, "coldclip_${System.currentTimeMillis()}.mp4")
            val nextRecorder = createPreparedRecorder(nextFile)
            display?.setSurface(nextRecorder.surface)
            outputFile = nextFile
            recorder = nextRecorder
            overlayTimer?.text = "00:00"
            overlayControls?.visibility = View.GONE
            updateOverlayPauseButton()
            updateNotification("Pronto • toque em REC para começar")
            getSharedPreferences("recording", MODE_PRIVATE).edit()
                .putString("last_output_path", if (recoveryEnabled) nextFile.absolutePath else null)
                .putBoolean("recording_was_active", recoveryEnabled).apply()
        } catch (error: Exception) {
            Toast.makeText(this, "Não foi possível preparar a próxima gravação: ${error.message ?: "erro"}", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    private fun savePendingManualTake() {
        val file = pendingManualFile ?: run {
            Toast.makeText(this, "Não há gravação aguardando para salvar.", Toast.LENGTH_SHORT).show()
            return
        }
        val saved = publishToGallery(file)
        if (saved) {
            pendingManualFile = null
            overlayControls?.visibility = View.GONE
            Toast.makeText(this, "Gravação salva na galeria.", Toast.LENGTH_SHORT).show()
            updateNotification("Gravação salva • toque em REC para gravar novamente")
        } else {
            Toast.makeText(this, "Não foi possível salvar. O arquivo continua aguardando.", Toast.LENGTH_LONG).show()
        }
    }

    private fun discardPendingManualTake() {
        val file = pendingManualFile ?: run {
            Toast.makeText(this, "Não há gravação aguardando para excluir.", Toast.LENGTH_SHORT).show()
            return
        }
        val deleted = !file.exists() || file.delete()
        if (deleted) {
            pendingManualFile = null
            overlayControls?.visibility = View.GONE
            Toast.makeText(this, "Gravação excluída.", Toast.LENGTH_SHORT).show()
            updateNotification("Gravação descartada • toque em REC para gravar novamente")
        } else {
            Toast.makeText(this, "Não foi possível excluir o arquivo.", Toast.LENGTH_LONG).show()
        }
    }

    private fun startManualRecording() {
        if (clipMode != CLIP_MANUAL || isRecordingStarted || recorder == null) return
        if (pendingManualFile != null) {
            Toast.makeText(this, "Salve ou exclua a gravação anterior antes de começar outra.", Toast.LENGTH_LONG).show()
            overlayControls?.visibility = View.VISIBLE
            return
        }
        try {
            var audioStartNs = 0L
            if (selectedAudioMode == AUDIO_INTERNAL && projection != null) {
                internalAudioFile = File(outputFile?.parentFile ?: filesDir, "coldclip_audio_${System.currentTimeMillis()}.m4a")
                val capture = InternalAudioCapture(projection!!, internalAudioFile!!)
                capture.start()
                internalAudioCapture = capture
                audioStartNs = capture.startNanos()
            }
            recorder?.start()
            val videoStartNs = System.nanoTime()
            manualAudioShiftUs = if (audioStartNs != 0L) (audioStartNs - videoStartNs) / 1000L else 0L
            isRecordingStarted = true
            paused = false
            overlayControls?.visibility = View.VISIBLE
            updateOverlayPauseButton()
            recordingStartedAt = SystemClock.elapsedRealtime()
            pausedDuration = 0L
            pauseStartedAt = 0L
            startOverlayTimer()
            updateNotification("Gravando • toque nos controles para pausar ou salvar")
            Toast.makeText(this, "Gravação iniciada", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Não foi possível iniciar a gravação.", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    /**
     * Mantém vários arquivos curtos em rotação. O MediaRecorder troca para o
     * próximo arquivo ao atingir o limite, sem interromper a projeção da tela.
     */
    private fun configureRollingRecorder(target: ScreenRecorder, firstFile: File) {
        if (clipMode != CLIP_BOTH) rollingSegments.clear()
        rollingSegments.add(firstFile)
        target.nextFile = {
            File(outputDirectory ?: filesDir, "rolling_${System.currentTimeMillis()}_${rollingSequence++}.mp4")
        }
        target.onSegmentStarted = { started ->
            rollingSegments.add(started)

            // O segmento anterior já foi fechado neste ponto. Se havia um toque
            // aguardando, ele usa somente arquivos completos e deixa o encoder rodando.
            val audioForClip = pendingClipAudioFiles.poll()
            if (audioForClip != null) {
                val snapshot = rollingSegments.filter {
                    it != started && it.exists() && it.length() > 0L
                }.toList()
                rollingFilesInUse.addAll(snapshot)
                pendingSaves++
                saveRollingClipSnapshot(snapshot, audioForClip)
            }

            if (clipMode != CLIP_BOTH) {
                while (rollingSegments.size > 8) {
                    val removable = rollingSegments.firstOrNull { !rollingFilesInUse.contains(it) } ?: break
                    rollingSegments.remove(removable)
                    removable.delete()
                }
            }
        }
    }

    /** Monta o clipe em segundo plano usando segmentos fechados, sem parar o gravador. */
    private fun saveRollingClipSnapshot(segments: List<File>, audioForClip: File) {
        saveExecutor.execute {
            val full = File(outputDirectory ?: filesDir, "rolling_full_${System.currentTimeMillis()}.mp4")
            val clip = File(outputDirectory ?: filesDir, "coldclip_${System.currentTimeMillis()}.mp4")
            var saved = false
            var errorMessage: String? = null
            try {
                check(segments.isNotEmpty()) { "O buffer ainda está começando. Tente novamente em alguns instantes." }
                Mp4SegmentMerger.merge(segments, full)
                if (selectedAudioMode == AUDIO_INTERNAL) {
                    check(audioForClip.exists() && audioForClip.length() > 0L) {
                        "A captura de áudio interno ainda não tem dados suficientes."
                    }
                    Mp4AudioMuxer.merge(full, audioForClip, 30_000_000L)
                }
                Mp4ClipTrimmer.trimLastWindow(full, clip, 30_000_000L)
                saved = publishToGallery(clip)
                if (!saved) errorMessage = "Não foi possível salvar o clipe na galeria."
            } catch (error: Exception) {
                errorMessage = error.message ?: "Falha ao montar o clipe."
            } finally {
                full.delete()
                clip.delete()
                audioForClip.delete()
                rollingFilesInUse.removeAll(segments.toSet())
                mainHandler.post {
                    pendingSaves = (pendingSaves - 1).coerceAtLeast(0)
                    showClipResult(saved)
                    if (!saved) Toast.makeText(
                        this,
                        "Falha ao salvar clipe: ${errorMessage ?: "erro desconhecido"}",
                        Toast.LENGTH_LONG
                    ).show()
                    updateNotification("Buffer contínuo • toque em CLIP para salvar")
                }
            }
        }
    }

    /**
     * Ao tocar na bolinha, fecha o segmento atual, remuxa os segmentos recentes,
     * sincroniza a faixa de áudio interno quando selecionada e recorta 30 s.
     * Em seguida reinicia o buffer mantendo a projeção e a bolinha ativas.
     */
    private fun saveRollingClip() {
        if ((clipMode != CLIP_30_SECONDS && clipMode != CLIP_BOTH) || !isRecordingStarted || recorder == null) {
            showClipResult(false)
            return
        }
        try {
            val audioFile = File(
                outputDirectory ?: filesDir,
                "coldclip_audio_clip_${System.currentTimeMillis()}.m4a"
            )
            if (selectedAudioMode == AUDIO_INTERNAL) {
                val audioEndUs = internalAudioCapture?.nowUs()
                    ?: throw IllegalStateException("A captura de áudio interno ainda não está pronta.")
                internalAudioCapture?.exportRecent(audioFile, 30_000_000L, audioEndUs)
            } else {
                audioFile.createNewFile()
            }

            pendingClipAudioFiles.add(audioFile)
            setBubble("...", Color.rgb(111, 76, 180))
            // A troca ocorre no próximo keyframe: não para nem reinicia a captura.
            recorder?.requestSegmentRotation()
            updateNotification("Buffer contínuo • preparando clipe")
        } catch (error: Exception) {
            Toast.makeText(
                this,
                "Não foi possível preparar o clipe: ${error.message ?: "erro desconhecido"}",
                Toast.LENGTH_LONG
            ).show()
            showClipResult(false)
        }
    }


    private fun startInternalAudioSafely(dir: File?, attempt: Int = 1) {
        if (selectedAudioMode != AUDIO_INTERNAL || projection == null || !isRecordingStarted) return
        val file = File(dir ?: filesDir, "coldclip_audio_${System.currentTimeMillis()}.m4a")
        try {
            val capture = InternalAudioCapture(
                projection!!,
                file,
                if (clipMode == CLIP_30_SECONDS || clipMode == CLIP_BOTH) 35_000L else 0L,
                keepFullRecording = clipMode == CLIP_BOTH
            )
            capture.start()
            internalAudioFile = file
            internalAudioCapture = capture
        } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha ao reiniciar áudio interno ($attempt)", e)
            internalAudioFile = null
            internalAudioCapture = null
            if (attempt < 4) {
                mainHandler.postDelayed({ startInternalAudioSafely(dir, attempt + 1) }, 700L)
            } else {
                Toast.makeText(this, "Áudio interno falhou: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopRecording() {
        mainHandler.removeCallbacks(supabaseMonitor)
        val saveCombinedRecording = clipMode == CLIP_BOTH && isRecordingStarted
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
        try { internalAudioCapture?.stop() } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha ao finalizar captura de áudio interno (stop)", e)
        }
        internalAudioCapture = null
        if (isRecordingStarted) try { recorder?.stop() } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        if (isRecordingStarted && clipMode == CLIP_MANUAL) internalAudioFile?.let { audio ->
            val video = outputFile
            android.util.Log.i("ColdClip", "Stop: áudio=" + audio.length() + " bytes; vídeo=" + (video?.length() ?: 0L) + " bytes")
            try {
                if (video != null) Mp4AudioMuxer.merge(video, audio, 0L, manualAudioShiftUs)
            } catch (e: Exception) {
                android.util.Log.e("ColdClip", "Falha no merge de áudio (stop)", e)
                Toast.makeText(this, "Falha ao juntar áudio: " + (e.message ?: "erro desconhecido"), Toast.LENGTH_LONG).show()
            }
        }
        val combinedSegments = if (saveCombinedRecording) {
            rollingSegments.filter { it.exists() && it.length() > 0L }.toList()
        } else emptyList()
        val combinedAudioFile = if (saveCombinedRecording && selectedAudioMode == AUDIO_INTERNAL) internalAudioFile else null
        internalAudioFile = null
        display?.release(); display = null
        projectionCallback?.let { callback -> try { projection?.unregisterCallback(callback) } catch (_: Exception) { } }
        projectionCallback = null
        projection?.stop(); projection = null
        if (Build.VERSION.SDK_INT >= 29) {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            thermalListener?.let { try { power.removeThermalStatusListener(it) } catch (_: Exception) { } }
        }
        thermalListener = null
        removeFloatingControls()
        if (isRecordingStarted && clipMode == CLIP_MANUAL) outputFile?.let { publishToGallery(it) }
        if (saveCombinedRecording) {
            saveExecutor.execute {
                val fullRecording = File(outputDirectory ?: filesDir, "coldclip_completo_${System.currentTimeMillis()}.mp4")
                var saved = false
                var failure: String? = null
                try {
                    check(combinedSegments.isNotEmpty()) { "A gravação não gerou segmentos de vídeo válidos." }
                    Mp4SegmentMerger.merge(combinedSegments, fullRecording)
                    if (combinedAudioFile != null) {
                        check(combinedAudioFile.exists() && combinedAudioFile.length() > 0L) {
                            "O áudio interno não gerou um arquivo completo."
                        }
                        Mp4AudioMuxer.merge(fullRecording, combinedAudioFile)
                    }
                    saved = publishToGallery(fullRecording)
                    if (!saved) failure = "Não foi possível salvar a gravação completa na galeria."
                } catch (error: Exception) {
                    failure = error.message ?: "Falha ao montar a gravação completa."
                } finally {
                    combinedSegments.forEach { it.delete() }
                    combinedAudioFile?.delete()
                    fullRecording.delete()
                    mainHandler.post {
                        Toast.makeText(
                            this,
                            if (saved) "Gravação completa salva na galeria."
                            else "Falha ao salvar gravação completa: ${failure ?: "erro desconhecido"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        } else {
            // Os segmentos do clipe pertencem ao worker que o está montando.
            if (pendingSaves == 0) rollingSegments.forEach { if (it != outputFile) it.delete() }
        }
        rollingSegments.clear()
        getSharedPreferences("recording", MODE_PRIVATE).edit()
            .putBoolean("recording_was_active", false).apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishToGallery(file: File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        try {
            enforceSavedVideoLimit()
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Cold-clipador")
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val stream = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("Não foi possível abrir destino da galeria")
            stream.use { output -> FileInputStream(file).use { input -> input.copyTo(output) } }
            file.delete()
            updateNotification("Vídeo salvo na galeria")
            return true
        } catch (_: Exception) { return false }
    }

    /** Mantém no máximo 100 vídeos gerados pelo Cold Clipador na galeria. */
    private fun enforceSavedVideoLimit() {
        val uris = mutableListOf<android.net.Uri>()
        val projection = arrayOf(MediaStore.Video.Media._ID)
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ? OR ${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("coldclip%", "ColdClipador%")
        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            "${MediaStore.Video.Media.DATE_ADDED} ASC"
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            while (cursor.moveToNext()) {
                uris.add(android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idIndex)))
            }
        }
        while (uris.size >= 100) {
            val oldest = uris.removeAt(0)
            try { contentResolver.delete(oldest, null, null) } catch (error: Exception) {
                android.util.Log.w("ColdClip", "Não foi possível remover o vídeo mais antigo do limite de 100", error)
                break
            }
        }
    }

    private fun notification(message: String): Notification {
        val channelId = "coldclip_recording"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(channelId, "Gravação de tela", NotificationManager.IMPORTANCE_LOW)
        )
        return if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId)
            .setContentTitle("Cold-clipador").setContentText(message)
            .setSmallIcon(android.R.drawable.presence_video_online).build()
        else Notification.Builder(this)
            .setContentTitle("Cold-clipador").setContentText(message)
            .setSmallIcon(android.R.drawable.presence_video_online).build()
    }

    private fun updateNotification(message: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification(message))
    }

    override fun onDestroy() {
        if (recorder != null) stopRecording()
        supabaseExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.coldclipador.START"
        const val ACTION_STOP = "com.coldclipador.STOP"
        const val ACTION_STOP_ALL = "com.coldclipador.STOP_ALL"
        const val ACTION_PAUSE = "com.coldclipador.PAUSE"
        const val ACTION_RESUME = "com.coldclipador.RESUME"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_LOW_POWER = "low_power"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_CLIP_MODE = "clip_mode"
        const val EXTRA_TEMP_WARNING = "temp_warning"
        const val EXTRA_RECOVERY = "recovery_enabled"
        const val CLIP_30_SECONDS = "30_seconds"
        const val CLIP_MANUAL = "manual"
        const val CLIP_BOTH = "manual_and_30_seconds"
        const val AUDIO_MIC = "microphone"
        const val AUDIO_NONE = "none"
        const val AUDIO_INTERNAL = "internal"
        const val NOTIFICATION_ID = 42
    }
}
