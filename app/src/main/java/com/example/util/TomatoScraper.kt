package com.example.util

import android.webkit.CookieManager
import android.webkit.WebView
import com.example.data.local.BookEntity
import com.example.data.scraper.NovelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.regex.Pattern
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

object TomatoScraper : NovelSource {
    /** How long a chapter page may take; Tomato's pages are slow to fill in. */
    private const val CHAPTER_WAIT_SECONDS = 25


    override val sourceName: String = "TomatoMTL"

    private val AD_PATTERNS = listOf(
        Pattern.compile("Read on TomatoMTL", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Translator:.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Editor:.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Watermark", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Visit [^\\n]* for the best novel reading experience.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Read (this|the latest) (chapter )?(at|on) [^\\n]*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("This chapter (is updated by|upload first at) [^\\n]*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Follow current novels? on [^\\n]*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("If you (find|found) any errors.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Please support the (author|translator).*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("©.*All rights reserved.*", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Click to claim the \"[^\"]*\" buff!", Pattern.CASE_INSENSITIVE),
        Pattern.compile("Click to claim [^\\n]*buff!", Pattern.CASE_INSENSITIVE)
    )

    override fun parseBookId(url: String): String? {
        val cleanUrl = url.trim()
            .substringBefore("#")
            .substringBefore("?")
            .replace("https://", "")
            .replace("http://", "")
        val segments = cleanUrl.split("/").filter { it.isNotEmpty() }
        val bookIndex = segments.indexOf("book")
        if (bookIndex != -1 && bookIndex + 1 < segments.size) {
            return segments[bookIndex + 1]
        }
        return null
    }

    override fun parseChapterId(url: String): String? {
        val cleanUrl = url.trim()
            .substringBefore("#")
            .substringBefore("?")
            .replace("https://", "")
            .replace("http://", "")
        val segments = cleanUrl.split("/").filter { it.isNotEmpty() }
        val bookIndex = segments.indexOf("book")
        if (bookIndex != -1 && bookIndex + 2 < segments.size) {
            return segments[bookIndex + 2]
        }
        return null
    }

    fun sanitizeText(rawText: String, aggressive: Boolean): String {
        // Line-by-line cleaning and footer truncation
        val lines = rawText.split("\n")
        val keptLines = mutableListOf<String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                keptLines.add("")
                continue
            }
            val lower = trimmed.lowercase()

            // Detect definitive footer / promotional sections that mark the end of chapter text
            if (lower.contains("by taboola") ||
                lower.contains("you may like") ||
                lower.contains("you'll also like") ||
                lower.contains("sponsored links") ||
                lower.contains("promoted links") ||
                lower.contains("ads by pubfuture") ||
                lower.contains("chevron_left") ||
                lower.contains("chevron_right") ||
                lower.contains("tap the screen to use advanced tools") ||
                lower.contains("you can use left and right keyboard keys") ||
                lower.contains("sponsoredsponsored") ||
                (lower.contains("ads by") && !lower.contains("shadows") && !lower.contains("reads"))
            ) {
                // We've hit the footer, truncate everything from here onwards
                break
            }

            // Filter out individual advertisement lines or recommendation updates
            if (lower.contains("kwikbet") ||
                lower.contains("pangani:") ||
                lower.contains("joint pain") ||
                lower.contains("stiffnesslearn") ||
                lower.contains("bp exercises") ||
                lower.contains("5minstory.com") ||
                lower.contains("sponsored") ||
                lower.contains("sportsbook") ||
                lower.contains("pubfuture") ||
                lower.matches(Regex(".*\\d+\\s+hours?\\s+ago.*")) ||
                lower.matches(Regex(".*\\d+\\s+mins?\\s+ago.*")) ||
                lower.matches(Regex(".*\\d+\\s+days?\\s+ago.*"))
            ) {
                continue
            }

            keptLines.add(line)
        }

        var clean = keptLines.joinToString("\n")

