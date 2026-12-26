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
private class DrawerChapters(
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
                        imageVector = Icons.Default.Note,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp).padding(top = 2.dp),
                        tint = MaterialTheme.colorScheme.secondary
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

@Composable
private fun ChaptersHeader(
    state: ChapterDrawerState,
    chapters: List<ChapterEntity>,
    archivedChapters: List<ChapterEntity>,
    onOpenAddChapterDialog: () -> Unit,
    onOpenResequenceDialog: () -> Unit,
    onOpenAutoArchiveDialog: () -> Unit,
    onOpenRevisionHistory: () -> Unit
) = with(state) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (isMultiSelectMode) "Selected (${selectedChapters.size})" else "Chapters",
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
        )

        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (isMultiSelectMode) {
                IconButton(onClick = {
                    val currentList = if (chapterSubTab == 0) chapters else archivedChapters
                    if (selectedChapters.size == currentList.size) {
                        selectedChapters = emptySet()
                    } else {
                        selectedChapters = currentList.map { it.id }.toSet()
                    }
                }) {
                    Icon(
                        imageVector = if (selectedChapters.size == (if (chapterSubTab == 0) chapters.size else archivedChapters.size)) Icons.Default.SelectAll else Icons.Default.Checklist,
                        contentDescription = "Select All"
                    )
                }
                IconButton(onClick = {
                    isMultiSelectMode = false
                    selectedChapters = emptySet()
                }) {
                    Icon(imageVector = Icons.Default.Close, contentDescription = "Cancel Multi-select")
                }
            } else {
                // Select stays visible; the less used tools live in a menu so the row
                // never pushes buttons off the edge of the drawer.
                FilledTonalButton(
                    onClick = {
                        isMultiSelectMode = true
                        selectedChapters = emptySet()
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                ) {
                    Icon(imageVector = Icons.Default.Checklist, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Select", maxLines = 1, softWrap = false)
                }
                ChapterToolsMenu(state, onOpenAddChapterDialog, onOpenResequenceDialog, onOpenAutoArchiveDialog, onOpenRevisionHistory)
            }
        }
    }
}

@Composable
private fun ChapterToolsMenu(
    state: ChapterDrawerState,
    onOpenAddChapterDialog: () -> Unit,
    onOpenResequenceDialog: () -> Unit,
    onOpenAutoArchiveDialog: () -> Unit,
    onOpenRevisionHistory: () -> Unit
) = with(state) {
    Box {
        var toolsMenu by remember { mutableStateOf(false) }
        IconButton(onClick = { toolsMenu = true }) {
            Icon(imageVector = Icons.Default.MoreVert, contentDescription = "Chapter tools")
        }
        DropdownMenu(expanded = toolsMenu, onDismissRequest = { toolsMenu = false }) {
            DropdownMenuItem(
                text = { Text("Add a chapter") },
                leadingIcon = { Icon(Icons.Default.PostAdd, null) },
                onClick = { toolsMenu = false; onOpenAddChapterDialog() }
            )
            DropdownMenuItem(
                text = { Text("Re-number chapters") },
                leadingIcon = { Icon(Icons.Default.List, null) },
                onClick = { toolsMenu = false; onOpenResequenceDialog() }
            )
            DropdownMenuItem(
                text = { Text("Auto-hide settings") },
                leadingIcon = { Icon(Icons.Default.Settings, null) },
                onClick = { toolsMenu = false; onOpenAutoArchiveDialog() }
            )
            DropdownMenuItem(
                text = { Text("Undo & history") },
                leadingIcon = { Icon(Icons.Default.History, null) },
                onClick = { toolsMenu = false; onOpenRevisionHistory() }
            )
            DropdownMenuItem(
                text = { Text("Fix chapter order & numbering") },
                leadingIcon = { Icon(Icons.Default.FormatListNumbered, null) },
                onClick = { toolsMenu = false; showStructure = true }
            )
            DropdownMenuItem(
                text = { Text("Check chapter problems") },
                leadingIcon = { Icon(Icons.Default.FactCheck, null) },
                onClick = { toolsMenu = false; showQuality = true }
            )
            DropdownMenuItem(
                text = { Text("Remove duplicate chapters") },
                leadingIcon = { Icon(Icons.Default.CopyAll, null) },
                onClick = {
                    toolsMenu = false
                    scope.launch {
                        duplicateGroups = viewModel.chapterEdits.findDuplicates(bookId)
                        if (duplicateGroups.isEmpty()) {
                            android.widget.Toast.makeText(context, "No duplicate chapters found", android.widget.Toast.LENGTH_SHORT).show()
                        } else showDuplicates = true
                    }
                }
            )
            DropdownMenuItem(
                text = { Text("Group chapters") },
                leadingIcon = { Icon(Icons.Default.FolderSpecial, null) },
                onClick = { toolsMenu = false; showSubdivisionDialog = true }
            )
        }
    }
}

