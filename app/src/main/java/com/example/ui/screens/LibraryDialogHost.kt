package com.example.ui.screens

import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.local.BookEntity
import com.example.data.local.BookStats
import com.example.ui.components.*
import java.io.File

/** Everything the Library page can open on top of the list. */
@Composable
internal fun LibraryDialogs(
    state: LibraryState,
    books: List<BookEntity>,
    shelves: List<String>,
    bookStatsMap: Map<String, BookStats>,
    onPickCoverImage: () -> Unit,
    onNavigateToScrape: () -> Unit
) {
    ShelfAndTrashDialogs(state, books)
    ImportDialogs(state)
    BookDialogs(state, shelves, onPickCoverImage, onNavigateToScrape)
    DownloadAndExportDialogs(state, bookStatsMap)
}

@Composable
private fun ShelfAndTrashDialogs(state: LibraryState, books: List<BookEntity>) = with(state) {
    structureBookId?.let { id ->
        ChapterStructureDialog(id, viewModel) { structureBookId = null }
    }

    if (showNewShelfDialog) {
        LibraryShelfManagerDialog(
            books = books,
            shelfVersion = shelfVersion,
            selectedCategory = selectedCategory,
            viewModel = viewModel,
            onShelfVersionChanged = { shelfVersion++ },
            onSelectCategory = { selectedCategory = it },
            onDismiss = { showNewShelfDialog = false }
        )
    }

    if (showEmptyTrashDialog) {
        AlertDialog(
            onDismissRequest = { showEmptyTrashDialog = false },
            title = { Text("Empty Trash Permanently?", fontWeight = FontWeight.Bold) },
            text = { Text("Are you sure you want to permanently delete all novels and chapters currently in trash? This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = { viewModel.library.emptyTrash(); showEmptyTrashDialog = false },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Empty Trash") }
            },
            dismissButton = { TextButton(onClick = { showEmptyTrashDialog = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ImportDialogs(state: LibraryState) = with(state) {
    val batch = viewModel.batch
    batch.report?.let { report ->
        AlertDialog(
            onDismissRequest = batch::dismiss,
            title = { Text("Import results") },
            text = { Text(report, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { Button(onClick = batch::dismiss) { Text("Done") } },
            dismissButton = {
                if (batch.failed.isNotEmpty()) {
                    TextButton(onClick = { viewModel.importBatch(batch.failed) }) { Text("Retry failed files") }
                }
            }
        )
    }
    if (showImportProgressDialog || batch.progress != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Processing File...") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator()
                    Text(batch.progress ?: importProgressMessage, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {}
        )
    }

    if (showImportStatusDialog) {
        AlertDialog(
            onDismissRequest = { showImportStatusDialog = false },
            title = { Text("Import Status") },
            text = { Text(importStatusMessage) },
            confirmButton = { Button(onClick = { showImportStatusDialog = false }) { Text("OK") } }
        )
    }

    if (showConfigureImportDialog && pendingImportUri != null) {
        LibraryConfigureImportDialog(
            pendingUri = pendingImportUri!!,
            isEpub = pendingImportIsEpub,
            initialUrl = "",
            onDismiss = { showConfigureImportDialog = false },
            onConfirmImport = { uri, isEpub, customUrl ->
                showConfigureImportDialog = false
                importProgressMessage = "Importing local file... Please wait..."
                showImportProgressDialog = true
                viewModel.library.importLocalFile(context, uri, isEpub = isEpub, customUrl = customUrl) { _, msg ->
                    showImportProgressDialog = false
                    importStatusMessage = msg
                    showImportStatusDialog = true
                }
            }
        )
    }
}

@Composable
private fun BookDialogs(
    state: LibraryState,
    shelves: List<String>,
    onPickCoverImage: () -> Unit,
    onNavigateToScrape: () -> Unit
) = with(state) {
    activeDeleteBook?.let { book ->
        AlertDialog(
            onDismissRequest = { activeDeleteBook = null },
            title = { Text("Delete Novel?") },
            text = { Text("Move '${book.title}' to Trash? You can restore it anytime from Deleted Items.") },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.library.deleteBook(book.id); activeDeleteBook = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete", fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { activeDeleteBook = null }) { Text("Cancel") } }
        )
    }

    activeEditBook?.let { book ->
        LibraryEditBookDialog(
            book = book,
            shelves = shelves,
            coverLocalPath = editCoverLocalPath,
            onCoverLocalPathChange = { editCoverLocalPath = it },
            onPickCoverImage = onPickCoverImage,
            onSave = { title, author, url, coverUrl, coverLocal, category ->
                viewModel.library.updateBookDetails(
                    bookId = book.id,
                    newTitle = title,
                    newAuthor = author,
                    newUrl = url,
                    newCoverUrl = coverUrl,
                    newCoverLocalPath = coverLocal,
                    newCategory = category
                ) { _, msg ->
                    activeEditBook = null
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { activeEditBook = null }
        )
    }

    activeGlossaryBook?.let { book ->
        GlossaryManagerDialog(book = book, viewModel = viewModel, onDismiss = { activeGlossaryBook = null })
    }

    if (viewModel.showNewChaptersDialog) {
        LibraryNewChaptersDialog(viewModel = viewModel, onNavigateToScrape = onNavigateToScrape)
    }

    if (showGlobalStatsDialog && viewModel.settings.enableReadingStats) {
        ReadingStatsDialog(viewModel = viewModel, onDismiss = { showGlobalStatsDialog = false })
    }

    activeSourceMigrationBook?.let { book ->
        SourceMigrationDialog(book = book, viewModel = viewModel, onDismiss = { activeSourceMigrationBook = null })
    }
}

@Composable
private fun DownloadAndExportDialogs(state: LibraryState, bookStatsMap: Map<String, BookStats>) = with(state) {
    exportStatusMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { exportStatusMessage = null },
            title = { Text("Export Completed") },
            text = { Text(msg) },
            confirmButton = { Button(onClick = { exportStatusMessage = null }) { Text("OK") } }
        )
    }

    if (viewModel.isRescrapingBookId != null) {
        val progressPercent = (viewModel.rescrapeBookProgress * 100).toInt()
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Updating Chapters...") },
            text = {
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Re-downloading corrupted or incomplete chapters for this novel...")
                    LinearProgressIndicator(progress = { viewModel.rescrapeBookProgress }, modifier = Modifier.fillMaxWidth())
                    Text(
                        text = "Progress: $progressPercent%",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            confirmButton = {}
        )
    }

    rescrapeResultMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { rescrapeResultMessage = null },
            title = { Text("Update Completed") },
            text = { Text(msg) },
            confirmButton = { Button(onClick = { rescrapeResultMessage = null }) { Text("OK") } }
        )
    }

    pendingExportBook?.let { book ->
        val fmt = pendingExportFormat ?: "EPUB"
        AlertDialog(
            onDismissRequest = { pendingExportBook = null },
            title = { Text("Undownloaded Chapters Detected") },
            text = {
                Text("$missingChaptersCount out of ${book.totalChapters} chapters are not downloaded yet.\n\nDownload missing chapters first before compiling the $fmt ebook?")
            },
            confirmButton = {
                Button(onClick = {
                    pendingExportBook = null
                    viewModel.scraping.downloadAllRemainingChapters(book.id) { s, f ->
                        Toast.makeText(context, "Downloaded $s chapters ($f failed). Ready for export!", Toast.LENGTH_LONG).show()
                    }
                }) { Text("Download Missing First") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingExportBook = null
                    viewModel.library.compileFormat(book, fmt) { ok, path ->
                        exportStatusMessage = if (ok) "$fmt compiled successfully!\nFile: $path" else "Failed to compile $fmt!"
                        if (ok) shareLibraryFile(context, File(path), if (fmt == "EPUB") "application/epub+zip" else "application/pdf")
                    }
                }) { Text("Export Downloaded Only") }
            }
        )
    }

    pendingDownloadAllBook?.let { book ->
        LibraryDownloadAllConfirmDialog(
            book = book,
            stats = bookStatsMap[book.id],
            requestDelayMs = viewModel.settings.requestDelayMs.toLong(),
            onStartDownload = {
                pendingDownloadAllBook = null
                viewModel.scraping.downloadAllRemainingChapters(book.id) { s, f ->
                    Toast.makeText(context, "Completed! $s downloaded, $f failed.", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { pendingDownloadAllBook = null }
        )
    }
}
