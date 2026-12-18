package com.emark.etag.week3

import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Private per-installation cloud backup.
 *
 * Anonymous Auth gives each installation its own UID. It intentionally does not expose
 * another installation's location; cross-device pairing needs a separate authenticated
 * sharing design and matching Firestore rules.
 */
interface FirestoreLocationDataSource {
    suspend fun publish(location: TagLocation)
    suspend fun observe(onLocation: (TagLocation) -> Unit): ListenerRegistration
}

class FirebaseFirestoreLocationDataSource(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) : FirestoreLocationDataSource {

    private suspend fun ensureSignedIn(): String {
        auth.currentUser?.let { return it.uid }
        val result = auth.signInAnonymously().awaitResult()
        return result.user?.uid ?: error("Firebase Anonymous Auth tidak mengembalikan UID.")
    }

    override suspend fun publish(location: TagLocation) {
        val uid = ensureSignedIn()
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

    override suspend fun observe(onLocation: (TagLocation) -> Unit): ListenerRegistration {
        val uid = ensureSignedIn()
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
