package com.example

import android.content.pm.ActivityInfo
import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.content.pm.PackageManager
import java.io.File
import android.provider.Settings
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.KeyEvent
import android.media.AudioManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.util.Rational
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text as Material3Text
import com.example.ui.components.AppText as Text
import com.example.player.TelegramPlaybackDiagnostics
import com.example.player.TelegramPlaybackDiagnosticsDialog
import com.example.player.TelegramPlaybackLog
import com.example.player.VideoPlaybackRegistry
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.ui.MainViewModel
import com.example.data.cache.AppCacheCleaner
import com.example.ui.components.AmbientFluidBackground
import com.example.ui.components.AppToastHost
import com.example.ui.components.rememberAppIsResumed
import com.example.ui.components.Toast
import com.example.ui.components.LocalAppLanguage
import com.example.ui.components.LocalDevModeTextSelection
import com.example.ui.components.translateAppText
import com.example.ui.components.BottomNavGlassBar
import com.example.ui.components.BottomNavSafeAreaGlass
import com.example.ui.components.NavDestination
import com.example.ui.components.VerticalNavToolbar
import com.example.ui.screens.SourceManagementScreen
import com.example.ui.screens.PlaylistSelectionScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.MultiviewScreen
import com.example.ui.screens.PlayerScreen
import com.example.ui.screens.TikTodScreen
import com.example.ui.screens.ProfileScreen
import com.example.ui.screens.ProfileLoginScreen
import com.example.ui.screens.SettingsScreen
import com.example.iomus.IOMusScreen
import com.example.iomus.IOMusMiniPanel
import com.example.iomus.IOMusDualVolumePanel
import com.example.iomus.IOMusRuntime
import com.example.ui.theme.MyApplicationTheme
import com.example.update.AppUpdateManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private var isPipMode by mutableStateOf(false)
    private var sessionUnlocked by mutableStateOf(false)
    private var sessionProfileLoggedIn by mutableStateOf(false)
    private var previousDecorForeground: android.graphics.drawable.Drawable? = null
    private var privacyCoverApplied = false
    @Volatile private var coreStarted = false
    private var showDualVolumePanel by mutableStateOf(false)
    private var systemVolumePercent by mutableStateOf(0f)
    private var systemVolumeObserver: ContentObserver? = null

    @androidx.media3.common.util.UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshSystemVolume()
        systemVolumeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                refreshSystemVolume()
            }
        }.also { observer ->
            runCatching { contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer) }
        }
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemNotificationBar()
        val restoredSession = SessionLockManager.restore(this)
        sessionUnlocked = restoredSession.unlocked
        sessionProfileLoggedIn = restoredSession.profileLoggedIn

        setContent {
            val context = LocalContext.current
            val appResumed = rememberAppIsResumed()
            val diagnosticsScope = rememberCoroutineScope()
            val shortcutUpdateScope = rememberCoroutineScope()
            val cacheResetScope = rememberCoroutineScope()
            var cacheResetRunning by remember { mutableStateOf(false) }
            // Keep TikTod as the active destination while the calculator/profile
            // gate temporarily removes MainApplicationContent from composition.
            var showTikTodSession by rememberSaveable { mutableStateOf(false) }
            var secretMessage by remember { mutableStateOf<String?>(null) }
            var pendingCrashLog by remember { mutableStateOf<CrashLogEntry?>(null) }
            var crashHistory by remember { mutableStateOf(emptyList<CrashLogSummary>()) }
            var showCrashHistory by remember { mutableStateOf(false) }
            var selectedCrashLog by remember { mutableStateOf<CrashLogEntry?>(null) }
            var showTelegramPlaybackDiagnostics by remember { mutableStateOf(false) }
            var telegramPlaybackLogs by remember { mutableStateOf(TelegramPlaybackDiagnostics.readHistory(context)) }
            LaunchedEffect(appResumed) {
                if (!appResumed) return@LaunchedEffect
                pendingCrashLog = withContext(Dispatchers.IO) { CrashLogStore.readLatest(context) }
                crashHistory = withContext(Dispatchers.IO) { CrashLogStore.readHistory(context) }
                repeat(30) {
                    if (!isActive || pendingCrashLog != null) return@LaunchedEffect
                    kotlinx.coroutines.delay(500L)
                    pendingCrashLog = withContext(Dispatchers.IO) { CrashLogStore.readLatest(context) }
                }
            }
            var showCacheResetConfirm by remember { mutableStateOf(false) }
            var showShortcutUpdatePopup by remember { mutableStateOf(false) }
            var shortcutUpdateChecking by remember { mutableStateOf(false) }
            var shortcutUpdateRelease by remember { mutableStateOf<AppUpdateManager.Release?>(null) }
            var shortcutUpdateMessage by remember { mutableStateOf<String?>(null) }
            var shortcutDownloadId by remember { mutableStateOf(AppUpdateManager.pendingDownloadId(context)) }
            var shortcutDownloadVersion by remember { mutableStateOf(AppUpdateManager.pendingVersion(context)) }
            var shortcutReadyVersion by remember { mutableStateOf<String?>(null) }
            var shortcutDownloadProgress by remember { mutableStateOf(0) }

            if (!sessionUnlocked) {
                MyApplicationTheme(themeMode = "system") {
                    CalculatorAccessGate(
                        onUnlock = {
                            // Only this transition composes MainApplicationContent and creates MainViewModel.
                            coreStarted = true
                            SessionLockManager.markUnlocked(this@MainActivity)
                            sessionUnlocked = true
                        },
                        onSecretCode = { code ->
                            val message = when (code) {
                                "000" -> SecretCodeRegistry.allCodes
                                "102" -> { showShortcutUpdatePopup = true; shortcutUpdateRelease = null; shortcutUpdateMessage = null; null }
                                "101" -> {
                                    val state = viewModel.player.playerState.value
                                    developerDiagnostics(context, state, viewModel.mediaList.value.size, viewModel.sourcePlaylists.value.size)
                                }
                                "103" -> "PANDUAN GESTUR NSiO\\n• Gunakan gestur yang tersedia pada pemutar media.\\n• Gunakan DPAD/remote untuk berpindah fokus.\\n• Tekan Back untuk kembali."
                                "104" -> { viewModel.toggleDisplayMode(); "Mode tampilan diganti. Periksa Pengaturan untuk melihat mode aktif." }
                                "111" -> {
                                    diagnosticsScope.launch {
                                        crashHistory = withContext(Dispatchers.IO) { CrashLogStore.readHistory(context) }
                                        showCrashHistory = true
                                    }
                                    null
                                }
                                "445" -> { telegramPlaybackLogs = TelegramPlaybackDiagnostics.readHistory(context); showTelegramPlaybackDiagnostics = true; null }
                                "333" -> "INFORMASI SISTEM\\nPerangkat: ${Build.MANUFACTURER} ${Build.MODEL}\\nAndroid: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\\nArsitektur: ${Build.SUPPORTED_ABIS.joinToString()}"
                                "555" -> {
                                    val cm = context.getSystemService(ConnectivityManager::class.java)
                                    val capabilities = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                                    "INFORMASI JARINGAN\\nStatus: ${if (capabilities != null) "Terhubung" else "Tidak terhubung"}\\nWi-Fi: ${capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true}\\nSeluler: ${capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true}"
                                }
                                "666" -> permissionDiagnostics(context)
                                "777" -> {
                                    secretMessage = "Menghitung penggunaan penyimpanan NSiO…"
                                    Thread { val report = appStorageDiagnostics(context); runOnUiThread { secretMessage = report } }.start()
                                    null
                                }
                                "888" -> "STATISTIK NSiO\\nMedia terdaftar: ${viewModel.mediaList.value.size}\\nPlaylist/sumber: ${viewModel.sourcePlaylists.value.size}"
                                "123" -> { showCacheResetConfirm = true; null }
                                "444" -> playerDiagnostics(null, viewModel.player.playerState.value)
                                "456" -> { viewModel.refreshAllSourcePlaylists(); "Penyegaran sumber playlist dimulai." }
                                "200" -> { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.parse("package:${context.packageName}") }); null }
                                "202" -> {
                                    runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply { putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName) }) }
                                        .onFailure { secretMessage = "Pengaturan notifikasi tidak tersedia pada perangkat ini." }
                                    null
                                }
                                else -> "Kode tidak dikenal."
                            }
                            if (message != null) secretMessage = message
                        }
                    )
                }
            } else if (!sessionProfileLoggedIn) {
                MyApplicationTheme(themeMode = "system") {
                    ProfileLoginScreen(viewModel = viewModel, onLogin = {
                        SessionLockManager.markProfileLoggedIn(this@MainActivity)
                        sessionProfileLoggedIn = true
                    })
                }
            } else {
                MainApplicationContent(
                    viewModel,
                    isPipMode,
                    showDualVolumePanel,
                    systemVolumePercent,
                    { setSystemVolume(it) },
                    { showDualVolumePanel = false },
                    { showDualVolumePanel = true },
                    showTikTodSession,
                    { showTikTodSession = true },
                    {
                        showTikTodSession = false
                        viewModel.clearTikTodBackgroundSession()
                    }
                )
            }

            LaunchedEffect(showShortcutUpdatePopup) {
                if (showShortcutUpdatePopup) {
                    shortcutUpdateChecking = true
                    shortcutUpdateMessage = "Memeriksa pembaruan NSiO..."
                    runCatching { AppUpdateManager.checkLatest() }
                        .onSuccess { release ->
                            shortcutUpdateRelease = release
                            shortcutUpdateMessage = if (release.available) "Pembaruan v${release.latestVersion} tersedia." else "NSiO sudah menggunakan versi terbaru (v${release.currentVersion})."
                        }
                        .onFailure { error -> shortcutUpdateMessage = "Pemeriksaan gagal: ${error.localizedMessage ?: "periksa koneksi internet"}" }
                    shortcutUpdateChecking = false
                }
            }

            LaunchedEffect(shortcutDownloadId, shortcutDownloadVersion, appResumed) {
                if (!appResumed) return@LaunchedEffect
                val id = shortcutDownloadId ?: return@LaunchedEffect
                val version = shortcutDownloadVersion ?: return@LaunchedEffect
                if (AppUpdateManager.compareVersions(BuildConfig.VERSION_NAME, version) >= 0) {
                    AppUpdateManager.clearPending(context)
                    shortcutDownloadId = null
                    shortcutDownloadVersion = null
                    shortcutReadyVersion = null
                    shortcutUpdateMessage = "Pembaruan v$version sudah terpasang."
                    return@LaunchedEffect
                }
                while (isActive) {
                    val state = withContext(Dispatchers.IO) { AppUpdateManager.queryDownload(context, id) }
                    if (state == null) {
                        shortcutUpdateMessage = "Status unduhan tidak ditemukan. Coba cek update kembali."
                        AppUpdateManager.clearPending(context)
                        shortcutDownloadId = null
                        shortcutDownloadVersion = null
                        break
                    }
                    shortcutDownloadProgress = state.progress
                    when (state.status) {
                        android.app.DownloadManager.STATUS_SUCCESSFUL -> {
                            val valid = withContext(Dispatchers.IO) {
                                AppUpdateManager.finalizeDownloadedApk(context, version) &&
                                    AppUpdateManager.isDownloadedApkValid(context, version)
                            }
                            if (valid) {
                                shortcutReadyVersion = version
                                shortcutUpdateMessage = "APK v$version selesai diunduh dan lolos validasi."
                            } else {
                                shortcutUpdateMessage = "APK selesai diunduh tetapi gagal validasi. Silakan unduh ulang."
                                AppUpdateManager.clearPending(context)
                            }
                            shortcutDownloadId = null
                            break
                        }
                        android.app.DownloadManager.STATUS_FAILED -> {
                            shortcutUpdateMessage = "Unduhan gagal (kode ${state.reason}). Silakan coba lagi."
                            AppUpdateManager.clearPending(context)
                            shortcutDownloadId = null
                            shortcutDownloadVersion = null
                            break
                        }
                        android.app.DownloadManager.STATUS_PENDING, android.app.DownloadManager.STATUS_RUNNING, android.app.DownloadManager.STATUS_PAUSED -> {
                            shortcutUpdateMessage = if (state.status == android.app.DownloadManager.STATUS_PAUSED) "Unduhan dijeda (${state.progress}%)." else "Mengunduh NSiO v$version... ${state.progress}%"
                        }
                    }
                    kotlinx.coroutines.delay(500)
                }
            }

            if (showShortcutUpdatePopup) {
                val release = shortcutUpdateRelease
                AlertDialog(
                    onDismissRequest = { if (!shortcutUpdateChecking) showShortcutUpdatePopup = false },
                    title = { Text("Pembaruan Aplikasi NSiO") },
                    text = {
                        Column {
                            Text(shortcutUpdateMessage ?: "Menyiapkan pemeriksaan...")
                            if (release?.available == true) {
                                Material3Text("Versi terpasang: v${release.currentVersion}")
                                Material3Text("Versi terbaru: v${release.latestVersion}")
                                Material3Text("Ukuran: ${android.text.format.Formatter.formatShortFileSize(context, release.assetSize)}")
                                Material3Text(release.notes, modifier = Modifier.verticalScroll(rememberScrollState()))
                            }
                            if (shortcutDownloadId != null) Material3Text("Progres unduhan: $shortcutDownloadProgress%")
                        }
                    },
                    confirmButton = {
                        if (shortcutReadyVersion != null) {
                            Button(onClick = {
                                shortcutUpdateScope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        AppUpdateManager.install(context, shortcutReadyVersion!!)
                                    }
                                    when (result) {
                                        AppUpdateManager.InstallResult.OPENED -> shortcutUpdateMessage = "Installer Android dibuka. Konfirmasi pemasangan untuk menyelesaikan update."
                                        AppUpdateManager.InstallResult.PERMISSION_REQUIRED -> shortcutUpdateMessage = "Aktifkan izin Instal aplikasi tidak dikenal untuk NSiO, lalu ketik 102= kembali."
                                        AppUpdateManager.InstallResult.INVALID_APK -> shortcutUpdateMessage = "APK tidak valid atau tanda tangan tidak cocok. Unduh ulang."
                                        AppUpdateManager.InstallResult.FAILED -> shortcutUpdateMessage = "Gagal membuka installer Android."
                                    }
                                }
                            }) { Text("INSTALL SEKARANG") }
                        } else if (release?.available == true && shortcutDownloadId == null) {
                            Button(onClick = {
                                if (!AppUpdateManager.hasUpdateStorageAccess(context)) {
                                    runCatching { context.startActivity(AppUpdateManager.storagePermissionIntent(context)) }
                                        .onFailure { shortcutUpdateMessage = "Tidak dapat membuka izin penyimpanan: ${it.localizedMessage}" }
                                    shortcutUpdateMessage = "Izinkan akses penyimpanan NSiO, lalu ketik 102= kembali untuk mengunduh."
                                } else {
                                    shortcutUpdateScope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching { AppUpdateManager.startDownload(context, release) }
                                        }
                                        result
                                            .onSuccess { id -> shortcutDownloadId = id; shortcutDownloadVersion = release.latestVersion; shortcutReadyVersion = null; shortcutDownloadProgress = 0; shortcutUpdateMessage = "Unduhan v${release.latestVersion} dimulai..." }
                                            .onFailure { shortcutUpdateMessage = "Gagal memulai unduhan: ${it.localizedMessage ?: "periksa izin dan koneksi"}" }
                                    }
                                }
                            }) { Text("DOWNLOAD") }
                        } else if (shortcutDownloadId != null) {
                            Button(onClick = {}, enabled = false) { Text("MENGUNDUH $shortcutDownloadProgress%") }
                        } else if (shortcutUpdateChecking) {
                            Button(onClick = {}, enabled = false) { Text("MEMERIKSA...") }
                        } else {
                            Button(onClick = { showShortcutUpdatePopup = false }) { Text("TUTUP") }
                        }
                    },
                    dismissButton = {
                        if (release?.available == true) {
                            Button(onClick = { showShortcutUpdatePopup = false }) { Text("NANTI") }
                        }
                    }
                )
            }

            if (showTelegramPlaybackDiagnostics) {
                TelegramPlaybackDiagnosticsDialog(
                    entries = telegramPlaybackLogs,
                    onCopy = { report ->
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("NSiO • Diagnostik Telegram", report))
                        Toast.makeText(context, "Log diagnostik berhasil disalin.", Toast.LENGTH_SHORT).show()
                    },
                    onDelete = { id ->
                        TelegramPlaybackDiagnostics.delete(context, id)
                        telegramPlaybackLogs = TelegramPlaybackDiagnostics.readHistory(context)
                    },
                    onClear = {
                        TelegramPlaybackDiagnostics.clear(context)
                        telegramPlaybackLogs = emptyList()
                    },
                    onDismiss = { showTelegramPlaybackDiagnostics = false }
                )
            }

            pendingCrashLog?.let { crashLog ->
                CrashLogDetailDialog(
                    entry = crashLog,
                    title = "Laporan Gangguan Terbaru NSiO",
                    onCopy = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("NSiO Error Log", crashLog.report))
                        Toast.makeText(context, "Log berhasil disalin.", Toast.LENGTH_SHORT).show()
                    },
                    onDelete = {
                        diagnosticsScope.launch {
                            withContext(Dispatchers.IO) { CrashLogStore.delete(context, crashLog.id) }
                            pendingCrashLog = null
                            crashHistory = withContext(Dispatchers.IO) { CrashLogStore.readHistory(context) }
                        }
                    },
                    onBack = { pendingCrashLog = null }
                )
            }

            if (showCrashHistory) {
                CrashLogHistoryDialog(
                    entries = crashHistory,
                    onOpen = { id ->
                        diagnosticsScope.launch {
                            selectedCrashLog = withContext(Dispatchers.IO) { CrashLogStore.readEntry(context, id) }
                            showCrashHistory = false
                        }
                    },
                    onDismiss = { showCrashHistory = false }
                )
            }

            selectedCrashLog?.let { crashLog ->
                CrashLogDetailDialog(
                    entry = crashLog,
                    title = "Detail Log ${crashLog.type}",
                    onCopy = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("NSiO Error Log", crashLog.report))
                        Toast.makeText(context, "Log berhasil disalin.", Toast.LENGTH_SHORT).show()
                    },
                    onDelete = {
                        diagnosticsScope.launch {
                            withContext(Dispatchers.IO) { CrashLogStore.delete(context, crashLog.id) }
                            selectedCrashLog = null
                            crashHistory = withContext(Dispatchers.IO) { CrashLogStore.readHistory(context) }
                            showCrashHistory = true
                        }
                    },
                    onBack = {
                        selectedCrashLog = null
                        diagnosticsScope.launch {
                            crashHistory = withContext(Dispatchers.IO) { CrashLogStore.readHistory(context) }
                            showCrashHistory = true
                        }
                    }
                )
            }

            secretMessage?.let { message ->
                val isStorageDiagnostic = message.startsWith("PENYIMPANAN NSiO")
                AlertDialog(
                    onDismissRequest = { secretMessage = null },
                    title = { Text(if (message == SecretCodeRegistry.allCodes) "Kode Rahasia NSiO" else "NSiO • Secret Tools") },
                    text = { Text(text = message, modifier = Modifier.verticalScroll(rememberScrollState())) },
                    confirmButton = {
                        Row {
                            if (isStorageDiagnostic) {
                                Button(onClick = {
                                    context.getSystemService(ClipboardManager::class.java)
                                        ?.setPrimaryClip(ClipData.newPlainText("NSiO • Diagnostik Penyimpanan", message))
                                    secretMessage = "Diagnostik penyimpanan berhasil disalin. Tempelkan hasilnya di chat untuk diperiksa."
                                }) { Text("Salin Cepat") }
                            }
                            Button(onClick = { secretMessage = null }) { Text("Tutup") }
                        }
                    }
                )
            }
            if (showCacheResetConfirm) {
                AlertDialog(
                    onDismissRequest = { showCacheResetConfirm = false },
                    title = { Text("Bersihkan cache NSiO?") },
                    text = { Text("File sementara aplikasi akan dihapus. Media, playlist, profil, dan pengaturan tidak dihapus.") },
                    confirmButton = {
                        Button(
                            enabled = !cacheResetRunning,
                            onClick = {
                                if (!cacheResetRunning) {
                                    cacheResetRunning = true
                                    cacheResetScope.launch {
                                        val success = runCatching { AppCacheCleaner.clear(context) }.getOrDefault(false)
                                        showCacheResetConfirm = false
                                        secretMessage = if (success) {
                                            "Cache media berhasil dibersihkan. Profil, PIN, akun, riwayat, dan pengaturan tetap tersimpan."
                                        } else {
                                            "Sebagian cache gagal dibersihkan atau masih digunakan. Data penting tetap dipertahankan."
                                        }
                                        cacheResetRunning = false
                                    }
                                }
                            }
                        ) { Text(if (cacheResetRunning) "Memproses..." else "Bersihkan") }
                    },
                    dismissButton = { Button(onClick = { showCacheResetConfirm = false }) { Text("Batal") } }
                )
            }
        }
    }

    private fun refreshSystemVolume() {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        systemVolumePercent = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume.toFloat()
    }

    private fun setSystemVolume(percent: Float) {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (percent.coerceIn(0f, 1f) * maxVolume).roundToInt().coerceIn(0, maxVolume)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        systemVolumePercent = target.toFloat() / maxVolume.toFloat()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                AudioManager.ADJUST_RAISE
            } else {
                AudioManager.ADJUST_LOWER
            }
            getSystemService(AudioManager::class.java)
                ?.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            refreshSystemVolume()
            showDualVolumePanel = true
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Apply before Activity.onPause so the task snapshot has a chance to capture
        // the protected rendering state. PiP mode clears this again when it starts.
        applyRecentAppsPrivacyBlur()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val media = viewModel.currentlyPlaying.value ?: return
        if (media.type.equals("PHOTO", ignoreCase = true)) return
        if (!viewModel.player.playerState.value.isPlaying) return
        val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return

        val videoSize = viewModel.player.exoPlayer?.videoSize
        val rawWidth = videoSize?.width?.takeIf { it > 0 } ?: 16
        val rawHeight = videoSize?.height?.takeIf { it > 0 } ?: 9
        val ratio = (rawWidth.toFloat() / rawHeight.toFloat()).coerceIn(0.42f, 2.35f)
        val numerator = (ratio * 1000).toInt().coerceAtLeast(1)
        val builder = android.app.PictureInPictureParams.Builder()
            .setAspectRatio(Rational(numerator, 1000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(true)
        }
        runCatching { enterPictureInPictureMode(builder.build()) }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isPipMode = isInPictureInPictureMode
        if (isInPictureInPictureMode) clearRecentAppsPrivacyBlur()
    }

    override fun onDestroy() {
        if (isFinishing) {
            viewModel.closePlayer()
            VideoPlaybackRegistry.stopAll()
        }
        systemVolumeObserver?.let { observer ->
            runCatching { contentResolver.unregisterContentObserver(observer) }
        }
        systemVolumeObserver = null
        super.onDestroy()
    }

    override fun onPause() {
        // Blur only the task preview while the Activity is not in the foreground.
        // RenderEffect is temporary; it is removed in onResume so manual screenshots remain available.
        applyRecentAppsPrivacyBlur()
        // Video is paused centrally in onStop; active PiP is exempt there.
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemVolume()
        clearRecentAppsPrivacyBlur()
    }

    override fun onStart() {
        super.onStart()
        val session = SessionLockManager.resume(this)
        sessionUnlocked = session.unlocked
        sessionProfileLoggedIn = session.profileLoggedIn
    }

    override fun onStop() {
        if (!isInPictureInPictureMode) {
            // Persist the primary video's playhead before pausing every video engine.
            viewModel.pausePlaybackForBackground()
        }
        // PiP exempts only its shared main player; Multiview and hidden previews still pause.
        VideoPlaybackRegistry.pauseAllExcept(viewModel.player.takeIf { isInPictureInPictureMode })
        SessionLockManager.markBackgrounded(this)
        super.onStop()
    }

    private fun applyRecentAppsPrivacyBlur() {
        if (isInPictureInPictureMode) return
        val decor = window.decorView
        val content = findViewById<android.view.View>(android.R.id.content)

        // RenderEffect on the content root as well as the decor root. Some OEM
        // launchers capture the content surface rather than the outer decor view.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val blur = RenderEffect.createBlurEffect(30f, 30f, Shader.TileMode.CLAMP)
            decor.setRenderEffect(blur)
            content.setRenderEffect(blur)
        }

        // A foreground privacy veil is the fallback for devices whose Recents
        // snapshot pipeline ignores View RenderEffect. It also covers SurfaceView
        // video layers, which ordinary View blur effects cannot reliably blur.
        if (!privacyCoverApplied) {
            previousDecorForeground = decor.foreground
            decor.foreground = ColorDrawable(0xD9000000.toInt())
            privacyCoverApplied = true
        }

        // Force both roots dirty immediately. This does not guarantee how every
        // OEM launcher captures task snapshots, but avoids waiting for a Compose
        // recomposition or a later animation frame to schedule the protected draw.
        content.invalidate()
        decor.invalidate()
        decor.requestLayout()
    }

    private fun clearRecentAppsPrivacyBlur() {
        val decor = window.decorView
        val content = findViewById<android.view.View>(android.R.id.content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            decor.setRenderEffect(null)
            content.setRenderEffect(null)
        }
        if (privacyCoverApplied) {
            decor.foreground = previousDecorForeground
            previousDecorForeground = null
            privacyCoverApplied = false
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        // Window focus is normally lost before Activity.onPause when opening Recents.
        // Apply protection here as the earliest reliable app-side lifecycle signal.
        if (hasFocus) {
            clearRecentAppsPrivacyBlur()
        } else {
            applyRecentAppsPrivacyBlur()
        }
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemNotificationBar()
    }

    private fun hideSystemNotificationBar() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }
}

