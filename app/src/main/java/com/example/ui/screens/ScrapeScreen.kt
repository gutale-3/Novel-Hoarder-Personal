package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.scraper.SourceManager
import com.example.ui.components.InterruptedDownloadCard
import com.example.ui.theme.DesignTokens
import com.example.ui.theme.MinTouchTarget
import com.example.util.SecureUrls
import com.example.viewmodel.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScrapeScreen(
    viewModel: MainViewModel,
    onNavigateToSearch: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (viewModel.scraping.pendingSingleLink != null && !viewModel.isScraping) {
        AlertDialog(
            onDismissRequest = { viewModel.scraping.confirmSingleLink(false) },
            title = { Text("No chapter list found") },
            text = { Text("Try just the pasted link? Only continue if this is a chapter page.") },
            confirmButton = {
                TextButton(onClick = { viewModel.scraping.confirmSingleLink(true) }) { Text("Download one") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.scraping.confirmSingleLink(false) }) { Text("Cancel") }
            }
        )
    }
    // The security-check window and the manual browser are drawn full screen by MainActivity
    // (see FullScreenOverlays), so they are not hosted here.
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = DesignTokens.ScreenPaddingH),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp)
    ) {
        item { InterruptedDownloadCard(viewModel.scraping) }
        item { QuickActionsRow(viewModel, onNavigateToSearch) }
        item { DownloadSettingsCard(viewModel) }
        item { DownloadControls(viewModel) }
        if (viewModel.scraping.failedDownloads.isNotEmpty() && !viewModel.scraping.isScraping) {
            item { FailedDownloadsCard(viewModel) }
        }
        item { DownloadProgressCard(viewModel) }
        item { SmartSyncCard(viewModel) }
        item { LiveLog(viewModel) }
    }
}

