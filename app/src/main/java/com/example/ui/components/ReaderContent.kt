package com.example.ui.components

import android.content.Context
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.data.local.TextReplacementRuleEntity
import com.example.util.BionicReadingHelper
import com.example.util.WatermarkCleaner
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val READER_HEADER_ITEMS = 3 // Title (0), fix-it banner (1), Divider (2)

@Composable
fun ReaderContent(
    bookState: BookEntity?,
    activeChapter: ChapterEntity?,
    chapters: List<ChapterEntity>,
    bookmarks: List<BookmarkEntity>,
    glossaries: List<GlossaryEntity>,
    textReplacementRules: List<TextReplacementRuleEntity>,
    viewModel: MainViewModel,
    context: Context,
    lazyListState: LazyListState,
    selectedFontFamily: FontFamily,
    readerBgColor: Color,
    readerTextColor: Color,
    showControls: Boolean,
    onToggleControls: () -> Unit,
    onOpenRsvp: () -> Unit,
    onSelectChapter: (String) -> Unit,
    onParagraphLongClick: (Int, String) -> Unit,
    onOpenTags: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val currentParagraphIndex by remember {
        derivedStateOf {
            val visibleIdx = lazyListState.firstVisibleItemIndex - READER_HEADER_ITEMS
            if (visibleIdx >= 0) visibleIdx else 0
        }
    }

    LaunchedEffect(lazyListState) {
        ReaderPaging.turns.collect { direction ->
            // In page-turn mode the PagedReader handles the keys instead.
            if (!viewModel.settings.readerPageTurnMode) lazyListState.turnPage(direction)
        }
    }

    val chapterParagraphs = remember(
        activeChapter?.content,
        viewModel.settings.watermarkRemovalEnabled,
        viewModel.settings.customWatermarkPhrases
    ) {
        val raw = activeChapter?.content?.split("\n\n", "\n")?.filter { it.isNotBlank() } ?: emptyList()
        WatermarkCleaner.cleanParagraphs(
            paragraphs = raw,
            enabled = viewModel.settings.watermarkRemovalEnabled,
            customPhrases = viewModel.settings.getCustomWatermarkPhrasesList()
        )
    }

    val latestParagraphIndex by rememberUpdatedState(currentParagraphIndex)
    val latestChapter by rememberUpdatedState(activeChapter)
    val latestBook by rememberUpdatedState(bookState)
    val latestParagraphs by rememberUpdatedState(chapterParagraphs)

    fun runTapAction(action: String) {
        when (action) {
            "PREV_PAGE" -> scope.launch { lazyListState.turnPage(-1) }
            "NEXT_PAGE" -> scope.launch { lazyListState.turnPage(1) }
            "TOGGLE_CONTROLS" -> onToggleControls()
            "QUICK_BOOKMARK" -> {
                val paraIdx = latestParagraphIndex
                val ch = latestChapter
                val bk = latestBook
                if (paraIdx >= 0 && ch != null && bk != null) {
                    scope.launch {
                        val paraText = latestParagraphs.getOrNull(paraIdx) ?: ""
                        viewModel.novels.saveBookmark(bk.id, ch.id, paraIdx, paraText.take(120), "Quick Bookmark")
                    }
                    android.widget.Toast.makeText(context, "Quick Bookmark Added", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            "TOGGLE_RSVP" -> onOpenRsvp()
            "TOGGLE_AUTOSCROLL" -> viewModel.ttsAutoScrollEnabled = !viewModel.ttsAutoScrollEnabled
            "TOGGLE_BIONIC" -> viewModel.settings.updateBionicReadingActiveInReader(!viewModel.settings.bionicReadingActiveInReader)
            else -> {}
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(readerBgColor)
            .onSizeChanged { canvasSize = it }
            .pointerInput(viewModel.settings.enableTapZonesCustomization) {
                detectTapGestures(
                    onTap = { offset ->
                        val customized = viewModel.settings.enableTapZonesCustomization && canvasSize.width > 0 && canvasSize.height > 0
                        runTapAction(if (customized) tapZoneAction(viewModel.settings, offset, canvasSize) else "TOGGLE_CONTROLS")
                    }
                )
            }
            .testTag("reader_canvas")
    ) {
        if (activeChapter == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        "Loading chapter contents offline...",
                        style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onBackground)
                    )
                }
            }
        } else {
            val follow = rememberVoiceFollower(activeChapter, chapterParagraphs.size, viewModel, lazyListState)

            // Background prefetching of next chapter when auto-fetch is enabled
            LaunchedEffect(activeChapter.id, activeChapter.content) {
                if (activeChapter.content.isNotBlank() && viewModel.settings.autoFetchWhileReading) {
                    val currentIndex = chapters.indexOfFirst { it.id == activeChapter.id }
                    if (currentIndex >= 0) {
                        val nextChap = chapters.getOrNull(currentIndex + 1)
                        if (nextChap != null && nextChap.content.isBlank()) {
                            delay(1500L)
                            viewModel.scraping.downloadSingleChapter(nextChap)
                        }
                    }
                }
            }

            if (activeChapter.content.isBlank()) {
                NotDownloadedCard(activeChapter, viewModel)
            } else {
                val currentIdx = chapters.indexOfFirst { it.id == activeChapter.id }
                val hasPrev = currentIdx > 0
                val hasNext = currentIdx < chapters.size - 1
                val nextChapter = if (hasNext) chapters[currentIdx + 1] else null
                val prevChapter = if (hasPrev) chapters[currentIdx - 1] else null

                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier
                        .fillMaxHeight()
                        .widthIn(max = 800.dp)
                        .align(Alignment.TopCenter)
                        .padding(horizontal = viewModel.readerMargin.dp),
                    verticalArrangement = Arrangement.spacedBy(viewModel.settings.readerParagraphSpacing.dp),
                    contentPadding = PaddingValues(top = 20.dp, bottom = 100.dp + com.example.ui.components.LocalPlayerOverlayPadding.current)
                ) {
                    // Title, Reading Time Estimate & Milestone Tags
                    item {
                        ChapterHeading(activeChapter, chapterParagraphs, currentParagraphIndex, viewModel, selectedFontFamily, onOpenTags)
                    }

                    // Fix-it banner for a chapter that saved a bot-check page. Always one item (empty when
                    // there is nothing to say), so READER_HEADER_ITEMS stays correct.
                    item { SecurityCheckChapterBanner(activeChapter, viewModel) }

                    // Divider
                    item {
                        HorizontalDivider()
                    }

                    // Paragraphs
                    items(chapterParagraphs.size) { idx ->
                        ReaderParagraph(
                            idx = idx,
                            rawPara = chapterParagraphs[idx],
                            bookState = bookState,
                            activeChapter = activeChapter,
                            isBookmarked = bookmarks.any { it.chapterId == activeChapter.id && it.paragraphIndex == idx },
                            glossaries = glossaries,
                            textReplacementRules = textReplacementRules,
                            viewModel = viewModel,
                            selectedFontFamily = selectedFontFamily,
                            readerTextColor = readerTextColor,
                            onToggleControls = onToggleControls,
                            onParagraphLongClick = onParagraphLongClick
                        )
                    }

                    // Chapter End Actions / Next Chapter transition card
                    item {
                        EndOfChapter(nextChapter, prevChapter, onSelectChapter)
                    }
                }

                // Reading Focus Guide Overlay
                if (viewModel.settings.enableReadingGuide) {
                    ReadingGuide(viewModel, Modifier.align(Alignment.Center))
                }

                // Floating "Resume auto-scroll" chip when auto-follow is temporarily suspended by user manual drag
                AnimatedVisibility(
                    visible = follow.isSuspended && follow.isFollowing,
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 24.dp)
                ) {
                    ResumeAutoScrollButton { follow.resume() }
                }
            }
        }
    }
}

