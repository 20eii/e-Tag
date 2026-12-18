package com.emark.etag.week2

import kotlin.math.pow
import kotlin.math.roundToInt

enum class RadarProximityZone(val label: String) {
    NO_SIGNAL("Belum terdeteksi"), VERY_CLOSE("Sangat dekat"), NEAR("Dekat"), MEDIUM("Menengah"), FAR("Jauh")
}

data class RadarDistanceEstimate(val rssiDbm: Int, val zone: RadarProximityZone, val estimatedMeters: Float?, val formattedDistance: String)

class RssiSmoother(private val alpha: Double = 0.35) {
    private var smoothed: Double? = null
    init { require(alpha in 0.05..1.0) }
    fun update(raw: Int): Int {
        if (raw == 0) { reset(); return 0 }
        val next = smoothed?.let { alpha * raw + (1.0 - alpha) * it } ?: raw.toDouble()
        smoothed = next
        return next.roundToInt()
    }
    fun reset() { smoothed = null }
}

object RadarDistanceMapper {
    fun map(rssi: Int, txPowerAtOneMeter: Double = -59.0, pathLossExponent: Double = 2.4): RadarDistanceEstimate {
        if (rssi == 0 || rssi < -120) return RadarDistanceEstimate(0, RadarProximityZone.NO_SIGNAL, null, "--")
        val level = rssi.coerceIn(-110, -25)
        val meters = 10.0.pow((txPowerAtOneMeter - level) / (10.0 * pathLossExponent.coerceIn(1.6, 4.0)))
            .coerceIn(0.2, 30.0)
        val rounded = ((meters * 10).roundToInt() / 10f)
        val zone = when {
            level >= -55 -> RadarProximityZone.VERY_CLOSE
            level >= -70 -> RadarProximityZone.NEAR
            level >= -85 -> RadarProximityZone.MEDIUM
            else -> RadarProximityZone.FAR
        }
        val label = if (rounded < 1f) "~${(rounded * 100).roundToInt()} cm" else "~${"%.1f".format(java.util.Locale.US, rounded)} m"
        return RadarDistanceEstimate(level, zone, rounded, label)
    }
}