@androidx.media3.common.util.UnstableApi
@Composable
private fun MainApplicationContent(
    viewModel: MainViewModel,
    isPipMode: Boolean,
    showDualVolumePanel: Boolean,
    systemVolumePercent: Float,
    onSystemVolumeChange: (Float) -> Unit,
    onDismissDualVolumePanel: () -> Unit,
    onShowDualVolumePanel: () -> Unit,
    showTikTod: Boolean,
    onShowTikTod: () -> Unit,
    onCloseTikTod: () -> Unit
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val devMode by viewModel.devMode.collectAsState()
    val currentlyPlaying by viewModel.currentlyPlaying.collectAsState()
    val videoPlayerState by viewModel.player.playerState.collectAsState()
    val iOMusState by IOMusRuntime.state.collectAsState()
    val activeProfile by viewModel.activeProfile.collectAsState()
    val statusMessage by viewModel.statusMessage.collectAsState()
    var currentNav by rememberSaveable { mutableStateOf(NavDestination.HOME) }
    var showMultiview by rememberSaveable { mutableStateOf(false) }
    var showIOMus by rememberSaveable { mutableStateOf(false) }
    var iOMusAutoOpenSearch by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { IOMusRuntime.initialize(context) }
    LaunchedEffect(showDualVolumePanel) {
        if (showDualVolumePanel) {
            delay(5000L)
            onDismissDualVolumePanel()
        }
    }

    LaunchedEffect(settings.displayMode) {
        (context as? Activity)?.requestedOrientation = when (settings.displayMode) {
            "TV" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "HP" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    LaunchedEffect(statusMessage, settings.language) {
        statusMessage?.let { msg ->
            Toast.makeText(context, translateAppText(msg, settings.language), Toast.LENGTH_SHORT).show()
            viewModel.clearStatus()
        }
    }

    MyApplicationTheme(themeMode = settings.themeMode) {
        CompositionLocalProvider(
            LocalAppLanguage provides settings.language,
            LocalDevModeTextSelection provides devMode
        ) {
            AppToastHost {
                Box(Modifier.fillMaxSize()) {
                val isDark = androidx.compose.material3.MaterialTheme.colorScheme.background.red < 0.2f
                AmbientFluidBackground(isDark = isDark)
                if (showIOMus) {
                    IOMusScreen(onClose = { showIOMus = false; iOMusAutoOpenSearch = false }, initialOpenSearch = iOMusAutoOpenSearch)
                } else if (showTikTod) {
                    TikTodScreen(viewModel = viewModel, onClose = onCloseTikTod, onOpenIOMusSearch = { showIOMus = true; iOMusAutoOpenSearch = true }, onShowDualVolumePanel = onShowDualVolumePanel)
                } else if (showMultiview) {
                    MultiviewScreen(viewModel = viewModel, onClose = { showMultiview = false })
                } else if (currentlyPlaying != null) {
                    PlayerScreen(media = currentlyPlaying!!, viewModel = viewModel, onClose = { viewModel.closePlayer() }, isInPipMode = isPipMode, onOpenIOMusSearch = { showIOMus = true; iOMusAutoOpenSearch = true }, onShowDualVolumePanel = onShowDualVolumePanel)
                } else {
                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        containerColor = Color.Transparent
                    ) { innerPadding ->
                        BoxWithConstraints(Modifier.fillMaxSize().padding(innerPadding)) {
                            val isLandscape = maxWidth >= maxHeight && maxWidth >= 520.dp
                            if (isLandscape) {
                                Box(Modifier.fillMaxSize()) {
                                    AppNavContent(currentNav, viewModel, devMode, { currentNav = it }, { showMultiview = true }, onShowTikTod, { showIOMus = true; iOMusAutoOpenSearch = false })
                                    VerticalNavToolbar(currentNav, { currentNav = it }, activeProfile?.avatarEmoji ?: "🎬", Modifier.align(Alignment.CenterStart))
                                }
                            } else {
                                Box(Modifier.fillMaxSize()) {
                                    Box(Modifier.fillMaxSize().padding(bottom = 48.05.dp)) {
                                        AppNavContent(currentNav, viewModel, devMode, { currentNav = it }, { showMultiview = true }, onShowTikTod, { showIOMus = true; iOMusAutoOpenSearch = false })
                                    }
                                    BottomNavSafeAreaGlass(Modifier.align(Alignment.BottomCenter))
                                    BottomNavGlassBar(currentNav, { currentNav = it }, Modifier.align(Alignment.BottomCenter))
                                }
                            }
                        }
                    }
                }
                if (showDualVolumePanel) {
                    Box(Modifier.fillMaxSize().padding(top = 58.dp, start = 14.dp), contentAlignment = Alignment.TopStart) {
                        IOMusDualVolumePanel(
                            videoVolume = videoPlayerState.volume,
                            musicVolume = iOMusState.volume,
                            systemVolume = systemVolumePercent,
                            onVideoVolumeChange = { viewModel.player.setVolume(it) },
                            onMusicVolumeChange = { IOMusRuntime.setVolume(it) },
                            onSystemVolumeChange = onSystemVolumeChange,
                            onDismiss = onDismissDualVolumePanel
                        )
                    }
                }
                }
            }
        }
    }
}



private fun formatMb(bytes: Long): String = String.format(java.util.Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))

