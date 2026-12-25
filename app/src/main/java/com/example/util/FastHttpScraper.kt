package com.example.util

import android.content.Context
import android.webkit.CookieManager
import com.example.data.local.BookEntity
import com.example.data.plugin.PluginConfig
import com.example.data.plugin.PluginExecutionEngine
import com.example.data.scraper.NovelSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * Fast HTTP + Jsoup scraper tried before spinning up an Android WebView for:
 *  - Chapters (`fetchPluginChapter`, `fetchGenericChapter`)
 *  - Book info (`fetchPluginBookInfo`, `fetchGenericBookInfo`)
 *  - Tables of Contents (`fetchPluginToc`, `fetchGenericToc` — including AJAX `{novelId}` and paginated TOCs!)
 *  - Multi-site Novel Search (`fetchSearchResults`)
 *
 * Reuses WebView's CookieManager cookies and Chrome mobile User-Agent so sites that already
 * cleared Cloudflare work directly over HTTP (5-10x faster, fraction of the battery).
 * Returns null on ANY hint of JS-only rendering, SPA routing, HTTP 403/429/503, Cloudflare
 * challenge, or short/missing body so the caller falls back seamlessly to WebView.
 */
object FastHttpScraper {

    private const val PREFS = "novel_hoarder_prefs"
    private const val KEY_ENABLED = "fast_http_scraping_enabled"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 14_000
    private const val MAX_REDIRECTS = 5
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private const val DEFAULT_JUNK_SELECTORS =
        "script, style, noscript, nav, header, footer, iframe, form, button, " +
            "select, textarea, .ad, .ads, .advertisement, .comments, #comments, " +
            ".share, .social, .chapter-nav, .nav-links, .toolbar"

    private val GENERIC_BODY_SELECTORS = listOf(
        "#chr-content",
        "#chapter-content",
        ".chapter-content",
        ".chapter-inner",
        ".reading-content",
        ".text-left",
        ".entry-content",
        "#content",
        "article",
        "main"
    )

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun isJsDecryptedOrRateSensitive(url: String, config: PluginConfig): Boolean {
        if (config.id.equals("wtrlab", ignoreCase = true)) return true
        val lower = url.lowercase()
        return lower.contains("wtr-lab.com")
    }

