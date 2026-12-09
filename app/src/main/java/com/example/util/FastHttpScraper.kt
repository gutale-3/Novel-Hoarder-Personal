package com.example.util

import android.content.Context
import android.webkit.CookieManager
import com.example.data.plugin.PluginConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * Fast HTTP + Jsoup chapter fetcher tried before spinning up an Android WebView.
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

    /** True when the URL/plugin is a safe candidate for direct HTTP fetch. */
    fun canTryPlugin(url: String, config: PluginConfig): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("#/")) return false // hash-routed SPA (e.g. TomatoMTL)
        if (!config.customChapterJs.isNullOrBlank()) return false // site requires JS logic
        return true
    }

    fun canTryGeneric(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("#/")) return false
        return true
    }

    /**
     * Fetches and parses a chapter for a selector-based plugin.
     * Returns `Pair(title, cleanBody)` on high-confidence success, or `null` to fall back to WebView.
     */
    suspend fun fetchPluginChapter(
        context: Context,
        chapterUrl: String,
        config: PluginConfig
    ): Pair<String, String>? {
        if (!isEnabled(context) || !canTryPlugin(chapterUrl, config)) return null
        return withContext(Dispatchers.IO) {
            val ua = config.customUserAgent.ifBlank { DEFAULT_UA }
            val html = downloadHtml(chapterUrl, ua) ?: return@withContext null
            extractPluginChapter(html, chapterUrl, config)
        }
    }

    /**
     * Fetches and parses a chapter using generic selectors.
     * Returns `Pair(title, cleanBody)` on high-confidence success, or `null` to fall back to WebView.
     */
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

    /** Pure HTML parser for plugin configs (unit-testable without network/WebView). */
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

    /** Pure HTML parser for generic pages (unit-testable without network/WebView). */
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
        // Preserve paragraph breaks like the WebView JS extractor does.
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

    private fun downloadHtml(initialUrl: String, userAgent: String): String? {
        var currentUrl = initialUrl
        for (redirect in 0..MAX_REDIRECTS) {
            val conn = runCatching { URL(currentUrl).openConnection() as HttpURLConnection }.getOrNull() ?: return null
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                conn.setRequestProperty("Accept-Encoding", "gzip, deflate")

                val cookies = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
                if (!cookies.isNullOrBlank()) {
                    conn.setRequestProperty("Cookie", cookies)
                }

                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() } ?: return null
                    currentUrl = runCatching { URL(URL(currentUrl), location).toString() }.getOrNull() ?: return null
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
                val charset = parseCharset(conn.contentType) ?: Charsets.UTF_8
                return String(bytes, charset)
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun parseCharset(contentType: String?): java.nio.charset.Charset? {
        if (contentType.isNullOrBlank()) return null
        val match = Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE).find(contentType) ?: return null
        val name = match.groupValues[1].trim('"', '\'')
        return runCatching { java.nio.charset.Charset.forName(name) }.getOrNull()
    }
}
