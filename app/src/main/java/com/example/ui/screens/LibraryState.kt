package com.example.ui.screens

import android.content.Context
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import com.example.data.local.BookEntity
import com.example.ui.components.*
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What the Library page remembers (search, sort, selection, open dialogs) and its file imports and exports. */
@Stable
internal class LibraryState(val viewModel: MainViewModel, val context: Context, val scope: CoroutineScope) {
    var currentMainTab by mutableIntStateOf(0) // 0 = Library, 1 = Deleted Items (Trash)
    var trashSubTab by mutableIntStateOf(0) // 0 = Novels, 1 = Chapters
    var showEmptyTrashDialog by mutableStateOf(false)

    // Search, Filter, Sort, Batch state
    var showSearchBar by mutableStateOf(false)
    var searchQuery by mutableStateOf("")
    var sortBy by mutableStateOf(LibraryPrefs.sort(context))
    var quickFilter by mutableStateOf(LibraryPrefs.filter(context))
    var hideFinished by mutableStateOf(LibraryPrefs.hideFinished(context))
    var isBatchMode by mutableStateOf(false)
    var selectedBookIds by mutableStateOf(emptySet<String>())

    // Category / Shelf state
    var shelfVersion by mutableIntStateOf(0)
    var showNewShelfDialog by mutableStateOf(false)
    var selectedCategory by mutableStateOf(viewModel.settings.activeLibraryCategory)
    var structureBookId by mutableStateOf<String?>(null)

    // Modal & operation feedback states
    var showImportProgressDialog by mutableStateOf(false)
    var importProgressMessage by mutableStateOf("")
    var showImportStatusDialog by mutableStateOf(false)
    var importStatusMessage by mutableStateOf("")
    var pendingImportUri by mutableStateOf<Uri?>(null)
    var pendingImportIsEpub by mutableStateOf(false)
    var showConfigureImportDialog by mutableStateOf(false)

    var activeEditBook by mutableStateOf<BookEntity?>(null)
    var editCoverLocalPath by mutableStateOf("")
    var activeGlossaryBook by mutableStateOf<BookEntity?>(null)
    var activeDeleteBook by mutableStateOf<BookEntity?>(null)
    var exportStatusMessage by mutableStateOf<String?>(null)
    var rescrapeResultMessage by mutableStateOf<String?>(null)
    var pendingExportBook by mutableStateOf<BookEntity?>(null)
    var pendingExportFormat by mutableStateOf<String?>(null)
    var missingChaptersCount by mutableIntStateOf(0)
    var pendingDownloadAllBook by mutableStateOf<BookEntity?>(null)
    var showGlobalStatsDialog by mutableStateOf(false)
    var activeSourceMigrationBook by mutableStateOf<BookEntity?>(null)

    fun importFiles(uris: List<Uri>) {
        if (uris.size == 1) {
            val firstUri = uris.first()
            val isEpub = firstUri.toString().endsWith(".epub", ignoreCase = true) ||
                (context.contentResolver.getType(firstUri)?.contains("epub") == true)
            pendingImportUri = firstUri
            pendingImportIsEpub = isEpub
            showConfigureImportDialog = true
        } else if (uris.size > 1) {
            scope.launch(Dispatchers.IO) {
                var imported = 0
                var failed = 0
                val details = mutableListOf<String>()
                try {
                uris.forEachIndexed { idx, uri ->
                    try {
                    withContext(Dispatchers.Main) {
                        importProgressMessage = "Importing file ${idx + 1} of ${uris.size}..."
                        showImportProgressDialog = true
                    }
                    val importRes = com.example.util.EpubImporter.import(context, uri)
                    if (importRes != null) {
                        val bookWithCover = com.example.util.EpubImporter.saveCoverAndBuildBook(
                            context, importRes.book, importRes.coverBytes
                        )
                        viewModel.novels.addNovel(bookWithCover, importRes.chapters)
                        imported++
                        details.add("• ${bookWithCover.title} (${importRes.chapters.size} ch)")
                    } else {
                        failed++
                        details.add("Failed: ${uri.lastPathSegment ?: idx + 1}")
                    }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed++
                        details.add("Failed: ${uri.lastPathSegment ?: idx + 1} — ${e.message}")
                    }
                }
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { showImportProgressDialog = false }
                }
                withContext(Dispatchers.Main) {
                    showImportProgressDialog = false
                    val header = "Batch import complete: $imported imported" + if (failed > 0) ", $failed failed." else "."
                    importStatusMessage = (listOf(header) + details).joinToString("\n")
                    showImportStatusDialog = true
                }
            }
        }
    }

