package com.emark.etag.week3

/**
 * Firebase adapter boundary. The app remains usable offline; implement this interface with
 * FirebaseFirestore once the owner's google-services.json and Firebase project are supplied.
 */
interface FirestoreLocationDataSource {
    suspend fun publish(deviceId: String, location: TagLocation)
    suspend fun observe(deviceId: String, onLocation: (TagLocation) -> Unit)
}

class FirebaseNotConfiguredException : IllegalStateException(
    "Firebase belum dikonfigurasi. Lokasi tetap disimpan secara lokal."
)
