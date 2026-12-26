package com.example.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import com.example.data.local.BookEntity
import com.example.data.local.BookStats
import com.example.viewmodel.MainViewModel
import java.io.File

@Composable
internal fun LibraryShelfManagerDialog(
    books: List<BookEntity>,
    shelfVersion: Int,
    selectedCategory: String,
    viewModel: MainViewModel,
    onShelfVersionChanged: () -> Unit,
    onSelectCategory: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var newShelf by remember { mutableStateOf("") }
    var shelfToRemove by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Shelves") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = newShelf,
                    onValueChange = { newShelf = it },
                    label = { Text("New shelf name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                var autoShelves by remember { mutableStateOf(com.example.viewmodel.AutoShelves.isEnabled(context)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Automatic Waiting shelf", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Caught-up novels move to Waiting and back to Reading when new chapters arrive",
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = autoShelves, onCheckedChange = {
                        autoShelves = it
                        com.example.viewmodel.AutoShelves.setEnabled(context, it)
                    })
                }
                val custom = remember(shelfVersion) { LibraryPrefs.customShelves(context) }
                if (custom.isNotEmpty()) Text("Your shelves", style = MaterialTheme.typography.labelLarge)
                custom.forEach { name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, modifier = Modifier.weight(1f))
                        IconButton(onClick = { shelfToRemove = name }) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove shelf $name")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = newShelf.isNotBlank(), onClick = {
                if (LibraryPrefs.addShelf(context, newShelf)) {
                    onShelfVersionChanged()
                    newShelf = ""
                } else {
                    Toast.makeText(context, "That shelf already exists", Toast.LENGTH_SHORT).show()
                }
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )

    shelfToRemove?.let { name ->
        AlertDialog(
            onDismissRequest = { shelfToRemove = null },
            title = { Text("Remove \"$name\"?") },
            text = { Text("Its novels move to Reading. Nothing is deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    val ids = books.filter { it.category.equals(name, true) }.map { it.id }.toSet()
                    if (ids.isNotEmpty()) viewModel.library.bulkUpdateCategory(ids, "Reading") { }
                    LibraryPrefs.removeShelf(context, name)
                    if (selectedCategory == name) {
                        onSelectCategory("All")
                        viewModel.settings.updateActiveLibraryCategory("All")
                    }
                    onShelfVersionChanged()
                    shelfToRemove = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { shelfToRemove = null }) { Text("Cancel") } }
        )
    }
}

