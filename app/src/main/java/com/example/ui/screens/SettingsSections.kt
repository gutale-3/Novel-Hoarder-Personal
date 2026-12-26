package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.ui.theme.AppTheme
import com.example.ui.theme.MinTouchTarget
import com.example.util.BackupRestoreManager
import com.example.util.CrashReports
import com.example.util.FastHttpScraper
import com.example.util.StorageBreakdown
import com.example.util.StorageMaintenanceManager
import com.example.util.TtsSpeechCleaner
import com.example.viewmodel.MainViewModel
import com.example.viewmodel.SettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
internal fun SettingsToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun SettingsReadingSection(
    settingsManager: SettingsManager,
    onImportFont: () -> Unit
) {
    SettingsSectionHeader("Reading")

    Text("App Theme", style = MaterialTheme.typography.labelMedium)
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AppTheme.entries.forEach { theme ->
            FilterChip(
                selected = settingsManager.currentTheme == theme,
                onClick = { settingsManager.updateTheme(theme) },
                label = { Text(theme.displayName, maxLines = 1, softWrap = false) }
            )
        }
    }

    Spacer(modifier = Modifier.height(8.dp))
    Text("Reader Theme", style = MaterialTheme.typography.labelMedium)
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        listOf(
            "follow_app" to "Follow App",
            "light" to "Light",
            "sepia" to "Sepia",
            "dark" to "Dark",
            "oled" to "OLED"
        ).forEach { (themeKey, themeLabel) ->
            FilterChip(
                selected = settingsManager.readerTheme == themeKey,
                onClick = { settingsManager.updateReaderTheme(themeKey) },
                label = { Text(themeLabel, maxLines = 1, softWrap = false) }
            )
        }
    }

    Text("Font Size: ${settingsManager.readerFontSize} sp", style = MaterialTheme.typography.labelMedium)
    Slider(
        value = settingsManager.readerFontSize.toFloat(),
        onValueChange = { settingsManager.updateFontSize(it.toInt()) },
        valueRange = 12f..32f,
        steps = 20
    )

    Text("Paragraph Spacing: ${settingsManager.readerParagraphSpacing} dp", style = MaterialTheme.typography.labelMedium)
    Slider(
        value = settingsManager.readerParagraphSpacing.toFloat(),
        onValueChange = { settingsManager.updateReaderParagraphSpacing(it.toInt()) },
        valueRange = 0f..24f,
        steps = 24
    )

    SettingsToggleRow(
        title = "First-Line Paragraph Indent",
        checked = settingsManager.readerFirstLineIndentEnabled,
        onCheckedChange = { settingsManager.updateReaderFirstLineIndentEnabled(it) }
    )
    SettingsToggleRow(
        title = "Keep Screen On While Reading",
        checked = settingsManager.readerKeepScreenOnEnabled,
        onCheckedChange = { settingsManager.updateKeepScreenOnEnabled(it) }
    )
    SettingsToggleRow(
        title = "Page Tap Zones (Left/Right scroll)",
        checked = settingsManager.readerTapZonesEnabled,
        onCheckedChange = { settingsManager.updateTapZonesEnabled(it) }
    )

    OutlinedButton(onClick = onImportFont, modifier = Modifier.padding(vertical = 4.dp)) {
        Icon(Icons.Default.FontDownload, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            if (settingsManager.readerCustomFontName.isNotBlank()) "Custom Font: ${settingsManager.readerCustomFontName}"
            else "Import Custom Font (.ttf)",
            maxLines = 1,
            softWrap = false
        )
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
internal fun SettingsReadAloudSection(viewModel: MainViewModel) {
    val context = LocalContext.current
    SettingsSectionHeader("Read-Aloud (Android Voices)")
    Text(
        "Uses your phone's built-in Android TTS voices (zero heavy voice downloads). Speed, pitch, voice, and pronunciation rules are remembered per novel.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(8.dp))
    OutlinedButton(
        onClick = {
            runCatching {
                context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                Toast.makeText(context, "Open phone Settings → Accessibility → Text-to-speech", Toast.LENGTH_LONG).show()
            }
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Default.SettingsVoice, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text("Open Android TTS Engine & Voices")
    }

    Spacer(modifier = Modifier.height(10.dp))
    var speechCleanerEnabled by remember { mutableStateOf(TtsSpeechCleaner.isEnabled(context)) }
    var skipStatBoxesEnabled by remember { mutableStateOf(TtsSpeechCleaner.isSkipStatBoxes(context)) }

    SettingsToggleRow(
        title = "Smart MTL Speech Cleaner",
        subtitle = "Spoken-only: skips ===/*** dividers & URLs, reads Lv./Ch./Vol./10,000+ naturally",
        checked = speechCleanerEnabled,
        onCheckedChange = { checked ->
            speechCleanerEnabled = checked
            TtsSpeechCleaner.setEnabled(context, checked)
            viewModel.tts.refreshCurrentPlayback()
        }
    )
    SettingsToggleRow(
        title = "Skip LitRPG / System Stat Boxes in Audio",
        subtitle = "Skips [Status Window] & HP/MP/STR tables while listening (text stays visible)",
        checked = skipStatBoxesEnabled,
        onCheckedChange = { checked ->
            skipStatBoxesEnabled = checked
            TtsSpeechCleaner.setSkipStatBoxes(context, checked)
            viewModel.tts.refreshCurrentPlayback()
        }
    )

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
internal fun SettingsSummariesSection(
    viewModel: MainViewModel,
    showSummaryConfig: Boolean,
    onToggleShow: () -> Unit,
    coroutineScope: CoroutineScope
) {
    val context = LocalContext.current
    val gemini = remember { viewModel.aiRegistry.geminiProvider }
    val hasKey = gemini.apiKey.isNotBlank()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            SettingsSectionHeader("Summaries (Optional)")
            Text(
                if (hasKey) "Gemini key configured for Novel Summaries & Chapter Recaps."
                else "Off by default. Add a free Gemini key only if you want 'Story So Far' novel summaries & recaps.",
                style = MaterialTheme.typography.bodySmall,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(onClick = onToggleShow) {
            Text(if (showSummaryConfig) "Hide" else "Configure")
        }
    }

    if (showSummaryConfig) {
        Spacer(modifier = Modifier.height(8.dp))
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var keyText by remember { mutableStateOf(gemini.apiKey) }
                var model by remember { mutableStateOf(gemini.modelChoice) }
                var keyStatus by remember { mutableStateOf<String?>(null) }
                var testing by remember { mutableStateOf(false) }

                Text("Google Gemini Key", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = keyText,
                    onValueChange = { keyText = it; gemini.apiKey = it; keyStatus = null },
                    label = { Text("Gemini API key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                    }) { Text("Get free key", softWrap = false) }
                    Button(
                        enabled = keyText.isNotBlank() && !testing,
                        onClick = {
                            testing = true
                            coroutineScope.launch {
                                keyStatus = gemini.testKey()?.let { "✗ $it" } ?: "✓ Key works"
                                testing = false
                            }
                        }
                    ) { Text(if (testing) "Testing…" else "Test key", softWrap = false) }
                }
                keyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, fontSize = 13.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = model == "lite", onClick = { model = "lite"; gemini.modelChoice = "lite" }, label = { Text("Fast (Flash-Lite)") })
                    FilterChip(selected = model == "flash", onClick = { model = "flash"; gemini.modelChoice = "flash" }, label = { Text("Smarter (Flash)") })
                }
            }
        }
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
internal fun SettingsDownloadsSection(
    settingsManager: SettingsManager,
    onNavigateToPlugins: () -> Unit
) {
    val context = LocalContext.current
    SettingsSectionHeader("Downloads")

    var fastHttpEnabled by remember { mutableStateOf(FastHttpScraper.isEnabled(context)) }
    SettingsToggleRow(
        title = "Fast Direct Downloads",
        subtitle = "Download chapters directly before falling back to the built-in browser (faster and saves battery)",
        checked = fastHttpEnabled,
        onCheckedChange = {
            fastHttpEnabled = it
            FastHttpScraper.setEnabled(context, it)
        }
    )
    SettingsToggleRow(
        title = "Auto-Download Next Chapter",
        checked = settingsManager.autoDownloadNextEnabled,
        onCheckedChange = { settingsManager.updateAutoDownloadNextEnabled(it) }
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Text("Chapter wait: ${settingsManager.chapterTimeoutSeconds}s")
        Text(
            "If a chapter isn't loaded by then, you're asked to look at the page right away",
            style = MaterialTheme.typography.bodySmall,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = settingsManager.chapterTimeoutSeconds.toFloat(),
            onValueChange = { settingsManager.updateChapterTimeoutSeconds(it.toInt()) },
            valueRange = 5f..40f,
            steps = 34
        )
    }

    SettingsToggleRow(
        title = "Use Backup Sites",
        subtitle = "If a chapter fails, fetch it from another site that has the same novel",
        checked = settingsManager.sourceFallbackEnabled,
        onCheckedChange = { settingsManager.updateSourceFallbackEnabled(it) }
    )
    SettingsToggleRow(
        title = "Aggressive Ad & Furniture Cleanup",
        checked = settingsManager.aggressiveCleanDefault,
        onCheckedChange = { settingsManager.updateAggressiveCleanDefault(it) }
    )

    Spacer(modifier = Modifier.height(8.dp))
    Text("Chapter Numbering Default", style = MaterialTheme.typography.labelMedium)
    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = settingsManager.chapterNumberingMode == "site",
            onClick = { settingsManager.updateChapterNumberingMode("site") },
            label = { Text("Site / Source Numbering", softWrap = false) }
        )
        FilterChip(
            selected = settingsManager.chapterNumberingMode == "sequential",
            onClick = { settingsManager.updateChapterNumberingMode("sequential") },
            label = { Text("Sequential (1, 2, 3...)", softWrap = false) }
        )
    }
    Text(
        text = if (settingsManager.chapterNumberingMode == "sequential")
            "New chapters will be numbered sequentially (1, 2, 3...)."
        else "Retain the chapter numbering provided by the source novel site.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Spacer(modifier = Modifier.height(12.dp))
    Text("Table of Contents Subdivision Default", style = MaterialTheme.typography.labelMedium)
    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = settingsManager.defaultTocSubdivisionMode == "as_is", onClick = { settingsManager.updateDefaultTocSubdivisionMode("as_is") }, label = { Text("Leave As Is", softWrap = false) })
        FilterChip(selected = settingsManager.defaultTocSubdivisionMode == "chapters", onClick = { settingsManager.updateDefaultTocSubdivisionMode("chapters") }, label = { Text("Chapters (1–50...)", softWrap = false) })
        FilterChip(selected = settingsManager.defaultTocSubdivisionMode == "volumes", onClick = { settingsManager.updateDefaultTocSubdivisionMode("volumes") }, label = { Text("Volumes", softWrap = false) })
    }
    Text(
        text = when (settingsManager.defaultTocSubdivisionMode) {
            "chapters" -> "Default to dividing novels into chapter sets (1-50, 51-100, etc.) with drop-down accordions."
            "volumes" -> "Default to grouping novels by story volumes (Volume 1, Volume 2, etc.) with drop-down accordions."
            else -> "Default to a continuous full chapter list without volume divisions."
        },
        style = MaterialTheme.typography.bodySmall,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Spacer(modifier = Modifier.height(8.dp))
    OutlinedButton(onClick = onNavigateToPlugins, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Default.Extension, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text("Sites & Add-ons Management", softWrap = false)
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
internal fun SettingsAdvancedSection(
    settingsManager: SettingsManager,
    showAdvancedReading: Boolean,
    onToggleShow: () -> Unit,
    onShowWatermarkDialog: () -> Unit
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            SettingsSectionHeader("Advanced Reading & Automation")
            Text(
                "Stats, Bionic Reading, RSVP, background chapter checks, tap zones, watermarks, and extra dim.",
                style = MaterialTheme.typography.bodySmall,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(onClick = onToggleShow) { Text(if (showAdvancedReading) "Hide" else "Show") }
    }

    if (showAdvancedReading) {
        Spacer(modifier = Modifier.height(6.dp))
        SettingsToggleRow("Reading Statistics & Insights", "Track daily reading time, speed (WPM), streaks, and progress heatmaps", settingsManager.enableReadingStats) {
            settingsManager.updateEnableReadingStats(it)
        }
        SettingsToggleRow("Automated Text Replacement & Regex Rules", "Clean recurring typos, names, or translation artifacts across downloaded chapters", settingsManager.enableAutoApplyTextRules) {
            settingsManager.updateEnableAutoApplyTextRules(it)
        }
        SettingsToggleRow("Bionic Reading Fixation", "Bold the initial fixation characters of words to guide the eye", settingsManager.enableBionicReading) {
            settingsManager.updateEnableBionicReading(it)
        }
        SettingsToggleRow("RSVP Speed Reading Mode", "Rapid Serial Visual Presentation with optimal recognition point highlighting", settingsManager.enableRsvpSpeedReading) {
            settingsManager.updateEnableRsvpSpeedReading(it)
        }
        SettingsToggleRow("Background Chapter Updates Checker", "Periodically query library sources in background for newly released chapters", settingsManager.enableBackgroundChapterUpdates) {
            settingsManager.updateEnableBackgroundChapterUpdates(it)
            com.example.background.ChapterUpdateWorker.schedulePeriodicUpdates(context)
        }

        if (settingsManager.enableBackgroundChapterUpdates) {
            Column(modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 8.dp)) {
                Text("Check Frequency", style = MaterialTheme.typography.labelMedium)
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 3, 6, 12, 24).forEach { hours ->
                        FilterChip(
                            selected = settingsManager.chapterUpdateIntervalHours == hours,
                            onClick = {
                                settingsManager.updateChapterUpdateIntervalHours(hours)
                                com.example.background.ChapterUpdateWorker.schedulePeriodicUpdates(context)
                            },
                            label = { Text("${hours}h", softWrap = false) }
                        )
                    }
                }
                SettingsToggleRow("Only on Unmetered Wi-Fi", checked = settingsManager.chapterUpdatesOnlyWifi) {
                    settingsManager.updateChapterUpdatesOnlyWifi(it)
                    com.example.background.ChapterUpdateWorker.schedulePeriodicUpdates(context)
                }
            }
        }

        SettingsToggleRow("Automatic Chapter Grabbing", "Automatically download new chapters starting strictly after your last saved chapter", settingsManager.autoGrabNewChapters) {
            settingsManager.updateAutoGrabNewChapters(it)
        }
        SettingsToggleRow("Multi-Source Migration & Switcher", "Switch novel scraping source while preserving bookmarks, notes, and progress", settingsManager.enableSourceMigration) {
            settingsManager.updateEnableSourceMigration(it)
        }
        SettingsToggleRow("Custom 9-Zone Reader Tap Zones", "Map any screen grid sector to page turns, bookmarks, speed reader, or controls", settingsManager.enableTapZonesCustomization) {
            settingsManager.updateEnableTapZonesCustomization(it)
        }
        SettingsToggleRow("Volume Keys Page Turn", "Use hardware Volume Up/Down buttons to navigate pages in reader", settingsManager.enableVolumeKeysNavigation) {
            settingsManager.updateEnableVolumeKeysNavigation(it)
        }
        SettingsToggleRow("Reading Focus Guide Overlay", "Visual horizontal focus bar to guide tracking and reduce eye strain", settingsManager.enableReadingGuide) {
            settingsManager.updateEnableReadingGuide(it)
        }
        SettingsToggleRow("Extra Dim (Sub-Zero)", "Software black filter for night reading below screen minimum brightness", settingsManager.readerExtraDimEnabled) {
            settingsManager.updateReaderExtraDimEnabled(it)
        }

        if (settingsManager.readerExtraDimEnabled) {
            Column(modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 6.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Dim Level", style = MaterialTheme.typography.labelMedium)
                    Text("${settingsManager.readerExtraDimPercent}%", style = MaterialTheme.typography.labelMedium)
                }
                Slider(
                    value = settingsManager.readerExtraDimPercent.toFloat(),
                    onValueChange = { settingsManager.updateReaderExtraDimPercent(it.toInt()) },
                    valueRange = 5f..80f,
                    steps = 14
                )
            }
        }

        SettingsToggleRow("Chapter Noise & Watermark Cleaner", "Strip promotional headers/footers, Patreon/Discord links, and aggregator spam", settingsManager.watermarkRemovalEnabled) {
            settingsManager.updateWatermarkRemovalEnabled(it)
        }

        if (settingsManager.watermarkRemovalEnabled) {
            Row(modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = onShowWatermarkDialog, modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget)) {
                    Icon(Icons.Default.FilterAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (settingsManager.customWatermarkPhrases.isNotBlank()) "Custom Watermarks (Configured)" else "Add Custom Watermark Phrases",
                        fontSize = 13.sp
                    )
                }
            }
        }
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}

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
        "Create full offline zip archives of your entire library, downloaded chapters, bookmarks, glossaries, reading stats, and covers, or export light metadata.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp)
    )

    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onFullZipExport, enabled = !isBackingUp && !isRestoring, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            if (isBackingUp) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), color = MaterialTheme.colorScheme.onPrimary)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Archiving...")
            } else {
                Icon(Icons.Default.Archive, contentDescription = null)
                Spacer(modifier = Modifier.width(4.dp))
                Text("Full ZIP Archive", softWrap = false)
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
                Text("Restore ZIP", softWrap = false)
            }
        }
    }

    com.example.ui.components.AutoBackupCard()

    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onSaveSnapshot, enabled = !isBackingUp && !isRestoring, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("Save Snapshot", softWrap = false)
        }
        OutlinedButton(onClick = onOpenSnapshotsList, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("Snapshots List", softWrap = false)
        }
    }

    Spacer(modifier = Modifier.height(4.dp))
    Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onExportJson, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.Upload, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Export JSON", softWrap = false)
        }
        OutlinedButton(onClick = onImportJson, modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget)) {
            Icon(Icons.Default.Download, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Import JSON", softWrap = false)
        }
    }

    Spacer(modifier = Modifier.height(12.dp))
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Storage & Cache Management", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            if (storageBreakdown != null) {
                Text("Total App Storage: ${StorageMaintenanceManager.formatBytes(storageBreakdown.totalSizeBytes)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text("• Database: ${StorageMaintenanceManager.formatBytes(storageBreakdown.databaseSizeBytes)} (${storageBreakdown.totalBooksCount} books, ${storageBreakdown.totalChaptersCount} chapters)", style = MaterialTheme.typography.bodySmall, fontSize = 13.sp)
                Text("• Book Covers: ${StorageMaintenanceManager.formatBytes(storageBreakdown.coversSizeBytes)}", style = MaterialTheme.typography.bodySmall, fontSize = 13.sp)
                Text("• Compiled Exports & Temp Cache: ${StorageMaintenanceManager.formatBytes(storageBreakdown.tempExportsSizeBytes + storageBreakdown.otherCacheSizeBytes)}", style = MaterialTheme.typography.bodySmall, fontSize = 13.sp)
                if (storageBreakdown.localBackupsSizeBytes > 0) {
                    Text("• Local Backups: ${StorageMaintenanceManager.formatBytes(storageBreakdown.localBackupsSizeBytes)}", style = MaterialTheme.typography.bodySmall, fontSize = 13.sp)
                }
            } else {
                Text("Calculating storage...", style = MaterialTheme.typography.bodySmall, fontSize = 13.sp)
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            SettingsToggleRow(
                title = "Smart Space Saver",
                subtitle = "Automatically trims old read chapters of online novels daily (keeps last X read; imported EPUB/TXT books, bookmarks, and stats are never erased).",
                checked = settingsManager.autoPruneReadChaptersEnabled,
                onCheckedChange = { settingsManager.updateAutoPruneReadChaptersEnabled(it) }
            )

            if (settingsManager.autoPruneReadChaptersEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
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
                    Text("Pruning Chapters...")
                } else {
                    Icon(Icons.Default.DeleteForever, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Prune Read Content (Keep Last ${settingsManager.keepLastReadChaptersCount})", fontSize = 13.sp)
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
                        Text("Clean Cache", fontSize = 13.sp, softWrap = false)
                    }
                }
                OutlinedButton(onClick = onOptimizeDb, enabled = !isCleaningStorage, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Optimize DB", fontSize = 13.sp, softWrap = false)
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
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.primary
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text("Open Source Libraries:", style = MaterialTheme.typography.labelMedium)
    Text(
        "Jetpack Compose, Room, WorkManager, Kotlin Coroutines, Jsoup, Moshi, Coil, ML Kit Translate.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    SettingsSectionHeader("Diagnostics & Stability")
    if (crashLogContent != null) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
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
            Toast.makeText(context, "System diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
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
    onDismiss: () -> Unit
) {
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
                                            fontSize = 13.sp,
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
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
