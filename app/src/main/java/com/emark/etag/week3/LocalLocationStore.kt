package com.emark.etag.week3

import android.content.Context

class LocalLocationStore(context: Context) {
    private val prefs = context.getSharedPreferences("etag_location", Context.MODE_PRIVATE)

    fun save(location: TagLocation) {
        prefs.edit()
            .putString("lat", location.latitude.toString())
            .putString("lon", location.longitude.toString())
            .putFloat("accuracy", location.accuracyMeters ?: -1f)
            .putLong("captured_at", location.capturedAtMillis)
            .apply()
    }

    fun read(): TagLocation? {
        val lat = prefs.getString("lat", null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString("lon", null)?.toDoubleOrNull() ?: return null
        val accuracy = prefs.getFloat("accuracy", -1f).takeIf { it >= 0f }
        val time = prefs.getLong("captured_at", 0L)
        return runCatching { TagLocation(lat, lon, accuracy, time) }.getOrNull()
    }
}
