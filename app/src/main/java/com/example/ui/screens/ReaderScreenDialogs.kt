package com.example.ui.screens

import android.content.Context
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.font.FontWeight
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.ui.components.*

/** Which of the reader's dialogs are open, and what they are about. */
@Stable
internal class ReaderDialogState {
    var showSettingsDialog by mutableStateOf(false)
    var showFindReplaceDialog by mutableStateOf(false)
    var showAutoArchiveSettingDialog by mutableStateOf(false)
    var showAddSingleChapterDialog by mutableStateOf(false)
    var showResequenceDialog by mutableStateOf(false)
    var showBookmarkDialog by mutableStateOf(false)
    var selectedParaIndexForBookmark by mutableStateOf<Int?>(null)
    var selectedParaTextForBookmark by mutableStateOf("")
    var showDeleteChaptersConfirmDialog by mutableStateOf(false)
    var chaptersToDelete by mutableStateOf(emptyList<String>())
    var showStatsDialog by mutableStateOf(false)
    var showRsvpModal by mutableStateOf(false)
    var showTextRulesDialog by mutableStateOf(false)
    var showSourceMigrationDialog by mutableStateOf(false)
    var showTapZonesDialog by mutableStateOf(false)
    var showTagDialogForChapter by mutableStateOf<ChapterEntity?>(null)
    var showRevisionHistoryDialog by mutableStateOf(false)
    var showSummaryDialog by mutableStateOf(false)
    var showListeningHistory by mutableStateOf(false)
    var showTermTrackerDialog by mutableStateOf(false)
    var termTrackerInitialQuery by mutableStateOf("")
    var termTrackerCandidates by mutableStateOf<List<String>>(emptyList())

    fun openTermTracker(query: String = "", candidates: List<String> = emptyList()) {
        termTrackerInitialQuery = query
        termTrackerCandidates = candidates
        showTermTrackerDialog = true
    }
}

/** Everything the reader can open on top of the text. */
@Composable
internal fun ReaderDialogHost(
    dialogs: ReaderDialogState,
    reader: ReaderState,
    context: Context,
    bookState: BookEntity?,
    chapters: List<ChapterEntity>,
    bookmarks: List<BookmarkEntity>,
    activeChapter: ChapterEntity?,
    onBack: () -> Unit
) {
    ReadingDialogs(dialogs, reader, context, bookState, bookmarks, activeChapter)
    NovelDialogs(dialogs, reader, context, bookState, chapters, activeChapter, onBack)
}

@Composable
private fun ReadingDialogs(
    dialogs: ReaderDialogState,
    reader: ReaderState,
    context: Context,
    bookState: BookEntity?,
    bookmarks: List<BookmarkEntity>,
    activeChapter: ChapterEntity?
) = with(dialogs) { with(reader) {
    if (showSummaryDialog && bookState != null) {
        NovelSummaryDialog(
            book = bookState!!,
            chapter = activeChapter,
            viewModel = viewModel,
            onDismiss = { showSummaryDialog = false }
        )
    }
    if (showListeningHistory) {
        ListeningHistorySheet(
            viewModel = viewModel,
            onJump = { spot ->
                showListeningHistory = false
                if (spot.bookId == bookId) {
                    navigateToChapter(spot.chapterId, spot.paragraphIndex)
                }
                viewModel.tts.jumpToSpot(spot)
            },
            onDismiss = { showListeningHistory = false }
        )
    }
    if (showSettingsDialog) {
        ReaderSettingsDialog(
            viewModel = viewModel,
            bookId = reader.bookId,
            context = context,
            onDismiss = { showSettingsDialog = false },
            onOpenTextRules = { showTextRulesDialog = true },
            onOpenTapZones = { showTapZonesDialog = true }
        )
    }

    if (showFindReplaceDialog) {
        FindReplaceDialog(
            bookId = bookId,
            viewModel = viewModel,
            onDismiss = { showFindReplaceDialog = false }
        )
    }

    if (showBookmarkDialog && selectedParaIndexForBookmark != null) {
        val existingBookmark = bookmarks.find {
            it.chapterId == currentChapterId && it.paragraphIndex == selectedParaIndexForBookmark
        }
        ParagraphBookmarkActionDialog(
            bookId = bookId,
            currentChapterId = currentChapterId,
            activeChapter = activeChapter,
            bookState = bookState,
            paragraphIndex = selectedParaIndexForBookmark!!,
            paragraphText = selectedParaTextForBookmark,
            existingBookmark = existingBookmark,
            viewModel = viewModel,
            context = context,
            onScrollToParagraph = { pIdx ->
                reader.scrollToParagraph(pIdx)
            },
            onTrackTerm = { term, candidates ->
                openTermTracker(term, candidates)
            },
            onDismiss = { showBookmarkDialog = false }
        )
    }

    if (showTermTrackerDialog) {
        TermTrackerDialog(
            bookId = bookId,
            bookTitle = bookState?.title ?: "Novel",
            initialQuery = termTrackerInitialQuery,
            initialCandidates = termTrackerCandidates,
            viewModel = viewModel,
            context = context,
            onJumpToChapter = { targetChapterId, targetPara ->
                navigateToChapter(targetChapterId, targetPara)
            },
            onDismiss = { showTermTrackerDialog = false }
        )
    }
} }

