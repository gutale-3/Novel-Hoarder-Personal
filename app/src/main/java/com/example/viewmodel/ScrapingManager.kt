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

/** The chapters of one novel that couldn't be downloaded. */
data class FailedDownload(val url: String, val title: String, val chapters: List<MissingChapter>)

data class MissingChapter(
    val url: String,
    val chapterNumber: Int
)

/**
 * Applies the cleaner that belongs to the source the text came from.
 * TomatoScraper's cleaner truncates on TomatoMTL-specific page furniture, so it must
 * never run on text scraped from another site.
 */
/**
 * Every downloaded chapter passes through here before it is saved, so this is where an anti-bot
 * page is refused: throwing [com.example.util.CloudflareException] makes the download loop open
 * the solve-it dialog instead of storing the notice as chapter text.
 */
internal fun cleanScrapedBody(
    scraper: com.example.data.scraper.NovelSource,
    raw: String,
    aggressive: Boolean
): String {
    if (com.example.util.CloudflareDetector.isChallengeText(raw)) {
        throw com.example.util.CloudflareException("${scraper.sourceName} showed a security check instead of the chapter")
    }
    val cleaned = if (scraper === com.example.util.TomatoScraper) {
        com.example.util.TomatoScraper.sanitizeText(raw, aggressive)
    } else {
        com.example.util.GenericScraper.sanitizeText(raw, aggressive)
    }
    return com.example.util.ChapterTextCleaner.removeJunk(cleaned)
}