        for (pattern in AD_PATTERNS) {
            clean = pattern.matcher(clean).replaceAll("")
        }
        if (aggressive) {
            // Remove annotations in square brackets up to 80 chars
            clean = clean.replace(Regex("\\[[^\\]\\n]{0,80}\\]"), "")
        }
        // Deduplicate newlines
        clean = clean.replace(Regex("\\n{3,}"), "\n\n")
        return clean.trim()
    }

    private suspend fun WebView.evaluateJs(script: String): String = withContext(Dispatchers.Main) {
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine { continuation ->
                try {
                    evaluateJavascript(script) { result ->
                        if (continuation.isActive) {
                            continuation.resume(result ?: "null")
                        }
                    }
                } catch (e: Exception) {
                    if (continuation.isActive) {
                        continuation.resume("null")
                    }
                }
            }
        } ?: "null"
    }

    private suspend fun loadUrlAndWait(
        webView: WebView,
        url: String,
        checkReadyJs: String,
        maxWaitSeconds: Int = 30,
        shouldSkip: () -> Boolean = { false }
    ): String {
        return withContext(Dispatchers.Main) {
            try {
                webView.evaluateJs("window.__oldPage = true;")
            } catch (e: Exception) { android.util.Log.w("TomatoScraper", "Failed to mark old page before navigation", e) }
            webView.loadUrl(SecureUrls.toFetchUrl(url))
            val challengeWatch = CloudflareDetector.ChallengeWatch("TomatoMTL")
            var attempts = 0
            val totalAttempts = maxWaitSeconds * 2 // check every 500ms
            var result = "null"
            var lastBodyLength = -1
            var stableChecks = 0
            while (attempts < totalAttempts) {
                delay(500)
                if (!coroutineContext.isActive || shouldSkip()) {
                    break
                }

                // Check if WebView is still showing the old page
                val isOld = webView.evaluateJs("window.__oldPage === true")
                if (isOld == "true" || isOld == "\"true\"") {
                    attempts++
                    continue
                }

                // 1. Unified Cloudflare / Turnstile / security-check detection with grace window
                challengeWatch.check(webView)

                // 2. Evaluate page readiness
                val readyRes = webView.evaluateJs(checkReadyJs)
                if (readyRes != "null" && readyRes != "\"null\"" && readyRes.trim().isNotEmpty()) {
                    result = readyRes
                    val parsedObj = JsResultParser.toJsonObject(readyRes)
                    if (parsedObj != null) {
                        if (parsedObj.optBoolean("ready", false)) {
                            break
                        }
                        // Long text that has stopped growing for ~2 s is the chapter, even if
                        // some small "loading" bits on the page never clear.
                        val len = parsedObj.optString("body").length
                        if (len >= 1500 && len == lastBodyLength) {
                            if (++stableChecks >= 4) break
                        } else {
                            stableChecks = 0
                        }
                        lastBodyLength = len
                    } else {
                        val parsedArr = JsResultParser.toJsonArray(readyRes)
                        if (parsedArr != null && parsedArr.length() > 0) {
                            break
                        } else if (readyRes != "[]" && readyRes != "\"[]\"" && !readyRes.startsWith("{")) {
                            break
                        }
                    }
                }
                attempts++
            }
            result
        }
    }

    override suspend fun scrapeBookInfo(webView: WebView, url: String): BookEntity {
        val checkJs = """
            (() => {
                const q = (s) => { const e = document.querySelector(s); return e ? e.innerText.trim() : ""; };
                const attr = (s, a) => { const e = document.querySelector(s); return e ? e.getAttribute(a) || "" : ""; };
                
                // Resilient synopsis extraction
                let desc = q('.book-description') || q('p.description') || q('#synopsis') || q('.synopsis') || q('.description');
                
                // Resilient author extraction
                let author = "";
                document.querySelectorAll('.book-meta-item, .meta-item, p').forEach(e => {
                    const t = (e.innerText || '').trim();
                    if (/^Author:/i.test(t) && !author) {
                        author = t.replace(/^Author:\s*/i, '').split('\n')[0].trim();
                    }
                });
                
                // Resilient cover extraction (prefer data-src/og:image)
                let cover = attr('meta[property="og:image"]', 'content') || 
                            attr('img.book-cover', 'data-src') ||
                            attr('img.book-cover', 'src') || 
                            attr('.book-cover img', 'data-src') ||
                            attr('.book-cover img', 'src') || 
                            attr('img[src*="cover"]', 'src') || "";
                
                // Resilient title extraction
                let title = attr('meta[property="og:title"]', 'content') || q('h1') || q('.book-title') || q('.book-info h1') || "";
                
                return {
                    ready: title.length > 0,
                    title: title,
                    author: author || "Unknown",
                    synopsis: desc || "No synopsis available.",
                    cover: cover
                };
            })()
        """.trimIndent()

        val jsonStr = loadUrlAndWait(webView, url, checkJs, 25)
        val json = JsResultParser.toJsonObject(jsonStr)
            ?: throw IOException("Failed to load and parse book details")

        val bookId = parseBookId(url) ?: "unknown_book"
        val title = ChapterCleaner.cleanBookTitle(json.optString("title", "").trim())
            .ifEmpty { "Tomato Novel $bookId" }
        val author = json.optString("author", "Unknown").trim().ifEmpty { "Unknown" }
        val synopsis = json.optString("synopsis", "No synopsis available.").trim()
        var coverUrl = json.optString("cover", "").trim()

        if (coverUrl.isNotEmpty() && !coverUrl.contains("wsrv.nl") && !coverUrl.contains("weserv.nl") && coverUrl.startsWith("http")) {
            val encodedCover = java.net.URLEncoder.encode(coverUrl, "UTF-8")
            coverUrl = "https://images.weserv.nl/?url=$encodedCover&output=jpg&w=400"
        }

        return BookEntity(
            id = bookId,
            url = url,
            title = title,
            author = author,
            synopsis = synopsis,
            coverUrl = if (coverUrl.isEmpty()) null else coverUrl,
            coverLocalPath = null,
            lastReadChapterId = null,
            totalChapters = 0,
            updatedAt = System.currentTimeMillis()
        )
    }

    override suspend fun scrapeChapterList(webView: WebView, bookUrl: String): List<String> {
        val checkJs = """
            (() => {
                const links = document.querySelectorAll('a.chapter-link, .chapter-container a, .chapter-list a, #chapter-list a');
                return {
                    ready: links.length > 0,
                    count: links.length
                };
            })()
        """.trimIndent()

        loadUrlAndWait(webView, bookUrl, checkJs, 30)

        val bookId = parseBookId(bookUrl) ?: return emptyList()
        val safeBookId = JsResultParser.jsLiteral(bookId)
        val extractJs = """
            (() => {
                const bookId = $safeBookId;
                const esc = bookId.replace(/[.*+?^${'$'}()|[\]\\]/g, '\\$&');
                const re = new RegExp('^/book/' + esc + '/([^/?#]+)/?${'$'}', 'i');
                const NON_CHAPTER = new Set(['comments', 'reviews', 'review', 'edit', 'report', 'bookmark', 'bookmarks', 'info']);
                const JUNK = ['start reading', 'continue reading', 'read now', 'latest', 'first chapter', 'last chapter'];
                const seen = [];
                const seenSet = new Set();
                
                const collect = (elements) => {
                    elements.forEach(a => {
                        if (a.closest('.latest-chapters, .recent-chapters, .newest-chapters')) return;
                        const h = a.getAttribute('href');
                        if (!h) return;
                        const txt = (a.textContent || '').trim().toLowerCase();
                        if (JUNK.includes(txt)) return;
                        try {
                            const u = new URL(h, location.href);
                            if (u.hostname !== location.hostname) return;
                            const m = u.pathname.match(re);
                            if (!m) return;
                            if (NON_CHAPTER.has(m[1].toLowerCase())) return;
                            const norm = u.origin + u.pathname.replace(/\/$/, '');
                            if (!seenSet.has(norm)) {
                                seenSet.add(norm);
                                seen.push(norm);
                            }
                        } catch(e) {}
                    });
                };

                const containers = document.querySelectorAll('.chapter-container, .chapter-list, #chapter-list');
                if (containers.length) {
                    containers.forEach(c => collect(c.querySelectorAll('a')));
                }
                if (!seen.length) {
                    collect(document.querySelectorAll('a'));
                }
                return seen.slice(0, 10000);
            })()
        """.trimIndent()

        val listJson = withContext(Dispatchers.Main) { webView.evaluateJs(extractJs) }
        // Chapter titles as listed (used to name not-yet-downloaded chapters); best effort.
        runCatching {
            val titlesJs = """
                (() => {
                    const out = {};
                    document.querySelectorAll('a[href*="/book/' + $safeBookId + '/"]').forEach(a => {
                        try {
                            const u = new URL(a.getAttribute('href'), location.href);
                            const t = (a.textContent || '').trim();
                            if (t) out[u.origin + u.pathname.replace(/\/$/, '')] = t;
                        } catch (e) {}
                    });
                    return out;
                })()
            """.trimIndent()
            val raw = withContext(Dispatchers.Main) { webView.evaluateJs(titlesJs) }
            JsResultParser.toJsonObject(raw)?.let { o ->
                o.keys().forEach { k -> TocTitles.put(k, o.optString(k)) }
            }
        }
        val urls = mutableListOf<String>()
        JsResultParser.toJsonArray(listJson)?.let { jsonArray ->
            for (i in 0 until jsonArray.length()) {
                val u = jsonArray.optString(i)
                if (u.isNotBlank()) urls.add(u)
            }
        }
        return urls
    }

    override suspend fun scrapeChapterContent(
        webView: WebView,
        chapterUrl: String,
        shouldSkip: () -> Boolean
    ): Pair<String, String> {
        val checkJs = """
            (() => {
                const container = document.querySelector('#chapter_content') ||
                                  document.querySelector('#noidung') ||
                                  document.querySelector('.chapter-content') ||
                                  document.querySelector('#chapter-content') ||
                                  document.querySelector('article');
                const ph = container ? container.querySelectorAll('.placeholder, .loading').length : 0;
                let body = '';
                if (container) {
                    const clone = container.cloneNode(true);
                    clone.querySelectorAll(
                        'script, style, noscript, iframe, ins, button, form, nav, ' +
                        '.ad, .ads, .adsbygoogle, .ad-container, .chapter-nav, .nav-links, ' +
                        '.comments, #comments, .share, .social, .placeholder, .loading'
                    ).forEach(el => el.remove());
                    clone.querySelectorAll('br').forEach(br => {
                        if (br.parentNode) br.parentNode.replaceChild(document.createTextNode('\n'), br);
                    });
                    clone.querySelectorAll('p, div, li, blockquote, h1, h2, h3, h4').forEach(el => {
                        el.appendChild(document.createTextNode('\n\n'));
                    });
                    body = (clone.textContent || '')
                        .split('\n').map(s => s.trim()).filter(s => s.length > 0).join('\n\n');
                }
                const title = document.querySelector('h1, h2, .chapter-title, .chapter-heading')?.innerText?.trim() || 'Chapter';
                
                return {
                    ready: ph === 0 && body.length > 50,
                    title: title,
                    body: body
                };
            })()
        """.trimIndent()

        // Tomato is slow but reliable: give it the full wait it always had (the short wait and
        // instant prompt are for sites with bot checks).
        val jsonStr = loadUrlAndWait(webView, chapterUrl, checkJs, CHAPTER_WAIT_SECONDS, shouldSkip)
        if (shouldSkip()) throw IOException("Chapter skipped")
        val json = JsResultParser.toJsonObject(jsonStr)
            ?: throw IOException("Failed to scrape chapter text content")

        val title = json.optString("title", "Chapter").trim()
        val body = json.optString("body", "").trim()

        if (body.isEmpty()) {
            throw IOException("No chapter text content found on page")
        }
        // Not marked ready: only a short text counts as not loaded; a long one is the chapter.
        if (!json.optBoolean("ready", false) && body.length < 1000) {
            throw IOException("Chapter text was still loading")
        }

        val bodyLower = body.lowercase()
        val isInvalidPage = (body.length < 2500 && (
            bodyLower.contains("login to") || 
            bodyLower.contains("log in") || 
            bodyLower.contains("sign in to") || 
            bodyLower.contains("limit exceeded") || 
            bodyLower.contains("rate limit") || 
            bodyLower.contains("too many requests") || 
            bodyLower.contains("access denied") || 
            bodyLower.contains("unauthorized") || 
            bodyLower.contains("forbidden") || 
            bodyLower.contains("create an account") || 
            bodyLower.contains("membership") || 
            bodyLower.contains("please register") ||
            bodyLower.contains("sign in with") ||
            bodyLower.contains("google login") ||
            bodyLower.contains("facebook login")
        ))
        if (isInvalidPage) {
            throw IOException("Captured invalid page (Login/Limit/Error message instead of story text)")
        }

        return Pair(title, body)
    }
}