    fun useCoverImage(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            try {
                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    val coversDir = File(context.filesDir, "covers").apply { if (!exists()) mkdirs() }
                    val localFile = File(coversDir, "custom_${System.currentTimeMillis()}.jpg")
                    localFile.outputStream().use { inputStream.copyTo(it) }
                    withContext(Dispatchers.Main) { editCoverLocalPath = localFile.absolutePath }
                }
            } catch (e: Exception) {
                Log.e("LibraryScreen", "Failed to save custom cover image", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Could not load cover image: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun restoreBackup(uri: Uri) {
        importProgressMessage = "Restoring library backup... Please wait..."
        showImportProgressDialog = true
        viewModel.library.restoreLibrary(context, uri) { _, msg ->
            showImportProgressDialog = false
            importStatusMessage = msg
            showImportStatusDialog = true
        }
    }

    fun triggerExport(book: BookEntity, fmt: String, mime: String) {
        scope.launch {
            val downloaded = viewModel.novels.downloadedChapterCount(book.id)
            val missing = book.totalChapters - downloaded
            if (missing > 0) {
                pendingExportBook = book
                pendingExportFormat = fmt
                missingChaptersCount = missing
            } else {
                viewModel.library.compileFormat(book, fmt) { ok, path ->
                    exportStatusMessage = if (ok) "$fmt compiled successfully!\nFile: $path" else "Failed to compile $fmt!"
                    if (ok) shareLibraryFile(context, File(path), mime)
                }
            }
        }
    }
}

/** The library's header slides away while scrolling down and returns at the top. */
@Stable
internal class CollapsingHeader(private val scope: CoroutineScope, private val lazyListState: LazyListState) {
    var headerHeightPx by mutableFloatStateOf(0f)
    var headerOffsetPx by mutableFloatStateOf(0f)
    private val headerAnimatable = Animatable(0f)

    suspend fun animateHeaderTo(target: Float) {
        if (headerHeightPx <= 0f) return
        val clampedTarget = target.coerceIn(-headerHeightPx, 0f)
        headerAnimatable.snapTo(headerOffsetPx)
        headerAnimatable.animateTo(
            targetValue = clampedTarget,
            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
        ) { headerOffsetPx = value }
    }

    fun updateHeaderDelta(delta: Float): Float {
        if (headerHeightPx <= 0f) return 0f
        val oldOffset = headerOffsetPx
        val newOffset = (headerOffsetPx + delta).coerceIn(-headerHeightPx, 0f)
        headerOffsetPx = newOffset
        return newOffset - oldOffset
    }

    fun settleHeader(velocity: Float = 0f) {
        if (headerHeightPx <= 0f) return
        scope.launch {
            val target = when {
                velocity < -250f -> -headerHeightPx
                velocity > 250f && lazyListState.firstVisibleItemIndex == 0 -> 0f
                headerOffsetPx > -headerHeightPx * 0.35f && lazyListState.firstVisibleItemIndex == 0 -> 0f
                else -> -headerHeightPx
            }
            animateHeaderTo(target)
        }
    }

    val nestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (headerHeightPx <= 0f) return Offset.Zero
                if (available.y < 0f && headerOffsetPx > -headerHeightPx) {
                    return Offset(0f, updateHeaderDelta(available.y))
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (headerHeightPx <= 0f) return Offset.Zero
                if (available.y > 0f && lazyListState.firstVisibleItemIndex == 0 && lazyListState.firstVisibleItemScrollOffset == 0) {
                    return Offset(0f, updateHeaderDelta(available.y))
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (headerHeightPx > 0f && headerOffsetPx < 0f && headerOffsetPx > -headerHeightPx) {
                    settleHeader(available.y)
                }
                return Velocity.Zero
            }
        }
}
