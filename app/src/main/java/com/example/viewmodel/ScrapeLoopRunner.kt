package com.example.viewmodel
import android.util.Log
import android.app.Application
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.scraper.SourceManager
import com.example.util.TomatoScraper
import com.example.util.CloudflareException
import com.example.util.NovelCompiler
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import com.example.service.ScrapeService

internal fun ScrapingManager.startScrapingNewChaptersImpl() {
    val book = checkedBookEntity ?: return
    if (newChaptersList.isEmpty()) return
    scrapeUrl = book.url
    scrapeBookName = book.title
    missingChaptersToScrape = newChaptersList
    startScrapingMissing()
    showNewChaptersDialog = false
}

internal fun ScrapingManager.startScrapingMissingImpl() {
    if (isScraping) return
    val url = scrapeUrl.trim()
    val bookName = scrapeBookName.trim()

    if (url.isEmpty()) {
        addLog("ERROR: Please enter a Novel or Chapter URL!")
        return
    }

    if (missingChaptersToScrape.isEmpty()) {
        addLog("ERROR: No missing chapters found to scrape. Run search first!")
        return
    }

    scrapeProgress = 0f
    isScraping = true
    isScrapePaused = false
    shouldSkipCurrentChapter = false
    clearLogs()
    notifyProgressMade()
    startWatchdog()
    addLog("Initiating Scrape Session for ${missingChaptersToScrape.size} Missing Chapters.")
    scrapingStatus = "● Starting..."
    ScrapeService.start(
        application.applicationContext,
        if (bookName.isNotEmpty()) bookName else "Novel",
        missingChaptersToScrape.size
    )

    markSessionActive(url, bookName)
    scrapeJob = coroutineScope.launch(Dispatchers.IO) {
        try {
            runScraperLoop(url, bookName, missingChaptersToScrape)
        } catch (e: CancellationException) {
            scrapingStatus = "● Cancelled"
            addLog("Scraping session cancelled by user.")
        } catch (e: Exception) {
            scrapingStatus = "● Error: ${e.message}"
            addLog("CRITICAL ERROR: ${e.message}")
            Log.e("ScrapingManager", "Download of missing chapters failed", e)
        } finally {
            markSessionEnded()
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                isScraping = false
                isScrapePaused = false
                shouldSkipCurrentChapter = false
                ScrapeService.stop(application.applicationContext)
            }
        }
    }
}

internal fun ScrapingManager.continueScrapingImpl() {
    if (isScraping) return
    val url = scrapeUrl.trim()
    if (url.isEmpty()) {
        addLog("ERROR: Please enter a Novel or Chapter URL!")
        return
    }
    val scraper = SourceManager.getSourceForUrl(url, pluginManager)
    val bookId = scraper.parseBookId(url)
    if (bookId == null) {
        addLog("ERROR: Could not determine Novel ID from URL.")
        return
    }

    scrapeProgress = 0f
    isScraping = true
    isScrapePaused = false
    shouldSkipCurrentChapter = false
    clearLogs()
    notifyProgressMade()
    startWatchdog()
    addLog("Finding last downloaded chapter to continue...")
    scrapingStatus = "● Initializing..."
    ScrapeService.start(
        application.applicationContext,
        if (scrapeBookName.trim().isNotEmpty()) scrapeBookName.trim() else "Novel",
        0
    )

    markSessionActive(url, scrapeBookName.trim())
    scrapeJob = coroutineScope.launch(Dispatchers.IO) {
        try {
            // Empty placeholders (from a table-of-contents refresh or update check) don't count.
            val maxChapterNum = repository.latestDownload(bookId)
            addLog("Last downloaded chapter number: $maxChapterNum")

            withContext(Dispatchers.Main) {
                fromChapterInput = (maxChapterNum + 1).toString()
                toChapterInput = "" // all remaining
                addLog("Resuming scrape from Chapter ${maxChapterNum + 1}")
            }

            isContinuing = true
            runScraperLoop(url, scrapeBookName.trim())
        } catch (e: CancellationException) {
            scrapingStatus = "● Cancelled"
            addLog("Scraping session cancelled by user.")
        } catch (e: Exception) {
            scrapingStatus = "● Error: ${e.message}"
            addLog("CRITICAL ERROR: ${e.message}")
            Log.e("ScrapingManager", "Download of new chapters failed", e)
        } finally {
            isContinuing = false
            markSessionEnded()
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                isScraping = false
                isScrapePaused = false
                shouldSkipCurrentChapter = false
                ScrapeService.stop(application.applicationContext)
            }
        }
    }
}


