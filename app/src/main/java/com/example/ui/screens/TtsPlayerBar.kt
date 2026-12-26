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
                    Icon(Icons.AutoMirrored.Filled.NavigateBefore, contentDescription = "Back one paragraph", modifier = Modifier.size(ico + 6.dp))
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
                    Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = "Forward one paragraph", modifier = Modifier.size(ico + 6.dp))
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
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(16.dp)) }
                    )
                }
                FilterChip(
                    selected = viewModel.ttsAutoScrollEnabled,
                    onClick = { viewModel.tts.toggleTtsAutoScroll() },
                    label = { Text("Follow") },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.MenuBook, null, Modifier.size(16.dp)) }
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
                        text = { Text("Voices", fontWeight = FontWeight.Bold, fontSize = 14.sp) },
                        icon = { Icon(Icons.Default.Hearing, null, Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("Speed & Sleep", fontWeight = FontWeight.Bold, fontSize = 14.sp) },
                        icon = { Icon(Icons.Default.Tune, null, Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = { Text("Pronunciation", fontWeight = FontWeight.Bold, fontSize = 14.sp) },
                        icon = { Icon(Icons.Default.RecordVoiceOver, null, Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        text = { Text("Up Next (${queueIds.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp) },
                        icon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(18.dp)) }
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

