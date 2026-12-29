package com.example.voskassistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
                "I am right here in your pocket, bro! Tell me what you need."
            text.contains("time") -> {
                val formattedTime = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                "The current time is $formattedTime"
            }
            else -> "I heard you say $text"
        }

        Log.i(TAG, "Command=\"$text\" -> Response=\"$response\"")
        _statusText.value = response
        speakText(response, UTTERANCE_RESPONSE)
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

        const val ACTION_START = "com.example.voskassistant.ACTION_START"
        const val ACTION_STOP = "com.example.voskassistant.ACTION_STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _statusText = MutableStateFlow("Assistant is stopped")
        val statusText: StateFlow<String> = _statusText.asStateFlow()
    }
}
