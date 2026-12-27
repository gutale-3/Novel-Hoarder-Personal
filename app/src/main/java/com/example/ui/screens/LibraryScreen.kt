package com.example.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.data.local.BookEntity
import com.example.data.local.BookStats
import com.example.ui.components.LocalPlayerOverlayPadding
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.launch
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
    val books by viewModel.novels.allBooks.collectAsState(emptyList())
    val deletedBooks by viewModel.deletedBooks.collectAsState(emptyList())
    val deletedChapters by viewModel.deletedChapters.collectAsState(emptyList())
    val bookStatsMap by viewModel.allBookStatsMap.collectAsState()
    val context = LocalContext.current
    val updateEntries by remember { com.example.background.ChapterUpdatesStore.get(context).entries }.collectAsState()
    val scope = rememberCoroutineScope()
    val lazyListState = rememberLazyListState()
    val state = androidx.compose.runtime.saveable.rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver<LibraryState, Any>(
            save = { listOf(it.searchQuery, it.showSearchBar, it.selectedCategory, it.currentMainTab) },
            restore = { saved -> LibraryState(viewModel, context, scope).apply {
                searchQuery = saved[0] as String
                showSearchBar = saved[1] as Boolean
                selectedCategory = saved[2] as String
                currentMainTab = saved[3] as Int
            } }
        )
    ) { LibraryState(viewModel, context, scope) }
    val header = remember { CollapsingHeader(scope, lazyListState) }

    val shelves = remember(state.shelfVersion) { LibraryPrefs.shelves(context) }
    val categories = listOf("All") + shelves

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        state.importFiles(uris)
    }
    val coverImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) state.useCoverImage(uri)
    }
    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) state.restoreBackup(uri)
    }

    with(state) {
        val filteredAndSortedBooks = remember(books, searchQuery, sortBy, selectedCategory, bookStatsMap, quickFilter, updateEntries, hideFinished) {
            state.visibleBooks(books, bookStatsMap) { updateEntries[it]?.newCount ?: 0 }
        }

        LaunchedEffect(quickFilter, selectedCategory, filteredAndSortedBooks.isEmpty(), currentMainTab, showSearchBar) {
            if (header.headerOffsetPx < 0f) header.animateHeaderTo(0f)
        }
        LaunchedEffect(lazyListState.firstVisibleItemIndex, lazyListState.firstVisibleItemScrollOffset) {
            if (lazyListState.firstVisibleItemIndex == 0 && lazyListState.firstVisibleItemScrollOffset == 0 && header.headerOffsetPx < 0f) {
                header.animateHeaderTo(0f)
            }
        }

        Column(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .nestedScroll(header.nestedScrollConnection)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        val fullHeight = placeable.height.toFloat()
                        if (fullHeight > 0f && header.headerHeightPx != fullHeight) header.headerHeightPx = fullHeight
                        val currentOffset = header.headerOffsetPx.coerceIn(-fullHeight, 0f)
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
                                    if (header.updateHeaderDelta(dragAmount) != 0f) change.consume()
                                },
                                onDragEnd = { header.settleHeader() }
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
                            scope.launch { header.animateHeaderTo(0f) }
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
                                EmptyLibrary(books.isEmpty(), Modifier.fillParentMaxHeight()) {
                                    if (books.isEmpty()) importLauncher.launch(arrayOf("application/epub+zip", "text/plain"))
                                    else {
                                        searchQuery = ""
                                        selectedCategory = "All"
                                        quickFilter = ""
                                        hideFinished = false
                                        LibraryPrefs.setFilter(context, "")
                                        LibraryPrefs.setHideFinished(context, false)
                                    }
                                }
                            }
                        } else {
                            items(filteredAndSortedBooks, key = { it.id }) { book ->
                                LibraryRow(state, book, shelves, bookStatsMap[book.id], onOpenBook)
                            }
                        }
                    }

                    BackToTopButton(header, lazyListState, Modifier.align(Alignment.BottomEnd).padding(16.dp))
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
    }

    LibraryDialogs(
        state, books, shelves, bookStatsMap,
        onPickCoverImage = { coverImageLauncher.launch("image/*") },
        onNavigateToScrape = onNavigateToScrape
    )
}

/** The novels to list: on the chosen shelf, matching the search and filter, in the chosen order. */
private fun LibraryState.visibleBooks(
    books: List<BookEntity>,
    bookStatsMap: Map<String, BookStats>,
    newChapters: (bookId: String) -> Int
): List<BookEntity> {
    var list = books.filter {
        (selectedCategory == "All" || it.category.equals(selectedCategory, ignoreCase = true)) &&
            (it.title.contains(searchQuery, ignoreCase = true) || it.author.contains(searchQuery, ignoreCase = true))
    }
    list = list.filter { b ->
        val stats = bookStatsMap[b.id]
        val p = com.example.util.ReadingProgress.of(b, stats)
        when (quickFilter) {
            "Offline ready" -> (stats?.downloadedUnreadCount ?: 0) > 0
            "Unread" -> p.left > 0 || p.skipped > 0
            "New chapters" -> newChapters(b.id) > 0
            "Not started" -> !p.started
            "Finished" -> p.caughtUp
            else -> !(hideFinished && p.caughtUp && p.skipped == 0)
        }
    }
    return when (sortBy) {
        "Recently read" -> list.sortedByDescending { LibraryPrefs.lastReadAt(context, it.id) }
        "Title A-Z" -> list.sortedBy { it.title.lowercase() }
        "Title Z-A" -> list.sortedByDescending { it.title.lowercase() }
        "Total Chapters" -> list.sortedByDescending { it.totalChapters }
        "Most unread" -> list.sortedByDescending { com.example.util.ReadingProgress.of(it, bookStatsMap[it.id]).left }
        "Last Updated" -> list.sortedByDescending { it.updatedAt }
        else -> list.sortedBy { it.title.lowercase() }
    }
}

@Composable
private fun EmptyLibrary(empty: Boolean, modifier: Modifier, action: () -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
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
                text = if (empty) "Your library is empty" else "No matching novels.",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
            )
            TextButton(onClick = action) {
                Text(if (empty) "Import EPUB or TXT" else "Clear filters")
            }
        }
    }
}

@Composable
private fun LibraryRow(
    state: LibraryState,
    book: BookEntity,
    shelves: List<String>,
    stats: BookStats?,
    onOpenBook: (String) -> Unit
) = with(state) {
    LibraryBookItem(
        onFixStructure = { structureBookId = book.id },
        shelves = shelves,
        book = book,
        viewModel = viewModel,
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
        unreadCount = stats?.unreadCount ?: 0,
        downloadedCount = stats?.downloadedCount ?: 0,
        bookStats = stats,
        onUpdateCategory = { newCategory ->
            scope.launch {
                viewModel.novels.moveToShelf(book.id, newCategory)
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

@Composable
private fun BackToTopButton(header: CollapsingHeader, lazyListState: LazyListState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    androidx.compose.animation.AnimatedVisibility(
        visible = (header.headerOffsetPx < -10f) || lazyListState.firstVisibleItemIndex > 0,
        enter = scaleIn() + fadeIn(),
        exit = scaleOut() + fadeOut(),
        modifier = modifier
    ) {
        FloatingActionButton(
            onClick = {
                scope.launch {
                    header.animateHeaderTo(0f)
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

