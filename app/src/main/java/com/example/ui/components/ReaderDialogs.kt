package com.example.ui.components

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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.launch

/**
 * Clean Summary & Recap dialog (powered optionally by a free Gemini API key).
 * Supports both a quick "This Chapter" recap and a spoiler-free "Story So Far" novel summary.
 */
@Composable
fun NovelSummaryDialog(
    book: BookEntity,
    chapter: ChapterEntity?,
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    var selectedTab by remember { mutableStateOf(0) } // 0 = Story So Far (Novel Summary), 1 = This Chapter
    var isGenerating by remember { mutableStateOf(false) }
    var novelSummaryText by remember(book.id) { mutableStateOf(viewModel.getCachedNovelSummary(book.id).orEmpty()) }
    var chapterSummaryText by remember(chapter?.id) { mutableStateOf("") }

    LaunchedEffect(chapter?.id) {
        if (chapter != null) {
            viewModel.cachedRecap(chapter.id)?.let { chapterSummaryText = it }
        }
    }

    val activeText = if (selectedTab == 0) novelSummaryText else chapterSummaryText

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Summarize, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Novel Summary & Recap")
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Generating sends text excerpts to Google Gemini.", style = MaterialTheme.typography.bodySmall)
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("Story So Far", fontWeight = FontWeight.SemiBold) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        enabled = chapter != null,
                        onClick = { selectedTab = 1 },
                        text = { Text("This Chapter", fontWeight = FontWeight.SemiBold) }
                    )
                }

                Text(
                    text = if (selectedTab == 0) {
                        "Spoiler-free catch-up for \"${book.title}\" up to your current chapter."
                    } else {
                        "Quick recap of ${chapter?.title ?: "current chapter"}."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (isGenerating) {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(130.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(modifier = Modifier.height(10.dp))
                            Text("Summarizing…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                } else if (activeText.isNotEmpty()) {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(14.dp)
                        ) {
                            Text(
                                text = activeText,
                                style = MaterialTheme.typography.bodyMedium,
                                lineHeight = 20.sp
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Button(
                            onClick = {
                                isGenerating = true
                                coroutineScope.launch {
                                    if (selectedTab == 0) {
                                        viewModel.getNovelSummary(book, chapter)?.let { novelSummaryText = it }
                                    } else if (chapter != null) {
                                        viewModel.getChapterRecap(chapter)?.let { chapterSummaryText = it }
                                    }
                                    isGenerating = false
                                }
                            },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Summarize, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (selectedTab == 0) "Generate Novel Summary" else "Generate Chapter Recap")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
        dismissButton = {
            if (activeText.isNotEmpty() && !isGenerating) {
                TextButton(onClick = {
                    isGenerating = true
                    coroutineScope.launch {
                        if (selectedTab == 0) {
                            viewModel.getNovelSummary(book, chapter, force = true)?.let { novelSummaryText = it }
                        } else if (chapter != null) {
                            viewModel.getChapterRecap(chapter, force = true)?.let { chapterSummaryText = it }
                        }
                        isGenerating = false
                    }
                }) { Text("Refresh") }
            }
        }
    )
}

@Composable
fun FindReplaceDialog(
    bookId: String,
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    var findText by remember { mutableStateOf("") }
    var replaceText by remember { mutableStateOf("") }
    var scopeAllBooks by remember { mutableStateOf(false) }
    var isReplacing by remember { mutableStateOf(false) }
    var resultMessage by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.SwapHoriz, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Bulk Find & Replace")
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Perform bulk string substitutions across downloaded chapters.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = findText,
                    onValueChange = { findText = it },
                    label = { Text("Find Text") },
                    placeholder = { Text("e.g. Master Lin") },
                    modifier = Modifier.fillMaxWidth().testTag("bulk_replace_find_input"),
                    shape = RoundedCornerShape(8.dp),
                    singleLine = true
                )

                OutlinedTextField(
                    value = replaceText,
                    onValueChange = { replaceText = it },
                    label = { Text("Replacement Text") },
                    placeholder = { Text("e.g. Lin Feng") },
                    modifier = Modifier.fillMaxWidth().testTag("bulk_replace_replace_input"),
                    shape = RoundedCornerShape(8.dp),
                    singleLine = true
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Apply across ALL books",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = scopeAllBooks,
                        onCheckedChange = { scopeAllBooks = it }
                    )
                }

                if (isReplacing) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                } else if (resultMessage.isNotEmpty()) {
                    Text(
                        text = resultMessage,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (findText.isNotEmpty()) {
                        isReplacing = true
                        resultMessage = ""
                        coroutineScope.launch {
                            val results = viewModel.bulkFindAndReplace(
                                bookId = bookId,
                                findText = findText,
                                replaceText = replaceText,
                                scopeAllBooks = scopeAllBooks
                            )
                            resultMessage = "Replaced in ${results.first} chapters (${results.second} matches)"
                            isReplacing = false
                        }
                    }
                },
                enabled = findText.isNotEmpty() && !isReplacing,
                shape = RoundedCornerShape(8.dp)
            ) {
                Text("Execute")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

@Composable
fun GlossaryQuickLookupDialog(
    term: GlossaryEntity,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Translate, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Glossary Term")
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = term.originalText,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Translation / Definition:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    )
                ) {
                    Text(
                        text = term.replacementText,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Got It")
            }
        }
    )
}