private data class StorageEntry(
    val name: String,
    val bytes: Long,
    val files: Int,
    val directories: List<StorageEntry> = emptyList(),
    val largeFiles: List<Pair<String, Long>> = emptyList()
)

private fun inspectStorageDirectory(directory: File, depth: Int = 0, maxDepth: Int = 5): StorageEntry {
    val children = runCatching { directory.listFiles()?.toList().orEmpty() }.getOrDefault(emptyList())
    var totalBytes = 0L
    var totalFiles = 0
    val subdirectories = mutableListOf<StorageEntry>()
    val files = mutableListOf<Pair<String, Long>>()
    children.forEach { child ->
        if (child.isDirectory) {
            val entry = inspectStorageDirectory(child, depth + 1, maxDepth)
            totalBytes += entry.bytes
            totalFiles += entry.files
            if (depth < maxDepth) subdirectories += entry
        } else if (child.isFile) {
            val size = runCatching { child.length() }.getOrDefault(0L)
            totalBytes += size
            totalFiles++
            files += child.name to size
        }
    }
    return StorageEntry(
        name = directory.name.ifBlank { directory.absolutePath },
        bytes = totalBytes,
        files = totalFiles,
        directories = subdirectories.sortedByDescending { it.bytes },
        largeFiles = files.sortedByDescending { it.second }.take(8)
    )
}