@Composable
private fun VisibilityTabs(
    state: ChapterDrawerState,
    chapters: List<ChapterEntity>,
    archivedChapters: List<ChapterEntity>
) = with(state) {
    TabRow(
        selectedTabIndex = chapterSubTab,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp)
    ) {
        Tab(
            selected = chapterSubTab == 0,
            onClick = { 
                chapterSubTab = 0 
                isMultiSelectMode = false
                selectedChapters = emptySet()
            },
            text = { Text("Active (${chapters.size})", fontSize = 14.sp) }
        )
        Tab(
            selected = chapterSubTab == 1,
            onClick = { 
                chapterSubTab = 1 
                isMultiSelectMode = false
                selectedChapters = emptySet()
            },
            text = { Text("Hidden (${archivedChapters.size})", fontSize = 14.sp) }
        )
    }
}

/** How chapters are grouped (as is, in batches, by volume), plus shortcuts for long lists. */
@Composable
private fun GroupingBar(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            onClick = { showSubdivisionDialog = true },
            shape = RoundedCornerShape(8.dp),
            color = when (subdivisionMode) {
                TocSubdivisionMode.AS_IS -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                TocSubdivisionMode.BATCH_CHAPTERS -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                TocSubdivisionMode.VOLUMES -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
            },
            border = BorderStroke(
                1.dp,
                when (subdivisionMode) {
                    TocSubdivisionMode.AS_IS -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    TocSubdivisionMode.BATCH_CHAPTERS -> MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
                    TocSubdivisionMode.VOLUMES -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)
                }
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = when (subdivisionMode) {
                        TocSubdivisionMode.AS_IS -> Icons.Default.FormatListNumbered
                        TocSubdivisionMode.BATCH_CHAPTERS -> Icons.Default.Layers
                        TocSubdivisionMode.VOLUMES -> Icons.Default.AutoStories
                    },
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = when (subdivisionMode) {
                        TocSubdivisionMode.AS_IS -> MaterialTheme.colorScheme.onSurfaceVariant
                        TocSubdivisionMode.BATCH_CHAPTERS -> MaterialTheme.colorScheme.primary
                        TocSubdivisionMode.VOLUMES -> MaterialTheme.colorScheme.tertiary
                    }
                )
                Text(
                    text = when (subdivisionMode) {
                        TocSubdivisionMode.AS_IS -> "Leave As Is"
                        TocSubdivisionMode.BATCH_CHAPTERS -> "Chapters (1–$batchSize)"
                        TocSubdivisionMode.VOLUMES -> "Volumes (${currentGroups.size})"
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = when (subdivisionMode) {
                        TocSubdivisionMode.AS_IS -> MaterialTheme.colorScheme.onSurface
                        TocSubdivisionMode.BATCH_CHAPTERS -> MaterialTheme.colorScheme.primary
                        TocSubdivisionMode.VOLUMES -> MaterialTheme.colorScheme.tertiary
                    }
                )
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = "Change division mode",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            GroupingButtons(state, list)
        }
    }
} }

