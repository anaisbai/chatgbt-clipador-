package com.coldclipador
import android.provider.MediaStore
import java.io.FileInputStream
import java.io.File

import android.app.Activity
import android.content.Context
import android.content.ContentValues
import android.content.pm.PackageManager
import android.Manifest
import android.content.Intent
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private var requestedHeight = 720
    private var requestedFps = 60
    private var requestedBitrate = 6
    private var requestedLowPower = false
    private var requestedAudio = RecorderService.AUDIO_MIC
    private var requestedClipMode = RecorderService.CLIP_MANUAL
    private var requestedTempWarning = true
    private var requestedRecovery = true

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (requestedClipMode == RecorderService.CLIP_30_SECONDS &&
            Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "A bolinha CLIP precisa da permissão 'Sobrepor a outros apps'.", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START
                putExtra(RecorderService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(RecorderService.EXTRA_RESULT_DATA, result.data)
                putExtra(RecorderService.EXTRA_HEIGHT, requestedHeight)
                putExtra(RecorderService.EXTRA_FPS, requestedFps)
                putExtra(RecorderService.EXTRA_BITRATE, requestedBitrate)
                putExtra(RecorderService.EXTRA_LOW_POWER, requestedLowPower)
                putExtra(RecorderService.EXTRA_AUDIO, requestedAudio)
                putExtra(RecorderService.EXTRA_CLIP_MODE, requestedClipMode)
                putExtra(RecorderService.EXTRA_TEMP_WARNING, requestedTempWarning)
                putExtra(RecorderService.EXTRA_RECOVERY, requestedRecovery)
            }
            startForegroundService(serviceIntent)
            Toast.makeText(this, if (requestedClipMode == RecorderService.CLIP_MANUAL) "Captura preparada. Toque em REC para gravar." else "Captura iniciada.", Toast.LENGTH_SHORT).show()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestOverlayPermission() else Toast.makeText(this, "Permissão do microfone necessária para gravar áudio.", Toast.LENGTH_LONG).show()
    }
    private val overlayPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)) {
            launchScreenCapture()
        } else {
            Toast.makeText(this, "Ative 'Permitir sobreposição a outros apps' para usar a bolinha CLIP. A captura não será iniciada sem essa permissão.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        recoverLastSessionIfPossible()
        setContent {
            var resolution by remember { mutableStateOf(prefs.getString("resolution", "720p") ?: "720p") }
            var fps by remember { mutableIntStateOf(prefs.getInt("fps", 60)) }
            var bitrate by remember { mutableIntStateOf(prefs.getInt("bitrate", 6).coerceIn(2, 8)) }
            var savedVideos by remember { mutableStateOf(emptyList<GalleryVideo>()) }
            var showLibrary by remember { mutableStateOf(false) }
            var pendingDelete by remember { mutableStateOf<GalleryVideo?>(null) }
            var lowPower by remember { mutableStateOf(prefs.getBoolean("low_power", false)) }
            var tempWarning by remember { mutableStateOf(prefs.getBoolean("temp_warning", true)) }
            var recovery by remember { mutableStateOf(prefs.getBoolean("recovery", true)) }
            var audio by remember { mutableStateOf(prefs.getString("audio", RecorderService.AUDIO_MIC) ?: RecorderService.AUDIO_MIC) }
            var clipMode by remember { mutableStateOf(prefs.getString("clip_mode", RecorderService.CLIP_MANUAL) ?: RecorderService.CLIP_MANUAL) }
            var performance by remember { mutableStateOf("Ainda não testado") }

            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("COLD-CLIPADOR", style = MaterialTheme.typography.headlineMedium)
                        Text("Gravador de tela • desenvolvimento")
                        Text("Escolha a Resolução", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFFB54CFF))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("480p", "720p", "1080p").forEach { option ->
                                NeonChoiceCard(
                                    title = option,
                                    subtitle = when (option) { "480p" -> "Básica"; "720p" -> "Equilibrada"; else -> "Máxima qualidade" },
                                    selected = resolution == option,
                                    modifier = Modifier.weight(1f)
                                ) { resolution = option; prefs.edit().putString("resolution", option).apply() }
                            }
                        }
                        Text("Escolha os FPS", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFFB54CFF))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(30, 60).forEach { value ->
                                NeonChoiceCard(
                                    title = "$value FPS",
                                    subtitle = if (value == 30) "Menor consumo" else "Mais fluidez",
                                    selected = fps == value,
                                    modifier = Modifier.weight(1f)
                                ) { fps = value; prefs.edit().putInt("fps", value).apply() }
                            }
                        }
                        Text("Bitrate do vídeo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFFB54CFF))
                        Text("$bitrate Mbps (${bitrate * 1000} Kbps)", style = MaterialTheme.typography.titleMedium, color = Color(0xFFB54CFF))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(2, 4, 6, 8).forEach { value ->
                                NeonChoiceCard(
                                    title = "$value Mbps",
                                    subtitle = "${value * 1000} Kbps",
                                    selected = bitrate == value,
                                    modifier = Modifier.weight(1f),
                                    compact = true
                                ) {
                                    bitrate = value
                                    prefs.edit().putInt("bitrate", value).apply()
                                }
                            }
                        }
                        Text("Opções disponíveis: 2.000, 4.000, 6.000 ou 8.000 Kbps. Padrão: 6.000 Kbps.", style = MaterialTheme.typography.bodySmall)
                        Text("Modo de clipagem")
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected = clipMode == RecorderService.CLIP_MANUAL, onClick = {
                                clipMode = RecorderService.CLIP_MANUAL
                                prefs.edit().putString("clip_mode", clipMode).apply()
                            })
                            Text("Gravar manualmente", Modifier.padding(top = 12.dp))
                        }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected = clipMode == RecorderService.CLIP_30_SECONDS, onClick = {
                                clipMode = RecorderService.CLIP_30_SECONDS
                                prefs.edit().putString("clip_mode", clipMode).apply()
                            })
                            Text("Clipar os últimos 30 segundos", Modifier.padding(top = 12.dp))
                        }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected = clipMode == RecorderService.CLIP_BOTH, onClick = {
                                clipMode = RecorderService.CLIP_BOTH
                                prefs.edit().putString("clip_mode", clipMode).apply()
                            })
                            Text("Gravar manual e clipar 30 segundos juntos", Modifier.padding(top = 12.dp))
                        }
                        Text(
                            when (clipMode) {
                                RecorderService.CLIP_30_SECONDS -> "O buffer fica contínuo. Toque na bolinha CLIP para salvar os últimos 30 segundos."
                                RecorderService.CLIP_BOTH -> "O vídeo completo fica gravando e a bolinha CLIP salva os últimos 30 segundos. Ao parar tudo, a gravação completa será salva."
                                else -> "A captura fica preparada. Toque em REC para começar; depois você pode pausar ou salvar."
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text("Áudio")
                        Row {
                            RadioButton(selected = audio == RecorderService.AUDIO_MIC, onClick = {
                                audio = RecorderService.AUDIO_MIC
                                prefs.edit().putString("audio", audio).apply()
                            })
                            Text("Microfone", Modifier.padding(top = 12.dp))
                        }
                        Row {
                            RadioButton(selected = audio == RecorderService.AUDIO_INTERNAL, onClick = {
                                audio = RecorderService.AUDIO_INTERNAL
                                prefs.edit().putString("audio", audio).apply()
                            })
                            Text("Áudio interno (Android 10+)", Modifier.padding(top = 12.dp))
                        }
                        Row {
                            RadioButton(selected = audio == RecorderService.AUDIO_NONE, onClick = {
                                audio = RecorderService.AUDIO_NONE
                                prefs.edit().putString("audio", audio).apply()
                            })
                            Text("Sem áudio", Modifier.padding(top = 12.dp))
                        }
                        Text(
                            "O áudio interno captura mídias e jogos compatíveis. Alguns aplicativos bloqueiam a captura por privacidade. Requer Android 10 ou superior.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        HorizontalDivider()
                        Text("Otimizações")
                        SettingSwitch("Economia de bateria (limita a 720p/30 FPS)", lowPower) {
                            lowPower = it
                            prefs.edit().putBoolean("low_power", it).apply()
                        }
                        SettingSwitch("Aviso de temperatura alta", tempWarning) {
                            tempWarning = it
                            prefs.edit().putBoolean("temp_warning", it).apply()
                        }
                        SettingSwitch("Recuperação após interrupção (registro)", recovery) {
                            recovery = it
                            prefs.edit().putBoolean("recovery", it).apply()
                        }
                        Button(onClick = {
                            val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                            val power = getSystemService(POWER_SERVICE) as PowerManager
                            val saver = power.isPowerSaveMode
                            val codec = findAvcEncoder(resolutionHeight(resolution), fps)
                            performance = "Bateria: $level% • Economia do Android: ${if (saver) "ligada" else "desligada"} • $codec"
                            Toast.makeText(this@MainActivity, "Verificação de compatibilidade concluída", Toast.LENGTH_SHORT).show()
                        }, modifier = Modifier.fillMaxWidth()) { Text("Testar compatibilidade") }
                        Text(performance, style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                        Button(onClick = {
                            requestedHeight = resolutionHeight(resolution)
                            requestedFps = fps
                            requestedBitrate = bitrate
                            requestedLowPower = lowPower
                            requestedAudio = audio
                            requestedClipMode = clipMode
                            requestedTempWarning = tempWarning
                            requestedRecovery = recovery
                            if (clipMode != RecorderService.CLIP_MANUAL) {
                                val audioLabel = when (audio) {
                                    RecorderService.AUDIO_MIC -> "Microfone"
                                    RecorderService.AUDIO_INTERNAL -> "Áudio interno"
                                    else -> "Sem áudio"
                                }
                                val powerLabel = if (lowPower) "Ligada" else "Desligada"
                                val modeLabel = if (clipMode == RecorderService.CLIP_BOTH) "Gravação completa + clipes de 30 segundos" else "Clipes dos últimos 30 segundos"
                                val message = "Modo: $modeLabel\\nResolução: $resolution\\nFPS: $fps\\nBitrate: $bitrate Mbps\\nÁudio: $audioLabel\\nEconomia de bateria: $powerLabel\\nAviso de temperatura: ${if (tempWarning) "Ligado" else "Desligado"}\\nRecuperação: ${if (recovery) "Ligada" else "Desligada"}\\n\\nA bolinha CLIP salva os últimos 30 segundos. No modo combinado, use 'Parar tudo' para salvar também a gravação completa."
                                android.app.AlertDialog.Builder(this@MainActivity)
                                    .setTitle("Confira suas configurações")
                                    .setMessage(message)
                                    .setNegativeButton("Voltar", null)
                                    .setPositiveButton("INICIAR") { _, _ -> startCaptureWithPermissions() }
                                    .show()
                            } else {
                                startCaptureWithPermissions()
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("Iniciar gravação") }
                        if (clipMode == RecorderService.CLIP_MANUAL) {
                            OutlinedButton(onClick = { sendRecorderAction(RecorderService.ACTION_PAUSE) }, modifier = Modifier.fillMaxWidth()) { Text("Pausar") }
                            OutlinedButton(onClick = { sendRecorderAction(RecorderService.ACTION_RESUME) }, modifier = Modifier.fillMaxWidth()) { Text("Continuar") }
                            OutlinedButton(onClick = { sendRecorderAction(RecorderService.ACTION_STOP) }, modifier = Modifier.fillMaxWidth()) { Text("Parar e salvar na galeria") }
                        } else if (clipMode == RecorderService.CLIP_BOTH) {
                            OutlinedButton(onClick = { sendRecorderAction(RecorderService.ACTION_STOP_ALL) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Parar tudo e salvar a gravação completa")
                            }
                        }
                        OutlinedButton(onClick = {
                            savedVideos = loadSavedVideos()
                            showLibrary = !showLibrary
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (showLibrary) "Ocultar meus clipes" else "Meus clipes e gravações (limite de 100)") }
                        if (showLibrary) {
                            Text("Meus vídeos salvos", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            OutlinedButton(onClick = { savedVideos = loadSavedVideos() }, modifier = Modifier.fillMaxWidth()) { Text("Atualizar lista") }
                            if (savedVideos.isEmpty()) {
                                Text("Nenhum clipe ou gravação do Cold Clipador encontrado.")
                            } else {
                                savedVideos.forEach { video ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(video.name, style = MaterialTheme.typography.bodyMedium)
                                            Text(video.sizeLabel, style = MaterialTheme.typography.bodySmall)
                                        }
                                        TextButton(onClick = { pendingDelete = video }) { Text("Excluir") }
                                    }
                                    HorizontalDivider()
                                }
                            }
                        }
                        pendingDelete?.let { video ->
                            AlertDialog(
                                onDismissRequest = { pendingDelete = null },
                                title = { Text("Excluir vídeo?") },
                                text = { Text("O arquivo ${video.name} será removido da galeria. Essa ação não pode ser desfeita.") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        try {
                                            contentResolver.delete(video.uri, null, null)
                                            savedVideos = loadSavedVideos()
                                            Toast.makeText(this@MainActivity, "Vídeo excluído.", Toast.LENGTH_SHORT).show()
                                        } catch (error: Exception) {
                                            Toast.makeText(this@MainActivity, "Não foi possível excluir: ${error.message}", Toast.LENGTH_LONG).show()
                                        }
                                        pendingDelete = null
                                    }) { Text("Excluir") }
                                },
                                dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancelar") } }
                            )
                        }
                        OutlinedButton(onClick = {
                            sendRecorderAction(RecorderService.ACTION_STOP_ALL)
                            prefs.edit().clear().apply()
                            resolution = "720p"
                            fps = 60
                            bitrate = 6
                            lowPower = false
                            tempWarning = true
                            recovery = true
                            audio = RecorderService.AUDIO_MIC
                            clipMode = RecorderService.CLIP_MANUAL
                            performance = "Ainda não testado"
                            Toast.makeText(this@MainActivity, "Tudo parado. Configurações redefinidas.", Toast.LENGTH_SHORT).show()
                        }, modifier = Modifier.fillMaxWidth()) { Text("Parar tudo e liberar novas configurações") }
                        Text(
                            "Antes de modificar alguma configuração, clique em parar tudo. Depois modifique. Depois que modificar, clique em começar a gravar para aplicar as alterações.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFFC857)
                        )
                        Text(
                            "Esta versão inclui gravação de tela, microfone, áudio interno em Android 10+, controles flutuantes e recuperação de arquivos legíveis. O áudio interno depende de o aplicativo reproduzido permitir captura. Economia de bateria reduz a gravação para no máximo 720p/30 FPS.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
    }

    private fun loadSavedVideos(): List<GalleryVideo> {
        val videos = mutableListOf<GalleryVideo>()
        val projection = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE)
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ? OR ${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("coldclip%", "ColdClipador%")
        contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, args, "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            while (cursor.moveToNext()) {
                val uri = android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idIndex))
                val sizeMb = cursor.getLong(sizeIndex).coerceAtLeast(0L) / (1024.0 * 1024.0)
                videos.add(GalleryVideo(uri, cursor.getString(nameIndex) ?: "Vídeo", String.format(java.util.Locale.getDefault(), "%.1f MB", sizeMb)))
            }
        }
        return videos
    }

    private fun recoverLastSessionIfPossible() {
        val state = getSharedPreferences("recording", Context.MODE_PRIVATE)
        if (!state.getBoolean("recording_was_active", false)) return
        val path = state.getString("last_output_path", null)
        val file = path?.let { File(it) }
        var recovered = false
        if (file != null && file.exists() && file.length() > 0L) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                recovered = extractor.trackCount > 0
                if (recovered) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, "coldclip_recuperado_${System.currentTimeMillis()}.mp4")
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Cold-clipador")
                    }
                    val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    val output = uri?.let { contentResolver.openOutputStream(it) }
                    if (output == null) recovered = false
                    else output.use { stream -> FileInputStream(file).use { input -> input.copyTo(stream) } }
                    if (recovered) file.delete()
                }
            } catch (_: Exception) {
                recovered = false
            } finally {
                extractor.release()
            }
        }
        state.edit().putBoolean("recording_was_active", false).apply()
        Toast.makeText(this, if (recovered) "Uma gravação interrompida foi recuperada na galeria." else "Uma gravação foi interrompida. O arquivo temporário foi preservado, mas pode estar incompleto.", Toast.LENGTH_LONG).show()
    }

    // Confere o controle remoto antes de solicitar a captura de tela.
    private var supabaseCheckInProgress = false
    private fun startCaptureWithPermissions() {
        if (supabaseCheckInProgress) return
        supabaseCheckInProgress = true
        Thread {
            val active = SupabaseAppControl.isAppActive(this)
            runOnUiThread {
                supabaseCheckInProgress = false
                if (active != true) {
                    Toast.makeText(
                        this,
                        "Gravador bloqueado: verifique o status Active no Supabase e a conexão.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@runOnUiThread
                }
                if (requestedAudio != RecorderService.AUDIO_NONE &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    requestOverlayPermission()
                }
            }
        }.start()
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            overlayPermissionLauncher.launch(intent)
        } else launchScreenCapture()
    }

    private fun launchScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun sendRecorderAction(action: String) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
    }

    private fun resolutionHeight(value: String): Int = when (value) {
        "480p" -> 480
        "1080p" -> 1080
        else -> 720
    }

    private fun findAvcEncoder(height: Int, fps: Int): String {
        return try {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
            val scale = height.toFloat() / metrics.heightPixels.toFloat()
            val width = ((metrics.widthPixels * scale).toInt() / 2) * 2
            val evenHeight = (height / 2) * 2
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val supported = list.codecInfos.firstOrNull { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
                    try {
                        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
                        caps.areSizeAndRateSupported(width.coerceAtLeast(2), evenHeight.coerceAtLeast(2), fps.toDouble())
                    } catch (_: Exception) { false }
            }
            if (supported == null) "Codec H.264 não confirmado para esta configuração"
            else "H.264 disponível para a resolução e FPS selecionados"
        } catch (_: Exception) {
            "Não foi possível consultar o codec H.264"
        }
    }
}


private data class GalleryVideo(val uri: Uri, val name: String, val sizeLabel: String)

@Composable
private fun NeonChoiceCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    val purple = Color(0xFFB026FF)
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) Color(0xFF210039) else Color(0xFF11101B),
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) purple else Color(0xFF625A78)),
        shadowElevation = if (selected) 8.dp else 1.dp
    ) {
        Column(
            modifier = Modifier.padding(if (compact) 8.dp else 12.dp),
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(title, color = if (selected) Color(0xFFD76BFF) else Color.White,
                fontWeight = FontWeight.ExtraBold,
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
            Text(subtitle, color = if (selected) Color(0xFFE5B8FF) else Color(0xFFB8B1C9),
                style = MaterialTheme.typography.labelSmall)
            if (selected) Text("✓ Selecionado", color = Color(0xFFD76BFF), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.padding(top = 12.dp))
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}