private fun appendStorageTree(output: StringBuilder, directory: File, indent: String = "", depth: Int = 0, maxDepth: Int = 5) {
    val entry = inspectStorageDirectory(directory, depth, maxDepth)
    output.appendLine("$indent• ${entry.name}/ — ${formatMb(entry.bytes)}, ${entry.files} file")
    if (depth >= maxDepth) return
    entry.directories.forEach { child ->
        appendStorageTree(output, File(directory, child.name), "$indent  ", depth + 1, maxDepth)
    }
    entry.largeFiles.forEach { (name, size) ->
        output.appendLine("$indent  - $name — ${formatMb(size)}")
    }
}

private fun directoryBytes(directory: File?): Long {
    if (directory == null || !directory.exists()) return 0L
    return runCatching { directory.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)
}

private fun appStorageDiagnostics(context: android.content.Context): String {
    val internalFiles = directoryBytes(context.filesDir)
    val cache = directoryBytes(context.cacheDir)
    val noBackup = directoryBytes(context.noBackupFilesDir)
    val codeCache = directoryBytes(context.codeCacheDir)
    val externalFiles = directoryBytes(context.getExternalFilesDir(null))
    val externalCache = directoryBytes(context.externalCacheDir)
    val databaseBytes = context.databaseList().sumOf { directoryBytes(context.getDatabasePath(it)) }
    val preferencesBytes = directoryBytes(File(context.applicationInfo.dataDir, "shared_prefs"))
    val appData = internalFiles + cache + noBackup + codeCache + externalFiles + externalCache + databaseBytes + preferencesBytes
    val stat = StatFs(context.filesDir.absolutePath)
    return buildString {
        appendLine("PENYIMPANAN NSiO")
        appendLine("Data aplikasi terukur: ${formatMb(appData)}")
        appendLine("• File internal: ${formatMb(internalFiles)}")
        appendLine("• Cache internal: ${formatMb(cache)}")
        appendLine("• File tanpa backup: ${formatMb(noBackup)}")
        appendLine("• Code cache: ${formatMb(codeCache)}")
        appendLine("• Database: ${formatMb(databaseBytes)}")
        appendLine("• Preferensi: ${formatMb(preferencesBytes)}")
        appendLine("• File eksternal aplikasi: ${formatMb(externalFiles)}")
        appendLine("• Cache eksternal: ${formatMb(externalCache)}")
        appendLine()
        appendLine("RINGKASAN PENYIMPANAN TELEGRAM")
        appendLine("• Database TDLib (akun lama direset saat migrasi pertama): ${formatMb(directoryBytes(File(context.filesDir, "telegram/tdlib/database")))}")
        appendLine("• Cache media TDLib lama di data aplikasi: ${formatMb(directoryBytes(File(context.filesDir, "telegram/tdlib/files")))}")
        appendLine("• Cache media TDLib aktif: ${formatMb(directoryBytes(File(context.cacheDir, "telegram/tdlib/files")))}")
        appendLine("• Salinan impor Telegram lama: ${formatMb(directoryBytes(File(context.filesDir, "telegram/imported")))}")
        appendLine()
        appendLine("RINCIAN FILE INTERNAL (terbesar lebih dulu)")
        appendStorageTree(this, context.filesDir)
        appendLine()
        appendLine("RINCIAN CACHE INTERNAL (terbesar lebih dulu)")
        appendStorageTree(this, context.cacheDir)
        appendLine()
        appendLine("RINCIAN FILE TANPA BACKUP")
        appendStorageTree(this, context.noBackupFilesDir)
        appendLine()
        appendLine("RINCIAN FILE EKSTERNAL APLIKASI")
        context.getExternalFilesDir(null)?.let { appendStorageTree(this, it) } ?: appendLine("• Tidak tersedia")
        appendLine()
        appendLine("PARTISI DATA PERANGKAT")
        appendLine("Total: ${formatMb(stat.totalBytes)}")
        appendLine("Tersedia: ${formatMb(stat.availableBytes)}")
        append("Kapasitas partisi bukan ukuran data NSiO.")
    }
}