private class ScrapeSessionHolder(var webView: WebView, var cookies: String)

internal suspend fun ScrapingManager.runScraperLoop(
    url: String,
    bookName: String,
    specificChapters: List<MissingChapter>? = null
) {
    val wasLegacyHttp = com.example.util.SecureUrls.isLegacyRemoteHttp(url)
    val secureUrl = com.example.util.SecureUrls.toFetchUrl(url)
    if (wasLegacyHttp) {
        addLog("Unencrypted http:// links are blocked for security — connecting over https:// instead.")
    }
    val scraper = SourceManager.getSourceForUrl(secureUrl, pluginManager)
    addLog("Using source: ${scraper.sourceName}")
    val bookUrl = canonicalBookUrl(secureUrl, scraper)

    addLog("Initializing scraping WebView on Main thread...")
    val initialCookies = withContext(Dispatchers.Main) {
        CookieManager.getInstance().getCookie(bookUrl) ?: ""
    }
    val session = ScrapeSessionHolder(createFreshWebView(), initialCookies)
    val prefetcher = createPrefetcher(scraper, bookUrl)

    try {
        var currentBookState = fetchAndSaveBookMetadata(session, scraper, bookUrl, bookName, wasLegacyHttp)
            ?: return

        val (chapterUrls, chaptersToProcess) = resolveChaptersToProcess(session.webView, scraper, bookUrl, url, specificChapters)
        if (chapterUrls.isEmpty() && specificChapters == null) {
            scrapingStatus = "No chapter list found"
            pendingSingleLink = url
            return
        }
        if (chaptersToProcess.isEmpty()) {
            scrapingStatus = "You're up to date · no new chapters"
            addLog(scrapingStatus)
            fromChapterInput = ""
            return
        }
        totalChaptersToScrape = chaptersToProcess.size
        addLog("Preparing to scrape $totalChaptersToScrape chapters...")
        ScrapeService.start(application.applicationContext, currentBookState.title, totalChaptersToScrape)

        var sessionDownloadedCount = 0
        var existingCount = 0
        var skipped = 0
        val failures = mutableListOf<MissingChapter>()
        val savedIds = mutableListOf<String>()
        fun complete(index: Int) {
            scrapeProgress = (index + 1).toFloat() / totalChaptersToScrape
            ScrapeService.update(application.applicationContext, index + 1, "Processed")
        }
        val knownByUrl = repository.downloadIndex(currentBookState.id)
            .associateBy { com.example.util.ChapterUrls.normalize(it.url) }
        val deletedUrls = com.example.util.ChapterUrls.deletedFor(application, currentBookState.id)
        val glossaries = repository.getGlossary(currentBookState.id)
        val sourceKey = com.example.data.scraper.SourceKeys.keyFor(bookUrl)
        val attempted = HashSet<String>()
        fun saveFailures() = saveRetry(bookUrl, currentBookState.title, failures, attempted)
        suspend fun stillNeeded(item: MissingChapter): Boolean {
            val key = com.example.util.ChapterUrls.normalize(item.url)
            val known = knownByUrl[key]
            if (known?.isDeleted == true || key in deletedUrls) return false
            val id = known?.id ?: "${currentBookState.id}_${scraper.parseChapterId(item.url) ?: "ch_${item.chapterNumber}"}"
            return repository.getChapter(id)?.let { usableChapter(it.content) } != true
        }

        for ((index, item) in chaptersToProcess.withIndex()) {
            if (!isScraping) break

            val chapterUrl = item.url
            val absoluteChapterNum = item.chapterNumber
            shouldSkipCurrentChapter = false

            while (isScrapePaused && isScraping) {
                scrapingStatus = "● Paused (${index + 1}/$totalChaptersToScrape)"
                ScrapeService.update(application.applicationContext, index, "Paused")
                delay(500)
            }
            if (!isScraping) break

            currentChapterNum = index + 1
            scrapingStatus = "● Downloading ($currentChapterNum/$totalChaptersToScrape)..."
            ScrapeService.update(application.applicationContext, index, "Downloading")

            val sameChapter = knownByUrl[com.example.util.ChapterUrls.normalize(chapterUrl)]
            if (sameChapter?.isDeleted == true || com.example.util.ChapterUrls.normalize(chapterUrl) in deletedUrls) {
                skipped++
                complete(index)
                addLog("Chapter $absoluteChapterNum was deleted by you. Skipping.")
                continue
            }
            val chapId = sameChapter?.chapterId ?: scraper.parseChapterId(chapterUrl) ?: "ch_$absoluteChapterNum"
            val fullChapId = sameChapter?.id ?: "${currentBookState.id}_$chapId"
            val slotNumber = sameChapter?.chapterNumber ?: absoluteChapterNum

            val existing = repository.getChapter(fullChapId)
            if (existing != null && usableChapter(existing.content)) {
                existingCount++
                complete(index)
                addLog("Chapter $absoluteChapterNum already downloaded. Skipping.")
                continue
            }

            if (!awaitQuota(sourceKey, chapterUrl)) {
                failures.addAll(chaptersToProcess.drop(index))
                saveFailures()
                break
            }
            attempted += chapterUrl
            if (prefetcher?.isWorking == true) {
                // Never more than the site's own limit still allows.
                val room = quota.remaining(sourceKey).coerceIn(1, 3)
                prefetcher.prepare(chaptersToProcess.subList(index, minOf(index + room, chaptersToProcess.size)).filter { stillNeeded(it) }.map { it.url })
            }

            var downloadSuccess = downloadChapterWithRetries(
                session, scraper, bookUrl, chapterUrl, currentBookState,
                fullChapId, chapId, slotNumber, absoluteChapterNum, sourceKey, glossaries,
                ready = prefetcher?.take(chapterUrl)
            )

            if (downloadSuccess) {
                sessionDownloadedCount++
                if (index == 0 && currentBookState.lastReadChapterId == null) {
                    val freshBook = repository.getBook(currentBookState.id) ?: currentBookState
                    if (freshBook.lastReadChapterId == null) {
                        currentBookState = freshBook.copy(lastReadChapterId = fullChapId)
                        repository.updateBook(currentBookState)
                    }
                }
            } else if (isScraping && !shouldSkipCurrentChapter && settings.sourceFallbackEnabled) {
                if (tryBackupChapterFetch(scraper, currentBookState, fullChapId, chapId, slotNumber, absoluteChapterNum, chapterUrl, glossaries)) {
                    sessionDownloadedCount++
                    downloadSuccess = true
                }
            }

            if (downloadSuccess) savedIds += fullChapId
            if (downloadSuccess && com.example.data.scraper.HumanPacing.slowdownFactor(application, sourceKey) <= 1f) prefetcher?.savedNormally()
            if (!downloadSuccess && !shouldSkipCurrentChapter) {
                failures.add(item)
                saveFailures()
            }
            complete(index)
            if (shouldSkipCurrentChapter && !downloadSuccess) {
                skipped++
                addLog("Skipped Chapter $absoluteChapterNum by user request.")
                shouldSkipCurrentChapter = false
                continue
            }

            if (isScraping && index < chaptersToProcess.size - 1) {
                // While chapters are prepared ahead, their requests are already spaced out.
                if (prefetcher?.isWorking != true) paceBetweenChapters(chapterUrl, sourceKey, index)
            }
        }

        if (!isScraping) return
        saveFailures()
        val export = finalizeAndCompileOutputs(currentBookState, savedIds, chapterUrls.isNotEmpty())
        val available = sessionDownloadedCount + existingCount
        scrapingStatus = "$available/$totalChaptersToScrape available · $sessionDownloadedCount saved · " +
            "$existingCount existing · $skipped skipped · ${failures.size} failed$export"
        addLog(scrapingStatus)
    } finally {
        prefetcher?.close()
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
            com.example.util.WebViewFactory.destroySafely(session.webView)
        }
    }
}

