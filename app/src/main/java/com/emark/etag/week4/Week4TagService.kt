package com.emark.etag.week4

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.emark.etag.week1.TagAdvertiser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class Week4TagService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var advertiser: TagAdvertiser? = null
    private var monitorJob: kotlinx.coroutines.Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        advertiser = TagAdvertiser(applicationContext) { active, message ->
            getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RUNNING, active)
                .putString(KEY_LAST_STATUS, message)
                .apply()
            refreshNotification(message)
            if (!active) stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = notification("Lost Mode aktif • menyiapkan Tag BLE")
        val type = if (Build.VERSION.SDK_INT >= 29) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } catch (_: SecurityException) {
            markStopped("Izin foreground service tidak tersedia. Periksa izin Bluetooth/perangkat.")
            stopSelf(startId)
            return START_NOT_STICKY
        } catch (_: IllegalStateException) {
            markStopped("Sistem menolak menjalankan Lost Mode di latar depan.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val started = try {
            advertiser?.start() == true
        } catch (_: SecurityException) {
            refreshNotification("Izin Bluetooth tidak tersedia. Aktifkan izin lalu mulai ulang Lost Mode.")
            false
        }
        if (!started) {
            markStopped("Lost Mode gagal dimulai. Periksa Bluetooth dan izin aplikasi.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                val bluetoothEnabled = try {
                    (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
                } catch (_: Exception) {
                    false
                }
                if (!bluetoothEnabled) {
                    refreshNotification("Bluetooth mati/izin dicabut • Lost Mode dihentikan")
                    stopSelf()
                    break
                }
                refreshNotification()
                delay(5_000)
            }
        }
        return START_STICKY
    }

    private fun guardianSummary(): String {
        val issues = mutableListOf<String>()
        val bluetoothOn = try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
        } catch (_: Exception) { false }
        if (!bluetoothOn) issues += "Bluetooth mati"

        val connected = try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork
            network != null && cm.getNetworkCapabilities(network)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true
        } catch (_: Exception) { false }
        if (!connected) issues += "Internet tidak tersedia"

        val gpsOn = try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { false }
        if (!gpsOn) issues += "Lokasi mati"

        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.let {
                val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) (level * 100) / scale else -1
            } ?: -1
        if (battery in 0..15) issues += "Baterai rendah ($battery%)"
        return if (issues.isEmpty()) "Guardian aman • Baterai $battery%" else issues.joinToString(" • ")
    }

    private fun refreshNotification(overrideText: String? = null) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification(overrideText ?: guardianSummary()))
    }

    private fun notification(message: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("e-Tag • Lost Mode")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "e-Tag Lost Mode", NotificationManager.IMPORTANCE_LOW))
            }
        }
    }

    private fun markStopped(message: String) {
        getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RUNNING, false)
            .putString(KEY_LAST_STATUS, message)
            .apply()
        // A failed startup must not leave an ongoing notification behind.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    override fun onDestroy() {
        getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_RUNNING, false).apply()
        monitorJob?.cancel()
        advertiser?.stop()
        advertiser = null
        scope.cancel()
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "etag_lost_mode"
        const val NOTIFICATION_ID = 4107
        const val ACTION_STOP = "com.emark.etag.action.STOP_LOST_MODE"
        const val STATE_PREFS = "etag_lost_mode_state"
        const val KEY_RUNNING = "running"
        const val KEY_LAST_STATUS = "last_status"

        fun isMarkedRunning(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val actuallyRunning = try {
                manager?.getRunningServices(Int.MAX_VALUE)?.any {
                    it.service.className == Week4TagService::class.java.name
                } == true
            } catch (_: Exception) {
                false
            }
            context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_RUNNING, actuallyRunning).apply()
            return actuallyRunning
        }
    }
}