package com.example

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
fun CrashLogHistoryDialog(
    entries: List<CrashLogSummary>,
    onOpen: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Riwayat Crash dan ANR") },
        text = {
            if (entries.isEmpty()) {
                Text("Belum ada log gangguan yang tersimpan.")
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    entries.forEach { entry ->
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { onOpen(entry.id) }
                                .padding(vertical = 6.dp)
                        ) {
                            Text(entry.type, fontWeight = FontWeight.Bold)
                            Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(entry.timestamp)))
                            Text("Buka laporan", fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Kembali") } }
    )
}

@Composable
fun CrashLogDetailDialog(
    entry: CrashLogEntry,
    title: String,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onBack,
        title = { Text(title) },
        text = {
            Text(
                text = entry.report,
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(onClick = onCopy) { Text("Salin") }
                Button(onClick = onDelete) { Text("Hapus") }
                Button(onClick = onBack) { Text("Kembali") }
            }
        }
    )
}
