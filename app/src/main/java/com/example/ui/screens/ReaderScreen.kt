package com.example.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.data.local.TextReplacementRuleEntity
import com.example.ui.components.*
import com.example.util.WatermarkCleaner
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.launch
import com.example.ui.components.BrightnessEdge

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    bookId: String,
    viewModel: MainViewModel,
    initialChapterId: String? = null,
    initialParaIndex: Int = -1,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Flows are remembered: a new Flow on each recomposition restarts every query (all chapter
    // text) while scrolling.
    val bookState by remember(bookId) { viewModel.novels.book(bookId) }.collectAsState(null)
    // Lists without chapter text (fast to load); the open chapter's text is loaded on its own below.
    val chapters by remember(bookId) { viewModel.novels.chapters(bookId) }.collectAsState(emptyList())
    val archivedChapters by remember(bookId) { viewModel.novels.hiddenChapters(bookId) }.collectAsState(emptyList())
    val bookmarks by remember(bookId) { viewModel.novels.bookmarks(bookId) }.collectAsState(emptyList())
    val glossaries by remember(bookId) { viewModel.novels.glossary(bookId) }.collectAsState(emptyList())
    val textReplacementRules by remember(bookId) { viewModel.textRules.getRulesForBookFlow(bookId) }.collectAsState(emptyList())

    DisposableEffect(Unit) {
        ReaderPaging.readerShown()
        onDispose { ReaderPaging.readerHidden() }
    }
    DisposableEffect(bookId) {
        viewModel.settings.useLookOf(bookId)
        onDispose { viewModel.settings.useLookOf(null) }
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val lazyListState = rememberLazyListState()
    val reader = remember(bookId) {
        ReaderState(bookId, viewModel, lazyListState, scope, firstChapterId = initialChapterId.orEmpty()).apply {
            if (listeningHere) currentChapterId = viewModel.ttsPlayingChapter!!.id
        }
    }
    val dialogs = remember { ReaderDialogState() }
    var showControls by remember { mutableStateOf(false) }

    BackHandler {
        // Don't erase active session if TTS is actively playing this book in the background
        if (!(viewModel.ttsPlayingBook?.id == bookId && viewModel.ttsIsPlaying)) {
            viewModel.progress.clearActiveReaderSession()
        }
        onBack()
    }

    val (readerBgColor, readerTextColor) = readerColors(viewModel.readerTheme)
    val selectedFontFamily = com.example.ui.theme.ReaderFonts.resolve(viewModel.readerFontFamily, viewModel.readerCustomFontPath)

    // Active Chapter object
    val outlineActive = remember(chapters, archivedChapters, reader.currentChapterId) {
        if (reader.currentChapterId.isEmpty()) {
            chapters.firstOrNull()
        } else {
            // A hidden chapter opened from the drawer or a bookmark still opens.
            chapters.find { it.id == reader.currentChapterId } ?: archivedChapters.find { it.id == reader.currentChapterId }
        }
    }
    val fullActive by remember(outlineActive?.id) {
        outlineActive?.let { viewModel.novels.chapter(it.id) } ?: kotlinx.coroutines.flow.flowOf(null)
    }.collectAsState(null)
    // The full chapter (with text); null for the moment it takes to load.
    val activeChapter = (fullActive?.takeIf { it.id == outlineActive?.id }
        ?: reader.scrolledInto?.takeIf { it.id == outlineActive?.id })?.takeIf { !it.isDeleted }

    // Continuous scrolling shows the next chapter below this one. While the voice reads this novel it
    // decides which chapter is shown, so then the chapters stay apart.
    val nextOutline = if (viewModel.settings.readerPagingMode == "continuous" && !viewModel.settings.readerPageTurnMode &&
        !(viewModel.ttsPlayingBook?.id == bookId && viewModel.ttsIsPlaying)
    ) {
        remember(chapters, outlineActive?.id) {
            chapters.indexOfFirst { it.id == outlineActive?.id }.takeIf { it >= 0 }?.let { chapters.getOrNull(it + 1) }
        }
    } else null
    val fullNext by remember(nextOutline?.id) {
        nextOutline?.let { viewModel.novels.chapter(it.id) } ?: kotlinx.coroutines.flow.flowOf(null)
    }.collectAsState(null)
    val followingChapter = fullNext?.takeIf { it.id == nextOutline?.id && it.content.isNotBlank() }

    ThemeFollowsRoomLight(viewModel, context)
    FollowReadingPosition(reader, bookState, chapters, activeChapter)
    RestoreScrollPosition(reader, activeChapter, initialChapterId, initialParaIndex)
    SaveWhenAppPauses(reader, context, chapters, activeChapter)
    SaveWhenChapterCloses(reader, context, activeChapter)

    val isExpandedScreen = com.example.ui.theme.rememberScreenSize() == com.example.ui.theme.ScreenSize.Expanded
    val readerDrawer: @Composable () -> Unit = {
        ReaderDrawerContent(
            bookId = bookId,
            currentChapterId = reader.currentChapterId,
            chapters = chapters,
            archivedChapters = archivedChapters,
            bookmarks = bookmarks,
            viewModel = viewModel,
            context = context,
            isDrawerOpen = isExpandedScreen || drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
            onSelectChapter = { chId ->
                reader.navigateToChapter(chId)
                scope.launch {
                    drawerState.close()
                }
            },
            onOpenAddChapterDialog = { dialogs.showAddSingleChapterDialog = true },
            onOpenResequenceDialog = { dialogs.showResequenceDialog = true },
            onOpenAutoArchiveDialog = { dialogs.showAutoArchiveSettingDialog = true },
            onConfirmDeleteChapters = { toDel ->
                dialogs.chaptersToDelete = toDel
                dialogs.showDeleteChaptersConfirmDialog = true
            },
            onOpenRevisionHistory = { dialogs.showRevisionHistoryDialog = true }
        )
    }
    val readerBody: @Composable () -> Unit = {
        Scaffold(
            containerColor = readerBgColor,
            topBar = {
                ReaderTopBar(
                    visible = showControls,
                    bookState = bookState,
                    activeChapter = activeChapter,
                    viewModel = viewModel,
                    context = context,
                    barBgColor = readerBgColor,
                    barContentColor = readerTextColor,
                    onBack = onBack,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onOpenSettings = { dialogs.showSettingsDialog = true },
                    onOpenRsvp = { dialogs.showRsvpModal = true },
                    onOpenStats = { dialogs.showStatsDialog = true },
                    onOpenFindReplace = { dialogs.showFindReplaceDialog = true },
                    onOpenTextRules = { dialogs.showTextRulesDialog = true },
                    onOpenTapZones = { dialogs.showTapZonesDialog = true },
                    onOpenSourceMigration = { dialogs.showSourceMigrationDialog = true },
                    onOpenTags = { dialogs.showTagDialogForChapter = activeChapter },
                    onOpenRevisionHistory = { dialogs.showRevisionHistoryDialog = true },
                    onOpenSummary = { dialogs.showSummaryDialog = true },
                    onOpenListeningHistory = { dialogs.showListeningHistory = true },
                    onOpenTermTracker = { dialogs.openTermTracker() }
                )
            },
            bottomBar = {
                ReaderBottomBar(
                    visible = showControls,
                    currentChapterId = reader.currentChapterId,
                    chapters = chapters,
                    viewModel = viewModel,
                    barBgColor = readerBgColor,
                    barContentColor = readerTextColor,
                    onSelectChapter = { chId -> reader.navigateToChapter(chId) },
                    estimatedMinutesLeft = rememberMinutesLeft(viewModel, activeChapter, lazyListState)
                )
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                val pageTurnChapter = activeChapter?.takeIf {
                    viewModel.settings.readerPageTurnMode && it.content.isNotBlank()
                }
                if (pageTurnChapter != null) {
                    PageTurnContent(
                        reader = reader,
                        pageTurnChapter = pageTurnChapter,
                        chapters = chapters,
                        glossaries = glossaries,
                        textReplacementRules = textReplacementRules,
                        selectedFontFamily = selectedFontFamily,
                        readerBgColor = readerBgColor,
                        readerTextColor = readerTextColor,
                        onToggleControls = { showControls = !showControls }
                    )
                } else {
                    ReaderContent(
                        bookState = bookState,
                        activeChapter = activeChapter,
                        followingChapter = followingChapter,
                        onScrollIntoNext = { from, next, item, offset -> reader.scrollInto(from, next, item, offset) },
                        onSelectParagraph = { chId, para -> reader.navigateToChapter(chId, para) },
                        chapters = chapters,
                        bookmarks = bookmarks,
                        glossaries = glossaries,
                        textReplacementRules = textReplacementRules,
                        viewModel = viewModel,
                        context = context,
                        lazyListState = lazyListState,
                        selectedFontFamily = selectedFontFamily,
                        readerBgColor = readerBgColor,
                        readerTextColor = readerTextColor,
                        showControls = showControls,
                        onToggleControls = { showControls = !showControls },
                        onOpenRsvp = { dialogs.showRsvpModal = true },
                        onSelectChapter = { chId -> reader.navigateToChapter(chId) },
                        onParagraphLongClick = { idx, text ->
                            dialogs.selectedParaIndexForBookmark = idx
                            dialogs.selectedParaTextForBookmark = text
                            dialogs.showBookmarkDialog = true
                        },
                        onOpenTags = { dialogs.showTagDialogForChapter = activeChapter }
                    )
                }

                BrightnessEdge()

                // One below the other, so they can't cover each other's buttons.
                Column(Modifier.align(Alignment.TopCenter)) {
                    HandoffBanner(reader)
                    PreviouslyOnCard(
                        bookId = bookId,
                        activeChapter = activeChapter,
                        chapters = chapters,
                        viewModel = viewModel
                    )
                }

                // Extra-Dim Sub-Zero Night Scrim
                if (viewModel.settings.readerExtraDimEnabled && viewModel.settings.readerExtraDimPercent > 0) {
                    val dimAlpha = (viewModel.settings.readerExtraDimPercent / 100f).coerceIn(0.05f, 0.85f)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = dimAlpha))
                    )
                }
            }
        }
    }

    // Tablets / unfolded foldables: keep the chapter list open beside the text.
    if (isExpandedScreen) {
        PermanentNavigationDrawer(drawerContent = readerDrawer) { readerBody() }
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = readerDrawer
        ) { readerBody() }
    }

    ReaderDialogHost(dialogs, reader, context, bookState, chapters, bookmarks, activeChapter, onBack)
}

