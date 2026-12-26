package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.plugin.PluginConfig
import com.example.data.plugin.PluginManager
import com.example.data.plugin.SourceHealthChecker
import com.example.data.scraper.SourceManager
import com.example.ui.components.PluginStudioDialog
import com.example.ui.components.WebInspectorDialog
import com.example.ui.theme.MinTouchTarget
import com.example.ui.theme.TextDefaults
import com.example.util.WebViewFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Sites the app can download from: installed ones, the catalog, and tools to test or add one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginManagementScreen(
    pluginManager: PluginManager,
    onBack: () -> Unit,
    libraryUrls: suspend () -> List<String> = { emptyList() }
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val plugins by pluginManager.plugins.collectAsState()
    val state = remember { SitesScreenState(pluginManager, context, coroutineScope, libraryUrls) }

    var pendingExportPlugin by remember { mutableStateOf<PluginConfig?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null && pendingExportPlugin != null) {
            coroutineScope.launch {
                try {
                    val json = state.pluginManager.exportPluginJson(pendingExportPlugin!!)
                    context.contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(json.toByteArray())
                    }
                    Toast.makeText(context, "Exported ${pendingExportPlugin!!.name} add-on", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    state.errorMessage = "Export failed: ${e.message}"
                } finally {
                    pendingExportPlugin = null
                }
            }
        }
    }

    // Import plugin file launcher
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                try {
                    val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    if (content != null) {
                        val result = state.pluginManager.savePlugin(content)
                        result.onSuccess {
                            Toast.makeText(context, "Add-on '${it.name}' installed successfully!", Toast.LENGTH_SHORT).show()
                        }.onFailure {
                            state.errorMessage = it.message
                        }
                    }
                } catch (e: Exception) {
                    state.errorMessage = e.message
                }
            }
        }
    }

    Scaffold(
        topBar = { SitesTopBar(state, onBack = { if (state.activeTopTab == 2) state.activeTopTab = 0 else onBack() }) }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Site Diagnostics opens from the More menu or a card's Test button, so it has no tab.
            if (state.activeTopTab != 2) {
                TabRow(selectedTabIndex = state.activeTopTab.coerceIn(0, 1)) {
                    Tab(
                        selected = state.activeTopTab == 0,
                        onClick = { state.activeTopTab = 0 },
                        text = { Text("Installed (${plugins.size})") }
                    )
                    Tab(
                        selected = state.activeTopTab == 1,
                        onClick = { state.activeTopTab = 1 },
                        text = { Text("Catalog") }
                    )
                }
            }
            if (state.errorMessage != null) ErrorBanner(state)

            when (state.activeTopTab) {
                0 -> InstalledSites(state, plugins) { plugin ->
                    pendingExportPlugin = plugin
                    exportLauncher.launch("${plugin.id}.json")
                }
                1 -> SiteCatalog(state)
                2 -> SiteDiagnostics(state, plugins)
            }
        }
    }

    SiteDialogs(state, onImportFile = { filePicker.launch(arrayOf("application/json", "text/plain")) })
}

