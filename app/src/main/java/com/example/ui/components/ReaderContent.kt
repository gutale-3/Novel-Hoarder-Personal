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
    /** With continuous scrolling: the next chapter, shown below this one. */
    followingChapter: ChapterEntity?,
    /** The next chapter now fills the screen; its item and offset at the top of the screen. */
    onScrollIntoNext: (from: ChapterEntity, next: ChapterEntity, item: Int, offset: Int) -> Unit,
    onSelectParagraph: (chapterId: String, paragraph: Int) -> Unit,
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

    val chapterParagraphs = rememberParagraphs(activeChapter, viewModel)
    val followingParagraphs = rememberParagraphs(followingChapter, viewModel)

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

                // Once the scrolling rests inside the next chapter, that chapter becomes the open one.
                if (followingChapter != null) {
                    val followingStart = READER_HEADER_ITEMS + chapterParagraphs.size + 1
                    LaunchedEffect(activeChapter.id, followingChapter, followingStart) {
                        snapshotFlow { !lazyListState.isScrollInProgress && lazyListState.firstVisibleItemIndex >= followingStart }
                            .collect { inside ->
                                if (inside) onScrollIntoNext(
                                    activeChapter, followingChapter,
                                    lazyListState.firstVisibleItemIndex - followingStart, lazyListState.firstVisibleItemScrollOffset
                                )
                            }
                    }
                }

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
                        if (viewModel.settings.readerPagingMode == "continuous" && prevChapter != null) PreviousChapterLink(prevChapter, onSelectChapter)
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
                    if (followingChapter == null) {
                        item { EndOfChapter(nextChapter, prevChapter, onSelectChapter) }
                    } else {
                        item { Spacer(Modifier.height(48.dp)) }
                        // The same rows as above, so that nothing moves when this becomes the open chapter.
                        item {
                            ChapterHeading(followingChapter, followingParagraphs, 0, viewModel, selectedFontFamily) {
                                onSelectChapter(followingChapter.id)
                            }
                            PreviousChapterLink(activeChapter, onSelectChapter)
                        }
                        item { SecurityCheckChapterBanner(followingChapter, viewModel) }
                        item { HorizontalDivider() }
                        items(followingParagraphs.size) { idx ->
                            ReaderParagraph(
                                idx = idx,
                                rawPara = followingParagraphs[idx],
                                bookState = bookState,
                                activeChapter = followingChapter,
                                isBookmarked = bookmarks.any { it.chapterId == followingChapter.id && it.paragraphIndex == idx },
                                glossaries = glossaries,
                                textReplacementRules = textReplacementRules,
                                viewModel = viewModel,
                                selectedFontFamily = selectedFontFamily,
                                readerTextColor = readerTextColor,
                                onToggleControls = onToggleControls,
                                onParagraphLongClick = { para, text ->
                                    // The menu works on the open chapter, so open this one first.
                                    onSelectParagraph(followingChapter.id, para)
                                    onParagraphLongClick(para, text)
                                }
                            )
                        }
                        // Room for even a very short chapter to reach the top, which opens it.
                        item { Spacer(Modifier.fillParentMaxHeight()) }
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

@Composable
private fun rememberParagraphs(chapter: ChapterEntity?, viewModel: MainViewModel): List<String> = remember(
    chapter?.content,
    viewModel.settings.watermarkRemovalEnabled,
    viewModel.settings.customWatermarkPhrases
) {
    WatermarkCleaner.cleanParagraphs(
        paragraphs = chapter?.content?.split("\n\n", "\n")?.filter { it.isNotBlank() } ?: emptyList(),
        enabled = viewModel.settings.watermarkRemovalEnabled,
        customPhrases = viewModel.settings.getCustomWatermarkPhrasesList()
    )
}

/** In continuous scrolling the card at the end of a chapter is gone, so the way back is up here. */
@Composable
private fun PreviousChapterLink(previous: ChapterEntity, onSelectChapter: (String) -> Unit) {
    TextButton(onClick = { onSelectChapter(previous.id) }, contentPadding = PaddingValues(0.dp)) {
        Text("↑ ${previous.title}", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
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

