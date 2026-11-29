package com.example.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
fun TelegramPlaybackDiagnosticsDialog(
    entries: List<TelegramPlaybackLog>,
    onCopy: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    var selected by remember { mutableStateOf<TelegramPlaybackLog?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Hapus seluruh riwayat?") },
            text = { Text("Semua catatan diagnostik pemutaran Telegram akan dihapus. Tindakan ini tidak dapat dibatalkan.") },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; selected = null; onClear() }) { Text("Hapus semua") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Batal") } }
        )
    }

    val item = selected
    if (item != null) {
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(item.stage) },
            text = {
                Text(
                    text = item.report,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onCopy(item.report) }) { Text("Salin") }
                    TextButton(onClick = { onDelete(item.id); selected = null }) { Text("Hapus") }
                    TextButton(onClick = { selected = null }) { Text("Kembali") }
                }
            }
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Riwayat Diagnostik Telegram") },
            text = {
                if (entries.isEmpty()) {
                    Text("Belum ada riwayat. Catatan akan dibuat otomatis saat proses pemutaran Telegram berlangsung.")
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        entries.forEach { entry ->
                            Column(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { selected = entry }
                                    .padding(vertical = 5.dp)
                            ) {
                                Text(entry.stage, fontWeight = FontWeight.Bold)
                                Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(entry.timestamp)))
                                Text(entry.detail, maxLines = 2)
                                Text("Buka detail", fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (entries.isNotEmpty()) {
                        TextButton(onClick = { onCopy(entries.joinToString("\\n\\n----------------------------------------\\n\\n") { it.report }) }) { Text("Salin semua") }
                        TextButton(onClick = { confirmClear = true }) { Text("Hapus semua") }
                    }
                    TextButton(onClick = onDismiss) { Text("Kembali") }
                }
            }
        )
    }
}
