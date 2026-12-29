package com.example.voskassistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var aiBrainStatusText: TextView
    private lateinit var toggleButton: MaterialButton
    private lateinit var overlayButton: MaterialButton
    private lateinit var batteryButton: MaterialButton
    private lateinit var selectModelButton: MaterialButton

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
            if (micGranted) {
                startAssistantService()
            } else {
                statusText.text = "Microphone permission is required to start."
            }
        }

    private val modelPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                copySelectedModel(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        aiBrainStatusText = findViewById(R.id.aiBrainStatusText)
        toggleButton = findViewById(R.id.toggleButton)
        overlayButton = findViewById(R.id.overlayButton)
        batteryButton = findViewById(R.id.batteryButton)
        selectModelButton = findViewById(R.id.selectModelButton)

        toggleButton.setOnClickListener {
            if (VoskForegroundService.isRunning.value) {
                stopAssistantService()
            } else {
                requestPermissionsAndStart()
            }
        }

        overlayButton.setOnClickListener {
            requestOverlayPermission()
        }

        batteryButton.setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        selectModelButton.setOnClickListener {
            modelPickerLauncher.launch(arrayOf("*/*"))
        }

        updateModelStatusDisplay()
        refreshSystemPermissionButtons()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VoskForegroundService.isRunning.collect { running ->
                        toggleButton.text = getString(
                            if (running) R.string.stop_assistant else R.string.start_assistant
                        )
                    }
                }
                launch {
                    VoskForegroundService.statusText.collect { status ->
                        statusText.text = status
                    }
                }
                launch {
                    VoskForegroundService.aiBrainReady.collect { ready ->
                        if (selectModelButton.isEnabled) {
                            aiBrainStatusText.text = getString(
                                if (ready) R.string.ai_brain_ready else R.string.ai_brain_not_loaded
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemPermissionButtons()
        updateModelStatusDisplay()
    }

    private fun refreshSystemPermissionButtons() {
        val hasOverlay = Settings.canDrawOverlays(this)
        overlayButton.text = getString(
            if (hasOverlay) R.string.overlay_granted else R.string.grant_overlay_permission
        )
        overlayButton.isEnabled = !hasOverlay

        val pm = getSystemService(PowerManager::class.java)
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
        batteryButton.text = getString(
            if (ignoringBattery) R.string.battery_unrestricted else R.string.ignore_battery_optimization
        )
        batteryButton.isEnabled = !ignoringBattery
    }

    private fun updateModelStatusDisplay() {
        val modelFile = File(filesDir, VoskForegroundService.LLM_MODEL_FILENAME)
        val exists = modelFile.exists() && modelFile.length() > 0L
        VoskForegroundService.setAiBrainReadyFlag(exists)
        aiBrainStatusText.text = getString(
            if (exists) R.string.ai_brain_ready else R.string.ai_brain_not_loaded
        )
    }

    private fun copySelectedModel(uri: Uri) {
        selectModelButton.isEnabled = false
        aiBrainStatusText.text = getString(R.string.ai_brain_copying)

        lifecycleScope.launch {
            val success = withContext(Dispatchers.IO) {
                try {
                    val destFile = File(filesDir, VoskForegroundService.LLM_MODEL_FILENAME)
                    val tempFile = File(filesDir, "${VoskForegroundService.LLM_MODEL_FILENAME}.tmp")

                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tempFile).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    } ?: return@withContext false

                    if (destFile.exists()) {
                        destFile.delete()
                    }
                    tempFile.renameTo(destFile) && destFile.exists() && destFile.length() > 0L
                } catch (e: Exception) {
                    false
                }
            }

            selectModelButton.isEnabled = true
            VoskForegroundService.setAiBrainReadyFlag(success)
            aiBrainStatusText.text = getString(
                if (success) R.string.ai_brain_ready else R.string.ai_brain_not_loaded
            )

            if (success && VoskForegroundService.isRunning.value) {
                val reloadIntent = Intent(this@MainActivity, VoskForegroundService::class.java).apply {
                    action = VoskForegroundService.ACTION_RELOAD_MODEL
                }
                startService(reloadIntent)
            }
        }
    }

    private fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    private fun requestPermissionsAndStart() {
        val toRequest = mutableListOf<String>()
        if (!hasMicPermission()) {
            toRequest += Manifest.permission.RECORD_AUDIO
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            toRequest += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            toRequest += Manifest.permission.POST_NOTIFICATIONS
        }

        if (toRequest.isEmpty()) {
            startAssistantService()
        } else {
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun startAssistantService() {
        val intent = Intent(this, VoskForegroundService::class.java).apply {
            action = VoskForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopAssistantService() {
        val intent = Intent(this, VoskForegroundService::class.java).apply {
            action = VoskForegroundService.ACTION_STOP
        }
        startService(intent)
    }
}