private fun permissionDiagnostics(context: android.content.Context): String {
    val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
    val requested = info.requestedPermissions.orEmpty()
    val legacyStorage = requested.filter {
        it == android.Manifest.permission.READ_EXTERNAL_STORAGE ||
            it == android.Manifest.permission.WRITE_EXTERNAL_STORAGE
    }
    return buildString {
        appendLine("STATUS IZIN NSiO")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        if (legacyStorage.isEmpty()) appendLine("Izin runtime penyimpanan lama: tidak diminta.")
        legacyStorage.forEach { permission ->
            val granted = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            appendLine("${permission.substringAfterLast('.')}: ${if (granted) "DIIZINKAN" else "BELUM DIIZINKAN"}")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            "android.permission.MANAGE_EXTERNAL_STORAGE" in requested
        ) {
            appendLine("Akses semua file: ${if (Environment.isExternalStorageManager()) "DIIZINKAN" else "BELUM DIIZINKAN"}")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            "android.permission.REQUEST_INSTALL_PACKAGES" in requested
        ) {
            appendLine("Izin memasang paket: ${if (context.packageManager.canRequestPackageInstalls()) "DIIZINKAN" else "BELUM DIIZINKAN"}")
        }
        appendLine("Internet dan status jaringan: izin normal, tidak memakai dialog runtime.")
        append("Hanya izin yang dideklarasikan aplikasi yang ditampilkan.")
    }
}

