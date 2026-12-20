package com.emark.etag.cctv

import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Authenticated Firestore signaling transport for one paired camera/viewer session.
 * WebRTC media never passes through Firestore; only SDP and ICE metadata do.
 */
class CctvSignalingRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    data class Session(
        val id: String,
        val ownerUid: String,
        val viewerUid: String,
        val status: String,
        val offerSdp: String?,
        val answerSdp: String?,
        val offerRevision: Int = 0,
        val answerRevision: Int = -1
    )

    data class ViewerRequest(
        val id: String,
        val ownerUid: String,
        val viewerUid: String,
        val status: String,
        val sessionId: String?,
        val expiresAtMillis: Long? = null
    )

    data class IceCandidate(
        val id: String,
        val sdp: String,
        val sdpMid: String?,
        val sdpMLineIndex: Int,
        val revision: Int = 0,
        val ufrag: String = ""
    )

    fun currentUid(): String = auth.currentUser?.uid
        ?: error("Login Firebase diperlukan sebelum mengakses CCTV.")

    /**
     * Camera standby presence. The document is keyed by camera UID; reads are
     * restricted by Firestore rules to that owner and currently paired viewers.
     */
    suspend fun publishCameraPresence(standby: Boolean) {
        val ownerUid = requireUid()
        firestore.collection(PRESENCE).document(ownerUid).set(mapOf(
            "ownerUid" to ownerUid,
            "standby" to standby,
            "updatedAt" to FieldValue.serverTimestamp()
        )).awaitResult()
    }

    fun publishCameraPresenceAsync(standby: Boolean) {
        val ownerUid = auth.currentUser?.uid ?: return
        firestore.collection(PRESENCE).document(ownerUid).set(mapOf(
            "ownerUid" to ownerUid,
            "standby" to standby,
            "updatedAt" to FieldValue.serverTimestamp()
        ))
    }

    fun observeCameraPresence(
        ownerUid: String,
        onError: ((String) -> Unit)? = null,
        onChange: (Boolean?, Long?) -> Unit
    ): ListenerRegistration {
        require(ownerUid.isNotBlank())
        return firestore.collection(PRESENCE).document(ownerUid).addSnapshotListener { snapshot, error ->
            if (error != null) {
                onError?.invoke(error.localizedMessage ?: "Gagal membaca status kamera.")
                onChange(false, null)
                return@addSnapshotListener
            }
            val updatedAt = snapshot?.getTimestamp("updatedAt")?.toDate()?.time
            val fresh = updatedAt != null && System.currentTimeMillis() - updatedAt <= PRESENCE_TTL_MS
            onChange(snapshot?.exists() == true && snapshot.getString("ownerUid") == ownerUid
                && snapshot.getBoolean("standby") == true && fresh, updatedAt)
        }
    }

    /** Both participants can observe the durable pair tombstone after revocation. */
    fun observePairStatus(ownerUid: String, viewerUid: String, onActive: (Boolean?) -> Unit): ListenerRegistration {
        require(ownerUid.isNotBlank() && viewerUid.isNotBlank() && ownerUid != viewerUid)
        return firestore.collection(PAIRS).document("${ownerUid}_${viewerUid}")
            .addSnapshotListener { snapshot, error ->
                if (error != null) onActive(null)
                else onActive(snapshot?.exists() == true
                    && snapshot.getString("ownerUid") == ownerUid
                    && snapshot.getString("viewerUid") == viewerUid
                    && snapshot.getString("status") == ACTIVE)
            }
    }

    /** Viewer explicitly asks an online/standby paired camera to open a live session. */
    suspend fun requestCamera(ownerUid: String): String {
        val viewerUid = requireUid()
        require(ownerUid.isNotBlank() && ownerUid != viewerUid) { "Perangkat kamera tidak valid." }
        val pair = firestore.collection(PAIRS).document("${ownerUid}_${viewerUid}").get().awaitResult()
        check(pair.exists() && pair.getString("status") == ACTIVE
            && pair.getString("ownerUid") == ownerUid && pair.getString("viewerUid") == viewerUid) {
            "Perangkat kamera belum tertaut."
        }
        val id = UUID.randomUUID().toString()
        val requestWrite = firestore.collection(REQUESTS).document(id).set(mapOf(
            "ownerUid" to ownerUid, "viewerUid" to viewerUid, "status" to REQUEST_PENDING,
            "sessionId" to null, "createdAt" to FieldValue.serverTimestamp(),
            "expiresAt" to com.google.firebase.Timestamp(java.util.Date(System.currentTimeMillis() + REQUEST_TTL_MS))
        ))
        try {
            requestWrite.awaitResult()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // The viewer screen may be disposed while Firestore is still committing
            // the request. Cancel only after the write succeeds, otherwise a fast
            // cancellation transaction could run before the request document exists.
            requestWrite.addOnSuccessListener {
                runCatching { cancelViewerRequestAsync(id) }
                    .onSuccess { task ->
                        task.addOnSuccessListener { result ->
                            if (result.status == REQUEST_ACCEPTED && !result.sessionId.isNullOrBlank()) {
                                runCatching { closeSessionAsync(result.sessionId) }
                            }
                        }
                    }
            }
            throw cancelled
        }
        return id
    }

    /** Camera-side foreground service listens only for requests addressed to its own UID. */
    fun observeRequestsForCamera(
        onError: ((String) -> Unit)? = null,
        onRequests: (List<ViewerRequest>) -> Unit
    ): ListenerRegistration {
        val ownerUid = auth.currentUser?.uid ?: error("Login Firebase diperlukan.")
        return firestore.collection(REQUESTS).whereEqualTo("ownerUid", ownerUid)
            .whereEqualTo("status", REQUEST_PENDING)
            .whereGreaterThan("expiresAt", com.google.firebase.Timestamp.now())
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError?.invoke(error.localizedMessage ?: "Gagal memantau permintaan CCTV.")
                    return@addSnapshotListener
                }
                if (snapshot == null) {
                    onError?.invoke("Data permintaan CCTV tidak tersedia.")
                    return@addSnapshotListener
                }
                onRequests(snapshot.documents.mapNotNull { doc ->
                    val owner = doc.getString("ownerUid") ?: return@mapNotNull null
                    val viewer = doc.getString("viewerUid") ?: return@mapNotNull null
                    ViewerRequest(doc.id, owner, viewer, doc.getString("status") ?: REQUEST_PENDING,
                        doc.getString("sessionId"), doc.getTimestamp("expiresAt")?.toDate()?.time)
                })
            }
    }

    suspend fun attachSessionToRequest(requestId: String, sessionId: String) {
        val ownerUid = requireUid()
        val ref = firestore.collection(REQUESTS).document(requestId)
        firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            check(snapshot.exists() && snapshot.getString("ownerUid") == ownerUid
                && snapshot.getString("status") == REQUEST_PENDING) {
                "Permintaan CCTV sudah tidak aktif."
            }
            transaction.update(ref, mapOf("status" to REQUEST_ACCEPTED, "sessionId" to sessionId))
            true
        }.awaitResult()
    }

    /**
     * Viewer atomically cancels only its own still-pending request.
     * The returned status lets the caller preserve an already accepted session.
     */
    data class RequestCancellation(val status: String, val sessionId: String?)

    /**
     * Non-suspending cleanup path for Compose disposal. The returned Task is not tied
     * to a composition coroutine, so navigation cannot cancel the Firestore write.
     */
    fun cancelViewerRequestAsync(requestId: String) =
        firestore.runTransaction { transaction ->
            val viewerUid = auth.currentUser?.uid ?: error("Login Firebase diperlukan sebelum mengakses CCTV.")
            val ref = firestore.collection(REQUESTS).document(requestId)
            val snapshot = transaction.get(ref)
            if (!snapshot.exists()) {
                return@runTransaction RequestCancellation(REQUEST_MISSING, null)
            }
            check(snapshot.getString("viewerUid") == viewerUid) {
                "Tidak memiliki akses ke permintaan CCTV ini."
            }
            val currentStatus = snapshot.getString("status") ?: REQUEST_PENDING
            if (currentStatus == REQUEST_PENDING) {
                transaction.update(ref, "status", REQUEST_CANCELLED)
                RequestCancellation(REQUEST_CANCELLED, null)
            } else {
                RequestCancellation(currentStatus, snapshot.getString("sessionId"))
            }
        }

    /** Camera owner removes a handled request so stale accepted/pending documents cannot linger. */
    fun removeCameraRequestAsync(requestId: String) =
        firestore.collection(REQUESTS).document(requestId).delete()

    fun closeSessionAsync(sessionId: String) =
        firestore.runTransaction { transaction ->
            val uid = auth.currentUser?.uid ?: error("Login Firebase diperlukan sebelum mengakses CCTV.")
            val ref = firestore.collection(SESSIONS).document(sessionId)
            val snapshot = transaction.get(ref)
            check(snapshot.exists() &&
                (snapshot.getString("ownerUid") == uid || snapshot.getString("viewerUid") == uid)
            ) { "Tidak memiliki akses ke sesi CCTV ini." }
            if (snapshot.getString("status") == CLOSED) {
                return@runTransaction false
            }
            transaction.update(ref, mapOf(
                "status" to CLOSED,
                "updatedAt" to FieldValue.serverTimestamp()
            ))
            true
        }

    suspend fun cancelViewerRequest(requestId: String): RequestCancellation {
        val viewerUid = requireUid()
        val ref = firestore.collection(REQUESTS).document(requestId)
        return firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            if (!snapshot.exists()) {
                return@runTransaction RequestCancellation(REQUEST_MISSING, null)
            }
            check(snapshot.getString("viewerUid") == viewerUid) {
                "Tidak memiliki akses ke permintaan CCTV ini."
            }
            val currentStatus = snapshot.getString("status") ?: REQUEST_PENDING
            if (currentStatus == REQUEST_PENDING) {
                transaction.update(ref, "status", REQUEST_CANCELLED)
                RequestCancellation(REQUEST_CANCELLED, null)
            } else {
                RequestCancellation(currentStatus, snapshot.getString("sessionId"))
            }
        }.awaitResult()
    }

    fun observeViewerRequest(
        requestId: String,
        onError: ((String) -> Unit)? = null,
        onChange: (ViewerRequest?) -> Unit
    ): ListenerRegistration {
        return firestore.collection(REQUESTS).document(requestId).addSnapshotListener { snapshot, error ->
            if (error != null) {
                onError?.invoke(error.localizedMessage ?: "Gagal membaca respons kamera.")
                return@addSnapshotListener
            }
            val owner = snapshot?.getString("ownerUid") ?: return@addSnapshotListener onChange(null)
            val viewer = snapshot.getString("viewerUid") ?: return@addSnapshotListener onChange(null)
            onChange(ViewerRequest(snapshot.id, owner, viewer, snapshot.getString("status") ?: REQUEST_PENDING,
                snapshot.getString("sessionId"), snapshot.getTimestamp("expiresAt")?.toDate()?.time))
        }
    }

    suspend fun createCameraSession(viewerUid: String): String {
        val ownerUid = requireUid()
        require(viewerUid.isNotBlank() && viewerUid != ownerUid) { "Viewer tidak valid." }
        val pairId = "${ownerUid}_${viewerUid}"
        val pair = firestore.collection(PAIRS).document(pairId).get().awaitResult()
        check(pair.exists() && pair.getString("ownerUid") == ownerUid
            && pair.getString("viewerUid") == viewerUid
            && pair.getString("status") == ACTIVE) { "Perangkat viewer tidak lagi tertaut." }

        val id = UUID.randomUUID().toString()
        firestore.collection(SESSIONS).document(id).set(mapOf(
            "ownerUid" to ownerUid,
            "viewerUid" to viewerUid,
            "status" to WAITING_OFFER,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
            "expiresAt" to com.google.firebase.Timestamp(java.util.Date(System.currentTimeMillis() + SESSION_TTL_MS)),
            "offerSdp" to null,
            "answerSdp" to null,
            "offerRevision" to 0,
            "answerRevision" to -1
        )).awaitResult()
        return id
    }

    suspend fun joinCameraSession(sessionId: String): Session {
        val viewerUid = requireUid()
        val ref = firestore.collection(SESSIONS).document(sessionId)
        val snapshot = ref.get().awaitResult()
        val session = snapshot.toSession() ?: error("Sesi CCTV tidak ditemukan.")
        check(session.viewerUid == viewerUid) { "Sesi ini bukan untuk perangkat Anda." }
        check(session.status != CLOSED) { "Sesi CCTV sudah ditutup." }
        check(snapshot.getTimestamp("expiresAt")?.toDate()?.time?.let { it > System.currentTimeMillis() } == true) {
            "Sesi CCTV sudah kedaluwarsa."
        }
        return session
    }

    fun observeSession(
        sessionId: String,
        onError: ((String) -> Unit)? = null,
        onChange: (Session?) -> Unit
    ): ListenerRegistration =
        firestore.collection(SESSIONS).document(sessionId).addSnapshotListener { snapshot, error ->
            if (error != null) {
                onError?.invoke(error.localizedMessage ?: "Gagal membaca signaling sesi CCTV.")
                return@addSnapshotListener
            }
            onChange(snapshot?.toSession())
        }

    /**
     * Viewer-side discovery for sessions addressed to this paired device.
     * The query is constrained by viewer UID and expiry so Firestore rules can
     * authorize the result without exposing other users' sessions.
     */
    fun observeSessionsForViewer(onSessions: (List<Session>) -> Unit): ListenerRegistration {
        val viewerUid = auth.currentUser?.uid
            ?: error("Login Firebase diperlukan sebelum mengakses CCTV.")
        return firestore.collection(SESSIONS)
            .whereEqualTo("viewerUid", viewerUid)
            .whereGreaterThan("expiresAt", com.google.firebase.Timestamp.now())
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                onSessions(snapshot.documents.mapNotNull { it.toSession() }
                    .filter { it.status != CLOSED })
            }
    }

    suspend fun publishOffer(sessionId: String, sdp: String, revision: Int) {
        require(sdp.isNotBlank() && revision >= 0)
        updateSession(sessionId, mapOf(
            "offerSdp" to sdp,
            "answerSdp" to null,
            "offerRevision" to revision,
            "answerRevision" to -1,
            "status" to OFFER_READY,
            "updatedAt" to FieldValue.serverTimestamp()
        ))
    }

    suspend fun publishAnswer(sessionId: String, sdp: String, revision: Int) {
        require(sdp.isNotBlank() && revision >= 0)
        updateSession(sessionId, mapOf(
            "answerSdp" to sdp,
            "answerRevision" to revision,
            "status" to ANSWER_READY,
            "updatedAt" to FieldValue.serverTimestamp()
        ))
    }

    suspend fun addIceCandidate(sessionId: String, fromCamera: Boolean, candidate: IceCandidate) {
        require(candidate.sdp.isNotBlank() && candidate.ufrag.isNotBlank())
        val uid = requireUid()
        val session = firestore.collection(SESSIONS).document(sessionId).get().awaitResult()
        check(session.exists() && (session.getString("ownerUid") == uid || session.getString("viewerUid") == uid)) {
            "Tidak memiliki akses ke sesi CCTV."
        }
        check(session.getString("status") != CLOSED) { "Sesi CCTV sudah ditutup." }
        val collection = if (fromCamera) CAMERA_CANDIDATES else VIEWER_CANDIDATES
        val data = mapOf(
            "sdp" to candidate.sdp,
            "sdpMid" to candidate.sdpMid,
            "sdpMLineIndex" to candidate.sdpMLineIndex,
            "revision" to candidate.revision,
            "ufrag" to candidate.ufrag,
            "createdAt" to FieldValue.serverTimestamp()
        )
        firestore.collection(SESSIONS).document(sessionId).collection(collection)
            .document(candidate.id.ifBlank { UUID.randomUUID().toString() }).set(data).awaitResult()
    }

    fun observeIceCandidates(
        sessionId: String,
        fromCamera: Boolean,
        onError: ((String) -> Unit)? = null,
        onCandidate: (IceCandidate) -> Unit
    ): ListenerRegistration {
        val collection = if (fromCamera) VIEWER_CANDIDATES else CAMERA_CANDIDATES
        return firestore.collection(SESSIONS).document(sessionId).collection(collection)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError?.invoke(error.localizedMessage ?: "Gagal membaca ICE candidate CCTV.")
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener
                snapshot.documentChanges.forEach { change ->
                    val doc = change.document
                    val sdp = doc.getString("sdp") ?: return@forEach
                    val ufrag = doc.getString("ufrag") ?: return@forEach
                    onCandidate(IceCandidate(
                        doc.id, sdp, doc.getString("sdpMid"),
                        (doc.getLong("sdpMLineIndex") ?: 0L).toInt(),
                        (doc.getLong("revision") ?: 0L).toInt(),
                        ufrag
                    ))
                }
            }
    }

    suspend fun closeSession(sessionId: String) {
        val uid = requireUid()
        val ref = firestore.collection(SESSIONS).document(sessionId)
        firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            check(snapshot.exists() &&
                (snapshot.getString("ownerUid") == uid || snapshot.getString("viewerUid") == uid)
            ) { "Tidak memiliki akses ke sesi CCTV." }
            if (snapshot.getString("status") == CLOSED) return@runTransaction false
            transaction.update(ref, mapOf(
                "status" to CLOSED,
                "updatedAt" to FieldValue.serverTimestamp()
            ))
            true
        }.awaitResult()
    }

    private suspend fun updateSession(sessionId: String, values: Map<String, Any?>) {
        val uid = requireUid()
        val ref = firestore.collection(SESSIONS).document(sessionId)
        firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            check(snapshot.exists() &&
                (snapshot.getString("ownerUid") == uid || snapshot.getString("viewerUid") == uid)
            ) { "Tidak memiliki akses ke sesi CCTV." }
            check(snapshot.getString("status") != CLOSED) { "Sesi CCTV sudah ditutup." }
            transaction.update(ref, values)
            true
        }.awaitResult()
    }

    private suspend fun requireUid(): String =
        auth.currentUser?.uid ?: error("Login Firebase diperlukan sebelum mengakses CCTV.")

    private fun DocumentSnapshot.toSession(): Session? {
        if (!exists()) return null
        val owner = getString("ownerUid") ?: return null
        val viewer = getString("viewerUid") ?: return null
        return Session(id, owner, viewer, getString("status") ?: WAITING_OFFER,
            getString("offerSdp"), getString("answerSdp"),
            (getLong("offerRevision") ?: 0L).toInt(),
            (getLong("answerRevision") ?: -1L).toInt())
    }

    private companion object {
        const val PAIRS = "cctv_pairs"
        const val PRESENCE = "cctv_presence"
        const val PRESENCE_TTL_MS = 60_000L
        const val SESSIONS = "cctv_sessions"
        const val REQUESTS = "cctv_requests"
        const val REQUEST_PENDING = "pending"
        const val REQUEST_ACCEPTED = "accepted"
        const val REQUEST_CANCELLED = "cancelled"
        const val REQUEST_MISSING = "missing"
        const val REQUEST_TTL_MS = 2L * 60L * 1000L
        const val CAMERA_CANDIDATES = "camera_candidates"
        const val VIEWER_CANDIDATES = "viewer_candidates"
        const val ACTIVE = "active"
        const val WAITING_OFFER = "waiting_offer"
        const val OFFER_READY = "offer_ready"
        const val ANSWER_READY = "answer_ready"
        const val CLOSED = "closed"
        const val SESSION_TTL_MS = 30L * 60L * 1000L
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
