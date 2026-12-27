package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import com.example.background.ChapterUpdateWorker
import com.example.ui.theme.AppTheme
import com.example.ui.theme.DesignTokens
import com.example.ui.theme.MinTouchTarget
import com.example.ui.theme.ReaderThemePreset
import com.example.util.FastHttpScraper
import com.example.util.TtsSpeechCleaner
import com.example.viewmodel.MainViewModel
import com.example.viewmodel.SettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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
                    fontSize = 14.sp,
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
    val selectedReaderPreset = ReaderThemePreset.fromPreference(settingsManager.readerTheme)
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ReaderThemePreset.entries.forEach { preset ->
            FilterChip(
                selected = selectedReaderPreset == preset,
                onClick = { settingsManager.updateReaderTheme(preset.key) },
                label = { Text(preset.label, maxLines = 1, softWrap = false) }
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
        "Uses your phone's built-in Android TTS voices with no extra downloads. Speed, pitch, voice, and pronunciation rules are saved per novel.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 14.sp,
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
        title = "Smart Speech Cleaner",
        subtitle = "Spoken-only: skips ===/*** dividers & URLs, reads Lv./Ch./Vol./10,000+ naturally",
        checked = speechCleanerEnabled,
        onCheckedChange = { checked ->
            speechCleanerEnabled = checked
            TtsSpeechCleaner.setEnabled(context, checked)
            viewModel.tts.refreshCurrentPlayback()
        }
    )
    SettingsToggleRow(
        title = "Skip System Stat Boxes in Audio",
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
    var hasKey by remember { mutableStateOf(gemini.apiKey.isNotBlank()) }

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
                fontSize = 14.sp,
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
            shape = DesignTokens.ShapeMd,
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
                    onValueChange = { keyText = it; keyStatus = null },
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
                                keyStatus = gemini.testKey(keyText)?.let { "✗ $it" } ?: "✓ Key works"
                                testing = false
                            }
                        }
                    ) { Text(if (testing) "Testing…" else "Test key", softWrap = false) }
                }
                Text("Recaps send chapter titles and excerpts to Google Gemini. Only request them for text you want to share.")
                Row {
                    TextButton(enabled = keyText.isNotBlank() && !testing, onClick = {
                        keyStatus = runCatching {
                            gemini.apiKey = keyText
                            hasKey = true
                            "Saved"
                        }.getOrDefault("Could not save key on this device")
                    }) { Text("Save key") }
                    TextButton(enabled = !testing, onClick = {
                        gemini.apiKey = ""
                        keyText = ""
                        hasKey = false
                        keyStatus = "Key removed"
                    }) { Text("Remove key") }
                }
                keyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, fontSize = 14.sp) }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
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
            fontSize = 14.sp,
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
        title = "Clean Ads & Site Clutter",
        checked = settingsManager.aggressiveCleanDefault,
        onCheckedChange = { settingsManager.updateAggressiveCleanDefault(it) }
    )

    Spacer(modifier = Modifier.height(8.dp))
    Text("Chapter Numbering", style = MaterialTheme.typography.labelMedium)
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = settingsManager.chapterNumberingMode == "site",
            onClick = { settingsManager.updateChapterNumberingMode("site") },
            label = { Text("Site Numbering", softWrap = false) }
        )
        FilterChip(
            selected = settingsManager.chapterNumberingMode == "sequential",
            onClick = { settingsManager.updateChapterNumberingMode("sequential") },
            label = { Text("Sequential (1, 2, 3...)", softWrap = false) }
        )
    }
    Text(
        text = if (settingsManager.chapterNumberingMode == "sequential")
            "New chapters are numbered sequentially (1, 2, 3...)."
        else "Keep the chapter numbering provided by the novel site.",
        style = MaterialTheme.typography.bodySmall,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Spacer(modifier = Modifier.height(12.dp))
    Text("Chapter List Grouping", style = MaterialTheme.typography.labelMedium)
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(selected = settingsManager.defaultTocSubdivisionMode == "as_is", onClick = { settingsManager.updateDefaultTocSubdivisionMode("as_is") }, label = { Text("Full List", softWrap = false) })
        FilterChip(selected = settingsManager.defaultTocSubdivisionMode == "chapters", onClick = { settingsManager.updateDefaultTocSubdivisionMode("chapters") }, label = { Text("Groups of 50", softWrap = false) })
        FilterChip(selected = settingsManager.defaultTocSubdivisionMode == "volumes", onClick = { settingsManager.updateDefaultTocSubdivisionMode("volumes") }, label = { Text("Volumes", softWrap = false) })
    }
    Text(
        text = when (settingsManager.defaultTocSubdivisionMode) {
            "chapters" -> "Group chapters into collapsible sections (1–50, 51–100, etc.)."
            "volumes" -> "Group chapters by story volumes (Volume 1, Volume 2, etc.)."
            else -> "Show one continuous chapter list."
        },
        style = MaterialTheme.typography.bodySmall,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Spacer(modifier = Modifier.height(8.dp))
    OutlinedButton(onClick = onNavigateToPlugins, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Default.Extension, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text("Manage Sites & Add-ons", softWrap = false)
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
                fontSize = 14.sp,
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
        SettingsToggleRow("Automated Text Replacement Rules", "Clean recurring typos, names, or translation artifacts across chapters", settingsManager.enableAutoApplyTextRules) {
            settingsManager.updateEnableAutoApplyTextRules(it)
        }
        SettingsToggleRow("Bionic Reading Fixation", "Bold the start of each word to guide your eyes", settingsManager.enableBionicReading) {
            settingsManager.updateEnableBionicReading(it)
        }
        SettingsToggleRow("RSVP Speed Reading Mode", "Show words one at a time at your chosen pace", settingsManager.enableRsvpSpeedReading) {
            settingsManager.updateEnableRsvpSpeedReading(it)
        }
        SettingsToggleRow("Background Chapter Updates", "Periodically check library novels in the background for new chapters", settingsManager.enableBackgroundChapterUpdates) {
            settingsManager.updateEnableBackgroundChapterUpdates(it)
            ChapterUpdateWorker.schedulePeriodicUpdates(context)
        }

        if (settingsManager.enableBackgroundChapterUpdates) {
            Column(modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 8.dp)) {
                Text("Check Frequency", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(1, 3, 6, 12, 24).forEach { hours ->
                        FilterChip(
                            selected = settingsManager.chapterUpdateIntervalHours == hours,
                            onClick = {
                                settingsManager.updateChapterUpdateIntervalHours(hours)
                                ChapterUpdateWorker.schedulePeriodicUpdates(context)
                            },
                            label = { Text("${hours}h", softWrap = false) }
                        )
                    }
                }
                SettingsToggleRow("Only on Wi-Fi", checked = settingsManager.chapterUpdatesOnlyWifi) {
                    settingsManager.updateChapterUpdatesOnlyWifi(it)
                    ChapterUpdateWorker.schedulePeriodicUpdates(context)
                }
            }
        }

        SettingsToggleRow("Auto-Download New Chapters", "Automatically download new chapters found after your latest saved chapter", settingsManager.autoGrabNewChapters) {
            settingsManager.updateAutoGrabNewChapters(it)
        }
        SettingsToggleRow("Switch Novel Source", "Move a novel to another site while keeping bookmarks, notes, and reading place", settingsManager.enableSourceMigration) {
            settingsManager.updateEnableSourceMigration(it)
        }
        SettingsToggleRow("Custom 9-Zone Reader Tap Zones", "Map any screen zone to page turns, bookmarks, speed reader, or controls", settingsManager.enableTapZonesCustomization) {
            settingsManager.updateEnableTapZonesCustomization(it)
        }
        SettingsToggleRow("Volume Keys Page Turn", "Use Volume Up/Down buttons to turn pages in the reader", settingsManager.enableVolumeKeysNavigation) {
            settingsManager.updateEnableVolumeKeysNavigation(it)
        }
        SettingsToggleRow("Reading Focus Guide", "Highlight a horizontal focus band to reduce eye strain", settingsManager.enableReadingGuide) {
            settingsManager.updateEnableReadingGuide(it)
        }
        SettingsToggleRow("Extra Dim", "Dim the reader below your screen's minimum brightness at night", settingsManager.readerExtraDimEnabled) {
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

        SettingsToggleRow("Chapter Watermark Cleaner", "Strip promotional headers/footers, Patreon/Discord links, and site spam", settingsManager.watermarkRemovalEnabled) {
            settingsManager.updateWatermarkRemovalEnabled(it)
        }

        if (settingsManager.watermarkRemovalEnabled) {
            Row(modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = onShowWatermarkDialog, modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget)) {
                    Icon(Icons.Default.FilterAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (settingsManager.customWatermarkPhrases.isNotBlank()) "Custom Watermarks (Configured)" else "Add Custom Watermark Phrases",
                        fontSize = 14.sp
                    )
                }
            }
        }
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
}
