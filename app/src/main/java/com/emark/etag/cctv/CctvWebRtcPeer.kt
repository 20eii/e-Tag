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

/**
 * One-to-one, video-only WebRTC endpoint.
 *
 * This class deliberately does not create a Recorder, MediaStore item, or file.
 * The caller owns the foreground-service lifecycle and must start it only after
 * an explicit camera-owner action and CAMERA permission grant.
 *
 * STUN is sufficient for initial connectivity tests; production reliability
 * requires a privately managed TURN service and credentials.
 */
class CctvWebRtcPeer(
    context: Context,
    private val onLocalIceCandidate: (WebRtcIceCandidate) -> Unit,
    private val onRemoteVideoTrack: (VideoTrack) -> Unit,
    private val onConnectionState: (PeerConnection.IceConnectionState) -> Unit,
    private val onError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val egl = EglBase.create()
    private val factory: PeerConnectionFactory
    private val peer: PeerConnection
    private val capturer: CameraVideoCapturer?
    private val textureHelper: SurfaceTextureHelper
    private val videoSource: org.webrtc.VideoSource
    private val localVideoTrack: VideoTrack

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()

        val configuration = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        peer = factory.createPeerConnection(configuration, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                onConnectionState(state)
            }
            override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidate(candidate: WebRtcIceCandidate) {
                onLocalIceCandidate(candidate)
            }
            override fun onIceCandidatesRemoved(candidates: Array<WebRtcIceCandidate>) = Unit
            override fun onAddStream(stream: org.webrtc.MediaStream) {
                stream.videoTracks.firstOrNull()?.let(onRemoteVideoTrack)
            }
            override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
            override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: org.webrtc.RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) {
                (receiver.track() as? VideoTrack)?.let(onRemoteVideoTrack)
            }
            override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
                (transceiver.receiver.track() as? VideoTrack)?.let(onRemoteVideoTrack)
            }
        }) ?: error("WebRTC PeerConnection gagal dibuat.")

        textureHelper = SurfaceTextureHelper.create("eTagCctvCapture", egl.eglBaseContext)
            ?: error("SurfaceTextureHelper gagal dibuat.")
        videoSource = factory.createVideoSource(false)
        capturer = findBackCamera(appContext)
        checkNotNull(capturer) { "Kamera belakang tidak tersedia untuk WebRTC." }
        capturer.initialize(textureHelper, appContext, videoSource.capturerObserver)
        capturer.startCapture(1280, 720, 24)
        localVideoTrack = factory.createVideoTrack("etag-cctv-video", videoSource)
        localVideoTrack.setEnabled(true)
        check(peer.addTrack(localVideoTrack, listOf("etag-cctv-stream")) != null) {
            "Track video CCTV gagal ditambahkan."
        }
    }

    fun createOffer(onReady: (String) -> Unit) = createDescription(
        offer = true,
        onReady = onReady
    )

    fun createAnswer(onReady: (String) -> Unit) = createDescription(
        offer = false,
        onReady = onReady
    )

    fun setRemoteDescription(isOffer: Boolean, sdp: String, onReady: () -> Unit = {}) {
        val type = if (isOffer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        peer.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) = Unit
            override fun onSetSuccess() = onReady()
            override fun onCreateFailure(error: String) = onError(error)
            override fun onSetFailure(error: String) = onError(error)
        }, SessionDescription(type, sdp))
    }

    fun addRemoteIceCandidate(candidate: WebRtcIceCandidate): Boolean =
        peer.addIceCandidate(candidate)

    fun close() {
        runCatching { capturer?.stopCapture() }
        runCatching { capturer?.dispose() }
        runCatching { localVideoTrack.dispose() }
        runCatching { videoSource.dispose() }
        runCatching { peer.close() }
        runCatching { peer.dispose() }
        runCatching { textureHelper.dispose() }
        runCatching { factory.dispose() }
        runCatching { egl.release() }
    }

    private fun createDescription(offer: Boolean, onReady: (String) -> Unit) {
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) {
                if (description == null) {
                    onError("WebRTC tidak menghasilkan SDP.")
                    return
                }
                peer.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(value: SessionDescription?) = Unit
                    override fun onSetSuccess() = onReady(description.description)
                    override fun onCreateFailure(error: String) = onError(error)
                    override fun onSetFailure(error: String) = onError(error)
                }, description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) = onError(error)
            override fun onSetFailure(error: String) = onError(error)
        }
        val constraints = MediaConstraints()
        if (offer) peer.createOffer(observer, constraints) else peer.createAnswer(observer, constraints)
    }

    private fun findBackCamera(context: Context): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(context)
        val cameraName = enumerator.deviceNames.firstOrNull { !enumerator.isFrontFacing(it) }
            ?: return null
        return enumerator.createCapturer(cameraName, null)
    }
}
