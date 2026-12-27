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
internal fun ChapterList(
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
        val numbers = remember(activeListForTOC) { activeListForTOC.associate { it.id to it.chapterNumber } }
        FastScrollBox(
            listState = chapterListState,
            label = { key -> numbers[key]?.let { "Ch. $it" } },
            backLabel = currentChapterObj?.takeIf { it.id in numbers }?.let { "Back to Ch. ${it.chapterNumber}" },
            backKey = currentChapterId,
            onBack = {
                val row = revealCurrent(subdivisionMode)
                if (row >= 0) scope.launch { chapterListState.scrollToItem((row - 2).coerceAtLeast(0)) }
            }
        ) { LazyColumn(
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
        } }
    }
} }

@Composable
internal fun ChapterToolDialogs(state: ChapterDrawerState) = with(state) {
    if (showQuality) {
        val qualityBook by remember(bookId) { viewModel.novels.book(bookId) }.collectAsState(null)
        qualityBook?.let { ChapterQualityDialog(it, viewModel) { showQuality = false } }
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
internal fun GroupingDialogs(state: ChapterDrawerState, chapters: List<ChapterEntity>) = with(state) {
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
                    imageVector = if (isExpanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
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
                            imageVector = Icons.AutoMirrored.Filled.Label,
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
