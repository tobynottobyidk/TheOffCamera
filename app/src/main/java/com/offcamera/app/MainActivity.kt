package com.offcamera.app

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var txtStatus: TextView
    private lateinit var btnToggle: Button
    private lateinit var btnBattery: Button
    private lateinit var groupCamera: RadioGroup
    private lateinit var groupQuality: RadioGroup
    private lateinit var rbRear: RadioButton
    private lateinit var rbFront: RadioButton
    private lateinit var rbFhd: RadioButton
    private lateinit var rbHd: RadioButton
    private lateinit var switchAudio: SwitchCompat

    private val handler = Handler(Looper.getMainLooper())
    private var syncing = false

    private val ticker = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 1000)
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (granted(Manifest.permission.CAMERA)) {
                if (switchAudio.isChecked && !granted(Manifest.permission.RECORD_AUDIO)) {
                    toast("Sound permission denied, recording without sound")
                }
                startRecording()
            } else {
                toast("Camera permission is required to record")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        txtStatus = findViewById(R.id.txtStatus)
        btnToggle = findViewById(R.id.btnToggle)
        btnBattery = findViewById(R.id.btnBattery)
        groupCamera = findViewById(R.id.groupCamera)
        groupQuality = findViewById(R.id.groupQuality)
        rbRear = findViewById(R.id.rbRear)
        rbFront = findViewById(R.id.rbFront)
        rbFhd = findViewById(R.id.rbFhd)
        rbHd = findViewById(R.id.rbHd)
        switchAudio = findViewById(R.id.switchAudio)

        applySettings(
            prefs.getBoolean("front", false),
            prefs.getBoolean("fhd", true),
            prefs.getBoolean("audio", true)
        )

        val changed = RadioGroup.OnCheckedChangeListener { _, _ -> onSettingsChanged() }
        groupCamera.setOnCheckedChangeListener(changed)
        groupQuality.setOnCheckedChangeListener(changed)
        switchAudio.setOnCheckedChangeListener { _, _ -> onSettingsChanged() }

        btnToggle.setOnClickListener {
            if (RecordingService.isRunning) stopRecording() else requestAndStart()
        }
        btnBattery.setOnClickListener { openBatterySettings() }
    }

    override fun onResume() {
        super.onResume()
        if (RecordingService.isRunning) {
            // Show what the service is really using (e.g. after "Switch camera" in the notification).
            applySettings(
                RecordingService.useFront,
                RecordingService.useFhd,
                RecordingService.useAudio
            )
        }
        refreshUi()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    private fun applySettings(front: Boolean, fhd: Boolean, audio: Boolean) {
        syncing = true
        if (front) rbFront.isChecked = true else rbRear.isChecked = true
        if (fhd) rbFhd.isChecked = true else rbHd.isChecked = true
        switchAudio.isChecked = audio
        syncing = false
    }

    private fun onSettingsChanged() {
        if (syncing) return
        prefs.edit()
            .putBoolean("front", rbFront.isChecked)
            .putBoolean("fhd", rbFhd.isChecked)
            .putBoolean("audio", switchAudio.isChecked)
            .apply()

        if (RecordingService.isRunning) {
            val intent = Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_UPDATE)
                .putExtra(RecordingService.EXTRA_FRONT, rbFront.isChecked)
                .putExtra(RecordingService.EXTRA_FHD, rbFhd.isChecked)
                .putExtra(RecordingService.EXTRA_AUDIO, switchAudio.isChecked)
            startService(intent)
        }
    }

    private fun requestAndStart() {
        val needed = mutableListOf<String>()
        if (!granted(Manifest.permission.CAMERA)) needed.add(Manifest.permission.CAMERA)
        if (switchAudio.isChecked && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            startRecording()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startRecording() {
        val intent = Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_START)
            .putExtra(RecordingService.EXTRA_FRONT, rbFront.isChecked)
            .putExtra(RecordingService.EXTRA_FHD, rbFhd.isChecked)
            .putExtra(RecordingService.EXTRA_AUDIO, switchAudio.isChecked)
        ContextCompat.startForegroundService(this, intent)
        txtStatus.text = "Starting..."
    }

    private fun stopRecording() {
        val intent = Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_STOP)
        startService(intent)
        txtStatus.text = "Stopping..."
    }

    private fun refreshUi() {
        val running = RecordingService.isRunning
        btnToggle.text = if (running) "Stop recording" else "Start recording"
        txtStatus.text = if (running) {
            "Recording. You can turn the screen off now."
        } else {
            "Not recording"
        }
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e2: Exception) {
                toast("Open Settings > Apps > The off Camera > Battery")
            }
        }
    }

    private fun granted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
