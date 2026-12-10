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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TtsPlayerBar(
    viewModel: MainViewModel,
    onNavigateToReader: (String, String, Int) -> Unit = { _, _, _ -> },
    showResume: Boolean = true,
    modifier: Modifier = Modifier
) {
    val playingBook = viewModel.ttsPlayingBook
    val playingChapter = viewModel.ttsPlayingChapter

    if (playingBook == null || playingChapter == null) {
        if (viewModel.hasResumableSession && showResume) {
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .testTag("tts_resume_bar"),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.95f),
                shadowElevation = 4.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { viewModel.progress.resumeLastSession() }
                        .padding(start = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.PlayArrow, contentDescription = "Resume listening",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(8.dp).size(24.dp)
                    )
                    Text(
                        text = "Continue: ${viewModel.resumeBookName}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { viewModel.progress.clearTtsProgress(); viewModel.progress.loadResumableTtsSession() }) {
                        Icon(
                            Icons.Default.Close, contentDescription = "Dismiss",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.6f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
        return
    }

    var showSettingsDialog by remember { mutableStateOf(false) }
    var initialSettingsTab by remember { mutableStateOf(0) }
    var showHistorySheet by remember { mutableStateOf(false) }

    val activePara = viewModel.ttsActiveParagraphIndex ?: -1
    val totalParas = viewModel.ttsTotalParagraphs
    val fraction = if (totalParas <= 1 || activePara < 0) 0f else (activePara.toFloat() / (totalParas - 1)).coerceIn(0f, 1f)
    val sleepLabel: String? = run {
        val secs = viewModel.sleepTimerRemainingSeconds
        when {
            secs != null && secs > 0 && viewModel.ttsIsPlaying -> "%d:%02d".format(secs / 60, secs % 60)
            secs != null && secs > 0 -> "${secs / 60}m"
            viewModel.sleepTimerMinutes == -1 -> "End of ch."
            else -> null
        }
    }
    val openReader = { onNavigateToReader(playingBook.id, playingChapter.id, viewModel.ttsActiveParagraphIndex ?: 0) }
    val playPause = { if (viewModel.ttsIsPlaying) viewModel.tts.pauseTts() else viewModel.tts.resumeTts() }
    val queueIds by AudioQueueManager.queue.collectAsState()

    @Composable
    fun Cover(size: androidx.compose.ui.unit.Dp) {
        val coverBitmap = remember(playingBook.coverLocalPath) {
            playingBook.coverLocalPath?.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }
                ?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }
        }
        if (coverBitmap != null) {
            Image(
                bitmap = coverBitmap.asImageBitmap(), contentDescription = null,
                modifier = Modifier.size(size).clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                Modifier.size(size).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Default.Headphones, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(size / 2)) }
        }
    }

    // Mini player
    if (viewModel.isTtsPlayerBarMinimized) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .testTag("tts_player_bar_minimized"),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceColorAtElevation(6.dp).copy(alpha = 0.92f),
            shadowElevation = 6.dp
        ) {
            Column {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    trackColor = Color.Transparent
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.clickable(onClick = openReader)) { Cover(40.dp) }
                    Column(
                        Modifier.weight(1f).padding(horizontal = 10.dp).clickable { viewModel.isTtsPlayerBarMinimized = false }
                    ) {
                        Text(
                            playingChapter.title, style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            listOfNotNull(playingBook.title, sleepLabel?.let { "⏾ $it" }).joinToString("  ·  "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = playPause) {
                        Icon(
                            if (viewModel.ttsIsPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (viewModel.ttsIsPlaying) "Pause" else "Play",
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    IconButton(onClick = { viewModel.tts.playNextChapterTts() }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Next chapter")
                    }
                    IconButton(onClick = { viewModel.isTtsPlayerBarMinimized = false }) {
                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Show all controls")
                    }
                }
            }
        }
        return
    }

    // Full controls
    val ctx = LocalContext.current
    var large by remember { mutableStateOf(ctx.getSharedPreferences("novel_hoarder_prefs", 0).getBoolean("player_large", false)) }
    val btn = if (large) 60.dp else 48.dp
    val ico = if (large) 36.dp else 24.dp
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .testTag("tts_player_bar"),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceColorAtElevation(6.dp).copy(alpha = 0.97f),
        shadowElevation = 8.dp
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.clickable(onClick = openReader)) { Cover(44.dp) }
                Column(Modifier.weight(1f).padding(horizontal = 10.dp).clickable(onClick = openReader)) {
                    Text(
                        playingChapter.title, style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        playingBook.title, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { viewModel.isTtsPlayerBarMinimized = true }) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Make smaller")
                }
                IconButton(onClick = { viewModel.tts.stopTts() }) {
                    Icon(Icons.Default.Close, contentDescription = "Stop", tint = MaterialTheme.colorScheme.error)
                }
            }

            // Position slider
            val sliderValue = if (activePara < 0) 0f else activePara.toFloat()
            val maxSliderValue = if (totalParas <= 1) 1f else (totalParas - 1).toFloat()
            var draggingValue by remember { mutableStateOf<Float?>(null) }
            val currentSliderValue = draggingValue ?: sliderValue
            Slider(
                value = currentSliderValue.coerceIn(0f, maxSliderValue),
                onValueChange = { draggingValue = it },
                onValueChangeFinished = {
                    draggingValue?.let { viewModel.progress.seekToParagraph(it.toInt()) }
                    draggingValue = null
                },
                valueRange = 0f..maxSliderValue,
                modifier = Modifier.fillMaxWidth().height(28.dp).testTag("tts_slider")
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (activePara < 0) "Title" else "¶ ${currentSliderValue.toInt() + 1} / $totalParas",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Transport
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { viewModel.tts.playPreviousChapterTts() }, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.SkipPrevious, contentDescription = "Previous chapter", modifier = Modifier.size(ico))
                }
                IconButton(onClick = { viewModel.progress.skipParagraph(-1) }, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.NavigateBefore, contentDescription = "Back one paragraph", modifier = Modifier.size(ico + 6.dp))
                }
                FilledIconButton(
                    onClick = playPause,
                    modifier = Modifier.size(if (large) 84.dp else 60.dp)
                ) {
                    Icon(
                        if (viewModel.ttsIsPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (viewModel.ttsIsPlaying) "Pause" else "Play",
                        modifier = Modifier.size(if (large) 48.dp else 34.dp)
                    )
                }
                IconButton(onClick = { viewModel.progress.skipParagraph(1) }, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.NavigateNext, contentDescription = "Forward one paragraph", modifier = Modifier.size(ico + 6.dp))
                }
                IconButton(onClick = { viewModel.tts.playNextChapterTts() }, modifier = Modifier.size(btn)) {
                    Icon(Icons.Default.SkipNext, contentDescription = "Next chapter", modifier = Modifier.size(ico))
                }
            }

            // Quick chips
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                AssistChip(
                    onClick = {
                        viewModel.tts.initTts()
                        initialSettingsTab = 1
                        showSettingsDialog = true
                    },
                    label = {
                        val sp = viewModel.ttsSpeed
                        Text(if (sp % 1f == 0f) "${sp.toInt()}x" else "%.2f".format(sp).trimEnd('0') + "x")
                    },
                    leadingIcon = { Icon(Icons.Default.Speed, null, Modifier.size(16.dp)) }
                )
                Box {
                    var sleepMenu by remember { mutableStateOf(false) }
                    AssistChip(
                        onClick = { sleepMenu = true },
                        label = { Text(sleepLabel ?: "Sleep") },
                        leadingIcon = { Icon(Icons.Default.Bedtime, null, Modifier.size(16.dp)) }
                    )
                    DropdownMenu(expanded = sleepMenu, onDismissRequest = { sleepMenu = false }) {
                        listOf(0 to "Off", 15 to "15 minutes", 30 to "30 minutes", 45 to "45 minutes", 60 to "1 hour", 90 to "1½ hours", -1 to "End of this chapter")
                            .forEach { (m, label) ->
                                DropdownMenuItem(
                                    text = { Text(label, fontWeight = if (viewModel.sleepTimerMinutes == m) FontWeight.Bold else FontWeight.Normal) },
                                    onClick = { viewModel.tts.startSleepTimer(m); sleepMenu = false }
                                )
                            }
                    }
                }
                AssistChip(
                    onClick = { showHistorySheet = true },
                    label = { Text("Jump Back") },
                    leadingIcon = { Icon(Icons.Default.History, null, Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = {
                        initialSettingsTab = 2
                        showSettingsDialog = true
                    },
                    label = { Text("Pronounce") },
                    leadingIcon = { Icon(Icons.Default.RecordVoiceOver, null, Modifier.size(16.dp)) }
                )
                if (queueIds.isNotEmpty()) {
                    AssistChip(
                        onClick = {
                            initialSettingsTab = 3
                            showSettingsDialog = true
                        },
                        label = { Text("Up Next (${queueIds.size})") },
                        leadingIcon = { Icon(Icons.Default.QueueMusic, null, Modifier.size(16.dp)) }
                    )
                }
                FilterChip(
                    selected = viewModel.ttsAutoScrollEnabled,
                    onClick = { viewModel.tts.toggleTtsAutoScroll() },
                    label = { Text("Follow") },
                    leadingIcon = { Icon(Icons.Default.MenuBook, null, Modifier.size(16.dp)) }
                )
                IconButton(onClick = {
                    large = !large
                    ctx.getSharedPreferences("novel_hoarder_prefs", 0).edit().putBoolean("player_large", large).apply()
                }) {
                    Icon(Icons.Default.FormatSize, contentDescription = if (large) "Normal-size buttons" else "Big buttons")
                }
                IconButton(onClick = {
                    viewModel.tts.initTts()
                    initialSettingsTab = 0
                    showSettingsDialog = true
                }) {
                    Icon(Icons.Default.Tune, contentDescription = "Voice settings")
                }
            }
        }
    }

    // --- Jump Back Listening Breadcrumbs Sheet ---
    if (showHistorySheet) {
        ListeningHistorySheet(
            viewModel = viewModel,
            onJump = { spot ->
                showHistorySheet = false
                viewModel.tts.jumpToSpot(spot)
                onNavigateToReader(spot.bookId, spot.chapterId, spot.paragraphIndex)
            },
            onDismiss = { showHistorySheet = false }
        )
    }

    // --- Android Voice, Speed, Pronunciation & Up Next Bottom Sheet ---
    if (showSettingsDialog) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = { showSettingsDialog = false },
            sheetState = sheetState,
            dragHandle = { BottomSheetDefaults.DragHandle() },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            var selectedTab by remember(initialSettingsTab) { mutableStateOf(initialSettingsTab) }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "Read-Aloud Controls",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black)
                        )
                        Text(
                            text = "Native Android voices • remembered per novel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { showSettingsDialog = false }, modifier = Modifier.size(48.dp)) {
                        Icon(imageVector = Icons.Default.Close, contentDescription = "Close Voice Settings")
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                ScrollableTabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = Color.Transparent,
                    edgePadding = 0.dp
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("Voices", fontWeight = FontWeight.Bold, fontSize = 13.sp) },
                        icon = { Icon(Icons.Default.Hearing, null, Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("Speed & Sleep", fontWeight = FontWeight.Bold, fontSize = 13.sp) },
                        icon = { Icon(Icons.Default.Tune, null, Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = { Text("Pronunciation", fontWeight = FontWeight.Bold, fontSize = 13.sp) },
                        icon = { Icon(Icons.Default.RecordVoiceOver, null, Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        text = { Text("Up Next (${queueIds.size})", fontWeight = FontWeight.Bold, fontSize = 13.sp) },
                        icon = { Icon(Icons.Default.QueueMusic, null, Modifier.size(18.dp)) }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                when (selectedTab) {
                    0 -> AndroidVoicesTab(
                        viewModel = viewModel,
                        onPicked = { showSettingsDialog = false },
                        modifier = Modifier.weight(1f)
                    )
                    1 -> SpeedAndSleepTab(
                        viewModel = viewModel,
                        modifier = Modifier.weight(1f)
                    )
                    2 -> PronunciationTab(
                        bookId = playingBook.id,
                        bookTitle = playingBook.title,
                        onChanged = { viewModel.tts.refreshCurrentPlayback() },
                        modifier = Modifier.weight(1f)
                    )
                    else -> AudioQueueTab(
                        viewModel = viewModel,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = { showSettingsDialog = false },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    Text("Done", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }
        }
    }
}

@Composable
private fun AndroidVoicesTab(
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
                                imageVector = if (isSelected) Icons.Default.VolumeUp else Icons.Default.Hearing,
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
private fun SpeedAndSleepTab(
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
                    "${String.format("%.2f", viewModel.ttsSpeed).trimEnd('0').trimEnd('.')}x",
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
                        label = { Text("${preset}x", fontSize = 11.sp) },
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
                    "${String.format("%.1f", viewModel.ttsPitch)}x",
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
                        label = { Text(label, fontWeight = FontWeight.SemiBold, fontSize = 11.sp) },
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
private fun PronunciationTab(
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
                            Icon(Icons.Default.ArrowForward, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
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
private fun AudioQueueTab(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val queueIds by AudioQueueManager.queue.collectAsState()
    val allBooks by viewModel.repository.allBooks.collectAsState(initial = emptyList())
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
