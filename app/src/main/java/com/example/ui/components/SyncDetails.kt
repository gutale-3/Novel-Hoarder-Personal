package com.example.ui.components

import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.sync.CloudStore
import com.example.data.sync.CloudSync
import com.example.data.sync.SyncDevice
import com.example.data.sync.SyncDevices

/** Which devices match, how full the cloud is, the Wi-Fi choice and what recent syncs did. */
@Composable
internal fun SyncDetails(sync: CloudSync, refresh: Int) {
    val devices = remember(refresh) { sync.devices() }
    var usage by remember { mutableStateOf<CloudStore.Usage?>(null) }
    var wifiOnly by remember { mutableStateOf(sync.textOnWifiOnly) }
    var showHistory by remember { mutableStateOf(false) }
    LaunchedEffect(refresh) { usage = sync.storageUsed() ?: usage }

    if (devices.isNotEmpty()) DeviceList(devices)
    usage?.let { StorageMeter(it) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Copy chapter text on Wi-Fi only", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Your novel list and reading place still sync on mobile data",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it; sync.setTextOnWifiOnly(it) })
    }
    TextButton(onClick = { showHistory = true }, contentPadding = PaddingValues(0.dp)) { Text("What synced recently") }
    if (showHistory) HistoryDialog(sync) { showHistory = false }
}

@Composable
internal fun DeviceList(devices: List<SyncDevice>) {
    val others = devices.filterNot { it.isThis }
    val same = others.isNotEmpty() && others.all { it.library == devices.first().library }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                if (same) Icons.Default.CheckCircle else Icons.Default.Info,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (same) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(SyncDevices.summary(devices), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        devices.forEach { d ->
            Row {
                Text(
                    if (d.isThis) "${d.name} (this device)" else d.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    (if (d.novels == 1) "1 novel" else "${d.novels} novels") + if (d.isThis) "" else " · ${DateUtils.getRelativeTimeSpanString(d.at)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun StorageMeter(usage: CloudStore.Usage) {
    fun mb(bytes: Long) = (bytes + 1024 * 1024 - 1) / (1024 * 1024)
    val part = if (usage.limit > 0) (usage.bytes.toFloat() / usage.limit).coerceIn(0f, 1f) else 0f
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Cloud space: ${mb(usage.bytes)} of ${mb(usage.limit)} MB used", style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(
            progress = { part },
            modifier = Modifier.fillMaxWidth(),
            color = if (part > 0.9f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun HistoryDialog(sync: CloudSync, onClose: () -> Unit) {
    val entries = remember { sync.history() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("What synced recently") },
        text = {
            if (entries.isEmpty()) Text("Nothing yet. Syncs that find nothing new aren't listed.")
            else androidx.compose.foundation.lazy.LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(entries.size) { i ->
                    val e = entries[i]
                    Column {
                        Text(
                            DateUtils.getRelativeTimeSpanString(e.at).toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            e.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (e.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } }
    )
}
