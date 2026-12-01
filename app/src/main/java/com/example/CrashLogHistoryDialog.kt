package com.example

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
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
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(entries, key = { it.id }) { entry ->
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
    val reportLines = remember(entry.id, entry.report) {
        entry.report.lineSequence().toList()
    }

    AlertDialog(
        onDismissRequest = onBack,
        title = { Text(title) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
            ) {
                itemsIndexed(reportLines, key = { index, _ -> index }) { _, line ->
                    Text(
                        text = line.ifEmpty { " " },
                        modifier = Modifier.fillMaxWidth(),
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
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