@Composable
private fun GroupingButtons(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
    // 1-tap Jump to Current Chapter button (handy if browsing Ch. 1 or Ch. 1000)
    if (currentChapterObj != null) {
        FilledTonalButton(
            onClick = {
                if (chapterSubTab != 0 && !currentChapterObj.isArchived) {
                    chapterSubTab = 0
                }
                val targetIndex = list.revealCurrent(subdivisionMode)
                if (targetIndex >= 0) {
                    scope.launch {
                        chapterListState.animateScrollToItem((targetIndex - 2).coerceAtLeast(0))
                    }
                }
            },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.height(30.dp)
        ) {
            Icon(
                imageVector = Icons.Default.MyLocation,
                contentDescription = "Jump to current chapter",
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "Ch. ${currentChapterObj.chapterNumber}",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }
    }

    if (subdivisionMode != TocSubdivisionMode.AS_IS) {
        if (subdivisionMode == TocSubdivisionMode.VOLUMES) {
            IconButton(
                onClick = { showVolumeSplitsDialog = true },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Tune,
                    contentDescription = "Configure Volume Ranges",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        val allGroupsExpanded = currentGroups.isNotEmpty() && currentGroups.all { expandedGroupIds.contains(it.id) }
        TextButton(
            onClick = {
                expandedGroupIds = if (allGroupsExpanded) {
                    emptySet()
                } else {
                    currentGroups.map { it.id }.toSet()
                }
            },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Icon(
                imageVector = if (allGroupsExpanded) Icons.Default.UnfoldLess else Icons.Default.UnfoldMore,
                contentDescription = null,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(3.dp))
            Text(
                text = if (allGroupsExpanded) "Collapse" else "Expand",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
} }

@Composable
private fun QuickSelection(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
    // One-tap selections for the usual clean-ups: chapters already read, and empty
    // ones (listed but never downloaded, or blanked).
    val pool = if (chapterSubTab == 0) chapters else archivedChapters
    Text(
        "Tip: hold a chapter, then slide up or down to select everything in between.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            AssistChip(
                onClick = { selectedChapters = pool.filter { it.isRead }.map { it.id }.toSet() },
                label = { Text("Read (${pool.count { it.isRead }})", fontSize = 14.sp) }
            )
        }
        item {
            AssistChip(
                onClick = { selectedChapters = pool.filter { it.content.isBlank() }.map { it.id }.toSet() },
                label = { Text("Empty (${pool.count { it.content.isBlank() }})", fontSize = 14.sp) }
            )
        }
        item {
            AssistChip(
                onClick = { selectedChapters = pool.map { it.id }.toSet() },
                label = { Text("All", fontSize = 14.sp) }
            )
        }
        item {
            AssistChip(onClick = { selectedChapters = emptySet() }, label = { Text("None", fontSize = 14.sp) })
        }
    }
} }

@Composable
private fun BulkActionsBar(
    state: ChapterDrawerState,
    list: DrawerChapters,
    onConfirmDeleteChapters: (List<String>) -> Unit
) = with(state) { with(list) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (chapterSubTab == 0) {
                VisibleChapterActions(state, list)
            } else {
                // Restore in archived tab - has words
                TextButton(
                    onClick = {
                        viewModel.progress.updateChaptersArchiveStatus(selectedChapters.toList(), false)
                        isMultiSelectMode = false
                        selectedChapters = emptySet()
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(imageVector = Icons.Default.Unarchive, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("Restore", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
            }

            // Delete (Bin) - no words
            IconButton(
                onClick = {
                    val toDel = selectedChapters.toList()
                    isMultiSelectMode = false
                    selectedChapters = emptySet()
                    onConfirmDeleteChapters(toDel)
                },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "Delete",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
} }

/** What can be done with selected chapters that are not hidden. */
@Composable
private fun VisibleChapterActions(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
    // Tick (Mark Read) - no words
    IconButton(
        onClick = {
            viewModel.progress.updateChaptersReadStatus(selectedChapters.toList(), true)
            isMultiSelectMode = false
            selectedChapters = emptySet()
        },
        modifier = Modifier.size(36.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = "Mark Read",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
    }

    // Double tick with slash (Mark Unread) - no words
    IconButton(
        onClick = {
            viewModel.progress.updateChaptersReadStatus(selectedChapters.toList(), false)
            isMultiSelectMode = false
            selectedChapters = emptySet()
        },
        modifier = Modifier.size(36.dp)
    ) {
        Icon(
            imageVector = Icons.Default.RemoveDone,
            contentDescription = "Mark Unread",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
    }

    // Move Up
    IconButton(
        onClick = {
            viewModel.library.moveChaptersUp(bookId, selectedChapters.toList())
        },
        modifier = Modifier.size(36.dp)
    ) {
        Icon(
            imageVector = Icons.Default.KeyboardArrowUp,
            contentDescription = "Move Selected Up",
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(22.dp)
        )
    }

    // Move Down
    IconButton(
        onClick = {
            viewModel.library.moveChaptersDown(bookId, selectedChapters.toList())
        },
        modifier = Modifier.size(36.dp)
    ) {
        Icon(
            imageVector = Icons.Default.KeyboardArrowDown,
            contentDescription = "Move Selected Down",
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(22.dp)
        )
    }

    // Rescrape / Rescribe
    if (viewModel.rescrapingChapterId != null) {
        CircularProgressIndicator(
            modifier = Modifier
                .size(22.dp)
                .padding(2.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.primary
        )
    } else {
        IconButton(
            onClick = {
                val selList = chapters.filter { selectedChapters.contains(it.id) }
                viewModel.scraping.rescrapeBatchChapters(selList) { _, msg ->
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                    isMultiSelectMode = false
                    selectedChapters = emptySet()
                }
            },
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = "Rescrape Chapters",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }

    // Archive - has words
    TextButton(
        onClick = {
            viewModel.progress.updateChaptersArchiveStatus(selectedChapters.toList(), true)
            isMultiSelectMode = false
            selectedChapters = emptySet()
        },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Icon(imageVector = Icons.Default.Archive, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(3.dp))
        Text("Hide", fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
} }

@Composable
private fun TagFilterRow(state: ChapterDrawerState, chapters: List<ChapterEntity>) = with(state) {
    val allPresetTags = viewModel.chapterTags.getAllAvailableTags()
    val tagsInThisBook = allPresetTags.filter { tag ->
        chapters.any { viewModel.chapterTags.hasTag(it.id, tag.id) }
    }
    if (tagsInThisBook.isNotEmpty()) {
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            item {
                FilterChip(
                    selected = viewModel.chapterTags.activeTagFilter == null,
                    onClick = { viewModel.chapterTags.activeTagFilter = null },
                    label = { Text("All (${chapters.size})", fontSize = 14.sp) }
                )
            }
            items(tagsInThisBook) { tag ->
                val isSel = viewModel.chapterTags.activeTagFilter == tag.id
                val count = chapters.count { viewModel.chapterTags.hasTag(it.id, tag.id) }
                FilterChip(
                    selected = isSel,
                    onClick = {
                        viewModel.chapterTags.activeTagFilter = if (isSel) null else tag.id
                    },
                    leadingIcon = { Text(tag.icon, fontSize = 14.sp) },
                    label = { Text("${tag.name} ($count)", fontSize = 14.sp) }
                )
            }
        }
    }
}

@Composable
private fun ChapterList(
    state: ChapterDrawerState,
    list: DrawerChapters,
    onSelectChapter: (String) -> Unit
) = with(state) { with(list) {
    @Composable
    fun ChapterRow(ch: ChapterEntity, modifier: Modifier = Modifier) = ChapterDrawerRowItem(
        ch = ch,
        isCurrent = ch.id == currentChapterId,
        isSelected = selectedChapters.contains(ch.id),
        isMultiSelectMode = isMultiSelectMode,
        chapterSubTab = chapterSubTab,
        viewModel = viewModel,
        scope = scope,
        onSelectChapter = onSelectChapter,
        onTagChapter = { chapterForTagging = it },
        onToggleSelect = { isChecked ->
            selectedChapters = if (isChecked) selectedChapters + ch.id else selectedChapters - ch.id
        },
        modifier = modifier
    )

    if (activeListForTOC.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (chapterSubTab == 0) {
                    if (viewModel.chapterTags.activeTagFilter != null) "No chapters with this milestone tag."
                    else "No active chapters."
                } else "No archived chapters.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else {
        LazyColumn(
            state = chapterListState,
            modifier = Modifier
                .fillMaxSize()
                // In Select mode: hold a chapter, then slide to select everything you pass.
                .dragToSelect(
                    enabled = isMultiSelectMode,
                    listState = chapterListState,
                    orderedKeys = activeListForTOC.map { it.id },
                    selected = selectedChapters,
                    onSelectionChange = { selectedChapters = it }
                ),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            if (hiddenInPlace) {
                // Hidden chapters stay where they are in the list, folded into one row per
                // run ("3 hidden · Ch. 12–14"); tap to look inside and unhide any of them.
                hiddenSegments.forEach { seg ->
                    if (seg.size == 1 && !seg[0].isArchived) {
                        val ch = seg[0]
                        item(key = ch.id) {
                            ChapterRow(ch)
                        }
                    } else {
                        val runKey = "hidden_" + seg.first().id
                        item(key = runKey) {
                            HiddenRunRow(
                                run = seg,
                                expanded = expandedHiddenRuns.contains(runKey),
                                onToggle = {
                                    expandedHiddenRuns = if (expandedHiddenRuns.contains(runKey))
                                        expandedHiddenRuns - runKey else expandedHiddenRuns + runKey
                                },
                                onUnhide = { ids -> viewModel.progress.updateChaptersArchiveStatus(ids, false) },
                                // The reader skips hidden chapters, so opening one unhides it first.
                                onOpen = { id ->
                                    viewModel.progress.updateChaptersArchiveStatus(listOf(id), false)
                                    onSelectChapter(id)
                                }
                            )
                        }
                    }
                }
            } else if (subdivisionMode == TocSubdivisionMode.AS_IS) {
                items(activeListForTOC, key = { it.id }) { ch ->
                    ChapterRow(ch)
                }
            } else {
                currentGroups.forEach { group ->
                    val isExpanded = expandedGroupIds.contains(group.id)
                    item(key = "group_hdr_${group.id}") {
                        ChapterGroupHeader(
                            group = group,
                            isExpanded = isExpanded,
                            containsActiveChapter = group.chapters.any { it.id == currentChapterId },
                            isMultiSelectMode = isMultiSelectMode,
                            selectedChapters = selectedChapters,
                            onToggleExpand = {
                                expandedGroupIds = if (isExpanded) {
                                    expandedGroupIds - group.id
                                } else {
                                    expandedGroupIds + group.id
                                }
                            },
                            onToggleSelectGroup = { selectAll ->
                                val gIds = group.chapters.map { it.id }.toSet()
                                selectedChapters = if (selectAll) {
                                    selectedChapters + gIds
                                } else {
                                    selectedChapters - gIds
                                }
                            }
                        )
                    }

                    if (isExpanded) {
                        items(group.chapters, key = { it.id }) { ch ->
                            ChapterRow(ch, Modifier.padding(start = 12.dp))
                        }
                    }
                }
            }
        }
    }
} }

@Composable
private fun ChapterToolDialogs(state: ChapterDrawerState) = with(state) {
    if (showQuality) {
        val qualityBook by remember(bookId) { viewModel.novels.book(bookId) }.collectAsState(null)
        qualityBook?.let { ChapterQualityDialog(it) { showQuality = false } }
    }
    if (showStructure) ChapterStructureDialog(bookId, viewModel) { showStructure = false }
    if (showDuplicates) {
        val extras = duplicateGroups.sumOf { it.size - 1 }
        AlertDialog(
            onDismissRequest = { showDuplicates = false },
            title = { Text("Remove $extras duplicate chapter${if (extras == 1) "" else "s"}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "For each chapter saved twice, the copy you've read (or the older one) is kept and the " +
                            "others go to the Trash, where you can restore them.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    duplicateGroups.take(8).forEach { g ->
                        Text("• ${g.first().title} ×${g.size}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (duplicateGroups.size > 8) Text("…and ${duplicateGroups.size - 8} more", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showDuplicates = false
                    val groups = duplicateGroups
                    scope.launch {
                        viewModel.chapterEdits.removeDuplicates(groups)
                        android.widget.Toast.makeText(context, "Moved $extras duplicates to the Trash", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { showDuplicates = false }) { Text("Cancel") } }
        )
    }

    if (chapterForTagging != null) {
        ChapterTagDialog(
            chapter = chapterForTagging,
            tagManager = viewModel.chapterTags,
            onDismiss = { chapterForTagging = null }
        )
    }
}

@Composable
private fun GroupingDialogs(state: ChapterDrawerState, chapters: List<ChapterEntity>) = with(state) {
    if (showSubdivisionDialog) {
        SubdivisionModeDialog(
            currentMode = subdivisionMode,
            currentBatchSize = batchSize,
            onSelectMode = { newMode, newBatchSize ->
                subdivisionMode = newMode
                batchSize = newBatchSize
                viewModel.settings.setBookTocSubdivisionMode(bookId, newMode.code)
                viewModel.settings.setBookTocBatchSize(bookId, newBatchSize)
            },
            onOpenVolumeSplits = {
                showSubdivisionDialog = false
                showVolumeSplitsDialog = true
            },
            onDismiss = { showSubdivisionDialog = false }
        )
    }

    if (showVolumeSplitsDialog) {
        VolumeSplitsDialog(
            bookId = bookId,
            bookTitle = chapters.firstOrNull()?.title?.let { "Volume Setup" } ?: "Novel Volumes",
            chapters = chapters,
            initialSplits = customVolumeSplits,
            onSaveSplits = { newSplits ->
                customVolumeSplits = newSplits
                viewModel.settings.setBookCustomVolumeSplits(bookId, newSplits)
            },
            onDismiss = { showVolumeSplitsDialog = false }
        )
    }
}


@Composable
private fun ChapterGroupHeader(
    group: ChapterGroup,
    isExpanded: Boolean,
    containsActiveChapter: Boolean,
    isMultiSelectMode: Boolean,
    selectedChapters: Set<String>,
    onToggleExpand: () -> Unit,
    onToggleSelectGroup: (Boolean) -> Unit
) {
    val allGroupChaptersSelected = group.chapters.isNotEmpty() && group.chapters.all { selectedChapters.contains(it.id) }

    Surface(
        onClick = onToggleExpand,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (containsActiveChapter) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        },
        border = BorderStroke(
            1.dp,
            if (containsActiveChapter) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Drop-down chevron icon
                Icon(
                    imageVector = if (isExpanded) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowRight,
                    contentDescription = if (isExpanded) "Collapse ${group.title}" else "Expand ${group.title}",
                    tint = if (containsActiveChapter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )

                // Volume / Batch Icon
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .background(
                            if (containsActiveChapter) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                            RoundedCornerShape(8.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (group.volumeIndex != null) Icons.Default.AutoStories else Icons.Default.Layers,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (containsActiveChapter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = group.title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = if (containsActiveChapter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (containsActiveChapter) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.primary
                            ) {
                                Text(
                                    text = "READING",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 2.dp)
                    ) {
                        Text(
                            text = "${group.totalCount} ch",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "·",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (group.isAllRead) "✓ All read" else "${group.readCount}/${group.totalCount} read",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (group.isAllRead) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            fontWeight = if (group.isAllRead) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }

            // Right side: multi-select checkbox or chevron toggle
            if (isMultiSelectMode) {
                Checkbox(
                    checked = allGroupChaptersSelected,
                    onCheckedChange = { checked ->
                        onToggleSelectGroup(checked)
                    },
                    colors = CheckboxDefaults.colors(
                        checkedColor = MaterialTheme.colorScheme.primary
                    )
                )
            } else {
                IconButton(
                    onClick = onToggleExpand,
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (isExpanded) "Collapse" else "Expand",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ChapterDrawerRowItem(
    ch: ChapterEntity,
    isCurrent: Boolean,
    isSelected: Boolean,
    isMultiSelectMode: Boolean,
    chapterSubTab: Int,
    viewModel: MainViewModel,
    scope: kotlinx.coroutines.CoroutineScope,
    onSelectChapter: (String) -> Unit,
    onTagChapter: (ChapterEntity) -> Unit,
    onToggleSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    NavigationDrawerItem(
        label = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isMultiSelectMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { onToggleSelect(it) },
                        colors = CheckboxDefaults.colors(
                            checkedColor = MaterialTheme.colorScheme.primary
                        )
                    )
                } else {
                    if (chapterSubTab == 0) {
                        Icon(
                            imageVector = if (ch.isRead) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                            contentDescription = if (ch.isRead) "Read" else "Unread",
                            tint = if (ch.isRead) MaterialTheme.colorScheme.primary.copy(alpha = 0.8f) 
                                   else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.size(20.dp).clickable {
                                viewModel.progress.updateChaptersReadStatus(listOf(ch.id), !ch.isRead)
                            }
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Archive,
                            contentDescription = "Archived",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.size(20.dp).clickable {
                                viewModel.progress.updateChaptersArchiveStatus(listOf(ch.id), false)
                            }
                        )
                    }
                }
                
                val isStub = ch.content.isBlank()
                val chTags = viewModel.chapterTags.getTagsForChapter(ch.id)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .pointerInput(isMultiSelectMode, isSelected, ch.id) {
                            detectTapGestures(
                                onLongPress = {
                                    if (!isMultiSelectMode) {
                                        onToggleSelect(true)
                                    }
                                },
                                onTap = {
                                    if (isMultiSelectMode) {
                                        onToggleSelect(!isSelected)
                                    } else {
                                        onSelectChapter(ch.id)
                                    }
                                }
                            )
                        }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = com.example.viewmodel.ChapterNumbering.label(androidx.compose.ui.platform.LocalContext.current, ch),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                            color = if (isCurrent) MaterialTheme.colorScheme.primary
                                    else if (isStub) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                    else if (ch.isRead) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isCurrent) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.primary
                            ) {
                                Text(
                                    text = "NOW",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    if (chTags.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(top = 2.dp)
                        ) {
                            chTags.forEach { tag ->
                                val tagColor = Color(tag.colorHex)
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = tagColor.copy(alpha = 0.18f)
                                ) {
                                    Text(
                                        text = "${tag.icon} ${tag.name}",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tagColor,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (isStub && !isMultiSelectMode) {
                    IconButton(
                        onClick = {
                            scope.launch {
                                viewModel.scraping.downloadSingleChapter(ch)
                            }
                        },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudDownload,
                            contentDescription = "Download Chapter",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        )
                    }
                }

                if (!isMultiSelectMode) {
                    IconButton(
                        onClick = { onTagChapter(ch) },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Label,
                            contentDescription = "Tag Chapter",
                            modifier = Modifier.size(18.dp),
                            tint = if (chTags.isNotEmpty()) Color(chTags.first().colorHex) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                    }
                }
            }
        },
        selected = !isMultiSelectMode && isCurrent,
        onClick = {
            if (isMultiSelectMode) {
                onToggleSelect(!isSelected)
            } else {
                onSelectChapter(ch.id)
            }
        },
        modifier = modifier.then(Modifier.padding(horizontal = 12.dp, vertical = 2.dp))
    )
}

/**
 * Splits the book into display segments in chapter order: a visible chapter on its own, or a run
 * of consecutive hidden chapters together.
 */
internal fun hiddenRunSegments(visible: List<ChapterEntity>, hidden: List<ChapterEntity>): List<List<ChapterEntity>> {
    val all = (visible + hidden).sortedWith(compareBy({ it.chapterNumber }, { it.id }))
    val out = mutableListOf<MutableList<ChapterEntity>>()
    for (ch in all) {
        val last = out.lastOrNull()
        if (ch.isArchived && last != null && last.first().isArchived) last += ch
        else out += mutableListOf(ch)
    }
    return out
}

/**
 * Computes the exact LazyColumn item index of [currentChapterId] across all TOC display modes
 * (flat list, folded hidden-run segments, and grouped batch/volume sections) so opening the
 * Chapter Index always lands on the chapter currently being read instead of Chapter 1.
 */
internal fun findCurrentChapterLazyIndex(
    currentChapterId: String,
    subdivisionMode: TocSubdivisionMode,
    hiddenInPlace: Boolean,
    hiddenSegments: List<List<ChapterEntity>>,
    flatList: List<ChapterEntity>,
    groups: List<ChapterGroup>,
    expandedGroupIds: Set<String>
): Int {
    if (currentChapterId.isBlank()) return -1
    if (hiddenInPlace) {
        return hiddenSegments.indexOfFirst { seg -> seg.any { it.id == currentChapterId } }
    }
    if (subdivisionMode == TocSubdivisionMode.AS_IS) {
        return flatList.indexOfFirst { it.id == currentChapterId }
    }
    var itemIndex = 0
    for (group in groups) {
        val headerIndex = itemIndex
        itemIndex++ // group header row
        if (group.id in expandedGroupIds) {
            val offsetInGroup = group.chapters.indexOfFirst { it.id == currentChapterId }
            if (offsetInGroup >= 0) {
                return itemIndex + offsetInGroup
            }
            itemIndex += group.chapters.size
        } else if (group.chapters.any { it.id == currentChapterId }) {
            return headerIndex
        }
    }
    return -1
}

@Composable
private fun HiddenRunRow(
    run: List<ChapterEntity>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onUnhide: (List<String>) -> Unit,
    onOpen: (String) -> Unit
) {
    val range = if (run.size == 1) "Ch. ${run.first().chapterNumber}"
    else "Ch. ${run.first().chapterNumber}–${run.last().chapterNumber}"
    Surface(
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.VisibilityOff,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${run.size} hidden · $range",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onUnhide(run.map { it.id }) }) {
                    Text(if (run.size == 1) "Unhide" else "Unhide all", maxLines = 1, softWrap = false)
                }
            }
            if (expanded) {
                run.forEach { ch ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { onOpen(ch.id) }, modifier = Modifier.weight(1f)) {
                            Text(
                                ch.title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        TextButton(onClick = { onUnhide(listOf(ch.id)) }) { Text("Unhide", maxLines = 1, softWrap = false) }
                    }
                }
            }
        }
    }
}
