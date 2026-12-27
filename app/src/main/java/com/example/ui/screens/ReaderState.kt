package com.example.ui.screens

import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.ui.components.READER_HEADER_ITEMS
import com.example.util.WatermarkCleaner
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Which chapter is open and where in it the reader is; every chapter switch goes through here. */
@Stable
internal class ReaderState(
    val bookId: String,
    val viewModel: MainViewModel,
    val lazyListState: LazyListState,
    val scope: CoroutineScope,
    firstChapterId: String
) {
    var currentChapterId by mutableStateOf(firstChapterId)
    var pendingJumpParagraph by mutableStateOf<Int?>(null)

    // The reading session being timed for the reading stats.
    var sessionStartTime = System.currentTimeMillis()
    var lastLoggedParagraphIndex = 0

    /** The listening position belongs to this novel, and is playing or paused. */
    val listeningHere: Boolean
        get() = viewModel.ttsPlayingBook?.id == bookId && viewModel.ttsPlayingChapter != null &&
            (viewModel.ttsIsPlaying || viewModel.ttsIsPaused)

    // ---------------- Continuous scrolling ----------------

    /** The chapter scrolled into, shown from memory until the database has loaded it: no loading flash. */
    var scrolledInto by mutableStateOf<ChapterEntity?>(null)
        private set

    /** The chapter scrolled out of, and how far it was read; the list already shows the next one by then. */
    private var scrolledOutOf: Pair<String, Int>? = null
    private var keepScrollFor: String? = null

    /**
     * The reader scrolled past the end of [from] into [next], which was shown below it. The list now starts
     * with [next], so the same line keeps its place on the screen at [item] and [offset].
     */
    fun scrollInto(from: ChapterEntity, next: ChapterEntity, item: Int, offset: Int) {
        val paragraph = (item - READER_HEADER_ITEMS).coerceAtLeast(0)
        scrolledOutOf = from.id to (from.content.split("\n\n", "\n").count { it.isNotBlank() } - 1).coerceAtLeast(0)
        keepScrollFor = next.id
        scrolledInto = next
        viewModel.progress.saveReadingProgress(bookId, next.id, paragraph)
        viewModel.progress.setActiveReaderSession(bookId, next.id, paragraph)
        currentChapterId = next.id
        lazyListState.requestScrollToItem(item, offset)
    }

    /** True once after [scrollInto]: the list is already in the right place. */
    fun takeKeepScroll(chapterId: String): Boolean = (keepScrollFor == chapterId).also { keepScrollFor = null }

    // In page-turn mode there is no scrolling list; PagedReader saves the paragraph on each page
    // turn, so that is the position to keep (the list's index is stale there).
    fun currentReadingParagraph(ch: ChapterEntity?): Int =
        if (ch != null && scrolledOutOf?.first == ch.id && currentChapterId != ch.id) {
            scrolledOutOf!!.second
        } else if (viewModel.settings.readerPageTurnMode && ch != null) {
            viewModel.progress.getSavedParagraphIndex(bookId, ch.id).coerceAtLeast(0)
        } else {
            (lazyListState.firstVisibleItemIndex - READER_HEADER_ITEMS).coerceAtLeast(0)
        }

    // Centralized chapter switch: updates UI immediately and persists progress so nothing can revert it.
    fun navigateToChapter(targetChapterId: String, targetParagraph: Int? = null) {
        if (targetChapterId.isBlank()) return
        scrolledOutOf = null
        keepScrollFor = null
        val effectivePara = targetParagraph?.coerceAtLeast(0)
            ?: viewModel.progress.getSavedParagraphIndex(bookId, targetChapterId).coerceAtLeast(0)
        if (targetParagraph != null) {
            pendingJumpParagraph = effectivePara
        }
        val ttsPlayingOtherChapter = viewModel.ttsPlayingBook?.id == bookId &&
            viewModel.ttsIsPlaying &&
            viewModel.ttsPlayingChapter?.id != null &&
            viewModel.ttsPlayingChapter?.id != targetChapterId
        if (!ttsPlayingOtherChapter) {
            viewModel.progress.saveReadingProgress(bookId, targetChapterId, effectivePara)
            viewModel.progress.setActiveReaderSession(bookId, targetChapterId, effectivePara)
        }
        if (currentChapterId == targetChapterId && targetParagraph != null) {
            scope.launch {
                lazyListState.scrollToItem(effectivePara + READER_HEADER_ITEMS)
            }
        } else {
            currentChapterId = targetChapterId
        }
    }

    fun scrollToParagraph(paragraph: Int) {
        scope.launch { lazyListState.scrollToItem(paragraph + READER_HEADER_ITEMS) }
    }

    /** Adds the time and words since the last call to the reading stats (visits under 5 seconds don't count). */
    fun logReadingSession(ch: ChapterEntity, currentParagraphIndex: Int, fallbackWords: Int) {
        val now = System.currentTimeMillis()
        val durationSec = ((now - sessionStartTime) / 1000L).coerceAtMost(1800L)
        if (!viewModel.settings.enableReadingStats || durationSec < 5L) return
        val lines = ch.content.split("\n\n", "\n").filter { it.isNotBlank() }
        fun words(text: String) = text.split("\\s+".toRegex()).size
        val wordsRead = if (currentParagraphIndex > lastLoggedParagraphIndex && lines.isNotEmpty()) {
            val end = minOf(currentParagraphIndex + 1, lines.size)
            lines.subList(lastLoggedParagraphIndex.coerceIn(0, end), end).sumOf { words(it) }
        } else {
            lines.getOrNull(currentParagraphIndex)?.let { words(it) } ?: fallbackWords
        }.coerceIn(10, 8000)
        lastLoggedParagraphIndex = maxOf(lastLoggedParagraphIndex, currentParagraphIndex)
        sessionStartTime = now
        viewModel.stats.recordReadingSession(bookId, ch.id, durationSec, wordsRead)
    }

    fun syncInBackground(context: Context) {
        val container = com.example.NovelHoarderApp.getContainer(context.applicationContext as android.app.Application)
        container.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { container.cloudSync.syncNow() }
        }
    }
}

