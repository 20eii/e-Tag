package com.emark.etag

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.emark.etag.week1.NearbyTag
import com.emark.etag.week1.TagAdvertiser
import com.emark.etag.week1.TagScanner
import com.emark.etag.week2.RadarDistanceMapper
import com.emark.etag.week2.RssiSmoother
import com.emark.etag.week3.LocalLocationStore
import com.emark.etag.week3.LocationRepository
import com.emark.etag.week3.TagLocation
import com.emark.etag.week3.FirebaseFirestoreLocationDataSource
import kotlinx.coroutines.launch
import com.emark.etag.week4.GuardianStatusMonitor
import com.emark.etag.week4.Week4TagService
import java.text.DateFormat
import java.util.Date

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
        ETagTab("Guardian", Icons.Rounded.Security),
        ETagTab("CCTV", Icons.Rounded.Videocam)
    )
    var selected by remember { mutableIntStateOf(0) }
    var tagActive by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var lostMode by remember { mutableStateOf(Week4TagService.isMarkedRunning(context)) }
    var status by remember { mutableStateOf("Siap. Pilih mode Tag atau pencarian.") }
    var nearby by remember { mutableStateOf<List<NearbyTag>>(emptyList()) }
    // Each nearby BLE device gets an independent RSSI history.
    val rssiSmoothers = remember { mutableMapOf<String, RssiSmoother>() }
    var smoothedRssi by remember { mutableIntStateOf(0) }
    val locationRepository = remember { LocationRepository(context.applicationContext, LocalLocationStore(context.applicationContext)) }
    val firebaseLocationSource = remember { FirebaseFirestoreLocationDataSource() }
    val coroutineScope = rememberCoroutineScope()
    var cloudStatus by remember { mutableStateOf("Sinkronisasi cloud belum dimulai.") }
    var savedLocation by remember { mutableStateOf(locationRepository.cached()) }
    var locationMessage by remember { mutableStateOf("Lokasi belum diambil.") }
    val guardianMonitor = remember { GuardianStatusMonitor(context.applicationContext) }
    var guardianStatus by remember { mutableStateOf(guardianMonitor.snapshot()) }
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
                val active = tags.firstOrNull()
                val presentAddresses = tags.mapTo(mutableSetOf()) { it.address }
                rssiSmoothers.keys.retainAll(presentAddresses)
                val filteredByAddress = tags.associate { tag ->
                    tag.address to rssiSmoothers.getOrPut(tag.address) { RssiSmoother() }.update(tag.rssi)
                }
                smoothedRssi = active?.let { filteredByAddress[it.address] } ?: 0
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
    val locationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (locationRepository.hasLocationPermission()) {
            locationMessage = "Meminta lokasi perangkat…"
            locationRepository.requestCurrentLocation { location ->
                savedLocation = location
                locationMessage = if (location == null) "Lokasi belum tersedia. Periksa GPS dan coba lagi." else "Lokasi tersimpan di perangkat."
                if (location != null) {
                    coroutineScope.launch {
                        cloudStatus = "Mengirim lokasi ke Firebase…"
                        cloudStatus = runCatching {
                            firebaseLocationSource.publish(location)
                            "Lokasi berhasil disinkronkan ke cloud pribadi."
                        }.getOrElse { error ->
                            "Cloud belum tersinkron: " + (error.localizedMessage ?: "periksa Firebase Auth/Firestore")
                        }
                    }
                }
            }
        } else locationMessage = "Izin lokasi ditolak. Lokasi tidak diambil."
    }
    fun captureLocation() {
        if (locationRepository.hasLocationPermission()) {
            locationMessage = "Meminta lokasi perangkat…"
            locationRepository.requestCurrentLocation { location ->
                savedLocation = location
                locationMessage = if (location == null) "Lokasi belum tersedia. Periksa GPS dan coba lagi." else "Lokasi tersimpan di perangkat."
                if (location != null) {
                    coroutineScope.launch {
                        cloudStatus = "Mengirim lokasi ke Firebase…"
                        cloudStatus = runCatching {
                            firebaseLocationSource.publish(location)
                            "Lokasi berhasil disinkronkan ke cloud pribadi."
                        }.getOrElse { error ->
                            "Cloud belum tersinkron: " + (error.localizedMessage ?: "periksa Firebase Auth/Firestore")
                        }
                    }
                }
            }
        } else locationPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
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

    DisposableEffect(context) {
        val prefs = context.getSharedPreferences(Week4TagService.STATE_PREFS, Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == Week4TagService.KEY_RUNNING) {
                lostMode = Week4TagService.isMarkedRunning(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        lostMode = Week4TagService.isMarkedRunning(context)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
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
                Text(listOf("Perangkat Tag", "Radar & Kedekatan", "Peta Lokasi", "Guardian Center", "CCTV Rumah")[selected],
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
                    2 -> {
                        ModuleCard("M3 • PETA LOKASI", "Ambil koordinat perangkat dan simpan lokal agar tetap tersedia tanpa Firebase. Peta memerlukan internet untuk memuat ubin.")
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { captureLocation() }, modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Ink)) {
                            Text("AMBIL / PERBARUI LOKASI", fontWeight = FontWeight.Bold)
                        }
                        Text(locationMessage, color = Muted, fontSize = 12.sp)
                        savedLocation?.let { loc ->
                            Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text("LOKASI TERSIMPAN • OFFLINE", color = Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Text("%.6f, %.6f".format(loc.latitude, loc.longitude), color = Color.White, fontWeight = FontWeight.SemiBold)
                                    Text("Akurasi: ${loc.accuracyMeters?.let { "%.0f m".format(it) } ?: "—"} • ${DateFormat.getDateTimeInstance().format(Date(loc.capturedAtMillis))}", color = Muted, fontSize = 11.sp)
                                }
                            }
                            LocationMap(loc)
                        } ?: Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.fillMaxWidth().height(210.dp), contentAlignment = Alignment.Center) {
                                Text("Belum ada koordinat. Tekan Ambil Lokasi.", color = Muted)
                            }
                        }
                        ModuleCard("FIREBASE • CLOUD BACKUP", "Lokasi disimpan lokal terlebih dahulu, lalu dicadangkan ke Firestore menggunakan akun anonim per instalasi.")
                        Text(cloudStatus, color = Muted, fontSize = 12.sp)
                        if (savedLocation != null) {
                            OutlinedButton(
                                onClick = {
                                    val locationToSync = savedLocation
                                    if (locationToSync != null) {
                                        coroutineScope.launch {
                                            cloudStatus = "Mengirim ulang lokasi tersimpan ke Firebase…"
                                            cloudStatus = runCatching {
                                                firebaseLocationSource.publish(locationToSync)
                                                "Lokasi tersimpan berhasil dicadangkan ke cloud pribadi."
                                            }.getOrElse { error ->
                                                "Cloud belum tersinkron: " + (error.localizedMessage ?: "periksa Firebase Auth/Firestore")
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("COBA SINKRONKAN ULANG")
                            }
                        }
                    }
                    3 -> {
                        ModuleCard("M4 • GUARDIAN & LOST MODE", "Guardian memantau Bluetooth, internet tervalidasi, layanan lokasi, dan baterai.")
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { guardianStatus = guardianMonitor.snapshot() }, modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Ink)) {
                            Text("PERBARUI STATUS GUARDIAN", fontWeight = FontWeight.Bold)
                        }
                        StatusCard(if (guardianStatus.isHealthy) "Semua indikator Guardian normal." else guardianStatus.warnings.joinToString(" • "), guardianStatus.isHealthy)
                        Text("Bluetooth: ${if (guardianStatus.bluetoothEnabled) "Aktif" else "Mati"} • Internet: ${if (guardianStatus.internetAvailable) "Tersedia" else "Tidak ada"}", color = Muted, fontSize = 12.sp)
                        Text("Lokasi: ${if (guardianStatus.locationEnabled) "Aktif" else "Mati"} • Baterai: ${if (guardianStatus.batteryPercent >= 0) "${guardianStatus.batteryPercent}%" else "—"}", color = Muted, fontSize = 12.sp)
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
                    4 -> CctvCameraScreen()
                }
            }
        }
    }
}

@Composable
private fun LocationMap(location: TagLocation) {
    val lat = location.latitude
    val lon = location.longitude
    AndroidView(modifier = Modifier.fillMaxWidth().height(250.dp), factory = { ctx ->
        WebView(ctx).apply {
            webViewClient = WebViewClient()
            settings.javaScriptEnabled = true
            setBackgroundColor(android.graphics.Color.rgb(17, 26, 42))
            val html = "<html><head><meta name='viewport' content='width=device-width, initial-scale=1.0'/>" +
                "<link rel='stylesheet' href='https://unpkg.com/leaflet@1.9.4/dist/leaflet.css'/>" +
                "<style>html,body,#map{height:100%;margin:0}</style>" +
                "<script src='https://unpkg.com/leaflet@1.9.4/dist/leaflet.js'></script></head>" +
                "<body><div id='map'></div><script>const map=L.map('map').setView([$lat,$lon],16);" +
                "L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'© OpenStreetMap'}).addTo(map);" +
                "L.marker([$lat,$lon]).addTo(map).bindPopup('Lokasi tersimpan').openPopup();</script></body></html>"
            loadDataWithBaseURL("https://unpkg.com/", html, "text/html", "UTF-8", null)
        }
    })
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
