package com.example.voskassistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class VoskForegroundService : Service(), RecognitionListener, TextToSpeech.OnInitListener {

    private enum class AssistantState {
        IDLE,
        LISTENING
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var initJob: Job? = null
    private var llmInitJob: Job? = null
    private var listeningTimeoutJob: Job? = null
    private var partialStableJob: Job? = null

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var speechService: SpeechService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null
    private var llmInference: LlmInference? = null

    @Volatile
    private var assistantState: AssistantState = AssistantState.IDLE

    @Volatile
    private var isTtsReady: Boolean = false

    @Volatile
    private var isSpeaking: Boolean = false

    @Volatile
    private var isTorchOn: Boolean = false

    @Volatile
    private var lastCommandTimeMs: Long = 0L

    @Volatile
    private var lastPartialText: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LibVosk.setLogLevel(LogLevel.INFO)
        createNotificationChannel()
        initTextToSpeech()
        loadLlmModelAsync()
    }

    private fun initTextToSpeech() {
        tts = TextToSpeech(applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            Log.e(TAG, "TextToSpeech initialization failed with status=$status")
            isTtsReady = false
            return
        }

        val engine = tts ?: return
        var result = engine.setLanguage(Locale("en", "IN"))
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            result = engine.setLanguage(Locale.ENGLISH)
        }

        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.e(TAG, "English TTS language is not supported on this device.")
            isTtsReady = false
            return
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                Log.d(TAG, "TTS started: $utteranceId")
                pauseMic()
            }

            override fun onDone(utteranceId: String?) {
                Log.d(TAG, "TTS done: $utteranceId")
                onSpeechFinished(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                Log.e(TAG, "TTS error: $utteranceId")
                onSpeechFinished(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                Log.e(TAG, "TTS error: $utteranceId code=$errorCode")
                onSpeechFinished(utteranceId)
            }
        })

        isTtsReady = true
        Log.i(TAG, "TextToSpeech initialized with English locale.")
    }

    private fun loadLlmModelAsync() {
        llmInitJob?.cancel()
        llmInitJob = serviceScope.launch {
            val modelFile = File(filesDir, LLM_MODEL_FILENAME)
            if (!modelFile.exists() || modelFile.length() == 0L) {
                Log.i(TAG, "No offline LLM model found at ${modelFile.absolutePath}")
                _aiBrainReady.value = false
                return@launch
            }

            try {
                llmInference?.close()
                llmInference = null

                val options = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(modelFile.absolutePath)
                    .setMaxTokens(256)
                    .build()

                llmInference = LlmInference.createFromOptions(applicationContext, options)
                _aiBrainReady.value = true
                Log.i(TAG, "Offline MediaPipe LLM loaded from ${modelFile.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize MediaPipe LlmInference", e)
                llmInference = null
                _aiBrainReady.value = false
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_MODEL -> {
                loadLlmModelAsync()
                return START_STICKY
            }
        }

        if (!hasRecordAudioPermission()) {
            Log.e(TAG, "RECORD_AUDIO permission not granted; stopping service.")
            _statusText.value = "Missing microphone permission"
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundWithMicrophoneType()
        _isRunning.value = true

        if (initJob == null && speechService == null) {
            acquireWakeLock()
            _statusText.value = "Loading offline model ($MODEL_ASSET_PATH)..."
            initJob = serviceScope.launch {
                initAndStartListening()
            }
        }

        return START_STICKY
    }

    private suspend fun initAndStartListening() {
        try {
            val assetEntries = assets.list(MODEL_ASSET_PATH).orEmpty()
            if (!assetEntries.contains("uuid")) {
                val message = "Model not found in assets/$MODEL_ASSET_PATH (missing uuid file)"
                Log.e(TAG, message)
                _statusText.value = message
                withContext(Dispatchers.Main) { stopSelf() }
                return
            }

            val loadedModel = unpackModel(MODEL_ASSET_PATH, MODEL_TARGET_DIR)
            model = loadedModel

            val voskRecognizer = Recognizer(loadedModel, SAMPLE_RATE)
            recognizer = voskRecognizer

            val service = SpeechService(voskRecognizer, SAMPLE_RATE)
            speechService = service

            // SpeechService captures microphone audio via AudioRecord on its own background thread
            val started = service.startListening(this@VoskForegroundService)
            if (started) {
                assistantState = AssistantState.IDLE
                Log.i(TAG, "Vosk SpeechService started listening at ${SAMPLE_RATE.toInt()} Hz.")
                _statusText.value = IDLE_STATUS
            } else {
                Log.e(TAG, "SpeechService failed to start listening.")
                _statusText.value = "Failed to start microphone listener"
                withContext(Dispatchers.Main) { stopSelf() }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to initialize Vosk model or recognizer", e)
            _statusText.value = "Error: ${e.message ?: "model init failed"}"
            withContext(Dispatchers.Main) { stopSelf() }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error starting Hola Amigo assistant", e)
            _statusText.value = "Error: ${e.message ?: "unexpected failure"}"
            withContext(Dispatchers.Main) { stopSelf() }
        }
    }

    private suspend fun unpackModel(sourcePath: String, targetDir: String): Model =
        suspendCancellableCoroutine { cont ->
            StorageService.unpack(
                applicationContext,
                sourcePath,
                targetDir,
                { unpackedModel ->
                    if (cont.isActive) {
                        cont.resume(unpackedModel)
                    } else {
                        unpackedModel.close()
                    }
                },
                { exception ->
                    if (cont.isActive) {
                        cont.resumeWithException(exception)
                    }
                }
            )
        }

    override fun onPartialResult(hypothesis: String?) {
        if (isSpeaking) return
        val partial = extractText(hypothesis, "partial")
        if (partial.isEmpty()) return

        Log.d(TAG, "Partial [$assistantState]: $partial")
        when (assistantState) {
            AssistantState.IDLE -> {
                if (isWakeWordMatch(partial)) {
                    onWakeWordDetected()
                }
            }
            AssistantState.LISTENING -> {
                // Keep the 7-second window open while the user is actively speaking
                startListeningTimeout()

                if (partial != lastPartialText) {
                    lastPartialText = partial
                    partialStableJob?.cancel()
                    partialStableJob = serviceScope.launch {
                        delay(STABLE_PARTIAL_DELAY_MS)
                        if (assistantState == AssistantState.LISTENING &&
                            !isSpeaking &&
                            lastPartialText == partial
                        ) {
                            Log.i(TAG, "Stable partial command: $partial")
                            handleCommand(partial)
                        }
                    }
                }
            }
        }
    }

    override fun onResult(hypothesis: String?) {
        if (isSpeaking) return
        val text = extractText(hypothesis, "text")
        if (text.isEmpty()) return

        Log.i(TAG, "Result [$assistantState]: $text")
        handleFinalText(text)
    }

    override fun onFinalResult(hypothesis: String?) {
        if (isSpeaking) return
        val text = extractText(hypothesis, "text")
        if (text.isEmpty()) return

        Log.i(TAG, "Final [$assistantState]: $text")
        handleFinalText(text)
    }

    private fun handleFinalText(text: String) {
        when (assistantState) {
            AssistantState.IDLE -> {
                if (isWakeWordMatch(text)) {
                    onWakeWordDetected()
                }
            }
            AssistantState.LISTENING -> {
                partialStableJob?.cancel()
                partialStableJob = null
                lastPartialText = ""
                handleCommand(text)
            }
        }
    }

    private fun isWakeWordMatch(normalizedText: String): Boolean =
        WAKE_WORD_VARIANTS.any { variant -> normalizedText.contains(variant) }

    private fun onWakeWordDetected() {
        if (isSpeaking || assistantState != AssistantState.IDLE) return

        Log.i(TAG, "Wake word detected.")
        isSpeaking = true
        pauseMic()
        _statusText.value = "Wake word detected…"

        serviceScope.launch {
            playBeep()
            speakText("Sí amigo! What do you need?", UTTERANCE_WAKE)
        }
    }

    private fun handleCommand(rawText: String) {
        val text = rawText.trim().lowercase(Locale.ROOT)
        if (text.isEmpty() || isSpeaking || assistantState != AssistantState.LISTENING) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastCommandTimeMs < COMMAND_COOLDOWN_MS) {
            Log.d(TAG, "Ignoring command during cooldown: $text")
            return
        }
        lastCommandTimeMs = now

        partialStableJob?.cancel()
        partialStableJob = null
        lastPartialText = ""

        listeningTimeoutJob?.cancel()
        listeningTimeoutJob = null
        isSpeaking = true
        pauseMic()

        // Priority 1: Instant Offline Device Actions
        val deviceActionResponse = matchDeviceAction(text)
        if (deviceActionResponse != null) {
            Log.i(TAG, "Device action \"$text\" -> \"$deviceActionResponse\"")
            _statusText.value = deviceActionResponse
            speakText(deviceActionResponse, UTTERANCE_RESPONSE)
            return
        }

        // Priority 2: Offline AI Brain Answers (MediaPipe LlmInference)
        _statusText.value = "Thinking…"
        serviceScope.launch {
            val aiResponse = askOfflineBrain(text)
            Log.i(TAG, "AI Brain \"$text\" -> \"$aiResponse\"")
            _statusText.value = aiResponse
            speakText(aiResponse, UTTERANCE_RESPONSE)
        }
    }

    private fun matchDeviceAction(text: String): String? {
        val hasLightWord = text.contains("flashlight") ||
            text.contains("flash light") ||
            text.contains("torch") ||
            text.contains("light")

        val hasOnWord = Regex("\\b(on|start|open)\\b").containsMatchIn(text)
        val hasOffWord = Regex("\\b(off|of|stop|close)\\b").containsMatchIn(text)

        return when {
            text.contains("where are you") ->
                "I am right here in your pocket, amigo! Ready when you are."

            hasLightWord && hasOnWord ->
                setFlashlight(true)

            (hasLightWord && hasOffWord) ||
                (isTorchOn && (text == "off" || text == "turn off" || text.contains("turn off"))) ->
                setFlashlight(false)

            text.contains("open camera") || text.contains("camera") ->
                openCamera()

            text.contains("battery") ->
                getBatteryStatus()

            text.contains("wifi") || text.contains("wi fi") || text.contains("wi-fi") ->
                openWifiSettings()

            text.contains("bluetooth") ->
                openBluetoothSettings()

            text.contains("time") -> {
                val formattedTime = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                "The current time is $formattedTime"
            }

            text.contains("date") -> {
                val formattedDate = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
                "Today is $formattedDate"
            }

            text.startsWith("open ") -> {
                val appName = text.removePrefix("open ").trim()
                openInstalledApp(appName)
            }

            text.contains(" open ") -> {
                val appName = text.substringAfter(" open ").trim()
                openInstalledApp(appName)
            }

            else -> null
        }
    }

    private suspend fun askOfflineBrain(spokenText: String): String = withContext(Dispatchers.IO) {
        val engine = llmInference
        if (engine == null) {
            return@withContext "My AI brain file isn't loaded yet, amigo. Open the app and select a model file."
        }

        return@withContext try {
            val prompt =
                "You are Amigo, a helpful, witty Siri-like offline voice assistant. " +
                    "Reply in 1 to 2 short spoken sentences without markdown or emojis. " +
                    "User: $spokenText\nAssistant:"
            val rawReply = engine.generateResponse(prompt).orEmpty()
            val cleaned = rawReply
                .replace(Regex("[*`#_]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isNotEmpty()) cleaned else "Sorry amigo, I didn't catch a response."
        } catch (e: Exception) {
            Log.e(TAG, "Offline LLM inference failed", e)
            "Sorry amigo, my offline brain ran into an error."
        }
    }

    private fun setFlashlight(enabled: Boolean): String {
        val cameraManager = getSystemService(CameraManager::class.java)
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }

            if (cameraId == null) {
                "Sorry amigo, I couldn't find a flashlight on this device."
            } else {
                cameraManager.setTorchMode(cameraId, enabled)
                isTorchOn = enabled
                if (enabled) "Flashlight is on, amigo." else "Turned off the flashlight."
            }
        } catch (e: CameraAccessException) {
            Log.e(TAG, "CameraAccessException while toggling flashlight", e)
            "Sorry amigo, I couldn't control the flashlight right now."
        } catch (e: SecurityException) {
            Log.e(TAG, "Camera permission missing for flashlight", e)
            "Please allow camera permission to use the flashlight, amigo."
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid camera ID for flashlight", e)
            "Sorry amigo, the flashlight is unavailable."
        }
    }

    private fun openCamera(): String {
        val backgroundFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP

        val stillCameraIntent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
            addFlags(backgroundFlags)
        }
        val captureFallbackIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            addFlags(backgroundFlags)
        }

        return if (safeStartActivity(stillCameraIntent) || safeStartActivity(captureFallbackIntent)) {
            "Opening camera."
        } else {
            "Sorry amigo, I couldn't open the camera."
        }
    }

    private fun openInstalledApp(rawAppName: String): String {
        if (rawAppName.isBlank()) {
            return "Sorry amigo, which app should I open?"
        }

        if (rawAppName == "settings" || rawAppName == "setting") {
            val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return if (safeStartActivity(settingsIntent)) {
                "Opening settings."
            } else {
                "Sorry amigo, I couldn't open settings."
            }
        }

        val normalizedQuery = normalizeAppText(rawAppName).let { normalized ->
            when (normalized) {
                "whatsup" -> "whatsapp"
                else -> normalized
            }
        }

        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val pm = packageManager
        val installedApps = pm.queryIntentActivities(launcherIntent, 0)

        val exactMatch = installedApps.firstOrNull { resolveInfo ->
            normalizeAppText(resolveInfo.loadLabel(pm).toString()) == normalizedQuery
        }

        val partialMatch = exactMatch ?: installedApps.firstOrNull { resolveInfo ->
            val normalizedLabel = normalizeAppText(resolveInfo.loadLabel(pm).toString())
            normalizedLabel.contains(normalizedQuery) ||
                (normalizedQuery.length >= 3 && normalizedQuery.contains(normalizedLabel))
        }

        if (partialMatch == null) {
            return "Sorry amigo, I couldn't find that app."
        }

        val launchIntent = pm.getLaunchIntentForPackage(partialMatch.activityInfo.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ?: return "Sorry amigo, I couldn't find that app."

        return if (safeStartActivity(launchIntent)) {
            "Opening $rawAppName."
        } else {
            "Sorry amigo, I couldn't find that app."
        }
    }

    private fun getBatteryStatus(): String {
        val batteryManager = getSystemService(BatteryManager::class.java)
        val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 0..100) {
            "Your battery is at $level percent, amigo."
        } else {
            "Sorry amigo, I couldn't read the battery level."
        }
    }

    private fun openWifiSettings(): String {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return if (safeStartActivity(intent)) {
            "Opening Wi-Fi settings."
        } else {
            val fallback = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (safeStartActivity(fallback)) "Opening Wi-Fi settings." else "Sorry amigo, I couldn't open Wi-Fi settings."
        }
    }

    private fun openBluetoothSettings(): String {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (safeStartActivity(intent)) {
            "Opening Bluetooth settings."
        } else {
            "Sorry amigo, I couldn't open Bluetooth settings."
        }
    }

    private fun normalizeAppText(input: String): String =
        input.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    private fun safeStartActivity(intent: Intent): Boolean =
        try {
            startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.e(TAG, "No activity found for intent: $intent", e)
            false
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException starting intent: $intent", e)
            false
        }

    private fun speakText(text: String, utteranceId: String) {
        val engine = tts
        if (!isTtsReady || engine == null) {
            Log.w(TAG, "TTS not ready; skipping speech for utterance=$utteranceId")
            onSpeechFinished(utteranceId)
            return
        }

        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            Log.e(TAG, "TTS speak() failed for utterance=$utteranceId")
            onSpeechFinished(utteranceId)
        }
    }

    private fun onSpeechFinished(utteranceId: String?) {
        serviceScope.launch {
            isSpeaking = false
            when (utteranceId) {
                UTTERANCE_WAKE -> {
                    assistantState = AssistantState.LISTENING
                    lastPartialText = ""
                    _statusText.value = "Listening for command…"
                    resumeMic(resetRecognizer = true)
                    startListeningTimeout()
                }
                else -> {
                    listeningTimeoutJob?.cancel()
                    listeningTimeoutJob = null
                    partialStableJob?.cancel()
                    partialStableJob = null
                    lastPartialText = ""
                    assistantState = AssistantState.IDLE
                    _statusText.value = IDLE_STATUS
                    resumeMic(resetRecognizer = true)
                }
            }
        }
    }

    private fun startListeningTimeout() {
        listeningTimeoutJob?.cancel()
        listeningTimeoutJob = serviceScope.launch {
            delay(LISTENING_TIMEOUT_MS)
            if (assistantState == AssistantState.LISTENING && !isSpeaking) {
                Log.i(TAG, "Listening timeout reached; returning to IDLE.")
                partialStableJob?.cancel()
                partialStableJob = null
                lastPartialText = ""
                assistantState = AssistantState.IDLE
                _statusText.value = IDLE_STATUS
            }
        }
    }

    private suspend fun playBeep() {
        var toneGenerator: ToneGenerator? = null
        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            toneGenerator.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_DURATION_MS)
            delay(BEEP_DURATION_MS + 50L)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to play wake beep", e)
        } finally {
            toneGenerator?.release()
        }
    }

    private fun pauseMic() {
        speechService?.setPause(true)
    }

    private fun resumeMic(resetRecognizer: Boolean) {
        if (resetRecognizer) {
            speechService?.reset()
        }
        speechService?.setPause(false)
    }

    private fun extractText(hypothesis: String?, key: String): String {
        if (hypothesis.isNullOrBlank()) return ""
        return try {
            JSONObject(hypothesis).optString(key, "").trim().lowercase(Locale.ROOT)
        } catch (e: JSONException) {
            Log.w(TAG, "Failed to parse Vosk JSON: $hypothesis", e)
            ""
        }
    }

    override fun onError(exception: Exception?) {
        Log.e(TAG, "Vosk recognition error", exception)
        _statusText.value = "Error: ${exception?.message ?: "recognition failed"}"
    }

    override fun onTimeout() {
        Log.w(TAG, "Vosk recognition timed out; restarting listener.")
        if (!isSpeaking) {
            speechService?.startListening(this)
        }
    }

    override fun onDestroy() {
        partialStableJob?.cancel()
        partialStableJob = null

        listeningTimeoutJob?.cancel()
        listeningTimeoutJob = null

        llmInitJob?.cancel()
        llmInitJob = null

        initJob?.cancel()
        initJob = null

        isTtsReady = false
        isSpeaking = false
        assistantState = AssistantState.IDLE

        llmInference?.close()
        llmInference = null

        tts?.apply {
            stop()
            shutdown()
        }
        tts = null

        speechService?.apply {
            stop()
            shutdown()
        }
        speechService = null

        recognizer?.close()
        recognizer = null

        model?.close()
        model = null

        releaseWakeLock()
        serviceScope.cancel()

        _isRunning.value = false
        if (!_statusText.value.startsWith("Model not found") &&
            !_statusText.value.startsWith("Error:")
        ) {
            _statusText.value = getString(R.string.status_idle)
        }

        super.onDestroy()
    }

    private fun startForegroundWithMicrophoneType() {
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            foregroundType
        )
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoskForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_action_stop),
                stopIntent
            )
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG::WakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "VoskForegroundService"
        private const val CHANNEL_ID = "vosk_assistant_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MODEL_ASSET_PATH = "model-en-in"
        private const val MODEL_TARGET_DIR = "model"
        private const val SAMPLE_RATE = 16000.0f

        const val LLM_MODEL_FILENAME = "llm_model.task"

        private val WAKE_WORD_VARIANTS = listOf(
            "hola amigo",
            "ola amigo",
            "hola a me go",
            "hello amigo",
            "hola me go"
        )

        private const val IDLE_STATUS = "Say 'Hola Amigo' to activate"
        private const val LISTENING_TIMEOUT_MS = 7000L
        private const val STABLE_PARTIAL_DELAY_MS = 900L
        private const val COMMAND_COOLDOWN_MS = 1500L
        private const val BEEP_DURATION_MS = 150
        private const val UTTERANCE_WAKE = "utterance_wake"
        private const val UTTERANCE_RESPONSE = "utterance_response"

        const val ACTION_START = "com.example.voskassistant.ACTION_START"
        const val ACTION_STOP = "com.example.voskassistant.ACTION_STOP"
        const val ACTION_RELOAD_MODEL = "com.example.voskassistant.ACTION_RELOAD_MODEL"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _statusText = MutableStateFlow("Assistant is stopped")
        val statusText: StateFlow<String> = _statusText.asStateFlow()

        private val _aiBrainReady = MutableStateFlow(false)
        val aiBrainReady: StateFlow<Boolean> = _aiBrainReady.asStateFlow()

        fun setAiBrainReadyFlag(ready: Boolean) {
            _aiBrainReady.value = ready
        }
    }
}