/** Background and text colour of a reader theme; "auto"/"follow_app" follows the app's theme. */
@Composable
private fun readerColors(theme: String): Pair<Color, Color> {
    val preset = com.example.ui.theme.ReaderThemePreset.fromPreference(theme)
    return Pair(
        preset.background ?: MaterialTheme.colorScheme.background,
        preset.text ?: MaterialTheme.colorScheme.onBackground
    )
}

/** Automatic ambient syncing: picks the reader theme from the phone's light sensor. */
@Composable
private fun ThemeFollowsRoomLight(viewModel: MainViewModel, context: Context) {
    DisposableEffect(viewModel.readerAmbientSyncEnabled) {
        if (viewModel.readerAmbientSyncEnabled) {
            val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
            val lightSensor = sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)

            val listener = object : android.hardware.SensorEventListener {
                override fun onSensorChanged(event: android.hardware.SensorEvent?) {
                    event?.let {
                        val lux = it.values[0]
                        if (lux < 15f) {
                            if (viewModel.readerTheme != "oled" && viewModel.readerTheme != "charcoal") {
                                viewModel.settings.updateReaderTheme("oled")
                            }
                        } else if (lux < 250f) {
                            if (viewModel.readerTheme != "sepia") {
                                viewModel.settings.updateReaderTheme("sepia")
                            }
                        } else {
                            if (viewModel.readerTheme != "light") {
                                viewModel.settings.updateReaderTheme("light")
                            }
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
            }

            lightSensor?.let {
                sensorManager.registerListener(listener, it, android.hardware.SensorManager.SENSOR_DELAY_UI)
            }

            onDispose {
                sensorManager.unregisterListener(listener)
            }
        } else {
            onDispose {}
        }
    }
}

/** The chapter as pages instead of one long scroll. */
@Composable
private fun PageTurnContent(
    reader: ReaderState,
    pageTurnChapter: ChapterEntity,
    chapters: List<ChapterEntity>,
    glossaries: List<GlossaryEntity>,
    textReplacementRules: List<TextReplacementRuleEntity>,
    selectedFontFamily: FontFamily,
    readerBgColor: Color,
    readerTextColor: Color,
    onToggleControls: () -> Unit
) = with(reader) {
    val pageParagraphs = remember(
        pageTurnChapter.content,
        glossaries,
        textReplacementRules,
        viewModel.settings.enableAutoApplyTextRules,
        viewModel.settings.watermarkRemovalEnabled
    ) {
        var processed = viewModel.novels.applyGlossary(pageTurnChapter.content, glossaries)
        if (viewModel.settings.enableAutoApplyTextRules && textReplacementRules.isNotEmpty()) {
            processed = viewModel.textRules.apply(processed, textReplacementRules)
        }
        WatermarkCleaner.cleanParagraphs(
            paragraphs = processed.split("\n\n", "\n").filter { it.isNotBlank() },
            enabled = viewModel.settings.watermarkRemovalEnabled,
            customPhrases = viewModel.settings.getCustomWatermarkPhrasesList()
        )
    }
    Box(Modifier.fillMaxSize().background(readerBgColor)) {
        PagedReader(
            activeChapter = pageTurnChapter,
            chapters = chapters,
            paragraphs = pageParagraphs,
            viewModel = viewModel,
            bookId = bookId,
            fontFamily = selectedFontFamily,
            textColor = readerTextColor,
            onToggleControls = onToggleControls,
            onSelectChapter = { chId -> navigateToChapter(chId) }
        )
    }
}

/** Live cross-device handoff: offers to jump to where the other phone stopped. */
@Composable
private fun HandoffBanner(reader: ReaderState, modifier: Modifier = Modifier) = with(reader) {
    val handoffOffer by viewModel.cloudSync.handoffOffer.collectAsState()
    val currentParagraphIndex by remember(lazyListState) {
        derivedStateOf { (lazyListState.firstVisibleItemIndex - READER_HEADER_ITEMS).coerceAtLeast(0) }
    }
    val activeOffer = handoffOffer
    val isTtsPlayingHere = viewModel.ttsPlayingBook?.id == bookId && viewModel.ttsIsPlaying
    val offerDiffersFromHere = activeOffer != null &&
        activeOffer.bookId == bookId &&
        (activeOffer.chapterId != currentChapterId ||
            kotlin.math.abs(activeOffer.paragraphIndex - currentParagraphIndex) > 2)
    if (activeOffer != null && offerDiffersFromHere && !isTtsPlayingHere) {
        Surface(
            modifier = modifier
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .fillMaxWidth(),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            tonalElevation = 6.dp,
            shadowElevation = 6.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Synced from your other phone",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Stopped at Ch. ${activeOffer.chapterNumber}" +
                            if (activeOffer.paragraphIndex > 0) " · ¶${activeOffer.paragraphIndex + 1}" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Button(
                    onClick = {
                        viewModel.cloudSync.dismissHandoff()
                        navigateToChapter(activeOffer.chapterId, activeOffer.paragraphIndex.coerceAtLeast(0))
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("Jump", fontWeight = FontWeight.Bold)
                }
                IconButton(
                    onClick = { viewModel.cloudSync.dismissHandoff() },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Dismiss")
                }
            }
        }
    }
}

// An explicit request is required before any excerpt leaves this device.
@Composable
private fun PreviouslyOnCard(
    bookId: String,
    activeChapter: com.example.data.local.ChapterEntity?,
    chapters: List<com.example.data.local.ChapterEntity>,
    viewModel: com.example.viewmodel.MainViewModel,
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // When this novel was last read, captured before this visit updates it.
    val lastReadAt = remember(bookId) {
        context.getSharedPreferences("novel_hoarder_prefs", android.content.Context.MODE_PRIVATE)
            .getLong("progress_at_$bookId", 0L)
    }
    val away = lastReadAt > 0 && System.currentTimeMillis() - lastReadAt > 2 * 24 * 60 * 60 * 1000L
    val previous = remember(chapters, activeChapter?.id) {
        val index = chapters.indexOfFirst { it.id == activeChapter?.id }
        chapters.take(index.coerceAtLeast(0)).lastOrNull { it.content.isNotBlank() }
    } ?: return
    if (!away) return
    val configured = remember(bookId) { viewModel.aiRegistry.geminiProvider.apiKey.isNotBlank() }
    if (!configured) return
    var dismissed by remember(bookId) { mutableStateOf(false) }
    if (dismissed) return
    var requested by remember(bookId, previous.id) { mutableStateOf(false) }
    var recap by remember(bookId, previous.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(previous.id, requested) {
        if (requested) {
            val chapter = viewModel.novels.getChapter(previous.id)
            recap = chapter?.let { viewModel.getChapterRecap(it) } ?: "Recap unavailable"
        }
    }
    val shown = recap ?: if (requested) "Loading…" else "Send the previous chapter title and excerpt to Google Gemini?"
    Card(
        modifier = modifier.fillMaxWidth().padding(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Previously on…", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton(onClick = { dismissed = true }) {
                    Icon(Icons.Default.Close, contentDescription = "Close recap")
                }
            }
            Text(shown, style = MaterialTheme.typography.bodyMedium)
            if (!requested) androidx.compose.material3.TextButton(onClick = { requested = true }) { Text("Get recap") }
        }
    }
}

/**
 * Resolves which chapter should be shown when returning to the reader after a genuine
 * ON_PAUSE/ON_STOP -> ON_RESUME cycle.
 *
 * - If TTS is actively playing this book, always follow the playing chapter (handles background
 *   listening advancing chapters while the screen was off).
 * - Otherwise, only switch to [savedChapterId] if progress was actually updated *after* the
 *   reader went to the background (e.g., background TTS finished a chapter or sync updated it).
 *   Never reverts a chapter the user chose in the foreground.
 */
internal fun resolveChapterOnResume(
    currentChapterId: String,
    ttsPlayingChapterId: String?,
    savedChapterId: String?,
    progressUpdatedAtMs: Long,
    backgroundedAtMs: Long,
    knownChapterIds: Set<String>
): String? {
    if (!ttsPlayingChapterId.isNullOrBlank()) {
        return ttsPlayingChapterId
    }
    if (!savedChapterId.isNullOrBlank() &&
        savedChapterId != currentChapterId &&
        progressUpdatedAtMs > backgroundedAtMs &&
        savedChapterId in knownChapterIds
    ) {
        return savedChapterId
    }
    return null
}
