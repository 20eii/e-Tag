package com.emark.etag

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner

private val CctvPanel = Color(0xFF111A2A)
private val CctvCyan = Color(0xFF45D6E8)
private val CctvMuted = Color(0xFF91A0B8)

/**
 * First CCTV milestone: an explicitly started local CameraX preview.
 *
 * This is intentionally not advertised as remote streaming or background CCTV yet.
 * Remote WebRTC, authenticated pairing, recording, and the camera foreground
 * service are separate follow-up milestones.
 */
@Composable
fun CctvCameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var previewRequested by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            cameraError = null
            previewRequested = true
        } else {
            previewRequested = false
            cameraError = "Izin kamera ditolak. Aktifkan izin Kamera melalui Pengaturan aplikasi."
        }
    }

    DisposableEffect(previewRequested, lifecycleOwner, context) {
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        var boundPreview: Preview? = null

        if (previewRequested) {
            try {
                val providerFuture = ProcessCameraProvider.getInstance(context)
                providerFuture.addListener({
                    if (!disposed) {
                        try {
                            val provider = providerFuture.get()
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            provider.unbindAll()
                            provider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview
                            )
                            boundProvider = provider
                            boundPreview = preview
                            cameraError = null
                        } catch (error: Exception) {
                            previewRequested = false
                            cameraError = error.localizedMessage
                                ?: "Kamera tidak dapat dijalankan pada perangkat ini."
                        }
                    }
                }, ContextCompat.getMainExecutor(context))
            } catch (error: Exception) {
                previewRequested = false
                cameraError = error.localizedMessage
                    ?: "Gagal menyiapkan kamera."
            }
        }

        onDispose {
            disposed = true
            val provider = boundProvider
            val preview = boundPreview
            if (provider != null && preview != null) {
                provider.unbind(preview)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = CctvPanel,
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "M5 • CCTV RUMAH",
                    color = CctvCyan,
                    fontSize = 12.sp,
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    "Fondasi kamera lokal",
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    "Tahap ini menguji kamera perangkat. Live streaming jarak jauh belum aktif; koneksi aman WebRTC dan pairing akan dibangun setelah preview lokal lolos uji.",
                    color = CctvMuted,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp)
                .background(Color.Black, RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (previewRequested) {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxWidth().height(270.dp)
                )
            } else {
                Text(
                    "Preview kamera belum aktif",
                    color = CctvMuted,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        Button(
            onClick = {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    cameraError = null
                    previewRequested = true
                } else {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = CctvCyan,
                contentColor = Color(0xFF080D18)
            ),
            enabled = !previewRequested
        ) {
            Text("MULAI PREVIEW KAMERA")
        }

        OutlinedButton(
            onClick = { previewRequested = false },
            modifier = Modifier.fillMaxWidth(),
            enabled = previewRequested
        ) {
            Text("HENTIKAN KAMERA")
        }

        Text(
            if (previewRequested) "Status: kamera lokal aktif • belum tersambung ke monitor"
            else "Status: kamera lokal berhenti",
            color = if (previewRequested) CctvCyan else CctvMuted,
            style = MaterialTheme.typography.bodySmall
        )

        cameraError?.let {
            Text(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
        }

        Spacer(Modifier.height(4.dp))
        Text(
            "Catatan: jangan tinggalkan kamera aktif tanpa memastikan izin, indikator Android, dan kondisi perangkat. Mode 24 jam memerlukan layanan foreground kamera yang sesuai aturan Android.",
            color = CctvMuted,
            style = MaterialTheme.typography.bodySmall
        )
    }
}
