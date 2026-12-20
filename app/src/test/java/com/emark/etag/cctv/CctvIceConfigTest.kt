package com.emark.etag.cctv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CctvIceConfigTest {
    @Test
    fun stunConfigurationIsNotEmpty() {
        assertFalse(CctvIceConfig.stunUrls.isEmpty())
    }

    @Test
    fun everyConfiguredIceUrlUsesStunScheme() {
        assertTrue(CctvIceConfig.stunUrls.all { it.startsWith("stun:") })
    }

    @Test
    fun turnEndpointsAndStaticCredentialsAreNotConfigured() {
        assertTrue(CctvIceConfig.stunUrls.none {
            it.startsWith("turn:", ignoreCase = true) ||
                it.startsWith("turns:", ignoreCase = true)
        })
    }
}
