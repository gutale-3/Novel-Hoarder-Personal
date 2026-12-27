package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.MinTouchTarget
import com.example.ui.theme.TextDefaults
import com.example.ui.theme.screenContentPadding
import com.example.util.BackupRestoreManager
import com.example.util.StorageBreakdown
import com.example.util.StorageMaintenanceManager
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onNavigateToPlugins: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val settingsManager = viewModel.settings

    var showClearDataDialog by remember { mutableStateOf(false) }
    var showCrashLogDialog by remember { mutableStateOf(false) }
    var crashLogContent by remember { mutableStateOf<String?>(null) }
    var storageBreakdown by remember { mutableStateOf<StorageBreakdown?>(null) }
    var isCleaningStorage by remember { mutableStateOf(false) }
    var isPruningStorage by remember { mutableStateOf(false) }
    var showWatermarkFilterDialog by remember { mutableStateOf(false) }
    var showLocalBackupsDialog by remember { mutableStateOf(false) }
    var localBackupsList by remember { mutableStateOf<List<File>>(emptyList()) }
    var showAdvancedReading by remember { mutableStateOf(false) }
    var showSummaryConfig by remember { mutableStateOf(false) }
    var isBackingUp by remember { mutableStateOf(false) }
    var isRestoring by remember { mutableStateOf(false) }

    fun refreshStorage() {
        coroutineScope.launch {
            storageBreakdown = viewModel.backups.storageBreakdown()
        }
    }

    LaunchedEffect(Unit) {
        refreshStorage()
        try {
            val crashFile = File(context.filesDir, "last_crash.txt")
            if (crashFile.exists()) crashLogContent = crashFile.readText()
        } catch (e: Exception) {
            Log.w("SettingsScreen", "Could not read last_crash.txt", e)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                try {
                    val json = viewModel.backups.exportMetadata()
                    context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                    Toast.makeText(context, "Exported library metadata", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                try {
                    val json = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    if (json != null) {
                        val count = viewModel.backups.importMetadata(json)
                        Toast.makeText(context, "Imported $count books", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val fullZipExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                isBackingUp = true
                val result = viewModel.backups.saveFullBackup(uri)
                isBackingUp = false
                result.fold(
                    onSuccess = { count -> Toast.makeText(context, "Full archive created ($count novels packaged)", Toast.LENGTH_LONG).show() },
                    onFailure = { err -> Toast.makeText(context, "Backup failed: ${err.message}", Toast.LENGTH_LONG).show() }
                )
            }
        }
    }

    val fullZipImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                isRestoring = true
                val result = viewModel.backups.restoreFullBackup(uri)
                isRestoring = false
                result.fold(
                    onSuccess = { count -> Toast.makeText(context, "Successfully restored $count novels & database archive!", Toast.LENGTH_LONG).show() },
                    onFailure = { err -> Toast.makeText(context, "Restore failed: ${err.message}", Toast.LENGTH_LONG).show() }
                )
            }
        }
    }

    val fontLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) settingsManager.importCustomFont(context, uri)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings", maxLines = 1, overflow = TextDefaults.OVERFLOW) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).testTag("settings_list"),
            contentPadding = screenContentPadding()
        ) {
            item {
                SettingsSectionHeader("Updates & Phone Sync")
                com.example.ui.components.AppUpdateCard(alwaysShow = true)
                Spacer(Modifier.height(12.dp))
                com.example.ui.components.PhoneSyncCard()
            }

            item {
                SettingsReadingSection(
                    settingsManager = settingsManager,
                    onImportFont = { fontLauncher.launch(arrayOf("font/*", "application/x-font-ttf", "*/*")) }
                )
            }

            item { SettingsReadAloudSection(viewModel = viewModel) }

            item {
                SettingsSummariesSection(
                    viewModel = viewModel,
                    showSummaryConfig = showSummaryConfig,
                    onToggleShow = { showSummaryConfig = !showSummaryConfig },
                    coroutineScope = coroutineScope
                )
            }

            item {
                SettingsSectionHeader("Notifications")
                var showNotifDialog by remember { mutableStateOf(false) }
                val allBooksForNotif by viewModel.novels.allBooks.collectAsState(initial = emptyList())
                if (showNotifDialog) {
                    com.example.ui.components.NotificationSettingsDialog(
                        allBooksForNotif.filter { !it.url.startsWith("local://") }
                    ) { showNotifDialog = false }
                }
                OutlinedButton(onClick = { showNotifDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("New chapters, download checks, site alerts…")
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
            }

            item {
                SettingsDownloadsSection(
                    settingsManager = settingsManager,
                    onNavigateToPlugins = onNavigateToPlugins
                )
            }

            item {
                SettingsSectionHeader("Library")
                Text("Default Sort", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "recently_read" to "Recent",
                        "title" to "Title",
                        "author" to "Author",
                        "progress" to "Progress"
                    ).forEach { (sortKey, sortLabel) ->
                        FilterChip(
                            selected = settingsManager.librarySort == sortKey,
                            onClick = { settingsManager.updateLibrarySort(sortKey) },
                            label = { Text(sortLabel, softWrap = false) }
                        )
                    }
                }
                Text(
                    "Total App Storage: ${storageBreakdown?.let { StorageMaintenanceManager.formatBytes(it.totalSizeBytes) } ?: "Calculating..."}",
                    style = MaterialTheme.typography.bodyMedium
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
            }

            item {
                SettingsAdvancedSection(
                    settingsManager = settingsManager,
                    showAdvancedReading = showAdvancedReading,
                    onToggleShow = { showAdvancedReading = !showAdvancedReading },
                    onShowWatermarkDialog = { showWatermarkFilterDialog = true }
                )
            }

            item {
                SettingsDataAndStorageSection(
                    viewModel = viewModel,
                    settingsManager = settingsManager,
                    storageBreakdown = storageBreakdown,
                    isBackingUp = isBackingUp,
                    isRestoring = isRestoring,
                    isCleaningStorage = isCleaningStorage,
                    isPruningStorage = isPruningStorage,
                    coroutineScope = coroutineScope,
                    onFullZipExport = { fullZipExportLauncher.launch("novel_hoarder_full_backup.zip") },
                    onFullZipImport = { fullZipImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    onExportJson = { exportLauncher.launch("novel_hoarder_metadata.json") },
                    onImportJson = { importLauncher.launch(arrayOf("application/json", "*/*")) },
                    onSaveSnapshot = {
                        coroutineScope.launch {
                            isBackingUp = true
                            val res = viewModel.backups.saveSnapshot()
                            isBackingUp = false
                            res.fold(
                                onSuccess = { file ->
                                    Toast.makeText(context, "Saved local snapshot: ${file.name}", Toast.LENGTH_SHORT).show()
                                    localBackupsList = BackupRestoreManager.listLocalBackups(context)
                                },
                                onFailure = { e -> Toast.makeText(context, "Snapshot failed: ${e.message}", Toast.LENGTH_LONG).show() }
                            )
                        }
                    },
                    onOpenSnapshotsList = {
                        localBackupsList = BackupRestoreManager.listLocalBackups(context)
                        showLocalBackupsDialog = true
                    },
                    onPruneReadChapters = {
                        coroutineScope.launch {
                            isPruningStorage = true
                            val count = viewModel.backups.pruneReadChapters()
                            StorageMaintenanceManager.vacuumDatabase(context)
                            refreshStorage()
                            isPruningStorage = false
                            val msg = if (count > 0) "Cleaned text from $count read chapters. Storage reclaimed!"
                            else "Read chapters are already within your keep-last-${settingsManager.keepLastReadChaptersCount} limit."
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                    onCleanCache = {
                        coroutineScope.launch {
                            isCleaningStorage = true
                            val freedExports = StorageMaintenanceManager.cleanTempExportFiles(context)
                            val deletedCovers = viewModel.backups.cleanOrphanedCovers()
                            StorageMaintenanceManager.vacuumDatabase(context)
                            refreshStorage()
                            isCleaningStorage = false
                            Toast.makeText(context, "Cleaned: ${StorageMaintenanceManager.formatBytes(freedExports)} cache freed, $deletedCovers orphaned covers removed", Toast.LENGTH_LONG).show()
                        }
                    },
                    onOptimizeDb = {
                        coroutineScope.launch {
                            isCleaningStorage = true
                            StorageMaintenanceManager.vacuumDatabase(context)
                            refreshStorage()
                            isCleaningStorage = false
                            Toast.makeText(context, "Database optimized and compacted", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onShowClearDataDialog = { showClearDataDialog = true }
                )
            }

            item {
                SettingsAboutAndDiagnosticsSection(
                    crashLogContent = crashLogContent,
                    onViewCrashLog = { showCrashLogDialog = true },
                    onCrashLogCleared = { crashLogContent = null }
                )
            }
        }
    }

    if (showCrashLogDialog && crashLogContent != null) {
        AlertDialog(
            onDismissRequest = { showCrashLogDialog = false },
            title = { Text("Crash Diagnostics Log") },
            text = {
                Box(modifier = Modifier.fillMaxWidth().height(260.dp).verticalScroll(rememberScrollState())) {
                    Text(text = crashLogContent ?: "", fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Crash Log", crashLogContent ?: ""))
                    Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }) { Text("Copy") }
            },
            dismissButton = { TextButton(onClick = { showCrashLogDialog = false }) { Text("Close") } }
        )
    }

    if (showClearDataDialog) {
        AlertDialog(
            onDismissRequest = { showClearDataDialog = false },
            title = { Text("Clear Site Data & Cookies?") },
            text = { Text("This will clear cached web pages, cookies, and web storage used by scrapers. Your downloaded novels and reading history will NOT be deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    CookieManager.getInstance().removeAllCookies(null)
                    WebStorage.getInstance().deleteAllData()
                    showClearDataDialog = false
                    Toast.makeText(context, "Site data & cookies cleared", Toast.LENGTH_SHORT).show()
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showClearDataDialog = false }) { Text("Cancel") } }
        )
    }

    if (showWatermarkFilterDialog) {
        var tempPhrases by remember { mutableStateOf(settingsManager.customWatermarkPhrases) }
        AlertDialog(
            onDismissRequest = { showWatermarkFilterDialog = false },
            title = { Text("Chapter Watermark Stripper") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter promotional phrases, aggregator watermarks, or site names to strip (separated by commas or newlines):", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp)
                    OutlinedTextField(
                        value = tempPhrases,
                        onValueChange = { tempPhrases = it },
                        placeholder = { Text("e.g. read at novelupdates.com, chapter updated by bot") },
                        modifier = Modifier.fillMaxWidth().height(130.dp),
                        maxLines = 5
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    settingsManager.updateCustomWatermarkPhrases(tempPhrases)
                    showWatermarkFilterDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showWatermarkFilterDialog = false }) { Text("Cancel") } }
        )
    }

    if (showLocalBackupsDialog) {
        LocalSnapshotsDialog(
            snapshots = localBackupsList,
            busy = isRestoring || isBackingUp,
            onRestore = { file ->
                coroutineScope.launch {
                    isRestoring = true
                    val res = viewModel.backups.restoreSnapshot(file)
                    isRestoring = false
                    res.fold(
                        onSuccess = { count ->
                            Toast.makeText(context, "Restored snapshot ($count novels)", Toast.LENGTH_LONG).show()
                            showLocalBackupsDialog = false
                        },
                        onFailure = { e -> Toast.makeText(context, "Restore failed: ${e.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            },
            onDelete = { file ->
                BackupRestoreManager.deleteLocalBackup(file)
                localBackupsList = BackupRestoreManager.listLocalBackups(context)
                Toast.makeText(context, "Snapshot deleted", Toast.LENGTH_SHORT).show()
            },
            undoableSince = remember(isRestoring) { viewModel.backups.undoableRestoreAt() },
            onUndoRestore = {
                coroutineScope.launch {
                    isRestoring = true
                    val res = viewModel.backups.undoLastRestore()
                    isRestoring = false
                    val message = res.fold({ "Restore undone. Novels it added are in Trash." }, { "Undo failed: ${it.message}" })
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            },
            onDismiss = { showLocalBackupsDialog = false }
        )
    }
}
