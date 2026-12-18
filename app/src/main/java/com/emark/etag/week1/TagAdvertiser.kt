package com.emark.etag.week1

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log

class TagAdvertiser(context: Context, private val onStatus: (Boolean, String) -> Unit) {
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var callback: AdvertiseCallback? = null
    val isSupported: Boolean get() = adapter?.isMultipleAdvertisementSupported == true

    @Suppress("MissingPermission")
    fun start(): Boolean {
        val bt = adapter ?: run { onStatus(false, "Bluetooth tidak tersedia."); return false }
        if (!bt.isEnabled) { onStatus(false, "Nyalakan Bluetooth terlebih dahulu."); return false }
        if (!isSupported) { onStatus(false, "Perangkat tidak mendukung BLE advertising."); return false }
        if (callback != null) { onStatus(true, "Tag sudah aktif."); return true }

        val advertiser = bt.bluetoothLeAdvertiser
            ?: run { onStatus(false, "BLE advertiser tidak tersedia."); return false }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BleContract.SERVICE_UUID))
            .addManufacturerData(BleContract.MANUFACTURER_ID, byteArrayOf(BleContract.PROTOCOL_VERSION))
            .build()
        val newCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                onStatus(true, "Perangkat ini aktif sebagai Tag.")
            }
            override fun onStartFailure(errorCode: Int) {
                callback = null
                onStatus(false, BleAdvertiseErrorMapper.toUserMessage(errorCode))
            }
        }
        callback = newCallback
        return try {
            advertiser.startAdvertising(settings, data, newCallback)
            true
        } catch (security: SecurityException) {
            callback = null
            onStatus(false, "Izin Bluetooth belum diberikan.")
            false
        } catch (error: RuntimeException) {
            callback = null
            Log.e("eTag", "BLE advertise start failed", error)
            onStatus(false, "Sistem gagal memulai BLE Tag.")
            false
        }
    }

    @Suppress("MissingPermission")
    fun stop() {
        val current = callback ?: return
        try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(current) }
        catch (_: SecurityException) { }
        callback = null
        onStatus(false, "Tag tidak aktif.")
    }
}
