package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.data.model.Profile
import com.example.data.backup.BackupAmanManager
import com.example.data.backup.ProfileBackupCrypto
import com.example.ui.MainViewModel

@Composable
fun ProfileLoginScreen(
    viewModel: MainViewModel,
    onLogin: () -> Unit
) {
    val context = LocalContext.current
    val profiles by viewModel.profiles.collectAsState()
    val activeProfile by viewModel.activeProfile.collectAsState()
    var pendingLoginProfileId by remember { mutableStateOf<String?>(null) }
    var pinProfile by remember { mutableStateOf<Profile?>(null) }
    var pinValue by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    var showAddProfile by remember { mutableStateOf(false) }
    var newProfileName by remember { mutableStateOf("") }
    var newProfileAvatar by remember { mutableStateOf("👤") }
    var newProfilePin by remember { mutableStateOf("") }
    var newProfilePinEnabled by remember { mutableStateOf(false) }
    var restoreJson by remember { mutableStateOf<String?>(null) }
    var restorePin by remember { mutableStateOf("") }
    var showRestorePin by remember { mutableStateOf(false) }
    var existingRestoreProfile by remember { mutableStateOf<Profile?>(null) }
    var existingTargetPin by remember { mutableStateOf("") }
    var existingTargetPinError by remember { mutableStateOf<String?>(null) }
    var pendingExistingRestoreJson by remember { mutableStateOf<String?>(null) }
    var pendingExistingRestoreBackupPin by remember { mutableStateOf("") }
    val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val json = runCatching { context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: error("File tidak dapat dibaca") }
            json.onSuccess { content ->
                val encrypted = runCatching { org.json.JSONObject(content).optString("backupType") == "PROFILE_BACKUP_ENCRYPTED" }.getOrDefault(false)
                if (encrypted) { restoreJson = content; restorePin = ""; showRestorePin = true }
                else {
                    val root = org.json.JSONObject(BackupAmanManager.extractJson(content))
                    val sourceId = root.optJSONObject("profile")?.optString("id").orEmpty()
                    val existing = profiles.firstOrNull { it.id == sourceId }
                    if (existing != null) {
                        pendingExistingRestoreJson = content
                        pendingExistingRestoreBackupPin = ""
                        existingRestoreProfile = existing
                        existingTargetPin = ""
                        existingTargetPinError = null
                    } else viewModel.restoreBackupAsNewProfile(content) { result -> viewModel.showStatus(result.message) }
                }
            }.onFailure { viewModel.showStatus("Gagal membaca backup: " + it.localizedMessage) }
        }
    }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            newProfileAvatar = uri.toString()
        }
    }

    LaunchedEffect(activeProfile?.id, pendingLoginProfileId) {
        if (pendingLoginProfileId != null && activeProfile?.id == pendingLoginProfileId) {
            pendingLoginProfileId = null
            onLogin()
        }
    }

    fun selectProfile(profile: Profile) {
        pendingLoginProfileId = profile.id
        viewModel.switchProfile(profile)
    }

    Box(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "NSiO",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Black
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Pilih Profil",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(28.dp))

            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
                contentPadding = PaddingValues(vertical = 4.dp)
            ) {
                items(profiles, key = { it.id }) { profile ->
                    Column(
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (profile.isPinEnabled) {
                                pinProfile = profile
                                pinValue = ""
                                pinError = null
                            } else {
                                selectProfile(profile)
                            }
                        },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier.size(92.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(84.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                    .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (profile.avatarEmoji.startsWith("content://") ||
                                    profile.avatarEmoji.startsWith("https://") ||
                                    profile.avatarEmoji.startsWith("file://")
                                ) {
                                    AsyncImage(
                                        model = profile.avatarEmoji,
                                        contentDescription = "Foto profil ${profile.name}",
                                        modifier = Modifier.fillMaxSize().clip(CircleShape)
                                    )
                                } else {
                                    Text(profile.avatarEmoji, style = MaterialTheme.typography.headlineMedium)
                                }
                            }
                            if (profile.isPinEnabled) {
                                Surface(
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .offset(x = 1.dp, y = 1.dp)
                                        .size(29.dp)
                                        .shadow(3.dp, CircleShape),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surface,
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.outline
                                    )
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Default.Lock,
                                            contentDescription = "Profil dilindungi PIN",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            profile.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                }
                item(key = "add-profile") {
                    Column(
                        modifier = Modifier.fillMaxWidth().clickable { showAddProfile = true },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(84.dp)
                                .clip(CircleShape)
                                .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Tambah profil",
                                modifier = Modifier.size(38.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Tambah",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = { restorePicker.launch(arrayOf("application/json", "text/plain")) },
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(18.dp)
            ) {
                Text("Pulihkan Akun")
            }
        }
    }

    if (showRestorePin) {
        AlertDialog(
            onDismissRequest = { showRestorePin = false; restoreJson = null; restorePin = "" },
            title = { Text("PIN Backup") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Masukkan PIN backup. PIN ini akan menjadi PIN profil baru.")
                OutlinedTextField(value = restorePin, onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) restorePin = it }, label = { Text("PIN 4 digit") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            } },
            confirmButton = { Button(enabled = restorePin.length == 4, onClick = {
                val json = restoreJson ?: return@Button
                val pin = restorePin
                showRestorePin = false; restoreJson = null
                val decoded = runCatching { org.json.JSONObject(ProfileBackupCrypto.decrypt(org.json.JSONObject(BackupAmanManager.extractJson(json)), pin)) }
                if (decoded.isFailure) {
                    restoreJson = json
                    showRestorePin = true
                    viewModel.showStatus("PIN backup salah atau file backup rusak.")
                } else {
                    val sourceId = decoded.getOrThrow().optJSONObject("profile")?.optString("id").orEmpty()
                    val existing = profiles.firstOrNull { it.id == sourceId }
                    if (existing != null) {
                        pendingExistingRestoreJson = json
                        pendingExistingRestoreBackupPin = pin
                        existingRestoreProfile = existing
                        existingTargetPin = ""
                        existingTargetPinError = null
                    } else viewModel.restoreBackupAsNewProfile(json, pin) { result -> viewModel.showStatus(result.message) }
                    restorePin = ""
                }
            }) { Text("Pulihkan") } },
            dismissButton = { TextButton(onClick = { showRestorePin = false; restoreJson = null; restorePin = "" }) { Text("Batal") } }
        )
    }
    existingRestoreProfile?.let { profile ->
        AlertDialog(
            onDismissRequest = { existingRestoreProfile = null; existingTargetPin = ""; pendingExistingRestoreJson = null; pendingExistingRestoreBackupPin = "" },
            title = { Text("Profil sudah tersedia") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Identitas backup cocok dengan profil ${profile.name}. Pulihkan isi backup ke profil ini tanpa membuat duplikat.")
                    if (profile.isPinEnabled) {
                        OutlinedTextField(
                            value = existingTargetPin,
                            onValueChange = { value -> if (value.length <= 4 && value.all(Char::isDigit)) { existingTargetPin = value; existingTargetPinError = null } },
                            label = { Text("PIN profil penerima") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            isError = existingTargetPinError != null
                        )
                        existingTargetPinError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = {
                Button(enabled = !profile.isPinEnabled || existingTargetPin.length == 4, onClick = {
                    if (profile.isPinEnabled && existingTargetPin != profile.pin) {
                        existingTargetPin = ""
                        existingTargetPinError = "PIN profil tidak sesuai."
                    } else {
                        val json = pendingExistingRestoreJson ?: return@Button
                        val backupPin = pendingExistingRestoreBackupPin
                        existingRestoreProfile = null
                        pendingExistingRestoreJson = null
                        existingTargetPin = ""
                        pendingExistingRestoreBackupPin = ""
                        viewModel.restoreBackupToExistingProfile(json, profile.id, backupPin) { result -> viewModel.showStatus(result.message) }
                    }
                }) { Text("Pulihkan ke Profil Ini") }
            },
            dismissButton = {
                TextButton(onClick = { existingRestoreProfile = null; existingTargetPin = ""; pendingExistingRestoreJson = null; pendingExistingRestoreBackupPin = "" }) { Text("Batal") }
            }
        )
    }
    pinProfile?.let { profile ->
        AlertDialog(
            onDismissRequest = { pinProfile = null; pinValue = ""; pinError = null },
            title = { Text("PIN ${profile.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Masukkan PIN profil untuk melanjutkan.")
                    OutlinedTextField(
                        value = pinValue,
                        onValueChange = { value ->
                            if (value.length <= 4 && value.all(Char::isDigit)) {
                                pinValue = value
                                pinError = null
                            }
                        },
                        label = { Text("PIN 4 digit") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        isError = pinError != null
                    )
                    pinError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                Button(enabled = pinValue.length == 4, onClick = {
                    if (pinValue == profile.pin) {
                        pinProfile = null
                        pinValue = ""
                        pinError = null
                        selectProfile(profile)
                    } else {
                        pinValue = ""
                        pinError = "PIN tidak sesuai. Coba lagi."
                    }
                }) { Text("Buka Profil") }
            },
            dismissButton = {
                TextButton(onClick = { pinProfile = null; pinValue = ""; pinError = null }) { Text("Batal") }
            }
        )
    }

    if (showAddProfile) {
        AlertDialog(
            onDismissRequest = { showAddProfile = false },
            title = { Text("Tambah Profil") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { avatarPicker.launch(arrayOf("image/*")) }, modifier = Modifier.fillMaxWidth()) {
                        if (newProfileAvatar.startsWith("content://") || newProfileAvatar.startsWith("file://")) {
                            AsyncImage(model = newProfileAvatar, contentDescription = "Foto profil baru", modifier = Modifier.size(36.dp).clip(CircleShape))
                        } else Text(newProfileAvatar, style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.width(8.dp))
                        Text("Pilih ikon dari galeri")
                    }
                    OutlinedTextField(
                        value = newProfileName,
                        onValueChange = { newProfileName = it },
                        label = { Text("Nama profil") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = newProfilePinEnabled, onCheckedChange = {
                            newProfilePinEnabled = it
                            if (!it) newProfilePin = ""
                        })
                        Text("Kunci profil dengan PIN")
                    }
                    if (newProfilePinEnabled) {
                        OutlinedTextField(
                            value = newProfilePin,
                            onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) newProfilePin = it },
                            label = { Text("PIN 4 digit") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = newProfileName.isNotBlank() && (!newProfilePinEnabled || newProfilePin.length == 4),
                    onClick = {
                        viewModel.addProfile(newProfileName.trim(), newProfileAvatar, newProfilePin, newProfilePinEnabled, switchToNewProfile = false)
                        newProfileName = ""
                        newProfileAvatar = "👤"
                        newProfilePin = ""
                        newProfilePinEnabled = false
                        showAddProfile = false
                    }
                ) { Text("Simpan Profil") }
            },
            dismissButton = { TextButton(onClick = { showAddProfile = false }) { Text("Batal") } }
        )
    }
}
