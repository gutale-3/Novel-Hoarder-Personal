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

internal fun ScrapingManager.searchMissingChaptersImpl() {
    if (isSearchingMissing || isScraping) return
    val url = scrapeUrl.trim()
    if (url.isEmpty()) {
        addLog("ERROR: Please enter a Novel or Chapter URL!")
        return
    }
    isSearchingMissing = true
    missingChaptersToScrape = emptyList()
    missingChaptersSummary = ""
    clearLogs()
    addLog("Starting search for missing chapters...")

    coroutineScope.launch(Dispatchers.IO) {
        val scraper = SourceManager.getSourceForUrl(url, pluginManager)
        addLog("Using source: ${scraper.sourceName}")
        val bookId = scraper.parseBookId(url) ?: "novel_${System.currentTimeMillis()}"
        val bookUrl = canonicalBookUrl(url, scraper)

        addLog("Initializing WebView to fetch Table of Contents...")
        var webView = createFreshWebView()

        try {
            // Fetch chapter list (TOC)
            var chapterUrls = emptyList<String>()
            var tries = 0
            while (chapterUrls.isEmpty() && tries < 3) {
                try {
                    chapterUrls = withTimeoutOrNull(tocTimeoutMs(scraper)) {
                        scraper.scrapeChapterList(webView, bookUrl)
                    } ?: emptyList()

                    if (chapterUrls.isEmpty()) {
                        withContext(Dispatchers.Main) {
                            webView.loadUrl(com.example.util.SecureUrls.toFetchUrl(bookUrl))
                        }
                        delay(5000)
                        chapterUrls = withTimeoutOrNull(tocTimeoutMs(scraper)) {
                            scraper.scrapeChapterList(webView, bookUrl)
                        } ?: emptyList()
                    }
                } catch (e: CloudflareException) {
                    addLog("Cloudflare detected. Attempting to bypass...")
                    handleCaptchaChallenge(bookUrl)
                } catch (e: Exception) {
                    tries++
                    addLog("TOC fetch retry $tries/3: ${e.message}")
                    addLog("Auto-recovering: Refreshing background web session...")
                    withContext(Dispatchers.Main) {
                        com.example.util.WebViewFactory.destroySafely(webView)
                    }
                    webView = createFreshWebView()
                    delay(2000)
                }
            }

            if (chapterUrls.isEmpty()) {
                val isHttp = com.example.util.SecureUrls.isLegacyRemoteHttp(url) ||
                    com.example.util.SecureUrls.isLegacyRemoteHttp(bookUrl)
                val failureMsg = if (isHttp) {
                    "Could not load Table of Contents. ${com.example.util.SecureUrls.LEGACY_HTTP_FAILURE_HINT}"
                } else {
                    "Could not load Table of Contents."
                }
                addLog("ERROR: $failureMsg")
                withContext(Dispatchers.Main) {
                    isSearchingMissing = false
                    missingChaptersSummary = failureMsg
                }
                return@launch
            }

            addLog("TOC loaded: ${chapterUrls.size} chapters found.")

            // Fetch local chapters (including archived/hidden ones, excluding trashed) so
            // archiving every chapter doesn't make the whole novel look "new".
            val localChapters = repository.getAllChaptersIncludingHidden(bookId).filter { !it.isDeleted }
            val maxLocalChapNum = localChapters.maxOfOrNull { it.chapterNumber } ?: 0
            val userFromCap = fromChapterInput.toIntOrNull()
            val deletedUrls = com.example.util.ChapterUrls.deletedFor(application, bookId)

            val missingList = mutableListOf<MissingChapter>()
            if (maxLocalChapNum == 0) {
                val localUrls = localChapters.map { com.example.util.ChapterUrls.normalize(it.url) }.toSet()
                val localNums = localChapters.map { it.chapterNumber }.toSet()
                for ((index, chapUrl) in chapterUrls.withIndex()) {
                    val chapNum = index + 1
                    if (!localUrls.contains(com.example.util.ChapterUrls.normalize(chapUrl)) && !localNums.contains(chapNum)) {
                        missingList.add(MissingChapter(chapUrl, chapNum))
                    }
                }
            } else {
                val sortedLocals = localChapters.sortedByDescending { it.chapterNumber }
                val tocNormalized = chapterUrls.map { com.example.util.ChapterUrls.normalize(it) }
                var matchedTocIndex = -1
                var matchedChapNum = maxLocalChapNum
                for (loc in sortedLocals) {
                    val idx = tocNormalized.indexOf(com.example.util.ChapterUrls.normalize(loc.url))
                    if (idx >= 0) {
                        matchedTocIndex = idx
                        matchedChapNum = loc.chapterNumber
                        break
                    }
                }
                val startIndex = if (matchedTocIndex >= 0) {
                    matchedTocIndex + 1
                } else {
                    maxLocalChapNum.coerceAtMost(chapterUrls.size)
                }

                for (i in startIndex until chapterUrls.size) {
                    val chapUrl = chapterUrls[i]
                    val chapNum = if (matchedTocIndex >= 0) {
                        matchedChapNum + (i - matchedTocIndex)
                    } else {
                        maxLocalChapNum + 1 + (i - startIndex)
                    }
                    if ((userFromCap == null || chapNum >= userFromCap) && com.example.util.ChapterUrls.normalize(chapUrl) !in deletedUrls) {
                        missingList.add(MissingChapter(chapUrl, chapNum))
                    }
                }
            }

            withContext(Dispatchers.Main) {
                missingChaptersToScrape = missingList
                if (missingList.isEmpty()) {
                    missingChaptersSummary = "All ${chapterUrls.size} chapters are already downloaded!"
                    addLog("All chapters are already downloaded locally.")
                } else {
                    missingChaptersSummary = "Found ${missingList.size} missing chapters."
                    addLog("Found ${missingList.size} missing chapters out of ${chapterUrls.size} total chapters.")
                }
                isSearchingMissing = false
            }
        } catch (e: Exception) {
            addLog("ERROR: ${e.message}")
            withContext(Dispatchers.Main) {
                isSearchingMissing = false
                missingChaptersSummary = "Error during search: ${e.message}"
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                com.example.util.WebViewFactory.destroySafely(webView)
            }
        }
    }
}

