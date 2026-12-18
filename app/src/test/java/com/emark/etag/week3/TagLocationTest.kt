package com.emark.etag.week3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TagLocationTest {
    @Test
    fun acceptsValidCoordinatesAndOptionalAccuracy() {
        val location = TagLocation(-6.2088, 106.8456, 4.5f, 1_700_000_000_000L)
        assertEquals(-6.2088, location.latitude, 0.0)
        assertEquals(4.5f, location.accuracyMeters)
        assertNull(TagLocation(0.0, 0.0, null, 0L).accuracyMeters)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsLatitudeOutsideEarthBounds() {
        TagLocation(90.1, 0.0, null, 1L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonFiniteLongitude() {
        TagLocation(0.0, Double.NaN, null, 1L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeAccuracy() {
        TagLocation(0.0, 0.0, -1f, 1L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonFiniteAccuracy() {
        TagLocation(0.0, 0.0, Float.NaN, 1L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeCaptureTime() {
        TagLocation(0.0, 0.0, null, -1L)
    }
}
