package com.emark.etag

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.emark.etag.cctv.CctvCallController
import com.emark.etag.cctv.CctvSignalingRepository
import com.emark.etag.cctv.PairingRepository
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicReference

private val ViewerPanelBg = Color(0xFF0B1422)
private val ViewerPanelAccent = Color(0xFF45D6E8)
private val ViewerPanelMuted = Color(0xFF91A0B8)

/** Viewer-side remote CCTV flow. It never requests camera or microphone permission. */
@Composable
fun CctvViewerPanel(cameras: List<PairingRepository.PairedCamera>) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val connectivity = remember(context) {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    val signaling = remember { CctvSignalingRepository() }
    var renderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    var requestId by remember { mutableStateOf<String?>(null) }
    var requestListener by remember { mutableStateOf<ListenerRegistration?>(null) }
    var call by remember { mutableStateOf<CctvCallController?>(null) }
    var remoteTrack by remember { mutableStateOf<VideoTrack?>(null) }
    var status by remember { mutableStateOf("Memeriksa status kamera tertaut…") }
    val cameraOnline = remember { mutableStateMapOf<String, Boolean?>() }
    val cameraHeartbeatAt = remember { mutableStateMapOf<String, Long>() }
    var busy by remember { mutableStateOf(false) }
    var selectedOwnerUid by remember { mutableStateOf<String?>(null) }
    var retryArmed by remember { mutableStateOf(false) }
    var retryJob by remember { mutableStateOf<Job?>(null) }
    var requestTimeoutJob by remember { mutableStateOf<Job?>(null) }
    // Invalidates in-flight requestCamera() calls when the user stops or replaces an attempt.
    var requestGeneration by remember { mutableStateOf(0) }

    val latestCall by rememberUpdatedState(call)
    val latestRenderer by rememberUpdatedState(renderer)
    val latestRemoteTrack by rememberUpdatedState(remoteTrack)
    val latestRequestListener by rememberUpdatedState(requestListener)
    val latestRequestId by rememberUpdatedState(requestId)
    val latestSignaling by rememberUpdatedState(signaling)
    val releasedRenderers = remember {
        java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SurfaceViewRenderer, Boolean>())
    }
    fun releaseRendererSafely(view: SurfaceViewRenderer?) {
        if (view == null) return
        val shouldRelease = synchronized(releasedRenderers) { releasedRenderers.add(view) }
        if (shouldRelease) runCatching { view.release() }
    }
    fun clearCurrentAttempt(closeRemote: Boolean) {
        requestListener?.remove()
        requestListener = null
        val activeRenderer = renderer
        val activeTrack = remoteTrack
        val activeCall = call
        if (activeCall != null) {
            activeCall.close(closeRemoteSession = closeRemote)
        } else {
            if (activeTrack != null && activeRenderer != null) {
                runCatching { activeTrack.removeSink(activeRenderer) }
            }
            releaseRendererSafely(activeRenderer)
        }
        renderer = null
        call = null
        remoteTrack = null
        requestId = null
        busy = false
    }

    // Failed attempts never loop silently. The user retries with one explicit tap.
    var scheduleRetry: () -> Unit = { retryArmed = false }

    fun cancelLateRequest(id: String) {
        runCatching {
            signaling.cancelViewerRequestAsync(id).addOnSuccessListener { result ->
                if (result.status == "accepted" && !result.sessionId.isNullOrBlank()) {
                    runCatching { signaling.closeSessionAsync(result.sessionId) }
                }
            }
        }
    }

    fun startRequest(ownerUid: String) {
        if (busy || call != null || requestId != null) return
        val attemptGeneration = requestGeneration
        selectedOwnerUid = ownerUid
        busy = true
        status = "Mengirim permintaan ke HP kamera…"
        scope.launch {
            runCatching { signaling.requestCamera(ownerUid) }
                .onSuccess { id ->
                    // Stop may be tapped while requestCamera() is still committing.
                    // Never resurrect that cancelled attempt when its write completes late.
                    if (requestGeneration != attemptGeneration) {
                        cancelLateRequest(id)
                        return@onSuccess
                    }
                    requestId = id
                    requestTimeoutJob?.cancel()
                    requestTimeoutJob = scope.launch {
                        delay(45_000)
                        if (requestId == id && call == null) {
                            // Do not abandon a pending Firestore request: the camera may
                            // still be preparing WebRTC. Cancel it transactionally first.
                            while (requestId == id && call == null) {
                                val outcome = runCatching {
                                    signaling.cancelViewerRequest(id)
                                }.getOrNull()
                                when (outcome?.status) {
                                    "accepted" -> {
                                        // Acceptance won the race. Keep the listener alive
                                        // so the accepted session can still be joined.
                                        status = "Permintaan diterima. Menghubungkan video…"
                                        break
                                    }
                                    "cancelled", "missing", "declined", "expired" -> {
                                        requestListener?.remove()
                                        requestListener = null
                                        requestId = null
                                        busy = false
                                        retryArmed = false
                                        status = "HP kamera tidak merespons. Periksa KAMERA SIAGA lalu coba lagi."
                                        break
                                    }
                                    else -> {
                                        // A transient Firestore failure must not orphan
                                        // the request. Keep the listener and retry cancel.
                                        status = "Menutup permintaan CCTV yang kedaluwarsa…"
                                        delay(5_000)
                                    }
                                }
                            }
                        }
                    }
                    requestListener = signaling.observeViewerRequest(
                        id,
                        onError = { error ->
                            if (requestGeneration == attemptGeneration && requestId == id) {
                                requestTimeoutJob?.cancel()
                                requestTimeoutJob = null
                                clearCurrentAttempt(closeRemote = true)
                                retryArmed = false
                                status = "Gagal membaca respons kamera: $error. Ketuk LIHAT LIVE untuk mencoba lagi."
                            }
                        }
                    ) { request ->
                        // Ignore callbacks from stopped/replaced attempts and late snapshots.
                        if (requestGeneration != attemptGeneration || requestId != id) return@observeViewerRequest
                        if (request == null) {
                            requestTimeoutJob?.cancel()
                            requestTimeoutJob = null
                            requestListener?.remove()
                            requestListener = null
                            requestId = null
                            busy = false
                            retryArmed = false
                            status = "Permintaan berakhir. Ketuk LIHAT LIVE untuk mencoba lagi."
                            return@observeViewerRequest
                        }
                        when (request.status) {
                            "pending" -> status = "Menunggu HP kamera menerima permintaan…"
                            "accepted" -> {
                                requestTimeoutJob?.cancel()
                                requestTimeoutJob = null
                                val sessionId = request.sessionId
                                if (sessionId != null && call == null) {
                                    val controllerRef = AtomicReference<CctvCallController?>()
                                    val controller = CctvCallController(
                                        context = context,
                                        repository = signaling,
                                        scope = scope,
                                        onStatus = { message ->
                                            if (call === controllerRef.get() && requestId == id) status = message
                                        },
                                        onRemoteVideoTrack = { track ->
                                            if (call === controllerRef.get() && requestId == id) {
                                                requestTimeoutJob?.cancel()
                                                requestTimeoutJob = null
                                                remoteTrack = track
                                                status = "CCTV TERHUBUNG"
                                            }
                                        },
                                        onError = onError@{ error ->
                                            if (call !== controllerRef.get() || requestId != id) return@onError
                                            requestTimeoutJob?.cancel()
                                            requestTimeoutJob = null
                                            requestListener?.remove()
                                            requestListener = null
                                            call = null
                                            remoteTrack = null
                                            requestId = null
                                            busy = false
                                            retryArmed = false
                                            status = "CCTV terputus: $error. Ketuk LIHAT LIVE untuk mencoba lagi."
                                        },
                                        onSessionEnded = onSessionEnded@{
                                            if (call !== controllerRef.get() || requestId != id) return@onSessionEnded
                                            requestTimeoutJob?.cancel()
                                            requestTimeoutJob = null
                                            requestListener?.remove()
                                            requestListener = null
                                            call = null
                                            remoteTrack = null
                                            requestId = null
                                            busy = false
                                            retryArmed = false
                                            status = "Sesi CCTV berakhir. Ketuk LIHAT LIVE untuk mencoba lagi."
                                        },
                                        onPairRevoked = {
                                            retryArmed = false
                                            status = "Akses CCTV telah dicabut oleh pemilik kamera."
                                        },
                                        beforePeerClose = {
                                            val activeRenderer = latestRenderer
                                            val activeTrack = latestRemoteTrack
                                            if (activeTrack != null && activeRenderer != null) {
                                                runCatching { activeTrack.removeSink(activeRenderer) }
                                            }
                                            releaseRendererSafely(activeRenderer)
                                            renderer = null
                                        }
                                    )
                                    controllerRef.set(controller)
                                    call = controller
                                    controller.joinAsViewer(sessionId)
                                    status = "Permintaan diterima. Menghubungkan video…"
                                    requestTimeoutJob?.cancel()
                                    requestTimeoutJob = scope.launch {
                                        delay(45_000)
                                        if (call === controller && requestId == id && remoteTrack == null) {
                                            requestListener?.remove()
                                            requestListener = null
                                            clearCurrentAttempt(closeRemote = true)
                                            retryArmed = false
                                            status = "Koneksi langsung P2P tidak berhasil dalam 45 detik. Periksa jaringan kedua HP lalu coba lagi."
                                        }
                                    }
                                }
                            }
                            "declined", "expired", "cancelled" -> {
                                requestTimeoutJob?.cancel()
                                requestTimeoutJob = null
                                requestListener?.remove()
                                requestListener = null
                                requestId = null
                                busy = false
                                status = "Permintaan CCTV ditolak atau kedaluwarsa."
                                retryArmed = false
                            }
                        }
                    }
                    status = "Permintaan terkirim. Menunggu respons…"
                }
                .onFailure {
                    if (requestGeneration != attemptGeneration) return@onFailure
                    busy = false
                    retryArmed = false
                    status = "Gagal meminta CCTV: ${it.localizedMessage ?: "Firebase error"}. Periksa internet lalu coba lagi."
                }
        }
    }

    scheduleRetry = {
        // Keep exactly one pending retry loop. It waits for validated connectivity
        // instead of giving up when Android validates the network after a delay.
        if (retryArmed && retryJob?.isActive != true) {
            retryJob = scope.launch {
                while (retryArmed && selectedOwnerUid != null &&
                    !busy && call == null && requestId == null
                ) {
                    val network = connectivity.activeNetwork
                    val capabilities = network?.let { connectivity.getNetworkCapabilities(it) }
                    val online = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (online) {
                        val owner = selectedOwnerUid ?: break
                        status = "Mencoba menyambungkan CCTV kembali…"
                        startRequest(owner)
                        break
                    }
                    delay(2_000)
                }
                retryJob = null
            }
        }
    }

    val latestRetry by rememberUpdatedState<(() -> Unit)?>(if (retryArmed) {
        { scheduleRetry() }
    } else null)

    fun stopViewer() {
        // Invalidate any requestCamera() coroutine that has not returned an ID yet.
        requestGeneration += 1
        retryArmed = false
        requestTimeoutJob?.cancel()
        requestTimeoutJob = null
        retryJob?.cancel()
        retryJob = null
        selectedOwnerUid = null
        val stoppingRequestId = requestId
        if (stoppingRequestId != null) {
            scope.launch {
                runCatching { signaling.cancelViewerRequest(stoppingRequestId) }
                    .onSuccess { result ->
                        if (result.status == "accepted" && !result.sessionId.isNullOrBlank()) {
                            runCatching { signaling.closeSession(result.sessionId) }
                        }
                    }
            }
        }
        clearCurrentAttempt(closeRemote = true)
        status = "Tayangan dihentikan."
    }

    DisposableEffect(cameras, signaling) {
        val listeners = cameras.map { camera ->
            signaling.observeCameraPresence(
                camera.ownerUid,
                onError = { error ->
                    cameraOnline[camera.ownerUid] = false
                    status = "Status kamera gagal dimuat: $error"
                }
            ) { online, heartbeatAt ->
                cameraOnline[camera.ownerUid] = online
                if (heartbeatAt != null) cameraHeartbeatAt[camera.ownerUid] = heartbeatAt
            }
        }
        onDispose { listeners.forEach { it.remove() } }
    }

    // Firestore cannot emit an event when a phone disappears abruptly.
    // Expire the last "online" snapshot locally if no heartbeat refresh arrives.
    LaunchedEffect(cameras, cameraHeartbeatAt.toMap()) {
        cameras.forEach { camera ->
            launch {
                val heartbeatAt = cameraHeartbeatAt[camera.ownerUid] ?: return@launch
                val expiresAt = heartbeatAt + 65_000L
                delay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0L))
                val latestHeartbeat = cameraHeartbeatAt[camera.ownerUid] ?: return@launch
                if (cameraOnline[camera.ownerUid] == true &&
                    System.currentTimeMillis() - latestHeartbeat >= 65_000L) {
                    cameraOnline[camera.ownerUid] = false
                }
            }
        }
    }

    DisposableEffect(connectivity) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch {
                    val retry = latestRetry
                    if (retry != null) {
                        status = "Internet tersedia. Menyambungkan ulang CCTV…"
                        retry.invoke()
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (validated && latestRetry != null) {
                    scope.launch {
                        status = "Internet tervalidasi. Menyambungkan ulang CCTV…"
                        latestRetry?.invoke()
                    }
                }
            }

            override fun onLost(network: Network) {
                scope.launch {
                    if (retryArmed) status = "Internet terputus. CCTV akan dicoba sambungkan ulang saat jaringan pulih…"
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivity.registerNetworkCallback(request, callback)
        onDispose {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            retryJob?.cancel()
            requestTimeoutJob?.cancel()
            latestRequestListener?.remove()
            // Compose's coroutine scope is cancelled on disposal. Use Firestore Tasks
            // directly so a pending request is still cancelled after navigation.
            latestRequestId?.let { id ->
                runCatching {
                    latestSignaling.cancelViewerRequestAsync(id)
                        .addOnSuccessListener { result ->
                            if (result.status == "accepted" && !result.sessionId.isNullOrBlank()) {
                                runCatching { latestSignaling.closeSessionAsync(result.sessionId) }
                            }
                        }
                }
            }
            val activeRenderer = latestRenderer
            val activeTrack = latestRemoteTrack
            val activeCall = latestCall
            if (activeCall != null) {
                activeCall.close(closeRemoteSession = true)
            } else {
                if (activeTrack != null && activeRenderer != null) {
                    runCatching { activeTrack.removeSink(activeRenderer) }
                }
                releaseRendererSafely(activeRenderer)
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = ViewerPanelBg,
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("KAMERA TERTAUT", color = ViewerPanelAccent, fontSize = 12.sp)
            cameras.forEach { camera ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Kamera saya", color = Color.White, fontSize = 13.sp)
                        val online = cameraOnline[camera.ownerUid]
                        Text(
                            when (online) {
                                true -> "Online • KAMERA SIAGA aktif"
                                false -> "Offline • aktifkan KAMERA SIAGA"
                                null -> "Memeriksa status kamera…"
                            },
                            color = if (online == true) Color(0xFF63DFA5) else ViewerPanelMuted,
                            fontSize = 11.sp
                        )
                    }
                    Button(
                        enabled = cameraOnline[camera.ownerUid] == true && !busy && call == null && requestId == null,
                        onClick = {
                            retryArmed = true
                            startRequest(camera.ownerUid)
                        }
                    ) {
                        Text(
                            when {
                                selectedOwnerUid == camera.ownerUid && remoteTrack != null -> "TERHUBUNG"
                                selectedOwnerUid == camera.ownerUid && (busy || requestId != null || call != null) -> "MENGHUBUNGKAN…"
                                else -> "LIHAT LIVE"
                            }
                        )
                    }
                }
            }
            if (remoteTrack != null && call != null) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().height(220.dp),
                    factory = { viewContext: Context ->
                        val egl = checkNotNull(call?.rendererEglContext()) { "Konteks video WebRTC belum siap." }
                        SurfaceViewRenderer(viewContext).apply {
                            init(egl, null)
                            setEnableHardwareScaler(true)
                            setMirror(false)
                            renderer = this
                        }
                    },
                    update = { renderer = it }
                )
                DisposableEffect(remoteTrack, renderer) {
                    val track = remoteTrack
                    val view = renderer
                    if (track != null && view != null) track.addSink(view)
                    onDispose { if (track != null && view != null) track.removeSink(view) }
                }
            }
            Text(status, color = ViewerPanelMuted, fontSize = 12.sp)
            if (requestId != null || call != null || retryArmed) {
                OutlinedButton(onClick = { stopViewer() }, modifier = Modifier.fillMaxWidth()) {
                    Text("HENTIKAN")
                }
            }
        }
    }
}
