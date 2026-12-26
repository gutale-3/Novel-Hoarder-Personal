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
internal class SitesScreenState(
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
                    } catch (e: Exception) { android.util.Log.w("PluginManagementScreen", "Failed to destroy diagnostic WebView", e) }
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
            placeholder = { Text("Search your sites") },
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
internal fun SectionTitle(text: String) = Text(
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

