package com.emark.etag

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.emark.etag.week1.NearbyTag
import com.emark.etag.week1.TagAdvertiser
import com.emark.etag.week1.TagScanner
import com.emark.etag.week2.RadarDistanceMapper
import com.emark.etag.week2.RssiSmoother
import com.emark.etag.week4.Week4TagService

private val Ink = Color(0xFF080D18)
private val Panel = Color(0xFF111A2A)
private val Cyan = Color(0xFF45D6E8)
private val Muted = Color(0xFF91A0B8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ETagApp() }
    }
}

private data class ETagTab(val label: String, val icon: ImageVector)

@Composable
private fun ETagApp() {
    val context = LocalContext.current
    val tabs = listOf(
        ETagTab("Tag", Icons.Rounded.Bluetooth),
        ETagTab("Radar", Icons.Rounded.Explore),
        ETagTab("Peta", Icons.Rounded.Map),
        ETagTab("Guardian", Icons.Rounded.Security)
    )
    var selected by remember { mutableIntStateOf(0) }
    var tagActive by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var lostMode by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Siap. Pilih mode Tag atau pencarian.") }
    var nearby by remember { mutableStateOf<List<NearbyTag>>(emptyList()) }
    val smoother = remember { RssiSmoother() }
    var smoothedRssi by remember { mutableIntStateOf(0) }
    val activeTag = nearby.firstOrNull()
    val radar = RadarDistanceMapper.map(smoothedRssi)

    val advertiser = remember {
        TagAdvertiser(context.applicationContext) { active, message ->
            tagActive = active
            status = message
        }
    }
    val scanner = remember {
        TagScanner(context.applicationContext,
            onTags = { tags ->
                nearby = tags
                smoothedRssi = tags.firstOrNull()?.let { smoother.update(it.rssi) } ?: 0
            },
            onStatus = { status = it })
    }

    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
    }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val bluetoothGranted = requiredPermissions.filter {
            it != Manifest.permission.POST_NOTIFICATIONS
        }.all { grants[it] == true || ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        if (!bluetoothGranted) {
            status = "Izin Bluetooth/Lokasi ditolak. Aktifkan melalui Pengaturan aplikasi."
            pendingAction = null
        } else {
            val action = pendingAction
            pendingAction = null
            when (action) {
                "advertise" -> advertiser.start()
                "scan" -> scanning = scanner.start()
                "lost" -> {
                    try {
                        advertiser.stop()
                        val intent = android.content.Intent(context, Week4TagService::class.java)
                        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
                        lostMode = true
                    } catch (_: Exception) { status = "Lost Mode gagal dimulai. Periksa izin perangkat." }
                }
            }
        }
    }

    fun requestThen(action: String) {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            when (action) {
                "advertise" -> advertiser.start()
                "scan" -> scanning = scanner.start()
                "lost" -> {
                    try {
                        advertiser.stop()
                        val intent = android.content.Intent(context, Week4TagService::class.java)
                        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
                        lostMode = true
                    } catch (_: Exception) { status = "Lost Mode gagal dimulai. Periksa izin perangkat." }
                }
            }
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            advertiser.stop()
            scanner.stop()
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(background = Ink, surface = Panel, primary = Cyan, onBackground = Color.White, onSurface = Color.White)) {
        Scaffold(
            containerColor = Ink,
            bottomBar = {
                NavigationBar(containerColor = Panel) {
                    tabs.forEachIndexed { index, tab ->
                        NavigationBarItem(
                            selected = selected == index,
                            onClick = { selected = index },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp, vertical = 18.dp)) {
                Text("e-TAG", color = Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Spacer(Modifier.height(8.dp))
                Text(listOf("Perangkat Tag", "Radar & Kedekatan", "Peta Lokasi", "Guardian Center")[selected],
                    color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(20.dp))
                when (selected) {
                    0 -> {
                        ModuleCard("M1 • BLUETOOTH TAG", "HP A aktif sebagai Tag, HP B mencari berdasarkan service UUID BLE.")
                        Spacer(Modifier.height(14.dp))
                        StatusCard(status, tagActive)
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = { if (tagActive) advertiser.stop() else requestThen("advertise") },
                            modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Ink)) {
                            Text(if (tagActive) "HENTIKAN TAG" else "MULAI JADI TAG", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(onClick = { if (scanning) { scanner.stop(); scanning = false } else requestThen("scan") },
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (scanning) "HENTIKAN PENCARIAN" else "MULAI CARI TAG")
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("TAG TERDETEKSI • ${nearby.size}", color = Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(nearby, key = { it.address }) { tag ->
                                Surface(color = Panel, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(14.dp)) {
                                        Text(tag.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                                        Text("${tag.address}  •  RSSI ${tag.rssi} dBm", color = Muted, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                    1 -> {
                        ModuleCard("M2 • RADAR", "Radar memakai RSSI BLE yang dihaluskan EMA. Estimasi meter hanya perkiraan dan dipengaruhi dinding, posisi, serta antena HP.")
                        Spacer(Modifier.height(14.dp))
                        StatusCard(if (activeTag == null) "Belum ada Tag. Jalankan pencarian pada tab Tag." else "${radar.zone.label} • ${radar.formattedDistance}", activeTag != null)
                        Spacer(Modifier.height(12.dp))
                        Text("Sinyal: ${radar.rssiDbm} dBm", color = Color.White, fontSize = 18.sp)
                        Text("Tag terpantau: ${activeTag?.name ?: "—"}", color = Muted)
                    }
                    2 -> ModuleCard("M3 • PETA FIREBASE", "Modul peta dan sinkronisasi lokasi real-time membutuhkan konfigurasi Firebase project (google-services.json), izin lokasi, dan persetujuan berbagi lokasi. Belum tersambung sampai konfigurasi proyek tersedia.")
                    else -> {
                        ModuleCard("M4 • GUARDIAN & LOST MODE", "Lost Mode menjaga iklan BLE tetap aktif melalui foreground service dan memperbarui notifikasi status Bluetooth, internet, GPS, serta baterai secara berkala.")
                        Spacer(Modifier.height(14.dp))
                        StatusCard(if (lostMode) "Lost Mode sedang berjalan di latar depan." else "Lost Mode belum aktif.", lostMode)
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = {
                                if (lostMode) {
                                    context.stopService(android.content.Intent(context, Week4TagService::class.java))
                                    lostMode = false
                                } else requestThen("lost")
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = if (lostMode) Color(0xFFB94747) else Cyan, contentColor = if (lostMode) Color.White else Ink)
                        ) { Text(if (lostMode) "MATIKAN LOST MODE" else "AKTIFKAN LOST MODE", fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModuleCard(title: String, description: String) {
    Surface(modifier = Modifier.fillMaxWidth(), color = Panel, shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
            Text(description, color = Color.White, fontSize = 15.sp, lineHeight = 22.sp)
        }
    }
}

@Composable
private fun StatusCard(message: String, active: Boolean) {
    Surface(modifier = Modifier.fillMaxWidth(), color = Panel, shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(if (active) Cyan else Muted, RoundedCornerShape(50)))
            Spacer(Modifier.width(10.dp))
            Text(message, color = Color.White, fontSize = 13.sp)
        }
    }
}
