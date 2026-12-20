package com.emark.etag.cctv

import android.content.Context
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    private val onPairRevoked: () -> Unit = {},
    /** Runs before PeerConnection/EGL disposal so a viewer can release its renderer safely. */
    private val beforePeerClose: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    @Volatile private var peer: CctvWebRtcPeer? = null
    private var sessionListener: ListenerRegistration? = null
    private var candidateListener: ListenerRegistration? = null
    private var pairListener: ListenerRegistration? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var remoteDescriptionReady = false
    @Volatile private var cameraRole = false
    @Volatile private var currentRevision = 0
    @Volatile private var lastRemoteDescriptionRevision = -1
    @Volatile private var applyingRemoteDescriptionRevision = -1
    @Volatile private var restartInFlight = false
    @Volatile private var restartAttempts = 0
    @Volatile private var restartTimeoutJob: Job? = null
    private val candidateLock = Any()
    private val pendingCandidates = mutableListOf<CctvSignalingRepository.IceCandidate>()
    // ICE ufrag, not callback timing, is the source of truth for candidate generation.
    private val localIceRevisionByUfrag = mutableMapOf<String, Int>()
    private val pendingLocalCandidates = mutableListOf<Pair<WebRtcIceCandidate, Boolean>>()
    private val remoteIceUfragByRevision = mutableMapOf<Int, String>()
    @Volatile private var closed = false
    @Volatile private var remoteSessionIdForClose: String? = null
    private val remoteSessionCloseStarted = AtomicBoolean(false)
    @Volatile private var disconnectJob: Job? = null
    @Volatile private var lastIceState: PeerConnection.IceConnectionState? = null

    /** Called only after the camera owner explicitly enables CCTV for this viewer. */
    fun startAsCamera(viewerUid: String, onSessionReady: (String) -> Unit) {
        if (closed || peer != null) return
        cameraRole = true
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
                val createdPeer = createPeer(capture = true)
                if (closed) {
                    createdPeer.close()
                    return@launch
                }
                peer = createdPeer
                candidateListener = repository.observeIceCandidates(
                    id,
                    fromCamera = true,
                    onError = { error ->
                        if (!closed) fail(IllegalStateException("Gagal membaca ICE candidate viewer: $error"))
                    }
                ) { candidate -> addCandidate(candidate) }
                sessionListener = repository.observeSession(
                    id,
                    onError = { error ->
                        if (!closed) fail(IllegalStateException("Gagal membaca jawaban signaling viewer: $error"))
                    }
                ) { session ->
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
                        session.answerRevision == currentRevision &&
                        session.answerRevision > lastRemoteDescriptionRevision &&
                        session.answerRevision != applyingRemoteDescriptionRevision) {
                        val answerRevision = session.answerRevision
                        val answerUfrag = extractSdpIceUfrag(answer) ?: run {
                            fail(IllegalStateException("SDP jawaban viewer tidak memiliki ICE ufrag."))
                            return@observeSession
                        }
                        synchronized(candidateLock) { remoteIceUfragByRevision[answerRevision] = answerUfrag }
                        applyingRemoteDescriptionRevision = answerRevision
                        peer?.setRemoteDescription(isOffer = false, sdp = answer) {
                            lastRemoteDescriptionRevision = answerRevision
                            applyingRemoteDescriptionRevision = -1
                            restartTimeoutJob?.cancel()
                            restartTimeoutJob = null
                            restartInFlight = false
                            flushPendingCandidates(answerRevision)
                            onStatus("Jawaban viewer diterima. Menghubungkan video…")
                        }
                    }
                }
                if (closed) return@launch
                peer?.createOffer { sdp ->
                    if (closed) return@createOffer
                    val revision = currentRevision
                    val localUfrag = extractSdpIceUfrag(sdp) ?: run {
                        fail(IllegalStateException("SDP offer kamera tidak memiliki ICE ufrag."))
                        return@createOffer
                    }
                    registerLocalIceGeneration(localUfrag, revision)
                    scope.launch {
                        if (closed) return@launch
                        runCatching { repository.publishOffer(id, sdp, revision) }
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
                val createdPeer = createPeer(capture = false)
                if (closed) {
                    createdPeer.close()
                    return@launch
                }
                peer = createdPeer
                candidateListener = repository.observeIceCandidates(
                    id,
                    fromCamera = false,
                    onError = { error ->
                        if (!closed) fail(IllegalStateException("Gagal membaca ICE candidate kamera: $error"))
                    }
                ) { candidate -> addCandidate(candidate) }
                sessionListener = repository.observeSession(
                    id,
                    onError = { error ->
                        if (!closed) fail(IllegalStateException("Gagal membaca offer signaling kamera: $error"))
                    }
                ) { updated ->
                    if (updated == null || updated.status == "closed") {
                        if (!closed) {
                            onStatus("Sesi CCTV telah berakhir.")
                            close(closeRemoteSession = false)
                            onSessionEnded()
                        }
                        return@observeSession
                    }
                    val offer = updated.offerSdp ?: return@observeSession
                    val revision = updated.offerRevision
                    if (updated.status == "offer_ready" &&
                        revision > lastRemoteDescriptionRevision &&
                        revision != applyingRemoteDescriptionRevision) {
                        val offerUfrag = extractSdpIceUfrag(offer) ?: run {
                            fail(IllegalStateException("SDP offer kamera tidak memiliki ICE ufrag."))
                            return@observeSession
                        }
                        currentRevision = revision
                        applyingRemoteDescriptionRevision = revision
                        synchronized(candidateLock) {
                            remoteDescriptionReady = false
                            remoteIceUfragByRevision[revision] = offerUfrag
                            remoteIceUfragByRevision.keys.removeAll { it < revision }
                            pendingCandidates.removeAll { it.revision < revision }
                        }
                        peer?.setRemoteDescription(isOffer = true, sdp = offer) {
                            lastRemoteDescriptionRevision = revision
                            applyingRemoteDescriptionRevision = -1
                            flushPendingCandidates(revision)
                            if (closed) return@setRemoteDescription
                            peer?.createAnswer { answer ->
                                if (closed) return@createAnswer
                                val localUfrag = extractSdpIceUfrag(answer) ?: run {
                                    fail(IllegalStateException("SDP answer viewer tidak memiliki ICE ufrag."))
                                    return@createAnswer
                                }
                                registerLocalIceGeneration(localUfrag, revision)
                                scope.launch {
                                    if (closed) return@launch
                                    runCatching { repository.publishAnswer(id, answer, revision) }
                                        .onSuccess { if (!closed) onStatus("Jawaban negosiasi $revision terkirim. Menunggu video CCTV…") }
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

    @Synchronized
    fun close(closeRemoteSession: Boolean = false) {
        if (!closed) {
            closed = true
            remoteSessionIdForClose = sessionId
            synchronized(candidateLock) {
                pendingCandidates.clear()
                localIceRevisionByUfrag.clear()
                pendingLocalCandidates.clear()
                remoteIceUfragByRevision.clear()
            }
            disconnectJob?.cancel()
            disconnectJob = null
            restartTimeoutJob?.cancel()
            restartTimeoutJob = null
            sessionListener?.remove()
            candidateListener?.remove()
            pairListener?.remove()
            sessionListener = null
            candidateListener = null
            pairListener = null
            // SurfaceViewRenderer must release its EGL surface before the peer releases EGL.
            runCatching { beforePeerClose() }
            peer?.close()
            peer = null
            sessionId = null
        }

        // A later lifecycle owner may escalate close(false) to close(true).
        // Keep remote-session cleanup idempotent and independent of peer disposal.
        if (closeRemoteSession && remoteSessionCloseStarted.compareAndSet(false, true)) {
            remoteSessionIdForClose?.let { id ->
                runCatching { repository.closeSessionAsync(id) }
            }
        }
    }

    private fun createPeer(capture: Boolean) = CctvWebRtcPeer(
        context = appContext,
        captureLocalVideo = capture,
        iceServers = CctvIceServerProvider().create(),
        onLocalIceCandidate = { candidate -> publishCandidate(candidate, capture) },
        onRemoteVideoTrack = { track ->
            scope.launch { if (!closed) onRemoteVideoTrack(track) }
        },
        onDiagnostics = { event ->
            scope.launch {
                if (!closed) onStatus("Diagnostik: $event")
            }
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
                            delay(8_000)
                            if (!closed && lastIceState == PeerConnection.IceConnectionState.DISCONNECTED) {
                                if (cameraRole) beginIceRestart()
                                else onStatus("Jaringan kamera terputus. Menunggu ICE restart dari kamera…")
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        disconnectJob?.cancel()
                        disconnectJob = null
                        restartTimeoutJob?.cancel()
                        restartTimeoutJob = null
                        restartInFlight = false
                        restartAttempts = 0
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        disconnectJob?.cancel()
                        disconnectJob = null
                        if (cameraRole) beginIceRestart()
                        else onStatus("Jalur ICE gagal. Menunggu kamera melakukan ICE restart…")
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

    /** Camera owner is the sole offerer for recovery, preventing offer glare. */
    private fun beginIceRestart() {
        if (closed || !cameraRole || restartInFlight) return
        // Do not publish a second offer while the first offer is still awaiting its answer.
        if (lastRemoteDescriptionRevision < currentRevision) return
        if (restartAttempts >= 2) {
            fail(IllegalStateException("ICE restart sudah dicoba dua kali tanpa memulihkan koneksi."))
            return
        }
        val id = sessionId ?: return
        val activePeer = peer ?: return
        restartInFlight = true
        restartAttempts += 1
        val revision = currentRevision + 1
        currentRevision = revision
        synchronized(candidateLock) {
            remoteDescriptionReady = false
            pendingCandidates.clear()
        }
        onStatus("Jaringan berubah. Menegosiasikan ulang jalur ICE…")
        restartTimeoutJob?.cancel()
        restartTimeoutJob = scope.launch {
            delay(25_000)
            if (!closed && restartInFlight && currentRevision == revision) {
                fail(IllegalStateException("ICE restart tidak mendapat jawaban dalam 25 detik."))
            }
        }
        activePeer.createIceRestartOffer { sdp ->
            if (closed || currentRevision != revision) return@createIceRestartOffer
            val localUfrag = extractSdpIceUfrag(sdp) ?: run {
                fail(IllegalStateException("SDP ICE restart tidak memiliki ICE ufrag."))
                return@createIceRestartOffer
            }
            registerLocalIceGeneration(localUfrag, revision)
            scope.launch {
                runCatching { repository.publishOffer(id, sdp, revision) }
                    .onSuccess { if (!closed) onStatus("ICE restart dikirim. Menunggu jawaban viewer…") }
                    .onFailure { if (!closed) fail(it) }
            }
        }
    }

    private fun publishCandidate(candidate: WebRtcIceCandidate, fromCamera: Boolean) {
        if (closed) return
        // Snapshot the session and ICE generation on the WebRTC callback thread.
        // Reading currentRevision later inside the coroutine can mislabel a queued
        // candidate if an ICE restart advances the revision before the coroutine runs.
        val id = sessionId ?: return
        // WebRTC includes the ICE username fragment in candidate SDP. If it is
        // absent or unknown, discard it rather than assigning a possibly newer revision.
        // Recent WebRTC SDKs expose the ICE generation separately from candidate SDP.
        // Prefer that authoritative field; older/interop candidates may still carry
        // the ufrag as an SDP extension.
        val candidateUfrag = candidate.usernameFragment
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extractCandidateIceUfrag(candidate.sdp)
        val resolved = synchronized(candidateLock) {
            val resolvedUfrag = candidateUfrag
                ?: localIceRevisionByUfrag.keys.lastOrNull()
            val revision = resolvedUfrag?.let(localIceRevisionByUfrag::get)
            if (resolvedUfrag == null || revision == null) {
                // ICE callbacks may arrive before setLocalDescription completes.
                // Queue candidates without a generation and bind them when the
                // matching local SDP generation is registered.
                if (pendingLocalCandidates.size < 256) {
                    pendingLocalCandidates.add(candidate to fromCamera)
                }
                null
            } else Triple(resolvedUfrag, revision, candidate)
        } ?: return
        persistLocalCandidate(id, fromCamera, resolved.third, resolved.first, resolved.second)
    }

    private fun registerLocalIceGeneration(ufrag: String, revision: Int) {
        val ready = synchronized(candidateLock) {
            localIceRevisionByUfrag[ufrag] = revision
            pendingLocalCandidates.filter { (candidate, _) ->
                val candidateGeneration = candidate.usernameFragment
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: extractCandidateIceUfrag(candidate.sdp)
                // Per JSEP, when a candidate omits its ufrag it belongs to the
                // most recently installed local ICE generation.
                candidateGeneration == null || candidateGeneration == ufrag
            }.also { matching -> pendingLocalCandidates.removeAll(matching.toSet()) }
        }
        val id = sessionId ?: return
        ready.forEach { (candidate, fromCamera) ->
            persistLocalCandidate(id, fromCamera, candidate, ufrag, revision)
        }
    }

    private fun persistLocalCandidate(
        id: String,
        fromCamera: Boolean,
        candidate: WebRtcIceCandidate,
        ufrag: String,
        revision: Int
    ) {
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
                        candidate.sdpMLineIndex,
                        revision,
                        ufrag
                    )
                )
            }.onFailure { if (!closed) fail(it) }
        }
    }

    private fun addCandidate(candidate: CctvSignalingRepository.IceCandidate) {
        val applyNow = synchronized(candidateLock) {
            if (closed) return
            if (candidate.revision < currentRevision) return
            val expectedUfrag = remoteIceUfragByRevision[candidate.revision]
            if (expectedUfrag != null && candidate.ufrag != expectedUfrag) return
            if (!remoteDescriptionReady || candidate.revision > currentRevision || expectedUfrag == null) {
                pendingCandidates.add(candidate)
                false
            } else true
        }
        if (applyNow) addCandidateNow(candidate)
    }

    private fun flushPendingCandidates(revision: Int) {
        val queued = synchronized(candidateLock) {
            if (closed || revision != currentRevision) return
            remoteDescriptionReady = true
            val expectedUfrag = remoteIceUfragByRevision[revision]
            pendingCandidates.filter { it.revision == revision && it.ufrag == expectedUfrag }
                .also { matching -> pendingCandidates.removeAll(matching.toSet()) }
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
        val message = error.localizedMessage ?: error.javaClass.simpleName
        // Dispose the peer and detach Firestore listeners before notifying owners.
        // Callbacks may immediately start a replacement request/session.
        close(closeRemoteSession = true)
        onError(message)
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


internal fun extractSdpIceUfrag(sdp: String): String? =
    Regex("(?m)^a=ice-ufrag:([^\\r\\n]+)").find(sdp)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

internal fun extractCandidateIceUfrag(candidateSdp: String): String? =
    Regex("(?:^|\\s)ufrag\\s+([^\\s]+)").find(candidateSdp)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