/** Null for sites that need the browser, that recently showed a security check, or with fast downloads off. */
private suspend fun ScrapingManager.createPrefetcher(
    scraper: com.example.data.scraper.NovelSource,
    bookUrl: String
): com.example.data.scraper.ChapterPrefetcher? {
    val config = (scraper as? com.example.data.plugin.PluginExecutionEngine)?.config ?: return null
    val fast = com.example.util.FastHttpScraper
    val sourceKey = com.example.data.scraper.SourceKeys.keyFor(bookUrl)
    if (!fast.isEnabled(application) || !fast.canTryPlugin(bookUrl, config)) return null
    if (com.example.data.scraper.HumanPacing.slowdownFactor(application, sourceKey) > 1f) return null
    return com.example.data.scraper.ChapterPrefetcher(kotlinx.coroutines.currentCoroutineContext()) { url ->
        fast.fetchPluginChapter(application, url, config)
    }
}

private suspend fun ScrapingManager.fetchAndSaveBookMetadata(
    session: ScrapeSessionHolder,
    scraper: com.example.data.scraper.NovelSource,
    bookUrl: String,
    bookName: String,
    wasLegacyHttp: Boolean
): BookEntity? {
    addLog("Connecting to Book page to extract meta and cover...")
    var bookEntity: BookEntity? = null
    var retryCount = 0

    while (bookEntity == null && retryCount < 3) {
        try {
            bookEntity = withTimeoutOrNull(35_000L) {
                scraper.scrapeBookInfo(session.webView, bookUrl)
            } ?: throw IOException("Book metadata connection timed out")
        } catch (e: CloudflareException) {
            addLog("Cloudflare detected on Book page. Opening Captcha bypass...")
            handleCaptchaChallenge(bookUrl)
            session.cookies = withContext(Dispatchers.Main) {
                CookieManager.getInstance().getCookie(bookUrl) ?: ""
            }
        } catch (e: Exception) {
            retryCount++
            addLog("TOC Connection retry $retryCount/3 due to: ${e.message}")
            addLog("Auto-recovering: Refreshing background web session...")
            withContext(Dispatchers.Main) { com.example.util.WebViewFactory.destroySafely(session.webView) }
            session.webView = createFreshWebView()
            delay(2000)
        }
    }

    if (bookEntity == null) {
        if (wasLegacyHttp) {
            addLog("ABORTED: ${com.example.util.SecureUrls.LEGACY_HTTP_FAILURE_HINT}")
            scrapingStatus = "● Connection failed"
        } else {
            addLog("ABORTED: Cannot load book metadata or bypass Cloudflare.")
            scrapingStatus = "● Blocked"
        }
        return null
    }

    val finalBook = if (bookName.isNotEmpty()) bookEntity.copy(title = bookName) else bookEntity
    val localizedBook = if (com.example.data.scraper.RawTranslation.isRawSource(bookUrl) &&
        com.example.data.scraper.RawTranslation.looksUntranslated(finalBook.title + finalBook.synopsis)
    ) {
        runCatching {
            val t = com.example.util.TranslatorEngine.translateText(
                application, finalBook.title, allowMobileData = !settings.translationRequireWifi
            )
            val s = com.example.util.TranslatorEngine.translateText(
                application, finalBook.synopsis, allowMobileData = !settings.translationRequireWifi
            )
            finalBook.copy(title = t.trim(), synopsis = s)
        }.getOrDefault(finalBook)
    } else finalBook
    val scrapedWithCover = BookMetadataWriter.downloadCoverAndSaveMetadata(application, localizedBook, session.cookies, defaultUserAgent, ::addLog)
    val existingBook = repository.getBook(scrapedWithCover.id)
    val currentBookState = mergeScrapedBookWithExisting(
        existing = existingBook,
        scraped = scrapedWithCover,
        explicitBookName = bookName
    )
    repository.insertBook(currentBookState)
    if (existingBook == null || existingBook.isDeleted) {
        runCatching {
            com.example.NovelHoarderApp.getContainer(application).cloudSync.clearRemoval(currentBookState.id)
        }
    }
    addLog("Successfully saved book info: ${currentBookState.title} by ${currentBookState.author}")
    return currentBookState
}