/** Everything the Sites page remembers, and the longer-running things it can do. */
@Stable
private class SitesScreenState(
    val pluginManager: PluginManager,
    val context: Context,
    val coroutineScope: CoroutineScope,
    val libraryUrls: suspend () -> List<String>
) {
    var activeTopTab by mutableIntStateOf(0) // 0 = Installed, 1 = Catalog & Presets, 2 = Diagnostic Lab
    var searchQuery by mutableStateOf("")
    var errorMessage by mutableStateOf<String?>(null)
    var isUpdatingRemote by mutableStateOf(false)
    var pluginToDelete by mutableStateOf<PluginConfig?>(null)
    val catalogPresets = pluginManager.getBuiltInCatalog()

    // Open dialogs
    var showLimitsDialog by mutableStateOf(false)
    var showTemplatePickerDialog by mutableStateOf(false)
    var showPasteJsonDialog by mutableStateOf(false)
    var pasteJsonText by mutableStateOf("")
    var showInspectorDialog by mutableStateOf(false)
    var inspectorInitialUrl by mutableStateOf("")
    var showStudioDialog by mutableStateOf(false)
    var studioConfigToEdit by mutableStateOf<PluginConfig?>(null)
    var studioIsNew by mutableStateOf(false)

    // Checks
    private val healthChecker = SourceHealthChecker(context.applicationContext, pluginManager)
    var healthResults by mutableStateOf(healthChecker.lastResults())
    var healthProgress by mutableStateOf<String?>(null)
    var healthJob: Job? = null
    var diagnosticUrl by mutableStateOf("")
    var isRunningDiagnostic by mutableStateOf(false)
    var diagnosticOutput by mutableStateOf("")
    var diagnosticJob: Job? = null

    /** A personal copy of a built-in site is only written on Save, so cancelling never freezes it at this version. */
    fun openStudio(config: PluginConfig, isNew: Boolean) {
        studioConfigToEdit = config
        studioIsNew = isNew
        showStudioDialog = true
    }

    fun restoreOriginal(plugin: PluginConfig) {
        coroutineScope.launch {
            pluginManager.deletePlugin(plugin.id)
            Toast.makeText(context, "Restored original ${plugin.name}", Toast.LENGTH_SHORT).show()
        }
    }

    fun updateFromRemote() {
        isUpdatingRemote = true
        coroutineScope.launch {
            pluginManager.updateFromRemote()
                .onSuccess { summary ->
                    val msg = when {
                        summary.updated.isNotEmpty() -> "Updated: ${summary.updated.joinToString()}"
                        summary.failed.isNotEmpty() -> "Some add-ons failed: ${summary.failed.joinToString()}"
                        else -> "All site add-ons are up to date"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
                .onFailure { errorMessage = "Update check failed: ${it.message}" }
            isUpdatingRemote = false
        }
    }

    fun checkAllSites() {
        healthJob?.cancel()
        healthJob = coroutineScope.launch {
            val urls = libraryUrls()
            val targets = pluginManager.plugins.value.filter { it.isEnabled }
            targets.forEachIndexed { i, plugin ->
                healthProgress = "Checking ${plugin.name} (${i + 1}/${targets.size})…"
                val r = healthChecker.check(plugin, urls)
                healthResults = healthResults + (plugin.id to r)
            }
            healthProgress = null
        }
    }

    fun runDiagnostic() {
        val url = diagnosticUrl.trim()
        if (url.isBlank()) return
        isRunningDiagnostic = true
        diagnosticOutput = "=== STARTING SITE DIAGNOSTIC ===\nTarget URL: $url\n"

        diagnosticJob?.cancel()
        diagnosticJob = coroutineScope.launch(Dispatchers.IO) {
            var testWebView: WebView? = null
            try {
                withTimeout(180_000L) {
                    val scraper = SourceManager.getSourceForUrl(url, pluginManager)
                    withContext(Dispatchers.Main) {
                        diagnosticOutput += "\n[STEP 1] Source Match: ${scraper.sourceName}\n"
                        diagnosticOutput += "\n[STEP 2] Scraping Metadata...\n"
                        testWebView = WebViewFactory.create(context)
                    }

                    val book = scraper.scrapeBookInfo(testWebView!!, url)
                    withContext(Dispatchers.Main) {
                        diagnosticOutput += "  • Title: ${book.title}\n  • Author: ${book.author}\n  • Cover: ${book.coverUrl ?: "none"}\n"
                        diagnosticOutput += "\n[STEP 3] Scraping Table of Contents (Chapter List)...\n"
                    }

                    val chapterUrls = scraper.scrapeChapterList(testWebView!!, url)
                    withContext(Dispatchers.Main) {
                        diagnosticOutput += "  • Total Chapters Found: ${chapterUrls.size}\n"
                        if (chapterUrls.isNotEmpty()) {
                            diagnosticOutput += "  • First 3 Chapters:\n"
                            chapterUrls.take(3).forEachIndexed { i, u -> diagnosticOutput += "    [${i+1}] $u\n" }
                        }
                    }

                    if (chapterUrls.isNotEmpty()) {
                        val firstCh = chapterUrls.first()
                        withContext(Dispatchers.Main) {
                            diagnosticOutput += "\n[STEP 4] Scraping Chapter Content ($firstCh)...\n"
                        }
                        val content = scraper.scrapeChapterContent(testWebView!!, firstCh) { false }
                        withContext(Dispatchers.Main) {
                            diagnosticOutput += "  • Chapter Title: ${content.first}\n"
                            diagnosticOutput += "  • Text Length: ${content.second.length} characters\n"
                            diagnosticOutput += "  • Snippet Preview:\n------------------------------------\n${content.second.take(300)}\n------------------------------------\n"
                            diagnosticOutput += "\n=== DIAGNOSTIC FINISHED SUCCESSFULLY ==="
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    diagnosticOutput += "\n[DIAGNOSTIC ERROR] ${e::class.simpleName}: ${e.message}\n"
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    try {
                        testWebView?.stopLoading()
                        testWebView?.destroy()
                    } catch (e: Exception) { android.util.Log.w("PluginManagementScreen", "PluginManagementScreen error", e) }
                    isRunningDiagnostic = false
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SitesTopBar(state: SitesScreenState, onBack: () -> Unit) = with(state) {
    TopAppBar(
        title = {
            Text(
                if (activeTopTab == 2) "Site Diagnostics" else "Sites & Add-ons",
                maxLines = 1,
                overflow = TextDefaults.OVERFLOW
            )
        },
        navigationIcon = {
            IconButton(onClick = onBack, modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        },
        actions = {
            if (isUpdatingRemote) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(horizontal = 12.dp).size(20.dp),
                    strokeWidth = 2.dp
                )
            }
            if (activeTopTab != 2) {
                TextButton(
                    onClick = { showTemplatePickerDialog = true },
                    modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add site")
                }
            }
            SitesMenu(state)
        }
    )
}

@Composable
private fun SitesMenu(state: SitesScreenState) = with(state) {
    var showTopMoreMenu by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { showTopMoreMenu = true },
            modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget)
        ) {
            Icon(Icons.Default.MoreVert, contentDescription = "More site options")
        }
        DropdownMenu(
            expanded = showTopMoreMenu,
            onDismissRequest = { showTopMoreMenu = false }
        ) {
            DropdownMenuItem(
                text = { Text("Update site add-ons") },
                leadingIcon = { Icon(Icons.Default.CloudDownload, contentDescription = null) },
                enabled = !isUpdatingRemote,
                onClick = {
                    showTopMoreMenu = false
                    updateFromRemote()
                }
            )
            DropdownMenuItem(
                text = { Text("Download speed limits") },
                leadingIcon = { Icon(Icons.Default.Speed, contentDescription = null) },
                onClick = {
                    showTopMoreMenu = false
                    showLimitsDialog = true
                }
            )
            DropdownMenuItem(
                text = { Text("Site diagnostics") },
                leadingIcon = { Icon(Icons.Default.Build, contentDescription = null) },
                onClick = {
                    showTopMoreMenu = false
                    activeTopTab = 2
                }
            )
            DropdownMenuItem(
                text = { Text("Inspect web page") },
                leadingIcon = { Icon(Icons.Default.TravelExplore, contentDescription = null) },
                onClick = {
                    showTopMoreMenu = false
                    inspectorInitialUrl = ""
                    showInspectorDialog = true
                }
            )
        }
    }
}

@Composable
private fun ErrorBanner(state: SitesScreenState) = with(state) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(10.dp)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                errorMessage ?: "",
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { errorMessage = null }) {
                Icon(Icons.Default.Close, contentDescription = "Dismiss")
            }
        }
    }
}

@Composable
private fun InstalledSites(state: SitesScreenState, plugins: List<PluginConfig>, onExport: (PluginConfig) -> Unit) = with(state) {
    val shown = remember(plugins, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) plugins
        else plugins.filter { p ->
            (listOf(p.name, p.id, p.baseUrl) + p.extraHosts).any { it.lowercase().contains(q) }
        }
    }
    val (builtIn, custom) = shown.partition { it.isBuiltIn }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text("Search installed sites by name or domain...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Clear, contentDescription = "Clear")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp)
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (shown.isEmpty()) {
                item {
                    Text(
                        "No installed site matches \"${searchQuery.trim()}\".",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp)
                    )
                }
            }
            // Your own sites only take up space once you have some.
            if (custom.isNotEmpty()) {
                item { SectionTitle("My sites (${custom.size})") }
                items(custom, key = { it.id }) { SiteCard(state, it, onExport) }
            }
            if (builtIn.isNotEmpty()) {
                item { SectionTitle("Built-in sites (${builtIn.size})") }
                items(builtIn, key = { it.id }) { SiteCard(state, it, onExport) }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) = Text(
    text,
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(top = 4.dp)
)

@Composable
private fun SiteCard(state: SitesScreenState, plugin: PluginConfig, onExport: (PluginConfig) -> Unit) = with(state) {
    PluginCardItem(
        plugin = plugin,
        isBuiltIn = plugin.isBuiltIn,
        health = healthResults[plugin.id],
        onToggle = { enabled ->
            coroutineScope.launch { pluginManager.togglePlugin(plugin.id, enabled) }
        },
        onEdit = {
            openStudio(plugin, isNew = false)
        },
        onDuplicate = {
            coroutineScope.launch {
                pluginManager.duplicatePlugin(plugin.id)
                    .onSuccess {
                        Toast.makeText(context, if (plugin.isBuiltIn) "Cloned '${plugin.name}' to custom add-ons" else "Duplicated '${plugin.name}'", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { errorMessage = it.message }
            }
        },
        onExport = {
            onExport(plugin)
        },
        onCopyJson = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Plugin JSON", pluginManager.exportPluginJson(plugin)))
            Toast.makeText(context, "Copied JSON to clipboard", Toast.LENGTH_SHORT).show()
        },
        onTest = {
            diagnosticUrl = "https://${plugin.baseUrl}"
            activeTopTab = 2
        },
        onDelete = {
            if (plugin.isBuiltIn) restoreOriginal(plugin) else pluginToDelete = plugin
        }
    )
}

@Composable
private fun SiteCatalog(state: SitesScreenState) = with(state) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AutoStories, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text("Curated Site Add-ons Gallery", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Pre-configured, battle-tested scrapers for top novel platforms. Tap 'Install / Customize' to customize any site in the Visual Studio.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
        }

        items(catalogPresets, key = { it.id }) { preset ->
            CatalogCard(state, preset)
        }
    }
}

