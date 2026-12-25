package com.example.util

import android.webkit.WebView
import com.example.data.local.BookEntity
import com.example.data.scraper.NovelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.regex.Pattern
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

data class TocEntry(val href: String, val text: String)

object GenericScraper : NovelSource {

    override val sourceName: String = "Universal Web Scraper"

    private val AD_PATTERNS = listOf(
        Pattern.compile("Translator:.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Editor:.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Visit [^\\n]* for the best reading experience.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Read (this|the latest) (chapter )?(at|on) [^\\n]*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("This chapter (is updated by|upload first at) [^\\n]*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Follow current novels? on [^\\n]*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("If you (find|found) any errors.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Please support the (author|translator).*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("©.*All rights reserved.*", Pattern.CASE_INSENSITIVE)
    )

    override fun parseBookId(url: String): String? {
        val clean = url.substringBefore("#").substringBefore("?")
        return if (clean.isNotBlank()) "gen_" + clean.hashCode().toString() else null
    }

    override fun parseChapterId(url: String): String? {
        val clean = url.substringBefore("#").substringBefore("?")
        return if (clean.isNotBlank()) "gen_ch_" + clean.hashCode().toString() else null
    }

    override suspend fun scrapeBookInfo(webView: WebView, url: String): BookEntity = withContext(Dispatchers.Main) {
        loadUrlAndWait(webView, url)
        
        var jsonResult: String? = null
        val startTime = System.currentTimeMillis()

        val watch = CloudflareDetector.ChallengeWatch(sourceName)
        while (coroutineContext.isActive && (System.currentTimeMillis() - startTime) < 20000) {
            watch.check(webView)
            val eval = evaluateJs(webView, PageExtractors.BOOK_INFO_JS)
            if (JsResultParser.isReady(eval)) {
                jsonResult = eval
                break
            }
            delay(500)
        }

        if (jsonResult == null) {
            jsonResult = evaluateJs(webView, PageExtractors.BOOK_INFO_JS)
        }

        val jsonObj = JsResultParser.toJsonObject(jsonResult)
        val rawTitle = jsonObj?.optString("title") ?: "Unknown Book"
        val cleanTitle = ChapterCleaner.cleanBookTitle(rawTitle)
        val author = jsonObj?.optString("author")?.ifBlank { "Unknown Author" } ?: "Unknown Author"
        val synopsis = jsonObj?.optString("synopsis") ?: ""
        val cover = jsonObj?.optString("cover") ?: ""

        val bookId = parseBookId(url) ?: ("gen_" + url.hashCode())

        BookEntity(
            id = bookId,
            url = url,
            title = cleanTitle,
            author = author,
            synopsis = synopsis,
            coverUrl = cover,
            coverLocalPath = null,
            lastReadChapterId = null,
            totalChapters = 0
        )
    }

    override suspend fun scrapeChapterList(webView: WebView, bookUrl: String): List<String> = withContext(Dispatchers.Main) {
        loadUrlAndWait(webView, bookUrl)

        var jsonResult: String? = null
        val startTime = System.currentTimeMillis()

        val watch = CloudflareDetector.ChallengeWatch(sourceName)
        while (coroutineContext.isActive && (System.currentTimeMillis() - startTime) < 45000) {
            watch.check(webView)
            val eval = evaluateJs(webView, PageExtractors.TOC_READY_JS)
            if (JsResultParser.isReady(eval)) {
                jsonResult = evaluateJs(webView, PageExtractors.TOC_EXTRACT_JS)
                break
            }
            delay(500)
        }

        // The readiness probe requires the chapter-link count to stop changing. If it never
        // settles, extract what is on the page rather than reporting an empty book.
        if (jsonResult == null) {
            jsonResult = evaluateJs(webView, PageExtractors.TOC_EXTRACT_JS)
        }
        val entries = parseTocEntries(jsonResult)
        entries.forEach { TocTitles.put(it.href, it.text) }
        buildChapterList(entries)
    }

    override suspend fun scrapeChapterContent(
        webView: WebView,
        chapterUrl: String,
        shouldSkip: () -> Boolean
    ): Pair<String, String> = scrapeChapterContent(webView, chapterUrl, null, shouldSkip)

    suspend fun scrapeChapterContent(
        webView: WebView,
        chapterUrl: String,
        expectedNumber: Int? = null,
        shouldSkip: () -> Boolean
    ): Pair<String, String> {
        if (!shouldSkip()) {
            val fast = FastHttpScraper.fetchGenericChapter(webView.context, chapterUrl)
            if (fast != null) return fast
        }
        return withContext(Dispatchers.Main) {
            evaluateJs(webView, PageExtractors.MARK_PREVIOUS_CONTENT_JS)
            loadUrlAndWait(webView, chapterUrl)

        val readyJs = PageExtractors.chapterReadyJs(expectedNumber)
        val startTime = System.currentTimeMillis()
        var ready = false

        val watch = CloudflareDetector.ChallengeWatch(sourceName)
        while (coroutineContext.isActive && (System.currentTimeMillis() - startTime) < ScrapeTimeouts.chapterMs) {
            if (shouldSkip()) break
            watch.check(webView)
            val eval = evaluateJs(webView, readyJs)
            if (JsResultParser.isReady(eval)) {
                ready = true
                break
            }
            delay(500)
        }

        val jsonResult = evaluateJs(webView, PageExtractors.CHAPTER_CONTENT_JS)
        val jsonObj = JsResultParser.toJsonObject(jsonResult)
        val title = jsonObj?.optString("title").orEmpty().ifBlank { "Chapter" }
        val rawContent = jsonObj?.optString("content").orEmpty()

        if (!ready && rawContent.length < 200) {
            if (CloudflareDetector.isChallenge(webView)) {
                throw CloudflareException("$sourceName: Cloudflare/anti-bot check is blocking $chapterUrl")
            }
            throw IOException("Page did not finish loading: $chapterUrl")
        }

            Pair(ChapterCleaner.cleanTitle(title), sanitizeText(rawContent, aggressive = false))
        }
    }

    fun parseTocEntries(raw: String?): List<TocEntry> {
        val array = JsResultParser.toJsonArray(raw) ?: return emptyList()
        val list = mutableListOf<TocEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val href = obj.optString("href", "")
            val text = obj.optString("text", "")
            if (href.isNotBlank()) {
                list.add(TocEntry(normalizeChapterUrl(href), text))
            }
        }
        return list
    }

    fun buildChapterList(entries: List<TocEntry>): List<String> {
        if (entries.isEmpty()) return emptyList()
        // Numbers from the link text only: a number taken from the address (often an id) would
        // send author notes to odd places.
        val nums = entries.map { ChapterCleaner.detectChapterNumber(it.text) }
        val seq = nums.filterNotNull()

        val urls = if (seq.size >= 3 && seq.size >= entries.size / 2) {
            val steps = seq.zipWithNext()
            val up = steps.count { (a, b) -> b >= a }.toFloat() / steps.size
            when {
                // The page is already in order (or newest first): keep its order, so author notes
                // and other unnumbered entries stay where the site has them.
                up >= 0.8f -> entries.map { it.href }
                up <= 0.2f -> entries.reversed().map { it.href }
                // Shuffled (e.g. several page columns): sort by number as before.
                else -> entries.zip(nums).filter { it.second != null }
                    .distinctBy { it.second }.sortedBy { it.second }.map { it.first.href }
            }
        } else {
            val numbered = entries.mapNotNull { e -> parseChapterNumber(e.text, e.href)?.let { it to e.href } }
            if (numbered.size >= entries.size / 2 && numbered.isNotEmpty()) {
                numbered.distinctBy { it.first }.sortedBy { it.first }.map { it.second }
            } else {
                entries.map { it.href }
            }
        }

        return distinctChapterUrls(urls)
    }

    fun normalizeChapterUrl(raw: String): String {
        return raw.substringBefore("#")
            .substringBefore("?utm_")
            .trimEnd('/')
    }

    fun distinctChapterUrls(urls: List<String>): List<String> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<String>()
        for (url in urls) {
            val norm = normalizeChapterUrl(url)
            if (seen.add(norm)) {
                result.add(norm)
            }
        }
        return result
    }

