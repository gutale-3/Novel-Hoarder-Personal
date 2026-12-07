package com.example.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.data.local.AppDatabase
import com.example.data.scraper.SourceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class ChapterUpdateWorker(
    val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val WORK_NAME = "novel_chapter_update_worker"
        const val CHANNEL_ID = "chapter_updates_channel"
        const val NOTIFICATION_ID_BASE = 2000

        fun schedulePeriodicUpdates(context: Context) {
            try {
                val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
                val isEnabled = prefs.getBoolean("enable_auto_check_updates", true)
                val workManager = androidx.work.WorkManager.getInstance(context)

                if (!isEnabled) {
                    workManager.cancelUniqueWork(WORK_NAME)
                    return
                }

                val intervalHours = prefs.getInt("update_check_interval_hours", 12).toLong().coerceIn(4L, 48L)
                val wifiOnly = prefs.getBoolean("update_check_wifi_only", true)

                val constraints = androidx.work.Constraints.Builder()
                    .setRequiredNetworkType(
                        if (wifiOnly) androidx.work.NetworkType.UNMETERED else androidx.work.NetworkType.CONNECTED
                    )
                    .build()

                val updateRequest = androidx.work.PeriodicWorkRequestBuilder<ChapterUpdateWorker>(
                    intervalHours, java.util.concurrent.TimeUnit.HOURS
                )
                    .setConstraints(constraints)
                    .build()

                workManager.enqueueUniquePeriodicWork(
                    WORK_NAME,
                    androidx.work.ExistingPeriodicWorkPolicy.UPDATE,
                    updateRequest
                )
            } catch (t: Throwable) {
                android.util.Log.e("ChapterUpdateWorker", "WorkManager schedule failed gracefully", t)
            }
        }
    }

    override suspend fun doWork(): Result {
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        val isEnabled = prefs.getBoolean("enable_auto_check_updates", true)
        if (!isEnabled) {
            return Result.success()
        }

        val database = AppDatabase.getDatabase(context)
        val bookDao = database.bookDao()

        val books = withContext(Dispatchers.IO) {
            bookDao.getAllBooks()
        }

        if (books.isEmpty()) return Result.success()

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Chapter Updates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when new novel chapters are released"
            }
            notificationManager.createNotificationChannel(channel)
        }

        for ((index, book) in books.withIndex()) {
            try {
                val bookUrl = book.url.trim()
                if (!bookUrl.startsWith("http://", ignoreCase = true) && !bookUrl.startsWith("https://", ignoreCase = true)) {
                    continue
                }
                val scraper = SourceManager.getSourceForUrl(bookUrl)
                // Suppress foreground progressListener updates during background worker runs
                if (scraper is com.example.data.plugin.PluginExecutionEngine) {
                    scraper.onTocProgress = {}
                }

                val chapterUrls = withContext(Dispatchers.Main) {
                    val webView = com.example.util.WebViewFactory.create(context, null)
                    var urls = emptyList<String>()
                    try {
                        urls = scraper.scrapeChapterList(webView, bookUrl)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        com.example.util.WebViewFactory.destroySafely(webView)
                    }
                    urls
                }

                if (chapterUrls.isNotEmpty()) {
                    val localChapters = withContext(Dispatchers.IO) {
                        bookDao.getChaptersForBook(book.id)
                    }
                    val maxChapNum = localChapters.maxOfOrNull { it.chapterNumber } ?: 0

                    var startIndex = 0
                    var nextChapterStart = 1
                    if (maxChapNum > 0) {
                        val sortedLocals = localChapters.sortedByDescending { it.chapterNumber }
                        var matchedIdx = -1
                        var matchedNum = maxChapNum
                        for (loc in sortedLocals) {
                            val idx = chapterUrls.indexOf(loc.url)
                            if (idx >= 0) {
                                matchedIdx = idx
                                matchedNum = loc.chapterNumber
                                break
                            }
                        }
                        startIndex = if (matchedIdx >= 0) matchedIdx + 1 else maxChapNum.coerceAtMost(chapterUrls.size)
                        nextChapterStart = if (matchedIdx >= 0) matchedNum + 1 else maxChapNum + 1
                    }

                    val newChapterUrls = if (startIndex < chapterUrls.size) {
                        chapterUrls.subList(startIndex, chapterUrls.size)
                    } else {
                        emptyList()
                    }
                    val newCount = newChapterUrls.size

                    if (newCount > 0) {
                        val autoGrab = prefs.getBoolean("auto_grab_new_chapters", false)
                        var downloadedCount = 0

                        if (autoGrab) {
                            // Cap per-book downloads per WorkManager run to respect OS execution limits
                            val batchToGrab = newChapterUrls.take(10)
                            val webView = withContext(Dispatchers.Main) {
                                com.example.util.WebViewFactory.create(context, null)
                            }
                            try {
                                batchToGrab.forEachIndexed { offset, chUrl ->
                                    val chNum = nextChapterStart + offset
                                    try {
                                        val (rawTitle, rawBody) = scraper.scrapeChapterContent(webView, chUrl) { false }
                                        if (rawBody.isNotBlank()) {
                                            val chId = scraper.parseChapterId(chUrl) ?: "ch_$chNum"
                                            val hash = try {
                                                val md = java.security.MessageDigest.getInstance("MD5")
                                                md.digest(rawBody.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                                            } catch (_: Exception) {
                                                rawBody.hashCode().toString()
                                            }
                                            val entity = com.example.data.local.ChapterEntity(
                                                id = "${book.id}_$chId",
                                                bookId = book.id,
                                                chapterId = chId,
                                                chapterNumber = chNum,
                                                title = rawTitle.ifBlank { "Chapter $chNum" },
                                                url = chUrl,
                                                content = rawBody,
                                                hash = hash
                                            )
                                            withContext(Dispatchers.IO) {
                                                bookDao.insertChapter(entity)
                                            }
                                            downloadedCount++
                                        }
                                    } catch (e: Exception) {
                                        android.util.Log.w("ChapterUpdateWorker", "Failed auto-grabbing ch $chNum for ${book.title}: ${e.message}")
                                    }
                                    delay(1500L)
                                }
                                if (downloadedCount > 0) {
                                    withContext(Dispatchers.IO) {
                                        val freshCount = bookDao.getChapterCountForBook(book.id)
                                        val freshBook = bookDao.getBookById(book.id)
                                        if (freshBook != null) {
                                            bookDao.updateBook(
                                                freshBook.copy(
                                                    totalChapters = maxOf(freshBook.totalChapters, freshCount),
                                                    updatedAt = System.currentTimeMillis()
                                                )
                                            )
                                        }
                                    }
                                }
                            } finally {
                                withContext(Dispatchers.Main) {
                                    com.example.util.WebViewFactory.destroySafely(webView)
                                }
                            }
                        }

                        val openAppIntent = Intent(context, com.example.MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            putExtra("open_reader_book", book.id)
                        }
                        val openAppPendingIntent = PendingIntent.getActivity(
                            context, index, openAppIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )

                        val bodyText = when {
                            autoGrab && downloadedCount > 0 && downloadedCount < newCount ->
                                "Downloaded $downloadedCount of $newCount new chapters (from Ch. $nextChapterStart)."
                            autoGrab && downloadedCount > 0 ->
                                "Downloaded $downloadedCount new chapter(s) starting at Ch. $nextChapterStart!"
                            else ->
                                "Found $newCount new chapter(s) (from Ch. $nextChapterStart) available to download!"
                        }

                        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.ic_popup_sync)
                            .setContentTitle("New Chapters for ${book.title}")
                            .setContentText(bodyText)
                            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                            .setContentIntent(openAppPendingIntent)
                            .setAutoCancel(true)
                            .build()

                        notificationManager.notify(NOTIFICATION_ID_BASE + index, notification)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            delay(1000)
        }

        return Result.success()
    }
}
