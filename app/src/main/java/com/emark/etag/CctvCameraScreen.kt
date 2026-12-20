package com.emark.etag

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.emark.etag.cctv.CctvLiveStandbyService

private val CctvPanel = Color(0xFF111A2A)
private val CctvCyan = Color(0xFF45D6E8)
private val CctvMuted = Color(0xFF91A0B8)
private val CctvRed = Color(0xFFFF5252)

/** Remote-only CCTV screen: one-time pairing, camera standby and live viewer. */
@Composable
fun CctvCameraScreen() {
    val context = LocalContext.current
    var remoteStandby by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("CCTV remote belum diaktifkan.") }

    fun startRemoteStandby() {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CctvLiveStandbyService::class.java)
            )
        }.onFailure {
            status = "CCTV gagal diaktifkan: ${it.localizedMessage ?: "periksa izin kamera"}"
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted || Build.VERSION.SDK_INT < 33) startRemoteStandby()
        else status = "Izin notifikasi diperlukan untuk menampilkan status CCTV."
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else startRemoteStandby()
        } else {
            status = "Izin kamera ditolak. Aktifkan izin Kamera untuk memakai CCTV remote."
        }
    }

    fun requestCameraAndNotifications() {
        val cameraGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!cameraGranted) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startRemoteStandby()
        }
    }

    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences(
            CctvLiveStandbyService.STATE_PREFS, Context.MODE_PRIVATE
        )
        remoteStandby = prefs.getBoolean(CctvLiveStandbyService.KEY_RUNNING, false)
        status = prefs.getString(CctvLiveStandbyService.KEY_STATUS, status) ?: status
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == CctvLiveStandbyService.ACTION_STATE) {
                    remoteStandby = intent.getBooleanExtra(
                        CctvLiveStandbyService.KEY_RUNNING, false
                    )
                    status = intent.getStringExtra(CctvLiveStandbyService.KEY_STATUS) ?: status
                }
            }
        }
        val filter = IntentFilter(CctvLiveStandbyService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CctvPairingPanel()

        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = CctvPanel,
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "PERANGKAT INI SEBAGAI KAMERA",
                    color = CctvCyan,
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    if (remoteStandby) {
                        "Kamera aktif dan siap menerima permintaan LIHAT LIVE dari perangkat tertaut."
                    } else {
                        "Aktifkan CCTV agar perangkat pemantau yang sudah tertaut dapat melihat tayangan langsung."
                    },
                    color = CctvMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = {
                        if (remoteStandby) {
                            status = "Menghentikan CCTV remote…"
                            context.startService(
                                Intent(context, CctvLiveStandbyService::class.java)
                                    .setAction(CctvLiveStandbyService.ACTION_STOP)
                            )
                        } else requestCameraAndNotifications()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (remoteStandby) CctvRed else CctvCyan,
                        contentColor = if (remoteStandby) Color.White else Color(0xFF080D18)
                    )
                ) {
                    Text(if (remoteStandby) "HENTIKAN CCTV" else "AKTIFKAN CCTV")
                }
                Text(status, color = CctvMuted, fontSize = 11.sp)
            }
        }
    }
}
