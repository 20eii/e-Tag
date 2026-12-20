package com.emark.etag.cctv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CctvIceUfragParserTest {
    @Test
    fun extractsSdpUfragFromCrLfDescription() {
        val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\na=ice-ufrag:cameraGen7\r\na=ice-pwd:secret\r\n"
        assertEquals("cameraGen7", extractSdpIceUfrag(sdp))
    }

    @Test
    fun extractsSdpUfragFromLfDescription() {
        val sdp = "v=0\na=ice-ufrag:viewerGen2\na=sendrecv\n"
        assertEquals("viewerGen2", extractSdpIceUfrag(sdp))
    }

    @Test
    fun missingOrBlankSdpUfragIsRejected() {
        assertNull(extractSdpIceUfrag("v=0\na=sendrecv\n"))
        assertNull(extractSdpIceUfrag("v=0\na=ice-ufrag:   \n"))
    }

    @Test
    fun extractsCandidateUfragExtension() {
        val candidate = "candidate:842163049 1 udp 1677729535 192.0.2.1 54400 typ srflx raddr 0.0.0.0 rport 0 generation 0 ufrag abc123 network-id 2"
        assertEquals("abc123", extractCandidateIceUfrag(candidate))
    }

    @Test
    fun candidateWithoutUfragIsRejected() {
        assertNull(extractCandidateIceUfrag("candidate:1 1 udp 1 192.0.2.1 5000 typ host"))
    }

    @Test
    fun candidateParserDoesNotMatchUfragAsPartOfAnotherToken() {
        assertNull(extractCandidateIceUfrag("candidate:1 1 udp 1 192.0.2.1 5000 typ host xufrag abc123"))
    }
}
