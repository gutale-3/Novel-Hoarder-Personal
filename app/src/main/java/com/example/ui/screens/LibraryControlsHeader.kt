package com.example.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.BookEntity
import com.example.ui.theme.AppTheme
import com.example.viewmodel.MainViewModel
import java.io.File

/**
 * Compact header for [LibraryScreen]: Search plus one menu with named entries in the top bar, and a
 * slim Sort + Filter row, so the first novel appears right near the top of the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryControlsHeader(
    books: List<BookEntity>,
    shelves: List<String>,
    categories: List<String>,
    selectedCategory: String,
    currentMainTab: Int,
    totalDeleted: Int,
    searchQuery: String,
    showSearchBar: Boolean,
    sortBy: String,
    quickFilter: String,
    hideFinished: Boolean,
    isBatchMode: Boolean,
    selectedBookIds: Set<String>,
    viewModel: MainViewModel,
    onSelectMainTab: (Int) -> Unit,
    onToggleSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSortChange: (String) -> Unit,
    onFilterChange: (String) -> Unit,
    onHideFinishedChange: (Boolean) -> Unit,
    onToggleBatchMode: () -> Unit,
    onClearBatchSelection: () -> Unit,
    onSelectCategory: (String) -> Unit,
    onShowNewShelfDialog: () -> Unit,
    onShowGlobalStats: () -> Unit,
    onLaunchImport: () -> Unit,
    onLaunchRestore: () -> Unit,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current

    TopAppBar(
        title = {
            Text(
                text = if (currentMainTab == 1) "Deleted Items" else "My Library (${books.size})",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        navigationIcon = {
            if (currentMainTab == 1) {
                IconButton(onClick = { onSelectMainTab(0) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Library")
                }
            }
        },
        actions = {
            if (currentMainTab == 0) {
                IconButton(onClick = onToggleSearch) {
                    Icon(
                        imageVector = if (showSearchBar || searchQuery.isNotEmpty()) Icons.Default.SearchOff else Icons.Default.Search,
                        contentDescription = "Search library",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                LibraryMenu(
                    totalDeleted = totalDeleted,
                    viewModel = viewModel,
                    onSelectNovels = onToggleBatchMode,
                    onOpenTrash = { onSelectMainTab(1) },
                    onShowGlobalStats = onShowGlobalStats,
                    onLaunchImport = onLaunchImport,
                    onLaunchRestore = onLaunchRestore,
                    onNavigateToSettings = onNavigateToSettings
                )
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        windowInsets = WindowInsets(0, 0, 0, 0)
    )

    if (currentMainTab != 0) return

    // Collapsible Search Bar (0 dp when closed so novels stay at the top)
    AnimatedVisibility(visible = showSearchBar || searchQuery.isNotEmpty()) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            placeholder = { Text("Search title or author...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(Icons.Default.Clear, contentDescription = "Clear search")
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .testTag("library_search_input"),
            shape = RoundedCornerShape(12.dp),
            singleLine = true
        )
    }

    // Slim controls row: Sort + Filter (everything else is in the menu, with names)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            var showSortMenu by remember { mutableStateOf(false) }
            Box {
                TextButton(
                    onClick = { showSortMenu = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(sortBy, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Hide finished novels") },
                        leadingIcon = { Checkbox(checked = hideFinished, onCheckedChange = null) },
                        onClick = {
                            onHideFinishedChange(!hideFinished)
                            showSortMenu = false
                        }
                    )
                    HorizontalDivider()
                    LibraryPrefs.SORTS.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option) },
                            leadingIcon = {
                                if (sortBy == option) Icon(Icons.Default.Check, contentDescription = null)
                            },
                            onClick = {
                                onSortChange(option)
                                showSortMenu = false
                            }
                        )
                    }
                }
            }

            var showFilterMenu by remember { mutableStateOf(false) }
            Box {
                TextButton(
                    onClick = { showFilterMenu = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (quickFilter.isNotEmpty()) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) {
                    Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        quickFilter.ifEmpty { "Filter" },
                        fontWeight = if (quickFilter.isNotEmpty()) FontWeight.Bold else FontWeight.Medium,
                        fontSize = 14.sp
                    )
                }
                DropdownMenu(expanded = showFilterMenu, onDismissRequest = { showFilterMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("All novels") },
                        leadingIcon = { if (quickFilter.isEmpty()) Icon(Icons.Default.Check, contentDescription = null) },
                        onClick = {
                            onFilterChange("")
                            showFilterMenu = false
                        }
                    )
                    LibraryPrefs.FILTERS.forEach { f ->
                        DropdownMenuItem(
                            text = { Text(f) },
                            leadingIcon = { if (quickFilter == f) Icon(Icons.Default.Check, contentDescription = null) },
                            onClick = {
                                onFilterChange(if (quickFilter == f) "" else f)
                                showFilterMenu = false
                            }
                        )
                    }
                }
            }
        }

    }

    // Batch actions strip (only visible when Batch mode is active)
    if (isBatchMode) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                .padding(8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Selected: ${selectedBookIds.size}",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.padding(start = 8.dp)
            )
            TextButton(onClick = onToggleBatchMode, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Done") }
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
                var showBatchCategoryMenu by remember { mutableStateOf(false) }
                Box {
                    Button(
                        onClick = { showBatchCategoryMenu = true },
                        enabled = selectedBookIds.isNotEmpty(),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
                    ) {
                        Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Shelf", fontSize = 14.sp)
                    }
                    DropdownMenu(expanded = showBatchCategoryMenu, onDismissRequest = { showBatchCategoryMenu = false }) {
                        shelves.forEach { cat ->
                            DropdownMenuItem(
                                text = { Text("Move to $cat") },
                                onClick = {
                                    showBatchCategoryMenu = false
                                    viewModel.library.bulkUpdateCategory(selectedBookIds, cat) { msg ->
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        onClearBatchSelection()
                                    }
                                }
                            )
                        }
                    }
                }
                Button(
                    onClick = {
                        if (selectedBookIds.isNotEmpty()) {
                            viewModel.library.bulkReScrapeBooks(selectedBookIds) { msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                onClearBatchSelection()
                            }
                        }
                    },
                    enabled = selectedBookIds.isNotEmpty(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Update", fontSize = 14.sp)
                }
                Button(
                    onClick = {
                        if (selectedBookIds.isNotEmpty()) {
                            viewModel.library.bulkDeleteBooks(selectedBookIds)
                            onClearBatchSelection()
                        }
                    },
                    enabled = selectedBookIds.isNotEmpty(),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Delete", fontSize = 14.sp)
                }
        }
    }

    // Compact Category Shelves Tab Strip
    ScrollableTabRow(
        selectedTabIndex = categories.indexOf(selectedCategory).coerceAtLeast(0),
        edgePadding = 16.dp,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.primary,
        divider = {},
        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp)
    ) {
        categories.forEach { cat ->
            val count = if (cat == "All") books.size else books.count { it.category.equals(cat, ignoreCase = true) }
            Tab(
                selected = selectedCategory == cat,
                onClick = { onSelectCategory(cat) },
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(cat, fontSize = 14.sp, fontWeight = if (selectedCategory == cat) FontWeight.Bold else FontWeight.Normal)
                        Badge(
                            containerColor = if (selectedCategory == cat) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (selectedCategory == cat) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        ) {
                            Text("$count", fontSize = 14.sp)
                        }
                    }
                }
            )
        }
        Tab(
            selected = false,
            onClick = onShowNewShelfDialog,
            text = { Text("+ Shelf", fontSize = 14.sp, color = MaterialTheme.colorScheme.primary) }
        )
    }
}

/** Everything about the library that isn't search, sort or filter; every entry has a name. */
@Composable
private fun LibraryMenu(
    totalDeleted: Int,
    viewModel: MainViewModel,
    onSelectNovels: () -> Unit,
    onOpenTrash: () -> Unit,
    onShowGlobalStats: () -> Unit,
    onLaunchImport: () -> Unit,
    onLaunchRestore: () -> Unit,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var choosingTheme by remember { mutableStateOf(false) }

    @Composable
    fun Entry(label: String, icon: ImageVector, action: () -> Unit) = DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        onClick = { open = false; action() }
    )

    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("library_menu")) {
            Icon(Icons.Default.MoreVert, contentDescription = "Library menu", tint = MaterialTheme.colorScheme.primary)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Entry("Select novels", Icons.Default.Checklist, onSelectNovels)
            Entry("Import EPUB or TXT", Icons.Default.UploadFile, onLaunchImport)
            if (viewModel.settings.enableReadingStats) Entry("Reading stats", Icons.Default.BarChart, onShowGlobalStats)
            HorizontalDivider()
            Entry("Back up library", Icons.Default.Save) {
                viewModel.library.backupLibrary(context) { success, pathOrError ->
                    if (success) shareLibraryFile(context, File(pathOrError), "application/json")
                    else Toast.makeText(context, "Backup failed: $pathOrError", Toast.LENGTH_LONG).show()
                }
            }
            Entry("Restore a backup", Icons.Default.Restore, onLaunchRestore)
            Entry(if (totalDeleted > 0) "Deleted items ($totalDeleted)" else "Deleted items", Icons.Default.DeleteOutline, onOpenTrash)
            HorizontalDivider()
            Entry("Theme", Icons.Default.Palette) { choosingTheme = true }
            Entry("Settings", Icons.Default.Settings, onNavigateToSettings)
        }
        DropdownMenu(expanded = choosingTheme, onDismissRequest = { choosingTheme = false }) {
            AppTheme.values().forEach { theme ->
                DropdownMenuItem(
                    text = { Text(theme.displayName) },
                    leadingIcon = {
                        if (viewModel.currentTheme == theme) Icon(Icons.Default.Check, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
                    },
                    onClick = {
                        viewModel.settings.updateTheme(theme)
                        choosingTheme = false
                    }
                )
            }
        }
    }
}
