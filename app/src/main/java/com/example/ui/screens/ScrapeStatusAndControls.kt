package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.DesignTokens
import com.example.viewmodel.MainViewModel

@Composable
internal fun SmartSyncCard(viewModel: MainViewModel) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("scrape_smart_ops_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        shape = DesignTokens.ShapeLg,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Resume & Missing Chapters",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Text(
                text = "Continue downloading from your last saved chapter or scan for gaps in a novel.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { viewModel.scraping.continueScraping() },
                    enabled = !viewModel.isScraping && !viewModel.isSearchingMissing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    ),
                    shape = DesignTokens.ShapeMd,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_continue_scraping")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Continue Download"
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Continue", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                }

                Button(
                    onClick = { viewModel.scraping.searchMissingChapters() },
                    enabled = !viewModel.isScraping && !viewModel.isSearchingMissing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                    ),
                    shape = DesignTokens.ShapeMd,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_search_missing"),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    if (viewModel.isSearchingMissing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Find Missing Chapters"
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Find Gaps", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                }
            }

            if (viewModel.missingChaptersSummary.isNotEmpty() || viewModel.missingChaptersToScrape.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = viewModel.missingChaptersSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (viewModel.missingChaptersToScrape.isNotEmpty()) {
                        Button(
                            onClick = { viewModel.scraping.startScrapingMissing() },
                            enabled = !viewModel.isScraping,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            ),
                            shape = DesignTokens.ShapeMd,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("btn_scrape_missing")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Download Missing Chapters"
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Download Missing Chapters", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DownloadControls(viewModel: MainViewModel) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (viewModel.isScraping) {
                Button(
                    onClick = { viewModel.scraping.stopScraping() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    shape = DesignTokens.ShapeMd,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("scrape_stop_btn")
                ) {
                    Icon(imageVector = Icons.Default.Stop, contentDescription = "Stop")
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Stop", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }

                if (viewModel.isScrapePaused) {
                    Button(
                        onClick = { viewModel.scraping.resumeScraping() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                        ),
                        shape = DesignTokens.ShapeMd,
                        modifier = Modifier
                            .weight(1.2f)
                            .height(50.dp)
                            .testTag("scrape_resume_btn")
                    ) {
                        Icon(imageVector = Icons.Default.PlayArrow, contentDescription = "Resume")
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Resume", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                } else {
                    Button(
                        onClick = { viewModel.scraping.pauseScraping() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        ),
                        shape = DesignTokens.ShapeMd,
                        modifier = Modifier
                            .weight(1.2f)
                            .height(50.dp)
                            .testTag("scrape_pause_btn")
                    ) {
                        Icon(imageVector = Icons.Default.Pause, contentDescription = "Pause")
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Pause", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }

                FilledTonalButton(
                    onClick = { viewModel.scraping.skipCurrentChapter() },
                    shape = DesignTokens.ShapeMd,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("scrape_skip_btn")
                ) {
                    Icon(imageVector = Icons.Default.SkipNext, contentDescription = "Skip")
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Skip", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            } else {
                Button(
                    onClick = { viewModel.scraping.startScraping() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = DesignTokens.ShapeMd,
                    modifier = Modifier
                        .weight(1.6f)
                        .height(50.dp)
                        .testTag("scrape_start_btn"),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(imageVector = Icons.Default.Download, contentDescription = "Start Download")
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Download Novel", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }

                OutlinedButton(
                    onClick = { viewModel.scraping.clearLogs() },
                    shape = DesignTokens.ShapeMd,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("scrape_clear_logs_btn"),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(imageVector = Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Clear log", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (viewModel.isScraping) {
            OutlinedButton(
                onClick = { viewModel.scraping.clearLogs() },
                shape = DesignTokens.ShapeMd,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .testTag("scrape_clear_logs_btn")
            ) {
                Icon(imageVector = Icons.Default.DeleteOutline, contentDescription = "Clear logs")
                Spacer(modifier = Modifier.width(4.dp))
                Text("Clear Activity Log", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
internal fun DownloadProgressCard(viewModel: MainViewModel) {
    val isError = viewModel.scrapingStatus.contains("Error", ignoreCase = true)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        shape = DesignTokens.ShapeMd,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = viewModel.scrapingStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
                if (viewModel.isScraping && viewModel.totalChaptersToScrape > 0) {
                    Text(
                        text = "${viewModel.currentChapterNum} / ${viewModel.totalChaptersToScrape}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (viewModel.scraping.isWaitingForQuota) {
                Button(
                    onClick = { viewModel.scraping.skipQuotaWaitRequested = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = DesignTokens.ShapeMd
                ) { Text("Continue now", fontWeight = FontWeight.Bold) }
            }

            LinearProgressIndicator(
                progress = { viewModel.scrapeProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surface
            )
        }
    }
}

@Composable
internal fun LiveLog(viewModel: MainViewModel) {
    val logs by viewModel.scrapeLogs.collectAsState()
    val terminalListState = rememberLazyListState()
    var expanded by remember { mutableStateOf(viewModel.isScraping || logs.isNotEmpty()) }

    LaunchedEffect(viewModel.isScraping, logs.isNotEmpty()) {
        if (viewModel.isScraping || logs.isNotEmpty()) {
            expanded = true
        }
    }

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            terminalListState.animateScrollToItem(logs.size - 1)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DesignTokens.ShapeSm)
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (logs.isEmpty()) "Activity Log" else "Activity Log (${logs.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Hide activity log" else "Show activity log",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        AnimatedVisibility(visible = expanded) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .clip(DesignTokens.ShapeMd)
                    .background(Color(0xFF0E1316))
                    .padding(12.dp)
            ) {
                if (logs.isEmpty()) {
                    Text(
                        text = "No recent activity. Paste a novel link above and tap Download Novel.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        color = Color(0xFF8AA8A8),
                        modifier = Modifier.align(Alignment.Center)
                    )
                } else {
                    LazyColumn(
                        state = terminalListState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(logs) { log ->
                            Text(
                                text = log,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                color = when {
                                    log.contains("ERROR", ignoreCase = true) -> Color(0xFFF87171)
                                    log.contains("SUCCESS", ignoreCase = true) -> Color(0xFF4ADE80)
                                    else -> Color(0xFF93E2B5)
                                },
                                lineHeight = 19.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