private suspend fun ScrapingManager.resolveChaptersToProcess(
    webView: WebView,
    scraper: com.example.data.scraper.NovelSource,
    bookUrl: String,
    originalUrl: String,
    specificChapters: List<MissingChapter>?
): Pair<List<String>, List<MissingChapter>> {
    if (specificChapters != null) return emptyList<String>() to specificChapters
    addLog("Extracting Table of Contents...")
    var chapterUrls = emptyList<String>()
    try {
        chapterUrls = withTimeoutOrNull(tocTimeoutMs(scraper)) {
            scraper.scrapeChapterList(webView, bookUrl)
        } ?: emptyList()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        addLog("TOC parsing failed, using direct scraping if possible: ${e.message}")
    }

    if (chapterUrls.isEmpty()) {
        addLog("No chapter list found. Confirm the single chapter link to continue.")
    } else {
        addLog("TOC loaded: ${chapterUrls.size} chapters found.")
    }

    if (isContinuing && nothingNew(chapterUrls, fromChapterInput)) return chapterUrls to emptyList()
    val chaptersToProcess = selectDownloads(chapterUrls, originalUrl, fromChapterInput, toChapterInput, maxChaptersInput)
    return chapterUrls to chaptersToProcess
}

private suspend fun ScrapingManager.downloadChapterWithRetries(
    session: ScrapeSessionHolder,
    scraper: com.example.data.scraper.NovelSource,
    bookUrl: String,
    chapterUrl: String,
    currentBookState: BookEntity,
    fullChapId: String,
    chapId: String,
    slotNumber: Int,
    absoluteChapterNum: Int,
    sourceKey: String,
    glossaries: List<com.example.data.local.GlossaryEntity>,
    ready: Pair<String, String>?
): Boolean {
    var tries = 0
    while (tries < 3 && isScraping) {
        if (shouldSkipCurrentChapter) return false
        try {
            val limitMs = if (scraper === com.example.util.TomatoScraper) 45_000L
            else com.example.util.ScrapeTimeouts.chapterMs + 15_000L
            val rawContent = ready?.takeIf { tries == 0 } ?: withTimeoutOrNull(limitMs) {
                scraper.scrapeChapterContent(session.webView, chapterUrl) { shouldSkipCurrentChapter }
            } ?: throw IOException("Chapter download timed out (Limbo detected)")

            var title = rawContent.first
            var cleanedBody = cleanScrapedBody(scraper, rawContent.second, aggressiveClean)

            com.example.data.scraper.RawTranslation.localize(
                application, currentBookState.id, chapterUrl, title, cleanedBody, glossaries,
                allowMobileData = !settings.translationRequireWifi
            ).let { (t, b) -> title = t; cleanedBody = b }

            if (glossaries.isNotEmpty()) {
                cleanedBody = repository.applyGlossary(cleanedBody, glossaries)
            }

            if (!usableChapter(cleanedBody)) throw IOException("Empty chapter or error page")
            val chapterEntity = ChapterEntity(
                id = fullChapId,
                bookId = currentBookState.id,
                chapterId = chapId,
                chapterNumber = slotNumber,
                title = com.example.util.ChapterTitleCleaner.clean(title, currentBookState.title, scraper.sourceName, absoluteChapterNum),
                url = chapterUrl,
                content = cleanedBody,
                hash = com.example.util.ContentHash.of(cleanedBody)
            )
            storeDownloaded(chapterEntity)
            quota.record(sourceKey)
            addLog("Saved Chapter: $title (${cleanedBody.length} chars)")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareException) {
            tries++
            com.example.data.scraper.HumanPacing.onChallenge(application, sourceKey)
            addLog("Security check on chapter $currentChapterNum (${e.message}). Nothing was saved. " +
                "Solve it in the window that opens; downloads from this site will then go slower.")
            handleCaptchaChallenge(chapterUrl)
            delay(4_000L + kotlin.random.Random.nextLong(4_000L))
            session.cookies = withContext(Dispatchers.Main) {
                CookieManager.getInstance().getCookie(bookUrl) ?: ""
            }
        } catch (e: Exception) {
            tries++
            if (shouldSkipCurrentChapter) return false
            if (tries == 1 && scraper !== com.example.util.TomatoScraper) {
                val secs = com.example.util.ScrapeTimeouts.chapterSeconds
                addLog("Chapter $absoluteChapterNum didn't load within ${secs}s (${e.message}). Opening it for you…")
                handleCaptchaChallenge(
                    chapterUrl,
                    "Chapter $absoluteChapterNum didn't load in ${secs}s. Fix whatever the page shows " +
                        "(security check, button, popup), then tap Resume."
                )
                continue
            }
            addLog("Stall/Limbo on chapter $currentChapterNum, retry $tries/3: ${e.message}")
            addLog("Auto-recovering: Refreshing web session & restarting WebView...")
            withContext(Dispatchers.Main) { com.example.util.WebViewFactory.destroySafely(session.webView) }
            session.webView = createFreshWebView()
            delay(2000)
        }
    }
    return false
}