/** Picks the chapter to open, remembers it as the last one read, and follows the voice to new chapters. */
@Composable
internal fun FollowReadingPosition(
    reader: ReaderState,
    bookState: BookEntity?,
    chapters: List<ChapterEntity>,
    activeChapter: ChapterEntity?
) = with(reader) {
    // Load book's last read chapter, prioritizing active/paused TTS session and latest saved chapter
    LaunchedEffect(bookState?.id, chapters) {
        if (currentChapterId.isEmpty() && chapters.isNotEmpty()) {
            val ttsChId = if (viewModel.ttsPlayingBook?.id == bookId) viewModel.ttsPlayingChapter?.id else null
            val savedChId = viewModel.progress.getSavedChapterId(bookId)
            val lastRead = bookState?.lastReadChapterId
            currentChapterId = when {
                !ttsChId.isNullOrEmpty() && chapters.any { it.id == ttsChId } -> ttsChId
                !savedChId.isNullOrEmpty() && chapters.any { it.id == savedChId } -> savedChId
                !lastRead.isNullOrEmpty() && chapters.any { it.id == lastRead } -> lastRead
                else -> chapters.first().id
            }
        }
    }

    // Whenever active chapter ID changes, save reading progress in database and prefetch next chapters
    LaunchedEffect(activeChapter?.id, bookState?.id) {
        val ch = activeChapter ?: return@LaunchedEffect
        val bk = bookState ?: return@LaunchedEffect
        val ttsPlayingOtherChapter = viewModel.ttsPlayingBook?.id == bookId &&
            viewModel.ttsIsPlaying &&
            viewModel.ttsPlayingChapter?.id != null &&
            viewModel.ttsPlayingChapter?.id != ch.id

        if (!ttsPlayingOtherChapter) {
            if (bk.lastReadChapterId != ch.id || bk.lastReadChapterNumber < ch.chapterNumber) {
                viewModel.novels.setLastRead(bk.id, ch)
            }
            viewModel.progress.setActiveReaderSession(bookId, ch.id)
        }
        viewModel.aiFeatures.triggerAutoDownloadNextChapters(bk, ch)
    }

    // Keep UI chapter in sync when active TTS advances to a new chapter
    LaunchedEffect(viewModel.ttsPlayingChapter?.id, viewModel.ttsIsPlaying) {
        if (viewModel.ttsPlayingBook?.id == bookId && viewModel.ttsIsPlaying) {
            val ttsChId = viewModel.ttsPlayingChapter?.id
            if (!ttsChId.isNullOrEmpty() && ttsChId != currentChapterId) {
                currentChapterId = ttsChId
            }
        }
    }
}