/** What a tap does, by which of the nine screen zones it lands in. */
private fun tapZoneAction(settings: com.example.viewmodel.SettingsManager, offset: androidx.compose.ui.geometry.Offset, size: IntSize): String {
    val xRatio = offset.x / size.width.toFloat()
    val yRatio = offset.y / size.height.toFloat()

    val row = when {
        yRatio < 0.33f -> "t"
        yRatio < 0.66f -> "m"
        else -> "b"
    }
    val col = when {
        xRatio < 0.33f -> "l"
        xRatio < 0.66f -> "c"
        else -> "r"
    }
    val zoneKey = "$row$col"
    return when (zoneKey) {
        "tl" -> settings.tapZoneTopLeftAction
        "tc" -> settings.tapZoneTopCenterAction
        "tr" -> settings.tapZoneTopRightAction
        "ml" -> settings.tapZoneMidLeftAction
        "mc" -> settings.tapZoneMidCenterAction
        "mr" -> settings.tapZoneMidRightAction
        "bl" -> settings.tapZoneBottomLeftAction
        "bc" -> settings.tapZoneBottomCenterAction
        "br" -> settings.tapZoneBottomRightAction
        else -> "TOGGLE_CONTROLS"
    }
}

/**
 * Keeps the paragraph being read aloud in view. Dragging the text pauses that for a few seconds, so
 * the reader can look around without being pulled back.
 */