@Composable
private fun CatalogCard(state: SitesScreenState, preset: PluginConfig) = with(state) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(preset.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                SuggestionChip(
                    onClick = { },
                    label = { Text(preset.baseUrl, fontSize = 14.sp) }
                )
            }

            if (preset.description.isNotBlank()) {
                Text(preset.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // Tags & features
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                if (preset.tocPaginationMode == "query") {
                    AssistChip(onClick = {}, label = { Text("Paginated TOC", fontSize = 14.sp) })
                }
                if (preset.junkSelectors.isNotEmpty()) {
                    AssistChip(onClick = {}, label = { Text("Ad Filtering", fontSize = 14.sp) })
                }
                if (preset.customTocJs != null) {
                    AssistChip(onClick = {}, label = { Text("API Engine", fontSize = 14.sp) })
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        openStudio(preset.copy(
                            id = "${preset.id}_custom",
                            name = "${preset.name} (Custom)",
                            isBuiltIn = false
                        ), isNew = true)
                    }
                ) {
                    Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Customize in Studio")
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = {
                        coroutineScope.launch {
                            if (pluginManager.plugins.value.any { it.id == preset.id }) {
                                // Saving over a built-in would pin this older copy
                                // and block its updates.
                                Toast.makeText(context, "${preset.name} is already installed", Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            val saved = pluginManager.savePluginConfig(preset.copy(isBuiltIn = false))
                            Toast.makeText(
                                context,
                                if (saved.isSuccess) "Installed ${preset.name} Add-on!" else "Couldn't install ${preset.name}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Install")
                }
            }
        }
    }
}

@Composable
private fun SiteDiagnostics(state: SitesScreenState, plugins: List<PluginConfig>) = with(state) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        SourceHealthCard(
            results = plugins.filter { it.isEnabled }.mapNotNull { p -> healthResults[p.id]?.let { p to it } },
            progress = healthProgress,
            onCheckAll = {
                checkAllSites()
            },
            onCancel = {
                healthJob?.cancel()
                healthProgress = null
            }
        )

        Text("Site Connection Diagnostics", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        Text(
            "Validate any novel URL against all installed add-ons and scrapers. Tests metadata parsing, TOC link extraction, and first chapter scraping without saving to library.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = diagnosticUrl,
            onValueChange = { diagnosticUrl = it },
            label = { Text("Novel or Chapter URL") },
            placeholder = { Text("https://royalroad.com/fiction/12345/...") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { runDiagnostic() },
                enabled = !isRunningDiagnostic && diagnosticUrl.isNotBlank()
            ) {
                if (isRunningDiagnostic) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Testing...")
                } else {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Run Diagnostic")
                }
            }

            if (isRunningDiagnostic) {
                OutlinedButton(onClick = {
                    diagnosticJob?.cancel()
                    isRunningDiagnostic = false
                    diagnosticOutput += "\n[Cancelled by user]\n"
                }) { Text("Cancel") }
            } else if (diagnosticOutput.isNotBlank()) {
                TextButton(onClick = { diagnosticOutput = "" }) { Text("Clear Output") }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SelectionContainer {
                    Text(
                        text = if (diagnosticOutput.isBlank()) "Enter a novel URL and tap 'Run Diagnostic'..." else diagnosticOutput,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SiteDialogs(state: SitesScreenState, onImportFile: () -> Unit) = with(state) {
    if (showLimitsDialog) com.example.ui.components.DownloadLimitsDialog(pluginManager) { showLimitsDialog = false }
    if (showTemplatePickerDialog) TemplatePicker(state, onImportFile)
    if (showPasteJsonDialog) PasteJsonDialog(state)

    // Modal: Plugin Studio Dialog (Interactive Form + JSON Editor + Live Tester)
    if (showStudioDialog && studioConfigToEdit != null) {
        PluginStudioDialog(
            initialConfig = studioConfigToEdit!!,
            isNewPlugin = studioIsNew,
            pluginManager = pluginManager,
            onDismiss = {
                showStudioDialog = false
                studioConfigToEdit = null
            },
            onSave = { updated ->
                coroutineScope.launch {
                    pluginManager.savePluginConfig(updated)
                        .onSuccess {
                            showStudioDialog = false
                            studioConfigToEdit = null
                            Toast.makeText(context, "Saved '${updated.name}' add-on!", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { errorMessage = "Save failed: ${it.message}" }
                }
            }
        )
    }

    // Modal: Live Web Inspector & Selector Lab
    if (showInspectorDialog) {
        WebInspectorDialog(
            initialUrl = inspectorInitialUrl,
            onDismiss = { showInspectorDialog = false },
            onCreatePluginFromInspector = { prefilled ->
                showInspectorDialog = false
                openStudio(prefilled, isNew = true)
            }
        )
    }

    // Modal: Confirm Delete Dialog
    if (pluginToDelete != null) {
        AlertDialog(
            onDismissRequest = { pluginToDelete = null },
            title = { Text("Delete Add-on") },
            text = { Text("Are you sure you want to delete '${pluginToDelete?.name}'? If this was a built-in add-on, its factory version will be restored.") },
            confirmButton = {
                Button(
                    onClick = {
                        val target = pluginToDelete
                        if (target != null) {
                            coroutineScope.launch {
                                pluginManager.deletePlugin(target.id)
                                pluginToDelete = null
                                Toast.makeText(context, "Deleted ${target.name}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pluginToDelete = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun TemplatePicker(state: SitesScreenState, onImportFile: () -> Unit) = with(state) {
    AlertDialog(
        onDismissRequest = { showTemplatePickerDialog = false },
        title = { Text("Create New Site Add-on", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Select a template to configure your add-on:", style = MaterialTheme.typography.bodySmall)

                TemplateChoice("Standard Novel Site", "For single-page TOC sites with standard CSS selectors", Icons.Default.MenuBook) {
                    showTemplatePickerDialog = false
                    openStudio(pluginManager.createDefaultPlugin("standard"), isNew = true)
                }
                TemplateChoice("Paginated Table of Contents", "For novel sites with multi-page chapter lists (?page=1, 2, ...)", Icons.Default.FilterList) {
                    showTemplatePickerDialog = false
                    openStudio(pluginManager.createDefaultPlugin("paginated"), isNew = true)
                }
                TemplateChoice("Single-Page App / JS Heavy", "For client-rendered sites requiring content readiness probes", Icons.Default.Javascript) {
                    showTemplatePickerDialog = false
                    openStudio(pluginManager.createDefaultPlugin("spa"), isNew = true)
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    OutlinedButton(onClick = {
                        showTemplatePickerDialog = false
                        onImportFile()
                    }) {
                        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Import File")
                    }
                    OutlinedButton(onClick = {
                        showTemplatePickerDialog = false
                        pasteJsonText = ""
                        showPasteJsonDialog = true
                    }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Paste JSON")
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { showTemplatePickerDialog = false }) { Text("Cancel") }
        }
    )
}

@Composable
private fun TemplateChoice(title: String, description: String, icon: ImageVector, onUse: () -> Unit) = ListItem(
    headlineContent = { Text(title, fontWeight = FontWeight.Bold) },
    supportingContent = { Text(description) },
    leadingContent = { Icon(icon, contentDescription = null) },
    modifier = Modifier
        .clip(RoundedCornerShape(10.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
    trailingContent = { Button(onClick = onUse) { Text("Use") } }
)

@Composable
private fun PasteJsonDialog(state: SitesScreenState) = with(state) {
    AlertDialog(
        onDismissRequest = { showPasteJsonDialog = false },
        title = { Text("Paste Add-on JSON") },
        text = {
            OutlinedTextField(
                value = pasteJsonText,
                onValueChange = { pasteJsonText = it },
                label = { Text("JSON String") },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp)
            )
        },
        confirmButton = {
            Button(onClick = {
                coroutineScope.launch {
                    pluginManager.savePlugin(pasteJsonText)
                        .onSuccess {
                            showPasteJsonDialog = false
                            Toast.makeText(context, "Installed '${it.name}' add-on", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { errorMessage = it.message }
                }
            }) { Text("Install") }
        },
        dismissButton = {
            TextButton(onClick = { showPasteJsonDialog = false }) { Text("Cancel") }
        }
    )
}

@Composable
private fun PluginCardItem(
    plugin: PluginConfig,
    isBuiltIn: Boolean,
    health: SourceHealthChecker.Result? = null,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onExport: () -> Unit,
    onCopyJson: () -> Unit,
    onTest: () -> Unit,
    onDelete: () -> Unit
) {
    var showMoreMenu by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        plugin.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        plugin.baseUrl + if (plugin.extraHosts.isNotEmpty()) " (+${plugin.extraHosts.size})" else "",
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Switch(checked = plugin.isEnabled, onCheckedChange = onToggle)
            }

            if (health != null) {
                HealthLine(health)
            }

            if (plugin.description.isNotBlank()) {
                Text(
                    plugin.description,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onTest,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Test site", fontSize = 14.sp)
                }

                Box {
                    TextButton(
                        onClick = { showMoreMenu = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("Options", fontSize = 14.sp)
                        Spacer(modifier = Modifier.width(2.dp))
                        Icon(Icons.Default.MoreVert, contentDescription = "Site options", modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(
                        expanded = showMoreMenu,
                        onDismissRequest = { showMoreMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Edit site") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = { showMoreMenu = false; onEdit() }
                        )
                        DropdownMenuItem(
                            text = { Text("Duplicate") },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                            onClick = { showMoreMenu = false; onDuplicate() }
                        )
                        DropdownMenuItem(
                            text = { Text("Export JSON") },
                            leadingIcon = { Icon(Icons.Default.FileDownload, contentDescription = null) },
                            onClick = { showMoreMenu = false; onExport() }
                        )
                        DropdownMenuItem(
                            text = { Text("Copy JSON") },
                            leadingIcon = { Icon(Icons.Default.Code, contentDescription = null) },
                            onClick = { showMoreMenu = false; onCopyJson() }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(if (isBuiltIn) "Restore default" else "Delete site") },
                            leadingIcon = {
                                Icon(
                                    if (isBuiltIn) Icons.Default.Refresh else Icons.Default.Delete,
                                    contentDescription = null,
                                    tint = if (isBuiltIn) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = { showMoreMenu = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthLine(result: SourceHealthChecker.Result) {
    val (label, color) = when (result.status) {
        SourceHealthChecker.Status.OK -> "✅ Working" to MaterialTheme.colorScheme.primary
        SourceHealthChecker.Status.BLOCKED -> "🛡️ Needs verification" to MaterialTheme.colorScheme.tertiary
        SourceHealthChecker.Status.BROKEN -> "❌ Broken at ${result.stage}" to MaterialTheme.colorScheme.error
        SourceHealthChecker.Status.NO_TEST_URL -> "➖ Not tested" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val ago = android.text.format.DateUtils.getRelativeTimeSpanString(result.checkedAt).toString()
    Column {
        Text("$label · $ago", style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.SemiBold)
        if (result.status != SourceHealthChecker.Status.OK && result.message.isNotBlank()) {
            Text(
                result.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SourceHealthCard(
    results: List<Pair<PluginConfig, SourceHealthChecker.Result>>,
    progress: String?,
    onCheckAll: () -> Unit,
    onCancel: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Source Health", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Tests every enabled site against a known book (or one from your library).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (progress == null) {
                    Button(onClick = onCheckAll) { Text("Check all") }
                } else {
                    OutlinedButton(onClick = onCancel) { Text("Stop") }
                }
            }
            if (progress != null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(progress, style = MaterialTheme.typography.bodySmall)
            }
            if (results.isNotEmpty()) {
                val ok = results.count { it.second.status == SourceHealthChecker.Status.OK }
                Text("$ok of ${results.size} checked sites working", style = MaterialTheme.typography.labelMedium)
                results.filter { it.second.status != SourceHealthChecker.Status.OK }.forEach { (plugin, r) ->
                    Text("• ${plugin.name}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    HealthLine(r)
                }
            }
        }
    }
}
