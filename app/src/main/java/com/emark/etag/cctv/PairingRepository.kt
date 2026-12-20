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

/** QR pairing bootstrap. A token is single-use and grants only a durable device link. */
class PairingRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    data class PairingCode(val token: String, val expiresAtMillis: Long)
    data class PairedDevice(val viewerUid: String, val pairedAtMillis: Long?)
    data class PairedCamera(val ownerUid: String, val pairedAtMillis: Long?)

    private val collection get() = firestore.collection(COLLECTION)

    suspend fun ensureSignedIn(): String {
        auth.currentUser?.let { return it.uid }
        val result = auth.signInAnonymously().awaitResult()
        return result.user?.uid ?: error("Firebase Auth tidak mengembalikan UID.")
    }

    /** Create a five-minute QR token; only its digest is stored in Firestore. */
    suspend fun createPairingCode(onStage: (String) -> Unit = {}): PairingCode {
        onStage("AUTH")
        val ownerUid = ensureSignedIn()
        val tokenBytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val expiresAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(CODE_TTL_MINUTES)
        onStage("FIRESTORE")
        collection.document(token.sha256Hex()).set(mapOf(
            "ownerUid" to ownerUid,
            "status" to STATUS_PENDING,
            "expiresAt" to com.google.firebase.Timestamp(java.util.Date(expiresAt)),
            "createdAt" to FieldValue.serverTimestamp(),
            "viewerUid" to null,
            "pairedAt" to null
        )).awaitResult()
        return PairingCode(token, expiresAt)
    }

    /** Atomically consumes a pending token and creates the owner-viewer link. */
    suspend fun requestPairing(token: String): String {
        val viewerUid = ensureSignedIn()
        require(token.length in 40..64) { "QR pairing tidak valid." }
        val pairingRef = collection.document(token.sha256Hex())
        val pairRef = firestore.collection(PAIRS_COLLECTION)
        return firestore.runTransaction { transaction ->
            val snapshot = transaction.get(pairingRef)
            check(snapshot.exists()) { "QR tidak ditemukan atau sudah kedaluwarsa." }
            val ownerUid = snapshot.getString("ownerUid")
                ?: error("Identitas pemilik tidak valid.")
            val expiresAt = snapshot.getTimestamp("expiresAt")?.toDate()?.time ?: 0L
            check(expiresAt > System.currentTimeMillis()) { "QR pairing sudah kedaluwarsa." }
            check(snapshot.getString("status") == STATUS_PENDING) {
                "QR sudah digunakan. Minta HP kamera membuat QR baru."
            }
            check(ownerUid != viewerUid) { "HP kamera tidak dapat dipasangkan ke dirinya sendiri." }

            val pairId = "${ownerUid}_${viewerUid}"
            val existing = transaction.get(pairRef.document(pairId))
            check(!existing.exists() || existing.getString("status") == PAIR_REVOKED) {
                "HP viewer ini sudah tertaut ke HP kamera."
            }
            val renewedPair = mapOf(
                "ownerUid" to ownerUid,
                "viewerUid" to viewerUid,
                "pairingId" to pairingRef.id,
                "status" to PAIR_ACTIVE,
                "pairedAt" to FieldValue.serverTimestamp()
            )
            if (existing.exists()) transaction.update(pairRef.document(pairId), renewedPair + ("revokedAt" to null))
            else transaction.set(pairRef.document(pairId), renewedPair)
            transaction.update(pairingRef, mapOf(
                "status" to STATUS_PAIRED,
                "viewerUid" to viewerUid,
                "pairedAt" to FieldValue.serverTimestamp()
            ))
            ownerUid
        }.awaitResult()
    }

    suspend fun observePairedDevices(
        onDevices: (List<PairedDevice>) -> Unit,
        onError: (String) -> Unit = {}
    ): ListenerRegistration {
        val ownerUid = ensureSignedIn()
        return firestore.collection(PAIRS_COLLECTION)
            .whereEqualTo("ownerUid", ownerUid)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error.localizedMessage ?: "Gagal membaca daftar perangkat tertaut.")
                    return@addSnapshotListener
                }
                if (snapshot == null) {
                    onError("Data perangkat tertaut tidak tersedia.")
                    return@addSnapshotListener
                }
                onDevices(snapshot.documents.filter { it.getString("status") == PAIR_ACTIVE }.mapNotNull { doc ->
                    val viewerUid = doc.getString("viewerUid") ?: return@mapNotNull null
                    PairedDevice(viewerUid, doc.getTimestamp("pairedAt")?.toDate()?.time)
                })
            }
    }

    /** Observe camera devices linked to this viewer account. */
    suspend fun observePairedCameras(
        onCameras: (List<PairedCamera>) -> Unit,
        onError: (String) -> Unit = {}
    ): ListenerRegistration {
        val viewerUid = ensureSignedIn()
        return firestore.collection(PAIRS_COLLECTION)
            .whereEqualTo("viewerUid", viewerUid)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error.localizedMessage ?: "Gagal membaca daftar kamera tertaut.")
                    return@addSnapshotListener
                }
                if (snapshot == null) {
                    onError("Data kamera tertaut tidak tersedia.")
                    return@addSnapshotListener
                }
                onCameras(snapshot.documents
                    .filter { it.getString("status") == PAIR_ACTIVE }
                    .mapNotNull { doc ->
                        val ownerUid = doc.getString("ownerUid") ?: return@mapNotNull null
                        PairedCamera(ownerUid, doc.getTimestamp("pairedAt")?.toDate()?.time)
                    })
            }
    }

    /**
     * Revoke one viewer atomically with cleanup of its pending requests and live sessions.
     * Closed session documents retain no SDP, while Firestore Rules block all later ICE access.
     */
    suspend fun revokeViewer(viewerUid: String) {
        val ownerUid = ensureSignedIn()
        require(viewerUid.isNotBlank() && viewerUid != ownerUid) {
            "Identitas viewer tidak valid."
        }
        val pairRef = firestore.collection(PAIRS_COLLECTION)
            .document("${ownerUid}_${viewerUid}")
        val requestsQuery = firestore.collection(REQUESTS)
            .whereEqualTo("ownerUid", ownerUid)
            .whereEqualTo("viewerUid", viewerUid)
        val sessionsQuery = firestore.collection(SESSIONS)
            .whereEqualTo("ownerUid", ownerUid)
            .whereEqualTo("viewerUid", viewerUid)

        // Revoke the pair first. This closes the authorization gate so Firestore
        // Rules reject any new request/session before cleanup queries are executed.
        firestore.runTransaction { transaction ->
            val pair = transaction.get(pairRef)
            check(pair.exists()
                && pair.getString("ownerUid") == ownerUid
                && pair.getString("viewerUid") == viewerUid
                && pair.getString("status") == PAIR_ACTIVE
            ) { "Perangkat tertaut tidak ditemukan atau sudah dicabut." }
            transaction.update(pairRef, mapOf(
                "status" to PAIR_REVOKED,
                "revokedAt" to FieldValue.serverTimestamp()
            ))
            true
        }.awaitResult()

        // Firestore Android transactions do not support Query reads. Once the pair
        // is revoked, these queries are stable against new authorized signaling writes.
        val requests = requestsQuery.get().awaitResult().documents
        val sessions = sessionsQuery.get().awaitResult().documents
        val operations = mutableListOf<(com.google.firebase.firestore.WriteBatch) -> Unit>()
        requests.forEach { request ->
            operations += { batch -> batch.delete(request.reference) }
        }
        sessions.forEach { session ->
            if (session.getString("status") != "closed"
                || session.getString("offerSdp") != null
                || session.getString("answerSdp") != null) {
                operations += { batch ->
                    batch.update(session.reference, mapOf(
                        "status" to "closed",
                        "updatedAt" to FieldValue.serverTimestamp(),
                        "offerSdp" to null,
                        "answerSdp" to null
                    ))
                }
            }
        }

        // Stay below Firestore's 500-write batch limit.
        operations.chunked(450).forEach { chunk ->
            val batch = firestore.batch()
            chunk.forEach { operation -> operation(batch) }
            batch.commit().awaitResult()
        }
    }

    private fun String.sha256Hex(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val COLLECTION = "cctv_pairing"
        const val PAIRS_COLLECTION = "cctv_pairs"
        const val REQUESTS = "cctv_requests"
        const val SESSIONS = "cctv_sessions"
        const val CODE_TTL_MINUTES = 5L
        const val STATUS_PENDING = "pending"
        const val STATUS_PAIRED = "paired"
        const val PAIR_ACTIVE = "active"
        const val PAIR_REVOKED = "revoked"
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