@Stable
private class VoiceFollower(
    private val viewModel: MainViewModel,
    private val lazyListState: LazyListState,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val chapterId: String
) {
    var isSuspended by mutableStateOf(false)

    /** The voice is reading this chapter and auto-scroll is on. */
    val isFollowing: Boolean
        get() = viewModel.ttsAutoScrollEnabled && viewModel.ttsIsPlaying && viewModel.ttsPlayingChapter?.id == chapterId

    suspend fun scrollToVoice(lastItemIndex: Int = Int.MAX_VALUE) {
        val activePara = viewModel.ttsActiveParagraphIndex ?: -1
        val targetItemIndex = (if (activePara < 0) 0 else activePara + READER_HEADER_ITEMS).coerceIn(0, lastItemIndex)
        val viewportHeight = lazyListState.layoutInfo.viewportEndOffset - lazyListState.layoutInfo.viewportStartOffset
        val scrollOffset = if (viewportHeight > 0) -viewportHeight / 4 else -120
        lazyListState.animateScrollToItem(targetItemIndex, scrollOffset)
    }

    fun resume() {
        isSuspended = false
        scope.launch { scrollToVoice() }
    }
}

@Composable
private fun rememberVoiceFollower(
    activeChapter: ChapterEntity,
    paragraphCount: Int,
    viewModel: MainViewModel,
    lazyListState: LazyListState
): VoiceFollower {
    val scope = rememberCoroutineScope()
    val follow = remember(activeChapter.id, lazyListState) { VoiceFollower(viewModel, lazyListState, scope, activeChapter.id) }
    val isTtsPlaying = viewModel.ttsIsPlaying
    val isUserDragging by lazyListState.interactionSource.collectIsDraggedAsState()

    LaunchedEffect(isUserDragging, isTtsPlaying) {
        if (isUserDragging && isTtsPlaying) follow.isSuspended = true
    }
    LaunchedEffect(follow.isSuspended, isUserDragging) {
        if (follow.isSuspended && !isUserDragging) {
            delay(6000L)
            follow.isSuspended = false
        }
    }
    LaunchedEffect(viewModel.ttsActiveParagraphIndex, follow.isFollowing, activeChapter.id, follow.isSuspended, paragraphCount) {
        if (follow.isFollowing && !follow.isSuspended) {
            follow.scrollToVoice(lastItemIndex = (paragraphCount + READER_HEADER_ITEMS - 1).coerceAtLeast(0))
        }
    }

    // Expose total paragraphs for the TTS seek slider, but only for the chapter being read
    // aloud (browsing another chapter must not change it).
    LaunchedEffect(paragraphCount, viewModel.ttsPlayingChapter?.id) {
        if (viewModel.ttsPlayingChapter?.id == activeChapter.id) viewModel.ttsTotalParagraphs = paragraphCount
    }
    return follow
}

