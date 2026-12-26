package com.example.ui.components

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.launch

@Composable
fun AutoArchiveSettingsDialog(
    book: BookEntity,
    viewModel: MainViewModel,
    context: Context,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val currentHours = book.autoArchiveHours

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Auto-Archive Settings", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "After chapters stay in \"Read\" status for the selected duration, they will automatically be moved to the Archive. This helps keep your Chapter List clean!",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                
                val options = listOf(
                    0 to "Never (Disable)",
                    1 to "1 Hour",
                    2 to "2 Hours",
                    3 to "3 Hours",
                    5 to "5 Hours",
                    10 to "10 Hours",
                    24 to "1 Day"
                )
                
                options.forEach { (hours, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                scope.launch {
                                    viewModel.novels.setAutoArchiveHours(book.id, hours)
                                    onDismiss()
                                    android.widget.Toast.makeText(context, "Auto-archive set to $label", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                            .padding(vertical = 12.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        RadioButton(
                            selected = currentHours == hours,
                            onClick = null
                        )
                        Text(text = label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
fun AddSingleChapterDialog(
    bookId: String,
    chapters: List<ChapterEntity>,
    viewModel: MainViewModel,
    context: Context,
    onDismiss: () -> Unit
) {
    val sortedActiveChs = remember(chapters) { chapters.sortedBy { it.chapterNumber } }
    var isDropdownExpanded by remember { mutableStateOf(false) }
    var addChTitle by remember { mutableStateOf("") }
    var addChContent by remember { mutableStateOf("") }
    var addChNumberStr by remember { mutableStateOf("") }
    var addChInsertPosition by remember { mutableIntStateOf(-1) } // -1 = end, 0 = beginning, >0 = after that index

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.PostAdd, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Add Single Chapter", fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = addChTitle,
                    onValueChange = { addChTitle = it },
                    label = { Text("Chapter Title") },
                    placeholder = { Text("e.g. Chapter 4.5: Extra Story") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )

                // Position selection
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = when (addChInsertPosition) {
                            -1 -> "At the very end"
                            0 -> "At the very beginning"
                            else -> {
                                val targetCh = sortedActiveChs.getOrNull(addChInsertPosition - 1)
                                if (targetCh != null) "After: ${targetCh.title}" else "At the very end"
                            }
                        },
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Insert Position") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            IconButton(onClick = { isDropdownExpanded = true }) {
                                Icon(Icons.Default.ArrowDropDown, contentDescription = "Select Position")
                            }
                        }
                    )
                    DropdownMenu(
                        expanded = isDropdownExpanded,
                        onDismissRequest = { isDropdownExpanded = false },
                        modifier = Modifier.fillMaxWidth(0.9f).heightIn(max = 250.dp)
                    ) {
                        DropdownMenuItem(
                            text = { Text("At the very beginning (Chapter 1)") },
                            onClick = {
                                addChInsertPosition = 0
                                addChNumberStr = "1"
                                isDropdownExpanded = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("At the very end") },
                            onClick = {
                                addChInsertPosition = -1
                                val nextNum = (sortedActiveChs.lastOrNull()?.chapterNumber ?: 0) + 1
                                addChNumberStr = nextNum.toString()
                                isDropdownExpanded = false
                            }
                        )
                        sortedActiveChs.forEachIndexed { idx, ch ->
                            DropdownMenuItem(
                                text = { Text("After: ${ch.title} (No. ${ch.chapterNumber})") },
                                onClick = {
                                    addChInsertPosition = idx + 1 // 1-based offset
                                    addChNumberStr = (ch.chapterNumber + 1).toString()
                                    isDropdownExpanded = false
                                }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = addChNumberStr,
                    onValueChange = { addChNumberStr = it },
                    label = { Text("Assign Chapter Number") },
                    placeholder = { Text("e.g. 5") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    )
                )

                OutlinedTextField(
                    value = addChContent,
                    onValueChange = { addChContent = it },
                    label = { Text("Chapter Content") },
                    placeholder = { Text("Paste chapter text here...") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    minLines = 5,
                    maxLines = 10
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val num = addChNumberStr.toIntOrNull() ?: ((sortedActiveChs.lastOrNull()?.chapterNumber ?: 0) + 1)
                    viewModel.library.addSingleChapter(
                        bookId = bookId,
                        title = addChTitle.ifBlank { "Chapter $num" },
                        chapterNumber = num,
                        content = addChContent,
                        onComplete = {
                            onDismiss()
                            android.widget.Toast.makeText(context, "Chapter added successfully!", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            ) {
                Text("Add Chapter")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun ResequenceChaptersDialog(
    bookId: String,
    viewModel: MainViewModel,
    context: Context,
    onDismiss: () -> Unit
) {
    var resequencePrefix by remember { mutableStateOf("Chapter") }
    var resequenceStartNumberStr by remember { mutableStateOf("1") }

    val startNum = resequenceStartNumberStr.toIntOrNull() ?: 1
    val previewTitle1 = if (resequencePrefix.trim().isEmpty()) "$startNum" else "${resequencePrefix.trim()} $startNum"
    val previewTitle2 = if (resequencePrefix.trim().isEmpty()) "${startNum + 1}" else "${resequencePrefix.trim()} ${startNum + 1}"
    
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.List, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Auto-Resequence Chapters", fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "This will automatically re-number and rename all chapters sequentially in their current reading order.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = resequencePrefix,
                    onValueChange = { resequencePrefix = it },
                    label = { Text("Word / Prefix (Optional)") },
                    placeholder = { Text("e.g. Chapter, Novel, Volume, Section") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )

                OutlinedTextField(
                    value = resequenceStartNumberStr,
                    onValueChange = { resequenceStartNumberStr = it },
                    label = { Text("Starting Number") },
                    placeholder = { Text("e.g. 1, 1000") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    )
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Sequence Preview:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                        Text("1. $previewTitle1", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Text("2. $previewTitle2", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Text("3. ...", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val num = resequenceStartNumberStr.toIntOrNull() ?: 1
                    viewModel.library.resequenceChapters(
                        bookId = bookId,
                        prefix = resequencePrefix,
                        startNumber = num,
                        onComplete = { count ->
                            onDismiss()
                            android.widget.Toast.makeText(context, "Successfully re-sequenced $count chapters!", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            ) {
                Text("Resequence All")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun ParagraphBookmarkActionDialog(
    bookId: String,
    currentChapterId: String,
    activeChapter: ChapterEntity?,
    bookState: BookEntity?,
    paragraphIndex: Int,
    paragraphText: String,
    existingBookmark: BookmarkEntity?,
    viewModel: MainViewModel,
    context: Context,
    onScrollToParagraph: (Int) -> Unit,
    onTrackTerm: (String, List<String>) -> Unit = { _, _ -> },
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var bookmarkNoteText by remember { mutableStateOf(existingBookmark?.note ?: "") }
    var showDeleteLikeThis by remember { mutableStateOf(false) }
    val candidateTerms = remember(paragraphText) {
        com.example.util.CharacterTermTracker.extractCandidateTerms(paragraphText)
    }
    if (showDeleteLikeThis) {
        DeleteLinesLikeThisDialog(bookId, activeChapter, paragraphText, viewModel, context) {
            showDeleteLikeThis = false
            if (it) onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = if (existingBookmark != null) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                    contentDescription = "Bookmark",
                    tint = MaterialTheme.colorScheme.primary
                )
                Text("Paragraph Actions", fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = paragraphText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                        .padding(8.dp)
                )
                
                // Quick Action Buttons
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Actions",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.primary
                    )
                    
                    // Action 1: Set Reading Position
                    ActionRow(
                        icon = Icons.Default.MenuBook,
                        title = "Start Reading from Here",
                        description = "Scroll and resume reading visually from here",
                        iconColor = MaterialTheme.colorScheme.secondary,
                        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        background = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
                    ) {
                        scope.launch {
                            onScrollToParagraph(paragraphIndex)
                            viewModel.progress.saveReadingProgress(
                                bookId = bookId,
                                chapterId = currentChapterId,
                                paragraphIndex = paragraphIndex
                            )
                            onDismiss()
                        }
                    }

                    // Action 2: Start Speech/TTS from Here
                    if (activeChapter != null && bookState != null) {
                        ActionRow(
                            icon = Icons.Default.PlayCircle,
                            title = "Read Aloud from Here (TTS)",
                            description = "Start voice reader narrative from this paragraph",
                            iconColor = MaterialTheme.colorScheme.tertiary,
                            textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            background = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.4f)
                        ) {
                            viewModel.tts.speak(
                                text = activeChapter.content,
                                book = bookState,
                                chapter = activeChapter,
                                startFromParagraphIndex = paragraphIndex
                            )
                            onDismiss()
                        }
                    }

                    // Action 3: Who Is This Again? (Offline Character & Term Tracker)
                    WhoIsThisAction(candidateTerms) { term ->
                        onDismiss()
                        onTrackTerm(term, candidateTerms)
                    }
                }

                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                TextEditingActions(
                    bookId, activeChapter, paragraphIndex, paragraphText, viewModel, context,
                    onDeleteLikeThis = { showDeleteLikeThis = true },
                    onDismiss = onDismiss
                )

                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Bookmark / Highlight Note",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.primary
                    )
                    OutlinedTextField(
                        value = bookmarkNoteText,
                        onValueChange = { bookmarkNoteText = it },
                        label = { Text("Personal Note / Thought") },
                        placeholder = { Text("e.g. Important clue, beautiful quote...") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        shape = RoundedCornerShape(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        viewModel.novels.saveBookmark(bookId, currentChapterId, paragraphIndex, paragraphText, bookmarkNoteText)
                        onDismiss()
                    }
                },
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(if (existingBookmark != null) "Update Bookmark" else "Save Bookmark")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existingBookmark != null) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                viewModel.novels.deleteBookmark(existingBookmark.id)
                                onDismiss()
                            }
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("Delete")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}

@Composable
private fun WhoIsThisAction(candidateTerms: List<String>, onTrack: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .clickable {
                onTrack(candidateTerms.firstOrNull().orEmpty())
            }
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Default.PersonSearch,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Who Is This? · Track Name or Term",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    text = "See first mention, peek scenes offline, or fix TTS pronunciation",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                )
            }
        }
        if (candidateTerms.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                candidateTerms.take(6).forEach { term ->
                    AssistChip(
                        onClick = {
                            onTrack(term)
                        },
                        label = { Text(term, fontSize = 14.sp, maxLines = 1) }
                    )
                }
            }
        }
    }
}

@Composable
private fun TextEditingActions(
    bookId: String,
    activeChapter: ChapterEntity?,
    paragraphIndex: Int,
    paragraphText: String,
    viewModel: MainViewModel,
    context: Context,
    onDeleteLikeThis: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var confirmCutAll by remember { mutableStateOf(false) }
    if (confirmCutAll) {
        AlertDialog(
            onDismissRequest = { confirmCutAll = false },
            title = { Text("Cut every matching chapter?") },
            text = { Text("In every chapter that contains this line, the line and everything after it is removed. A copy of each chapter is kept in its Undo & History.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmCutAll = false
                    scope.launch {
                        val changed = viewModel.chapterEdits.cutAllAt(bookId, paragraphText)
                        val msg = if (changed > 0) "Cleaned and truncated $changed chapters! (Revisions saved)"
                        else "No chapter contains this line, so nothing was changed."
                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                        onDismiss()
                    }
                }) { Text("Cut chapters", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmCutAll = false }) { Text("Cancel") } }
        )
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Content Editing & Truncation",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.error
            )

            UndoRedoButtons(activeChapter, viewModel, context, onDismiss)
        }

        // Action 3A: Delete strictly after this line
        ActionRow(
            icon = Icons.Default.ContentCut,
            title = "Delete After This Line",
            description = "Keep this line and delete all following lines (Snapshot saved, can be undone)",
            iconColor = MaterialTheme.colorScheme.error,
            textColor = MaterialTheme.colorScheme.onErrorContainer,
            background = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.15f)
        ) {
            scope.launch {
                if (activeChapter != null) {
                    val done = viewModel.chapterEdits.cutAt(activeChapter, paragraphText, paragraphIndex, keepLine = true)
                    val msg = if (done) "Truncated following lines. (Undo available)" else "Couldn't find this line in the saved chapter, so nothing was changed."
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                }
                onDismiss()
            }
        }

        // Action 3B: Delete from this line
        ActionRow(
            icon = Icons.Default.DeleteSweep,
            title = "Delete This Line and Everything After",
            description = "Delete this line and all following lines (Snapshot saved, can be undone)",
            iconColor = MaterialTheme.colorScheme.error,
            textColor = MaterialTheme.colorScheme.onErrorContainer,
            background = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.22f)
        ) {
            scope.launch {
                if (activeChapter != null) {
                    val done = viewModel.chapterEdits.cutAt(activeChapter, paragraphText, paragraphIndex, keepLine = false)
                    val msg = if (done) "Deleted line & following. (Undo available)" else "Couldn't find this line in the saved chapter, so nothing was changed."
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                }
                onDismiss()
            }
        }

        // Action 3C: delete every line shaped like this one (same text, numbers may differ)
        ActionRow(
            icon = Icons.Default.PlaylistRemove,
            title = "Delete Lines Like This",
            description = "Removes this line and every line like it (numbers may differ) — only that line, the rest of the chapter stays. Shows how many first.",
            iconColor = MaterialTheme.colorScheme.error,
            textColor = MaterialTheme.colorScheme.onErrorContainer,
            background = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.22f)
        ) { onDeleteLikeThis() }

        // Action 4: Truncate matching lines in ALL chapters
        ActionRow(
            icon = Icons.Default.DeleteForever,
            title = "Truncate All Chapters Matching This",
            description = "Scan all chapters, deleting from matching line to end. (Revisions saved for every chapter)",
            iconColor = MaterialTheme.colorScheme.error,
            textColor = MaterialTheme.colorScheme.onErrorContainer,
            background = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)
        ) {
            confirmCutAll = true
        }
    }
}

@Composable
private fun UndoRedoButtons(activeChapter: ChapterEntity?, viewModel: MainViewModel, context: Context, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }

    LaunchedEffect(activeChapter?.id) {
        if (activeChapter != null) {
            canUndo = viewModel.chapterEdits.canUndo(activeChapter.id)
            canRedo = viewModel.chapterEdits.canRedo(activeChapter.id)
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (canUndo) {
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        if (activeChapter != null) {
                            val ok = viewModel.chapterEdits.undo(activeChapter.id)
                            if (ok) {
                                android.widget.Toast.makeText(context, "Undid last truncation!", android.widget.Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                        }
                    }
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                shape = RoundedCornerShape(6.dp)
            ) {
                Icon(Icons.Default.Undo, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Undo", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (canRedo) {
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        if (activeChapter != null) {
                            val ok = viewModel.chapterEdits.redo(activeChapter.id)
                            if (ok) {
                                android.widget.Toast.makeText(context, "Redid truncation!", android.widget.Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                        }
                    }
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                shape = RoundedCornerShape(6.dp)
            ) {
                Icon(Icons.Default.Redo, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Redo", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    iconColor: androidx.compose.ui.graphics.Color,
    textColor: androidx.compose.ui.graphics.Color,
    background: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold), color = textColor)
            Text(description, style = MaterialTheme.typography.labelSmall, color = textColor.copy(alpha = 0.8f))
        }
    }
}

/** Preview, then remove every line shaped like [line] in this chapter or the whole novel. */
@Composable
private fun DeleteLinesLikeThisDialog(
    bookId: String,
    chapter: ChapterEntity?,
    line: String,
    viewModel: MainViewModel,
    context: Context,
    onClose: (done: Boolean) -> Unit
) {
    val scope = rememberCoroutineScope()
    var wholeNovel by remember { mutableStateOf(true) }
    val targetChapterId = if (wholeNovel) null else chapter?.id
    var preview by remember { mutableStateOf<com.example.viewmodel.ChapterEditManager.SimilarLines?>(null) }
    var working by remember { mutableStateOf(false) }

    LaunchedEffect(wholeNovel) {
        preview = null
        preview = viewModel.chapterEdits.findLinesLike(bookId, targetChapterId, line)
    }

    AlertDialog(
        onDismissRequest = { if (!working) onClose(false) },
        title = { Text("Delete lines like this") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !wholeNovel, enabled = chapter != null, onClick = { wholeNovel = false }, label = { Text("This chapter") })
                    FilterChip(selected = wholeNovel, onClick = { wholeNovel = true }, label = { Text("Whole novel") })
                }
                val p = preview
                if (p == null) {
                    Text("Looking…", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(
                        "${p.lines} line${if (p.lines == 1) "" else "s"} in ${p.chapters} chapter${if (p.chapters == 1) "" else "s"} will be removed. " +
                            "A copy of each chapter is saved first (Undo & history).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    p.examples.forEach {
                        Text("• ${it.take(80)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !working && (preview?.lines ?: 0) > 0,
                onClick = {
                    working = true
                    scope.launch {
                        val changed = viewModel.chapterEdits.deleteLinesLike(bookId, targetChapterId, line)
                        android.widget.Toast.makeText(context, "Cleaned $changed chapters (undo in Undo & history)", android.widget.Toast.LENGTH_LONG).show()
                        working = false
                        onClose(true)
                    }
                }
            ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(enabled = !working, onClick = { onClose(false) }) { Text("Cancel") } }
    )
}
