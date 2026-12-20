package com.emark.etag

import android.Manifest
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val CctvPanel = Color(0xFF111A2A)
private val CctvCyan = Color(0xFF45D6E8)
private val CctvMuted = Color(0xFF91A0B8)
private val CctvRed = Color(0xFFFF5252)

private fun formatCctvTime(milliseconds: Int): String {
    val totalSeconds = milliseconds.coerceAtLeast(0) / 1000
    return String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
}

private fun formatCctvFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

/**
 * Local CCTV milestone: explicitly started CameraX preview and silent recording.
 * Remote streaming and background camera operation are intentionally not enabled.
 */
@Composable
fun CctvCameraScreen() {
    val context = LocalContext.current
    val exportScope = rememberCoroutineScope()
    var pendingExportFile by remember { mutableStateOf<File?>(null) }
    var pendingDeleteFile by remember { mutableStateOf<File?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var previewRequested by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var isRecording by remember { mutableStateOf(false) }
    var lastSavedPath by remember { mutableStateOf<String?>(null) }
    var videoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    var savedVideos by remember { mutableStateOf<List<File>>(emptyList()) }
    var selectedVideo by remember { mutableStateOf<File?>(null) }
    var videoPlayer by remember { mutableStateOf<VideoView?>(null) }
    var videoPrepared by remember { mutableStateOf(false) }
    var videoPlaying by remember { mutableStateOf(false) }
    var videoExpanded by remember { mutableStateOf(false) }
    var videoPosition by remember { mutableStateOf(0f) }
    var videoDuration by remember { mutableStateOf(0) }
    var videoSeeking by remember { mutableStateOf(false) }
    var monitoring by remember { mutableStateOf(false) }
    var remoteStandby by remember { mutableStateOf(false) }
    var monitoringStatus by remember { mutableStateOf("Pemantauan latar belakang belum aktif.") }
    var previewProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val activeRecording by rememberUpdatedState(recording)

    val exportVideoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { destination: Uri? ->
        val source = pendingExportFile
        pendingExportFile = null
        if (destination != null && source != null) {
            exportScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val output = context.contentResolver.openOutputStream(destination)
                            ?: error("Lokasi tujuan tidak dapat dibuka.")
                        output.use { stream -> source.inputStream().use { input -> input.copyTo(stream) } }
                    }
                }
                cameraError = if (result.isSuccess) {
                    "Video berhasil diekspor: ${source.name}"
                } else {
                    "Ekspor video gagal: ${result.exceptionOrNull()?.localizedMessage ?: "kesalahan penyimpanan"}"
                }
            }
        }
    }

    fun cctvDirectory(): File {
        val moviesDirectory = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(context.filesDir, "Movies")
        return File(moviesDirectory, "e-Tag/CCTV")
    }

    fun captureCurrentVideoFrame() {
        val video = selectedVideo ?: return
        val captureTimeMs = videoPosition.toLong().coerceAtLeast(0L)
        exportScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(video.absolutePath)
                        val frame = retriever.getFrameAtTime(
                            captureTimeMs * 1000L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                        ) ?: error("Frame video tidak dapat dibaca.")
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME,
                                "eTag_CCTV_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}.jpg")
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                "${Environment.DIRECTORY_PICTURES}/e-Tag CCTV")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        val uri = context.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                        ) ?: error("Gallery tidak menerima file gambar.")
                        try {
                            context.contentResolver.openOutputStream(uri)?.use { output ->
                                if (!frame.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                                    error("Gagal menulis gambar.")
                                }
                            } ?: error("Tidak dapat membuka file gambar.")
                            values.clear()
                            values.put(MediaStore.Images.Media.IS_PENDING, 0)
                            context.contentResolver.update(uri, values, null, null)
                            uri
                        } catch (error: Exception) {
                            context.contentResolver.delete(uri, null, null)
                            throw error
                        } finally {
                            frame.recycle()
                        }
                    } finally {
                        retriever.release()
                    }
                }
            }
            cameraError = if (result.isSuccess) {
                "Screenshot video tersimpan di Galeri: Pictures/e-Tag CCTV"
            } else {
                "Gagal mengambil screenshot: ${result.exceptionOrNull()?.localizedMessage ?: "kesalahan"}"
            }
        }
    }

    fun refreshSavedVideos() {
        savedVideos = cctvDirectory().listFiles { file ->
            file.isFile && file.extension.equals("mp4", ignoreCase = true)
        }?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (selectedVideo == null) selectedVideo = savedVideos.firstOrNull()
    }

    LaunchedEffect(videoPlaying, videoPrepared, videoSeeking) {
        while (videoPlaying && videoPrepared) {
            if (!videoSeeking) {
                videoPlayer?.let { player ->
                    videoPosition = player.currentPosition.coerceAtLeast(0).toFloat()
                    if (player.duration > 0) videoDuration = player.duration
                }
            }
            delay(250)
        }
    }

    LaunchedEffect(Unit) {
        refreshSavedVideos()
        val prefs = context.getSharedPreferences(CctvCameraService.STATE_PREFS, android.content.Context.MODE_PRIVATE)
        monitoring = prefs.getBoolean(CctvCameraService.KEY_RUNNING, false)
        monitoringStatus = prefs.getString(CctvCameraService.KEY_STATUS, monitoringStatus) ?: monitoringStatus
        val remotePrefs = context.getSharedPreferences(
            com.emark.etag.cctv.CctvLiveStandbyService.STATE_PREFS,
            android.content.Context.MODE_PRIVATE
        )
        val runningServices = (context.getSystemService(android.content.Context.ACTIVITY_SERVICE)
            as android.app.ActivityManager).getRunningServices(Int.MAX_VALUE)
        remoteStandby = runningServices.any {
            it.service.className == com.emark.etag.cctv.CctvLiveStandbyService::class.java.name
        } && remotePrefs.getBoolean(com.emark.etag.cctv.CctvLiveStandbyService.KEY_RUNNING, false)
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context?, intent: Intent?) {
                when (intent?.action) {
                    CctvCameraService.ACTION_STATE -> {
                        monitoring = intent.getBooleanExtra(CctvCameraService.KEY_RUNNING, false)
                        monitoringStatus = intent.getStringExtra(CctvCameraService.KEY_STATUS) ?: monitoringStatus
                        if (!monitoring) refreshSavedVideos()
                    }
                    com.emark.etag.cctv.CctvLiveStandbyService.ACTION_STATE -> {
                        remoteStandby = intent.getBooleanExtra(
                            com.emark.etag.cctv.CctvLiveStandbyService.KEY_RUNNING, false
                        )
                        cameraError = if (remoteStandby) null else intent.getStringExtra(
                            com.emark.etag.cctv.CctvLiveStandbyService.KEY_STATUS
                        )
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(CctvCameraService.ACTION_STATE)
            addAction(com.emark.etag.cctv.CctvLiveStandbyService.ACTION_STATE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    DisposableEffect(Unit) {
        onDispose { activeRecording?.stop() }
    }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    fun startCctvMonitoring() {
        try {
            // Release UI-owned CameraX use cases before the service binds its lifecycle.
            previewProvider?.unbindAll()
            previewProvider = null
            videoCapture = null
            previewRequested = false
            val intent = Intent(context, CctvCameraService::class.java)
            ContextCompat.startForegroundService(context, intent)
            monitoringStatus = "Meminta layanan kamera CCTV dimulai…"
        } catch (error: Exception) {
            cameraError = error.localizedMessage ?: "Layanan CCTV tidak dapat dimulai."
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCctvMonitoring()
        else cameraError = "Izin notifikasi diperlukan agar status pemantauan selalu terlihat."
    }

    fun startRemoteStandby() {
        if (isRecording) {
            cameraError = "Hentikan rekaman lokal sebelum mengaktifkan CCTV remote."
            return
        }
        try {
            previewProvider?.unbindAll()
            previewProvider = null
            videoCapture = null
            previewRequested = false
            ContextCompat.startForegroundService(
                context,
                Intent(context, com.emark.etag.cctv.CctvLiveStandbyService::class.java)
            )
            remoteStandby = true
            cameraError = null
        } catch (error: Exception) {
            cameraError = error.localizedMessage ?: "CCTV remote tidak dapat diaktifkan."
        }
    }

    fun stopRemoteStandby() {
        context.startService(
            Intent(context, com.emark.etag.cctv.CctvLiveStandbyService::class.java)
                .setAction(com.emark.etag.cctv.CctvLiveStandbyService.ACTION_STOP)
        )
        remoteStandby = false
    }

    val remoteNotificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startRemoteStandby()
        else cameraError = "Izin notifikasi diperlukan agar status CCTV remote terlihat."
    }

    val remoteCameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            cameraError = null
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) remoteNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else startRemoteStandby()
        } else {
            cameraError = "Izin kamera ditolak. Aktifkan izin Kamera untuk menggunakan CCTV remote."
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
        var boundVideoCapture: VideoCapture<Recorder>? = null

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
                            val recorderUseCase = Recorder.Builder()
                                .setQualitySelector(
                                    QualitySelector.from(
                                        Quality.HD,
                                        FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                                    )
                                )
                                .build()
                            val video = VideoCapture.withOutput(recorderUseCase)

                            provider.unbindAll()
                            provider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                video
                            )
                            boundProvider = provider
                            previewProvider = provider
                            boundPreview = preview
                            boundVideoCapture = video
                            videoCapture = video
                            cameraError = null
                        } catch (error: Exception) {
                            previewRequested = false
                            videoCapture = null
                            cameraError = error.localizedMessage
                                ?: "Kamera tidak dapat dijalankan pada perangkat ini."
                        }
                    }
                }, ContextCompat.getMainExecutor(context))
            } catch (error: Exception) {
                previewRequested = false
                videoCapture = null
                cameraError = error.localizedMessage ?: "Gagal menyiapkan kamera."
            }
        } else {
            videoCapture = null
        }

        onDispose {
            disposed = true
            val provider = boundProvider
            val preview = boundPreview
            val video = boundVideoCapture
            if (provider != null) {
                if (preview != null) provider.unbind(preview)
                if (video != null) provider.unbind(video)
                if (previewProvider === provider) previewProvider = null
            }
        }
    }

    fun startRecording() {
        val capture = videoCapture
        if (capture == null || isRecording) return

        val cctvDirectory = cctvDirectory()
        if (!cctvDirectory.exists() && !cctvDirectory.mkdirs()) {
            cameraError = "Folder penyimpanan CCTV tidak dapat dibuat."
            return
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val outputFile = File(cctvDirectory, "CCTV_$timestamp.mp4")
        val outputOptions = FileOutputOptions.Builder(outputFile).build()

        try {
            recording = capture.output
                .prepareRecording(context, outputOptions)
                .start(ContextCompat.getMainExecutor(context)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> {
                            isRecording = true
                            cameraError = null
                        }
                        is VideoRecordEvent.Finalize -> {
                            isRecording = false
                            recording = null
                            if (event.hasError()) {
                                outputFile.delete()
                                cameraError = "Rekaman gagal disimpan (kode ${event.error})."
                            } else {
                                lastSavedPath = outputFile.absolutePath
                                refreshSavedVideos()
                                selectedVideo = outputFile
                                cameraError = null
                            }
                        }
                    }
                }
        } catch (error: Exception) {
            recording = null
            isRecording = false
            cameraError = error.localizedMessage ?: "Tidak dapat memulai rekaman."
        }
    }

    fun stopRecording() {
        recording?.stop()
    }

    pendingDeleteFile?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingDeleteFile = null },
            title = { Text("Hapus rekaman?") },
            text = { Text("File ${file.name} akan dihapus permanen dari penyimpanan aplikasi. Tindakan ini tidak dapat dibatalkan.") },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteFile = null
                        exportScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    if (!file.exists() || !file.delete()) {
                                        error("File tidak dapat dihapus.")
                                    }
                                }
                            }
                            if (selectedVideo == file) {
                                videoPlayer?.stopPlayback()
                                videoPlayer = null
                                videoPrepared = false
                                videoPlaying = false
                                selectedVideo = null
                            }
                            refreshSavedVideos()
                            cameraError = if (result.isSuccess) {
                                "Rekaman dihapus: ${file.name}"
                            } else {
                                "Gagal menghapus rekaman: ${result.exceptionOrNull()?.localizedMessage ?: "kesalahan penyimpanan"}"
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CctvRed,
                        contentColor = Color.White
                    )
                ) {
                    Text("HAPUS")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingDeleteFile = null }) {
                    Text("BATAL", color = CctvMuted)
                }
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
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
                    "Kamera lokal & perekaman",
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    "Preview dan rekaman lokal tetap terpisah dari CCTV remote. Mode remote hanya mengirim video langsung dan tidak menyimpan MP4.",
                    color = CctvMuted,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        CctvPairingPanel()

        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = CctvPanel,
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("PERANGKAT INI SEBAGAI KAMERA", color = CctvCyan,
                    style = MaterialTheme.typography.labelLarge)
                Text(
                    if (remoteStandby) "Kamera siap. HP pemantau dapat menekan LIHAT LIVE kapan saja."
                    else "Aktifkan kamera remote agar HP tertaut dapat melihat tayangan langsung. Tidak ada rekaman yang disimpan.",
                    color = CctvMuted, style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = {
                        if (remoteStandby) {
                            stopRemoteStandby()
                        } else {
                            val cameraGranted = ContextCompat.checkSelfPermission(
                                context, Manifest.permission.CAMERA
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!cameraGranted) {
                                remoteCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            } else if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                remoteNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else startRemoteStandby()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = (remoteStandby || (!monitoring && !isRecording)),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (remoteStandby) CctvRed else CctvCyan,
                        contentColor = if (remoteStandby) Color.White else Color(0xFF080D18)
                    )
                ) { Text(if (remoteStandby) "HENTIKAN CCTV" else "AKTIFKAN CCTV") }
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

        Button(
            onClick = { if (isRecording) stopRecording() else startRecording() },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRecording) CctvRed else CctvCyan,
                contentColor = if (isRecording) Color.White else Color(0xFF080D18)
            ),
            enabled = previewRequested && (videoCapture != null || isRecording)
        ) {
            Text(if (isRecording) "HENTIKAN & SIMPAN REKAMAN" else "MULAI REKAM VIDEO")
        }

        Button(
            onClick = {
                val cameraGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (!cameraGranted) {
                    cameraError = "Aktifkan izin kamera terlebih dahulu."
                } else if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    startCctvMonitoring()
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !monitoring && !isRecording && !remoteStandby,
            colors = ButtonDefaults.buttonColors(containerColor = CctvCyan, contentColor = Color(0xFF080D18))
        ) {
            Text("MULAI PEMANTAUAN LATAR BELAKANG")
        }

        OutlinedButton(
            onClick = {
                context.startService(Intent(context, CctvCameraService::class.java).setAction(CctvCameraService.ACTION_STOP))
                stopRecording()
                previewRequested = false
                monitoring = false
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = previewRequested || monitoring
        ) {
            Text(if (monitoring) "HENTIKAN PEMANTAUAN" else "HENTIKAN KAMERA")
        }

        Text(
            if (remoteStandby) "Status: CCTV REMOTE STANDBY • tanpa rekaman lokal"
            else if (monitoring) "Status: PEMANTAUAN AKTIF • audio nonaktif" else monitoringStatus,
            color = if (monitoring) CctvCyan else CctvMuted,
            style = MaterialTheme.typography.bodySmall
        )

        Text(
            when {
                isRecording -> "Status: MEREKAM • audio nonaktif"
                previewRequested -> "Status: kamera lokal aktif • belum tersambung ke monitor"
                else -> "Status: kamera lokal berhenti"
            },
            color = if (isRecording) CctvRed else if (previewRequested) CctvCyan else CctvMuted,
            style = MaterialTheme.typography.bodySmall
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = CctvPanel,
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                androidx.compose.foundation.layout.Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("REKAMAN LOKAL", color = CctvCyan, style = MaterialTheme.typography.labelLarge)
                    OutlinedButton(onClick = { refreshSavedVideos() }) {
                        Text("MUAT ULANG", color = CctvCyan)
                    }
                }
                Text(
                    "Folder aplikasi: ${cctvDirectory().absolutePath}",
                    color = CctvMuted,
                    style = MaterialTheme.typography.bodySmall
                )
                if (savedVideos.isEmpty()) {
                    Text(
                        "Belum ada file rekaman yang ditemukan. Mulai pemantauan, tunggu beberapa saat, lalu tekan Hentikan. Setelah itu tekan MUAT ULANG.",
                        color = CctvMuted,
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    selectedVideo?.let { video ->
                        Box(
                            modifier = Modifier.fillMaxWidth()
                                .height(if (videoExpanded) 360.dp else 190.dp)
                        ) {
                            AndroidView(
                                factory = { ctx -> VideoView(ctx).apply {
                                videoPlayer = this
                                setOnPreparedListener { player ->
                                    player.seekTo(0)
                                    videoDuration = player.duration.coerceAtLeast(0)
                                    videoPosition = 0f
                                    videoPrepared = true
                                    videoPlaying = false
                                }
                                setOnCompletionListener {
                                    videoPlaying = false
                                    videoPosition = videoDuration.toFloat()
                                }
                                setOnErrorListener { _, what, extra ->
                                    videoPrepared = false
                                    videoPlaying = false
                                    cameraError = "Video tidak dapat diputar (MediaPlayer: $what/$extra). File: ${video.name} • ${formatCctvFileSize(video.length())}"
                                    true
                                }
                                setVideoPath(video.absolutePath)
                                tag = video.absolutePath
                            } },
                            update = { view ->
                                videoPlayer = view
                                if (view.tag != video.absolutePath) {
                                    videoPrepared = false
                                    videoPlaying = false
                                    view.tag = video.absolutePath
                                    view.setOnPreparedListener { player ->
                                        player.seekTo(0)
                                        videoPrepared = true
                                        videoPlaying = false
                                    }
                                    view.setOnCompletionListener {
                                        videoPlaying = false
                                        videoPosition = videoDuration.toFloat()
                                    }
                                    view.setOnErrorListener { _, what, extra ->
                                        videoPrepared = false
                                        videoPlaying = false
                                        cameraError = "Video tidak dapat diputar (MediaPlayer: $what/$extra). File: ${video.name} • ${formatCctvFileSize(video.length())}"
                                        true
                                    }
                                    view.setVideoPath(video.absolutePath)
                                }
                            },
                                modifier = Modifier.fillMaxWidth().height(if (videoExpanded) 360.dp else 190.dp)
                            )
                            Surface(
                                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                                color = CctvPanel.copy(alpha = 0.88f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                IconButton(
                                    onClick = { captureCurrentVideoFrame() },
                                    enabled = videoPrepared
                                ) {
                                    Text("📸", fontSize = 18.sp)
                                }
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Slider(
                                value = videoPosition.coerceIn(0f, videoDuration.coerceAtLeast(1).toFloat()),
                                onValueChange = { value ->
                                    videoSeeking = true
                                    videoPosition = value
                                },
                                onValueChangeFinished = {
                                    videoPlayer?.seekTo(videoPosition.toInt())
                                    videoSeeking = false
                                },
                                valueRange = 0f..videoDuration.coerceAtLeast(1).toFloat(),
                                enabled = videoPrepared && videoDuration > 0
                            )
                            androidx.compose.foundation.layout.Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(formatCctvTime(videoPosition.toInt()), color = CctvMuted, style = MaterialTheme.typography.labelSmall)
                                Text(formatCctvTime(videoDuration), color = CctvMuted, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        androidx.compose.foundation.layout.Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val player = videoPlayer ?: return@Button
                                    if (player.isPlaying) {
                                        player.pause()
                                        videoPlaying = false
                                    } else {
                                        player.start()
                                        videoPlaying = true
                                        videoExpanded = true
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                enabled = videoPrepared,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = CctvCyan,
                                    contentColor = Color(0xFF080D18)
                                )
                            ) {
                                Text(if (videoPlaying) "PAUSE" else "PUTAR")
                            }
                            OutlinedButton(
                                onClick = {
                                    videoPlayer?.let { player ->
                                        player.pause()
                                        player.seekTo(0)
                                    }
                                    videoPosition = 0f
                                    videoPlaying = false
                                },
                                modifier = Modifier.weight(1f),
                                enabled = videoPrepared
                            ) {
                                Text("STOP", color = Color.White)
                            }
                        }
                    }
                    savedVideos.forEach { video ->
                        Text(
                            "${video.name} • ${formatCctvFileSize(video.length())}",
                            color = CctvMuted,
                            style = MaterialTheme.typography.bodySmall
                        )
                        androidx.compose.foundation.layout.Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            OutlinedButton(onClick = {
                                pendingDeleteFile = video
                            }) {
                                Text("HAPUS", color = CctvRed)
                            }
                            OutlinedButton(onClick = {
                                pendingExportFile = video
                                exportVideoLauncher.launch(video.name)
                            }) {
                                Text("EKSPOR", color = CctvCyan)
                            }
                        }
                    }
                }
            }
        }

        lastSavedPath?.let {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = CctvPanel,
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("REKAMAN TERAKHIR TERSIMPAN", color = CctvCyan, style = MaterialTheme.typography.labelMedium)
                    Text(File(it).name, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text("Lokasi: Movies/e-Tag/CCTV (penyimpanan aplikasi)", color = CctvMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        cameraError?.let {
            Text(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
        }

        Spacer(Modifier.height(4.dp))
        Text(
            "File rekaman lokal disimpan di folder privat aplikasi: ${cctvDirectory().absolutePath}. CCTV remote berjalan terpisah tanpa membuat MP4, hanya setelah diaktifkan manual, dengan notifikasi permanen dan tombol Hentikan. Layanan tidak otomatis hidup setelah reboot.",
            color = CctvMuted,
            style = MaterialTheme.typography.bodySmall
        )
    }
}
