package com.emark.etag

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.emark.etag.cctv.PairingRepository
import com.google.firebase.firestore.ListenerRegistration
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val PairingPanelBackground = Color(0xFF111A2A)
private val PairingPanelAccent = Color(0xFF45D6E8)
private val PairingPanelMuted = Color(0xFF91A0B8)

/**
 * One-time device linking plus an always-visible, direct viewer experience.
 * Pairing tools stay collapsed after a camera has been linked.
 */
@Composable
fun CctvPairingPanel() {
    val repository = remember { PairingRepository() }
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf<PairingRepository.PairingCode?>(null) }
    var status by remember { mutableStateOf("Perangkat tertaut akan muncul otomatis di sini.") }
    var busy by remember { mutableStateOf(false) }
    var loadingCameras by remember { mutableStateOf(true) }
    var cameraLoadError by remember { mutableStateOf<String?>(null) }
    var showPairingTools by remember { mutableStateOf(false) }
    var pairedListener by remember { mutableStateOf<ListenerRegistration?>(null) }
    var cameraListener by remember { mutableStateOf<ListenerRegistration?>(null) }
    val pairedDevices = remember { mutableStateListOf<PairingRepository.PairedDevice>() }
    val pairedCameras = remember { mutableStateListOf<PairingRepository.PairedCamera>() }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val token = result.contents
        if (token.isNullOrBlank()) {
            status = "Pemindaian dibatalkan."
        } else {
            scope.launch {
                busy = true
                status = "Menghubungkan perangkat…"
                runCatching { repository.requestPairing(token) }
                    .onSuccess {
                        status = "Perangkat berhasil ditautkan. Tidak perlu pairing ulang."
                        showPairingTools = false
                    }
                    .onFailure { error ->
                        status = "Pairing gagal: ${error.localizedMessage ?: "Firebase error"}"
                    }
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching {
            repository.ensureSignedIn()
            pairedListener = repository.observePairedDevices(
                onDevices = { devices ->
                    pairedDevices.clear()
                    pairedDevices.addAll(devices)
                },
                onError = { error ->
                    status = "Daftar perangkat pemantau gagal dimuat: $error"
                }
            )
            cameraListener = repository.observePairedCameras(
                onCameras = { cameras ->
                    loadingCameras = false
                    cameraLoadError = null
                    pairedCameras.clear()
                    pairedCameras.addAll(cameras)
                    if (cameras.isNotEmpty()) {
                        status = "Kamera tertaut siap. Tekan LIHAT LIVE untuk mulai."
                    }
                },
                onError = { error ->
                    loadingCameras = false
                    cameraLoadError = error
                    status = "Daftar kamera gagal dimuat: $error"
                }
            )
        }.onFailure {
            loadingCameras = false
            cameraLoadError = it.localizedMessage ?: "Firebase error"
            status = "Perangkat gagal dimuat: ${it.localizedMessage ?: "Firebase error"}"
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            pairedListener?.remove()
            cameraListener?.remove()
        }
    }

    val qrBitmap = remember(code?.token) {
        code?.token?.let { token ->
            runCatching {
                BarcodeEncoder().encodeBitmap(token, BarcodeFormat.QR_CODE, 720, 720)
            }.getOrNull()
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = PairingPanelBackground,
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("CCTV REMOTE", color = PairingPanelAccent, fontSize = 12.sp)
            if (pairedCameras.isNotEmpty()) {
                Text("Pilih kamera untuk melihat tayangan langsung.", color = PairingPanelMuted, fontSize = 13.sp)
                CctvViewerPanel(cameras = pairedCameras.toList())
            } else {
                Text(
                    when {
                        loadingCameras -> "Memuat perangkat tertaut…"
                        cameraLoadError != null -> "Gagal memuat kamera: $cameraLoadError"
                        else -> "Belum ada kamera tertaut. Tautkan sekali, lalu kamera akan selalu muncul di sini."
                    },
                    color = PairingPanelMuted,
                    fontSize = 13.sp
                )
            }

            OutlinedButton(
                onClick = { showPairingTools = !showPairingTools },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (showPairingTools) "TUTUP PENGATURAN PERANGKAT" else "＋  TAUTKAN PERANGKAT")
            }

            if (showPairingTools) {
                Text("PAIRING HANYA SEKALI", color = PairingPanelAccent, fontSize = 12.sp)
                Text(
                    "Di HP kamera, buat QR. Di HP pemantau, scan QR tersebut. Setelah tertaut, perangkat tersimpan.",
                    color = PairingPanelMuted,
                    fontSize = 12.sp
                )
                Button(
                    onClick = {
                        scope.launch {
                            busy = true
                            status = "Menyiapkan kode perangkat…"
                            try {
                                code = repository.createPairingCode()
                                status = "QR siap dipindai dari HP pemantau."
                            } catch (error: Exception) {
                                status = "QR gagal dibuat: ${error.localizedMessage ?: error.javaClass.simpleName}"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "MENYIAPKAN…" else "BUAT QR • HP KAMERA") }

                qrBitmap?.let { bitmap ->
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "QR pairing e-Tag",
                        modifier = Modifier.size(220.dp).padding(6.dp)
                    )
                    Text(
                        "Tampilkan QR ini di HP kamera. Kode berlaku 5 menit dan hanya dipakai sekali.",
                        color = PairingPanelMuted,
                        fontSize = 12.sp
                    )
                }

                OutlinedButton(
                    onClick = {
                        val options = ScanOptions().apply {
                            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            setPrompt("Scan QR dari HP kamera")
                            setBeepEnabled(false)
                            setOrientationLocked(false)
                        }
                        scanner.launch(options)
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("SCAN QR • HP PEMANTAU") }

                if (pairedDevices.isNotEmpty()) {
                    Text("AKSES PEMANTAU TERTAUT", color = PairingPanelAccent, fontSize = 12.sp)
                    pairedDevices.forEach { device ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Perangkat pemantau", color = Color.White, fontSize = 12.sp)
                                Text("Akses aktif", color = PairingPanelMuted, fontSize = 11.sp)
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        runCatching { repository.revokeViewer(device.viewerUid) }
                                            .onSuccess { status = "Akses perangkat berhasil dicabut." }
                                            .onFailure {
                                                status = "Gagal mencabut akses: ${it.localizedMessage ?: "Firebase error"}"
                                            }
                                        busy = false
                                    }
                                }
                            ) { Text("CABUT") }
                        }
                    }
                }
            }
            Text(status, color = PairingPanelMuted, fontSize = 11.sp)
        }
    }
}