/**
 * @param autoGrab start downloading the new chapters straight away instead of asking; the
 * Updates tab passes true because the user already chose "Download".
 */
internal fun ScrapingManager.checkForNewChaptersImpl(book: BookEntity, autoGrab: Boolean = settings.autoGrabNewChapters) {
    if (isCheckingNewChapters || isScraping) return
    isCheckingNewChapters = true
    checkingNewChaptersBookId = book.id
    checkedBookEntity = book
    newChaptersFoundCount = 0
    newChaptersList = emptyList()

    coroutineScope.launch(Dispatchers.IO) {
        try {
            val scraper = SourceManager.getSourceForUrl(book.url, pluginManager)
            val bookUrl = canonicalBookUrl(book.url, scraper)

            val webView = createFreshWebView()

            var chapterUrls = emptyList<String>()
            var tries = 0
            try {
                while (chapterUrls.isEmpty() && tries < 3) {
                    try {
                        chapterUrls = withTimeoutOrNull(tocTimeoutMs(scraper)) {
                            scraper.scrapeChapterList(webView, bookUrl)
                        } ?: emptyList()
                        if (chapterUrls.isEmpty()) {
                            withContext(Dispatchers.Main) {
                                webView.loadUrl(com.example.util.SecureUrls.toFetchUrl(bookUrl))
                            }
                            delay(5000)
                            chapterUrls = withTimeoutOrNull(tocTimeoutMs(scraper)) {
                                scraper.scrapeChapterList(webView, bookUrl)
                            } ?: emptyList()
                        }
                    } catch (e: Exception) {
                        tries++
                        delay(2000)
                    }
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    com.example.util.WebViewFactory.destroySafely(webView)
                }
            }

            if (chapterUrls.isEmpty()) {
                withContext(Dispatchers.Main) {
                    isCheckingNewChapters = false
                    checkingNewChaptersBookId = null
                }
                return@launch
            }

            val localChapters = repository.getChapters(book.id)
            val maxLocalChapNum = localChapters.maxOfOrNull { it.chapterNumber } ?: 0
            val deletedUrls = com.example.util.ChapterUrls.deletedFor(application, book.id)

            val missingList = mutableListOf<MissingChapter>()
            if (maxLocalChapNum == 0) {
                val localUrls = localChapters.map { com.example.util.ChapterUrls.normalize(it.url) }.toSet()
                val localNums = localChapters.map { it.chapterNumber }.toSet()
                for ((index, chapUrl) in chapterUrls.withIndex()) {
                    val chapNum = index + 1
                    if (!localUrls.contains(com.example.util.ChapterUrls.normalize(chapUrl)) && !localNums.contains(chapNum)) {
                        missingList.add(MissingChapter(chapUrl, chapNum))
                    }
                }
            } else {
                // Strictly grab chapters starting after the user's latest downloaded chapter (e.g. 501 if 500, 672 if 671, 1001 if 1000)
                // Even if earlier chapters were deleted to save scrolling length, never grab deleted chapters.
                val sortedLocals = localChapters.sortedByDescending { it.chapterNumber }
                val tocNormalized = chapterUrls.map { com.example.util.ChapterUrls.normalize(it) }
                var matchedTocIndex = -1
                var matchedChapNum = maxLocalChapNum
                for (loc in sortedLocals) {
                    val idx = tocNormalized.indexOf(com.example.util.ChapterUrls.normalize(loc.url))
                    if (idx >= 0) {
                        matchedTocIndex = idx
                        matchedChapNum = loc.chapterNumber
                        break
                    }
                }
                val startIndex = if (matchedTocIndex >= 0) {
                    matchedTocIndex + 1
                } else {
                    maxLocalChapNum.coerceAtMost(chapterUrls.size)
                }

                for (i in startIndex until chapterUrls.size) {
                    val chapUrl = chapterUrls[i]
                    val chapNum = if (matchedTocIndex >= 0) {
                        matchedChapNum + (i - matchedTocIndex)
                    } else {
                        maxLocalChapNum + 1 + (i - startIndex)
                    }
                    if (com.example.util.ChapterUrls.normalize(chapUrl) !in deletedUrls) missingList.add(MissingChapter(chapUrl, chapNum))
                }
            }

            withContext(Dispatchers.Main) {
                newChaptersList = missingList
                newChaptersFoundCount = missingList.size
                isCheckingNewChapters = false
                checkingNewChaptersBookId = null

                val updates = com.example.background.ChapterUpdatesStore.get(application)
                if (missingList.isEmpty() || autoGrab) {
                    updates.clear(book.id)
                } else {
                    updates.record(
                        com.example.background.ChapterUpdatesStore.Entry(
                            book.id, missingList.size, missingList.first().chapterNumber, System.currentTimeMillis()
                        )
                    )
                }

                if (missingList.isNotEmpty() && autoGrab) {
                    addLog("Auto-Grab enabled: Found ${missingList.size} new chapters (starting from Ch. ${missingList.first().chapterNumber}). Automatically grabbing...")
                    startScrapingNewChapters()
                } else {
                    showNewChaptersDialog = true
                }
            }
        } catch (e: Exception) {
            Log.e("ScrapingManager", "Checking for new chapters failed", e)
            addLog("Couldn't check for new chapters: ${e.message}")
            withContext(Dispatchers.Main) {
                isCheckingNewChapters = false
                checkingNewChaptersBookId = null
            }
        }
    }
}