private suspend fun ScrapingManager.tryBackupChapterFetch(
    scraper: com.example.data.scraper.NovelSource,
    currentBookState: BookEntity,
    fullChapId: String,
    chapId: String,
    slotNumber: Int,
    absoluteChapterNum: Int,
    chapterUrl: String,
    glossaries: List<com.example.data.local.GlossaryEntity>
): Boolean {
    addLog("Chapter $absoluteChapterNum failed on ${scraper.sourceName}; trying backup sites…")
    val altWebView = createFreshWebView()
    return try {
        val alt = runCatching {
            sourceFallback.fetchChapter(currentBookState, absoluteChapterNum, altWebView)
        }.getOrNull()
        val altBody = alt?.let {
            runCatching { cleanScrapedBody(com.example.util.GenericScraper, it.second, aggressiveClean) }.getOrNull()
        }?.takeIf { it.isNotBlank() }
        if (alt != null && altBody != null && usableChapter(altBody)) {
            var body = altBody
            if (glossaries.isNotEmpty()) body = repository.applyGlossary(body, glossaries)
            storeDownloaded(
                ChapterEntity(
                    id = fullChapId,
                    bookId = currentBookState.id,
                    chapterId = chapId,
                    chapterNumber = slotNumber,
                    title = com.example.util.ChapterTitleCleaner.clean(alt.first, currentBookState.title, alt.third, absoluteChapterNum),
                    url = chapterUrl,
                    content = body,
                    hash = com.example.util.ContentHash.of(body)
                )
            )
            addLog("Saved Chapter $absoluteChapterNum from backup site ${alt.third}.")
            true
        } else {
            addLog("No backup site could provide chapter $absoluteChapterNum.")
            false
        }
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
            com.example.util.WebViewFactory.destroySafely(altWebView)
        }
    }
}

