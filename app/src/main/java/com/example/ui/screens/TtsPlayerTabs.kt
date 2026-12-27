package com.example.ui.screens

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.util.AudioQueueManager
import com.example.util.PronunciationRules
import com.example.util.TtsListeningHistory
import com.example.viewmodel.MainViewModel
import java.io.File

@Composable
internal fun AndroidVoicesTab(
    viewModel: MainViewModel,
    onPicked: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var searchQuery by remember { mutableStateOf("") }
    val voices = remember(viewModel.ttsVoices, searchQuery) {
        if (searchQuery.isBlank()) viewModel.ttsVoices
        else viewModel.ttsVoices.filter {
            it.name.contains(searchQuery, ignoreCase = true) ||
                it.locale.displayName.contains(searchQuery, ignoreCase = true)
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Filter Android voices...") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) { Icon(Icons.Default.Close, "Clear") }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedButton(
            onClick = {
                runCatching {
                    context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        ) {
            Icon(Icons.Default.SettingsVoice, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Open Android TTS Engine Settings")
        }

        if (voices.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    text = "No matching Android voices found.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 4.dp)
            ) {
                items(voices, key = { it.id }) { voice ->
                    val isSelected = voice.id == viewModel.selectedVoiceId
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                viewModel.tts.setTtsVoice(voice)
                                onPicked()
                            },
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                            }
                        ),
                        border = BorderStroke(
                            width = if (isSelected) 2.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = if (isSelected) Icons.AutoMirrored.Filled.VolumeUp else Icons.Default.Hearing,
                                contentDescription = null,
                                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = voice.name.replace("System: ", ""),
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                )
                                Text(
                                    text = "Android System Voice",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            val isPlayingPreview = viewModel.previewingVoiceId == voice.id
                            IconButton(
                                onClick = {
                                    if (isPlayingPreview) viewModel.tts.stopVoicePreview()
                                    else viewModel.tts.playVoicePreview(voice)
                                },
                                modifier = Modifier.size(44.dp)
                            ) {
                                Icon(
                                    imageVector = if (isPlayingPreview) Icons.Default.Stop else Icons.Default.PlayCircle,
                                    contentDescription = "Preview voice",
                                    tint = if (isPlayingPreview) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ListeningSwitch(title: String, details: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold))
            Text(details, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
internal fun SpeedAndSleepTab(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Speed Slider (0.5x to 3.0x)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Speed", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                Text(
                    "${String.format(java.util.Locale.US, "%.2f", viewModel.ttsSpeed).trimEnd('0').trimEnd('.')}x",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                )
            }
            Slider(
                value = viewModel.ttsSpeed,
                onValueChange = { speed -> viewModel.tts.updateTtsSettings(viewModel.ttsPitch, speed) },
                valueRange = 0.5f..3.0f
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEach { preset ->
                    FilterChip(
                        selected = kotlin.math.abs(viewModel.ttsSpeed - preset) < 0.05f,
                        onClick = { viewModel.tts.updateTtsSettings(viewModel.ttsPitch, preset) },
                        label = { Text("${preset}x", fontSize = 14.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        HorizontalDivider()

        // Pitch Slider (0.5x to 2.0x)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Pitch", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                Text(
                    "${String.format(java.util.Locale.US, "%.1f", viewModel.ttsPitch)}x",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                )
            }
            Slider(
                value = viewModel.ttsPitch,
                onValueChange = { pitch -> viewModel.tts.updateTtsSettings(pitch, viewModel.ttsSpeed) },
                valueRange = 0.5f..2.0f
            )
        }

        OutlinedButton(
            onClick = { viewModel.tts.updateTtsSettings(1.0f, 1.0f) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        ) {
            Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Reset Speed & Pitch to 1.0x", fontWeight = FontWeight.Bold)
        }

        HorizontalDivider()

        // Sleep Timer
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Sleep Timer", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                if (viewModel.sleepTimerMinutes > 0) {
                    Text(
                        "${viewModel.sleepTimerMinutes} min · restarts each play",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0 to "Off", 15 to "15m", 30 to "30m", 45 to "45m", 60 to "60m", -1 to "End Ch.").forEach { (mins, label) ->
                    FilterChip(
                        selected = viewModel.sleepTimerMinutes == mins,
                        onClick = { viewModel.tts.startSleepTimer(mins) },
                        label = { Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Smooth 60s Audio Fade-Out", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold))
                    Text(
                        "Gently lowers volume over the final 60 seconds before pausing",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = viewModel.sleepTimerFadeOutEnabled,
                    onCheckedChange = { viewModel.sleepTimerFadeOutEnabled = it }
                )
            }
        }

        val extra = viewModel.tts.volumeKeyExtraMinutes
        ListeningSwitch(
            "Volume Button Adds $extra Minutes",
            "Press volume up or down in the last minute of the sleep timer, while the voice fades. Works once each time the timer runs down",
            viewModel.tts.volumeKeyExtendsTimer
        ) { viewModel.tts.updateVolumeKeyExtendsTimer(it) }
        if (viewModel.tts.volumeKeyExtendsTimer) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = { viewModel.tts.updateVolumeKeyExtraMinutes(extra - 5) }, enabled = extra > 5) { Text("− 5") }
                Text("$extra minutes", fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = { viewModel.tts.updateVolumeKeyExtraMinutes(extra + 5) }, enabled = extra < 60) { Text("+ 5") }
            }
        }

        ListeningSwitch(
            "Skip Buttons Move by Paragraph",
            "On earbuds, the lock screen and the notification. Off: they move by chapter",
            viewModel.tts.skipByParagraph
        ) { viewModel.tts.updateSkipByParagraph(it) }

        HorizontalDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-Follow Spoken Text", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold))
                Text(
                    "Scroll reader automatically as paragraphs are spoken",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = viewModel.ttsAutoScrollEnabled,
                onCheckedChange = { viewModel.tts.toggleTtsAutoScroll() }
            )
        }

        HorizontalDivider()

        val speechCtx = LocalContext.current
        var speechCleanerOn by remember { mutableStateOf(com.example.util.TtsSpeechCleaner.isEnabled(speechCtx)) }
        var skipStatBoxesOn by remember { mutableStateOf(com.example.util.TtsSpeechCleaner.isSkipStatBoxes(speechCtx)) }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "MTL & LitRPG Audio Cleanup (Spoken Only)",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Smart MTL Speech Cleaner", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold))
                    Text(
                        "Skips ===/*** dividers & raw URLs, expands Lv./Ch./Vol./10,000+ without changing displayed text",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = speechCleanerOn,
                    onCheckedChange = { checked ->
                        speechCleanerOn = checked
                        com.example.util.TtsSpeechCleaner.setEnabled(speechCtx, checked)
                        viewModel.tts.refreshCurrentPlayback()
                    }
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Skip LitRPG / System Stat Boxes", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold))
                    Text(
                        "Skips [Status Window] & HP/MP/STR stat tables in audio while keeping them visible on screen",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = skipStatBoxesOn,
                    onCheckedChange = { checked ->
                        skipStatBoxesOn = checked
                        com.example.util.TtsSpeechCleaner.setSkipStatBoxes(speechCtx, checked)
                        viewModel.tts.refreshCurrentPlayback()
                    }
                )
            }
        }
    }
}

@Composable
internal fun PronunciationTab(
    bookId: String,
    bookTitle: String,
    onChanged: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var scopeGlobal by remember { mutableStateOf(false) }
    val targetBookId = if (scopeGlobal) null else bookId
    var rules by remember(targetBookId) { mutableStateOf(PronunciationRules.load(context, targetBookId)) }
    var written by remember { mutableStateOf("") }
    var spoken by remember { mutableStateOf("") }
    var wholeWord by remember { mutableStateOf(true) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Spoken-only overrides: fixes how Android TTS pronounces names or MTL terms without changing the text on screen.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !scopeGlobal,
                onClick = { scopeGlobal = false },
                label = { Text("This Novel", maxLines = 1) }
            )
            FilterChip(
                selected = scopeGlobal,
                onClick = { scopeGlobal = true },
                label = { Text("All Novels (Global)", maxLines = 1) }
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = written,
                onValueChange = { written = it },
                label = { Text("Written") },
                placeholder = { Text("e.g. Qi") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = spoken,
                onValueChange = { spoken = it },
                label = { Text("Say as") },
                placeholder = { Text("e.g. Chee") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            FilledIconButton(
                onClick = {
                    if (written.isNotBlank()) {
                        rules = PronunciationRules.addOrUpdate(
                            context,
                            targetBookId,
                            PronunciationRules.Rule(written.trim(), spoken.trim(), wholeWord)
                        )
                        written = ""
                        spoken = ""
                        onChanged()
                    }
                },
                enabled = written.isNotBlank(),
                modifier = Modifier.size(48.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add rule")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = wholeWord, onCheckedChange = { wholeWord = it })
            Text("Match whole word only", style = MaterialTheme.typography.bodySmall)
        }

        if (rules.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    if (scopeGlobal) "No global pronunciation rules yet." else "No pronunciation rules for \"${bookTitle.take(30)}\" yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(rules, key = { it.written.lowercase() }) { rule ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(rule.written, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                rule.spoken.ifBlank { "(skip)" },
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = {
                                    rules = PronunciationRules.remove(context, targetBookId, rule.written)
                                    onChanged()
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Delete, "Remove", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AudioQueueTab(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val queueIds by AudioQueueManager.queue.collectAsState()
    val allBooks by viewModel.novels.allBooks.collectAsState(initial = emptyList())
    val booksById = remember(allBooks) { allBooks.associateBy { it.id } }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "When this novel ends, read-aloud continues into the next queued book.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (queueIds.isNotEmpty()) {
                TextButton(onClick = { AudioQueueManager.clear(context) }) { Text("Clear") }
            }
        }

        if (queueIds.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    "Your Up Next queue is empty.\nOpen any novel's menu in Library → “Add to Listen Queue”.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(queueIds, key = { _, id -> id }) { idx, bookId ->
                    val book = booksById[bookId]
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${idx + 1}.",
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(end = 8.dp)
                            )
                            Text(
                                book?.title ?: "Queued novel",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (idx > 0) {
                                IconButton(
                                    onClick = { AudioQueueManager.move(context, idx, idx - 1) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(Icons.Default.KeyboardArrowUp, "Move up", modifier = Modifier.size(18.dp))
                                }
                            }
                            if (idx < queueIds.lastIndex) {
                                IconButton(
                                    onClick = { AudioQueueManager.move(context, idx, idx + 1) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(Icons.Default.KeyboardArrowDown, "Move down", modifier = Modifier.size(18.dp))
                                }
                            }
                            IconButton(
                                onClick = { AudioQueueManager.remove(context, bookId) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Close, "Remove", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListeningHistorySheet(
    viewModel: MainViewModel,
    onJump: (TtsListeningHistory.Spot) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val spots by TtsListeningHistory.spots.collectAsState()
    LaunchedEffect(Unit) { TtsListeningHistory.load(context) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Jump Back (Recent Listening Spots)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Tap any spot to jump right back where you were.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (spots.isNotEmpty()) {
                    TextButton(onClick = { TtsListeningHistory.clear(context) }) { Text("Clear") }
                }
            }

            if (spots.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "No recent listening spots recorded yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(spots, key = { "${it.bookId}_${it.chapterId}_${it.paragraphIndex}_${it.timestamp}" }) { spot ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onJump(spot) },
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Default.History, null, tint = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        spot.bookTitle.ifBlank { "Novel" },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        spot.chapterTitle.ifBlank { "Chapter ${spot.chapterNumber}" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "¶ ${spot.paragraphIndex + 1}  ·  ${spot.reason}  ·  ${TtsListeningHistory.formatRelativeTime(spot.timestamp)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Icon(Icons.Default.PlayArrow, "Jump here", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
}