internal suspend fun ScrapingManager.downloadSingleChapterImpl(chapter: ChapterEntity): Result<Unit> = withContext(Dispatchers.IO) {
    downloadSingleChapterInner(chapter).onFailure { e ->
        // Nobody is watching a background/read-ahead download, so leave the site alone for a
        // while instead of sending more requests into a bot check.
        if (e is CloudflareException) {
            val key = com.example.data.scraper.SourceKeys.keyFor(chapter.url)
            quota.markChallenged(key)
            com.example.data.scraper.HumanPacing.onChallenge(application, key)
        }
    }
}

internal suspend fun ScrapingManager.tryFastHttpFetch(
    scraper: com.example.data.scraper.NovelSource,
    chapterUrl: String
): Pair<String, String>? = when (scraper) {
    is com.example.data.plugin.PluginExecutionEngine ->
        com.example.util.FastHttpScraper.fetchPluginChapter(application, chapterUrl, scraper.config)
    com.example.util.GenericScraper ->
        com.example.util.FastHttpScraper.fetchGenericChapter(application, chapterUrl)
    else -> null
}

internal suspend fun ScrapingManager.downloadSingleChapterInner(chapter: ChapterEntity): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        if (chapter.url.startsWith("local://")) {
            return@runCatching
        }
        val scraper = SourceManager.getSourceForUrl(chapter.url, pluginManager)
        val sourceKey = com.example.data.scraper.SourceKeys.keyFor(chapter.url)
        if (quota.remaining(sourceKey) <= 0) {
            throw IOException("Download limit for $sourceKey reached; try again later")
        }
        var usedBackup = false
        val fastContent = tryFastHttpFetch(scraper, chapter.url)
        val rawContent = if (fastContent != null) {
            fastContent
        } else {
            val webView = createFreshWebView()
            try {
                try {
                    scraper.scrapeChapterContent(webView, chapter.url) { false }
                } catch (e: Exception) {
                    if (e is CancellationException || !settings.sourceFallbackEnabled) throw e
                    val book = repository.getBook(chapter.bookId) ?: throw e
                    val alt = sourceFallback.fetchChapter(book, chapter.chapterNumber, webView) ?: throw e
                    usedBackup = true
                    alt.first to alt.second
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    com.example.util.WebViewFactory.destroySafely(webView)
                }
            }
        }
        var title = rawContent.first
        var cleanedBody = cleanScrapedBody(
            if (usedBackup) com.example.util.GenericScraper else scraper, rawContent.second, aggressiveClean
        )

        val glossaries = repository.getGlossary(chapter.bookId)
        com.example.data.scraper.RawTranslation.localize(
            application, chapter.bookId, chapter.url, title, cleanedBody, glossaries,
            allowMobileData = !settings.translationRequireWifi
        ).let { (t, b) -> title = t; cleanedBody = b }
        if (glossaries.isNotEmpty()) {
            cleanedBody = repository.applyGlossary(cleanedBody, glossaries)
        }

        val hash = com.example.util.ContentHash.of(cleanedBody)

        val updatedChapter = chapter.copy(
            title = if (title.isNotBlank()) cleanTitleFor(chapter, title, scraper) else chapter.title,
            content = cleanedBody,
            hash = hash,
            downloadedAt = System.currentTimeMillis()
        )

        repository.deletePolishedChapter(chapter.id)
        repository.deleteChapterRecap(chapter.id)
        repository.insertChapter(updatedChapter)
        if (!usedBackup) quota.record(sourceKey)
    }
}

