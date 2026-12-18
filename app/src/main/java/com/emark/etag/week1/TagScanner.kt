package com.emark.etag.week1

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid

data class NearbyTag(val address: String, val name: String, val rssi: Int, val lastSeenMs: Long)

class TagScanner(context: Context, private val onTags: (List<NearbyTag>) -> Unit, private val onStatus: (String) -> Unit) {
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var callback: ScanCallback? = null
    private val found = linkedMapOf<String, NearbyTag>()
    private val hasBleFeature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    val isSupported: Boolean get() = hasBleFeature && adapter?.bluetoothLeScanner != null

    @Suppress("MissingPermission")
    fun start(): Boolean {
        if (!isSupported) { onStatus("Perangkat tidak mendukung BLE scanning."); return false }
        val bt = adapter ?: run { onStatus("Bluetooth tidak tersedia."); return false }
        if (!bt.isEnabled) { onStatus("Nyalakan Bluetooth terlebih dahulu."); return false }
        if (callback != null) { onStatus("Pencarian Tag sudah berjalan."); return true }
        val scanner = bt.bluetoothLeScanner ?: run { onStatus("BLE scanner tidak tersedia."); return false }
        found.clear()
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = accept(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::accept)
            override fun onScanFailed(errorCode: Int) {
                callback = null
                onStatus(BleScanErrorMapper.toUserMessage(errorCode))
            }
        }
        callback = scanCallback
        return try {
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleContract.SERVICE_UUID)).build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()
            scanner.startScan(listOf(filter), settings, scanCallback)
            onStatus("Mencari Tag di sekitar…")
            true
        } catch (_: SecurityException) {
            callback = null
            onStatus("Izin Bluetooth belum diberikan.")
            false
        } catch (_: RuntimeException) {
            callback = null
            onStatus("Sistem gagal memulai pencarian BLE.")
            false
        }
    }

    @Suppress("MissingPermission")
    private fun accept(result: ScanResult) {
        val address = try { result.device.address } catch (_: SecurityException) { null } ?: return
        val name = try { result.scanRecord?.deviceName ?: "e-Tag" } catch (_: SecurityException) { "e-Tag" }
        found[address] = NearbyTag(address, name, result.rssi, System.currentTimeMillis())
        onTags(found.values.sortedByDescending { it.lastSeenMs })
    }

    @Suppress("MissingPermission")
    fun stop() {
        val current = callback ?: return
        try { adapter?.bluetoothLeScanner?.stopScan(current) } catch (_: SecurityException) { }
        callback = null
        onStatus("Pencarian dihentikan.")
    }
}
