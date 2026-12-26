package com.example.ui.screens

import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.example.data.local.BookEntity
import com.example.ui.components.ChapterStructureDialog
import com.example.ui.components.LocalPlayerOverlayPadding
import com.example.ui.components.ReadingStatsDialog
import com.example.ui.components.SourceMigrationDialog
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    viewModel: MainViewModel,
    onOpenBook: (String) -> Unit,
    onNavigateToScrape: () -> Unit,
    onNavigateToSettings: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val books by viewModel.repository.allBooks.collectAsState(emptyList())
    val deletedBooks by viewModel.deletedBooks.collectAsState(emptyList())
    val deletedChapters by viewModel.deletedChapters.collectAsState(emptyList())
    val bookStatsMap by viewModel.allBookStatsMap.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentMainTab by remember { mutableIntStateOf(0) } // 0 = Library, 1 = Deleted Items (Trash)
    var trashSubTab by remember { mutableIntStateOf(0) } // 0 = Novels, 1 = Chapters
    var showEmptyTrashDialog by remember { mutableStateOf(false) }

    // Search, Filter, Sort, Batch state
    var showSearchBar by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var sortBy by remember { mutableStateOf(LibraryPrefs.sort(context)) }
    var quickFilter by remember { mutableStateOf(LibraryPrefs.filter(context)) }
    var hideFinished by remember { mutableStateOf(LibraryPrefs.hideFinished(context)) }
    val updateEntries by remember { com.example.background.ChapterUpdatesStore.get(context).entries }.collectAsState()
    var isBatchMode by remember { mutableStateOf(false) }
    var selectedBookIds by remember { mutableStateOf(emptySet<String>()) }

    // Category / Shelf state
    var shelfVersion by remember { mutableIntStateOf(0) }
    val shelves = remember(shelfVersion) { LibraryPrefs.shelves(context) }
    val categories = listOf("All") + shelves
    var showNewShelfDialog by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableStateOf(viewModel.settings.activeLibraryCategory) }
    var structureBookId by remember { mutableStateOf<String?>(null) }

    // Modal & operation feedback states
    var showImportProgressDialog by remember { mutableStateOf(false) }
    var importProgressMessage by remember { mutableStateOf("") }
    var showImportStatusDialog by remember { mutableStateOf(false) }
    var importStatusMessage by remember { mutableStateOf("") }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingImportIsEpub by remember { mutableStateOf(false) }
    var showConfigureImportDialog by remember { mutableStateOf(false) }

    var activeEditBook by remember { mutableStateOf<BookEntity?>(null) }
    var editCoverLocalPath by remember { mutableStateOf("") }
    var activeGlossaryBook by remember { mutableStateOf<BookEntity?>(null) }
    var activeDeleteBook by remember { mutableStateOf<BookEntity?>(null) }
    var exportStatusMessage by remember { mutableStateOf<String?>(null) }
    var rescrapeResultMessage by remember { mutableStateOf<String?>(null) }
    var pendingExportBook by remember { mutableStateOf<BookEntity?>(null) }
    var pendingExportFormat by remember { mutableStateOf<String?>(null) }
    var missingChaptersCount by remember { mutableIntStateOf(0) }
    var pendingDownloadAllBook by remember { mutableStateOf<BookEntity?>(null) }
    var showGlobalStatsDialog by remember { mutableStateOf(false) }
    var activeSourceMigrationBook by remember { mutableStateOf<BookEntity?>(null) }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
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
                uris.forEachIndexed { idx, uri ->
                    withContext(Dispatchers.Main) {
                        importProgressMessage = "Importing file ${idx + 1} of ${uris.size}..."
                        showImportProgressDialog = true
                    }
                    val importRes = com.example.util.EpubImporter.import(context, uri)
                    if (importRes != null) {
                        val bookWithCover = com.example.util.EpubImporter.saveCoverAndBuildBook(
                            context, importRes.book, importRes.coverBytes
                        )
                        viewModel.repository.insertBookAndChapters(bookWithCover, importRes.chapters)
                        imported++
                        details.add("• ${bookWithCover.title} (${importRes.chapters.size} ch)")
                    } else {
                        failed++
                    }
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

    val coverImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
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
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            importProgressMessage = "Restoring library backup... Please wait..."
            showImportProgressDialog = true
            viewModel.library.restoreLibrary(context, uri) { _, msg ->
                showImportProgressDialog = false
                importStatusMessage = msg
                showImportStatusDialog = true
            }
        }
    }

    val filteredAndSortedBooks = remember(books, searchQuery, sortBy, selectedCategory, bookStatsMap, quickFilter, updateEntries, hideFinished) {
        var list = books.filter {
            (selectedCategory == "All" || it.category.equals(selectedCategory, ignoreCase = true)) &&
                (it.title.contains(searchQuery, ignoreCase = true) || it.author.contains(searchQuery, ignoreCase = true))
        }
        list = list.filter { b ->
            val stats = bookStatsMap[b.id]
            val p = com.example.util.ReadingProgress.of(b, stats)
            when (quickFilter) {
                "Offline ready" -> (stats?.downloadedUnreadCount ?: 0) > 0
                "Unread" -> p.left > 0
                "New chapters" -> (updateEntries[b.id]?.newCount ?: 0) > 0
                "Not started" -> !p.started
                "Finished" -> p.caughtUp
                else -> !(hideFinished && p.caughtUp)
            }
        }
        when (sortBy) {
            "Recently read" -> list.sortedByDescending { LibraryPrefs.lastReadAt(context, it.id) }
            "Title A-Z" -> list.sortedBy { it.title.lowercase() }
            "Title Z-A" -> list.sortedByDescending { it.title.lowercase() }
            "Total Chapters" -> list.sortedByDescending { it.totalChapters }
            "Most unread" -> list.sortedByDescending { com.example.util.ReadingProgress.of(it, bookStatsMap[it.id]).left }
            "Last Updated" -> list.sortedByDescending { it.updatedAt }
            else -> list.sortedBy { it.title.lowercase() }
        }
    }

    // Collapsible header tracking
    val lazyListState = rememberLazyListState()
    var headerHeightPx by remember { mutableFloatStateOf(0f) }
    var headerOffsetPx by remember { mutableFloatStateOf(0f) }
    val headerAnimatable = remember { Animatable(0f) }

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

    val nestedScrollConnection = remember {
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

    LaunchedEffect(quickFilter, selectedCategory, filteredAndSortedBooks.isEmpty(), currentMainTab, showSearchBar) {
        if (headerOffsetPx < 0f) animateHeaderTo(0f)
    }
    LaunchedEffect(lazyListState.firstVisibleItemIndex, lazyListState.firstVisibleItemScrollOffset) {
        if (lazyListState.firstVisibleItemIndex == 0 && lazyListState.firstVisibleItemScrollOffset == 0 && headerOffsetPx < 0f) {
            animateHeaderTo(0f)
        }
    }

    fun triggerExport(book: BookEntity, fmt: String, mime: String) {
        scope.launch {
            val downloaded = viewModel.repository.getDownloadedChapterCount(book.id)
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .nestedScroll(nestedScrollConnection)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    val fullHeight = placeable.height.toFloat()
                    if (fullHeight > 0f && headerHeightPx != fullHeight) headerHeightPx = fullHeight
                    val currentOffset = headerOffsetPx.coerceIn(-fullHeight, 0f)
                    val visibleHeight = (fullHeight + currentOffset).roundToInt().coerceAtLeast(0)
                    layout(placeable.width, visibleHeight) {
                        placeable.placeRelative(0, currentOffset.roundToInt())
                    }
                }
                .clipToBounds()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onVerticalDrag = { change, dragAmount ->
                                if (updateHeaderDelta(dragAmount) != 0f) change.consume()
                            },
                            onDragEnd = { settleHeader() }
                        )
                    }
            ) {
                LibraryControlsHeader(
                    books = books,
                    shelves = shelves,
                    categories = categories,
                    selectedCategory = selectedCategory,
                    currentMainTab = currentMainTab,
                    totalDeleted = deletedBooks.size + deletedChapters.size,
                    searchQuery = searchQuery,
                    showSearchBar = showSearchBar,
                    sortBy = sortBy,
                    quickFilter = quickFilter,
                    hideFinished = hideFinished,
                    isBatchMode = isBatchMode,
                    selectedBookIds = selectedBookIds,
                    viewModel = viewModel,
                    onSelectMainTab = { tab ->
                        currentMainTab = tab
                        scope.launch { animateHeaderTo(0f) }
                    },
                    onToggleSearch = {
                        if (showSearchBar && searchQuery.isNotEmpty()) {
                            searchQuery = ""
                        }
                        showSearchBar = !showSearchBar
                    },
                    onSearchQueryChange = { searchQuery = it },
                    onSortChange = { option ->
                        sortBy = option
                        LibraryPrefs.setSort(context, option)
                    },
                    onFilterChange = { f ->
                        quickFilter = f
                        LibraryPrefs.setFilter(context, f)
                    },
                    onHideFinishedChange = { hide ->
                        hideFinished = hide
                        LibraryPrefs.setHideFinished(context, hide)
                    },
                    onToggleBatchMode = {
                        isBatchMode = !isBatchMode
                        selectedBookIds = emptySet()
                    },
                    onClearBatchSelection = {
                        isBatchMode = false
                        selectedBookIds = emptySet()
                    },
                    onSelectCategory = { cat ->
                        selectedCategory = cat
                        viewModel.settings.updateActiveLibraryCategory(cat)
                    },
                    onShowNewShelfDialog = { showNewShelfDialog = true },
                    onShowGlobalStats = { showGlobalStatsDialog = true },
                    onLaunchImport = { importLauncher.launch(arrayOf("*/*")) },
                    onLaunchRestore = { restoreLauncher.launch("application/json") },
                    onNavigateToSettings = onNavigateToSettings
                )
            }
        }

        if (currentMainTab == 0) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp + LocalPlayerOverlayPadding.current)
                ) {
                    if (filteredAndSortedBooks.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .fillParentMaxHeight(1.05f)
                                    .padding(vertical = 40.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        imageVector = Icons.Default.Book,
                                        contentDescription = "Empty Library",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.size(64.dp)
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = "No matching novels.",
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                                    )
                                    Text(
                                        text = "Try clearing your filter or add new novels from the 'Add' tab.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp),
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    } else {
                        items(filteredAndSortedBooks, key = { it.id }) { book ->
                            LibraryBookItem(
                                onFixStructure = { structureBookId = book.id },
                                shelves = shelves,
                                book = book,
                                onRead = { onOpenBook(book.id) },
                                onListen = { viewModel.progress.startTtsForBook(book) },
                                onGlossary = { activeGlossaryBook = book },
                                onExportEpub = { triggerExport(book, "EPUB", "application/epub+zip") },
                                onExportPdf = { triggerExport(book, "PDF", "application/pdf") },
                                onDelete = { activeDeleteBook = book },
                                onRescrapeCorrupted = {
                                    viewModel.scraping.rescrapeCorruptedChapters(book.id) { _, message ->
                                        rescrapeResultMessage = message
                                    }
                                },
                                onCheckNewChapters = { viewModel.scraping.checkForNewChapters(book) },
                                onDownloadBatch = { count -> viewModel.scraping.downloadNextChapters(book.id, count) },
                                onDownloadAllRemaining = { pendingDownloadAllBook = book },
                                onRefreshToc = {
                                    viewModel.scraping.refreshTableOfContents(book.id) { _, msg ->
                                        rescrapeResultMessage = msg
                                    }
                                },
                                isCheckingNewChapters = viewModel.isCheckingNewChapters && viewModel.checkingNewChaptersBookId == book.id,
                                isBatchMode = isBatchMode,
                                isSelected = selectedBookIds.contains(book.id),
                                onToggleSelect = {
                                    selectedBookIds = if (selectedBookIds.contains(book.id)) selectedBookIds - book.id else selectedBookIds + book.id
                                },
                                unreadCount = bookStatsMap[book.id]?.unreadCount ?: 0,
                                downloadedCount = bookStatsMap[book.id]?.downloadedCount ?: 0,
                                bookStats = bookStatsMap[book.id],
                                onUpdateCategory = { newCategory ->
                                    scope.launch {
                                        viewModel.repository.updateBookCategory(book.id, newCategory)
                                        Toast.makeText(context, "Moved to '$newCategory'", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onMigrateSource = { activeSourceMigrationBook = book },
                                onEditDetails = {
                                    activeEditBook = book
                                    editCoverLocalPath = book.coverLocalPath ?: ""
                                }
                            )
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = (headerOffsetPx < -10f) || lazyListState.firstVisibleItemIndex > 0,
                    enter = scaleIn() + fadeIn(),
                    exit = scaleOut() + fadeOut(),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
                ) {
                    FloatingActionButton(
                        onClick = {
                            scope.launch {
                                animateHeaderTo(0f)
                                lazyListState.animateScrollToItem(0)
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Back to Top")
                    }
                }
            }
        } else {
            LibraryTrashSection(
                deletedBooks = deletedBooks,
                deletedChapters = deletedChapters,
                trashSubTab = trashSubTab,
                onSelectSubTab = { trashSubTab = it },
                onRequestEmptyTrash = { showEmptyTrashDialog = true },
                onRestoreBook = { viewModel.library.restoreBook(it) },
                onPermanentlyDeleteBook = { viewModel.library.permanentlyDeleteBook(it) },
                onRestoreChapter = { viewModel.library.restoreChapter(it) },
                onPermanentlyDeleteChapter = { viewModel.library.permanentlyDeleteChapter(it) },
                modifier = Modifier.weight(1f)
            )
        }
    }

    // ---------------- Modular Dialogs ----------------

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

    if (showImportProgressDialog) {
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
                    Text(importProgressMessage, style = MaterialTheme.typography.bodyMedium)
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

    activeEditBook?.let { book ->
        LibraryEditBookDialog(
            book = book,
            shelves = shelves,
            coverLocalPath = editCoverLocalPath,
            onCoverLocalPathChange = { editCoverLocalPath = it },
            onPickCoverImage = { coverImageLauncher.launch("image/*") },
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

    if (showGlobalStatsDialog && viewModel.settings.enableReadingStats) {
        ReadingStatsDialog(viewModel = viewModel, onDismiss = { showGlobalStatsDialog = false })
    }

    activeSourceMigrationBook?.let { book ->
        SourceMigrationDialog(book = book, viewModel = viewModel, onDismiss = { activeSourceMigrationBook = null })
    }
}
