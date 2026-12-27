package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.ui.components.AutoBackupCard
import com.example.ui.theme.DesignTokens
import com.example.ui.theme.MinTouchTarget
import com.example.util.CrashReports
import com.example.util.StorageBreakdown
import com.example.util.StorageMaintenanceManager
import com.example.viewmodel.MainViewModel
import com.example.viewmodel.SettingsManager
import kotlinx.coroutines.CoroutineScope
import java.io.File

@Composable
internal fun SettingsDataAndStorageSection(
    viewModel: MainViewModel,
    settingsManager: SettingsManager,
    storageBreakdown: StorageBreakdown?,
    isBackingUp: Boolean,
    isRestoring: Boolean,
    isCleaningStorage: Boolean,
    isPruningStorage: Boolean,
    coroutineScope: CoroutineScope,
    onFullZipExport: () -> Unit,
    onFullZipImport: () -> Unit,
    onExportJson: () -> Unit,
    onImportJson: () -> Unit,
    onSaveSnapshot: () -> Unit,
    onOpenSnapshotsList: () -> Unit,
    onPruneReadChapters: () -> Unit,
    onCleanCache: () -> Unit,
    onOptimizeDb: () -> Unit,
    onShowClearDataDialog: () -> Unit
) {
    SettingsSectionHeader("Your Data & Backup")
    Text(
        "Create full offline backups of your library, chapters, bookmarks, glossaries, settings and covers. ZIP files are unencrypted. Undo history is excluded. Restored add-ons require review and activation.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp)
    )

    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onFullZipExport, enabled = !isBackingUp && !isRestoring, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            if (isBackingUp) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), color = MaterialTheme.colorScheme.onPrimary)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Backing up...")
            } else {
                Icon(Icons.Default.Archive, contentDescription = null)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Full Backup", softWrap = false)
            }
        }
        OutlinedButton(onClick = onFullZipImport, enabled = !isBackingUp && !isRestoring, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            if (isRestoring) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Restoring...")
            } else {
                Icon(Icons.Default.Unarchive, contentDescription = null)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Restore Backup", softWrap = false)
            }
        }
    }

    AutoBackupCard()

    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onSaveSnapshot, enabled = !isBackingUp && !isRestoring, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("Save Snapshot", softWrap = false)
        }
        OutlinedButton(onClick = onOpenSnapshotsList, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("Snapshots & Undo", textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }

    Spacer(modifier = Modifier.height(4.dp))
    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onExportJson, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.Upload, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Export List", softWrap = false)
        }
        OutlinedButton(onClick = onImportJson, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.Download, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Import List", softWrap = false)
        }
    }

    Spacer(modifier = Modifier.height(12.dp))
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = DesignTokens.ShapeMd,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Storage & Space Saver", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            if (storageBreakdown != null) {
                Text("Total App Storage: ${StorageMaintenanceManager.formatBytes(storageBreakdown.totalSizeBytes)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text("• Library Data: ${StorageMaintenanceManager.formatBytes(storageBreakdown.databaseSizeBytes)} (${storageBreakdown.totalBooksCount} novels, ${storageBreakdown.totalChaptersCount} chapters)", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp)
                Text("• Covers: ${StorageMaintenanceManager.formatBytes(storageBreakdown.coversSizeBytes)}", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp)
                Text("• Exports & Cache: ${StorageMaintenanceManager.formatBytes(storageBreakdown.tempExportsSizeBytes + storageBreakdown.otherCacheSizeBytes)}", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp)
                if (storageBreakdown.localBackupsSizeBytes > 0) {
                    Text("• Local Backups: ${StorageMaintenanceManager.formatBytes(storageBreakdown.localBackupsSizeBytes)}", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp)
                }
            } else {
                Text("Calculating storage...", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp)
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            SettingsToggleRow(
                title = "Smart Space Saver",
                subtitle = "Automatically clears old read chapters of online novels daily (imported books, manual chapters, bookmarks, and stats are never removed).",
                checked = settingsManager.autoPruneReadChaptersEnabled,
                onCheckedChange = { settingsManager.updateAutoPruneReadChaptersEnabled(it) }
            )

            if (settingsManager.autoPruneReadChaptersEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Keep last:", style = MaterialTheme.typography.labelMedium)
                    listOf(20, 50, 100).forEach { count ->
                        FilterChip(
                            selected = settingsManager.keepLastReadChaptersCount == count,
                            onClick = { settingsManager.updateKeepLastReadChaptersCount(count) },
                            label = { Text("$count chapters") }
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onPruneReadChapters,
                enabled = !isPruningStorage && !isCleaningStorage,
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTarget)
            ) {
                if (isPruningStorage) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Cleaning Read Chapters...")
                } else {
                    Icon(Icons.Default.DeleteForever, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Clean Old Read Chapters (Keep Last ${settingsManager.keepLastReadChaptersCount})", fontSize = 14.sp)
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onCleanCache, enabled = !isCleaningStorage, modifier = Modifier.weight(1f)) {
                    if (isCleaningStorage) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp))
                    } else {
                        Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Clean Cache", fontSize = 14.sp, softWrap = false)
                    }
                }
                OutlinedButton(onClick = onOptimizeDb, enabled = !isCleaningStorage, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Compact Storage", fontSize = 14.sp, softWrap = false)
                }
            }
        }
    }

    Spacer(modifier = Modifier.height(8.dp))
    OutlinedButton(
        onClick = onShowClearDataDialog,
        modifier = Modifier.padding(vertical = 4.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
    ) {
        Icon(Icons.Default.DeleteSweep, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text("Clear Site Data & Cookies", softWrap = false)
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
internal fun SettingsAboutAndDiagnosticsSection(
    crashLogContent: String?,
    onViewCrashLog: () -> Unit,
    onCrashLogCleared: () -> Unit
) {
    val context = LocalContext.current

    SettingsSectionHeader("About")
    Text("Inkvault v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.titleMedium)
    Text("Offline-first Web Novel Reader & Library", style = MaterialTheme.typography.bodyMedium)
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        "This app makes no network calls except the ones you ask for.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.primary
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text("Open Source Libraries:", style = MaterialTheme.typography.labelMedium)
    Text(
        "Jetpack Compose, Room, WorkManager, Kotlin Coroutines, Jsoup, Moshi, Coil, ML Kit Translate.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    SettingsSectionHeader("Diagnostics & Stability")
    if (crashLogContent != null) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            shape = DesignTokens.ShapeMd,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Previous Crash Log Saved", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { CrashReports.send(context, crashLogContent) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) { Text("Send") }
                    OutlinedButton(onClick = onViewCrashLog) { Text("View") }
                    OutlinedButton(onClick = {
                        try {
                            CrashReports.clear(context)
                            onCrashLogCleared()
                            Toast.makeText(context, "Crash log cleared", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            Log.w("SettingsScreen", "Failed to clear crash log", e)
                        }
                    }) { Text("Dismiss") }
                }
            }
        }
    } else {
        Text(
            "No crashes detected. App environment is running stably.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Spacer(modifier = Modifier.height(8.dp))
    OutlinedButton(
        onClick = {
            val report = buildString {
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
                appendLine("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            }
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Device Diagnostics", report))
            Toast.makeText(context, "Device diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
    ) {
        Icon(Icons.Default.Info, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text("Copy Device Diagnostics")
    }
}

@Composable
internal fun LocalSnapshotsDialog(
    snapshots: List<File>,
    busy: Boolean,
    onRestore: (File) -> Unit,
    onDelete: (File) -> Unit,
    undoableSince: Long?,
    onUndoRestore: () -> Unit,
    onDismiss: () -> Unit
) {
    var confirmUndo by remember { mutableStateOf(false) }
    if (confirmUndo) {
        AlertDialog(
            onDismissRequest = { confirmUndo = false },
            title = { Text("Undo the last restore?") },
            text = {
                Text(
                    "Your novels go back to how they were before it. Novels and chapters it added move to Trash, " +
                        "also on phones you sync with."
                )
            },
            confirmButton = { Button(onClick = { confirmUndo = false; onUndoRestore() }) { Text("Undo restore") } },
            dismissButton = { TextButton(onClick = { confirmUndo = false }) { Text("Cancel") } }
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Local Offline Snapshots") },
        text = {
            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 350.dp)) {
                if (snapshots.isEmpty()) {
                    Text(
                        "No local snapshots saved yet. Tap 'Save Snapshot' to create one.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val sdf = remember { java.text.SimpleDateFormat("MMM dd, yyyy HH:mm", java.util.Locale.getDefault()) }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(snapshots.size) { index ->
                            val file = snapshots[index]
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = DesignTokens.ShapeMd,
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(file.name, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
                                        Text(
                                            "${StorageMaintenanceManager.formatBytes(file.length())} • ${sdf.format(java.util.Date(file.lastModified()))}",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontSize = 14.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        IconButton(onClick = { onRestore(file) }, enabled = !busy) {
                                            Icon(Icons.Default.Unarchive, contentDescription = "Restore Snapshot", tint = MaterialTheme.colorScheme.primary)
                                        }
                                        IconButton(onClick = { onDelete(file) }) {
                                            Icon(Icons.Default.Delete, contentDescription = "Delete Snapshot", tint = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            if (undoableSince != null) {
                TextButton(onClick = { confirmUndo = true }, enabled = !busy) { Text("Undo last restore") }
            }
        }
    )
}
