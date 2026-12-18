package com.emark.etag.week3

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

class LocationRepository(private val context: Context, private val store: LocalLocationStore) {
    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    fun captureLastKnown(): TagLocation? {
        if (!hasLocationPermission()) return null
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val candidates = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            .sortedByDescending { it.time }
        val location = candidates.firstOrNull() ?: return store.read()
        return location.toTagLocation().also(store::save)
    }

    @Suppress("MissingPermission")
    fun requestCurrentLocation(onResult: (TagLocation?) -> Unit) {
        if (!hasLocationPermission()) {
            onResult(null)
            return
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { provider -> runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            onResult(store.read())
            return
        }

        val handler = Handler(Looper.getMainLooper())
        var completed = false
        lateinit var listener: LocationListener
        fun finish(location: TagLocation?) {
            if (completed) return
            completed = true
            handler.removeCallbacksAndMessages(listener)
            runCatching { manager.removeUpdates(listener) }
            onResult(location ?: store.read())
        }
        listener = LocationListener { location ->
            finish(location.toTagLocation().also(store::save))
        }
        handler.postAtTime({ finish(null) }, listener, android.os.SystemClock.uptimeMillis() + 12_000L)
        var registeredProviders = 0
        providers.forEach { provider ->
            try {
                manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                registeredProviders++
            } catch (_: IllegalArgumentException) {
                // A provider can become unavailable between the enabled check and registration.
                // Keep trying the remaining providers instead of aborting the whole request.
            } catch (_: SecurityException) {
                // Permission may have been revoked while this request was being started.
                // A previously registered provider may still deliver a result.
            }
        }
        if (registeredProviders == 0) finish(null)
    }

    fun cached(): TagLocation? = store.read()

    private fun Location.toTagLocation() =
        TagLocation(latitude, longitude, if (hasAccuracy()) accuracy else null, time)
}
