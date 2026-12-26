package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.example.data.plugin.PluginConfig
import com.example.data.plugin.PluginExecutionEngine
import com.example.data.plugin.PluginManager
import com.example.util.WebViewFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginStudioDialog(
    initialConfig: PluginConfig,
    isNewPlugin: Boolean,
    pluginManager: PluginManager,
    onDismiss: () -> Unit,
    onSave: (PluginConfig) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var activeTab by remember { mutableIntStateOf(0) } // 0 = Visual Builder, 1 = JSON Code, 2 = Live Tester

    // Form states
    var id by remember { mutableStateOf(initialConfig.id) }
    var name by remember { mutableStateOf(initialConfig.name) }
    var version by remember { mutableStateOf(initialConfig.version) }
    var baseUrl by remember { mutableStateOf(initialConfig.baseUrl) }
    var extraHostsText by remember { mutableStateOf(initialConfig.extraHosts.joinToString(", ")) }
    var author by remember { mutableStateOf(initialConfig.author) }
    var description by remember { mutableStateOf(initialConfig.description) }

    // Selectors
    var titleSelector by remember { mutableStateOf(initialConfig.titleSelector) }
    var authorSelector by remember { mutableStateOf(initialConfig.authorSelector) }
    var synopsisSelector by remember { mutableStateOf(initialConfig.synopsisSelector) }
    var coverSelector by remember { mutableStateOf(initialConfig.coverSelector) }

    // Chapter List & TOC
    var chapterListSelector by remember { mutableStateOf(initialConfig.chapterListSelector) }
    var reverseOrder by remember { mutableStateOf(initialConfig.reverseOrder) }
    var linkFilterRegex by remember { mutableStateOf(initialConfig.chapterLinkFilterRegex) }
    var linkExcludeRegex by remember { mutableStateOf(initialConfig.chapterLinkExcludeRegex) }
    var tocPaginationMode by remember { mutableStateOf(initialConfig.tocPaginationMode) }
    var tocPageParam by remember { mutableStateOf(initialConfig.tocPageParam) }
    var tocFirstPage by remember { mutableIntStateOf(initialConfig.tocFirstPage) }
    var tocLastPageSelector by remember { mutableStateOf(initialConfig.tocLastPageSelector) }
    var tocMaxPages by remember { mutableIntStateOf(initialConfig.tocMaxPages) }

    // Chapter Reader Content
    var chapterTitleSelector by remember { mutableStateOf(initialConfig.chapterTitleSelector) }
    var chapterBodySelector by remember { mutableStateOf(initialConfig.chapterBodySelector) }
    var chapterReadySelector by remember { mutableStateOf(initialConfig.chapterReadySelector) }
    var junkSelectorsText by remember { mutableStateOf(initialConfig.junkSelectors.joinToString(", ")) }
    var requestDelayMs by remember { mutableIntStateOf(initialConfig.requestDelayMs) }
    var customUserAgent by remember { mutableStateOf(initialConfig.customUserAgent) }

    // Advanced Scripts
    var customJs by remember { mutableStateOf(initialConfig.customJs ?: "") }
    var customTocJs by remember { mutableStateOf(initialConfig.customTocJs ?: "") }
    var customChapterJs by remember { mutableStateOf(initialConfig.customChapterJs ?: "") }

    // JSON editor text state
    var jsonEditorText by remember { mutableStateOf(pluginManager.exportPluginJson(initialConfig)) }
    var jsonError by remember { mutableStateOf<String?>(null) }

    // Live Tester state
    var testUrl by remember {
        mutableStateOf(
            if (initialConfig.baseUrl.isNotBlank() && initialConfig.baseUrl != "example.com") {
                "https://${initialConfig.baseUrl}"
            } else ""
        )
    }
    var isTesting by remember { mutableStateOf(false) }
    var testLogs by remember { mutableStateOf("") }
    var testBookCover by remember { mutableStateOf<String?>(null) }
    var testJob by remember { mutableStateOf<Job?>(null) }

    // Fields the editor doesn't show (search, browse, language, TOC URL template, test URL,
    // enabled state…) are carried over from here instead of being reset to defaults.
    var baseConfig by remember { mutableStateOf(initialConfig) }

    fun buildCurrentConfig(): PluginConfig {
        val extraHosts = extraHostsText.split(",").map { it.trim() }.filter { it.isNotBlank() }
        val junkList = junkSelectorsText.split(",").map { it.trim() }.filter { it.isNotBlank() }
        return baseConfig.copy(
            id = id.trim(),
            name = name.trim(),
            version = version.trim().ifBlank { "1.0.0" },
            baseUrl = baseUrl.trim(),
            author = author.trim().ifBlank { "User" },
            description = description.trim(),
            titleSelector = titleSelector.trim(),
            authorSelector = authorSelector.trim(),
            synopsisSelector = synopsisSelector.trim(),
            coverSelector = coverSelector.trim(),
            chapterListSelector = chapterListSelector.trim(),
            chapterTitleSelector = chapterTitleSelector.trim(),
            chapterBodySelector = chapterBodySelector.trim(),
            customJs = customJs.trim().ifBlank { null },
            extraHosts = extraHosts,
            tocPaginationMode = tocPaginationMode,
            tocPageParam = tocPageParam.trim(),
            tocFirstPage = tocFirstPage,
            tocLastPageSelector = tocLastPageSelector.trim(),
            tocMaxPages = tocMaxPages,
            customTocJs = customTocJs.trim().ifBlank { null },
            customChapterJs = customChapterJs.trim().ifBlank { null },
            chapterReadySelector = chapterReadySelector.trim(),
            requestDelayMs = requestDelayMs,
            junkSelectors = junkList,
            reverseOrder = reverseOrder,
            chapterLinkFilterRegex = linkFilterRegex.trim(),
            chapterLinkExcludeRegex = linkExcludeRegex.trim(),
            customUserAgent = customUserAgent.trim(),
            isBuiltIn = false
        )
    }

    fun syncFromCurrentConfig() {
        val cfg = buildCurrentConfig()
        jsonEditorText = pluginManager.exportPluginJson(cfg)
    }

    fun syncFromJson(jsonStr: String): Boolean {
        return try {
            val cfg = pluginManager.validatePluginJson(jsonStr)
            baseConfig = cfg
            id = cfg.id
            name = cfg.name
            version = cfg.version
            baseUrl = cfg.baseUrl
            extraHostsText = cfg.extraHosts.joinToString(", ")
            author = cfg.author
            description = cfg.description
            titleSelector = cfg.titleSelector
            authorSelector = cfg.authorSelector
            synopsisSelector = cfg.synopsisSelector
            coverSelector = cfg.coverSelector
            chapterListSelector = cfg.chapterListSelector
            chapterTitleSelector = cfg.chapterTitleSelector
            chapterBodySelector = cfg.chapterBodySelector
            customJs = cfg.customJs ?: ""
            tocPaginationMode = cfg.tocPaginationMode
            tocPageParam = cfg.tocPageParam
            tocFirstPage = cfg.tocFirstPage
            tocLastPageSelector = cfg.tocLastPageSelector
            tocMaxPages = cfg.tocMaxPages
            customTocJs = cfg.customTocJs ?: ""
            customChapterJs = cfg.customChapterJs ?: ""
            chapterReadySelector = cfg.chapterReadySelector
            requestDelayMs = cfg.requestDelayMs
            junkSelectorsText = cfg.junkSelectors.joinToString(", ")
            reverseOrder = cfg.reverseOrder
            linkFilterRegex = cfg.chapterLinkFilterRegex
            linkExcludeRegex = cfg.chapterLinkExcludeRegex
            customUserAgent = cfg.customUserAgent
            jsonError = null
            true
        } catch (e: Exception) {
            jsonError = e.message ?: "Invalid JSON"
            false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(8.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header Bar
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                if (isNewPlugin) "Create Site Add-on" else "Edit Add-on: $name",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                            Text(
                                if (baseUrl.isNotBlank()) baseUrl else "Novel Website Plugin",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close")
                        }
                    },
                    actions = {
                        Button(
                            onClick = {
                                if (activeTab == 1) {
                                    if (!syncFromJson(jsonEditorText)) {
                                        Toast.makeText(context, "Fix JSON errors before saving", Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                }
                                val configToSave = buildCurrentConfig()
                                if (configToSave.id.isBlank() || configToSave.name.isBlank() || configToSave.baseUrl.isBlank()) {
                                    Toast.makeText(context, "ID, Name, and Base URL are required.", Toast.LENGTH_SHORT).show()
                                    activeTab = 0
                                    return@Button
                                }
                                onSave(configToSave)
                            },
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Save")
                        }
                    }
                )

                // Tabs: Visual Builder, JSON Code, Live Tester
                TabRow(selectedTabIndex = activeTab) {
                    Tab(
                        selected = activeTab == 0,
                        onClick = {
                            if (activeTab == 1) syncFromJson(jsonEditorText)
                            activeTab = 0
                        },
                        text = { Text("Visual Studio") },
                        icon = { Icon(Icons.Default.Build, contentDescription = null) }
                    )
                    Tab(
                        selected = activeTab == 1,
                        onClick = {
                            syncFromCurrentConfig()
                            activeTab = 1
                        },
                        text = { Text("JSON Code") },
                        icon = { Icon(Icons.Default.Code, contentDescription = null) }
                    )
                    Tab(
                        selected = activeTab == 2,
                        onClick = {
                            if (activeTab == 1) syncFromJson(jsonEditorText)
                            activeTab = 2
                        },
                        text = { Text("Live Tester") },
                        icon = { Icon(Icons.Default.PlayArrow, contentDescription = null) }
                    )
                }

                // Tab Contents
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    when (activeTab) {
                        0 -> VisualBuilderTab(
                            id = id, onIdChange = { id = it },
                            name = name, onNameChange = { name = it },
                            baseUrl = baseUrl, onBaseUrlChange = { baseUrl = it },
                            extraHostsText = extraHostsText, onExtraHostsChange = { extraHostsText = it },
                            author = author, onAuthorChange = { author = it },
                            version = version, onVersionChange = { version = it },
                            description = description, onDescriptionChange = { description = it },
                            titleSelector = titleSelector, onTitleSelectorChange = { titleSelector = it },
                            authorSelector = authorSelector, onAuthorSelectorChange = { authorSelector = it },
                            synopsisSelector = synopsisSelector, onSynopsisSelectorChange = { synopsisSelector = it },
                            coverSelector = coverSelector, onCoverSelectorChange = { coverSelector = it },
                            chapterListSelector = chapterListSelector, onChapterListSelectorChange = { chapterListSelector = it },
                            reverseOrder = reverseOrder, onReverseOrderChange = { reverseOrder = it },
                            linkFilterRegex = linkFilterRegex, onLinkFilterRegexChange = { linkFilterRegex = it },
                            linkExcludeRegex = linkExcludeRegex, onLinkExcludeRegexChange = { linkExcludeRegex = it },
                            tocPaginationMode = tocPaginationMode, onTocPaginationModeChange = { tocPaginationMode = it },
                            tocPageParam = tocPageParam, onTocPageParamChange = { tocPageParam = it },
                            tocFirstPage = tocFirstPage, onTocFirstPageChange = { tocFirstPage = it },
                            tocLastPageSelector = tocLastPageSelector, onTocLastPageSelectorChange = { tocLastPageSelector = it },
                            tocMaxPages = tocMaxPages, onTocMaxPagesChange = { tocMaxPages = it },
                            chapterTitleSelector = chapterTitleSelector, onChapterTitleSelectorChange = { chapterTitleSelector = it },
                            chapterBodySelector = chapterBodySelector, onChapterBodySelectorChange = { chapterBodySelector = it },
                            chapterReadySelector = chapterReadySelector, onChapterReadySelectorChange = { chapterReadySelector = it },
                            junkSelectorsText = junkSelectorsText, onJunkSelectorsChange = { junkSelectorsText = it },
                            requestDelayMs = requestDelayMs, onRequestDelayChange = { requestDelayMs = it },
                            customUserAgent = customUserAgent, onCustomUserAgentChange = { customUserAgent = it }
                        )

                        1 -> JsonEditorTab(
                            jsonText = jsonEditorText,
                            onJsonTextChange = {
                                jsonEditorText = it
                                jsonError = null
                            },
                            errorMessage = jsonError,
                            onFormat = {
                                try {
                                    val cfg = pluginManager.validatePluginJson(jsonEditorText)
                                    jsonEditorText = pluginManager.exportPluginJson(cfg)
                                    jsonError = null
                                    Toast.makeText(context, "Formatted JSON", Toast.LENGTH_SHORT).show()
                                } catch (e: Exception) {
                                    jsonError = e.message
                                }
                            },
                            onCopy = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Plugin JSON", jsonEditorText))
                                Toast.makeText(context, "Copied JSON to clipboard", Toast.LENGTH_SHORT).show()
                            }
                        )

                        2 -> LiveTesterTab(
                            testUrl = testUrl,
                            onTestUrlChange = { testUrl = it },
                            isTesting = isTesting,
                            testLogs = testLogs,
                            testBookCover = testBookCover,
                            onStartTest = {
                                val url = testUrl.trim()
                                if (url.isBlank()) return@LiveTesterTab
                                isTesting = true
                                testLogs = "=== STARTING LIVE PLUGIN TEST ===\nURL: $url\n"
                                testBookCover = null

                                val currentConfig = buildCurrentConfig()
                                testJob?.cancel()
                                testJob = coroutineScope.launch(Dispatchers.IO) {
                                    var testWebView: WebView? = null
                                    try {
                                        withTimeout(120_000L) {
                                            val engine = PluginExecutionEngine(currentConfig)
                                            withContext(Dispatchers.Main) {
                                                testLogs += "Scraper Engine: ${currentConfig.name} (Plugin ID: ${currentConfig.id})\n"
                                                testLogs += "\n[TEST 1] Extracting Book Info...\n"
                                                testWebView = WebViewFactory.create(context)
                                            }

                                            val book = engine.scrapeBookInfo(testWebView!!, url)
                                            withContext(Dispatchers.Main) {
                                                testLogs += "  ✓ Title: ${book.title}\n"
                                                testLogs += "  ✓ Author: ${book.author}\n"
                                                testLogs += "  ✓ Synopsis: ${book.synopsis.take(120)}...\n"
                                                testLogs += "  ✓ Cover URL: ${book.coverUrl ?: "None found"}\n"
                                                testBookCover = book.coverUrl
                                                testLogs += "\n[TEST 2] Scraping Chapter List (TOC)...\n"
                                            }

                                            val chapters = engine.scrapeChapterList(testWebView!!, url)
                                            withContext(Dispatchers.Main) {
                                                testLogs += "  ✓ Total Chapters Extracted: ${chapters.size}\n"
                                                if (chapters.isNotEmpty()) {
                                                    testLogs += "    First: ${chapters.first()}\n"
                                                    if (chapters.size > 1) {
                                                        testLogs += "    Last:  ${chapters.last()}\n"
                                                    }
                                                    testLogs += "\n[TEST 3] Scraping Chapter 1 Content...\n"
                                                } else {
                                                    testLogs += "  ⚠️ Warning: No chapters found. Check chapterListSelector.\n"
                                                }
                                            }

                                            if (chapters.isNotEmpty()) {
                                                val chContent = engine.scrapeChapterContent(testWebView!!, chapters.first()) { false }
                                                withContext(Dispatchers.Main) {
                                                    testLogs += "  ✓ Chapter Title: ${chContent.first}\n"
                                                    testLogs += "  ✓ Clean Body Length: ${chContent.second.length} characters\n"
                                                    testLogs += "  ✓ Preview (first 250 chars):\n------------------------------------\n"
                                                    testLogs += chContent.second.take(250) + "...\n------------------------------------\n"
                                                    testLogs += "\n🎉 ALL TESTS COMPLETED SUCCESSFULLY! Configuration is working."
                                                }
                                            }
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            testLogs += "\n❌ TEST FAILED: ${e::class.simpleName}: ${e.message}\n"
                                        }
                                    } finally {
                                        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                                            try {
                                                testWebView?.stopLoading()
                                                testWebView?.destroy()
                                            } catch (e: Exception) { android.util.Log.w("PluginStudioDialog", "Failed to tear down plugin test WebView", e) }
                                            isTesting = false
                                        }
                                    }
                                }
                            },
                            onCancelTest = {
                                testJob?.cancel()
                                isTesting = false
                                testLogs += "\n[Test cancelled by user]\n"
                            }
                        )
                    }
                }
            }
        }
    }
}

