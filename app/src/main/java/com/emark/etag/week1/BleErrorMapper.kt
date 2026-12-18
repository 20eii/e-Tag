package com.emark.etag.week1

import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback

object BleAdvertiseErrorMapper {
    fun toUserMessage(code: Int): String = when (code) {
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "Payload BLE terlalu besar."
        AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Slot BLE advertiser sedang penuh."
        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "Sesi Tag sudah berjalan."
        AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "Bluetooth mengalami gangguan internal."
        AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "HP ini tidak mendukung BLE advertising."
        else -> "Gagal mengaktifkan Tag (kode $code)."
    }
}

object BleScanErrorMapper {
    fun toUserMessage(code: Int): String = when (code) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "Pencarian Tag sudah berjalan."
        ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "Registrasi pemindai BLE gagal."
        ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "Bluetooth mengalami gangguan internal."
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "HP ini tidak mendukung BLE scan."
        ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> "Resource pemindai BLE sedang penuh."
        ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> "Terlalu sering memulai scan. Tunggu sebentar."
        else -> "Pencarian Tag gagal (kode $code)."
    }
}