class ScrapingManager(
    internal val application: Application,
    internal val repository: NovelRepository,
    internal val settings: SettingsManager,
    internal val coroutineScope: CoroutineScope,
    val pluginManager: com.example.data.plugin.PluginManager? = null,
    val manualCapture: ManualCaptureManager? = null
) {
    /**
     * Normalises a book URL to its canonical form for the site it came from.
     * Only TomatoMTL needs rewriting; every other source is left exactly as the user typed it.
     */
    internal fun canonicalBookUrl(rawUrl: String, scraper: com.example.data.scraper.NovelSource): String {
        if (scraper !== com.example.util.TomatoScraper) return rawUrl
        val idx = rawUrl.indexOf("/book/")
        if (idx < 0) return rawUrl
        val segments = rawUrl.substring(idx).split("/").filter { it.isNotEmpty() }
        return if (segments.size >= 2) "https://tomatomtl.com/book/${segments[1]}" else rawUrl
    }

    /**
     * A plugin with its own TOC script may page through a site API and legitimately needs
     * minutes, not seconds. The plugin engine's own internal budget is 120 s; this must be
     * larger than that or it cancels the work it is supposed to be waiting for.
     */
    internal fun tocTimeoutMs(scraper: com.example.data.scraper.NovelSource): Long {
        val engine = scraper as? com.example.data.plugin.PluginExecutionEngine
        return if (engine != null && !engine.config.customTocJs.isNullOrBlank()) 150_000L
        else 60_000L
    }

    // --- Scraper State ---
    var scrapeUrl by mutableStateOf("")
    var scrapeBookName by mutableStateOf("")
    var maxChaptersInput by mutableStateOf("")
    var fromChapterInput by mutableStateOf("")
    var toChapterInput by mutableStateOf("")
    var selectedFormat by mutableStateOf("DB Only") // DB Only (save in app), EPUB, PDF, Both
    var aggressiveClean by mutableStateOf(false)
    private val retryStore = application.getSharedPreferences("download_retry", 0)
    var pendingSingleLink by mutableStateOf<String?>(null)
        internal set
    internal var confirmedSingleLink: String? = null
    /** True while "Continue" runs: finding nothing after the last chapter is then good news, not an error. */
    internal var isContinuing = false

    fun confirmSingleLink(download: Boolean) {
        val link = pendingSingleLink ?: return
        pendingSingleLink = null
        if (!download || isScraping) return
        scrapeUrl = link
        confirmedSingleLink = link
        startScraping()
    }

    /** Chapters that couldn't be downloaded, one entry per novel; they stay until they are saved or dismissed. */
    var failedDownloads by mutableStateOf(loadFailedDownloads())
        private set

    private fun loadFailedDownloads(): List<FailedDownload> = runCatching {
        fun chapters(array: org.json.JSONArray) = List(array.length()) { i ->
            array.getJSONObject(i).let { MissingChapter(it.getString("url"), it.getInt("number")) }
        }
        val saved = retryStore.getString("novels", null)
        if (saved == null) {
            // Builds before 133 remembered only the last download.
            val items = chapters(org.json.JSONArray(retryStore.getString("items", "[]")))
            if (items.isEmpty()) emptyList()
            else listOf(FailedDownload(retryStore.getString("url", "").orEmpty(), retryStore.getString("title", "").orEmpty(), items))
        } else {
            val array = org.json.JSONArray(saved)
            List(array.length()) { i ->
                array.getJSONObject(i).let { FailedDownload(it.getString("url"), it.getString("title"), chapters(it.getJSONArray("items"))) }
            }
        }
    }.getOrDefault(emptyList())

    private fun storeFailedDownloads(all: List<FailedDownload>) {
        failedDownloads = all
        val array = org.json.JSONArray()
        all.forEach { novel ->
            val items = org.json.JSONArray()
            novel.chapters.forEach { items.put(org.json.JSONObject().put("url", it.url).put("number", it.chapterNumber)) }
            array.put(org.json.JSONObject().put("url", novel.url).put("title", novel.title).put("items", items))
        }
        retryStore.edit().putString("novels", array.toString()).apply()
    }

    /** [attempted] are the links this download tried: earlier failures it didn't get to are kept. */
    internal fun saveRetry(url: String, title: String, items: List<MissingChapter>, attempted: Set<String>) {
        val before = failedDownloads.firstOrNull { it.url == url }
        val now = items.mapTo(HashSet()) { it.url }
        val kept = before?.chapters.orEmpty().filter { it.url !in attempted && it.url !in now }
        val chapters = (kept + items).sortedBy { it.chapterNumber }
        if (chapters == before?.chapters.orEmpty()) return
        val others = failedDownloads.filter { it.url != url }
        storeFailedDownloads(if (chapters.isEmpty()) others else listOf(FailedDownload(url, title, chapters)) + others)
    }

    fun retryFailed(novel: FailedDownload) {
        if (isScraping || novel.chapters.isEmpty()) return
        scrapeUrl = novel.url
        scrapeBookName = novel.title
        missingChaptersToScrape = novel.chapters
        startScrapingMissing()
    }

    fun forgetFailed(novel: FailedDownload) = storeFailedDownloads(failedDownloads.filter { it.url != novel.url })

    // Live terminal log output (just like the desktop version!)
    internal val _scrapeLogs = MutableStateFlow<List<String>>(emptyList())
    val scrapeLogs = _scrapeLogs.asStateFlow()

    var isScraping by mutableStateOf(false)
        internal set
    var isScrapePaused by mutableStateOf(false)
        internal set
    var shouldSkipCurrentChapter by mutableStateOf(false)
        internal set

    // Missing chapters variables
    var isSearchingMissing by mutableStateOf(false)
        internal set
    var missingChaptersToScrape by mutableStateOf<List<MissingChapter>>(emptyList())
        internal set
    var missingChaptersSummary by mutableStateOf("")
        internal set

    // --- Check for New Chapters State ---
    var checkingNewChaptersBookId by mutableStateOf<String?>(null)
    var isCheckingNewChapters by mutableStateOf(false)
    var showNewChaptersDialog by mutableStateOf(false)
    var newChaptersFoundCount by mutableStateOf(0)
    var checkedBookEntity by mutableStateOf<BookEntity?>(null)
    var newChaptersList by mutableStateOf<List<MissingChapter>>(emptyList())

    var scrapingStatus by mutableStateOf("● Idle")
        internal set
    var currentChapterNum by mutableStateOf(0)
        internal set
    var totalChaptersToScrape by mutableStateOf(0)
        internal set
    var scrapeProgress by mutableStateOf(0f)
        internal set

    // CAPTCHA verification variables
    var showCaptchaDialog by mutableStateOf(false)
    var captchaUrl by mutableStateOf("")
    /**
     * The User-Agent the solver dialog must use. Cloudflare binds its clearance cookie to the UA
     * that solved the challenge, so a plugin with a custom UA needs the dialog to match it.
     */
    var captchaUserAgent by mutableStateOf("")
    internal var captchaSourceKey: String? = null
    internal var captchaContinuation: CancellableContinuation<Unit>? = null

    internal val sessionPrefs = application.getSharedPreferences("novel_hoarder_prefs", android.content.Context.MODE_PRIVATE)

    /**
     * A download that was still running when the app process died (swiped away, killed by the
     * OS, phone restarted). The marker is written when a session starts and cleared in the
     * session's `finally`, which never runs if the process dies — so a leftover marker means
     * the download was interrupted and can be resumed.
     */
    var interruptedSessionUrl by mutableStateOf(sessionPrefs.getString(KEY_ACTIVE_URL, null))
        internal set
    var interruptedSessionName by mutableStateOf(sessionPrefs.getString(KEY_ACTIVE_NAME, null).orEmpty())
        internal set

    internal fun markSessionActive(url: String, name: String) {
        sessionPrefs.edit().putString(KEY_ACTIVE_URL, url).putString(KEY_ACTIVE_NAME, name).apply()
    }

    internal fun markSessionEnded() {
        sessionPrefs.edit().remove(KEY_ACTIVE_URL).remove(KEY_ACTIVE_NAME).apply()
    }

    fun resumeInterruptedSession() {
        val url = interruptedSessionUrl ?: return
        scrapeUrl = url
        scrapeBookName = interruptedSessionName
        dismissInterruptedSession()
        continueScraping()
    }

    fun dismissInterruptedSession() {
        interruptedSessionUrl = null
        interruptedSessionName = ""
        if (!isScraping) markSessionEnded()
    }

    init {
        com.example.data.plugin.PluginExecutionEngine.progressListener = { count ->
            scrapingStatus = "● Fetching TOC (Found $count chapters...)"
            addLog("TOC live progress: Found $count chapters...")
            notifyProgressMade()
        }
    }

    // Manual Interactive Browser variables
    var showManualBrowser by mutableStateOf(false)
    var manualBrowserUrl by mutableStateOf(settings.lastBrowserUrl.ifBlank { "https://www.google.com" })

    fun grabInfoFromWebView(webView: WebView, onResult: (String) -> Unit) {
        manualCapture?.grabInfoFromCurrentPage(webView, onResult) ?: onResult("Manual capture unavailable")
    }

    fun grabChapterFromWebView(webView: WebView, onResult: (String) -> Unit) {
        manualCapture?.grabChapterFromCurrentPage(webView, onResult) ?: onResult("Manual capture unavailable")
    }

    fun resolveBookUrl(rawUrl: String): String {
        if (rawUrl.isBlank()) return rawUrl
        val lower = rawUrl.lowercase()
        if (lower.contains("/chapter-") || lower.contains("/chapter/") || lower.contains("/ch-") || lower.endsWith(".html")) {
            val lastSlash = rawUrl.lastIndexOf('/')
            if (lastSlash > 8) {
                return rawUrl.substring(0, lastSlash)
            }
        }
        return rawUrl
    }

    fun saveBrowserUrl(url: String) {
        manualBrowserUrl = url
        settings.updateLastBrowserUrl(url)
    }

    // --- Single Chapter and Novel Rescraping Logic ---
    var rescrapingChapterId by mutableStateOf<String?>(null)
    var isRescrapingBookId by mutableStateOf<String?>(null)
    var rescrapeBookProgress by mutableStateOf(0f)

    internal val defaultUserAgent: String get() = settings.defaultUserAgent
    internal var scrapeJob: Job? = null
    internal var watchdogJob: Job? = null
    internal var lastProgressTimestamp: Long = 0L

    fun notifyProgressMade() {
        lastProgressTimestamp = System.currentTimeMillis()
    }

    internal val quota by lazy { com.example.data.scraper.DownloadQuota.get(application) }

    /** Chapter title without the novel's name or the site's name around it. */
    internal suspend fun cleanTitleFor(
        chapter: ChapterEntity,
        rawTitle: String,
        scraper: com.example.data.scraper.NovelSource
    ): String {
        val bookTitle = repository.getBook(chapter.bookId)?.title.orEmpty()
        return com.example.util.ChapterTitleCleaner.clean(rawTitle, bookTitle, scraper.sourceName, chapter.chapterNumber)
    }
    internal val sourceFallback by lazy { com.example.NovelHoarderApp.getContainer(application).sourceFallback }

    /**
     * Holds the session while [sourceKey]'s hourly/daily limit is used up, rather than fetching
     * pages the site will answer with a login/limit notice. Returns false if stopped meanwhile.
     */
    /** Set by "Continue now" on the Scrape screen: skip the current limit wait once. */
    @Volatile var skipQuotaWaitRequested = false
    var isWaitingForQuota by mutableStateOf(false)
        internal set

    internal suspend fun awaitQuota(sourceKey: String, chapterUrl: String): Boolean {
        // A site paused after a background bot check: the user is here now, so hand them the
        // check instead of sitting out the pause.
        if (quota.challengePausedUntil(sourceKey) > 0) {
            addLog("$sourceKey showed a security check earlier. Opening it so you can pass it…")
            handleCaptchaChallenge(chapterUrl, "This site asked for a security check earlier. Pass it, then tap Resume.")
            quota.clearChallenge(sourceKey)
        }
        var announced = false
        skipQuotaWaitRequested = false
        try {
            while (isScraping) {
                val wait = quota.waitMs(sourceKey)
                if (wait == 0L) {
                    if (announced) addLog("Download limit window reopened for $sourceKey. Continuing.")
                    return true
                }
                if (skipQuotaWaitRequested) {
                    skipQuotaWaitRequested = false
                    addLog("Continuing now as requested (limit for $sourceKey ignored this once).")
                    return true
                }
                isWaitingForQuota = true
                val resumeAt = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                    .format(java.util.Date(System.currentTimeMillis() + wait))
                if (!announced) {
                    val l = quota.limitsFor(sourceKey)
                    val used = quota.usage(sourceKey)
                    addLog("Site limit reached for $sourceKey: ${used.lastHour}/${l.perHour} this hour, " +
                        "${used.lastDay}/${if (l.perDay == 0) "∞" else l.perDay} today. Waiting until $resumeAt " +
                        "(tap “Continue now” to skip).")
                    announced = true
                }
                scrapingStatus = "● Waiting for site limit (resumes $resumeAt)"
                notifyProgressMade() // a deliberate wait is not a stall
                var slept = 0L
                while (slept < minOf(wait, 15_000L) && !skipQuotaWaitRequested && isScraping) {
                    delay(500); slept += 500
                }
            }
            return false
        } finally {
            isWaitingForQuota = false
        }
    }

    internal fun startWatchdog() {
        watchdogJob?.cancel()
        lastProgressTimestamp = System.currentTimeMillis()
        watchdogJob = coroutineScope.launch(Dispatchers.IO) {
            while (isScraping) {
                delay(5000L)
                if (isScraping && !isScrapePaused && !showCaptchaDialog && !showManualBrowser) {
                    val elapsed = System.currentTimeMillis() - lastProgressTimestamp
                    if (elapsed >= 180_000L) {
                        addLog("[WATCHDOG] Scraper progress stalled in limbo for ${elapsed / 1000}s (>180s)! Triggering automatic stop-clear-restart cycle...")
                        lastProgressTimestamp = System.currentTimeMillis()

                        // In its own job: stopScraping() cancels this watchdog, which would
                        // otherwise kill the restart before it happens.
                        coroutineScope.launch(Dispatchers.Main) {
                            stopScraping()
                            delay(2000L)
                            clearLogs()
                            addLog("[WATCHDOG] Auto-restarting scraper session from last saved state...")
                            continueScraping()
                        }
                        break
                    }
                }
            }
        }
    }

    fun pauseScraping() {
        if (isScraping && !isScrapePaused) {
            isScrapePaused = true
            addLog("Scraping session paused by user.")
        }
    }

    fun resumeScraping() {
        if (isScraping && isScrapePaused) {
            isScrapePaused = false
            notifyProgressMade()
            addLog("Scraping session resumed.")
        }
    }

    fun skipCurrentChapter() {
        if (isScraping) {
            shouldSkipCurrentChapter = true
            notifyProgressMade()
            addLog("Skip requested for current chapter.")
        }
    }

    fun launchInteractiveBrowser() {
        val lastUrl = settings.lastBrowserUrl.trim()
        manualBrowserUrl = if (lastUrl.isNotEmpty() && (lastUrl.startsWith("http://") || lastUrl.startsWith("https://"))) {
            lastUrl
        } else {
            val url = scrapeUrl.trim()
            if (url.isNotEmpty() && (url.startsWith("http://") || url.startsWith("https://"))) {
                url
            } else {
                "https://www.google.com"
            }
        }
        showManualBrowser = true
        addLog("Launching Interactive Browser to solve Cloudflare / Log in: $manualBrowserUrl")
    }

    fun addLog(msg: String) {
        notifyProgressMade()
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        _scrapeLogs.update { current ->
            val updated = current + "[$time] $msg"
            if (updated.size > 1000) updated.drop(100) else updated
        }
    }

    fun clearLogs() {
        _scrapeLogs.value = emptyList()
    }

    fun startScraping() {
        if (isScraping) return
        val url = scrapeUrl.trim()
        val bookName = scrapeBookName.trim()

        if (url.isEmpty()) {
            addLog("ERROR: Please enter a Novel or Chapter URL!")
            return
        }

        scrapeProgress = 0f
        isScraping = true
        isScrapePaused = false
        shouldSkipCurrentChapter = false
        clearLogs()
        notifyProgressMade()
        startWatchdog()
        if (bookName.isNotEmpty()) {
            addLog("Initiating Scrape Session for: $bookName")
        } else {
            addLog("Initiating Scrape Session (Novel Name will be auto-scraped from URL)")
        }
        scrapingStatus = "● Starting..."
        ScrapeService.start(
            application.applicationContext,
            if (bookName.isNotEmpty()) bookName else "Novel",
            0
        )

        markSessionActive(url, bookName)
        val direct = confirmedSingleLink == url
        confirmedSingleLink = null
        scrapeJob = coroutineScope.launch(Dispatchers.IO) {
            try {
                runScraperLoop(url, bookName, if (direct) listOf(MissingChapter(url, 1)) else null)
            } catch (e: CancellationException) {
                scrapingStatus = "● Cancelled"
                addLog("Scraping session cancelled by user.")
            } catch (e: Exception) {
                scrapingStatus = "● Error: ${e.message}"
                addLog("CRITICAL ERROR: ${e.message}")
                Log.e("ScrapingManager", "Download failed", e)
            } finally {
                markSessionEnded()
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    isScraping = false
                    isScrapePaused = false
                    shouldSkipCurrentChapter = false
                    watchdogJob?.cancel()
                    ScrapeService.stop(application.applicationContext)
                }
            }
        }
    }

    fun stopScraping() {
        addLog("Stopping scrape session...")
        scrapingStatus = "● Stopping..."
        isScrapePaused = false
        shouldSkipCurrentChapter = false
        watchdogJob?.cancel()
        scrapeJob?.cancel()
        captchaContinuation?.cancel()
        isScraping = false
        ScrapeService.stop(application.applicationContext)
    }


    internal suspend fun createFreshWebView(): WebView = withContext(Dispatchers.Main) {
        com.example.util.WebViewFactory.create(application.applicationContext, defaultUserAgent)
    }


    /** Why the solver window is open, shown at its top. */
    var captchaReason by mutableStateOf("")

    internal suspend fun handleCaptchaChallenge(
        url: String,
        reason: String = "The site is showing a security check. Solve it below, then tap Resume."
    ) {
        val pluginUa = (SourceManager.getSourceForUrl(url, pluginManager) as? com.example.data.plugin.PluginExecutionEngine)
            ?.config?.customUserAgent.orEmpty()
        captchaSourceKey = com.example.data.scraper.SourceKeys.keyFor(url)
        withContext(Dispatchers.Main) {
            captchaReason = reason
            captchaUserAgent = pluginUa.ifBlank { defaultUserAgent }
            captchaUrl = url
            ScrapeNotifications.checkNeeded(application, reason)
            showCaptchaDialog = true
            scrapingStatus = "● Captcha Verification Required"
        }
        suspendCancellableCoroutine<Unit> { continuation ->
            captchaContinuation = continuation
            continuation.invokeOnCancellation {
                captchaContinuation = null
            }
        }
    }

    fun resumeAfterCaptcha() {
        // Persist the clearance cookie before the scraping WebView reloads the page.
        CookieManager.getInstance().flush()
        captchaSourceKey?.let { quota.clearChallenge(it) }
        ScrapeNotifications.cancelCheckNeeded(application)
        showCaptchaDialog = false
        captchaContinuation?.resume(Unit)
        captchaContinuation = null
    }


    // --- Scraping Loop & Continuation delegates (implemented in ScrapeLoopRunner.kt) ---
    fun startScrapingNewChapters() = startScrapingNewChaptersImpl()
    fun startScrapingMissing() = startScrapingMissingImpl()
    fun continueScraping() = continueScrapingImpl()

    // --- Missing/New Chapter Detection & Maintenance delegates (implemented in ScrapeMaintenanceOps.kt) ---
    fun searchMissingChapters() = searchMissingChaptersImpl()
    fun checkForNewChapters(book: BookEntity, autoGrab: Boolean = settings.autoGrabNewChapters) =
        checkForNewChaptersImpl(book, autoGrab)
    suspend fun downloadSingleChapter(chapter: ChapterEntity): Result<Unit> =
        downloadSingleChapterImpl(chapter)
    fun downloadNextChapters(bookId: String, limit: Int = 10, onComplete: ((Int, Int) -> Unit)? = null) =
        downloadNextChaptersImpl(bookId, limit, onComplete)
    fun downloadAllRemainingChapters(bookId: String, onComplete: ((Int, Int) -> Unit)? = null) =
        downloadAllRemainingChaptersImpl(bookId, onComplete)
    fun fixChapterStructure(bookId: String, onComplete: (Boolean, String) -> Unit) =
        fixChapterStructureImpl(bookId, onComplete)
    fun refreshTableOfContents(bookId: String, onComplete: ((Boolean, String) -> Unit)? = null) =
        refreshTableOfContentsImpl(bookId, onComplete)
    fun translateRawChapters(bookId: String, onComplete: (String) -> Unit) =
        translateRawChaptersImpl(bookId, onComplete)
    fun rescrapeSingleChapter(chapter: ChapterEntity, onComplete: (Boolean, String) -> Unit) =
        rescrapeSingleChapterImpl(chapter, onComplete)
    fun rescrapeBatchChapters(chapters: List<ChapterEntity>, onComplete: (Boolean, String) -> Unit) =
        rescrapeBatchChaptersImpl(chapters, onComplete)
    fun rescrapeCorruptedChapters(bookId: String, onComplete: (Boolean, String) -> Unit) =
        rescrapeCorruptedChaptersImpl(bookId, onComplete)

    internal companion object {
        const val KEY_ACTIVE_URL = "scrape_active_session_url"
        const val KEY_ACTIVE_NAME = "scrape_active_session_name"
    }
}

