package com.example.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.webkit.WebView
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.data.local.BookmarkEntity
import com.example.data.repository.NovelRepository
import com.example.data.scraper.SourceManager
import com.example.util.NovelCompiler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LibraryManager(
    private val application: Application,
    private val repository: NovelRepository,
    private val scrapingManager: ScrapingManager
) {
    var onClearSelection: (() -> Unit)? = null
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        // The generated sample novels are gone; remove any copies seeded by older versions.
        coroutineScope.launch(Dispatchers.IO) {
            val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("sample_novels_removed", false)) {
                SAMPLE_BOOK_IDS.forEach { id ->
                    if (repository.getBook(id) != null) repository.deleteBook(id)
                }
                prefs.edit().putBoolean("sample_novels_removed", true).apply()
            }
            // One-time tidy of chapter names saved before titles were cleaned on download.
            if (!prefs.getBoolean("chapter_titles_cleaned_v2", false)) {
                // v2: book titles such as "Read X RAW English Translation - WTR-LAB" are cleaned
                // first, so chapter names like "X Chapter 84" can then lose the novel's name.
                runCatching {
                    for (b in repository.getAllBooks()) {
                        if (b.url.startsWith("local://")) continue
                        val clean = com.example.util.ChapterCleaner.cleanBookTitle(b.title)
                        if (clean != b.title) repository.updateBook(b.copy(title = clean))
                    }
                    cleanAllChapterTitles()
                }
                prefs.edit().putBoolean("chapter_titles_cleaned_v2", true).apply()
            }
            // One-time: drop repeated "Chapter N: …" heading lines from the top of stored chapters.
            if (!prefs.getBoolean("chapter_headings_stripped_v1", false)) {
                runCatching {
                    for (b in repository.getAllBooks()) {
                        if (b.url.startsWith("local://")) continue
                        for (ch in repository.getChapters(b.id)) {
                            if (ch.content.isBlank()) continue
                            val stripped = com.example.util.ChapterTextCleaner.stripLeadingHeadings(ch.content)
                            if (stripped != ch.content) repository.updateChapterContent(ch.id, stripped)
                        }
                    }
                }
                prefs.edit().putBoolean("chapter_headings_stripped_v1", true).apply()
            }
            // One-time: remove page navigation copied into chapters ("x", "« PrevTable of
            // Contents", "Next »", "#2Chapter 2: …") from everything already saved.
            if (!prefs.getBoolean("chapter_nav_junk_removed_v1", false)) {
                runCatching { removeJunkFromAllChapters(null) }
                prefs.edit().putBoolean("chapter_nav_junk_removed_v1", true).apply()
            }
            // One-time: upgrade legacy http:// novel, cover, and chapter links to https:// so
            // existing novels keep loading cleanly with cleartext HTTP disabled.
            if (!prefs.getBoolean("http_links_upgraded_v1", false)) {
                runCatching {
                    for (b in repository.getAllBooks()) {
                        val newUrl = if (b.url.startsWith("http://", ignoreCase = true)) "https://" + b.url.substring(7) else b.url
                        val newCover = b.coverUrl?.let { if (it.startsWith("http://", ignoreCase = true)) "https://" + it.substring(7) else it }
                        if (newUrl != b.url || newCover != b.coverUrl) {
                            repository.updateBook(b.copy(url = newUrl, coverUrl = newCover))
                        }
                        val chUpdates = repository.getAllChaptersIncludingHidden(b.id)
                            .filter { it.url.startsWith("http://", ignoreCase = true) }
                            .map { it.copy(url = "https://" + it.url.substring(7)) }
                        if (chUpdates.isNotEmpty()) repository.insertChapters(chUpdates)
                    }
                }
                prefs.edit().putBoolean("http_links_upgraded_v1", true).apply()
            }
        }
    }

    /**
     * Removes navigation lines and repeated headings from stored chapters of one novel (or all
     * when [bookId] is null). @return how many chapters changed.
     */
    suspend fun removeJunkFromAllChapters(bookId: String?): Int {
        var changed = 0
        val books = if (bookId != null) listOfNotNull(repository.getBook(bookId)) else repository.getAllBooks()
        for (b in books) {
            for (ch in repository.getAllChaptersIncludingHidden(b.id)) {
                if (ch.content.isBlank()) continue
                val cleaned = com.example.util.ChapterTextCleaner.removeJunk(ch.content)
                if (cleaned != ch.content) {
                    repository.updateChapterContent(ch.id, cleaned)
                    changed++
                }
            }
        }
        return changed
    }

    /**
     * Strips the novel's name and site names out of every stored chapter title
     * ("ABCD Chapter 4 - WTR-LAB" becomes "Chapter 4"). Imported EPUBs are left as they are.
     * @return number of chapters renamed.
     */
    suspend fun cleanAllChapterTitles(): Int {
        var renamed = 0
        for (book in repository.getAllBooks()) {
            if (book.url.startsWith("local://")) continue
            val source = com.example.data.scraper.SourceManager.getSourceForUrl(book.url).sourceName
            for (ch in repository.getChapters(book.id)) {
                val clean = com.example.util.ChapterTitleCleaner.clean(ch.title, book.title, source, ch.chapterNumber)
                if (clean != ch.title) {
                    repository.updateChapterTitle(ch.id, clean)
                    renamed++
                }
            }
        }
        return renamed
    }

    // --- Book & Chapter Soft-Delete / Restore / Trash Helpers ---
    fun deleteBook(bookId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
                if (prefs.getString("active_reading_book_id", null) == bookId) {
                    prefs.edit().remove("active_reading_book_id").remove("active_reading_chapter_id").remove("active_reading_para_index").apply()
                }
                repository.softDeleteBook(bookId)
                com.example.NovelHoarderApp.getContainer(application).cloudSync.recordRemoval(bookId)
                scrapingManager.addLog("Moved novel to Trash: $bookId")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun restoreBook(bookId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.restoreBook(bookId)
                com.example.NovelHoarderApp.getContainer(application).cloudSync.clearRemoval(bookId)
                scrapingManager.addLog("Restored novel from Trash: $bookId")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun permanentlyDeleteBook(bookId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
                if (prefs.getString("active_reading_book_id", null) == bookId) {
                    prefs.edit().remove("active_reading_book_id").remove("active_reading_chapter_id").remove("active_reading_para_index").apply()
                }
                val context = application.applicationContext
                val folder = File(context.filesDir, bookId)
                if (folder.exists()) {
                    folder.deleteRecursively()
                }
                repository.deleteBook(bookId)
                scrapingManager.addLog("Permanently deleted novel: $bookId")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun softDeleteChapter(chapterId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.softDeleteChapter(chapterId)
                scrapingManager.addLog("Moved chapter to Trash: $chapterId")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun softDeleteChapters(chapterIds: List<String>) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.softDeleteChapters(chapterIds)
                scrapingManager.addLog("Moved ${chapterIds.size} chapters to Trash")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun restoreChapter(chapterId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.restoreChapter(chapterId)
                scrapingManager.addLog("Restored chapter from Trash: $chapterId")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun restoreChapters(chapterIds: List<String>) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.restoreChapters(chapterIds)
                scrapingManager.addLog("Restored ${chapterIds.size} chapters from Trash")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    // --- Chapter Revision History & Undo/Redo ---
    fun undoChapterContent(chapterId: String, onComplete: (Boolean) -> Unit = {}) {
        coroutineScope.launch(Dispatchers.IO) {
            val success = repository.undoChapterContent(chapterId)
            withContext(Dispatchers.Main) {
                if (success) {
                    scrapingManager.addLog("Undid chapter content change for: $chapterId")
                }
                onComplete(success)
            }
        }
    }

    fun redoChapterContent(chapterId: String, onComplete: (Boolean) -> Unit = {}) {
        coroutineScope.launch(Dispatchers.IO) {
            val success = repository.redoChapterContent(chapterId)
            withContext(Dispatchers.Main) {
                if (success) {
                    scrapingManager.addLog("Redid chapter content change for: $chapterId")
                }
                onComplete(success)
            }
        }
    }

    fun restoreChapterRevision(chapterId: String, historyId: String, onComplete: (Boolean) -> Unit = {}) {
        coroutineScope.launch(Dispatchers.IO) {
            val success = repository.restoreChapterToSnapshot(chapterId, historyId)
            withContext(Dispatchers.Main) {
                if (success) {
                    scrapingManager.addLog("Restored chapter revision for: $chapterId")
                }
                onComplete(success)
            }
        }
    }

    fun permanentlyDeleteChapter(chapterId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.getChapter(chapterId)?.let {
                    com.example.util.ChapterUrls.rememberDeleted(application, it.bookId, listOf(it.url))
                }
                repository.deleteChapter(chapterId)
                scrapingManager.addLog("Permanently deleted chapter: $chapterId")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun permanentlyDeleteChapters(chapterIds: List<String>) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                // Remember them so "check for new chapters" doesn't bring them back.
                chapterIds.mapNotNull { repository.getChapter(it) }.groupBy { it.bookId }.forEach { (bookId, list) ->
                    com.example.util.ChapterUrls.rememberDeleted(application, bookId, list.map { it.url })
                }
                repository.deleteChapters(chapterIds)
                scrapingManager.addLog("Permanently deleted ${chapterIds.size} chapters")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun emptyTrash() {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                // Each trashed novel's own folder (downloaded images etc.) goes too.
                repository.getDeletedBooks().forEach {
                    File(application.applicationContext.filesDir, it.id).deleteRecursively()
                    com.example.util.ChapterUrls.forget(application, it.id)
                }
                repository.getDeletedChapters().groupBy { it.bookId }.forEach { (bookId, list) ->
                    com.example.util.ChapterUrls.rememberDeleted(application, bookId, list.map { it.url })
                }
                repository.emptyTrash()
                scrapingManager.addLog("Emptied trash permanently")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun moveChapterUp(bookId: String, chapterId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.moveChapterUp(bookId, chapterId)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun moveChapterDown(bookId: String, chapterId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.moveChapterDown(bookId, chapterId)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun moveChaptersUp(bookId: String, chapterIds: List<String>) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.moveChaptersUp(bookId, chapterIds)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun moveChaptersDown(bookId: String, chapterIds: List<String>) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.moveChaptersDown(bookId, chapterIds)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun md5(input: String): String {
        try {
            val md = java.security.MessageDigest.getInstance("MD5")
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            return input.hashCode().toString()
        }
    }

    fun addSingleChapter(
        bookId: String,
        title: String,
        chapterNumber: Int,
        content: String,
        onComplete: () -> Unit
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            val allChapters = repository.getChapters(bookId).sortedBy { it.chapterNumber }
            
            val newChId = "${bookId}_ch_manual_${System.currentTimeMillis()}"
            val newChapter = ChapterEntity(
                id = newChId,
                bookId = bookId,
                chapterId = "manual_${System.currentTimeMillis()}",
                chapterNumber = chapterNumber,
                title = title.trim(),
                url = "local://$bookId/ch/manual_${System.currentTimeMillis()}",
                content = content,
                hash = md5(content),
                isRead = false,
                isArchived = false,
                isDeleted = false
            )
            
            // Shift any chapters that have >= chapterNumber to avoid duplicates
            for (ch in allChapters) {
                if (ch.chapterNumber >= chapterNumber) {
                    repository.insertChapter(ch.copy(chapterNumber = ch.chapterNumber + 1))
                }
            }
            
            // Insert the new chapter
            repository.insertChapter(newChapter)
            
            // Update book total count
            val totalCount = repository.getChapterCount(bookId)
            repository.getBook(bookId)?.let { currentBook ->
                if (totalCount > currentBook.totalChapters) {
                    repository.insertBook(currentBook.copy(totalChapters = totalCount))
                }
            }
            
            withContext(Dispatchers.Main) {
                onComplete()
            }
        }
    }

    fun resequenceChapters(
        bookId: String,
        prefix: String,
        startNumber: Int,
        onComplete: (Int) -> Unit
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            val activeChapters = repository.getChapters(bookId)
            val archivedChapters = repository.getArchivedChapters(bookId)
            val allChapters = (activeChapters + archivedChapters).sortedBy { it.chapterNumber }
            
            var currentNum = startNumber
            for (ch in allChapters) {
                val newTitle = if (prefix.trim().isEmpty()) {
                    "$currentNum"
                } else {
                    "${prefix.trim()} $currentNum"
                }
                
                repository.insertChapter(ch.copy(title = newTitle, chapterNumber = currentNum))
                currentNum++
            }
            
            withContext(Dispatchers.Main) {
                onComplete(allChapters.size)
            }
        }
    }

    fun compileFormat(book: BookEntity, format: String, onFinished: (Boolean, String) -> Unit) {
        coroutineScope.launch(Dispatchers.IO) {
            val context = application.applicationContext
            val chapters = repository.getChapters(book.id)
            val outputFolder = File(context.filesDir, book.id)
            if (!outputFolder.exists()) outputFolder.mkdirs()

            if (format == "EPUB") {
                val file = File(outputFolder, "${book.id}.epub")
                val ok = NovelCompiler.compileEpub(context, book, chapters, file)
                withContext(Dispatchers.Main) {
                    onFinished(ok, if (ok) file.absolutePath else "")
                }
            } else if (format == "PDF") {
                val file = File(outputFolder, "${book.id}.pdf")
                val ok = NovelCompiler.compilePdf(context, book, chapters, file)
                withContext(Dispatchers.Main) {
                    onFinished(ok, if (ok) file.absolutePath else "")
                }
            }
        }
    }

    // --- Bulk Operations ---
    fun bulkDeleteBooks(bookIds: Set<String>) {
        coroutineScope.launch(Dispatchers.IO) {
            val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
            val sync = com.example.NovelHoarderApp.getContainer(application).cloudSync
            for (id in bookIds) {
                if (prefs.getString("active_reading_book_id", null) == id) {
                    prefs.edit().remove("active_reading_book_id").remove("active_reading_chapter_id").remove("active_reading_para_index").apply()
                }
                repository.softDeleteBook(id)
                sync.recordRemoval(id) // so other devices drop it too
            }
            withContext(Dispatchers.Main) {
                onClearSelection?.invoke()
            }
        }
    }

    fun bulkReScrapeBooks(bookIds: Set<String>, onResult: (String) -> Unit) {
        coroutineScope.launch(Dispatchers.IO) {
            var checked = 0
            var added = 0
            for (id in bookIds) {
                val book = repository.getBook(id) ?: continue
                try {
                    val scraper = SourceManager.getSourceForUrl(book.url)
                    val urls = withContext(Dispatchers.Main) {
                        val webView = com.example.util.WebViewFactory.create(application.applicationContext, null)
                        try {
                            scraper.scrapeChapterList(webView, book.url)
                        } finally {
                            com.example.util.WebViewFactory.destroySafely(webView)
                        }
                    }
                    if (urls.isNotEmpty()) {
                        val currentCount = repository.getChapterCount(book.id)
                        val diff = urls.size - currentCount
                        if (diff > 0) {
                            added += diff
                        }
                    }
                    checked++
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            withContext(Dispatchers.Main) {
                onClearSelection?.invoke()
                onResult("Checked $checked novels. Found $added new chapters to download!")
            }
        }
    }

    // --- Library Backup / Restore ---
    fun backupLibrary(context: Context, onResult: (Boolean, String) -> Unit) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val jsonString = com.example.util.BackupRestoreManager.generateBackupMetadataJson(
                    repository = repository,
                    context = context
                )
                val backupFile = java.io.File(context.cacheDir, "novel_hoarder_library_backup.json")
                backupFile.writeText(jsonString)
                
                withContext(Dispatchers.Main) {
                    onResult(true, backupFile.absolutePath)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    onResult(false, e.message ?: "Failed to generate backup")
                }
            }
        }
    }

    fun restoreLibrary(context: Context, uri: Uri, onResult: (Boolean, String) -> Unit) {
        coroutineScope.launch(Dispatchers.IO) {
            val result = com.example.util.BackupRestoreManager.restoreFullBackupZip(context, repository, uri)
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    val count = result.getOrDefault(0)
                    onResult(true, "Library restored successfully ($count novels restored)!")
                } else {
                    onResult(false, "Failed to restore: ${result.exceptionOrNull()?.message ?: "Unknown error"}")
                }
            }
        }
    }

    // --- Import Local File ---
    fun importLocalFile(context: Context, uri: Uri, isEpub: Boolean, customUrl: String? = null, onResult: (Boolean, String) -> Unit) {
        coroutineScope.launch(Dispatchers.IO) {
            val importRes = com.example.util.EpubImporter.import(context, uri)
            
            if (importRes != null) {
                val bookWithCover = com.example.util.EpubImporter.saveCoverAndBuildBook(context, importRes.book, importRes.coverBytes)
                val finalUrl = if (!customUrl.isNullOrBlank()) customUrl.trim() else bookWithCover.url
                val updatedBook = bookWithCover.copy(url = finalUrl)
                
                repository.insertBookAndChapters(updatedBook, importRes.chapters)
                
                val warnText = if (importRes.warnings.isNotEmpty()) "\nWarnings:\n" + importRes.warnings.joinToString("\n") else ""
                withContext(Dispatchers.Main) {
                    onResult(true, "Imported \"${updatedBook.title}\" with ${importRes.chapters.size} chapters!$warnText")
                }
            } else {
                withContext(Dispatchers.Main) {
                    onResult(false, "Failed to parse local book file. Ensure the format is valid.")
                }
            }
        }
    }

    fun importLocalFileWithProgress(
        context: Context,
        uri: Uri,
        customUrl: String? = null,
        customTitle: String? = null,
        onProgress: (com.example.util.ImportProgress) -> Unit,
        onComplete: (Boolean, String, com.example.util.ImportResult?) -> Unit
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            val importRes = com.example.util.EpubImporter.import(context, uri) { prog ->
                coroutineScope.launch(Dispatchers.Main) {
                    onProgress(prog)
                }
            }

            if (importRes != null) {
                val finalTitle = if (!customTitle.isNullOrBlank()) customTitle.trim() else importRes.book.title
                val bookWithTitle = importRes.book.copy(title = finalTitle)
                val bookWithCover = com.example.util.EpubImporter.saveCoverAndBuildBook(context, bookWithTitle, importRes.coverBytes)
                val finalUrl = if (!customUrl.isNullOrBlank()) customUrl.trim() else bookWithCover.url
                val updatedBook = bookWithCover.copy(url = finalUrl)

                repository.insertBookAndChapters(updatedBook, importRes.chapters)

                val warnText = if (importRes.warnings.isNotEmpty()) "\nWarnings:\n" + importRes.warnings.take(5).joinToString("\n") else ""
                val msg = "Successfully imported \"${updatedBook.title}\" (${importRes.chapters.size} chapters).$warnText"

                withContext(Dispatchers.Main) {
                    onComplete(true, msg, importRes.copy(book = updatedBook))
                }
            } else {
                withContext(Dispatchers.Main) {
                    onComplete(false, "Failed to import file. Ensure file is an EPUB or readable text document.", null)
                }
            }
        }
    }

    // --- Update Book Details (Cover, Author, Title, URL, Category) ---
    fun updateBookDetails(
        bookId: String,
        newTitle: String,
        newAuthor: String,
        newUrl: String,
        newCoverUrl: String?,
        newCoverLocalPath: String?,
        newCategory: String? = null,
        onResult: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            val book = repository.getBook(bookId)
            if (book != null) {
                val updatedBook = book.copy(
                    title = newTitle.trim(),
                    author = newAuthor.trim(),
                    url = if (newUrl.isNotBlank()) newUrl.trim() else book.url,
                    coverUrl = newCoverUrl?.trim()?.ifEmpty { null },
                    coverLocalPath = newCoverLocalPath?.trim()?.ifEmpty { null },
                    category = newCategory?.trim()?.ifEmpty { null } ?: book.category,
                    updatedAt = System.currentTimeMillis()
                )
                repository.insertBook(updatedBook)
                runCatching {
                    com.example.NovelHoarderApp.getContainer(application).cloudSync.recordBookMetaUpdate(bookId)
                }
                withContext(Dispatchers.Main) {
                    onResult(true, "Novel details updated successfully!")
                }
            } else {
                withContext(Dispatchers.Main) {
                    onResult(false, "Novel not found.")
                }
            }
        }
    }

    fun bulkUpdateCategory(bookIds: Set<String>, category: String, onResult: (String) -> Unit = {}) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                repository.updateBooksCategory(bookIds.toList(), category)
                runCatching {
                    val sync = com.example.NovelHoarderApp.getContainer(application).cloudSync
                    for (id in bookIds) sync.recordBookMetaUpdate(id)
                }
                withContext(Dispatchers.Main) {
                    onClearSelection?.invoke()
                    onResult("Moved ${bookIds.size} novels to \"$category\"")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult("Failed to update category: ${e.message}")
                }
            }
        }
    }

    // --- Background Chapter Updates Checker ---
    fun scheduleChapterUpdatesCheck() {
        val context = application.applicationContext
        try {
            // Cancel legacy unconstrained periodic work that ignored Wi-Fi-only settings.
            androidx.work.WorkManager.getInstance(context).cancelUniqueWork("chapter_updates_work")
            com.example.background.ChapterUpdateWorker.schedulePeriodicUpdates(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private companion object {
        val SAMPLE_BOOK_IDS = listOf(
            "sample_cultivator_ascension", "sample_shadow_monarch", "sample_cyber_alchemist",
            "sample_starlight_archmage", "sample_dungeon_sovereign"
        )
    }
}