@Composable
internal fun LibraryConfigureImportDialog(
    pendingUri: Uri,
    isEpub: Boolean,
    initialUrl: String,
    onDismiss: () -> Unit,
    onConfirmImport: (uri: Uri, isEpub: Boolean, customUrl: String?) -> Unit
) {
    var importCustomUrl by remember(pendingUri) { mutableStateOf(initialUrl) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure Local Import") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "You are importing a local book file. To enable future chapter updates or syncing, you can optionally provide its online source URL below.",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = importCustomUrl,
                    onValueChange = { importCustomUrl = it },
                    label = { Text("Novel Source URL (Optional)") },
                    placeholder = { Text("https://tomatomtl.com/books/...") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )
                Text(
                    text = "If left empty, the book will be imported purely as a local offline file.",
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirmImport(pendingUri, isEpub, importCustomUrl.trim().ifEmpty { null }) }) {
                Text("Import")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
internal fun LibraryEditBookDialog(
    book: BookEntity,
    shelves: List<String>,
    coverLocalPath: String,
    onCoverLocalPathChange: (String) -> Unit,
    onPickCoverImage: () -> Unit,
    onSave: (title: String, author: String, url: String, coverUrl: String?, coverLocalPath: String?, category: String) -> Unit,
    onDismiss: () -> Unit
) {
    var editTitle by remember(book.id) { mutableStateOf(book.title) }
    var editAuthor by remember(book.id) { mutableStateOf(book.author) }
    var editUrl by remember(book.id) { mutableStateOf(if (book.url.startsWith("local://")) "" else book.url) }
    var editCoverUrl by remember(book.id) { mutableStateOf(book.coverUrl ?: "") }
    var editCategory by remember(book.id) { mutableStateOf(book.category) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Novel Details") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = editTitle,
                    onValueChange = { editTitle = it },
                    label = { Text("Title") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )
                OutlinedTextField(
                    value = editAuthor,
                    onValueChange = { editAuthor = it },
                    label = { Text("Author") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )
                OutlinedTextField(
                    value = editUrl,
                    onValueChange = { editUrl = it },
                    label = { Text("Source URL") },
                    placeholder = { Text("https://tomatomtl.com/books/...") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )
                HorizontalDivider()
                Text("Novel Cover Image", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val coverModel = when {
                        coverLocalPath.isNotEmpty() -> File(coverLocalPath)
                        editCoverUrl.isNotEmpty() -> com.example.util.SecureUrls.toCoverModel(editCoverUrl)
                        else -> null
                    }
                    if (coverModel != null) {
                        AsyncImage(
                            model = coverModel,
                            contentDescription = "Cover preview",
                            modifier = Modifier.size(width = 60.dp, height = 84.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(width = 60.dp, height = 84.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Image, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = onPickCoverImage,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Pick Gallery Image", fontSize = 13.sp)
                        }
                        if (coverLocalPath.isNotEmpty()) {
                            TextButton(
                                onClick = { onCoverLocalPathChange("") },
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                            ) {
                                Text("Reset Local Photo", fontSize = 13.sp)
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = editCoverUrl,
                    onValueChange = { editCoverUrl = it },
                    label = { Text("Cover Image URL (Fallback)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )
                HorizontalDivider()
                Text("Shelf / Category", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    shelves.forEach { cat ->
                        FilterChip(
                            selected = editCategory == cat,
                            onClick = { editCategory = cat },
                            label = { Text(cat, fontSize = 13.sp) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        editTitle, editAuthor, editUrl,
                        editCoverUrl.ifBlank { null },
                        coverLocalPath.ifBlank { null },
                        editCategory
                    )
                }
            ) { Text("Save Changes") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
internal fun LibraryNewChaptersDialog(
    viewModel: MainViewModel,
    onNavigateToScrape: () -> Unit
) {
    val count = viewModel.newChaptersFoundCount
    val bookName = viewModel.checkedBookEntity?.title ?: "Novel"
    val startChapter = viewModel.scraping.newChaptersList.firstOrNull()?.chapterNumber
    val endChapter = viewModel.scraping.newChaptersList.lastOrNull()?.chapterNumber
    val rangeStr = if (startChapter != null && endChapter != null) {
        if (startChapter == endChapter) "Chapter $startChapter" else "Chapters $startChapter to $endChapter"
    } else ""

    AlertDialog(
        onDismissRequest = { viewModel.showNewChaptersDialog = false },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.CloudDownload, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("New Chapters Found")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (count > 0) {
                    Text(
                        text = "Found $count new chapter(s) for \"$bookName\"" +
                            (if (rangeStr.isNotEmpty()) " ($rangeStr)" else "") +
                            ".\n\nGrabbing will start strictly from your latest chapter."
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            viewModel.autoGrabNewChapters = !viewModel.autoGrabNewChapters
                        }
                    ) {
                        Checkbox(
                            checked = viewModel.autoGrabNewChapters,
                            onCheckedChange = { viewModel.autoGrabNewChapters = it }
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Always auto-grab new chapters without asking", style = MaterialTheme.typography.bodySmall, fontSize = 13.sp)
                    }
                } else {
                    Text("No new chapters found for \"$bookName\". Everything is up to date!")
                }
            }
        },
        confirmButton = {
            if (count > 0) {
                Button(onClick = {
                    viewModel.scraping.startScrapingNewChapters()
                    onNavigateToScrape()
                }) { Text("Download Now") }
            } else {
                Button(onClick = { viewModel.showNewChaptersDialog = false }) { Text("OK") }
            }
        },
        dismissButton = {
            if (count > 0) {
                TextButton(onClick = { viewModel.showNewChaptersDialog = false }) { Text("Later") }
            }
        }
    )
}

@Composable
internal fun LibraryDownloadAllConfirmDialog(
    book: BookEntity,
    stats: BookStats?,
    requestDelayMs: Long,
    onStartDownload: () -> Unit,
    onDismiss: () -> Unit
) {
    val downloaded = stats?.downloadedCount ?: 0
    val total = stats?.totalChapters ?: book.totalChapters
    val pending = (total - downloaded).coerceAtLeast(0)
    val delaySec = requestDelayMs / 1000f
    val estMinutes = ((pending * delaySec) / 60).toInt().coerceAtLeast(1)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download All Remaining Chapters?") },
        text = {
            Text("This will batch download $pending remaining chapters.\n\nEstimated time: ~${estMinutes} minute(s) (at ${delaySec}s delay per request).")
        },
        confirmButton = { Button(onClick = onStartDownload) { Text("Start Download") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

internal fun shareLibraryFile(context: Context, file: File, mimeType: String) {
    try {
        val authority = "${context.packageName}.provider"
        val uri = FileProvider.getUriForFile(context, authority, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share Ebook"))
    } catch (e: Exception) {
        Log.e("LibraryScreen", "Failed to share file ${file.name}", e)
        Toast.makeText(context, "Could not share file: ${e.message}", Toast.LENGTH_LONG).show()
    }
}
