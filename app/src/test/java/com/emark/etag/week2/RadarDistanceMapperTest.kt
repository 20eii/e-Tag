package com.emark.etag.week2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadarDistanceMapperTest {
    @Test
    fun zeroRssiReturnsNoSignal() {
        val result = RadarDistanceMapper.map(0)
        assertEquals(RadarProximityZone.NO_SIGNAL, result.zone)
        assertNull(result.estimatedMeters)
        assertEquals("--", result.formattedDistance)
    }

    @Test
    fun veryWeakSignalBelowSupportedFloorReturnsNoSignal() {
        val result = RadarDistanceMapper.map(-121)
        assertEquals(RadarProximityZone.NO_SIGNAL, result.zone)
        assertNull(result.estimatedMeters)
    }

    @Test
    fun mapsRssiToExpectedZonesAtBoundaries() {
        assertEquals(RadarProximityZone.VERY_CLOSE, RadarDistanceMapper.map(-55).zone)
        assertEquals(RadarProximityZone.NEAR, RadarDistanceMapper.map(-56).zone)
        assertEquals(RadarProximityZone.NEAR, RadarDistanceMapper.map(-70).zone)
        assertEquals(RadarProximityZone.MEDIUM, RadarDistanceMapper.map(-71).zone)
        assertEquals(RadarProximityZone.FAR, RadarDistanceMapper.map(-86).zone)
    }

    @Test
    fun oneMeterCalibrationUsesMinusSixtyDbm() {
        assertEquals(1.0f, RadarDistanceMapper.map(-60).estimatedMeters!!)
    }

    @Test
    fun clampsEstimatedDistanceToDisplayRange() {
        val close = RadarDistanceMapper.map(-25)
        val far = RadarDistanceMapper.map(-110)
        assertEquals(0.2f, close.estimatedMeters!!)
        assertEquals(30.0f, far.estimatedMeters!!)
    }

    @Test
    fun smootherUsesMedianToRejectSingleRssiSpike() {
        val smoother = RssiSmoother(alpha = 1.0, windowSize = 3)
        assertEquals(-60, smoother.update(-60))
        assertEquals(-60, smoother.update(-78))
        // With a three-sample window, the third sample replaces the oldest
        // value, so the median becomes -61 dBm.
        assertEquals(-61, smoother.update(-61))
        assertEquals(-62, smoother.update(-62))
    }

    @Test
    fun smootherAppliesEmaAfterMedian() {
        val smoother = RssiSmoother(alpha = 0.5, windowSize = 3)
        assertEquals(-60, smoother.update(-60))
        assertEquals(-60, smoother.update(-80))
        assertEquals(-60, smoother.update(-61))
        assertEquals(-61, smoother.update(-62))
    }

    @Test
    fun zeroRssiResetsSmootherHistory() {
        val smoother = RssiSmoother(windowSize = 3)
        smoother.update(-60)
        assertEquals(0, smoother.update(0))
        assertEquals(-80, smoother.update(-80))
    }

    @Test(expected = IllegalArgumentException::class)
    fun smootherRejectsAlphaOutsideRange() {
        RssiSmoother(alpha = 0.0)
    }
}
