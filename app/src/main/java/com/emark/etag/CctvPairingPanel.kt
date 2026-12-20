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

/** QR-first pairing: scanning a camera-generated QR immediately consumes and links the viewer. */
@Composable
fun CctvPairingPanel() {
    val repository = remember { PairingRepository() }
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf<PairingRepository.PairingCode?>(null) }
    var status by remember { mutableStateOf("Buat QR di HP kamera atau scan QR dari HP viewer.") }
    var busy by remember { mutableStateOf(false) }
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
                status = "Memverifikasi QR dan menghubungkan perangkat…"
                runCatching { repository.requestPairing(token) }
                    .onSuccess { ownerUid ->
                        status = "PAIRING BERHASIL. Terhubung ke HP kamera (${ownerUid.take(10)}…)."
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
            // Establish one stable anonymous Firebase identity before registering
            // either listener. Starting both observers concurrently can race two
            // anonymous sign-in attempts and leave the viewer query on a stale UID.
            repository.ensureSignedIn()
            pairedListener = repository.observePairedDevices { devices ->
                pairedDevices.clear()
                pairedDevices.addAll(devices)
            }
            cameraListener = repository.observePairedCameras { cameras ->
                pairedCameras.clear()
                pairedCameras.addAll(cameras)
                if (cameras.isNotEmpty()) {
                    status = "HP kamera tertaut siap digunakan. Tekan LIHAT CCTV."
                }
            }
        }.onFailure {
            status = "Gagal memuat perangkat tertaut: ${it.localizedMessage ?: "Firebase error"}"
        }
    }
    DisposableEffect(Unit) { onDispose { pairedListener?.remove(); cameraListener?.remove() } }

    val qrBitmap = remember(code?.token) {
        code?.token?.let { token ->
            runCatching { BarcodeEncoder().encodeBitmap(token, BarcodeFormat.QR_CODE, 720, 720) }.getOrNull()
        }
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
                "HP kamera tampilkan QR. HP viewer scan QR. Setelah terbaca, kedua perangkat langsung tertaut; QR hanya berlaku 5 menit dan sekali pakai.",
                color = PairingPanelMuted,
                fontSize = 13.sp
            )
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        status = "Menyiapkan QR pairing…"
                        var stage = "AUTH"
                        try {
                            code = repository.createPairingCode { current ->
                                stage = current
                                status = if (current == "AUTH") "Menghubungkan Firebase Authentication…" else "Menyimpan QR ke Cloud Firestore…"
                            }
                            status = "QR siap. Berlaku sampai ${SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(code!!.expiresAtMillis))}."
                        } catch (error: Exception) {
                            status = "Gagal pada ${if (stage == "AUTH") "Authentication" else "Firestore"}: ${error.localizedMessage ?: error.javaClass.simpleName}"
                        } finally { busy = false }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (busy) "MEMPROSES…" else "BUAT QR DI HP KAMERA") }

            qrBitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = "QR pairing e-Tag",
                    modifier = Modifier.size(240.dp).padding(8.dp)
                )
                Text("Tampilkan QR ini di HP kamera, lalu scan dari HP viewer.", color = PairingPanelMuted, fontSize = 12.sp)
            }

            OutlinedButton(
                onClick = {
                    val options = ScanOptions().apply {
                        setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        setPrompt("Arahkan kamera ke QR e-Tag dari HP kamera")
                        setBeepEnabled(false)
                        setOrientationLocked(false)
                    }
                    scanner.launch(options)
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("SCAN QR DI HP VIEWER") }

            if (pairedDevices.isNotEmpty()) {
                Text("PERANGKAT TERTAUT", color = PairingPanelAccent, fontSize = 12.sp)
                pairedDevices.forEach { device ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Viewer: ${device.viewerUid}", color = Color.White, fontSize = 11.sp)
                            Text("Akses aktif", color = PairingPanelMuted, fontSize = 11.sp)
                        }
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
            if (pairedCameras.isNotEmpty()) {
                Text("HP KAMERA TERTAUT", color = PairingPanelAccent, fontSize = 12.sp)
                pairedCameras.forEach { camera ->
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text("Kamera: ${camera.ownerUid}", color = Color.White, fontSize = 11.sp)
                        Text("Tertaut • siap dipilih untuk CCTV remote", color = PairingPanelMuted, fontSize = 11.sp)
                    }
                }
            }
            if (pairedCameras.isNotEmpty()) {
                CctvViewerPanel(cameras = pairedCameras.toList())
            }

            Text(status, color = PairingPanelMuted, fontSize = 12.sp)
        }
    }
}