internal fun ScrapingManager.downloadNextChaptersImpl(bookId: String, limit: Int = 10, onComplete: ((Int, Int) -> Unit)? = null) {
    coroutineScope.launch(Dispatchers.IO) {
        val pending = repository.getPendingChapters(bookId, limit)
        var success = 0
        var fail = 0
        for ((idx, ch) in pending.withIndex()) {
            val res = downloadSingleChapter(ch)
            if (res.isSuccess) success++ else fail++
            if (res.exceptionOrNull() is CloudflareException) break // site wants a check; stop here
            if (idx < pending.size - 1) {
                val source = SourceManager.getSourceForUrl(ch.url, pluginManager)
                val siteDelay = (source as? com.example.data.plugin.PluginExecutionEngine)?.config?.requestDelayMs ?: 0
                val base = (if (siteDelay > 0) siteDelay.toLong() else settings.requestDelayMs.toLong()).coerceAtLeast(300L)
                delay(com.example.data.scraper.HumanPacing.nextDelayMs(application, com.example.data.scraper.SourceKeys.keyFor(ch.url), base, idx + 1))
            }
        }
        withContext(Dispatchers.Main) {
            onComplete?.invoke(success, fail)
        }
    }
}

internal fun ScrapingManager.downloadAllRemainingChaptersImpl(bookId: String, onComplete: ((Int, Int) -> Unit)? = null) {
    downloadNextChapters(bookId, limit = 10000, onComplete = onComplete)
}

