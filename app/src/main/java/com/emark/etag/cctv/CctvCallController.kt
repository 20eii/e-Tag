package com.emark.etag.cctv

import android.content.Context
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.webrtc.IceCandidate as WebRtcIceCandidate
import org.webrtc.PeerConnection
import org.webrtc.VideoTrack
import org.webrtc.EglBase
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates the SDP/ICE exchange for one explicitly initiated CCTV call.
 * The supplied scope must be owned by the foreground service (camera role)
 * or the viewer screen lifecycle (viewer role).
 */
class CctvCallController(
    context: Context,
    private val repository: CctvSignalingRepository,
    private val scope: CoroutineScope,
    private val onStatus: (String) -> Unit,
    private val onRemoteVideoTrack: (VideoTrack) -> Unit,
    private val onError: (String) -> Unit,
    private val onSessionEnded: () -> Unit = {},
    private val onPairRevoked: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    @Volatile private var peer: CctvWebRtcPeer? = null
    private var sessionListener: ListenerRegistration? = null
    private var candidateListener: ListenerRegistration? = null
    private var pairListener: ListenerRegistration? = null
    @Volatile private var sessionId: String? = null
    private val remoteDescriptionApplied = AtomicBoolean(false)
    private val answerPublished = AtomicBoolean(false)
    @Volatile private var remoteDescriptionReady = false
    private val candidateLock = Any()
    private val pendingCandidates = mutableListOf<CctvSignalingRepository.IceCandidate>()
    @Volatile private var closed = false
    @Volatile private var disconnectJob: Job? = null
    @Volatile private var lastIceState: PeerConnection.IceConnectionState? = null

    /** Called only after the camera owner explicitly enables CCTV for this viewer. */
    fun startAsCamera(viewerUid: String, onSessionReady: (String) -> Unit) {
        if (closed || peer != null) return
        scope.launch {
            runCatching {
                val id = repository.createCameraSession(viewerUid)
                if (closed) {
                    runCatching { repository.closeSessionAsync(id) }
                    return@launch
                }
                sessionId = id
                val ownerUid = repository.currentUid()
                pairListener = repository.observePairStatus(ownerUid, viewerUid) { active ->
                    if (active == false && !closed) {
                        onPairRevoked()
                        onStatus("Akses viewer telah dicabut oleh pemilik kamera.")
                        close(closeRemoteSession = false)
                        onSessionEnded()
                    }
                }
                val createdPeer = createPeer(capture = true, ownerUid = ownerUid, viewerUid = viewerUid)
                if (closed) {
                    createdPeer.close()
                    return@launch
                }
                peer = createdPeer
                candidateListener = repository.observeIceCandidates(id, fromCamera = true) { candidate ->
                    addCandidate(candidate)
                }
                sessionListener = repository.observeSession(id) { session ->
                    if (session == null || session.status == "closed") {
                        if (!closed) {
                            onStatus("Sesi CCTV ditutup oleh perangkat viewer.")
                            close(closeRemoteSession = false)
                            onSessionEnded()
                        }
                        return@observeSession
                    }
                    val answer = session.answerSdp ?: return@observeSession
                    if (session.status == "answer_ready" &&
                        remoteDescriptionApplied.compareAndSet(false, true)) {
                        peer?.setRemoteDescription(isOffer = false, sdp = answer) {
                            flushPendingCandidates()
                            onStatus("Jawaban viewer diterima. Menghubungkan video…")
                        }
                    }
                }
                if (closed) return@launch
                peer?.createOffer { sdp ->
                    if (closed) return@createOffer
                    scope.launch {
                        if (closed) return@launch
                        runCatching { repository.publishOffer(id, sdp) }
                            .onSuccess {
                                if (closed) {
                                    runCatching { repository.closeSessionAsync(id) }
                                    return@onSuccess
                                }
                                onStatus("Menunggu viewer menerima CCTV…")
                                onSessionReady(id)
                            }
                            .onFailure { if (!closed) fail(it) }
                    }
                }
            }.onFailure { fail(it) }
        }
    }

    /** Called when the viewer explicitly taps Lihat CCTV for a discovered session. */
    fun joinAsViewer(id: String) {
        if (closed || peer != null) return
        scope.launch {
            runCatching {
                val session = repository.joinCameraSession(id)
                if (closed) return@launch
                sessionId = session.id
                pairListener = repository.observePairStatus(session.ownerUid, session.viewerUid) { active ->
                    if (active == false && !closed) {
                        onPairRevoked()
                        onStatus("Akses CCTV telah dicabut oleh pemilik kamera.")
                        close(closeRemoteSession = false)
                        onSessionEnded()
                    }
                }
                val createdPeer = createPeer(capture = false, ownerUid = session.ownerUid, viewerUid = session.viewerUid)
                if (closed) {
                    createdPeer.close()
                    return@launch
                }
                peer = createdPeer
                candidateListener = repository.observeIceCandidates(id, fromCamera = false) { candidate ->
                    addCandidate(candidate)
                }
                sessionListener = repository.observeSession(id) { updated ->
                    if (updated == null || updated.status == "closed") {
                        if (!closed) {
                            onStatus("Sesi CCTV telah berakhir.")
                            close(closeRemoteSession = false)
                            onSessionEnded()
                        }
                        return@observeSession
                    }
                    val offer = updated.offerSdp ?: return@observeSession
                    if (updated.status == "offer_ready" &&
                        remoteDescriptionApplied.compareAndSet(false, true)) {
                        peer?.setRemoteDescription(isOffer = true, sdp = offer) {
                            flushPendingCandidates()
                            if (!answerPublished.compareAndSet(false, true)) return@setRemoteDescription
                            if (closed) return@setRemoteDescription
                            peer?.createAnswer { answer ->
                                if (closed) return@createAnswer
                                scope.launch {
                                    if (closed) return@launch
                                    runCatching { repository.publishAnswer(id, answer) }
                                        .onSuccess { if (!closed) onStatus("Jawaban terkirim. Menunggu video CCTV…") }
                                        .onFailure { if (!closed) fail(it) }
                                }
                            }
                        }
                    }
                }
                onStatus("Sesi ditemukan. Menyiapkan koneksi video…")
            }.onFailure { fail(it) }
        }
    }

    fun rendererEglContext(): EglBase.Context? = peer?.rendererEglContext()

    fun close(closeRemoteSession: Boolean = false) {
        if (closed) return
        closed = true
        synchronized(candidateLock) { pendingCandidates.clear() }
        disconnectJob?.cancel()
        disconnectJob = null
        sessionListener?.remove()
        candidateListener?.remove()
        pairListener?.remove()
        sessionListener = null
        candidateListener = null
        pairListener = null
        peer?.close()
        peer = null
        if (closeRemoteSession) {
            sessionId?.let { id -> runCatching { repository.closeSessionAsync(id) } }
        }
        sessionId = null
    }

    private suspend fun createPeer(capture: Boolean, ownerUid: String, viewerUid: String) = CctvWebRtcPeer(
        context = appContext,
        captureLocalVideo = capture,
        iceServers = withTimeout(25_000) {
            CctvIceServerProvider().fetch(ownerUid, viewerUid)
        },
        onLocalIceCandidate = { candidate -> publishCandidate(candidate, capture) },
        onRemoteVideoTrack = { track ->
            scope.launch { if (!closed) onRemoteVideoTrack(track) }
        },
        onConnectionState = { state ->
            scope.launch {
            if (!closed) {
            lastIceState = state
            onStatus(stateLabel(state))
            when (state) {
                PeerConnection.IceConnectionState.DISCONNECTED -> {
                    disconnectJob?.cancel()
                    disconnectJob = scope.launch {
                        delay(12_000)
                        if (!closed && lastIceState == PeerConnection.IceConnectionState.DISCONNECTED) {
                            fail(IllegalStateException("Koneksi WebRTC terputus lebih dari 12 detik. Mencoba sambungkan ulang."))
                        }
                    }
                }
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    disconnectJob?.cancel()
                    disconnectJob = null
                }
                PeerConnection.IceConnectionState.FAILED -> {
                    disconnectJob?.cancel()
                    disconnectJob = null
                    fail(IllegalStateException("Jalur jaringan WebRTC gagal. Silakan coba sambungkan kembali."))
                }
                else -> Unit
            }
            }
            }
        },
        onError = { message ->
            scope.launch { if (!closed) fail(IllegalStateException(message)) }
        }
    )

    private fun publishCandidate(candidate: WebRtcIceCandidate, fromCamera: Boolean) {
        if (closed) return
        val id = sessionId ?: return
        scope.launch {
            if (closed) return@launch
            runCatching {
                repository.addIceCandidate(
                    id,
                    fromCamera,
                    CctvSignalingRepository.IceCandidate(
                        UUID.randomUUID().toString(),
                        candidate.sdp,
                        candidate.sdpMid,
                        candidate.sdpMLineIndex
                    )
                )
            }.onFailure { fail(it) }
        }
    }

    private fun addCandidate(candidate: CctvSignalingRepository.IceCandidate) {
        val applyNow = synchronized(candidateLock) {
            if (closed) return
            if (!remoteDescriptionReady) {
                pendingCandidates.add(candidate)
                false
            } else true
        }
        if (applyNow) addCandidateNow(candidate)
    }

    private fun flushPendingCandidates() {
        val queued = synchronized(candidateLock) {
            if (closed) return
            remoteDescriptionReady = true
            pendingCandidates.toList().also { pendingCandidates.clear() }
        }
        queued.forEach(::addCandidateNow)
    }

    private fun addCandidateNow(candidate: CctvSignalingRepository.IceCandidate) {
        if (closed) return
        val remote = peer ?: return
        val accepted = remote.addRemoteIceCandidate(
            WebRtcIceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
        )
        if (!accepted) onStatus("Kandidat jaringan belum diterima; mencoba negosiasi ulang saat koneksi berubah.")
    }

    private fun fail(error: Throwable) {
        if (closed) return
        onError(error.localizedMessage ?: error.javaClass.simpleName)
        close(closeRemoteSession = true)
    }

    private fun stateLabel(state: PeerConnection.IceConnectionState): String = when (state) {
        PeerConnection.IceConnectionState.NEW -> "Menyiapkan koneksi CCTV…"
        PeerConnection.IceConnectionState.CHECKING -> "Memeriksa jalur jaringan…"
        PeerConnection.IceConnectionState.CONNECTED,
        PeerConnection.IceConnectionState.COMPLETED -> "CCTV TERHUBUNG"
        PeerConnection.IceConnectionState.DISCONNECTED -> "Koneksi terputus. Menunggu jaringan…"
        PeerConnection.IceConnectionState.FAILED -> "Koneksi gagal. Perlu mencoba ulang."
        PeerConnection.IceConnectionState.CLOSED -> "Koneksi CCTV ditutup."
    }
}
