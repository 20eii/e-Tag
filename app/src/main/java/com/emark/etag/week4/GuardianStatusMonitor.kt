package com.emark.etag.week4

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager

data class GuardianStatus(
    val bluetoothEnabled: Boolean,
    val internetAvailable: Boolean,
    val locationEnabled: Boolean,
    val batteryPercent: Int
) {
    val warnings: List<String> get() = buildList {
        if (!bluetoothEnabled) add("Bluetooth mati")
        if (!internetAvailable) add("Internet tidak tersedia")
        if (!locationEnabled) add("GPS/lokasi mati")
        if (batteryPercent in 0..15) add("Baterai rendah ($batteryPercent%)")
    }
    val isHealthy: Boolean get() = warnings.isEmpty()
}

class GuardianStatusMonitor(private val context: Context) {
    fun snapshot(): GuardianStatus {
        val bluetooth = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
        }.getOrDefault(false)
        val internet = runCatching {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork
            network != null && manager.getNetworkCapabilities(network)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true
        }.getOrDefault(false)
        val location = runCatching {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
        val battery = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.let { intent ->
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) (level * 100) / scale else -1
            } ?: -1
        return GuardianStatus(bluetooth, internet, location, battery)
    }
}
