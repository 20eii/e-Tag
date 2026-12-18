package com.emark.etag.week3

data class TagLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val capturedAtMillis: Long
) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "Latitude di luar rentang valid." }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "Longitude di luar rentang valid." }
        require(accuracyMeters == null || (accuracyMeters.isFinite() && accuracyMeters >= 0f)) {
            "Akurasi lokasi harus bernilai finite dan tidak negatif."
        }
        require(capturedAtMillis >= 0L) { "Waktu pengambilan lokasi tidak valid." }
    }
}