    fun parseChapterNumber(text: String, url: String): Int? {
        val fromText = ChapterCleaner.detectChapterNumber(text)
        if (fromText != null) return fromText

        val urlClean = url.substringAfterLast("/")
        val match = Regex("(?i)(?:chapter|chap|ch|c)[_-]?(\\d+)").find(urlClean)
            ?: Regex("(?i)(\\d+)").find(urlClean)
        return match?.groupValues?.get(1)?.toIntOrNull()
    }

    fun sanitizeText(rawText: String, aggressive: Boolean): String {
        var cleaned = ChapterCleaner.clean(rawText)
        for (pattern in AD_PATTERNS) {
            cleaned = pattern.matcher(cleaned).replaceAll("")
        }

        if (aggressive) {
            cleaned = cleaned.replace(Regex("\\[[^\\]\\n]{0,80}\\]"), "")
        }

        cleaned = cleaned.replace(Regex("\\n{3,}"), "\n\n").trim()
        return dropDuplicateParagraphs(cleaned)
    }

    fun dropDuplicateParagraphs(text: String): String {
        return ChapterCleaner.dropAdjacentNearDuplicates(text)
    }

    private suspend fun loadUrlAndWait(webView: WebView, url: String) {
        withTimeoutOrNull(ScrapeTimeouts.chapterMs) {
            suspendCancellableCoroutine<Unit> { continuation ->
                webView.webViewClient = object : WebViewFactory.SafeWebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        errorCode: Int,
                        description: String?,
                        failingUrl: String?
                    ) {
                        super.onReceivedError(view, errorCode, description, failingUrl)
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: android.webkit.WebResourceRequest?,
                        error: android.webkit.WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true && continuation.isActive) {
                            continuation.resume(Unit)
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: android.webkit.RenderProcessGoneDetail?
                    ): Boolean {
                        android.util.Log.w("GenericScraper", "Renderer process exited during scrape. Handled cleanly.")
                        if (continuation.isActive) continuation.resume(Unit)
                        return true
                    }
                }
                webView.loadUrl(SecureUrls.toFetchUrl(url))
            }
        }
    }

    private suspend fun evaluateJs(webView: WebView, script: String): String? {
        return withTimeoutOrNull(5000) {
            suspendCancellableCoroutine { continuation ->
                webView.evaluateJavascript(script) { result ->
                    if (continuation.isActive) continuation.resume(result)
                }
            }
        }
    }
}