    /** True when the URL/plugin is a safe candidate for direct HTTP chapter fetch. */
    fun canTryPlugin(url: String, config: PluginConfig): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("#/")) return false // hash-routed SPA (e.g. TomatoMTL)
        if (isJsDecryptedOrRateSensitive(url, config)) return false // WTR Lab decrypts chapters in JS & flags dual clients
        if (!config.customChapterJs.isNullOrBlank()) return false // site requires JS logic
        return true
    }

    fun canTryPluginToc(url: String, config: PluginConfig): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("#/")) return false
        if (isJsDecryptedOrRateSensitive(url, config)) return false
        if (!config.customTocJs.isNullOrBlank()) return false
        return true
    }

    fun canTryPluginBookInfo(url: String, config: PluginConfig): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("#/")) return false
        if (isJsDecryptedOrRateSensitive(url, config)) return false
        if (!config.customJs.isNullOrBlank()) return false
        return true
    }

    fun canTryGeneric(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("#/")) return false
        if (url.lowercase().contains("wtr-lab.com")) return false
        return true
    }

    // ---------------- Chapter Content ----------------

    suspend fun fetchPluginChapter(
        context: Context,
        chapterUrl: String,
        config: PluginConfig
    ): Pair<String, String>? {
        if (!isEnabled(context) || !canTryPlugin(chapterUrl, config)) return null
        return withContext(Dispatchers.IO) {
            val ua = config.customUserAgent.ifBlank { DEFAULT_UA }
            val html = downloadHtml(chapterUrl, ua, config.language) ?: return@withContext null
            extractPluginChapter(html, chapterUrl, config)
        }
    }

    suspend fun fetchGenericChapter(
        context: Context,
        chapterUrl: String
    ): Pair<String, String>? {
        if (!isEnabled(context) || !canTryGeneric(chapterUrl)) return null
        return withContext(Dispatchers.IO) {
            val html = downloadHtml(chapterUrl, DEFAULT_UA) ?: return@withContext null
            extractGenericChapter(html, chapterUrl)
        }
    }

    /** Pure HTML parser for plugin chapters (unit-testable without network/WebView). */
    fun extractPluginChapter(
        html: String,
        baseUrl: String,
        config: PluginConfig
    ): Pair<String, String>? {
        val doc = runCatching { Jsoup.parse(html, baseUrl) }.getOrNull() ?: return null
        if (isChallengeDocument(doc)) return null

        if (config.chapterReadySelector.isNotBlank()) {
            val gate = runCatching { doc.selectFirst(config.chapterReadySelector) }.getOrNull() ?: return null
            if (gate.text().trim().length < 200) return null
        }

        val bodyEl = runCatching { doc.selectFirst(config.chapterBodySelector) }.getOrNull() ?: return null
        val customJunk = config.junkSelectors.filter { it.isNotBlank() }.joinToString(", ")
        val combinedJunk = if (customJunk.isNotBlank()) "$DEFAULT_JUNK_SELECTORS, $customJunk" else DEFAULT_JUNK_SELECTORS

        val rawText = extractCleanTextFromElement(bodyEl, combinedJunk)
        val cleanBody = GenericScraper.sanitizeText(rawText, aggressive = false)
        if (cleanBody.length < 200 || CloudflareDetector.isChallengeText(cleanBody)) return null

        val title = runCatching { doc.selectFirst(config.chapterTitleSelector)?.text()?.trim() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore("|").trim().ifBlank { "Chapter" }

        return Pair(ChapterCleaner.cleanTitle(title), cleanBody)
    }

    /** Pure HTML parser for generic chapters (unit-testable without network/WebView). */
    fun extractGenericChapter(html: String, baseUrl: String): Pair<String, String>? {
        val doc = runCatching { Jsoup.parse(html, baseUrl) }.getOrNull() ?: return null
        if (isChallengeDocument(doc)) return null

        var bestBody: Element? = null
        var bestLen = 0
        for (selector in GENERIC_BODY_SELECTORS) {
            val el = runCatching { doc.selectFirst(selector) }.getOrNull() ?: continue
            val len = el.text().length
            if (len > bestLen) {
                bestLen = len
                bestBody = el
            }
        }
        val bodyEl = bestBody ?: return null
        val rawText = extractCleanTextFromElement(bodyEl, DEFAULT_JUNK_SELECTORS)
        val cleanBody = GenericScraper.sanitizeText(rawText, aggressive = false)
        if (cleanBody.length < 250 || CloudflareDetector.isChallengeText(cleanBody)) return null

        val title = runCatching {
            doc.selectFirst("h1, h2.chapter-title, .chapter-title, .chr-title")?.text()?.trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore("|").substringBefore(" - ").trim().ifBlank { "Chapter" }

        return Pair(ChapterCleaner.cleanTitle(title), cleanBody)
    }

    // ---------------- Book Info ----------------

    suspend fun fetchPluginBookInfo(
        context: Context,
        bookUrl: String,
        config: PluginConfig,
        bookId: String
    ): BookEntity? {
        if (!isEnabled(context) || !canTryPluginBookInfo(bookUrl, config)) return null
        return withContext(Dispatchers.IO) {
            val ua = config.customUserAgent.ifBlank { DEFAULT_UA }
            val html = downloadHtml(bookUrl, ua, config.language) ?: return@withContext null
            extractPluginBookInfo(html, bookUrl, config, bookId)
        }
    }

    fun extractPluginBookInfo(
        html: String,
        bookUrl: String,
        config: PluginConfig,
        bookId: String
    ): BookEntity? {
        val doc = runCatching { Jsoup.parse(html, bookUrl) }.getOrNull() ?: return null
        if (isChallengeDocument(doc)) return null

        fun queryText(sel: String): String {
            if (sel.isBlank()) return ""
            return runCatching {
                val el = doc.selectFirst(sel) ?: return ""
                el.text().trim().ifBlank { el.attr("content").trim() }
            }.getOrDefault("")
        }

        fun queryAttr(sel: String, vararg attrs: String): String {
            if (sel.isBlank()) return ""
            return runCatching {
                val el = doc.selectFirst(sel) ?: return ""
                for (a in attrs) {
                    val v = el.absUrl(a).ifBlank { el.attr(a).trim() }
                    if (v.isNotBlank()) return v
                }
                ""
            }.getOrDefault("")
        }

        val rawTitle = queryText(config.titleSelector).ifBlank { doc.title() }
        val cleanTitle = ChapterCleaner.cleanBookTitle(rawTitle)
        if (cleanTitle.isBlank() || cleanTitle.equals("Unknown Book", ignoreCase = true)) return null

        val author = queryText(config.authorSelector).ifBlank { "Unknown Author" }
        val synopsis = queryText(config.synopsisSelector)
        val cover = queryAttr(config.coverSelector, "data-src", "data-original", "src", "content")

        return BookEntity(
            id = bookId,
            url = bookUrl,
            title = cleanTitle,
            author = author,
            synopsis = synopsis,
            coverUrl = cover.ifBlank { null },
            coverLocalPath = null,
            lastReadChapterId = null,
            totalChapters = 0
        )
    }

    // ---------------- Table of Contents (TOC) ----------------

    suspend fun fetchPluginToc(
        context: Context,
        bookUrl: String,
        config: PluginConfig,
        onProgress: ((Int) -> Unit)? = null
    ): List<String>? {
        if (!isEnabled(context) || !canTryPluginToc(bookUrl, config)) return null
        return withContext(Dispatchers.IO) {
            val ua = config.customUserAgent.ifBlank { DEFAULT_UA }
            val template = config.tocUrlTemplate
            val tocPageUrl: String
            val firstHtml: String

            if (template.isNotBlank()) {
                var novelId: String? = null
                if (template.contains("{novelId}")) {
                    val bookHtml = downloadHtml(bookUrl, ua, config.language) ?: return@withContext null
                    val bookDoc = runCatching { Jsoup.parse(bookHtml, bookUrl) }.getOrNull() ?: return@withContext null
                    if (isChallengeDocument(bookDoc)) return@withContext null
                    novelId = bookDoc.selectFirst("[data-novel-id]")?.attr("data-novel-id")?.takeIf { it.isNotBlank() }
                    if (novelId == null) return@withContext null
                }
                tocPageUrl = PluginExecutionEngine.resolveTocUrl(template, bookUrl, novelId)
                firstHtml = downloadHtml(tocPageUrl, ua, config.language) ?: return@withContext null
            } else {
                tocPageUrl = bookUrl
                firstHtml = downloadHtml(bookUrl, ua, config.language) ?: return@withContext null
            }

            val firstDoc = runCatching { Jsoup.parse(firstHtml, tocPageUrl) }.getOrNull() ?: return@withContext null
            if (isChallengeDocument(firstDoc)) return@withContext null

            val seen = LinkedHashSet<String>()
            val allEntries = ArrayList<TocEntry>()
            fun addFromDoc(doc: Document) {
                for (entry in extractTocEntriesFromDoc(doc, config.chapterListSelector)) {
                    if (seen.add(entry.href)) {
                        allEntries.add(entry)
                    }
                }
            }

            addFromDoc(firstDoc)
            if (allEntries.isEmpty()) return@withContext null

            // Handle paginated TOCs (e.g., NovelFull, NovelFire, WuxiaBox, FanMTL) concurrently in small batches of 4.
            if (config.tocPaginationMode == "query") {
                val lastPage = detectLastTocPage(firstDoc, config)
                val paginationTemplate = findPaginationTemplateUrl(firstDoc, config) ?: tocPageUrl
                if (lastPage > config.tocFirstPage) {
                    val pageNums = ((config.tocFirstPage + 1)..lastPage).toList()
                    for (batch in pageNums.chunked(4)) {
                        val docs = coroutineScope {
                            batch.map { pageNum ->
                                async(Dispatchers.IO) {
                                    val pageUrl = buildPaginatedUrl(paginationTemplate, config.tocPageParam, pageNum)
                                    val html = downloadHtml(pageUrl, ua, config.language) ?: return@async null
                                    runCatching { Jsoup.parse(html, pageUrl) }.getOrNull()
                                }
                            }.awaitAll()
                        }
                        for (doc in docs) {
                            if (doc != null && !isChallengeDocument(doc)) {
                                addFromDoc(doc)
                            }
                        }
                        onProgress?.invoke(allEntries.size)
                    }
                }
            }

            finalizePluginToc(allEntries, config).takeIf { it.isNotEmpty() }
        }
    }

    internal fun extractTocEntriesFromDoc(doc: Document, selector: String): List<TocEntry> {
        val baseOrigin = runCatching {
            val u = URL(doc.baseUri())
            "${u.protocol}://${u.host}"
        }.getOrNull()
        val out = ArrayList<TocEntry>()
        val links = runCatching { doc.select(selector) }.getOrNull() ?: return emptyList()
        for (a in links) {
            val absHref = a.absUrl("href").trim()
            if (absHref.isBlank()) continue
            if (baseOrigin != null) {
                val linkOrigin = runCatching {
                    val u = URL(absHref)
                    "${u.protocol}://${u.host}"
                }.getOrNull()
                if (linkOrigin != null && !linkOrigin.equals(baseOrigin, ignoreCase = true)) continue
            }
            val text = a.text().trim().take(160)
            out.add(TocEntry(GenericScraper.normalizeChapterUrl(absHref), text))
        }
        return out
    }

    internal fun detectLastTocPage(doc: Document, config: PluginConfig): Int {
        var maxFromParam = config.tocFirstPage
        var maxFromLinkText = config.tocFirstPage
        var sawParam = false
        val paramRe = Regex("(?:[?&]|^)${Regex.escape(config.tocPageParam)}=(\\d+)")
        val links = runCatching { doc.select(config.tocLastPageSelector) }.getOrNull() ?: return config.tocFirstPage
        for (a in links) {
            val href = a.attr("href").trim()
            // Ignore non-link summary badges like WuxiaBox's `<a title="总数"><b>1738</b></a>`
            if (href.isEmpty() || href.startsWith("#") || href.startsWith("javascript:", ignoreCase = true)) continue
            val m = paramRe.find(href)
            if (m != null) {
                sawParam = true
                m.groupValues[1].toIntOrNull()?.let { if (it > maxFromParam) maxFromParam = it }
            } else {
                a.text().trim().toIntOrNull()?.let { if (it > maxFromLinkText) maxFromLinkText = it }
            }
        }
        // Prefer actual query parameter values (handles 0-indexed sites like WuxiaBox where text says "87" but href has page=86)
        val best = if (sawParam) maxFromParam else maxFromLinkText
        return best.coerceAtMost(config.tocMaxPages)
    }

    /**
     * Finds an actual pagination link containing `{tocPageParam}=` so sites whose pager lives on
     * a separate endpoint or carries extra query params (e.g. WuxiaBox `wjm=` / `totalnum=`) keep
     * those params intact when stepping through pages.
     */
    internal fun findPaginationTemplateUrl(doc: Document, config: PluginConfig): String? {
        val paramRe = Regex("[?&]${Regex.escape(config.tocPageParam)}=\\d+")
        val links = runCatching { doc.select(config.tocLastPageSelector) }.getOrNull() ?: return null
        for (a in links) {
            val absHref = a.absUrl("href").trim()
            if (absHref.startsWith("http") && paramRe.containsMatchIn(absHref)) {
                return absHref
            }
        }
        return null
    }

    internal fun buildPaginatedUrl(baseUrl: String, param: String, page: Int): String {
        val clean = baseUrl.substringBefore("#")
        val regex = Regex("([?&])${Regex.escape(param)}=[^&]*")
        if (regex.containsMatchIn(clean)) {
            return regex.replace(clean) { "${it.groupValues[1]}$param=$page" }
        }
        val sep = if ('?' in clean) '&' else '?'
        return "$clean$sep$param=$page"
    }

    internal fun finalizePluginToc(entries: List<TocEntry>, config: PluginConfig): List<String> {
        entries.forEach { TocTitles.put(it.href, it.text) }
        var urls = GenericScraper.buildChapterList(entries)
        if (config.chapterLinkFilterRegex.isNotBlank()) {
            runCatching {
                val filterRe = Regex(config.chapterLinkFilterRegex, RegexOption.IGNORE_CASE)
                urls = urls.filter { filterRe.containsMatchIn(it) }
            }
        }
        if (config.chapterLinkExcludeRegex.isNotBlank()) {
            runCatching {
                val excludeRe = Regex(config.chapterLinkExcludeRegex, RegexOption.IGNORE_CASE)
                urls = urls.filterNot { excludeRe.containsMatchIn(it) }
            }
        }
        if (config.reverseOrder) urls = urls.reversed()
        return urls
    }

    // ---------------- Fast HTTP Novel Search ----------------

    suspend fun fetchSearchResults(
        context: Context,
        source: NovelSearch.SearchSource,
        url: String,
        postBody: String? = null
    ): List<NovelSearch.Result>? {
        if (!isEnabled(context)) return null
        if (!source.customJs.isNullOrBlank()) return null
        if (url.lowercase().contains("wtr-lab.com")) return null
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        return withContext(Dispatchers.IO) {
            val html = downloadHtml(url, DEFAULT_UA, postBody = postBody) ?: return@withContext null
            extractSearchResults(html, url, source)
        }
    }

    fun extractSearchResults(
        html: String,
        pageUrl: String,
        source: NovelSearch.SearchSource
    ): List<NovelSearch.Result>? {
        val doc = runCatching { Jsoup.parse(html, pageUrl) }.getOrNull() ?: return null
        if (isChallengeDocument(doc)) return null

        val selector = source.resultSelector.ifBlank { "a[href]" }
        val urlRegex = source.bookUrlRegex.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
        val links = runCatching { doc.select(selector) }.getOrNull() ?: return null

        val seen = HashSet<String>()
        val out = ArrayList<NovelSearch.Result>()
        for (a in links) {
            val absHref = a.absUrl("href").trim()
            if (absHref.isBlank()) continue
            if (urlRegex != null) {
                val path = runCatching { URL(absHref).path }.getOrDefault("")
                if (!urlRegex.containsMatchIn(path)) continue
            }
            if (!seen.add(absHref)) continue

            var node: Element? = a
            var img: Element? = a.selectFirst("img")
            var steps = 0
            while (img == null && steps < 5 && node?.parent() != null) {
                node = node.parent()
                img = node?.selectFirst("img")
                steps++
            }

            val title = a.attr("title").trim()
                .ifBlank { a.text().trim() }
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
                .replace(Regex("\\s+"), " ")
            if (title.isBlank() || title.length > 200) continue

            val cover = img?.let {
                it.absUrl("data-src").ifBlank {
                    it.absUrl("data-original").ifBlank {
                        it.absUrl("src").ifBlank {
                            it.attr("data-src").ifBlank { it.attr("src") }
                        }
                    }
                }
            }.orEmpty()

            out.add(NovelSearch.Result(title, absHref, cover, source.key, source.name))
            if (out.size >= NovelSearch.MAX_RESULTS) break
        }

        return out.takeIf { it.isNotEmpty() }
    }

    // ---------------- Shared Helpers ----------------

    internal fun isChallengeDocument(doc: Document): Boolean {
        val hasChallengeEl = runCatching {
            doc.selectFirst(
                "#challenge-form, #challenge-running, #challenge-stage, #cf-challenge-running, " +
                    "#cf-please-wait, .cf-browser-verification, #cf-wrapper #cf-error-details, " +
                    "iframe[src*='challenges.cloudflare.com']"
            ) != null
        }.getOrDefault(false)
        val bodyText = doc.body()?.text().orEmpty()
        return CloudflareDetector.looksLikeChallenge(
            title = doc.title(),
            body = bodyText.take(4000),
            bodyLength = bodyText.length,
            hasChallengeElement = hasChallengeEl
        )
    }

    private fun extractCleanTextFromElement(source: Element, junkSelector: String): String {
        val clone = source.clone()
        runCatching { clone.select(junkSelector).remove() }
        clone.select("br").forEach { br -> br.replaceWith(org.jsoup.nodes.TextNode("\n")) }
        clone.select("p, div, li, blockquote, h1, h2, h3, h4, h5, h6").forEach { el ->
            el.appendText("\n\n")
        }
        return clone.wholeText()
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    private fun upgradeHttpUrl(url: String): String {
        if (!url.startsWith("http://", ignoreCase = true)) return url
        val host = runCatching { URL(url).host.lowercase() }.getOrDefault("")
        if (host == "127.0.0.1" || host == "localhost") return url
        return "https://" + url.substring(7)
    }

    private fun downloadHtml(
        initialUrl: String,
        userAgent: String,
        languageHint: String = "en",
        postBody: String? = null
    ): String? {
        var currentUrl = upgradeHttpUrl(initialUrl)
        var currentPost = postBody
        for (redirect in 0..MAX_REDIRECTS) {
            currentUrl = upgradeHttpUrl(currentUrl)
            val conn = runCatching { URL(currentUrl).openConnection() as HttpURLConnection }.getOrNull() ?: return null
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", if (languageHint == "zh") "zh-CN,zh;q=0.9,en;q=0.8" else "en-US,en;q=0.9")
                conn.setRequestProperty("Accept-Encoding", "gzip, deflate")

                val cookies = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
                if (!cookies.isNullOrBlank()) {
                    conn.setRequestProperty("Cookie", cookies)
                }

                if (!currentPost.isNullOrEmpty()) {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    val outBytes = currentPost.toByteArray(Charsets.UTF_8)
                    conn.setFixedLengthStreamingMode(outBytes.size)
                    conn.outputStream.use { it.write(outBytes) }
                } else {
                    conn.requestMethod = "GET"
                }

                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() } ?: return null
                    currentUrl = runCatching { upgradeHttpUrl(URL(URL(currentUrl), location).toString()) }.getOrNull() ?: return null
                    if (code in 301..303) currentPost = null // standard browser POST -> GET redirect
                    continue
                }
                if (code != 200) return null

                val contentType = conn.contentType.orEmpty().lowercase()
                if (contentType.isNotEmpty() && !contentType.contains("html") && !contentType.contains("text") && !contentType.contains("xml")) {
                    return null
                }

                val rawStream = conn.inputStream ?: return null
                val encoding = conn.contentEncoding.orEmpty().lowercase()
                val stream = when {
                    encoding.contains("gzip") -> GZIPInputStream(rawStream)
                    encoding.contains("deflate") -> InflaterInputStream(rawStream)
                    else -> rawStream
                }
                val bytes = stream.use { it.readBytes() }
                if (bytes.size < 256) return null
                val charset = detectCharset(conn.contentType, bytes)
                return String(bytes, charset)
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    internal fun detectCharset(contentType: String?, bytes: ByteArray): Charset {
        parseCharsetFromHeader(contentType)?.let { return it }
        // Inspect first 2KB as ASCII for HTML <meta charset="..."> or http-equiv content-type
        val head = String(bytes, 0, bytes.size.coerceAtMost(2048), Charsets.ISO_8859_1)
        val metaMatch = Regex("charset=[\"']?([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE).find(head)
        if (metaMatch != null) {
            val raw = metaMatch.groupValues[1].lowercase()
            val resolved = if (raw == "gb2312" || raw == "gbk") "GB18030" else metaMatch.groupValues[1]
            runCatching { Charset.forName(resolved) }.getOrNull()?.let { return it }
        }
        return Charsets.UTF_8
    }

    private fun parseCharsetFromHeader(contentType: String?): Charset? {
        if (contentType.isNullOrBlank()) return null
        val match = Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE).find(contentType) ?: return null
        val name = match.groupValues[1].trim('"', '\'')
        val resolved = if (name.equals("gb2312", true) || name.equals("gbk", true)) "GB18030" else name
        return runCatching { Charset.forName(resolved) }.getOrNull()
    }
}