/**
 * "Fix chapter order & numbering": reads the site's chapter list (no chapter text), puts the
 * saved chapters in the site's order, adds the chapters you don't have yet as empty entries,
 * and numbers everything 1, 2, 3… See [ChapterStructure].
 */
internal fun ScrapingManager.fixChapterStructureImpl(bookId: String, onComplete: (Boolean, String) -> Unit) {
    coroutineScope.launch(Dispatchers.IO) {
        val result = runCatching {
            val book = repository.getBook(bookId) ?: error("Novel not found.")
            if (book.url.startsWith("local://")) error("Imported novels have no site list to compare with.")
            val scraper = SourceManager.getSourceForUrl(book.url, pluginManager)
            val webView = createFreshWebView()
            val urls = try {
                withTimeoutOrNull(tocTimeoutMs(scraper)) { scraper.scrapeChapterList(webView, book.url) } ?: emptyList()
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    com.example.util.WebViewFactory.destroySafely(webView)
                }
            }
            if (urls.isEmpty()) error("The site's chapter list didn't load. Open the novel in the browser once, then try again.")

            val toc = urls.map { ChapterStructure.TocItem(it, com.example.util.TocTitles.get(it).orEmpty()) }
            val all = repository.getAllChaptersIncludingHidden(bookId)
            val live = all.filter { !it.isDeleted }
            val skip = com.example.util.ChapterUrls.deletedFor(application, bookId) +
                all.filter { it.isDeleted }.map { com.example.util.ChapterUrls.normalize(it.url) }
            val plan = ChapterStructure.plan(live, toc, skip)

            // Trashed chapters move out of the way so numbers never repeat.
            val top = (plan.numbers.values + plan.added.map { it.second }).maxOrNull() ?: 0
            val renumberBatch = buildList {
                all.filter { it.isDeleted }.forEachIndexed { i, c -> add(c.id to (top + 1 + i)) }
                plan.numbers.forEach { (id, n) -> add(id to n) }
            }
            repository.updateChapterNumbers(bookId, renumberBatch)
            plan.titles.forEach { (id, t) -> repository.updateChapterTitle(id, t) }
            val added = plan.added.map { (t, n) ->
                val chapId = scraper.parseChapterId(t.url) ?: "ch_$n"
                ChapterEntity(
                    id = "${bookId}_$chapId",
                    bookId = bookId,
                    chapterId = chapId,
                    chapterNumber = n,
                    title = com.example.util.ChapterTitleCleaner.clean(t.title.ifBlank { "Chapter $n" }, book.title, chapterNumber = n),
                    url = t.url,
                    content = "",
                    hash = ""
                )
            }.filter { repository.getChapter(it.id) == null }
            if (added.isNotEmpty()) repository.insertChapters(added)
            val total = repository.getChapters(bookId).size
            repository.getBook(bookId)?.let { repository.updateBook(it.copy(totalChapters = total, updatedAt = System.currentTimeMillis())) }

            buildString {
                append("Chapters now follow the site's order (${urls.size} on the site).")
                if (added.isNotEmpty()) append(" Added ${added.size} chapter${if (added.size == 1) "" else "s"} you didn't have (not downloaded yet).")
                if (plan.extras > 0) append(" Kept ${plan.extras} page${if (plan.extras == 1) "" else "s"} the site doesn't list, in place.")
            }
        }
        withContext(Dispatchers.Main) {
            result.fold(onSuccess = { onComplete(true, it) }, onFailure = { onComplete(false, it.message ?: "Couldn't check the chapter list.") })
        }
    }
}

