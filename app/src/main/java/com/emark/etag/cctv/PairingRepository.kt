package com.emark.etag.cctv

import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Secure, owner-approved pairing bootstrap for the e-Tag CCTV module.
 * The human-friendly token has 160 bits of entropy; only its SHA-256 digest is stored.
 * A viewer request never grants access until the camera owner approves it.
 */
class PairingRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    data class PairingCode(val token: String, val expiresAtMillis: Long)
    data class PairingRequest(val pairingId: String, val viewerUid: String, val requestedAtMillis: Long?)
    data class PairedDevice(val viewerUid: String, val pairedAtMillis: Long?)

    private val collection get() = firestore.collection(COLLECTION)

    suspend fun ensureSignedIn(): String {
        auth.currentUser?.let { return it.uid }
        val result = auth.signInAnonymously().awaitResult()
        return result.user?.uid ?: error("Firebase Auth tidak mengembalikan UID.")
    }

    /** Create a short-lived code on the camera phone. Share token only through QR/local display. */
    suspend fun createPairingCode(onStage: (String) -> Unit = {}): PairingCode {
        onStage("AUTH")
        val ownerUid = ensureSignedIn()
        val tokenBytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val documentId = token.sha256Hex()
        val expiresAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(CODE_TTL_MINUTES)
        val data = mapOf(
            "ownerUid" to ownerUid,
            "status" to STATUS_PENDING,
            "expiresAt" to com.google.firebase.Timestamp(java.util.Date(expiresAt)),
            "createdAt" to FieldValue.serverTimestamp(),
            "viewerUid" to null,
            "requestedAt" to null,
            "approvedAt" to null
        )
        onStage("FIRESTORE")
        collection.document(documentId).set(data).awaitResult()
        return PairingCode(token, expiresAt)
    }

    /** Viewer submits the QR token. This only creates a request; it does not grant camera access. */
    suspend fun requestPairing(token: String): String {
        val viewerUid = ensureSignedIn()
        require(token.length in 40..64) { "Kode pairing tidak valid." }
        val document = collection.document(token.sha256Hex())
        val snapshot = document.get().awaitResult()
        require(snapshot.exists()) { "Kode pairing tidak ditemukan atau sudah kedaluwarsa." }
        val ownerUid = snapshot.getString("ownerUid") ?: error("Identitas pemilik tidak valid.")
        val expiresAt = snapshot.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
        require(expiresAt > System.currentTimeMillis()) { "Kode pairing sudah kedaluwarsa." }
        require(snapshot.getString("status") == STATUS_PENDING) { "Kode pairing sudah digunakan." }
        require(ownerUid != viewerUid) { "HP kamera tidak dapat dipasangkan ke dirinya sendiri." }
        document.update(
            mapOf(
                "status" to STATUS_REQUESTED,
                "viewerUid" to viewerUid,
                "requestedAt" to FieldValue.serverTimestamp()
            )
        ).awaitResult()
        return ownerUid
    }

    /** Owner explicitly approves a pending viewer request. */
    suspend fun approveViewer(pairingId: String, viewerUid: String) {
        val ownerUid = ensureSignedIn()
        require(viewerUid.isNotBlank() && viewerUid != ownerUid)
        val document = collection.document(pairingId).get().awaitResult()
        require(document.exists() && document.getString("ownerUid") == ownerUid
            && document.getString("viewerUid") == viewerUid
            && document.getString("status") == STATUS_REQUESTED) {
            "Permintaan pairing tidak ditemukan atau sudah berubah."
        }
        val batch = firestore.batch()
        val pairId = "${ownerUid}_${viewerUid}"
        val pairDocument = firestore.collection(PAIRS_COLLECTION).document(pairId)
        batch.set(pairDocument, mapOf(
            "ownerUid" to ownerUid,
            "viewerUid" to viewerUid,
            "pairingId" to pairingId,
            "status" to PAIR_ACTIVE,
            "pairedAt" to FieldValue.serverTimestamp()
        ))
        batch.update(collection.document(pairingId), mapOf(
            "status" to STATUS_APPROVED,
            "approvedAt" to FieldValue.serverTimestamp()
        ))
        batch.commit().awaitResult()
    }

    /** Owner explicitly rejects a viewer request without creating a device relationship. */
    suspend fun rejectViewer(pairingId: String, viewerUid: String) {
        val ownerUid = ensureSignedIn()
        require(viewerUid.isNotBlank() && viewerUid != ownerUid)
        val document = collection.document(pairingId).get().awaitResult()
        require(document.exists() && document.getString("ownerUid") == ownerUid
            && document.getString("viewerUid") == viewerUid
            && document.getString("status") == STATUS_REQUESTED) {
            "Permintaan pairing tidak ditemukan atau sudah berubah."
        }
        document.reference.update("status", STATUS_REJECTED).awaitResult()
    }

    /** Observe durable approved viewer relationships on the camera phone. */
    suspend fun observePairedDevices(onDevices: (List<PairedDevice>) -> Unit): ListenerRegistration {
        val ownerUid = ensureSignedIn()
        return firestore.collection(PAIRS_COLLECTION)
            .whereEqualTo("ownerUid", ownerUid)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                onDevices(snapshot.documents.filter { it.getString("status") == PAIR_ACTIVE }.mapNotNull { document ->
                    val viewerUid = document.getString("viewerUid") ?: return@mapNotNull null
                    PairedDevice(viewerUid, document.getTimestamp("pairedAt")?.toDate()?.time)
                })
            }
    }

    /** Observe incoming requests on the camera phone; query is owner-scoped by Firestore rules. */
    suspend fun observeRequests(onRequest: (PairingRequest) -> Unit): ListenerRegistration {
        val ownerUid = ensureSignedIn()
        return collection.whereEqualTo("ownerUid", ownerUid)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                snapshot.documents.filter { it.getString("status") == STATUS_REQUESTED }.forEach { document ->
                    val viewerUid = document.getString("viewerUid") ?: return@forEach
                    val requestedAt = document.getTimestamp("requestedAt")?.toDate()?.time
                    onRequest(PairingRequest(document.id, viewerUid, requestedAt))
                }
            }
    }

    /** Owner revokes an existing viewer relationship. */
    suspend fun revokeViewer(viewerUid: String) {
        val ownerUid = ensureSignedIn()
        require(viewerUid.isNotBlank() && viewerUid != ownerUid)
        val pairId = ownerUid + "_" + viewerUid
        val reference = firestore.collection(PAIRS_COLLECTION).document(pairId)
        val snapshot = reference.get().awaitResult()
        require(snapshot.exists() && snapshot.getString("ownerUid") == ownerUid
            && snapshot.getString("viewerUid") == viewerUid
            && snapshot.getString("status") == PAIR_ACTIVE) {
            "Perangkat tertaut tidak ditemukan."
        }
        reference.delete().awaitResult()
    }

    /** Viewer checks approval for its own UID. */
    suspend fun observeApproval(token: String, onApproved: (Boolean) -> Unit): ListenerRegistration {
        val viewerUid = ensureSignedIn()
        val document = collection.document(token.sha256Hex())
        return document.addSnapshotListener { snapshot, error ->
            if (error != null || snapshot == null || !snapshot.exists()) return@addSnapshotListener
            if (snapshot.getString("viewerUid") != viewerUid) return@addSnapshotListener
            onApproved(snapshot.getString("status") == STATUS_APPROVED)
        }
    }

    private fun String.sha256Hex(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val COLLECTION = "cctv_pairing"
        const val PAIRS_COLLECTION = "cctv_pairs"
        const val CODE_TTL_MINUTES = 5L
        const val STATUS_PENDING = "pending"
        const val STATUS_REQUESTED = "requested"
        const val STATUS_APPROVED = "approved"
        const val STATUS_REJECTED = "rejected"
        const val PAIR_ACTIVE = "active"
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