private fun playerDiagnostics(mediaTitle: String?, state: com.example.player.PlayerState): String {
    val status = when {
        state.error != null -> "ERROR"
        state.isBuffering -> "BUFFERING"
        state.isPlaying -> "PLAYING"
        state.title.isNotBlank() -> "PAUSED / READY"
        else -> "IDLE"
    }
    fun time(ms: Long): String {
        val seconds = ms.coerceAtLeast(0L) / 1000L
        return "%02d:%02d:%02d".format(seconds / 3600, (seconds % 3600) / 60, seconds % 60)
    }
    return buildString {
        appendLine("DIAGNOSTIK MEDIA PLAYER")
        appendLine("Status engine: $status")
        appendLine("Media: ${mediaTitle ?: state.title.ifBlank { "Tidak ada media" }}")
        appendLine("Sedang diputar: ${if (state.isPlaying) "Ya" else "Tidak"}")
        appendLine("Buffering: ${if (state.isBuffering) "Ya" else "Tidak"}")
        appendLine("Posisi: ${time(state.currentPositionMs)}")
        appendLine("Durasi: ${if (state.durationMs > 0L) time(state.durationMs) else "Belum tersedia"}")
        appendLine("Seek: ${if (state.isSeekable) "Didukung" else "Tidak tersedia"}")
        appendLine("Kecepatan: ${state.playbackSpeed}x")
        appendLine("Volume: ${(state.volume * 100).toInt()}%")
        append("Error: ${state.error ?: "Tidak ada"}")
    }
}

