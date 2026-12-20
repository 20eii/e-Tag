package com.emark.etag.cctv

import org.webrtc.PeerConnection

/**
 * Provides public STUN endpoints for direct peer-to-peer connectivity.
 *
 * STUN discovers public address mappings; it does not relay media. Some NATs,
 * carrier networks and firewalls will still require TURN, so connectivity is
 * best-effort when the app is configured STUN-only.
 */
internal object CctvIceConfig {
    // Keep providers independent so ICE has a fallback if one STUN network is unreachable.
    // These entries are STUN-only: no TURN relay, credentials, or media-server dependency.
    val stunUrls = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun1.l.google.com:19302",
        "stun:stun.cloudflare.com:3478"
    )
}

class CctvIceServerProvider {
    fun create(): List<PeerConnection.IceServer> =
        CctvIceConfig.stunUrls.map { url ->
            PeerConnection.IceServer.builder(url).createIceServer()
        }
}
