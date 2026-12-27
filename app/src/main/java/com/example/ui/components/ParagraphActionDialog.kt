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
import androidx.compose.material.icons.automirrored.filled.*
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
    var showWordLookup by remember { mutableStateOf(false) }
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

    if (showWordLookup) WordLookupDialog(paragraphText) { showWordLookup = false }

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
                        icon = Icons.AutoMirrored.Filled.MenuBook,
                        title = "Start Reading from Here",
                        description = "Scroll and resume reading visually from here",
                        iconColor = MaterialTheme.colorScheme.onSecondaryContainer,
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

                    ActionRow(
                        icon = Icons.Default.Search,
                        title = "Look Up a Word",
                        description = "In your dictionary or translation app, or on the web",
                        iconColor = MaterialTheme.colorScheme.primary,
                        textColor = MaterialTheme.colorScheme.onSurface,
                        background = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                    ) { showWordLookup = true }

                    // Action 3: Who Is This Again? (Offline Character & Term Tracker)
                    WhoIsThisAction(candidateTerms) { term ->
                        onDismiss()
                        onTrackTerm(term, candidateTerms)
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                TextEditingActions(
                    bookId, activeChapter, paragraphIndex, paragraphText, viewModel, context,
                    onDeleteLikeThis = { showDeleteLikeThis = true },
                    onDismiss = onDismiss
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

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
                Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = null, modifier = Modifier.size(14.dp))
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
                Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = null, modifier = Modifier.size(14.dp))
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