private suspend fun ScrapingManager.paceBetweenChapters(
    chapterUrl: String,
    sourceKey: String,
    index: Int
) {
    val source = SourceManager.getSourceForUrl(chapterUrl, pluginManager)
    val pluginCfg = (source as? com.example.data.plugin.PluginExecutionEngine)?.config
    val siteDelay = pluginCfg?.requestDelayMs ?: 0
    val base = (if (siteDelay > 0) siteDelay.toLong() else settings.requestDelayMs.toLong()).coerceAtLeast(300L)
    val isFastStaticSite = com.example.util.FastHttpScraper.isEnabled(application) &&
        pluginCfg != null &&
        pluginCfg.customChapterJs.isNullOrBlank() &&
        pluginCfg.id != "wtrlab" &&
        com.example.data.scraper.HumanPacing.slowdownFactor(application, sourceKey) <= 1.0f
    val wait = if (isFastStaticSite) {
        val fastBase = minOf(base, 750L).coerceAtLeast(350L)
        fastBase + kotlin.random.Random.nextLong(100L, 400L)
    } else {
        com.example.data.scraper.HumanPacing.nextDelayMs(application, sourceKey, base, index + 1)
    }
    if (wait > 15_000L) {
        addLog("Pausing ${wait / 1000}s between chapters to keep the pace human…")
        scrapingStatus = "● Short pause (${wait / 1000}s)"
    }
    var left = wait
    while (left > 0 && isScraping) {
        notifyProgressMade()
        val step = minOf(left, 5_000L)
        delay(step)
        left -= step
    }
}