/**
 * Merges freshly scraped metadata into an existing [BookEntity] without clobbering the user's
 * shelf ([BookEntity.category]), reading progress, auto-archive rule, or custom edits.
 */
internal fun mergeScrapedBookWithExisting(
    existing: BookEntity?,
    scraped: BookEntity,
    explicitBookName: String = ""
): BookEntity {
    if (existing == null) return scraped
    val unknownAuthors = setOf("", "unknown", "unknown author")
    val emptySynopses = setOf("", "no synopsis available.")

    val keepTitle = when {
        explicitBookName.isNotBlank() -> explicitBookName.trim()
        existing.title.isNotBlank() && !existing.title.equals("Unknown Book", ignoreCase = true) -> existing.title
        else -> scraped.title
    }
    val keepAuthor = when {
        existing.author.trim().lowercase() !in unknownAuthors -> existing.author
        else -> scraped.author
    }
    val keepSynopsis = when {
        existing.synopsis.trim().lowercase() !in emptySynopses -> existing.synopsis
        else -> scraped.synopsis
    }
    val existingCoverValid = !existing.coverLocalPath.isNullOrBlank() && java.io.File(existing.coverLocalPath).exists()
    val keepCoverLocalPath = if (existingCoverValid) existing.coverLocalPath else scraped.coverLocalPath
    val keepCoverUrl = existing.coverUrl?.takeIf { it.isNotBlank() } ?: scraped.coverUrl

    return existing.copy(
        url = scraped.url.ifBlank { existing.url },
        title = keepTitle,
        author = keepAuthor,
        synopsis = keepSynopsis,
        coverUrl = keepCoverUrl,
        coverLocalPath = keepCoverLocalPath,
        totalChapters = maxOf(existing.totalChapters, scraped.totalChapters),
        isDeleted = false,
        updatedAt = System.currentTimeMillis()
    )
}
