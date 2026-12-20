package com.emark.etag.cctv

import com.google.android.gms.tasks.Task
import com.google.firebase.functions.FirebaseFunctions
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.PeerConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Obtains per-pair, short-lived TURN credentials from the authenticated backend. */
class CctvIceServerProvider(
    private val functions: FirebaseFunctions = FirebaseFunctions.getInstance()
) {
    suspend fun fetch(ownerUid: String, viewerUid: String): List<PeerConnection.IceServer> {
        val result = functions.getHttpsCallable("getCctvIceServers")
            .call(mapOf("ownerUid" to ownerUid, "viewerUid" to viewerUid))
            .awaitResult()
        val payload = result.data as? Map<*, *>
            ?: error("Respons konfigurasi ICE dari backend tidak valid.")
        val rawServers = payload["iceServers"] as? List<*>
            ?: error("Backend tidak mengirim daftar ICE server.")
        var hasTurn = false
        val servers = rawServers.flatMap { raw ->
            val item = raw as? Map<*, *> ?: return@flatMap emptyList()
            val urls = when (val value = item["urls"]) {
                is String -> listOf(value)
                is List<*> -> value.filterIsInstance<String>()
                else -> emptyList()
            }
            val username = item["username"] as? String
            val credential = item["credential"] as? String
            urls.filter(String::isNotBlank).map { url ->
                if (url.startsWith("turn:", true) || url.startsWith("turns:", true)) hasTurn = true
                val builder = PeerConnection.IceServer.builder(url)
                if (!username.isNullOrBlank() && !credential.isNullOrBlank()) {
                    builder.setUsername(username).setPassword(credential)
                }
                builder.createIceServer()
            }
        }
        check(servers.isNotEmpty()) { "Backend belum mengonfigurasi server ICE." }
        check(hasTurn) { "TURN belum dikonfigurasi. Koneksi lintas NAT belum dapat dijamin." }
        return servers
    }
}
private suspend fun <T> Task<T>.awaitResult(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (!continuation.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                @Suppress("UNCHECKED_CAST")
                continuation.resume(task.result as T)
            } else continuation.resumeWithException(task.exception ?: IllegalStateException("Gagal mengambil TURN."))
        }
    }