@Composable
private fun NotDownloadedCard(activeChapter: ChapterEntity, viewModel: MainViewModel) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var isDownloadingChapter by remember(activeChapter.id) { mutableStateOf(false) }
    var downloadError by remember(activeChapter.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(activeChapter.id) {
        if (viewModel.settings.autoFetchWhileReading) {
            isDownloadingChapter = true
            downloadError = null
            val res = viewModel.scraping.downloadSingleChapter(activeChapter)
            isDownloadingChapter = false
            if (res.isFailure) {
                downloadError = res.exceptionOrNull()?.message ?: "Failed to download chapter"
            }
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .widthIn(max = 400.dp)
                .padding(24.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.CloudDownload,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = com.example.viewmodel.ChapterNumbering.label(context, activeChapter),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Not downloaded yet",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isDownloadingChapter) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp
                    )
                    Text(
                        text = "Downloading chapter...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    if (downloadError != null) {
                        Text(
                            text = downloadError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center
                        )
                    }
                    Button(
                        onClick = {
                            scope.launch {
                                isDownloadingChapter = true
                                downloadError = null
                                val res = viewModel.scraping.downloadSingleChapter(activeChapter)
                                isDownloadingChapter = false
                                if (res.isFailure) {
                                    downloadError = res.exceptionOrNull()?.message ?: "Failed to download chapter"
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(imageVector = Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (downloadError != null) "Retry Download" else "Download Chapter")
                    }
                }
            }
        }
    }
}

@Composable
private fun ChapterHeading(
    activeChapter: ChapterEntity,
    chapterParagraphs: List<String>,
    currentParagraphIndex: Int,
    viewModel: MainViewModel,
    selectedFontFamily: FontFamily,
    onOpenTags: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = com.example.viewmodel.ChapterNumbering.label(context, activeChapter),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontWeight = FontWeight.Black,
                color = if (viewModel.readerTheme == "eink") Color.Black else MaterialTheme.colorScheme.primary,
                fontFamily = selectedFontFamily
            ),
            modifier = Modifier.padding(bottom = 8.dp)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TimeLeftPill(chapterParagraphs, currentParagraphIndex, viewModel)

            val activeTags = viewModel.chapterTags.getTagsForChapter(activeChapter.id)
            activeTags.forEach { tag ->
                val tagColor = Color(tag.colorHex)
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = tagColor.copy(alpha = 0.15f),
                    border = BorderStroke(1.dp, tagColor.copy(alpha = 0.4f)),
                    modifier = Modifier.clickable { onOpenTags() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(tag.icon, fontSize = 14.sp)
                        Text(
                            tag.name,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = tagColor
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color.Transparent,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                modifier = Modifier.clickable { onOpenTags() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Label,
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (activeTags.isEmpty()) "+ Tag" else "+",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun TimeLeftPill(chapterParagraphs: List<String>, currentParagraphIndex: Int, viewModel: MainViewModel) {
    // Reading Time Remaining & Progress Pill
    val userWpm = remember(viewModel.stats.totalReadingSeconds, viewModel.stats.totalWordsRead) {
        if (viewModel.stats.totalReadingSeconds >= 120 && viewModel.stats.totalWordsRead > 200) {
            ((viewModel.stats.totalWordsRead * 60) / viewModel.stats.totalReadingSeconds).toInt().coerceIn(120, 600)
        } else {
            240
        }
    }

    val totalChapterWords = remember(chapterParagraphs) {
        chapterParagraphs.sumOf { it.trim().split("\\s+".toRegex()).size }
    }

    val remainingWords = remember(chapterParagraphs, currentParagraphIndex) {
        if (currentParagraphIndex >= chapterParagraphs.size) 0
        else chapterParagraphs.drop(currentParagraphIndex).sumOf { it.trim().split("\\s+".toRegex()).size }
    }

    val minutesLeft = remember(remainingWords, userWpm) {
        if (remainingWords <= 0) 0
        else kotlin.math.ceil(remainingWords.toDouble() / userWpm.toDouble()).toInt().coerceAtLeast(1)
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Schedule,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Text(
                text = if (remainingWords <= 0) "Finished" else "~$minutesLeft min left",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.primary,
                fontSize = 14.sp
            )
            Text(
                text = "•",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "$remainingWords w ($totalChapterWords total)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun ReaderParagraph(
    idx: Int,
    rawPara: String,
    bookState: BookEntity?,
    activeChapter: ChapterEntity,
    isBookmarked: Boolean,
    glossaries: List<GlossaryEntity>,
    textReplacementRules: List<TextReplacementRuleEntity>,
    viewModel: MainViewModel,
    selectedFontFamily: FontFamily,
    readerTextColor: Color,
    onToggleControls: () -> Unit,
    onParagraphLongClick: (Int, String) -> Unit
) {
    val para = if (viewModel.settings.enableAutoApplyTextRules && textReplacementRules.isNotEmpty()) {
        viewModel.textRules.apply(rawPara, textReplacementRules)
    } else {
        rawPara
    }

    val isReadingThisPara = (viewModel.ttsIsPlaying || viewModel.ttsIsPaused) &&
            viewModel.ttsPlayingBook?.id == bookState?.id &&
            viewModel.ttsPlayingChapter?.id == activeChapter.id &&
            idx == viewModel.ttsActiveParagraphIndex

    val textAndStyleModifier = Modifier
        .fillMaxWidth()
        .background(
            color = when {
                isReadingThisPara -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                isBookmarked -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
                else -> Color.Transparent
            },
            shape = RoundedCornerShape(4.dp)
        )
        .pointerInput(idx, para, isBookmarked) {
            detectTapGestures(
                onTap = {
                    onToggleControls()
                },
                onLongPress = {
                    onParagraphLongClick(idx, para)
                }
            )
        }
        .padding(vertical = 4.dp, horizontal = 8.dp)

    val paragraphTextColor = if (isReadingThisPara) {
        if (viewModel.readerTheme == "eink") Color.Black else MaterialTheme.colorScheme.primary
    } else {
        readerTextColor
    }

    val paragraphAlpha = if (viewModel.focusModeEnabled && (viewModel.ttsIsPlaying || viewModel.ttsIsPaused) &&
            viewModel.ttsPlayingBook?.id == bookState?.id &&
            viewModel.ttsPlayingChapter?.id == activeChapter.id) {
        if (isReadingThisPara) 1.0f else 0.35f
    } else {
        1.0f
    }

    val hyphenatedText = softHyphenateText(para.trim(), viewModel.readerHyphenationEnabled)
    val indentPrefix = if (viewModel.settings.readerFirstLineIndentEnabled) "        " else "      "

    val annotatedText = if (viewModel.settings.enableBionicReading && viewModel.settings.bionicReadingActiveInReader) {
        BionicReadingHelper.formatBionicText(
            text = indentPrefix + hyphenatedText,
            baseColor = paragraphTextColor.copy(alpha = paragraphAlpha),
            boldColor = if (viewModel.readerTheme == "eink") Color.Black else MaterialTheme.colorScheme.primary.copy(alpha = paragraphAlpha)
        )
    } else {
        highlightGlossaryTerms(
            text = indentPrefix + hyphenatedText,
            glossaries = glossaries,
            highlightColor = if (viewModel.readerTheme == "eink") Color.Black else MaterialTheme.colorScheme.primary
        )
    }

    Text(
        text = annotatedText,
        style = MaterialTheme.typography.bodyLarge.copy(
            fontSize = viewModel.readerFontSize.sp,
            lineHeight = (viewModel.readerFontSize * viewModel.readerLineHeight).sp,
            fontFamily = selectedFontFamily,
            letterSpacing = viewModel.readerLetterSpacing.em,
            color = paragraphTextColor.copy(alpha = paragraphAlpha),
            fontWeight = if (isReadingThisPara) FontWeight.Bold else FontWeight.Normal,
            textAlign = if (viewModel.readerJustificationEnabled) TextAlign.Justify else TextAlign.Start
        ),
        modifier = textAndStyleModifier
    )
}

@Composable
private fun EndOfChapter(nextChapter: ChapterEntity?, prevChapter: ChapterEntity?, onSelectChapter: (String) -> Unit) {
    Spacer(modifier = Modifier.height(24.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "End of Chapter",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (nextChapter != null) {
                Button(
                    onClick = {
                        onSelectChapter(nextChapter.id)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.ArrowForward, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Next: ${nextChapter.title}",
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            } else {
                Text(
                    text = "You've reached the latest chapter!",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }

            if (prevChapter != null) {
                OutlinedButton(
                    onClick = {
                        onSelectChapter(prevChapter.id)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.ArrowBack, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Previous: ${prevChapter.title}",
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadingGuide(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val guideColor = when (viewModel.settings.readingGuideColor) {
        "amber" -> Color(0xFFFFB300)
        "cyan" -> Color(0xFF00E5FF)
        "green" -> Color(0xFF00E676)
        else -> MaterialTheme.colorScheme.primary
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(viewModel.settings.readingGuideHeight.dp)
            .background(guideColor.copy(alpha = viewModel.settings.readingGuideOpacity))
            .border(1.dp, guideColor.copy(alpha = 0.4f))
    )
}

@Composable
private fun ResumeAutoScrollButton(onClick: () -> Unit) {
    ElevatedButton(
        onClick = onClick,
        colors = ButtonDefaults.elevatedButtonColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ),
        elevation = ButtonDefaults.elevatedButtonElevation(defaultElevation = 6.dp),
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Refresh,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = "Resume auto-scroll",
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
        )
    }
}


/**
 * Shown on a chapter whose saved text is a site's bot check (saved before such pages were
 * refused). Lets the user pass the check and re-download the real chapter in place.
 */
@Composable
private fun SecurityCheckChapterBanner(chapter: ChapterEntity, viewModel: MainViewModel) {
    val isCheckPage = remember(chapter.content) { com.example.util.CloudflareDetector.isChallengeText(chapter.content) }
    if (!isCheckPage || chapter.url.startsWith("local://")) return
    val context = androidx.compose.ui.platform.LocalContext.current
    var showCheck by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }

    fun redownload() {
        working = true
        viewModel.scraping.rescrapeSingleChapter(chapter) { ok, msg ->
            working = false
            android.widget.Toast.makeText(
                context,
                if (ok) "Chapter re-downloaded" else "$msg — try passing the check again",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "This chapter saved the site's security check instead of the story.",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !working, onClick = { showCheck = true }) { Text("Pass check & re-download") }
                OutlinedButton(enabled = !working, onClick = { redownload() }) { Text(if (working) "Downloading…" else "Retry") }
            }
        }
    }

    if (showCheck) {
        val pluginUa = (com.example.data.scraper.SourceManager.getSourceForUrl(chapter.url)
            as? com.example.data.plugin.PluginExecutionEngine)?.config?.customUserAgent.orEmpty()
        LaunchedEffect(Unit) {
            showCheck = false
            SecurityCheckRequests.current = SecurityCheckRequests.Request(
                url = chapter.url,
                userAgent = pluginUa.ifBlank { viewModel.defaultUserAgent },
                onDone = {
                    com.example.data.scraper.DownloadQuota.get(context)
                        .clearChallenge(com.example.data.scraper.SourceKeys.keyFor(chapter.url))
                    redownload()
                }
            )
        }
    }
}
