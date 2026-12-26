package com.example.viewmodel

import android.util.Log
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.scraper.SourceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Handles background prefetch of the next few chapters while reading.
 * (Heavy AI polishing, AI glossary generation, and AI discovery were intentionally removed.)
 */
class AiFeaturesManager(
    private val repository: NovelRepository,
    private val settings: SettingsManager
) {
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var aggressiveCleanProvider: () -> Boolean = { false }

    // --- Auto-download Next Chapters ---
    fun triggerAutoDownloadNextChapters(book: BookEntity, currentChapter: ChapterEntity) {
        if (!settings.autoDownloadNextEnabled) return
        coroutineScope.launch(Dispatchers.IO) {
            try {
                if (book.url.startsWith("local://")) return@launch
                val scraper = SourceManager.getSourceForUrl(book.url)
                val webView = withContext(Dispatchers.Main) {
                    com.example.util.WebViewFactory.create(settings.application.applicationContext)
                }

                try {
                    val chapterUrls = withContext(Dispatchers.Main) {
                        scraper.scrapeChapterList(webView, book.url)
                    }
                    if (chapterUrls.isEmpty()) return@launch

                    val currentIdx = chapterUrls.indexOfFirst { it == currentChapter.url }
                    if (currentIdx == -1) return@launch

                    val nextUrls = chapterUrls.drop(currentIdx + 1).take(3)
                    val glossaries = repository.getGlossary(book.id)

                    for ((offset, nextUrl) in nextUrls.withIndex()) {
                        val absoluteChapterNum = currentChapter.chapterNumber + 1 + offset
                        val chapId = scraper.parseChapterId(nextUrl) ?: "ch_$absoluteChapterNum"
                        val fullChapId = "${book.id}_$chapId"

                        val existing = repository.getChapter(fullChapId)
                        if (existing != null && existing.content.length > 100) {
                            continue
                        }

                        try {
                            val rawContent = withContext(Dispatchers.Main) {
                                scraper.scrapeChapterContent(webView, nextUrl) { false }
                            }
                            val title = rawContent.first
                            var cleanedBody = com.example.viewmodel.cleanScrapedBody(
                                scraper, rawContent.second, aggressiveCleanProvider()
                            )

                            if (glossaries.isNotEmpty()) {
                                cleanedBody = repository.applyGlossary(cleanedBody, glossaries)
                            }

                            val md5 = java.security.MessageDigest.getInstance("MD5")
                            val hash = md5.digest(cleanedBody.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

                            val chapterEntity = ChapterEntity(
                                id = fullChapId,
                                bookId = book.id,
                                chapterId = chapId,
                                chapterNumber = absoluteChapterNum,
                                title = title,
                                url = nextUrl,
                                content = cleanedBody,
                                hash = hash
                            )
                            repository.insertChapter(chapterEntity)
                        } catch (e: Exception) {
                            Log.e("AiFeaturesManager", "Couldn't download the next chapter $nextUrl", e)
                        }
                    }
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                        com.example.util.WebViewFactory.destroySafely(webView)
                    }
                }
            } catch (e: Exception) {
                Log.e("AiFeaturesManager", "Automatic download of the next chapters failed", e)
            }
        }
    }
}
