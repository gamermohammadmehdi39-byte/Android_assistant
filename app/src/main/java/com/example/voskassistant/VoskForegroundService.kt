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
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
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
    private var listeningTimeoutJob: Job? = null

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var speechService: SpeechService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var assistantState: AssistantState = AssistantState.IDLE

    @Volatile
    private var isTtsReady: Boolean = false

    @Volatile
    private var isSpeaking: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LibVosk.setLogLevel(LogLevel.INFO)
        createNotificationChannel()
        initTextToSpeech()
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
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
            Log.e(TAG, "Unexpected error starting Vosk assistant", e)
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
                if (partial.contains(WAKE_WORD)) {
                    onWakeWordDetected()
                }
            }
            AssistantState.LISTENING -> {
                // Keep the 6-second window open while the user is actively speaking
                startListeningTimeout()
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
                if (text.contains(WAKE_WORD)) {
                    onWakeWordDetected()
                }
            }
            AssistantState.LISTENING -> {
                handleCommand(text)
            }
        }
    }

    private fun onWakeWordDetected() {
        if (isSpeaking || assistantState != AssistantState.IDLE) return

        Log.i(TAG, "Wake word \"$WAKE_WORD\" detected.")
        isSpeaking = true
        pauseMic()
        _statusText.value = "Wake word detected…"

        serviceScope.launch {
            playBeep()
            speakText("Yes bro?", UTTERANCE_WAKE)
        }
    }

    private fun handleCommand(text: String) {
        if (isSpeaking) return

        listeningTimeoutJob?.cancel()
        listeningTimeoutJob = null
        isSpeaking = true
        pauseMic()

        val response = when {
            text.contains("where are you") ->
                "I am right here in your pocket, bro! What do you need?"

            text.contains("flashlight on") || text.contains("torch on") ->
                setFlashlight(true)

            text.contains("flashlight off") || text.contains("torch off") ->
                setFlashlight(false)

            text.contains("open camera") ->
                openCamera()

            text.contains("set alarm") ->
                setAlarmFromCommand(text)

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

            else -> "I heard you say $text"
        }

        Log.i(TAG, "Command=\"$text\" -> Response=\"$response\"")
        _statusText.value = response
        speakText(response, UTTERANCE_RESPONSE)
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
                "Sorry bro, I couldn't find a flashlight on this device."
            } else {
                cameraManager.setTorchMode(cameraId, enabled)
                if (enabled) "Flashlight is on, bro." else "Turned off the flashlight."
            }
        } catch (e: CameraAccessException) {
            Log.e(TAG, "CameraAccessException while toggling flashlight", e)
            "Sorry bro, I couldn't control the flashlight right now."
        } catch (e: SecurityException) {
            Log.e(TAG, "Camera permission missing for flashlight", e)
            "Please allow camera permission to use the flashlight, bro."
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid camera ID for flashlight", e)
            "Sorry bro, the flashlight is unavailable."
        }
    }

    private fun openCamera(): String {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (safeStartActivity(intent)) {
            "Opening camera."
        } else {
            "Sorry bro, I couldn't open the camera."
        }
    }

    private fun openInstalledApp(rawAppName: String): String {
        if (rawAppName.isBlank()) {
            return "Sorry bro, which app should I open?"
        }

        if (rawAppName == "settings" || rawAppName == "setting") {
            val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return if (safeStartActivity(settingsIntent)) {
                "Opening settings."
            } else {
                "Sorry bro, I couldn't open settings."
            }
        }

        val normalizedQuery = normalizeAppText(rawAppName)
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val pm = packageManager
        val installedApps = pm.queryIntentActivities(launcherIntent, 0)

        val exactMatch = installedApps.firstOrNull { resolveInfo ->
            val label = resolveInfo.loadLabel(pm).toString()
            normalizeAppText(label) == normalizedQuery
        }

        val partialMatch = exactMatch ?: installedApps.firstOrNull { resolveInfo ->
            val normalizedLabel = normalizeAppText(resolveInfo.loadLabel(pm).toString())
            normalizedLabel.contains(normalizedQuery) ||
                (normalizedQuery.length >= 3 && normalizedQuery.contains(normalizedLabel))
        }

        if (partialMatch == null) {
            return "Sorry bro, I couldn't find that app."
        }

        val launchIntent = pm.getLaunchIntentForPackage(partialMatch.activityInfo.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ?: return "Sorry bro, I couldn't find that app."

        return if (safeStartActivity(launchIntent)) {
            "Opening $rawAppName."
        } else {
            "Sorry bro, I couldn't find that app."
        }
    }

    private fun getBatteryStatus(): String {
        val batteryManager = getSystemService(BatteryManager::class.java)
        val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 0..100) {
            "Your battery is at $level percent, bro."
        } else {
            "Sorry bro, I couldn't read the battery level."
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
            "Opening settings."
        } else {
            val fallback = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (safeStartActivity(fallback)) "Opening settings." else "Sorry bro, I couldn't open Wi-Fi settings."
        }
    }

    private fun openBluetoothSettings(): String {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (safeStartActivity(intent)) {
            "Opening settings."
        } else {
            "Sorry bro, I couldn't open Bluetooth settings."
        }
    }

    private fun setAlarmFromCommand(text: String): String {
        val parsed = parseAlarmTime(text)
            ?: return "Sorry bro, I didn't catch the alarm time."

        val (hour, minute) = parsed
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return if (safeStartActivity(intent)) {
            "Alarm set, bro."
        } else {
            "Sorry bro, I couldn't set the alarm."
        }
    }

    private fun parseAlarmTime(text: String): Pair<Int, Int>? {
        val afterFor = when {
            text.contains(" for ") -> text.substringAfter(" for ").trim()
            else -> text.substringAfter("set alarm").trim()
        }

        val isPm = Regex("\\b(pm|p\\s+m|evening|night|afternoon)\\b").containsMatchIn(afterFor)
        val isAm = Regex("\\b(am|a\\s+m|morning)\\b").containsMatchIn(afterFor)

        val cleaned = afterFor
            .replace(Regex("\\b(o'clock|oclock|clock|am|pm|a\\s+m|p\\s+m|in|the|morning|evening|night|afternoon)\\b"), " ")
            .replace(":", " ")
            .trim()

        val tokens = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        val numbers = mutableListOf<Int>()
        var i = 0
        while (i < tokens.size) {
            val digit = tokens[i].toIntOrNull()
            if (digit != null) {
                numbers.add(digit)
                i++
                continue
            }

            val wordVal = NUMBER_WORDS[tokens[i]]
            if (wordVal != null) {
                // Combine tens + ones like "twenty five" or "forty five"
                if (wordVal in listOf(20, 30, 40, 50) && i + 1 < tokens.size) {
                    val ones = NUMBER_WORDS[tokens[i + 1]]
                    if (ones != null && ones in 1..9) {
                        numbers.add(wordVal + ones)
                        i += 2
                        continue
                    }
                }
                numbers.add(wordVal)
            }
            i++
        }

        if (numbers.isEmpty()) return null

        var hour = numbers[0]
        val minute = if (numbers.size >= 2 && numbers[1] in 0..59) numbers[1] else 0

        if (isPm && hour in 1..11) {
            hour += 12
        } else if (isAm && hour == 12) {
            hour = 0
        }

        if (hour !in 0..23) return null
        return hour to minute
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
                    _statusText.value = "Listening for command…"
                    resumeMic(resetRecognizer = true)
                    startListeningTimeout()
                }
                else -> {
                    listeningTimeoutJob?.cancel()
                    listeningTimeoutJob = null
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
        listeningTimeoutJob?.cancel()
        listeningTimeoutJob = null

        initJob?.cancel()
        initJob = null

        isTtsReady = false
        isSpeaking = false
        assistantState = AssistantState.IDLE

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

        private const val WAKE_WORD = "hey bro"
        private const val IDLE_STATUS = "Listening offline for \"hey bro\"…"
        private const val LISTENING_TIMEOUT_MS = 6000L
        private const val BEEP_DURATION_MS = 150
        private const val UTTERANCE_WAKE = "utterance_wake"
        private const val UTTERANCE_RESPONSE = "utterance_response"

        private val NUMBER_WORDS = mapOf(
            "zero" to 0,
            "oh" to 0,
            "one" to 1,
            "two" to 2,
            "to" to 2,
            "too" to 2,
            "three" to 3,
            "four" to 4,
            "five" to 5,
            "six" to 6,
            "seven" to 7,
            "eight" to 8,
            "nine" to 9,
            "ten" to 10,
            "eleven" to 11,
            "twelve" to 12,
            "thirteen" to 13,
            "fourteen" to 14,
            "fifteen" to 15,
            "sixteen" to 16,
            "seventeen" to 17,
            "eighteen" to 18,
            "nineteen" to 19,
            "twenty" to 20,
            "thirty" to 30,
            "forty" to 40,
            "fifty" to 50
        )

        const val ACTION_START = "com.example.voskassistant.ACTION_START"
        const val ACTION_STOP = "com.example.voskassistant.ACTION_STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _statusText = MutableStateFlow("Assistant is stopped")
        val statusText: StateFlow<String> = _statusText.asStateFlow()
    }
}