private suspend fun ScrapingManager.finalizeAndCompileOutputs(
    bookState: BookEntity,
    savedIds: List<String>,
    hasChapterUrls: Boolean
): String {
    val results = StringBuilder()
    // Check newly written chapters in small groups. The manual checker still compares the full book.
    for (batch in savedIds.chunked(100)) {
        val report = com.example.util.ChapterQualityChecker.check(repository.chaptersByIds(batch))
        if (report.issues.isNotEmpty()) {
            addLog("Check Chapter Quality: " + report.issues.take(8).joinToString {
                "#${it.chapter.chapterNumber} (${it.problem.label})"
            })
        }
    }
    if (savedIds.isEmpty() && !hasChapterUrls) return " · No output"
    val freshBook = repository.getBook(bookState.id) ?: return " · Book removed"
    val updatedBook = freshBook.copy(totalChapters = maxOf(freshBook.totalChapters, repository.getChapterCount(bookState.id)))
    repository.updateBook(updatedBook)
    if (selectedFormat !in setOf("EPUB", "PDF", "Both")) return ""
    // Chapters that aren't downloaded yet are left out of the file.
    val allLocalChapters = repository.getChapters(bookState.id).filter { it.content.isNotBlank() }
    if (allLocalChapters.isEmpty()) return " · Nothing to export yet"
    val context = application.applicationContext
    val outputFolder = File(context.filesDir, updatedBook.id)
    if (!outputFolder.exists()) outputFolder.mkdirs()

    if (selectedFormat == "EPUB" || selectedFormat == "Both") {
        scrapingStatus = "● Packaging EPUB..."
        ScrapeService.update(application.applicationContext, currentChapterNum, "Packaging EPUB")
        addLog("Compiling downloaded chapters into EPUB ebook...")
        val epubFile = File(outputFolder, "${updatedBook.id}.epub")
        val ok = NovelCompiler.compileEpub(context, updatedBook, allLocalChapters, epubFile)
        results.append(if (ok) " · EPUB ready" else " · EPUB failed")
        addLog(if (ok) "EPUB Compilation Successful! Path: ${epubFile.name}" else "EPUB compilation failed!")
    }

    if (selectedFormat == "PDF" || selectedFormat == "Both") {
        scrapingStatus = "● Packaging PDF..."
        ScrapeService.update(application.applicationContext, currentChapterNum, "Packaging PDF")
        addLog("Compiling downloaded chapters into PDF ebook...")
        val pdfFile = File(outputFolder, "${updatedBook.id}.pdf")
        val ok = NovelCompiler.compilePdf(context, updatedBook, allLocalChapters, pdfFile)
        results.append(if (ok) " · PDF ready" else " · PDF failed")
        addLog(if (ok) "PDF Compilation Successful! Path: ${pdfFile.name}" else "PDF compilation failed!")
    }
    return results.toString()
}

private suspend fun ScrapingManager.storeDownloaded(incoming: ChapterEntity) {
    check(usableChapter(incoming.content)) { "Chapter contains an error page or empty content" }
    val old = repository.getChapter(incoming.id)
    if (old != null) {
        check(!old.isDeleted && old.bookId == incoming.bookId) { "Chapter was removed or changed" }
        if (old.content.isNotBlank()) {
            repository.saveChapterHistorySnapshot(old.id, old.bookId, old.content, "Before download repair")
        }
    }
    repository.insertChapter(if (old == null) incoming else incoming.copy(
        isRead = old.isRead, readAt = old.readAt, isArchived = old.isArchived
    ))
}

internal fun usableChapter(text: String) =
    text.isNotBlank() && !com.example.util.ChapterQualityChecker.looksLikeErrorPage(text)

/** "Continue" starts at the chapter after the last download; past the end of the list means none are new. */
internal fun nothingNew(urls: List<String>, from: String): Boolean =
    urls.isNotEmpty() && (from.trim().toIntOrNull() ?: 1) > urls.size

internal fun selectDownloads(urls: List<String>, original: String, from: String, to: String, limit: String): List<MissingChapter> {
    fun parse(input: String, fallback: Int): Int = if (input.isBlank()) fallback else
        requireNotNull(input.trim().toIntOrNull()?.takeIf { it > 0 }) { "Use positive whole chapter numbers" }
    val first = parse(from, 1)
    val last = parse(to, Int.MAX_VALUE)
    val count = parse(limit, Int.MAX_VALUE)
    require(first <= last) { "From must be at or before To" }
    if (urls.isEmpty()) {
        require(from.isBlank() && to.isBlank()) { "No chapter list. Clear the range to try this link alone." }
        return listOf(MissingChapter(original, 1))
    }
    require(first <= urls.size) { "Only ${urls.size} chapters found. Check From." }
    return urls.subList(first - 1, minOf(last, urls.size)).take(count).mapIndexed { i, link ->
        MissingChapter(link, first + i)
    }
}