/** Restores the scroll position, or goes to the paragraph being read aloud / asked for. */
@Composable
internal fun RestoreScrollPosition(
    reader: ReaderState,
    activeChapter: ChapterEntity?,
    initialChapterId: String?,
    initialParaIndex: Int
) = with(reader) {
    var initialTargetUsed by remember { mutableStateOf(false) }
    val chapterTextLoaded = activeChapter != null
    LaunchedEffect(currentChapterId, chapterTextLoaded, pendingJumpParagraph) {
        if (!chapterTextLoaded) return@LaunchedEffect // wait for the text, or the jump lands on an empty list
        if (takeKeepScroll(currentChapterId) && pendingJumpParagraph == null) return@LaunchedEffect
        val explicitPara = pendingJumpParagraph
        if (explicitPara != null) {
            pendingJumpParagraph = null
            lazyListState.scrollToItem(explicitPara.coerceAtLeast(0) + READER_HEADER_ITEMS)
            return@LaunchedEffect
        }
        if (currentChapterId.isNotEmpty()) {
            val ttsOnThisChapter = viewModel.ttsPlayingBook?.id == bookId &&
                viewModel.ttsPlayingChapter?.id == currentChapterId &&
                (viewModel.ttsIsPlaying || viewModel.ttsIsPaused)
            if (ttsOnThisChapter) {
                val ttsPara = (viewModel.ttsActiveParagraphIndex ?: 0).coerceAtLeast(0)
                lazyListState.scrollToItem(ttsPara + READER_HEADER_ITEMS)
            } else if (!initialTargetUsed && currentChapterId == initialChapterId && initialParaIndex >= 0) {
                initialTargetUsed = true
                lazyListState.scrollToItem(initialParaIndex + READER_HEADER_ITEMS)
            } else {
                val savedPara = viewModel.progress.getSavedParagraphIndex(bookId, currentChapterId)
                if (savedPara > 0) {
                    lazyListState.scrollToItem(savedPara + READER_HEADER_ITEMS)
                } else {
                    lazyListState.scrollToItem(0)
                }
            }
        } else {
            lazyListState.scrollToItem(0)
        }
    }
}

