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

@Composable
internal fun ChaptersHeader(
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
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.List, null) },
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
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.FactCheck, null) },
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
internal fun VisibilityTabs(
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
internal fun GroupingBar(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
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
internal fun QuickSelection(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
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
internal fun BulkActionsBar(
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
internal fun VisibleChapterActions(state: ChapterDrawerState, list: DrawerChapters) = with(state) { with(list) {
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
internal fun TagFilterRow(state: ChapterDrawerState, chapters: List<ChapterEntity>) = with(state) {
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