@Composable
private fun FailedDownloadsCard(viewModel: MainViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("Chapters that didn't download", fontWeight = FontWeight.Bold)
            viewModel.scraping.failedDownloads.forEach { novel ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(novel.title.ifBlank { novel.url }, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(
                            if (novel.chapters.size == 1) "Chapter ${novel.chapters.first().chapterNumber}"
                            else "${novel.chapters.size} chapters, from ${novel.chapters.first().chapterNumber} to ${novel.chapters.last().chapterNumber}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { viewModel.scraping.retryFailed(novel) }) { Text("Retry") }
                    IconButton(onClick = { viewModel.scraping.forgetFailed(novel) }) {
                        Icon(androidx.compose.material.icons.Icons.Default.Close, contentDescription = "Remove from this list")
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickActionsRow(
    viewModel: MainViewModel,
    onNavigateToSearch: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(
            modifier = Modifier
                .weight(1f)
                .clip(DesignTokens.ShapeMd)
                .clickable(onClick = onNavigateToSearch),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            ),
            shape = DesignTokens.ShapeMd,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = MinTouchTarget)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(DesignTokens.ShapeSm)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.TravelExplore,
                        contentDescription = "Search Novel Sites",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Search Sites",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Find novels",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Card(
            modifier = Modifier
                .weight(1f)
                .testTag("interactive_browser_launcher_card")
                .clip(DesignTokens.ShapeMd)
                .clickable { viewModel.scraping.launchInteractiveBrowser() },
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
            ),
            shape = DesignTokens.ShapeMd,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = MinTouchTarget)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(DesignTokens.ShapeSm)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Language,
                        contentDescription = "Open Browser",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Site Browser",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Sign in or verify",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadSettingsCard(viewModel: MainViewModel) {
    val hasCustomOptions = viewModel.scrapeBookName.isNotBlank() ||
        viewModel.maxChaptersInput.isNotBlank() ||
        viewModel.fromChapterInput.isNotBlank() ||
        viewModel.toChapterInput.isNotBlank() ||
        viewModel.selectedFormat != "DB Only"
    var showMoreOptions by remember { mutableStateOf(hasCustomOptions) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("scrape_form_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        ),
        shape = DesignTokens.ShapeLg,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Download from a Link",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            UrlField(viewModel)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DesignTokens.ShapeSm)
                    .clickable { showMoreOptions = !showMoreOptions }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "More options (title, chapter range, format)",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                Icon(
                    imageVector = if (showMoreOptions) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (showMoreOptions) "Hide options" else "Show options",
                    tint = MaterialTheme.colorScheme.primary
                )
            }

            AnimatedVisibility(visible = showMoreOptions) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    NameField(viewModel)
                    ChapterRangeFields(viewModel)
                    val first = viewModel.fromChapterInput.ifBlank { "1" }.toIntOrNull()
                    val last = viewModel.toChapterInput.ifBlank { Int.MAX_VALUE.toString() }.toIntOrNull()
                    val cap = viewModel.maxChaptersInput.ifBlank { Int.MAX_VALUE.toString() }.toIntOrNull()
                    val valid = first != null && first > 0 && last != null && last >= first && cap != null && cap > 0
                    val preview = if (valid) minOf(cap!!, last!! - first!! + 1) else 0
                    Text(when {
                        !valid -> "Enter positive whole numbers. To must be at least From."
                        viewModel.toChapterInput.isBlank() && viewModel.maxChaptersInput.isBlank() ->
                            "All available chapters from $first. Limit caps the selected range."
                        else -> "Up to $preview chapters from $first, subject to availability."
                    }, color = if (valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    FormatChooser(viewModel)
                    AggressiveCleanOption(viewModel)
                }
            }
        }
    }
}

@Composable
private fun UrlField(viewModel: MainViewModel) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    OutlinedTextField(
        value = viewModel.scrapeUrl,
        onValueChange = { viewModel.scrapeUrl = it },
        label = { Text("Novel or Chapter Link") },
        placeholder = { Text("Paste a link from any supported site") },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("scrape_url_input"),
        singleLine = true,
        shape = DesignTokens.ShapeMd,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Done
        ),
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    val pasted = clipboardManager.getText()?.text?.trim()
                    if (!pasted.isNullOrBlank()) {
                        viewModel.scrapeUrl = pasted
                    }
                }) {
                    Icon(imageVector = Icons.Default.ContentPaste, contentDescription = "Paste URL")
                }
                if (viewModel.scrapeUrl.isNotEmpty()) {
                    IconButton(onClick = { viewModel.scrapeUrl = "" }) {
                        Icon(imageVector = Icons.Default.Clear, contentDescription = "Clear")
                    }
                }
            }
        }
    )

    if (viewModel.scrapeUrl.isNotEmpty()) {
        val sourceName = remember(viewModel.scrapeUrl) {
            SourceManager.getSourceForUrl(viewModel.scrapeUrl, viewModel.pluginManager).sourceName
        }
        Text(
            text = "Source: $sourceName",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp)
        )
        if (SecureUrls.isLegacyRemoteHttp(viewModel.scrapeUrl)) {
            Text(
                text = "Will connect over https:// for security. Sites that only support http:// cannot be loaded.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}

@Composable
private fun NameField(viewModel: MainViewModel) {
    OutlinedTextField(
        value = viewModel.scrapeBookName,
        onValueChange = { viewModel.scrapeBookName = it },
        label = { Text("Novel Title (Optional)") },
        placeholder = { Text("Auto-detected from page") },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("scrape_name_input"),
        singleLine = true,
        shape = DesignTokens.ShapeMd,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Next
        )
    )
}

@Composable
private fun ChapterRangeFields(viewModel: MainViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedTextField(
            value = viewModel.maxChaptersInput,
            onValueChange = { viewModel.maxChaptersInput = it },
            label = { Text("Limit") },
            placeholder = { Text("All") },
            modifier = Modifier
                .weight(1f)
                .testTag("scrape_max_input"),
            singleLine = true,
            shape = DesignTokens.ShapeMd,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Next
            )
        )

        OutlinedTextField(
            value = viewModel.fromChapterInput,
            onValueChange = { viewModel.fromChapterInput = it },
            label = { Text("From") },
            placeholder = { Text("1") },
            modifier = Modifier
                .weight(1f)
                .testTag("scrape_from_input"),
            singleLine = true,
            shape = DesignTokens.ShapeMd,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Next
            )
        )

        OutlinedTextField(
            value = viewModel.toChapterInput,
            onValueChange = { viewModel.toChapterInput = it },
            label = { Text("To") },
            placeholder = { Text("End") },
            modifier = Modifier
                .weight(1f)
                .testTag("scrape_to_input"),
            singleLine = true,
            shape = DesignTokens.ShapeMd,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done
            )
        )
    }
}

@Composable
private fun FormatChooser(viewModel: MainViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "Save Format (In-App is fastest)",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "DB Only" to "In-App",
                "EPUB" to "EPUB",
                "PDF" to "PDF",
                "Both" to "Both"
            ).forEach { (fmt, label) ->
                val selected = viewModel.selectedFormat == fmt
                FilterChip(
                    selected = selected,
                    onClick = { viewModel.selectedFormat = fmt },
                    label = {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    modifier = Modifier.weight(1f),
                    shape = DesignTokens.ShapeSm,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                )
            }
        }
    }
}

@Composable
private fun AggressiveCleanOption(viewModel: MainViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = viewModel.aggressiveClean,
            onCheckedChange = { viewModel.aggressiveClean = it },
            modifier = Modifier.testTag("scrape_aggressive_checkbox")
        )
        Spacer(modifier = Modifier.width(4.dp))
        Column {
            Text(
                text = "Clean translator notes",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Removes short notes in square brackets [] while saving",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