internal fun ScrapingManager.refreshTableOfContentsImpl(bookId: String, onComplete: ((Boolean, String) -> Unit)? = null) {
    coroutineScope.launch(Dispatchers.IO) {
        try {
            val book = repository.getBook(bookId)
            if (book == null) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Novel not found.") }
                return@launch
            }
            if (book.url.startsWith("local://")) {
                withContext(Dispatchers.Main) { onComplete?.invoke(false, "Cannot refresh Table of Contents for local imported files.") }
                return@launch
            }

            val scraper = SourceManager.getSourceForUrl(book.url, pluginManager)
            val webView = createFreshWebView()

            val chapterUrls = try {
                withTimeoutOrNull(tocTimeoutMs(scraper)) {
                    scraper.scrapeChapterList(webView, book.url)
                } ?: emptyList()
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    com.example.util.WebViewFactory.destroySafely(webView)
                }
            }

            if (chapterUrls.isEmpty()) {
                throw java.io.IOException("the site returned no chapters (try again, or open it in the browser)")
            }
            // Hidden and trashed chapters count as existing; match by id too, since a site
            // can change domain while chapter ids stay the same.
            val known = repository.getAllChaptersIncludingHidden(bookId)
            val existingChapters = known.associateBy { com.example.util.ChapterUrls.normalize(it.url) }
            val deletedUrls = com.example.util.ChapterUrls.deletedFor(application, bookId)
            val existingIds = known.map { it.id }.toHashSet()
            var newCount = 0
            val chapterEntities = mutableListOf<ChapterEntity>()

            chapterUrls.forEachIndexed { index, chapterUrl ->
                val chapNum = index + 1
                val chapId = scraper.parseChapterId(chapterUrl) ?: "ch_$chapNum"
                val fullChapId = "${bookId}_$chapId"
                val existing = existingChapters[com.example.util.ChapterUrls.normalize(chapterUrl)]
                if (existing != null || fullChapId in existingIds || com.example.util.ChapterUrls.normalize(chapterUrl) in deletedUrls) {
                    // Left untouched: re-writing it could overwrite text downloaded meanwhile.
                } else {
                    newCount++
                    chapterEntities.add(
                        ChapterEntity(
                            id = fullChapId,
                            bookId = bookId,
                            chapterId = chapId,
                            chapterNumber = chapNum,
                            title = "Chapter $chapNum",
                            url = chapterUrl,
                            content = "",
                            hash = ""
                        )
                    )
                }
            }

            if (chapterEntities.isNotEmpty()) repository.insertChapters(chapterEntities)
            val total = repository.getChapters(bookId).size
            val updatedBook = (repository.getBook(bookId) ?: book).copy(
                totalChapters = total,
                updatedAt = System.currentTimeMillis()
            )
            repository.updateBook(updatedBook)

            withContext(Dispatchers.Main) {
                onComplete?.invoke(true, "Table of contents updated! Found $newCount new chapter(s). Total: $total")
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                onComplete?.invoke(false, "Failed to refresh table of contents: ${e.message}")
            }
        }
    }
}

/** Translates every stored chapter of [bookId] that is still raw Chinese (e.g. saved offline). */
internal fun ScrapingManager.translateRawChaptersImpl(bookId: String, onComplete: (String) -> Unit) {
    coroutineScope.launch(Dispatchers.IO) {
        val msg = com.example.data.scraper.RawTranslation.translateStoredChapters(
            application, repository, bookId, allowMobileData = !settings.translationRequireWifi
        )
        withContext(Dispatchers.Main) { onComplete(msg) }
    }
}

/**
 * Downloads [chapter] again and replaces its text: the shared step behind every "re-download"
 * action (single, selected, corrupted). Cleans, translates raw sources, applies the glossary,
 * and drops cached polish/recap for the old text. Returns the new title.
 */
internal suspend fun ScrapingManager.refetchChapter(chapter: ChapterEntity, webView: WebView): String {
    val scraper = SourceManager.getSourceForUrl(chapter.url, pluginManager)
    val rawContent = scraper.scrapeChapterContent(webView, chapter.url) { false }
    var title = rawContent.first
    var body = cleanScrapedBody(scraper, rawContent.second, aggressiveClean)
    val glossaries = repository.getGlossary(chapter.bookId)
    com.example.data.scraper.RawTranslation.localize(
        application, chapter.bookId, chapter.url, title, body, glossaries,
        allowMobileData = !settings.translationRequireWifi
    ).let { (t, b) -> title = t; body = b }
    if (glossaries.isNotEmpty()) body = repository.applyGlossary(body, glossaries)
    val cleanTitle = cleanTitleFor(chapter, title, scraper)
    repository.deletePolishedChapter(chapter.id)
    repository.deleteChapterRecap(chapter.id)
    repository.insertChapter(
        chapter.copy(
            title = cleanTitle,
            content = body,
            hash = com.example.util.ContentHash.of(body),
            downloadedAt = System.currentTimeMillis()
        )
    )
    quota.record(com.example.data.scraper.SourceKeys.keyFor(chapter.url))
    return cleanTitle
}

