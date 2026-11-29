package com.example.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.data.security.TelegramApiCredentialStore
import com.example.data.security.TelegramPinStore
import com.example.data.telegram.TelegramClientManager
import com.example.data.telegram.TelegramCatalogSync
import com.example.data.telegram.TelegramAccountReset
import kotlinx.coroutines.launch
import com.example.ui.MainViewModel

@Composable
fun TelegramIntegrationScreen(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by TelegramClientManager.state.collectAsState()
    val syncProgress by TelegramCatalogSync.progress.collectAsState()
    val playlists by viewModel.sourcePlaylists.collectAsState()
    val credentialStore = remember(context) { TelegramApiCredentialStore(context) }
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var loginStep by remember { mutableStateOf(0) }
    var resetInProgress by remember { mutableStateOf(true) }
    var resetReady by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var sourceFilter by remember { mutableStateOf("Semua") }
    var telegramUrl by remember { mutableStateOf("") }
    var isResolvingLink by remember { mutableStateOf(false) }
    var selectedChats by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var credentialsSaved by remember { mutableStateOf(false) }
    var showLogoutDialog by remember { mutableStateOf(false) }
    var pinEnabled by remember { mutableStateOf(TelegramPinStore.isEnabled(context)) }
    var showPinSetupDialog by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var pinConfirmation by remember { mutableStateOf("") }
    var mediaPickerChatId by remember { mutableStateOf<Long?>(null) }
    var selectedMediaIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pendingDeletePlaylist by remember { mutableStateOf<com.example.data.model.SourcePlaylist?>(null) }
    val refreshingTelegramIds by viewModel.refreshingTelegramPlaylistIds.collectAsState()
    val refreshingAllTelegram by viewModel.isRefreshingAllTelegramSources.collectAsState()

    LaunchedEffect(state.message) {
        if (state.message.startsWith("Memuat daftar") ||
            state.message.startsWith("Memuat dialog") ||
            state.message.startsWith("Daftar grup dan channel") ||
            state.message.startsWith("Gagal memuat seluruh dialog") ||
            state.message.startsWith("Respons tidak dikenal saat memuat dialog") ||
            state.message.startsWith("Mengakhiri sesi Telegram") ||
            state.message.startsWith("Mengirim permintaan penutupan") ||
            state.message.startsWith("Permintaan diterima TDLib") ||
            state.message.startsWith("Mengulangi permintaan penutupan") ||
            state.message.startsWith("TDLib belum menyelesaikan penutupan") ||
            state.message.startsWith("TDLib menolak permintaan penutupan") ||
            state.message.startsWith("TDLib terlambat mengakui") ||
            state.message.startsWith("Meminta Telegram mengakhiri sesi NSiO") ||
            state.message.startsWith("Menutup database Telegram lama") ||
            state.message.startsWith("TDLib menerima penutupan database") ||
            state.message.startsWith("Mengakhiri sesi Telegram NSiO") ||
            state.message.startsWith("Server menerima logout sesi NSiO") ||
            state.message.startsWith("Logout sesi NSiO terkonfirmasi") ||
            state.message.startsWith("Telegram belum mengonfirmasi logout sesi NSiO") ||
            state.message.startsWith("Logout Telegram gagal")
        ) {
            Toast.makeText(context, state.message, Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(state.stage) {
        when (state.stage) {
            TelegramClientManager.AuthStage.WAITING_PHONE -> loginStep = 2
            TelegramClientManager.AuthStage.WAITING_CODE -> loginStep = 3
            TelegramClientManager.AuthStage.WAITING_PASSWORD -> loginStep = 4
            TelegramClientManager.AuthStage.READY -> loginStep = 5
            else -> Unit
        }
        val milestone = when (state.stage) {
            TelegramClientManager.AuthStage.INITIALIZING -> state.message
            TelegramClientManager.AuthStage.WAITING_PHONE -> "Telegram siap menerima nomor telepon."
            TelegramClientManager.AuthStage.WAITING_CODE -> "Kode verifikasi Telegram diminta."
            TelegramClientManager.AuthStage.WAITING_PASSWORD -> "Telegram meminta verifikasi dua langkah."
            TelegramClientManager.AuthStage.READY -> "Akun Telegram berhasil terhubung."
            TelegramClientManager.AuthStage.ERROR -> state.message
            TelegramClientManager.AuthStage.NOT_CONFIGURED -> null
        }
        milestone?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    LaunchedEffect(syncProgress.status, syncProgress.activeSource) {
        if (syncProgress.running && syncProgress.status.isNotBlank()) {
            Toast.makeText(context, syncProgress.status, Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(Unit) {
        resetInProgress = true
        val reset = runCatching { TelegramAccountReset.resetLegacyAccountOnce(context) }.getOrDefault(false)
        resetReady = reset
        pinEnabled = TelegramPinStore.isEnabled(context)
        if (reset) {
            if (!pinEnabled) viewModel.unlockTelegramAccess()
            loginStep = 0
            val saved = runCatching { credentialStore.loadOrThrow() }.getOrNull()
            if (saved != null) {
                apiId = saved.apiId
                apiHash = saved.apiHash
                credentialsSaved = true
                TelegramClientManager.initialize(context, "app-global")
            }
        }
        resetInProgress = false
        if (!reset) feedback = "Reset data akun Telegram belum berhasil. NSiO tidak akan membuka sesi baru sebelum database lama berhasil ditutup dan dibersihkan."
    }

    val telegramPlaylists = remember(playlists) {
        playlists.filter { it.sourceType.startsWith("TELEGRAM", true) }
            .sortedBy { it.name.lowercase() }
    }
    val visibleChats = remember(state.chats, search, sourceFilter) {
        state.chats.filter { chat ->
            val matchesSearch = chat.title.contains(search.trim(), ignoreCase = true)
            val matchesFilter = when (sourceFilter) {
                "Grup" -> chat.kind == "Grup" && !chat.isArchived
                "Channel" -> chat.kind == "Channel" && !chat.isArchived
                "Bot" -> chat.kind == "Bot"
                "Arsip" -> chat.isArchived
                else -> chat.kind == "Grup" || chat.kind == "Channel" || chat.kind == "Bot"
            }
            matchesSearch && matchesFilter
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground
    ) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(18.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Integrasi Telegram", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Kunci akses dengan PIN", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (pinEnabled) "PIN aktif untuk akses Telegram" else "PIN nonaktif (default)", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = pinEnabled, onCheckedChange = { enabled ->
                        if (enabled) { pinInput = ""; pinConfirmation = ""; showPinSetupDialog = true }
                        else { TelegramPinStore.clear(context); pinEnabled = false; viewModel.unlockTelegramAccess() }
                    })
                }
                if (resetInProgress) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(state.message.takeIf { it.isNotBlank() && it != "Telegram belum dihubungkan." } ?: "Menyiapkan penyimpanan Telegram baru…", fontSize = 11.sp)
                    }
                } else {
                    AnimatedContent(targetState = loginStep, transitionSpec = { (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 3 } + fadeOut()) }, label = "telegram_login_steps") { step ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (step) {
                                0 -> {
                                    when (state.stage) {
                                        TelegramClientManager.AuthStage.INITIALIZING -> {
                                            Text("Memulihkan sesi Telegram yang tersimpan…")
                                        }
                                        TelegramClientManager.AuthStage.ERROR -> {
                                            Text("Status sesi Telegram belum dapat dipastikan. Data akun dan database lokal tidak dihapus.")
                                            Text(state.message, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                                        }
                                        TelegramClientManager.AuthStage.NOT_CONFIGURED -> {
                                            Text("Hubungkan akun Telegram")
                                            Button(
                                                onClick = { loginStep = 1 },
                                                enabled = resetReady && !resetInProgress,
                                                modifier = Modifier.fillMaxWidth()
                                            ) { Text("Hubungkan Telegram") }
                                        }
                                        else -> Text("Menyiapkan status akun Telegram…")
                                    }
                                }
                                1 -> { TextButton(onClick = { loginStep = 0 }) { Text("Kembali") }; Text("Tahap 1 · API Telegram"); OutlinedTextField(apiId, { apiId = it.filter(Char::isDigit).take(20) }, modifier = Modifier.fillMaxWidth(), label = { Text("API ID") }); OutlinedTextField(apiHash, { apiHash = it.filter { c -> c in '0'..'9' || c.lowercaseChar() in 'a'..'f' }.take(32) }, modifier = Modifier.fillMaxWidth(), label = { Text("API HASH") }, visualTransformation = PasswordVisualTransformation()); Button(onClick = { runCatching { credentialStore.save(apiId.trim(), apiHash.trim()); credentialsSaved = true; TelegramClientManager.initialize(context, "app-global") }.onFailure { feedback = it.localizedMessage } }, enabled = resetReady && apiId.isNotBlank() && apiHash.length == 32 && !state.isAuthenticating, modifier = Modifier.fillMaxWidth()) { Text("Masuk") } }
                                2 -> { TextButton(onClick = { loginStep = 1 }) { Text("Kembali") }; Text("Tahap 2 · Nomor telepon"); OutlinedTextField(phone, { phone = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Nomor + kode negara") }); Button(onClick = { runCatching { TelegramClientManager.submitPhoneNumber(phone) }.onFailure { feedback = it.localizedMessage } }, enabled = phone.isNotBlank() && !state.isAuthenticating, modifier = Modifier.fillMaxWidth()) { Text("Kirim kode") } }
                                3 -> { TextButton(onClick = { loginStep = 2 }) { Text("Kembali") }; Text("Tahap 3 · Kode login"); OutlinedTextField(code, { code = it.filter(Char::isDigit) }, modifier = Modifier.fillMaxWidth(), label = { Text("Kode Telegram") }); Button(onClick = { runCatching { TelegramClientManager.submitCode(code) }.onFailure { feedback = it.localizedMessage } }, enabled = code.isNotBlank() && !state.isAuthenticating, modifier = Modifier.fillMaxWidth()) { Text("Verifikasi") }; TextButton(onClick = { TelegramClientManager.resendAuthenticationCode() }, enabled = !state.isAuthenticating) { Text("Kirim ulang kode") } }
                                4 -> { TextButton(onClick = { loginStep = 3 }) { Text("Kembali") }; Text("Verifikasi dua langkah"); OutlinedTextField(password, { password = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Password 2FA") }, visualTransformation = PasswordVisualTransformation()); Button(onClick = { runCatching { TelegramClientManager.submitPassword(password) }.onFailure { feedback = it.localizedMessage } }, enabled = password.isNotBlank() && !state.isAuthenticating, modifier = Modifier.fillMaxWidth()) { Text("Masuk") } }
                                else -> {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        androidx.compose.material3.Icon(Icons.Default.Send, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(state.accountName.ifBlank { "Akun Telegram" }, fontWeight = FontWeight.Bold)
                                            Text("Telegram terhubung", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                                        }
                                        TextButton(onClick = { showLogoutDialog = true }) { Text("Logout NSiO", color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                            }
                            if (state.stage == TelegramClientManager.AuthStage.INITIALIZING || state.isAuthenticating) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp); Text(state.message, fontSize = 11.sp) } else if (state.stage != TelegramClientManager.AuthStage.NOT_CONFIGURED) Text(state.message, fontSize = 11.sp, color = if (state.stage == TelegramClientManager.AuthStage.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                            if (state.stage == TelegramClientManager.AuthStage.ERROR || (!resetReady && !resetInProgress)) {
                                TextButton(
                                    onClick = {
                                        if (!resetReady) {
                                            resetInProgress = true
                                            feedback = null
                                            coroutineScope.launch {
                                                val reset = runCatching {
                                                    TelegramAccountReset.resetLegacyAccountOnce(context)
                                                }.getOrDefault(false)
                                                resetReady = reset
                                                if (reset) {
                                                    val saved = runCatching { credentialStore.loadOrThrow() }.getOrNull()
                                                    if (saved != null) {
                                                        apiId = saved.apiId
                                                        apiHash = saved.apiHash
                                                        credentialsSaved = true
                                                        TelegramClientManager.initialize(context, "app-global")
                                                    }
                                                    feedback = null
                                                } else {
                                                    feedback = "Pemeriksaan ulang belum berhasil. Database, kredensial, dan sesi Telegram tetap dipertahankan."
                                                }
                                                resetInProgress = false
                                            }
                                        } else {
                                            TelegramClientManager.retryInitialization(context, "app-global")
                                        }
                                    },
                                    enabled = !state.isAuthenticating && !resetInProgress
                                ) {
                                    Text(if (!resetReady) "Ulangi pemeriksaan Telegram" else "Coba hubungkan kembali")
                                }
                            }
                            if (feedback != null) Text(feedback!!, color = MaterialTheme.colorScheme.error, fontSize = 10.sp)
                        }
                    }
                }
            }
        }

        if (state.stage == TelegramClientManager.AuthStage.READY && resetReady && !resetInProgress) {
            if (state.isLoadingChats) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(state.message, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            item {
                Column(
                    modifier = Modifier.fillMaxWidth().background(
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(16.dp)
                    ).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Tambah melalui link Telegram", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = telegramUrl,
                        onValueChange = { telegramUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Link grup, channel, atau bot") },
                        placeholder = { Text("https://t.me/nama_sumber") }
                    )
                    Button(
                        onClick = {
                            isResolvingLink = true
                            TelegramClientManager.resolveSourceLink(telegramUrl) { chatId, message ->
                                isResolvingLink = false
                                feedback = message
                                if (chatId != null) {
                                    val title = state.chats.firstOrNull { it.id == chatId }?.title ?: "Telegram $chatId"
                                    viewModel.addTelegramChatPlaylist(chatId, title)
                                    telegramUrl = ""
                                    Toast.makeText(context, "Playlist '$title' ditambahkan.", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = telegramUrl.isNotBlank() && !isResolvingLink,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isResolvingLink) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Text("Periksa link & tambahkan playlist")
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sumber Telegram", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(search, { search = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Cari grup, channel, atau bot yang pernah berinteraksi") })
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("Semua", "Grup", "Channel", "Bot", "Arsip").forEach { filter ->
                            FilterChip(selected = sourceFilter == filter, onClick = { sourceFilter = filter }, label = { Text(filter, fontSize = 11.sp) })
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${visibleChats.size} sumber ditemukan", modifier = Modifier.weight(1f), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { TelegramClientManager.loadChats() }) { Text("Refresh") }
                        TextButton(
                            onClick = { TelegramClientManager.loadMoreChats() },
                            enabled = !state.isLoadingChats
                        ) { Text("Muat batch berikutnya") }
                    }
                }
            }
            item(key = "telegram-chat-list-and-add") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp)
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                            .clip(RoundedCornerShape(14.dp)).padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(visibleChats, key = { it.id }) { chat ->
                val isConfiguredSource = telegramPlaylists.any { it.url == "telegram://chat/${chat.id}" }
                var avatarUri by remember(chat.id, chat.photoPath) { mutableStateOf(chat.photoPath) }
                LaunchedEffect(chat.id, chat.photoFileId) {
                    if (avatarUri.isBlank() && chat.photoFileId > 0) TelegramClientManager.downloadChatPhoto(chat.id) { path ->
                        if (!path.isNullOrBlank()) avatarUri = android.net.Uri.fromFile(java.io.File(path)).toString()
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !isConfiguredSource) {
                        selectedChats = if (chat.id in selectedChats) selectedChats - chat.id else selectedChats + chat.id
                    }.background(
                        if (chat.id in selectedChats) MaterialTheme.colorScheme.primary.copy(alpha = 0.09f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.22f),
                        RoundedCornerShape(12.dp)
                    ).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (avatarUri.isNotBlank()) AsyncImage(model = avatarUri, contentDescription = chat.title, modifier = Modifier.size(42.dp))
                    else androidx.compose.material3.Icon(imageVector = androidx.compose.material.icons.Icons.Default.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(42.dp).padding(8.dp))
                    Spacer(Modifier.size(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(chat.title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(chat.kind + if (chat.isArchived) " • Arsip" else "", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Checkbox(
                        checked = chat.id in selectedChats || isConfiguredSource,
                        onCheckedChange = { checked -> selectedChats = if (checked) selectedChats + chat.id else selectedChats - chat.id },
                        enabled = !isConfiguredSource
                    )
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (isConfiguredSource) Text("Sudah ada", fontSize = 9.sp, color = MaterialTheme.colorScheme.primary)
                        TextButton(
                            onClick = {
                                mediaPickerChatId = chat.id
                                selectedMediaIds = emptySet()
                                TelegramClientManager.loadRecentMedia(chat.id)
                            },
                            enabled = isConfiguredSource,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) { Text(if (isConfiguredSource) "Pilih media" else "Tambah sumber dulu", fontSize = 10.sp) }
                    }
                }
                    }
                    Button(
                        onClick = {
                            val chosen = state.chats.filter { it.id in selectedChats }
                            val newSources = chosen.filterNot { chat ->
                                telegramPlaylists.any { it.url == "telegram://chat/${chat.id}" }
                            }
                            val alreadyAdded = chosen.size - newSources.size
                            newSources.forEach { viewModel.addTelegramChatPlaylist(it.id, it.title) }
                            selectedChats = emptySet()
                            val message = buildString {
                                append("${newSources.size} playlist Telegram ditambahkan")
                                if (alreadyAdded > 0) append("; ${alreadyAdded} sudah ada, tidak digandakan")
                                append(".")
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        },
                        enabled = selectedChats.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Tambahkan ${selectedChats.size} playlist") }
                }
            }
            if (mediaPickerChatId != null && state.mediaChatId == mediaPickerChatId) {
                item(key = "telegram-media-picker") {
                    Column(
                        modifier = Modifier.fillMaxWidth().background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f), RoundedCornerShape(14.dp)
                        ).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Pilih foto & video • ${state.media.size} ditemukan",
                            fontSize = 12.sp, fontWeight = FontWeight.Bold
                        )
                        Text("Tandai media yang ingin dimasukkan ke playlist sumber ini. Isi percakapan dan postingan teks tidak ditampilkan.", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                val allIds = state.media.map { it.messageId }.toSet()
                                selectedMediaIds = if (selectedMediaIds.containsAll(allIds)) emptySet() else allIds
                            }) { Text(if (state.media.isNotEmpty() && selectedMediaIds.containsAll(state.media.map { it.messageId })) "Batal pilih semua" else "Pilih semua") }
                            Text("${selectedMediaIds.size} dipilih", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                        }
                        state.media.forEach { media ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.45f))
                                    .clickable {
                                        selectedMediaIds = if (media.messageId in selectedMediaIds) selectedMediaIds - media.messageId else selectedMediaIds + media.messageId
                                    }.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = media.messageId in selectedMediaIds,
                                    onCheckedChange = { checked ->
                                        selectedMediaIds = if (checked) selectedMediaIds + media.messageId else selectedMediaIds - media.messageId
                                    }
                                )
                                androidx.compose.material3.Icon(
                                    imageVector = if (media.isPhoto) Icons.Default.Image else Icons.Default.Movie,
                                    contentDescription = if (media.isPhoto) "Foto" else "Video",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
                                    Text(if (media.isPhoto) "Foto Telegram" else "Video Telegram", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                    Text(media.title.ifBlank { "Media ${media.messageId}" }, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                Text(if (media.isPhoto) "FOTO" else "VIDEO", fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (state.isLoadingMedia) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text(state.message, fontSize = 10.sp)
                            }
                        }
                        Button(
                            onClick = {
                                val selected = state.media.filter { it.messageId in selectedMediaIds }
                                val source = state.chats.firstOrNull { it.id == mediaPickerChatId }
                                viewModel.addTelegramMediaBatchToPlaylist(
                                    selected,
                                    "telegram://chat/${mediaPickerChatId}",
                                    source?.title ?: "Telegram ${mediaPickerChatId}"
                                ) { added, failed ->
                                    if (failed == 0) {
                                        selectedMediaIds = emptySet()
                                    } else {
                                        Toast.makeText(
                                            context,
                                            "$added media tersimpan; $failed gagal. Pilihan dipertahankan agar bisa dicoba lagi.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            },
                            enabled = selectedMediaIds.isNotEmpty() && !state.isLoadingMedia,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Tambahkan ${selectedMediaIds.size} media ke playlist") }
                        if (state.hasMoreMedia) {
                            TextButton(
                                onClick = { TelegramClientManager.loadMoreChatMedia(mediaPickerChatId!!) },
                                enabled = !state.isLoadingMedia
                            ) { Text("Muat media lainnya") }
                        }
                    }
                }
            }
            item {
                Button(
                    onClick = {
                        val chosen = state.chats.filter { it.id in selectedChats }
                        chosen.forEach { viewModel.addTelegramChatPlaylist(it.id, it.title) }
                        selectedChats = emptySet()
                        Toast.makeText(context, "${chosen.size} playlist Telegram ditambahkan.", Toast.LENGTH_SHORT).show()
                    },
                    enabled = selectedChats.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Tambahkan ${selectedChats.size} playlist") }
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Playlist Telegram tersimpan (${telegramPlaylists.size})", modifier = Modifier.weight(1f), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = { viewModel.refreshAllTelegramPlaylists() }, enabled = !refreshingAllTelegram) {
                    if (refreshingAllTelegram) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    else androidx.compose.material3.Icon(Icons.Default.Refresh, contentDescription = "Refresh semua sumber")
                    Text("Refresh semua", fontSize = 10.sp)
                }
            }
        }
        if (syncProgress.running || syncProgress.status.isNotBlank()) {
            item(key = "telegram-refresh-progress") {
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (syncProgress.running) CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                        Text(
                            syncProgress.activeSource.ifBlank { if (syncProgress.running) "Refresh Telegram" else "Status refresh terakhir" },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        if (syncProgress.totalSources > 0) {
                            Text(
                                "${syncProgress.completedSources}/${syncProgress.totalSources} sumber",
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(
                        syncProgress.status,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (syncProgress.running) {
                        Text(
                            "Batch ${syncProgress.batchesProcessed} • ${syncProgress.mediaDiscovered} media baru ditemukan",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        items(telegramPlaylists, key = { it.id }) { playlist ->
            Row(
                modifier = Modifier.fillMaxWidth().background(
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(12.dp)
                ).padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (playlist.thumbnailUrl.isNotBlank()) {
                    AsyncImage(model = playlist.thumbnailUrl, contentDescription = "Avatar ${playlist.name}", modifier = Modifier.size(38.dp).clip(RoundedCornerShape(50)))
                } else {
                    androidx.compose.material3.Icon(Icons.Default.Language, contentDescription = "Sumber Telegram", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                }
                Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(playlist.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text("${playlist.itemCount} media • ${playlist.sourceType.removePrefix("TELEGRAM_").lowercase().replaceFirstChar { it.uppercase() }}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { viewModel.refreshTelegramPlaylist(playlist.id) }, enabled = playlist.id !in refreshingTelegramIds && !refreshingAllTelegram) {
                    if (playlist.id in refreshingTelegramIds) CircularProgressIndicator(modifier = Modifier.size(17.dp), strokeWidth = 2.dp)
                    else androidx.compose.material3.Icon(Icons.Default.Refresh, contentDescription = "Refresh ${playlist.name}")
                }
                IconButton(onClick = { pendingDeletePlaylist = playlist }) {
                    androidx.compose.material3.Icon(Icons.Default.Delete, contentDescription = "Hapus ${playlist.name}", tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    }

    pendingDeletePlaylist?.let { playlist ->
        AlertDialog(
            onDismissRequest = { pendingDeletePlaylist = null },
            title = { Text("Hapus sumber Telegram?") },
            text = { Text("Sumber '${playlist.name}' dan semua media Telegram yang tersimpan di playlist ini akan dihapus dari NSiO. Grup/channel Telegram di server tidak akan dihapus.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeletePlaylist = null
                    viewModel.deleteSourcePlaylist(playlist)
                }) { Text("Hapus", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDeletePlaylist = null }) { Text("Batal") } }
        )
    }
    if (showPinSetupDialog) {
        AlertDialog(
            onDismissRequest = { showPinSetupDialog = false },
            title = { Text("Atur PIN Telegram") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Buat PIN 4–8 angka. PIN ini melindungi integrasi, playlist, dan seluruh media Telegram di Beranda NSiO.")
                    OutlinedTextField(pinInput, { pinInput = it.filter(Char::isDigit).take(8) }, singleLine = true, label = { Text("PIN baru") }, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(pinConfirmation, { pinConfirmation = it.filter(Char::isDigit).take(8) }, singleLine = true, label = { Text("Ulangi PIN") }, visualTransformation = PasswordVisualTransformation())
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    runCatching {
                        require(pinInput.length in 4..8 && pinInput == pinConfirmation) { "PIN harus 4–8 angka dan kedua isian harus sama." }
                        TelegramPinStore.setPin(context, pinInput)
                        pinEnabled = true
                        viewModel.lockTelegramAccess()
                        showPinSetupDialog = false
                        feedback = null
                    }.onFailure { feedback = it.localizedMessage }
                }) { Text("Simpan PIN") }
            },
            dismissButton = { TextButton(onClick = { showPinSetupDialog = false }) { Text("Batal") } }
        )
    }
    if (showLogoutDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutDialog = false },
            title = { Text("Keluar dari Telegram?") },
            text = { Text("Hanya sesi Telegram milik NSiO yang akan di-logout dari server. Sesi di perangkat lain tetap aktif. Setelah server mengonfirmasi logout, seluruh database, kredensial, cache, metadata, unduhan, PIN, dan playlist sumber Telegram lokal akan dihapus. Data non-Telegram dan tata letak NSiO tetap dipertahankan.") },
            confirmButton = {
                TextButton(onClick = {
                    showLogoutDialog = false
                    coroutineScope.launch {
                        resetInProgress = true
                        val ok = TelegramAccountReset.resetAccount(context)
                        resetInProgress = false
                        if (ok) {
                            loginStep = 0
                            apiId = ""; apiHash = ""; phone = ""; code = ""; password = ""
                            credentialsSaved = false
                            pinEnabled = TelegramPinStore.isEnabled(context)
                            resetReady = true
                            viewModel.unlockTelegramAccess()
                            feedback = null
                        } else feedback = "Logout server atau pembersihan lokal belum berhasil. Data lokal Telegram tetap dipertahankan sampai logout terkonfirmasi."
                    }
                }) { Text("Logout NSiO & hapus data lokal", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutDialog = false }) { Text("Batal") }
            }
        )
    }
}