/** Saves the position and reading stats when the app goes to the background, and catches up when it returns. */
@Composable
internal fun SaveWhenAppPauses(
    reader: ReaderState,
    context: Context,
    chapters: List<ChapterEntity>,
    activeChapter: ChapterEntity?
) = with(reader) {
    // Lifecycle observer keyed ONLY on lifecycleOwner (never activeChapter?.id!) so switching
    // chapters never re-registers the observer or triggers a synthetic ON_RESUME replay.
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestActiveChapter by rememberUpdatedState(activeChapter)
    val latestChapters by rememberUpdatedState(chapters)
    DisposableEffect(lifecycleOwner) {
        var wasBackgrounded = false
        var backgroundedAtMs = 0L
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                sessionStartTime = System.currentTimeMillis()
                if (!wasBackgrounded) return@LifecycleEventObserver
                wasBackgrounded = false
                val ttsCh = if (viewModel.ttsPlayingBook?.id == bookId) viewModel.ttsPlayingChapter else null
                val ttsActivelyPlaying = ttsCh != null && viewModel.ttsIsPlaying
                val resolved = resolveChapterOnResume(
                    currentChapterId = currentChapterId,
                    ttsPlayingChapterId = if (ttsActivelyPlaying) ttsCh?.id else null,
                    savedChapterId = viewModel.progress.getSavedChapterId(bookId),
                    progressUpdatedAtMs = viewModel.progress.getProgressUpdatedAt(bookId),
                    backgroundedAtMs = backgroundedAtMs,
                    knownChapterIds = latestChapters.mapTo(HashSet()) { it.id }
                )
                if (resolved != null && resolved != currentChapterId) {
                    currentChapterId = resolved
                } else if (ttsActivelyPlaying && ttsCh?.id == currentChapterId) {
                    val ttsPara = (viewModel.ttsActiveParagraphIndex ?: 0).coerceAtLeast(0)
                    scope.launch {
                        lazyListState.scrollToItem(ttsPara + READER_HEADER_ITEMS)
                    }
                }
            } else if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                val now = System.currentTimeMillis()
                val alreadyPaused = wasBackgrounded
                wasBackgrounded = true
                backgroundedAtMs = now
                val ch = latestActiveChapter
                val isTtsPlayingForBook = viewModel.ttsPlayingBook?.id == bookId &&
                    viewModel.ttsPlayingChapter != null &&
                    viewModel.ttsIsPlaying

                if (isTtsPlayingForBook) {
                    viewModel.tts.saveTtsProgress(notify = false)
                } else if (ch != null) {
                    val currentParagraphIndex = currentReadingParagraph(ch)
                    val lines = ch.content.split("\n\n", "\n").filter { it.isNotBlank() }
                    val currentParaText = lines.getOrNull(currentParagraphIndex) ?: ""
                    viewModel.progress.autoSaveProgressAndBookmark(
                        bookId = bookId,
                        chapterId = ch.id,
                        paragraphIndex = currentParagraphIndex,
                        paragraphText = currentParaText
                    )
                    viewModel.progress.setActiveReaderSession(bookId, ch.id, currentParagraphIndex)
                    if (!alreadyPaused) logReadingSession(ch, currentParagraphIndex, fallbackWords = 10)
                }
                sessionStartTime = now
                if (viewModel.cloudSync.isEnabled) {
                    syncInBackground(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}

/** Saves the position and reading stats when switching chapters or leaving the reader. */
@Composable
internal fun SaveWhenChapterCloses(reader: ReaderState, context: Context, activeChapter: ChapterEntity?) = with(reader) {
    DisposableEffect(activeChapter?.id) {
        val ch = activeChapter
        sessionStartTime = System.currentTimeMillis()
        lastLoggedParagraphIndex = ch?.let { viewModel.progress.getSavedParagraphIndex(bookId, it.id).coerceAtLeast(0) } ?: 0
        onDispose {
            val isTtsPlayingForBook = viewModel.ttsPlayingBook?.id == bookId &&
                viewModel.ttsPlayingChapter != null &&
                viewModel.ttsIsPlaying

            if (isTtsPlayingForBook) {
                viewModel.tts.saveTtsProgress(notify = false)
            } else if (ch != null) {
                val currentParagraphIndex = currentReadingParagraph(ch)
                if (currentChapterId != ch.id) {
                    // Chapter switched by user: only remember paragraph of the old chapter, never overwrite active chapter!
                    viewModel.progress.saveChapterParagraphOnly(bookId, ch.id, currentParagraphIndex)
                } else {
                    val lines = ch.content.split("\n\n", "\n").filter { it.isNotBlank() }
                    val currentParaText = lines.getOrNull(currentParagraphIndex) ?: ""
                    viewModel.progress.autoSaveProgressAndBookmark(
                        bookId = bookId,
                        chapterId = ch.id,
                        paragraphIndex = currentParagraphIndex,
                        paragraphText = currentParaText
                    )
                }
                logReadingSession(ch, currentParagraphIndex, fallbackWords = 30)
            }
            if (viewModel.cloudSync.isEnabled && currentChapterId == ch?.id) {
                syncInBackground(context)
            }
        }
    }
}

/** Minutes left in the chapter at this reader's own reading speed. */
@Composable
internal fun rememberMinutesLeft(viewModel: MainViewModel, activeChapter: ChapterEntity?, lazyListState: LazyListState): Int {
    val activeParagraphs = remember(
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
    // Precompute suffix word counts ONCE per chapter so scrolling is O(1) with zero GC churn.
    val suffixWordCounts = remember(activeParagraphs) {
        val counts = IntArray(activeParagraphs.size + 1)
        var running = 0
        for (i in activeParagraphs.lastIndex downTo 0) {
            val s = activeParagraphs[i]
            var words = 0
            var inWord = false
            for (ch in s) {
                if (ch.isWhitespace()) {
                    inWord = false
                } else if (!inWord) {
                    inWord = true
                    words++
                }
            }
            running += words
            counts[i] = running
        }
        counts
    }
    val currentParagraphIndex by remember {
        derivedStateOf {
            val visibleIdx = lazyListState.firstVisibleItemIndex - READER_HEADER_ITEMS
            if (visibleIdx >= 0) visibleIdx else 0
        }
    }
    val userWpm = remember(viewModel.stats.totalReadingSeconds, viewModel.stats.totalWordsRead) {
        if (viewModel.stats.totalReadingSeconds >= 120 && viewModel.stats.totalWordsRead > 200) {
            ((viewModel.stats.totalWordsRead * 60) / viewModel.stats.totalReadingSeconds).toInt().coerceIn(120, 600)
        } else {
            240
        }
    }
    val remainingWords = suffixWordCounts[currentParagraphIndex.coerceIn(0, activeParagraphs.size)]
    return remember(remainingWords, userWpm) {
        if (remainingWords <= 0) 0
        else kotlin.math.ceil(remainingWords.toDouble() / userWpm.toDouble()).toInt().coerceAtLeast(1)
    }
}
