package com.example.ui.components

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.viewmodel.MainViewModel
import com.example.util.ChapterGroup
import com.example.util.ChapterSubdivisionHelper
import com.example.util.TocSubdivisionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The reader's side panel: the chapter list (visible and hidden) and the bookmarks. */
@Composable
fun ReaderDrawerContent(
    bookId: String,
    currentChapterId: String,
    chapters: List<ChapterEntity>,
    archivedChapters: List<ChapterEntity>,
    bookmarks: List<BookmarkEntity>,
    viewModel: MainViewModel,
    context: Context,
    isDrawerOpen: Boolean = true,
    onSelectChapter: (String) -> Unit,
    onOpenAddChapterDialog: () -> Unit,
    onOpenResequenceDialog: () -> Unit,
    onOpenAutoArchiveDialog: () -> Unit,
    onConfirmDeleteChapters: (List<String>) -> Unit,
    onOpenRevisionHistory: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val state = remember(bookId) { ChapterDrawerState(bookId, viewModel, context, scope, listState) }

    ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surface) {
        Spacer(modifier = Modifier.height(12.dp))
        TabRow(
            selectedTabIndex = state.drawerTabSelected,
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.primary
        ) {
            listOf("Chapters", "Bookmarks").forEachIndexed { index, title ->
                Tab(
                    selected = state.drawerTabSelected == index,
                    onClick = { state.drawerTabSelected = index },
                    text = { Text(title, fontWeight = FontWeight.Bold) }
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        if (state.drawerTabSelected == 1) {
            BookmarkList(bookmarks, chapters, state, onSelectChapter)
        } else {
            ChaptersHeader(
                state, chapters, archivedChapters,
                onOpenAddChapterDialog, onOpenResequenceDialog, onOpenAutoArchiveDialog, onOpenRevisionHistory
            )
            VisibilityTabs(state, chapters, archivedChapters)
            Spacer(modifier = Modifier.height(4.dp))

            val list = rememberDrawerChapters(state, chapters, archivedChapters, currentChapterId)
            KeepCurrentChapterInView(state, list, isDrawerOpen)
            GroupingBar(state, list)
            if (state.isMultiSelectMode) {
                QuickSelection(state, list)
                if (state.selectedChapters.isNotEmpty()) BulkActionsBar(state, list, onConfirmDeleteChapters)
            }
            HorizontalDivider()
            if (state.chapterSubTab == 0) TagFilterRow(state, chapters)
            ChapterList(state, list, onSelectChapter)
        }
    }

    ChapterToolDialogs(state)
    GroupingDialogs(state, chapters)
}

/** What the panel remembers while the reader is open: tabs, selection, grouping and open dialogs. */
@Stable
internal class ChapterDrawerState(
    val bookId: String,
    val viewModel: MainViewModel,
    val context: Context,
    val scope: CoroutineScope,
    val chapterListState: LazyListState
) {
    var drawerTabSelected by mutableIntStateOf(0) // 0 = Chapters, 1 = Bookmarks
    var chapterSubTab by mutableIntStateOf(0) // 0 = Active, 1 = Hidden

    var isMultiSelectMode by mutableStateOf(false)
    var selectedChapters by mutableStateOf(setOf<String>())
    var expandedHiddenRuns by mutableStateOf(setOf<String>())

    var subdivisionMode by mutableStateOf(TocSubdivisionMode.fromCode(viewModel.settings.getBookTocSubdivisionMode(bookId)))
    var batchSize by mutableIntStateOf(viewModel.settings.getBookTocBatchSize(bookId))
    var customVolumeSplits by mutableStateOf(viewModel.settings.getBookCustomVolumeSplits(bookId))

    var chapterForTagging by mutableStateOf<ChapterEntity?>(null)
    var duplicateGroups by mutableStateOf<List<List<ChapterEntity>>>(emptyList())
    var showDuplicates by mutableStateOf(false)
    var showStructure by mutableStateOf(false)
    var showQuality by mutableStateOf(false)
    var showSubdivisionDialog by mutableStateOf(false)
    var showVolumeSplitsDialog by mutableStateOf(false)
}

/** The chapters as the panel shows them right now: filtered by tag, grouped, hidden ones in place. */
internal class DrawerChapters(
    val chapters: List<ChapterEntity>,
    val archivedChapters: List<ChapterEntity>,
    val currentChapterId: String,
    val currentChapterObj: ChapterEntity?,
    val activeListForTOC: List<ChapterEntity>,
    val currentGroups: List<ChapterGroup>,
    val hiddenInPlace: Boolean,
    val hiddenSegments: List<List<ChapterEntity>>,
    expanded: MutableState<Set<String>>
) {
    var expandedGroupIds by expanded

    /** Opens the current chapter's group if needed; returns the chapter's row, or -1 when it isn't listed. */
    fun revealCurrent(subdivisionMode: TocSubdivisionMode): Int {
        var effectiveExpanded = expandedGroupIds
        if (subdivisionMode != TocSubdivisionMode.AS_IS) {
            val activeGroupId = ChapterSubdivisionHelper.findGroupIdForChapter(currentGroups, currentChapterId)
            if (activeGroupId != null && activeGroupId !in effectiveExpanded) {
                effectiveExpanded = effectiveExpanded + activeGroupId
                expandedGroupIds = effectiveExpanded
            }
        }
        return findCurrentChapterLazyIndex(
            currentChapterId = currentChapterId,
            subdivisionMode = subdivisionMode,
            hiddenInPlace = hiddenInPlace,
            hiddenSegments = hiddenSegments,
            flatList = activeListForTOC,
            groups = currentGroups,
            expandedGroupIds = effectiveExpanded
        )
    }
}

@Composable
private fun rememberDrawerChapters(
    state: ChapterDrawerState,
    chapters: List<ChapterEntity>,
    archivedChapters: List<ChapterEntity>,
    currentChapterId: String
): DrawerChapters = with(state) {
    val activeListForTOC = if (chapterSubTab == 0) {
        val activeFilter = viewModel.chapterTags.activeTagFilter
        if (activeFilter != null) {
            chapters.filter { viewModel.chapterTags.hasTag(it.id, activeFilter) }
        } else chapters
    } else archivedChapters

    val currentGroups = remember(activeListForTOC, subdivisionMode, batchSize, customVolumeSplits) {
        ChapterSubdivisionHelper.subdivideChapters(
            chapters = activeListForTOC,
            mode = subdivisionMode,
            batchSize = batchSize,
            customVolumeSplits = customVolumeSplits
        )
    }

    val expanded = remember(bookId, subdivisionMode, chapterSubTab) {
        val initial = mutableSetOf<String>()
        val activeGroupId = ChapterSubdivisionHelper.findGroupIdForChapter(currentGroups, currentChapterId)
        if (activeGroupId != null) {
            initial.add(activeGroupId)
        } else if (currentGroups.isNotEmpty()) {
            initial.add(currentGroups.first().id)
        }
        mutableStateOf(initial.toSet())
    }

    val hiddenInPlace = subdivisionMode == TocSubdivisionMode.AS_IS && chapterSubTab == 0 &&
        viewModel.chapterTags.activeTagFilter == null && archivedChapters.isNotEmpty()
    val hiddenSegments = remember(chapters, archivedChapters, hiddenInPlace) {
        if (hiddenInPlace) hiddenRunSegments(chapters, archivedChapters) else emptyList()
    }
    val currentChapterObj = remember(chapters, archivedChapters, currentChapterId) {
        chapters.find { it.id == currentChapterId } ?: archivedChapters.find { it.id == currentChapterId }
    }
    DrawerChapters(
        chapters, archivedChapters, currentChapterId, currentChapterObj, activeListForTOC,
        currentGroups, hiddenInPlace, hiddenSegments, expanded
    )
}

/**
 * Whenever the chapter menu opens (or the active chapter / grouping changes), keep the active
 * chapter's group expanded and scroll directly to it instead of resetting to Ch. 1.
 */
@Composable
private fun KeepCurrentChapterInView(state: ChapterDrawerState, list: DrawerChapters, isDrawerOpen: Boolean) {
    LaunchedEffect(isDrawerOpen, list.currentChapterId, state.subdivisionMode, state.chapterSubTab, list.activeListForTOC.size) {
        if (!isDrawerOpen || list.currentChapterId.isBlank() || list.activeListForTOC.isEmpty()) return@LaunchedEffect
        val targetIndex = list.revealCurrent(state.subdivisionMode)
        if (targetIndex >= 0) state.chapterListState.scrollToItem((targetIndex - 2).coerceAtLeast(0))
    }
}

@Composable
private fun BookmarkList(
    bookmarks: List<BookmarkEntity>,
    chapters: List<ChapterEntity>,
    state: ChapterDrawerState,
    onSelectChapter: (String) -> Unit
) = run {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (bookmarks.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No saved bookmarks or highlights in this book yet.\nLong-press any paragraph to bookmark or add notes!",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        } else {
            items(bookmarks) { b ->
                BookmarkCard(b, chapters, state, onSelectChapter)
            }
        }
    }
}

@Composable
private fun BookmarkCard(
    b: BookmarkEntity,
    chapters: List<ChapterEntity>,
    state: ChapterDrawerState,
    onSelectChapter: (String) -> Unit
) = with(state) {
    val chName = chapters.find { it.id == b.chapterId }?.title ?: "Unknown Chapter"
    val formattedTime = remember(b.timestamp) {
        if (b.timestamp > 0) {
            val sdf = SimpleDateFormat("h:mm a · MMM d", Locale.getDefault())
            sdf.format(Date(b.timestamp))
        } else {
            ""
        }
    }
    Card(
        onClick = {
            onSelectChapter(b.chapterId)
        },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.2f)
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.3f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = chName,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.tertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (formattedTime.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(top = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AccessTime,
                                contentDescription = "Created Time",
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.8f)
                            )
                            Text(
                                text = formattedTime,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            viewModel.novels.deleteBookmark(b.id)
                        }
                    },
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Delete Bookmark",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
            Text(
                text = b.text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (b.note.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Note,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp).padding(top = 2.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = b.note,
                        style = MaterialTheme.typography.bodySmall.copy(fontStyle = androidx.compose.ui.text.font.FontStyle.Italic),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

