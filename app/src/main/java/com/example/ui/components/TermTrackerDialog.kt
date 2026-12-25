package com.example.ui.components

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.util.CharacterTermTracker
import com.example.util.PronunciationRules
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 100% offline Character & Term Tracker ("Who Is This Again?").
 *
 * Lets the reader search any character name, sect, artifact, or cultivation term across all
 * downloaded chapters of the current novel, see their first mention, total mentions, and recent
 * appearances, peek at any scene in-place without losing their spot, and 1-tap add a spoken TTS
 * pronunciation override or Glossary replacement.
 */
@Composable
fun TermTrackerDialog(
    bookId: String,
    bookTitle: String,
    initialQuery: String = "",
    initialCandidates: List<String> = emptyList(),
    viewModel: MainViewModel,
    context: Context,
    onJumpToChapter: (chapterId: String, paragraphIndex: Int) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(initialQuery.ifBlank { initialCandidates.firstOrNull().orEmpty() }) }
    var searching by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<CharacterTermTracker.Report?>(null) }

    // In-place peek modal state (never changes current chapter unless user taps Jump)
    var peekingAppearance by remember { mutableStateOf<CharacterTermTracker.Appearance?>(null) }
    var peekingChapter by remember { mutableStateOf<ChapterEntity?>(null) }

    // Inline 1-tap quick action states
    var showPronunciationEditor by remember { mutableStateOf(false) }
    var spokenOverride by remember { mutableStateOf("") }
    var showGlossaryEditor by remember { mutableStateOf(false) }
    var glossaryReplacement by remember { mutableStateOf("") }

    LaunchedEffect(query) {
        val clean = query.trim()
        if (clean.length < 2) {
            report = null
            searching = false
            return@LaunchedEffect
        }
        searching = true
        val computed = withContext(Dispatchers.IO) {
            val matches = viewModel.repository.searchChaptersInBook(bookId, clean)
            CharacterTermTracker.analyze(clean, matches)
        }
        report = computed
        searching = false
    }

    LaunchedEffect(peekingAppearance) {
        val target = peekingAppearance
        if (target == null) {
            peekingChapter = null
        } else {
            peekingChapter = withContext(Dispatchers.IO) {
                viewModel.repository.getChapter(target.chapterId)
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Who Is This Again?",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = "Offline Character & Term Tracker · $bookTitle",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }

                // Search input
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        showPronunciationEditor = false
                        showGlossaryEditor = false
                    },
                    placeholder = { Text("Character name, sect, skill, or item...") },
                    leadingIcon = { Icon(Icons.Default.PersonSearch, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear")
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                // Tappable candidate chips extracted from paragraph
                if (initialCandidates.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        initialCandidates.forEach { candidate ->
                            FilterChip(
                                selected = query.equals(candidate, ignoreCase = true),
                                onClick = { query = candidate },
                                label = { Text(candidate, maxLines = 1, fontSize = 12.sp) }
                            )
                        }
                    }
                }

                // 1-tap quick actions for current query: Fix Pronunciation & Add to Glossary
                val activeTerm = query.trim()
                if (activeTerm.length >= 2) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = {
                                showPronunciationEditor = !showPronunciationEditor
                                showGlossaryEditor = false
                                if (showPronunciationEditor) {
                                    val existing = PronunciationRules.load(context, bookId)
                                        .firstOrNull { it.written.equals(activeTerm, ignoreCase = true) }
                                    spokenOverride = existing?.spoken ?: ""
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.RecordVoiceOver, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Fix TTS", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = {
                                showGlossaryEditor = !showGlossaryEditor
                                showPronunciationEditor = false
                                glossaryReplacement = ""
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.MenuBook, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add Glossary", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }

                    if (showPronunciationEditor) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    "How should Android TTS pronounce \"$activeTerm\"?",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = spokenOverride,
                                        onValueChange = { spokenOverride = it },
                                        placeholder = { Text("e.g. Lin Fung") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = spokenOverride.isNotBlank(),
                                        onClick = {
                                            PronunciationRules.addOrUpdate(
                                                context,
                                                bookId,
                                                PronunciationRules.Rule(activeTerm, spokenOverride.trim(), wholeWord = true)
                                            )
                                            viewModel.tts.refreshCurrentPlayback()
                                            Toast.makeText(context, "TTS pronunciation saved for \"$activeTerm\"", Toast.LENGTH_SHORT).show()
                                            showPronunciationEditor = false
                                        }
                                    ) {
                                        Text("Save")
                                    }
                                }
                            }
                        }
                    }

                    if (showGlossaryEditor) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    "Replace \"$activeTerm\" everywhere in this novel with:",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = glossaryReplacement,
                                        onValueChange = { glossaryReplacement = it },
                                        placeholder = { Text("Corrected name or term") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = glossaryReplacement.isNotBlank(),
                                        onClick = {
                                            scope.launch {
                                                viewModel.repository.insertGlossary(
                                                    GlossaryEntity(
                                                        bookId = bookId,
                                                        originalText = activeTerm,
                                                        replacementText = glossaryReplacement.trim()
                                                    )
                                                )
                                                viewModel.cloudSync.recordGlossaryUpdate(bookId, activeTerm)
                                                Toast.makeText(context, "Added \"$activeTerm\" → \"${glossaryReplacement.trim()}\" to Glossary", Toast.LENGTH_SHORT).show()
                                                showGlossaryEditor = false
                                            }
                                        }
                                    ) {
                                        Text("Save")
                                    }
                                }
                            }
                        }
                    }
                }

                // Results area
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        activeTerm.length < 2 -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Default.PersonSearch,
                                    contentDescription = null,
                                    modifier = Modifier.size(44.dp),
                                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                                )
                                Text(
                                    "Type or tap a name to trace every mention offline",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        searching -> {
                            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        }
                        report == null || report!!.totalMentions == 0 -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    "No mentions of \"$activeTerm\" found",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "Only downloaded chapters are searched offline.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        else -> {
                            val r = report!!
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                // Summary stats pill row
                                item {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Column(Modifier.padding(10.dp)) {
                                                Text("${r.totalMentions}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                                Text("Total mentions", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Column(Modifier.padding(10.dp)) {
                                                Text("${r.chapterCount}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                                                Text("Chapters", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                            }
                                        }
                                    }
                                }

                                // First Mention highlight card
                                r.firstMention?.let { first ->
                                    item {
                                        Card(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable { peekingAppearance = first },
                                            colors = CardDefaults.cardColors(
                                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                            ),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        "FIRST MENTION · Ch. ${first.chapterNumber}",
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontWeight = FontWeight.ExtraBold,
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                    Text(
                                                        "Tap to peek",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                                Text(
                                                    first.chapterTitle,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                HighlightedSnippetText(snippet = first.snippet, query = r.query)
                                            }
                                        }
                                    }
                                }

                                item {
                                    Text(
                                        "Recent Appearances (tap to peek without losing your spot)",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }

                                items(r.recentAppearances, key = { it.chapterId }) { appearance ->
                                    Card(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { peekingAppearance = appearance },
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                                        )
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    "Ch. ${appearance.chapterNumber}: ${appearance.chapterTitle}",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    "${appearance.matchCountInChapter}×",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            HighlightedSnippetText(snippet = appearance.snippet, query = r.query)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // In-place Chapter Peek modal (lets you read the context scene and close right back to your current spot)
    val peek = peekingAppearance
    if (peek != null) {
        val paragraphs = remember(peekingChapter?.content) {
            peekingChapter?.content?.split("\n\n", "\n")?.filter { it.isNotBlank() }.orEmpty()
        }
        val windowStart = (peek.paragraphIndex - 2).coerceAtLeast(0)
        val windowEnd = (peek.paragraphIndex + 6).coerceAtMost(paragraphs.size)
        val excerptParagraphs = if (paragraphs.isNotEmpty() && windowStart < windowEnd) {
            paragraphs.subList(windowStart, windowEnd)
        } else {
            emptyList()
        }

        AlertDialog(
            onDismissRequest = { peekingAppearance = null },
            title = {
                Column {
                    Text(
                        "Peek · Ch. ${peek.chapterNumber}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        peek.chapterTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            text = {
                if (peekingChapter == null) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        excerptParagraphs.forEachIndexed { idx, para ->
                            val isMatchPara = (windowStart + idx) == peek.paragraphIndex
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (isMatchPara) {
                                            Modifier
                                                .background(
                                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                                                    RoundedCornerShape(8.dp)
                                                )
                                                .padding(8.dp)
                                        } else {
                                            Modifier
                                        }
                                    )
                            ) {
                                HighlightedSnippetText(snippet = para, query = query.trim())
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        peekingAppearance = null
                        onDismiss()
                        onJumpToChapter(peek.chapterId, peek.paragraphIndex)
                    }
                ) {
                    Text("Jump to Chapter")
                }
            },
            dismissButton = {
                TextButton(onClick = { peekingAppearance = null }) {
                    Text("Back to My Spot")
                }
            }
        )
    }
}

@Composable
private fun HighlightedSnippetText(snippet: String, query: String) {
    val highlightColor = MaterialTheme.colorScheme.primary
    val highlightBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
    val annotated = remember(snippet, query, highlightColor, highlightBg) {
        buildAnnotatedString {
            if (query.isBlank()) {
                append(snippet)
            } else {
                var idx = 0
                val lowerSnippet = snippet.lowercase()
                val lowerQuery = query.lowercase()
                while (idx < snippet.length) {
                    val found = lowerSnippet.indexOf(lowerQuery, startIndex = idx)
                    if (found < 0) {
                        append(snippet.substring(idx))
                        break
                    }
                    if (found > idx) append(snippet.substring(idx, found))
                    withStyle(
                        SpanStyle(
                            color = highlightColor,
                            background = highlightBg,
                            fontWeight = FontWeight.Bold
                        )
                    ) {
                        append(snippet.substring(found, found + query.length))
                    }
                    idx = found + query.length
                }
            }
        }
    }
    Text(
        text = annotated,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface
    )
}
