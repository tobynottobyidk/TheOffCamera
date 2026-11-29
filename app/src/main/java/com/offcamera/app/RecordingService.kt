package com.offcamera.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that records video with CameraX.
 * It keeps running when the screen is off. Every SEGMENT_MS a new file is started.
 */
class RecordingService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.offcamera.app.START"
        const val ACTION_UPDATE = "com.offcamera.app.UPDATE"
        const val ACTION_SWITCH_CAMERA = "com.offcamera.app.SWITCH_CAMERA"
        const val ACTION_STOP = "com.offcamera.app.STOP"

        const val EXTRA_FRONT = "front"
        const val EXTRA_FHD = "fhd"
        const val EXTRA_AUDIO = "audio"

        private const val TAG = "OffCamera"
        private const val CHANNEL_ID = "recording"
        private const val ALERT_CHANNEL_ID = "alerts"
        private const val NOTIF_ID = 1
        private const val SEGMENT_MS = 10 * 60 * 1000L

        // Shared with the activity so the screen can show the real state.
        @Volatile var isRunning = false
        @Volatile var useFront = false
        @Volatile var useFhd = true
        @Volatile var useAudio = true
    }

    private val handler = Handler(Looper.getMainLooper())
    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var orientationListener: OrientationEventListener? = null
    private var lastRotation = Surface.ROTATION_0
    private var stopRequested = false
    private var rebindRequested = false

    override fun onCreate() {
        super.onCreate()
        createChannels()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OffCamera::Recording").apply {
            setReferenceCounted(false)
        }

        // Remember how the phone is held, so videos are not sideways.
        orientationListener = object : OrientationEventListener(this@RecordingService) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
                lastRotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        val i = intent
        if (i == null) {
            if (!isRunning) stopSelf()
            return START_NOT_STICKY
        }

        when (i.action) {
            ACTION_START -> {
                useFront = i.getBooleanExtra(EXTRA_FRONT, false)
                useFhd = i.getBooleanExtra(EXTRA_FHD, true)
                useAudio = i.getBooleanExtra(EXTRA_AUDIO, true) &&
                    hasPermission(Manifest.permission.RECORD_AUDIO)
                if (!isRunning) beginSession()
            }

            ACTION_UPDATE -> {
                val front = i.getBooleanExtra(EXTRA_FRONT, useFront)
                val fhd = i.getBooleanExtra(EXTRA_FHD, useFhd)
                val audio = i.getBooleanExtra(EXTRA_AUDIO, useAudio) &&
                    hasPermission(Manifest.permission.RECORD_AUDIO)
                if (isRunning && (front != useFront || fhd != useFhd || audio != useAudio)) {
                    useFront = front
                    useFhd = fhd
                    useAudio = audio
                    applyChange()
                }
            }

            ACTION_SWITCH_CAMERA -> {
                if (isRunning) {
                    useFront = !useFront
                    applyChange()
                }
            }

            ACTION_STOP -> {
                if (isRunning) stopSession() else stopSelf()
            }

            else -> if (!isRunning) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- session

    private fun beginSession() {
        isRunning = true
        stopRequested = false
        rebindRequested = false

        try {
            promoteToForeground()
        } catch (e: Exception) {
            Log.e(TAG, "Could not start foreground service", e)
            isRunning = false
            stopSelf()
            return
        }

        wakeLock?.acquire()
        orientationListener?.let { if (it.canDetectOrientation()) it.enable() }
        bindAndRecord()
    }

    private fun promoteToForeground() {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (useAudio) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(NOTIF_ID, buildNotification(), type)
    }

    /** Called when camera / quality / sound changed while recording. */
    private fun applyChange() {
        try {
            promoteToForeground()
        } catch (e: Exception) {
            Log.w(TAG, "Could not refresh foreground type", e)
        }
        val r = recording
        if (r != null) {
            rebindRequested = true
            r.stop() // the Finalize event will rebind and start a new file
        } else {
            bindAndRecord()
        }
    }

    private fun stopSession() {
        if (stopRequested) return
        stopRequested = true
        val r = recording
        if (r != null) {
            r.stop()
            // Safety net in case the Finalize event never arrives.
            handler.postDelayed({ finishSession() }, 5000)
        } else {
            finishSession()
        }
    }

    private fun finishSession() {
        if (!isRunning) return
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        orientationListener?.disable()
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Log.w(TAG, "unbindAll failed", e)
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        finishSession()
        notifyError(message)
    }

    // ----------------------------------------------------------------- camera

    private fun bindAndRecord() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!isRunning || stopRequested) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider

                val selector = if (useFront) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                if (!provider.hasCamera(selector)) {
                    fail("This phone has no ${if (useFront) "front" else "rear"} camera")
                    return@addListener
                }

                val quality = if (useFhd) Quality.FHD else Quality.HD
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            quality,
                            FallbackStrategy.lowerQualityOrHigherThan(quality)
                        )
                    )
                    .build()
                val capture = VideoCapture.withOutput(recorder)

                provider.unbindAll()
                provider.bindToLifecycle(this, selector, capture)
                videoCapture = capture

                startSegment()
            } catch (e: Exception) {
                fail("Camera error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startSegment() {
        val capture = videoCapture ?: return
        if (!isRunning || stopRequested) return

        capture.setTargetRotation(lastRotation)

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_$stamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
            .setContentValues(values)
            .setDurationLimitMillis(SEGMENT_MS)
            .build()

        try {
            var pending = capture.output.prepareRecording(this, output)
            if (useAudio) pending = pending.withAudioEnabled()
            recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                onRecordEvent(event)
            }
            updateNotification()
        } catch (e: Exception) {
            fail("Could not start recording: ${e.message}")
        }
    }

    private fun onRecordEvent(event: VideoRecordEvent) {
        if (event !is VideoRecordEvent.Finalize) return
        recording = null

        val limitHit = event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
        Log.d(TAG, "Video file finished, error code = ${event.error}")

        when {
            stopRequested -> finishSession()

            rebindRequested -> {
                rebindRequested = false
                bindAndRecord()
            }

            // Normal end of a 10 minute part: start the next file right away.
            !event.hasError() || limitHit -> startSegment()

            else -> fail("Recording stopped unexpectedly (error ${event.error})")
        }
    }

    // ----------------------------------------------------------- notifications

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "Alerts", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun servicePendingIntent(action: String, code: Int): PendingIntent {
        val intent = Intent(this, RecordingService::class.java).setAction(action)
        return PendingIntent.getService(
            this, code, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun openAppPendingIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildNotification(): Notification {
        val camera = if (useFront) "Front" else "Rear"
        val res = if (useFhd) "1080p" else "720p"
        val sound = if (useAudio) "sound on" else "no sound"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Recording video")
            .setContentText("$camera camera, $res, $sound")
            .setContentIntent(openAppPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Switch camera", servicePendingIntent(ACTION_SWITCH_CAMERA, 2))
            .addAction(0, "Stop", servicePendingIntent(ACTION_STOP, 1))
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun notifyError(text: String) {
        val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Recording stopped")
            .setContentText(text)
            .setContentIntent(openAppPendingIntent())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1, n)
    }

    // ------------------------------------------------------------------- misc

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        isRunning = false
        orientationListener?.disable()
        recording?.stop()
        recording = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
