package com.emark.etag

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * User-started CCTV camera foreground service.
 *
 * The service owns CameraX's lifecycle and a silent local recording. It is
 * deliberately not sticky and never restarts itself after process death/reboot.
 * No microphone permission or audio source is requested.
 */
class CctvCameraService : LifecycleService() {
    private var recording: Recording? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraStarted = false
    private var stopRequested = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopCameraService()
            return START_NOT_STICKY
        }

        try {
            val type = if (Build.VERSION.SDK_INT >= 29) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification("Menyiapkan kamera CCTV…"), type)
        } catch (error: Exception) {
            updateState(false, "Foreground camera ditolak: ${error.localizedMessage ?: "izin tidak tersedia"}")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!cameraStarted) {
            stopRequested = false
            startCamera(startId)
        }
        return START_NOT_STICKY
    }

    private fun startCamera(startId: Int) {
        cameraStarted = true
        try {
            val future = ProcessCameraProvider.getInstance(applicationContext)
            future.addListener({
                if (stopRequested) {
                    finishCameraService("Pemantauan CCTV dihentikan sebelum kamera aktif.")
                    return@addListener
                }
                try {
                    val provider = future.get()
                    val recorderUseCase = Recorder.Builder()
                        .setQualitySelector(
                            QualitySelector.from(
                                Quality.HD,
                                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                            )
                        )
                        .build()
                    val video = VideoCapture.withOutput(recorderUseCase)
                    provider.unbindAll()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, video)
                    cameraProvider = provider

                    val directory = cctvDirectory()
                    if (!directory.exists() && !directory.mkdirs()) {
                        throw IllegalStateException("Folder CCTV tidak dapat dibuat.")
                    }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                    val file = File(directory, "CCTV_MONITOR_$stamp.mp4")
                    recording = video.output
                        .prepareRecording(this, FileOutputOptions.Builder(file).build())
                        .start(ContextCompat.getMainExecutor(this)) { event ->
                            when (event) {
                                is VideoRecordEvent.Start -> {
                                    updateState(true, "Pemantauan aktif • merekam lokal • audio nonaktif")
                                    updateNotification("Pemantauan aktif • rekaman lokal • audio nonaktif")
                                }
                                is VideoRecordEvent.Finalize -> {
                                    recording = null
                                    val finalStatus = if (event.hasError()) {
                                        file.delete()
                                        "Rekaman CCTV gagal (kode ${event.error})."
                                    } else {
                                        "Rekaman CCTV tersimpan: ${file.name}"
                                    }
                                    finishCameraService(finalStatus)
                                }
                            }
                        }
                } catch (error: Exception) {
                    stopCameraService("Kamera CCTV gagal dimulai: ${error.localizedMessage ?: "kesalahan kamera"}")
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (error: Exception) {
            stopCameraService("Tidak dapat menyiapkan kamera: ${error.localizedMessage ?: "kesalahan"}")
        }
    }

    private fun cctvDirectory(): File {
        val movies = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(filesDir, "Movies")
        return File(movies, "e-Tag/CCTV")
    }

    private fun stopCameraService(statusMessage: String = "Pemantauan CCTV dihentikan.") {
        stopRequested = true
        val activeRecording = recording
        if (activeRecording != null) {
            activeRecording.stop()
            return
        }
        finishCameraService(statusMessage)
    }

    private fun finishCameraService(statusMessage: String = "Pemantauan CCTV dihentikan.") {
        recording = null
        cameraProvider?.unbindAll()
        cameraProvider = null
        cameraStarted = false
        updateState(false, statusMessage)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateState(running: Boolean, message: String) {
        getSharedPreferences(STATE_PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_RUNNING, running)
            .putString(KEY_STATUS, message)
            .apply()
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).putExtra(KEY_RUNNING, running).putExtra(KEY_STATUS, message))
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun buildNotification(message: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, CctvCameraService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("e-Tag • CCTV Rumah")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Hentikan", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Pemantauan CCTV", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    override fun onDestroy() {
        recording?.stop()
        recording = null
        cameraProvider?.unbindAll()
        cameraProvider = null
        if (cameraStarted) {
            cameraStarted = false
            updateState(false, "Layanan CCTV terhenti.")
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    companion object {
        const val CHANNEL_ID = "etag_cctv_camera"
        const val NOTIFICATION_ID = 4208
        const val ACTION_STOP = "com.emark.etag.action.STOP_CCTV"
        const val ACTION_STATE = "com.emark.etag.action.CCTV_STATE"
        const val STATE_PREFS = "etag_cctv_state"
        const val KEY_RUNNING = "running"
        const val KEY_STATUS = "status"
    }
}
