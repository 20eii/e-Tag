package com.emark.etag.cctv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.emark.etag.MainActivity
import com.emark.etag.R
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Explicitly enabled, video-only remote CCTV standby.
 * Unlike CctvCameraService this service never creates a local recording.
 */
class CctvLiveStandbyService : LifecycleService() {
    private val signaling by lazy { CctvSignalingRepository() }
    private var requestListener: ListenerRegistration? = null
    private var presenceJob: Job? = null
    // Prevent repeated start intents from registering duplicate Firestore listeners
    // while ensureSignedIn() is still suspended.
    private var standbyStarting = false
    private var activeRequestId: String? = null
    private val pendingRequests = linkedMapOf<String, CctvSignalingRepository.ViewerRequest>()
    @Volatile private var activeCall: CctvCallController? = null
    @Volatile private var stopped = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopStandby()
            return START_NOT_STICKY
        }
        // A stop action wins over any later start delivered to this same instance.
        if (stopped) return START_NOT_STICKY

        try {
            val type = if (Build.VERSION.SDK_INT >= 29) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID,
                notification("Mengaktifkan CCTV remote…"), type)
            publishState(true, "Mengaktifkan CCTV remote…")
        } catch (error: Exception) {
            val message = "CCTV remote tidak dapat diaktifkan: ${error.localizedMessage ?: "izin kamera ditolak"}"
            publishState(false, message)
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(message))
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (requestListener == null && !standbyStarting) {
            standbyStarting = true
            startStandby(startId)
        }
        return START_NOT_STICKY
    }

    private fun startStandby(startId: Int) {
        lifecycleScope.launch {
            try {
                PairingRepository().ensureSignedIn()
                if (stopped) return@launch
                // Do not report standby as ready unless the viewer-visible presence write succeeds.
                signaling.publishCameraPresence(true)
                presenceJob?.cancel()
                presenceJob = lifecycleScope.launch {
                    while (!stopped) {
                        delay(20_000)
                        if (!stopped) {
                            runCatching { signaling.publishCameraPresence(true) }
                                .onFailure { error ->
                                    updateNotification(
                                        "CCTV aktif, tetapi status kamera gagal disinkronkan: ${error.localizedMessage ?: "periksa internet"}"
                                    )
                                }
                        }
                    }
                }
                requestListener = signaling.observeRequestsForCamera(
                    onError = { error ->
                        if (!stopped) {
                            updateNotification("CCTV siaga, tetapi gagal membaca permintaan viewer: $error")
                        }
                    }
                ) { requests ->
                    if (stopped) return@observeRequestsForCamera
                    // Keep the full pending snapshot. Requests that arrived while another
                    // viewer was connected must be picked up when that session ends.
                    pendingRequests.clear()
                    requests.forEach { request ->
                        if (request.id != activeRequestId) pendingRequests[request.id] = request
                    }
                    processNextRequest()
                }
                standbyStarting = false
                updateNotification("CCTV remote aktif • menunggu permintaan viewer")
            } catch (error: Exception) {
                standbyStarting = false
                presenceJob?.cancel()
                presenceJob = null
                signaling.publishCameraPresenceAsync(false)
                if (!stopped) {
                    val message = "CCTV remote gagal aktif: ${error.localizedMessage ?: "kesalahan"}"
                    publishState(false, message)
                    getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(message))
                    stopSelf(startId)
                }
            }
        }
    }

    private fun processNextRequest() {
        if (stopped || activeCall != null || activeRequestId != null) return
        val now = System.currentTimeMillis()
        pendingRequests.entries.removeAll { (_, item) ->
            item.expiresAtMillis?.let { it <= now } != false
        }
        val request = pendingRequests.values.firstOrNull() ?: return
        pendingRequests.remove(request.id)
        activeRequestId = request.id
        updateNotification("Permintaan viewer diterima • menyiapkan video…")

        lateinit var call: CctvCallController
        call = CctvCallController(
            context = this,
            repository = signaling,
            scope = lifecycleScope,
            onStatus = { message ->
                if (!stopped && activeCall === call) updateNotification(message)
            },
            onRemoteVideoTrack = { },
            onError = { message ->
                if (activeCall === call) {
                    if (!stopped) updateNotification("Koneksi CCTV gagal: $message")
                    activeCall = null
                    if (activeRequestId == request.id) activeRequestId = null
                    runCatching { signaling.removeCameraRequestAsync(request.id) }
                    lifecycleScope.launch {
                        kotlinx.coroutines.yield()
                        processNextRequest()
                    }
                }
            },
            onSessionEnded = {
                if (activeCall === call) {
                    activeCall = null
                    if (activeRequestId == request.id) activeRequestId = null
                    runCatching { signaling.removeCameraRequestAsync(request.id) }
                    if (!stopped) updateNotification("CCTV remote aktif • menunggu permintaan viewer")
                    processNextRequest()
                }
            }
        )
        activeCall = call
        call.startAsCamera(request.viewerUid) { sessionId ->
            lifecycleScope.launch {
                if (stopped || activeCall !== call) {
                    call.close(closeRemoteSession = true)
                    return@launch
                }
                runCatching { signaling.attachSessionToRequest(request.id, sessionId) }
                    .onSuccess {
                        if (stopped || activeCall !== call) {
                            call.close(closeRemoteSession = true)
                            return@onSuccess
                        }
                        updateNotification("CCTV remote siap • menunggu viewer")
                    }
                    .onFailure { error ->
                        if (!stopped) updateNotification("Permintaan CCTV gagal: ${error.localizedMessage ?: "kesalahan"}")
                        call.close(closeRemoteSession = true)
                        if (activeCall === call) activeCall = null
                        if (activeRequestId == request.id) activeRequestId = null
                        runCatching { signaling.removeCameraRequestAsync(request.id) }
                        processNextRequest()
                    }
            }
        }
    }

    /**
     * A stopped standby must not leave queued viewer requests behind. Otherwise
     * a later service start could accept an old request that the viewer has
     * already abandoned or is still waiting to time out.
     */
    private fun removeOutstandingRequests() {
        val requestIds = buildSet {
            activeRequestId?.let(::add)
            addAll(pendingRequests.keys)
        }
        requestIds.forEach { id ->
            runCatching { signaling.removeCameraRequestAsync(id) }
        }
        activeRequestId = null
        pendingRequests.clear()
    }

    private fun stopStandby() {
        if (stopped) return
        stopped = true
        standbyStarting = false
        presenceJob?.cancel()
        presenceJob = null
        signaling.publishCameraPresenceAsync(false)
        requestListener?.remove()
        requestListener = null
        activeCall?.close(closeRemoteSession = true)
        activeCall = null
        removeOutstandingRequests()
        publishState(false, "CCTV remote dihentikan.")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification(message: String) {
        // Ignore delayed coroutine/WebRTC callbacks after standby has been stopped.
        if (stopped) return
        publishState(true, message)
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(message))
    }

    private fun publishState(running: Boolean, message: String) {
        getSharedPreferences(STATE_PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_RUNNING, running)
            .putString(KEY_STATUS, message)
            .apply()
        sendBroadcast(
            Intent(ACTION_STATE)
                .setPackage(packageName)
                .putExtra(KEY_RUNNING, running)
                .putExtra(KEY_STATUS, message)
        )
    }

    private fun notification(message: String): Notification {
        val stop = PendingIntent.getService(this, 0,
            Intent(this, CctvLiveStandbyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 1, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("e-Tag • CCTV Remote")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "Hentikan", stop)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "CCTV Remote", NotificationManager.IMPORTANCE_LOW))
            }
        }
    }

    override fun onDestroy() {
        stopped = true
        standbyStarting = false
        presenceJob?.cancel()
        presenceJob = null
        signaling.publishCameraPresenceAsync(false)
        requestListener?.remove()
        requestListener = null
        activeCall?.close(closeRemoteSession = true)
        activeCall = null
        removeOutstandingRequests()
        publishState(false, "Layanan CCTV remote terhenti.")
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "etag_cctv_remote"
        const val NOTIFICATION_ID = 4210
        const val ACTION_STOP = "com.emark.etag.action.STOP_CCTV_REMOTE"
        const val ACTION_STATE = "com.emark.etag.action.CCTV_REMOTE_STATE"
        const val STATE_PREFS = "etag_cctv_remote_state"
        const val KEY_RUNNING = "running"
        const val KEY_STATUS = "status"
    }
}