internal fun ScrapingManager.rescrapeSingleChapterImpl(chapter: ChapterEntity, onComplete: (Boolean, String) -> Unit) {
    if (rescrapingChapterId != null) {
        onComplete(false, "Already rescraping another chapter.")
        return
    }
    rescrapingChapterId = chapter.id
    coroutineScope.launch(Dispatchers.IO) {
        val webView = createFreshWebView()
        val result = try {
            runCatching { refetchChapter(chapter, webView) }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { com.example.util.WebViewFactory.destroySafely(webView) }
        }
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
            rescrapingChapterId = null
            result.fold(
                onSuccess = { onComplete(true, "Successfully rescraped chapter: $it") },
                onFailure = { onComplete(false, "Error: ${it.message}") }
            )
        }
    }
}

internal fun ScrapingManager.rescrapeBatchChaptersImpl(chapters: List<ChapterEntity>, onComplete: (Boolean, String) -> Unit) {
    if (chapters.isEmpty()) {
        onComplete(false, "No chapters selected.")
        return
    }
    if (rescrapingChapterId != null) {
        onComplete(false, "Already rescraping another chapter.")
        return
    }
    coroutineScope.launch(Dispatchers.IO) {
        var successCount = 0
        for (chapter in chapters) {
            withContext(Dispatchers.Main) { rescrapingChapterId = chapter.id }
            val webView = createFreshWebView()
            try {
                refetchChapter(chapter, webView)
                successCount++
            } catch (e: Exception) {
                Log.e("ScrapingManager", "Couldn't download ${chapter.title} again", e)
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { com.example.util.WebViewFactory.destroySafely(webView) }
            }
        }
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
            rescrapingChapterId = null
            onComplete(true, "Rescraped $successCount of ${chapters.size} chapters.")
        }
    }
}

internal fun ScrapingManager.rescrapeCorruptedChaptersImpl(bookId: String, onComplete: (Boolean, String) -> Unit) {
    if (isRescrapingBookId != null) {
        onComplete(false, "Already rescraping another novel.")
        return
    }
    isRescrapingBookId = bookId
    rescrapeBookProgress = 0f

    coroutineScope.launch(Dispatchers.IO) {
        try {
            if (repository.getBook(bookId) == null) {
                withContext(Dispatchers.Main) {
                    isRescrapingBookId = null
                    onComplete(false, "Novel not found.")
                }
                return@launch
            }
            // Login/limit/locked notices and bot-check pages saved as chapter text.
            val corrupted = repository.getChapters(bookId).filter {
                it.content.isNotBlank() && com.example.util.ChapterQualityChecker.looksLikeErrorPage(it.content)
            }
            if (corrupted.isEmpty()) {
                withContext(Dispatchers.Main) {
                    isRescrapingBookId = null
                    onComplete(true, "No corrupted or invalid chapters detected in this novel.")
                }
                return@launch
            }

            val webView = createFreshWebView()
            var successCount = 0
            try {
                corrupted.forEachIndexed { index, chapter ->
                    try {
                        refetchChapter(chapter, webView)
                        successCount++
                    } catch (e: Exception) {
                        Log.e("ScrapingManager", "Couldn't repair ${chapter.title}", e)
                    }
                    withContext(Dispatchers.Main) {
                        rescrapeBookProgress = (index + 1).toFloat() / corrupted.size
                    }
                    delay(1500)
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { com.example.util.WebViewFactory.destroySafely(webView) }
            }

            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                isRescrapingBookId = null
                onComplete(true, "Completed! Successfully rescraped $successCount out of ${corrupted.size} corrupted chapters.")
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                isRescrapingBookId = null
                onComplete(false, "Error: ${e.message}")
            }
        }
    }
}

