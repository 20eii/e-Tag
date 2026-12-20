package com.emark.etag.cctv

import android.content.Context
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate as WebRtcIceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-to-one, video-only WebRTC endpoint.
 * Set captureLocalVideo=true only on the explicitly enabled camera-owner device.
 * A viewer endpoint receives remote video and never opens its own camera.
 * This class never records media or creates local files.
 */
class CctvWebRtcPeer(
    context: Context,
    private val captureLocalVideo: Boolean = false,
    private val iceServers: List<PeerConnection.IceServer>,
    private val onLocalIceCandidate: (WebRtcIceCandidate) -> Unit,
    private val onRemoteVideoTrack: (VideoTrack) -> Unit,
    private val onConnectionState: (PeerConnection.IceConnectionState) -> Unit,
    private val onDiagnostics: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val egl = EglBase.create()
    private val closed = AtomicBoolean(false)
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var videoSource: org.webrtc.VideoSource? = null
    private var localVideoTrack: VideoTrack? = null

    init {
        try {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
            )
            val createdFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()
            factory = createdFactory

            require(iceServers.isNotEmpty()) { "Konfigurasi ICE dari backend tidak tersedia." }
            val configuration = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }
            peer = createdFactory.createPeerConnection(configuration, object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState) {
                    if (!closed.get()) onDiagnostics("SIGNALING_$state")
                }
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                    if (!closed.get()) onConnectionState(state)
                }
                override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
                override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                    if (!closed.get()) onDiagnostics("PEER_$state")
                }
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    if (!closed.get()) onDiagnostics("GATHERING_$state")
                }
                override fun onIceCandidate(candidate: WebRtcIceCandidate) {
                    if (!closed.get()) {
                        onDiagnostics("LOCAL_ICE_CANDIDATE")
                        onLocalIceCandidate(candidate)
                    }
                }
                override fun onIceCandidatesRemoved(candidates: Array<WebRtcIceCandidate>) = Unit
                override fun onAddStream(stream: org.webrtc.MediaStream) {
                    if (!closed.get()) stream.videoTracks.firstOrNull()?.let(onRemoteVideoTrack)
                }
                override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
                override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: org.webrtc.RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) {
                    if (!closed.get()) (receiver.track() as? VideoTrack)?.let {
                        onDiagnostics("REMOTE_VIDEO_TRACK_ADDED")
                        onRemoteVideoTrack(it)
                    }
                }
                override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
                    if (!closed.get()) (transceiver.receiver.track() as? VideoTrack)?.let {
                        onDiagnostics("REMOTE_VIDEO_TRACK_RECEIVED")
                        onRemoteVideoTrack(it)
                    }
                }
            }) ?: error("WebRTC PeerConnection gagal dibuat.")

            if (captureLocalVideo) {
                val helper = SurfaceTextureHelper.create("eTagCctvCapture", egl.eglBaseContext)
                    ?: error("SurfaceTextureHelper gagal dibuat.")
                textureHelper = helper
                val source = createdFactory.createVideoSource(false)
                videoSource = source
                val camera = findBackCamera(appContext)
                    ?: error("Kamera belakang tidak tersedia untuk WebRTC.")
                capturer = camera
                camera.initialize(helper, appContext, source.capturerObserver)
                camera.startCapture(1280, 720, 24)
                val track = createdFactory.createVideoTrack("etag-cctv-video", source)
                localVideoTrack = track
                track.setEnabled(true)
                check(peer?.addTrack(track, listOf("etag-cctv-stream")) != null) {
                    "Track video CCTV gagal ditambahkan."
                }
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun createOffer(onReady: (String) -> Unit) = createDescription(true, onReady)

    /** Creates an ICE-restart offer without replacing the PeerConnection or media track. */
    fun createIceRestartOffer(onReady: (String) -> Unit) =
        createDescription(true, onReady, iceRestart = true)

    fun createAnswer(onReady: (String) -> Unit) = createDescription(false, onReady)

    fun setRemoteDescription(isOffer: Boolean, sdp: String, onReady: () -> Unit = {}) {
        if (closed.get()) return
        val connection = peer ?: run {
            onError("PeerConnection CCTV sudah dilepas.")
            return
        }
        val type = if (isOffer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        connection.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) = Unit
            override fun onSetSuccess() { if (!closed.get()) onReady() }
            override fun onCreateFailure(error: String) { if (!closed.get()) onError(error) }
            override fun onSetFailure(error: String) { if (!closed.get()) onError(error) }
        }, SessionDescription(type, sdp))
    }

    fun rendererEglContext(): EglBase.Context {
        check(!closed.get()) { "Koneksi CCTV sudah ditutup." }
        return egl.eglBaseContext
    }

    fun addRemoteIceCandidate(candidate: WebRtcIceCandidate): Boolean =
        !closed.get() && (peer?.addIceCandidate(candidate) == true)

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { capturer?.stopCapture() }
        runCatching { capturer?.dispose() }
        capturer = null
        runCatching { localVideoTrack?.dispose() }
        localVideoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        val connection = peer
        peer = null
        runCatching { connection?.close() }
        runCatching { connection?.dispose() }
        runCatching { textureHelper?.dispose() }
        textureHelper = null
        val peerFactory = factory
        factory = null
        runCatching { peerFactory?.dispose() }
        runCatching { egl.release() }
    }

    private fun createDescription(
        offer: Boolean,
        onReady: (String) -> Unit,
        iceRestart: Boolean = false
    ) {
        if (closed.get()) return
        val connection = peer ?: run {
            onError("PeerConnection CCTV sudah dilepas.")
            return
        }
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) {
                if (closed.get()) return
                if (description == null) {
                    onError("WebRTC tidak menghasilkan SDP.")
                    return
                }
                connection.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(value: SessionDescription?) = Unit
                    override fun onSetSuccess() {
                        if (!closed.get()) onReady(description.description)
                    }
                    override fun onCreateFailure(error: String) { if (!closed.get()) onError(error) }
                    override fun onSetFailure(error: String) { if (!closed.get()) onError(error) }
                }, description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) { if (!closed.get()) onError(error) }
            override fun onSetFailure(error: String) { if (!closed.get()) onError(error) }
        }
        val constraints = MediaConstraints().apply {
            if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        if (offer) connection.createOffer(observer, constraints) else connection.createAnswer(observer, constraints)
    }

    private fun findBackCamera(context: Context): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(context)
        val name = enumerator.deviceNames.firstOrNull { !enumerator.isFrontFacing(it) } ?: return null
        return enumerator.createCapturer(name, null)
    }
}