@Composable
private fun NovelDialogs(
    dialogs: ReaderDialogState,
    reader: ReaderState,
    context: Context,
    bookState: BookEntity?,
    chapters: List<ChapterEntity>,
    activeChapter: ChapterEntity?,
    onBack: () -> Unit
) = with(dialogs) { with(reader) {
    if (showAddSingleChapterDialog) {
        AddSingleChapterDialog(
            bookId = bookId,
            chapters = chapters,
            viewModel = viewModel,
            context = context,
            onDismiss = { showAddSingleChapterDialog = false }
        )
    }

    if (showResequenceDialog) {
        ResequenceChaptersDialog(
            bookId = bookId,
            viewModel = viewModel,
            context = context,
            onDismiss = { showResequenceDialog = false }
        )
    }

    if (showAutoArchiveSettingDialog && bookState != null) {
        AutoArchiveSettingsDialog(
            book = bookState!!,
            viewModel = viewModel,
            context = context,
            onDismiss = { showAutoArchiveSettingDialog = false }
        )
    }

    if (showDeleteChaptersConfirmDialog && chaptersToDelete.isNotEmpty()) {
        DeleteChaptersDialog(dialogs, chapters, reader, onBack)
    }

    if (showStatsDialog && viewModel.settings.enableReadingStats) {
        ReadingStatsDialog(
            viewModel = viewModel,
            onDismiss = { showStatsDialog = false }
        )
    }

    if (showRsvpModal && viewModel.settings.enableRsvpSpeedReading) {
        SpeedReader(dialogs, activeChapter, reader)
    }

    if (showTextRulesDialog && viewModel.settings.enableAutoApplyTextRules) {
        TextReplacementDialog(
            bookId = bookId,
            viewModel = viewModel,
            onDismiss = { showTextRulesDialog = false }
        )
    }

    if (showTapZonesDialog && viewModel.settings.enableTapZonesCustomization) {
        TapZonesConfigDialog(
            viewModel = viewModel,
            onDismiss = { showTapZonesDialog = false }
        )
    }

    if (showSourceMigrationDialog && viewModel.settings.enableSourceMigration && bookState != null) {
        SourceMigrationDialog(
            book = bookState!!,
            viewModel = viewModel,
            onDismiss = { showSourceMigrationDialog = false }
        )
    }

    if (showTagDialogForChapter != null) {
        ChapterTagDialog(
            chapter = showTagDialogForChapter,
            tagManager = viewModel.chapterTags,
            onDismiss = { showTagDialogForChapter = null }
        )
    }

    if (showRevisionHistoryDialog) {
        ChapterRevisionHistoryDialog(
            bookId = bookId,
            activeChapter = activeChapter,
            viewModel = viewModel,
            context = context,
            onDismiss = { showRevisionHistoryDialog = false }
        )
    }
} }

@Composable
private fun DeleteChaptersDialog(
    dialogs: ReaderDialogState,
    chapters: List<ChapterEntity>,
    reader: ReaderState,
    onBack: () -> Unit
) = with(dialogs) { with(reader) {
    val context = androidx.compose.ui.platform.LocalContext.current
    AlertDialog(
        onDismissRequest = {
            showDeleteChaptersConfirmDialog = false
            chaptersToDelete = emptyList()
        },
        title = { Text("Delete Chapters?", fontWeight = FontWeight.Bold) },
        text = {
            val count = chaptersToDelete.size
            Text("Are you sure you want to delete ${if (count == 1) "this chapter" else "$count selected chapters"}? This action is permanent and cannot be undone.")
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val toDelete = chaptersToDelete.toSet() // the list is cleared before the callback
                    val currentActiveChapterIsDeleted = currentChapterId in toDelete
                    val currentIdx = chapters.indexOfFirst { it.id == currentChapterId }
                    // Land on the nearest surviving chapter: the next one, else the previous one.
                    val neighbour = (chapters.drop(currentIdx + 1) + chapters.take(maxOf(currentIdx, 0)).reversed())
                        .firstOrNull { it.id !in toDelete }
                    viewModel.progress.deleteChapters(bookId, toDelete.toList()) { msg ->
                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                        if (currentActiveChapterIsDeleted) {
                            if (neighbour != null) currentChapterId = neighbour.id else onBack()
                        }
                    }
                    showDeleteChaptersConfirmDialog = false
                    chaptersToDelete = emptyList()
                },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                Text("Delete", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = {
                showDeleteChaptersConfirmDialog = false
                chaptersToDelete = emptyList()
            }) {
                Text("Cancel")
            }
        }
    )
} }

@Composable
private fun SpeedReader(dialogs: ReaderDialogState, activeChapter: ChapterEntity?, reader: ReaderState) = with(dialogs) { with(reader) {
    val chapterWords = remember(activeChapter?.content) {
        activeChapter?.content ?: ""
    }
    val approxWordStart = remember(lazyListState.firstVisibleItemIndex) {
        val pIdx = (lazyListState.firstVisibleItemIndex - READER_HEADER_ITEMS).coerceAtLeast(0)
        (pIdx * 40).coerceAtLeast(0)
    }
    RsvpSpeedReaderModal(
        chapterTitle = activeChapter?.title ?: "Chapter",
        rawText = chapterWords,
        initialWordIndex = approxWordStart,
        viewModel = viewModel,
        onDismiss = { lastWordIdx ->
            val lines = (activeChapter?.content ?: "").split("\n\n", "\n").filter { it.isNotBlank() }
            val approxPara = if (lines.isNotEmpty()) {
                (lastWordIdx / 40).coerceIn(0, lines.size - 1)
            } else 0
            scrollToParagraph(approxPara)
            showRsvpModal = false
        }
    )
} }
