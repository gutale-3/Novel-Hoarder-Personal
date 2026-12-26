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
import androidx.compose.material.icons.automirrored.filled.*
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

@Composable
internal fun VisualBuilderTab(
    id: String, onIdChange: (String) -> Unit,
    name: String, onNameChange: (String) -> Unit,
    baseUrl: String, onBaseUrlChange: (String) -> Unit,
    extraHostsText: String, onExtraHostsChange: (String) -> Unit,
    author: String, onAuthorChange: (String) -> Unit,
    version: String, onVersionChange: (String) -> Unit,
    description: String, onDescriptionChange: (String) -> Unit,
    titleSelector: String, onTitleSelectorChange: (String) -> Unit,
    authorSelector: String, onAuthorSelectorChange: (String) -> Unit,
    synopsisSelector: String, onSynopsisSelectorChange: (String) -> Unit,
    coverSelector: String, onCoverSelectorChange: (String) -> Unit,
    chapterListSelector: String, onChapterListSelectorChange: (String) -> Unit,
    reverseOrder: Boolean, onReverseOrderChange: (Boolean) -> Unit,
    linkFilterRegex: String, onLinkFilterRegexChange: (String) -> Unit,
    linkExcludeRegex: String, onLinkExcludeRegexChange: (String) -> Unit,
    tocPaginationMode: String, onTocPaginationModeChange: (String) -> Unit,
    tocPageParam: String, onTocPageParamChange: (String) -> Unit,
    tocFirstPage: Int, onTocFirstPageChange: (Int) -> Unit,
    tocLastPageSelector: String, onTocLastPageSelectorChange: (String) -> Unit,
    tocMaxPages: Int, onTocMaxPagesChange: (Int) -> Unit,
    chapterTitleSelector: String, onChapterTitleSelectorChange: (String) -> Unit,
    chapterBodySelector: String, onChapterBodySelectorChange: (String) -> Unit,
    chapterReadySelector: String, onChapterReadySelectorChange: (String) -> Unit,
    junkSelectorsText: String, onJunkSelectorsChange: (String) -> Unit,
    requestDelayMs: Int, onRequestDelayChange: (Int) -> Unit,
    customUserAgent: String, onCustomUserAgentChange: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Section: Basic Site Details
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("1. Site Identification", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = name,
                        onValueChange = onNameChange,
                        label = { Text("Site Name *") },
                        placeholder = { Text("e.g. Royal Road") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = id,
                            onValueChange = onIdChange,
                            label = { Text("Plugin ID *") },
                            placeholder = { Text("e.g. royalroad") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = version,
                            onValueChange = onVersionChange,
                            label = { Text("Version") },
                            modifier = Modifier.width(100.dp),
                            singleLine = true
                        )
                    }
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = onBaseUrlChange,
                        label = { Text("Base Domain *") },
                        placeholder = { Text("e.g. royalroad.com") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = extraHostsText,
                        onValueChange = onExtraHostsChange,
                        label = { Text("Alternative Hostnames (comma-separated)") },
                        placeholder = { Text("e.g. www.royalroad.com, m.royalroad.com") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = description,
                        onValueChange = onDescriptionChange,
                        label = { Text("Description") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Section: Book Metadata Selectors
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("2. Book Metadata Selectors", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = titleSelector,
                        onValueChange = onTitleSelectorChange,
                        label = { Text("Novel Title CSS Selector") },
                        placeholder = { Text("e.g. h1.title, h1") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = authorSelector,
                        onValueChange = onAuthorSelectorChange,
                        label = { Text("Author CSS Selector") },
                        placeholder = { Text("e.g. .author a, span.author") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = synopsisSelector,
                        onValueChange = onSynopsisSelectorChange,
                        label = { Text("Synopsis CSS Selector") },
                        placeholder = { Text("e.g. .description, .synopsis") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = coverSelector,
                        onValueChange = onCoverSelectorChange,
                        label = { Text("Cover Image CSS Selector") },
                        placeholder = { Text("e.g. .cover img, meta[property='og:image']") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Section: Table of Contents & Pagination
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("3. Table of Contents & Chapter List", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = chapterListSelector,
                        onValueChange = onChapterListSelectorChange,
                        label = { Text("Chapter Links CSS Selector *") },
                        placeholder = { Text("e.g. ul.chapters li a, a[href*='chapter']") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Reverse Chapter Order", fontWeight = FontWeight.Medium)
                            Text("Enable if the site displays newest chapters first", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = reverseOrder, onCheckedChange = onReverseOrderChange)
                    }

                    OutlinedTextField(
                        value = linkFilterRegex,
                        onValueChange = onLinkFilterRegexChange,
                        label = { Text("URL Include Regex Filter (Optional)") },
                        placeholder = { Text("e.g. .*\\/chapter-\\d+.*") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = linkExcludeRegex,
                        onValueChange = onLinkExcludeRegexChange,
                        label = { Text("URL Exclude Regex Filter (Optional)") },
                        placeholder = { Text("e.g. .*\\/comments.*") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("TOC Pagination Settings", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = tocPaginationMode == "none",
                            onClick = { onTocPaginationModeChange("none") },
                            label = { Text("Single Page (None)") }
                        )
                        FilterChip(
                            selected = tocPaginationMode == "query",
                            onClick = { onTocPaginationModeChange("query") },
                            label = { Text("Query (?page=N)") }
                        )
                    }

                    if (tocPaginationMode == "query") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = tocPageParam,
                                onValueChange = onTocPageParamChange,
                                label = { Text("Page Param") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = tocFirstPage.toString(),
                                onValueChange = { onTocFirstPageChange(it.toIntOrNull() ?: 1) },
                                label = { Text("First Page #") },
                                modifier = Modifier.width(110.dp),
                                singleLine = true
                            )
                        }
                        OutlinedTextField(
                            value = tocLastPageSelector,
                            onValueChange = onTocLastPageSelectorChange,
                            label = { Text("Pagination Links CSS Selector") },
                            placeholder = { Text("e.g. .pagination a, ul.pagination li a") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Max TOC Pages Cap: $tocMaxPages", modifier = Modifier.weight(1f))
                            Slider(
                                value = tocMaxPages.toFloat(),
                                onValueChange = { onTocMaxPagesChange(it.toInt()) },
                                valueRange = 10f..500f,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }

        // Section: Chapter Reader Content
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("4. Chapter Content & Ad Cleaning", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = chapterTitleSelector,
                        onValueChange = onChapterTitleSelectorChange,
                        label = { Text("Chapter Title CSS Selector") },
                        placeholder = { Text("e.g. h1.chapter-title, h1") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = chapterBodySelector,
                        onValueChange = onChapterBodySelectorChange,
                        label = { Text("Chapter Body CSS Selector *") },
                        placeholder = { Text("e.g. .chapter-content, #content, article") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = chapterReadySelector,
                        onValueChange = onChapterReadySelectorChange,
                        label = { Text("JS Render Gate Selector (Optional)") },
                        placeholder = { Text("Element that must appear when chapter is decrypted") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = junkSelectorsText,
                        onValueChange = onJunkSelectorsChange,
                        label = { Text("Junk & Ad Removal Selectors (comma-separated)") },
                        placeholder = { Text("e.g. .ad, .author-note, .watermark, .share-box") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column {
                        Text("Rate-Limit Page Delay: ${requestDelayMs}ms")
                        Slider(
                            value = requestDelayMs.toFloat(),
                            onValueChange = { onRequestDelayChange(it.toInt()) },
                            valueRange = 0f..5000f,
                            steps = 9
                        )
                    }
                    OutlinedTextField(
                        value = customUserAgent,
                        onValueChange = onCustomUserAgentChange,
                        label = { Text("Custom User-Agent (Optional)") },
                        placeholder = { Text("Leave blank for default mobile browser") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
internal fun JsonEditorTab(
    jsonText: String,
    onJsonTextChange: (String) -> Unit,
    errorMessage: String?,
    onFormat: () -> Unit,
    onCopy: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Plugin JSON Specification", fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onFormat) {
                    Icon(Icons.AutoMirrored.Filled.FormatAlignLeft, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Format")
                }
                OutlinedButton(onClick = onCopy) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Copy")
                }
            }
        }

        if (errorMessage != null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = errorMessage,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        OutlinedTextField(
            value = jsonText,
            onValueChange = onJsonTextChange,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            textStyle = androidx.compose.ui.text.TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
                lineHeight = 19.sp
            )
        )
    }
}

@Composable
internal fun LiveTesterTab(
    testUrl: String,
    onTestUrlChange: (String) -> Unit,
    isTesting: Boolean,
    testLogs: String,
    testBookCover: String?,
    onStartTest: () -> Unit,
    onCancelTest: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Test Current Config Against Live Website", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        Text(
            "Enter any novel URL from this website to execute live metadata, TOC chapter list, and first-chapter content extraction in real-time.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = testUrl,
            onValueChange = onTestUrlChange,
            label = { Text("Novel URL to Test") },
            placeholder = { Text("https://example.com/novel/...") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = onStartTest,
                enabled = !isTesting && testUrl.isNotBlank()
            ) {
                if (isTesting) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Testing...")
                } else {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Run Live Test")
                }
            }

            if (isTesting) {
                OutlinedButton(onClick = onCancelTest) {
                    Text("Cancel")
                }
            }

            if (testBookCover != null) {
                Spacer(modifier = Modifier.weight(1f))
                AsyncImage(
                    model = com.example.util.SecureUrls.toCoverModel(testBookCover),
                    contentDescription = "Cover preview",
                    modifier = Modifier
                        .size(width = 44.dp, height = 58.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
                    contentScale = ContentScale.Crop
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
            ) {
                SelectionContainer {
                    Text(
                        text = if (testLogs.isBlank()) "Tap 'Run Live Test' to view live scraper output..." else testLogs,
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
