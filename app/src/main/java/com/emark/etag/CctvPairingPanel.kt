package com.emark.etag

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.emark.etag.cctv.PairingRepository
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val PairingPanelBackground = Color(0xFF111A2A)
private val PairingPanelAccent = Color(0xFF45D6E8)
private val PairingPanelMuted = Color(0xFF91A0B8)

/** Manual-code pairing UI. A viewer receives no access until the camera owner approves. */
@Composable
fun CctvPairingPanel() {
    val repository = remember { PairingRepository() }
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf<PairingRepository.PairingCode?>(null) }
    var enteredToken by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Pairing belum dimulai.") }
    var busy by remember { mutableStateOf(false) }
    var listener by remember { mutableStateOf<ListenerRegistration?>(null) }
    var pairedListener by remember { mutableStateOf<ListenerRegistration?>(null) }
    var approvalListener by remember { mutableStateOf<ListenerRegistration?>(null) }
    val pairedDevices = remember { mutableStateListOf<PairingRepository.PairedDevice>() }
    val requests = remember { mutableStateListOf<PairingRepository.PairingRequest>() }

    LaunchedEffect(Unit) {
        runCatching {
            listener = repository.observeRequests { request ->
                if (requests.none { it.viewerUid == request.viewerUid }) requests.add(request)
            }
            pairedListener = repository.observePairedDevices { devices ->
                pairedDevices.clear()
                pairedDevices.addAll(devices)
            }
        }.onFailure {
            status = "Gagal menyiapkan permintaan pairing: ${it.localizedMessage ?: "Firebase error"}"
        }
    }
    DisposableEffect(Unit) {
        onDispose { listener?.remove(); pairedListener?.remove(); approvalListener?.remove() }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = PairingPanelBackground,
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("PAIRING PERANGKAT", color = PairingPanelAccent, fontSize = 12.sp)
            Text(
                "HP kamera membuat kode. HP viewer memasukkan kode tersebut. Akses hanya aktif setelah disetujui di HP kamera.",
                color = PairingPanelMuted,
                fontSize = 13.sp
            )

            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        status = "Memulai Firebase Authentication…"
                        var stage = "AUTH"
                        try {
                            val result = repository.createPairingCode { currentStage ->
                                stage = currentStage
                                status = if (currentStage == "AUTH") "Menghubungkan Firebase Authentication…" else "Login berhasil. Menyimpan kode ke Cloud Firestore…"
                            }.let { result ->
                                result
                            }
                            code = result
                            status = "Kode dibuat. Berlaku sampai ${SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(result.expiresAtMillis))}."
                        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                            status = "Waktu habis pada tahap ${if (stage == "AUTH") "Firebase Authentication" else "Cloud Firestore"}. Periksa koneksi dan konfigurasi layanan tersebut."
                        } catch (error: Exception) {
                            val detail = error.localizedMessage ?: error.javaClass.simpleName
                            status = "Gagal pada tahap ${if (stage == "AUTH") "Authentication" else "Firestore"}: $detail"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy
            ) { Text(if (busy) "MEMPROSES…" else "BUAT KODE DI HP KAMERA") }

            code?.let {
                Text("KODE PAIRING", color = PairingPanelMuted, fontSize = 11.sp)
                Text(it.token, color = Color.White, fontSize = 16.sp)
                Text("Masukkan kode ini secara manual di HP viewer. Jangan bagikan ke orang lain.", color = PairingPanelMuted, fontSize = 12.sp)
            }

            if (requests.isNotEmpty()) {
                Text("PERMINTAAN MASUK", color = PairingPanelAccent, fontSize = 12.sp)
                requests.toList().forEach { request ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Viewer: ${request.viewerUid.take(12)}…", color = Color.White, fontSize = 12.sp)
                            Text("Periksa identitas perangkat sebelum menyetujui.", color = PairingPanelMuted, fontSize = 11.sp)
                        }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    runCatching { repository.approveViewer(request.pairingId, request.viewerUid) }
                                        .onSuccess {
                                            requests.removeAll { it.viewerUid == request.viewerUid }
                                            status = "Permintaan disetujui. Fondasi persetujuan tersimpan."
                                        }
                                        .onFailure {
                                            status = "Persetujuan gagal: ${it.localizedMessage ?: "Firebase error"}"
                                        }
                                    busy = false
                                }
                            }
                        ) { Text("SETUJUI") }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    runCatching { repository.rejectViewer(request.pairingId, request.viewerUid) }
                                        .onSuccess {
                                            requests.removeAll { it.viewerUid == request.viewerUid }
                                            status = "Permintaan pairing ditolak."
                                        }
                                        .onFailure {
                                            status = "Penolakan gagal: ${it.localizedMessage ?: "Firebase error"}"
                                        }
                                    busy = false
                                }
                            }
                        ) { Text("TOLAK") }
                    }
                }
            }

            if (pairedDevices.isNotEmpty()) {
                Text("PERANGKAT TERTAUT", color = PairingPanelAccent, fontSize = 12.sp)
                pairedDevices.forEach { device ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Viewer: ${device.viewerUid}", color = Color.White, fontSize = 12.sp)
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    runCatching { repository.revokeViewer(device.viewerUid) }
                                        .onSuccess { status = "Akses viewer berhasil dicabut." }
                                        .onFailure { status = "Pencabutan gagal: ${it.localizedMessage ?: "Firebase error"}" }
                                    busy = false
                                }
                            }
                        ) { Text("CABUT AKSES") }
                    }
                }
            }

            OutlinedTextField(
                value = enteredToken,
                onValueChange = { enteredToken = it.trim() },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Kode dari HP kamera") },
                singleLine = true
            )
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && enteredToken.isNotBlank(),
                onClick = {
                    scope.launch {
                        busy = true
                        val submittedToken = enteredToken
                        try {
                            repository.requestPairing(submittedToken)
                            approvalListener?.remove()
                            approvalListener = repository.observeApproval(submittedToken) { approved ->
                                if (approved) status = "PAIRING DISETUJUI. Perangkat viewer sudah terhubung."
                            }
                            status = "Permintaan terkirim. Tunggu persetujuan di HP kamera."
                            enteredToken = ""
                        } catch (error: Exception) {
                            status = "Permintaan gagal: ${error.localizedMessage ?: "Firebase error"}"
                        }
                        busy = false
                    }
                }
            ) { Text("AJUKAN PAIRING DARI HP VIEWER") }

            Text(status, color = PairingPanelMuted, fontSize = 12.sp)
        }
    }
}
