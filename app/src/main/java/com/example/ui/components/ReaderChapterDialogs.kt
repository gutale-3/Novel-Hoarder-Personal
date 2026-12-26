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
                Icon(Icons.AutoMirrored.Filled.List, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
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

