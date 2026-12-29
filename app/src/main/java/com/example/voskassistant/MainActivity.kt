package com.example.voskassistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var toggleButton: MaterialButton
    private lateinit var statusText: TextView

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
            if (micGranted) {
                startAssistantService()
            } else {
                statusText.text = "Microphone permission is required to start."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        toggleButton = findViewById(R.id.toggleButton)
        statusText = findViewById(R.id.statusText)

        toggleButton.setOnClickListener {
            if (VoskForegroundService.isRunning.value) {
                stopAssistantService()
            } else {
                requestPermissionsAndStart()
            }
        }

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
            }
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
