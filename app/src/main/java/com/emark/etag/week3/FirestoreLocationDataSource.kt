package com.emark.etag.week3

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.suspendCancellableCoroutine
import com.google.android.gms.tasks.Task
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Firestore adapter for a private per-installation location document.
 *
 * Anonymous Firebase Auth is used so Firestore rules can bind every document to its owner.
 * A different installation cannot read this document until an explicit pairing/sharing flow
 * is designed and enabled.
 */
interface FirestoreLocationDataSource {
    suspend fun publish(deviceId: String, location: TagLocation)
    suspend fun observe(deviceId: String, onLocation: (TagLocation) -> Unit): ListenerRegistration
}

class FirebaseFirestoreLocationDataSource(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) : FirestoreLocationDataSource {

    private suspend fun ensureSignedIn(): String {
        val current = auth.currentUser
        if (current != null) return current.uid
        val result = auth.signInAnonymously().awaitResult()
        return result.user?.uid ?: error("Firebase Anonymous Auth tidak mengembalikan UID.")
    }

    override suspend fun publish(deviceId: String, location: TagLocation) {
        val uid = ensureSignedIn()
        require(deviceId == uid) {
            "deviceId harus sama dengan UID Firebase agar aturan keamanan pemilik tetap berlaku."
        }
        val data = mapOf(
            "ownerUid" to uid,
            "latitude" to location.latitude,
            "longitude" to location.longitude,
            "accuracyMeters" to location.accuracyMeters,
            "capturedAtMillis" to location.capturedAtMillis,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        firestore.collection("device_locations")
            .document(uid)
            .set(data, SetOptions.merge())
            .awaitResult()
    }

    override suspend fun observe(
        deviceId: String,
        onLocation: (TagLocation) -> Unit
    ): ListenerRegistration {
        val uid = ensureSignedIn()
        require(deviceId == uid) {
            "deviceId harus sama dengan UID Firebase untuk membaca lokasi milik perangkat ini."
        }
        return firestore.collection("device_locations")
            .document(uid)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || !snapshot.exists()) return@addSnapshotListener
                val latitude = snapshot.getDouble("latitude") ?: return@addSnapshotListener
                val longitude = snapshot.getDouble("longitude") ?: return@addSnapshotListener
                val accuracy = (snapshot.get("accuracyMeters") as? Number)?.toFloat()
                val capturedAt = snapshot.getLong("capturedAtMillis") ?: return@addSnapshotListener
                runCatching { TagLocation(latitude, longitude, accuracy, capturedAt) }
                    .onSuccess(onLocation)
            }
    }
}

private suspend fun <T> Task<T>.awaitResult(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (!continuation.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                @Suppress("UNCHECKED_CAST")
                continuation.resume(task.result as T)
            } else {
                continuation.resumeWithException(
                    task.exception ?: IllegalStateException("Operasi Firebase gagal.")
                )
            }
        }
    }

class FirebaseNotConfiguredException : IllegalStateException(
    "Firebase belum dikonfigurasi. Lokasi tetap disimpan secara lokal."
)
