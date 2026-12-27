package com.example.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** The word around [offset], without the punctuation next to it; null between words. */
internal fun wordAt(text: String, offset: Int): IntRange? {
    fun inWord(i: Int) = text[i].isLetterOrDigit() || (text[i] in "'’-" && i > 0 && i < text.lastIndex &&
        text[i - 1].isLetterOrDigit() && text[i + 1].isLetterOrDigit())
    if (offset !in text.indices || !inWord(offset)) return null
    var start = offset
    var end = offset
    while (start > 0 && inWord(start - 1)) start--
    while (end < text.lastIndex && inWord(end + 1)) end++
    return start..end
}

/** Tap a word of the paragraph, then look it up in a dictionary or translation app, or on the web. */
@Composable
internal fun WordLookupDialog(paragraph: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val text = remember(paragraph) { paragraph.trim() }
    var picked by remember { mutableStateOf<IntRange?>(null) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val word = picked?.let { text.substring(it) }
    val highlight = SpanStyle(background = MaterialTheme.colorScheme.primaryContainer, color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (word == null) "Tap a word" else "“$word”") },
        text = {
            Text(
                text = buildAnnotatedString {
                    val p = picked
                    if (p == null) append(text) else {
                        append(text.substring(0, p.first))
                        withStyle(highlight) { append(text.substring(p)) }
                        append(text.substring(p.last + 1))
                    }
                },
                style = MaterialTheme.typography.titleMedium,
                onTextLayout = { layout = it },
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("lookup_text")
                    .pointerInput(text) {
                        detectTapGestures { at -> picked = layout?.let { wordAt(text, it.getOffsetForPosition(at)) } }
                    }
            )
        },
        confirmButton = {
            TextButton(enabled = word != null, onClick = { word?.let { openInDictionaryApp(context, it) } }) { Text("Dictionary app") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onClose) { Text("Close") }
                TextButton(enabled = word != null, onClick = { word?.let { searchMeaning(context, it) } }) { Text("Search web") }
            }
        }
    )
}

private fun openInDictionaryApp(context: Context, word: String) {
    val ask = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        .putExtra(Intent.EXTRA_PROCESS_TEXT, word).putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
    if (context.packageManager.queryIntentActivities(ask, 0).isEmpty()) {
        Toast.makeText(context, "No dictionary or translation app found. Try Search web.", Toast.LENGTH_LONG).show()
        return
    }
    runCatching { context.startActivity(Intent.createChooser(ask, "Look up “$word”")) }
}

private fun searchMeaning(context: Context, word: String) {
    val url = Uri.parse("https://www.google.com/search").buildUpon().appendQueryParameter("q", "define $word").build()
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
        .onFailure { Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show() }
}