private fun developerDiagnostics(
    context: android.content.Context,
    playerState: com.example.player.PlayerState,
    mediaCount: Int,
    playlistCount: Int
): String {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    return buildString {
        appendLine("NSiO • DEVELOPER DIAGNOSTICS")
        appendLine("Package: ${context.packageName}")
        appendLine("Versi: ${info.versionName ?: "unknown"} (${info.versionCode})")
        appendLine("Android API: ${Build.VERSION.SDK_INT}")
        appendLine("Perangkat: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Media terdaftar: $mediaCount")
        appendLine("Playlist/sumber: $playlistCount")
        appendLine("Player: ${when { playerState.error != null -> "ERROR"; playerState.isBuffering -> "BUFFERING"; playerState.isPlaying -> "PLAYING"; else -> "IDLE / PAUSED" }}")
        appendLine("Crash log tersedia: ${if (CrashLogStore.read(context) != null) "Ya" else "Tidak"}")
        appendLine()
        append("Tools aktif: player (444), crash log (111), izin (666), penyimpanan (777), jaringan (555).")
    }
}

@Composable
private fun AppNavContent(
    destination: NavDestination,
    viewModel: MainViewModel,
    devMode: Boolean,
    onNavigate: (NavDestination) -> Unit,
    onNavigateToMultiview: () -> Unit,
    onNavigateToTikTod: () -> Unit,
    onNavigateToIOMus: () -> Unit
) {
    AnimatedContent(
        targetState = destination,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "screen_nav_transition"
    ) { targetDest ->
        DevModeSelection(enabled = devMode) {
        when (targetDest) {
            NavDestination.HOME -> HomeScreen(
                viewModel = viewModel,
                onNavigateToExtension = { onNavigate(NavDestination.PLAYLIST) },
                onNavigateToMultiview = onNavigateToMultiview,
                onNavigateToTikTod = onNavigateToTikTod,
                onNavigateToIOMus = onNavigateToIOMus
            )
            NavDestination.PLAYLIST -> PlaylistSelectionScreen(viewModel = viewModel, onNavigateToHome = { onNavigate(NavDestination.HOME) }, onNavigateToSourceManagement = { onNavigate(NavDestination.EXTENSION) })
            NavDestination.EXTENSION -> SourceManagementScreen(
                viewModel = viewModel,
                onNavigateToHome = { onNavigate(NavDestination.HOME) }
            )
            NavDestination.SETTINGS -> SettingsScreen(
                viewModel = viewModel
            )
            NavDestination.PROFILE -> ProfileScreen(
                viewModel = viewModel
            )
        }
        }
    }
}


@Composable
private fun DevModeSelection(enabled: Boolean, content: @Composable () -> Unit) {
    // Avoid wrapping dialogs and their separate Compose window in the parent selection hierarchy.
    // SelectionContainer can crash on long-press when Dialog content belongs to another layout tree.
    content()
}
