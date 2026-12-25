package com.example.data.repository

import com.example.data.local.*
import kotlinx.coroutines.flow.Flow
import java.io.File

class NovelRepository(private val bookDao: BookDao) {

    val allBooks: Flow<List<BookEntity>> = bookDao.getAllBooksFlow()
    val deletedBooks: Flow<List<BookEntity>> = bookDao.getDeletedBooksFlow()
    val deletedChapters: Flow<List<ChapterEntity>> = bookDao.getDeletedChaptersFlow()

    suspend fun getAllBooks(): List<BookEntity> = bookDao.getAllBooks()

    suspend fun getBook(id: String): BookEntity? = bookDao.getBookById(id)

    fun getBookFlow(id: String): Flow<BookEntity?> = bookDao.getBookByIdFlow(id)

    suspend fun insertBook(book: BookEntity) = bookDao.insertBook(book)

    suspend fun insertBookAndChapters(book: BookEntity, chapters: List<ChapterEntity>) = bookDao.insertBookAndChapters(book, chapters)

    suspend fun updateBook(book: BookEntity) = bookDao.updateBook(book)

    // Soft delete book (move to trash)
    suspend fun softDeleteBook(id: String) = bookDao.softDeleteBookFully(id)

    // Restore book from trash
    suspend fun restoreBook(id: String) = bookDao.restoreBookFully(id)

    // Permanently delete book
    suspend fun deleteBook(id: String) = bookDao.deleteBookFully(id)

    suspend fun getBookCount(): Int = bookDao.getBookCount()

    // --- Chapters ---
    fun getChaptersFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getChaptersForBookFlow(bookId)

    suspend fun getChapters(bookId: String): List<ChapterEntity> = bookDao.getChaptersForBook(bookId)

    suspend fun getChapterSyncRows(bookId: String): List<ChapterEntity> = bookDao.getChapterSyncRows(bookId)
    suspend fun setChapterText(id: String, content: String, hash: String, downloadedAt: Long) =
        bookDao.setChapterText(id, content, hash, downloadedAt)

    /** Hidden and trashed chapters too. */
    suspend fun getAllChaptersIncludingHidden(bookId: String): List<ChapterEntity> =
        bookDao.getAllChaptersForBookIncludingHidden(bookId)

    suspend fun getDeletedBooks(): List<BookEntity> = bookDao.getDeletedBooks()

    suspend fun getDeletedChapters(): List<ChapterEntity> = bookDao.getDeletedChapters()

    /** Inserts [chapter] at its chapterNumber, moving that slot and everything after it down one. */
    suspend fun insertChapterAt(chapter: ChapterEntity) {
        bookDao.shiftChaptersFrom(chapter.bookId, chapter.chapterNumber)
        bookDao.insertChapter(chapter)
    }

    fun getArchivedChaptersFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getArchivedChaptersForBookFlow(bookId)

    suspend fun getArchivedChapters(bookId: String): List<ChapterEntity> = bookDao.getArchivedChaptersForBook(bookId)

    suspend fun getChapter(id: String): ChapterEntity? = bookDao.getChapterById(id)

    fun getChapterFlow(id: String): Flow<ChapterEntity?> = bookDao.getChapterByIdFlow(id)

    /** Light chapter lists for display (no text); see BookDao.getChapterOutlineFlow. */
    fun getChapterOutlineFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getChapterOutlineFlow(bookId)
    fun getArchivedChapterOutlineFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getArchivedChapterOutlineFlow(bookId)

    suspend fun insertChapter(chapter: ChapterEntity) = bookDao.insertChapter(chapter)

    suspend fun updateChapterTitle(id: String, title: String) = bookDao.updateChapterTitle(id, title)

    suspend fun updateChapterNumber(id: String, number: Int) = bookDao.updateChapterNumber(id, number)

    suspend fun insertChapters(chapters: List<ChapterEntity>) = bookDao.insertChapters(chapters)

    // Move Chapter Up / Down (Reordering)
    suspend fun moveChapterUp(bookId: String, chapterId: String) {
        val chapters = bookDao.getChaptersForBook(bookId)
        val idx = chapters.indexOfFirst { it.id == chapterId }
        if (idx > 0) {
            val curr = chapters[idx]
            val prev = chapters[idx - 1]
            bookDao.updateChapterNumber(curr.id, prev.chapterNumber)
            bookDao.updateChapterNumber(prev.id, curr.chapterNumber)
        }
    }

    suspend fun moveChapterDown(bookId: String, chapterId: String) {
        val chapters = bookDao.getChaptersForBook(bookId)
        val idx = chapters.indexOfFirst { it.id == chapterId }
        if (idx != -1 && idx < chapters.size - 1) {
            val curr = chapters[idx]
            val next = chapters[idx + 1]
            bookDao.updateChapterNumber(curr.id, next.chapterNumber)
            bookDao.updateChapterNumber(next.id, curr.chapterNumber)
        }
    }

    suspend fun moveChaptersUp(bookId: String, chapterIds: List<String>) {
        val chapters = bookDao.getChaptersForBook(bookId).toMutableList()
        val sortedIds = chapters.map { it.id }.filter { chapterIds.contains(it) }
        for (id in sortedIds) {
            val idx = chapters.indexOfFirst { it.id == id }
            if (idx > 0) {
                val curr = chapters[idx]
                val prev = chapters[idx - 1]
                val tempNum = curr.chapterNumber
                val prevNum = prev.chapterNumber
                bookDao.updateChapterNumber(curr.id, prevNum)
                bookDao.updateChapterNumber(prev.id, tempNum)
                val updatedCurr = curr.copy(chapterNumber = prevNum)
                val updatedPrev = prev.copy(chapterNumber = tempNum)
                chapters[idx] = updatedPrev
                chapters[idx - 1] = updatedCurr
            }
        }
    }

    suspend fun moveChaptersDown(bookId: String, chapterIds: List<String>) {
        val chapters = bookDao.getChaptersForBook(bookId).toMutableList()
        val sortedIds = chapters.map { it.id }.filter { chapterIds.contains(it) }.reversed()
        for (id in sortedIds) {
            val idx = chapters.indexOfFirst { it.id == id }
            if (idx != -1 && idx < chapters.size - 1) {
                val curr = chapters[idx]
                val next = chapters[idx + 1]
                val tempNum = curr.chapterNumber
                val nextNum = next.chapterNumber
                bookDao.updateChapterNumber(curr.id, nextNum)
                bookDao.updateChapterNumber(next.id, tempNum)
                val updatedCurr = curr.copy(chapterNumber = nextNum)
                val updatedNext = next.copy(chapterNumber = tempNum)
                chapters[idx] = updatedNext
                chapters[idx + 1] = updatedCurr
            }
        }
    }

    /** "I've read everything up to here": marks every earlier chapter read. Returns how many changed. */
    suspend fun markChaptersReadBefore(bookId: String, number: Int): Int =
        bookDao.markChaptersReadBefore(bookId, number, System.currentTimeMillis())

    suspend fun updateChapterReadStatus(chapterId: String, isRead: Boolean, readAt: Long? = if (isRead) System.currentTimeMillis() else null) = bookDao.updateChapterReadStatus(chapterId, isRead, readAt)

    suspend fun updateChaptersReadStatus(chapterIds: List<String>, isRead: Boolean, readAt: Long? = if (isRead) System.currentTimeMillis() else null) = bookDao.updateChaptersReadStatus(chapterIds, isRead, readAt)

    suspend fun updateChapterArchiveStatus(chapterId: String, isArchived: Boolean) = bookDao.updateChapterArchiveStatus(chapterId, isArchived)

    suspend fun updateChaptersArchiveStatus(chapterIds: List<String>, isArchived: Boolean) = bookDao.updateChaptersArchiveStatus(chapterIds, isArchived)

    // Soft delete / restore chapters
    suspend fun softDeleteChapter(id: String) = bookDao.softDeleteChapterById(id)

    suspend fun softDeleteChapters(ids: List<String>) = bookDao.softDeleteChaptersByIds(ids)

    suspend fun restoreChapter(id: String) = bookDao.restoreChapterById(id)

    suspend fun restoreChapters(ids: List<String>) = bookDao.restoreChaptersByIds(ids)

    // Permanently delete chapters
    suspend fun deleteChapter(id: String) = bookDao.deleteChapterById(id)

    suspend fun deleteChapters(ids: List<String>) = bookDao.deleteChaptersByIds(ids)

    // Trash management
    /** Also removes trashed novels' bookmarks, recaps, glossaries and polished copies. */
    suspend fun emptyTrash() {
        for (book in bookDao.getDeletedBooks()) bookDao.deleteBookFully(book.id)
        bookDao.permanentlyDeleteAllDeletedChapters()
    }

    suspend fun getChapterCount(bookId: String): Int = bookDao.getChapterCountForBook(bookId)

    suspend fun getDownloadedChapterCount(bookId: String): Int = bookDao.getDownloadedChapterCount(bookId)

    fun getDownloadedChapterCountFlow(bookId: String): Flow<Int> = bookDao.getDownloadedChapterCountFlow(bookId)

    suspend fun getPendingChapters(bookId: String, limit: Int): List<ChapterEntity> = bookDao.getPendingChapters(bookId, limit)

    suspend fun getPendingVisibleChapters(bookId: String, limit: Int): List<ChapterEntity> = bookDao.getPendingVisibleChapters(bookId, limit)

    suspend fun getPendingVisibleCount(bookId: String): Int = bookDao.getPendingVisibleCount(bookId)

    suspend fun getNextPendingChapter(bookId: String, afterNumber: Int): ChapterEntity? = bookDao.getNextPendingChapter(bookId, afterNumber)

    suspend fun getTotalChapterCount(): Int = bookDao.getTotalChapterCount()

    // --- Glossaries ---
    fun getGlossaryFlow(bookId: String): Flow<List<GlossaryEntity>> = bookDao.getGlossaryForBookFlow(bookId)

    suspend fun getGlossary(bookId: String): List<GlossaryEntity> = bookDao.getGlossaryForBook(bookId)

    suspend fun insertGlossary(glossary: GlossaryEntity) = bookDao.insertGlossary(glossary)

    suspend fun deleteGlossary(glossary: GlossaryEntity) = bookDao.deleteGlossary(glossary)

    suspend fun clearGlossary(bookId: String) = bookDao.clearGlossaryForBook(bookId)

    // --- Polished Chapters ---
    suspend fun getPolishedChapter(chapterId: String): PolishedChapterEntity? = bookDao.getPolishedChapter(chapterId)

    fun getPolishedChapterFlow(chapterId: String): Flow<PolishedChapterEntity?> = bookDao.getPolishedChapterFlow(chapterId)

    suspend fun insertPolishedChapter(polished: PolishedChapterEntity) = bookDao.insertPolishedChapter(polished)

    suspend fun deletePolishedChapter(chapterId: String) = bookDao.deletePolishedChapter(chapterId)

    // --- Chapter Recaps ---
    suspend fun getChapterRecap(chapterId: String): ChapterRecapEntity? = bookDao.getChapterRecap(chapterId)

    suspend fun insertChapterRecap(recap: ChapterRecapEntity) = bookDao.insertChapterRecap(recap)

    suspend fun deleteChapterRecap(chapterId: String) = bookDao.deleteChapterRecap(chapterId)

    // --- Bulk Updates / Find-and-Replace ---
    suspend fun updateChapterContent(id: String, content: String) = bookDao.updateChapterContent(id, content)

    // --- Bookmarks ---
    fun getBookmarksFlow(bookId: String): Flow<List<BookmarkEntity>> = bookDao.getBookmarksForBookFlow(bookId)

    suspend fun insertBookmark(bookmark: BookmarkEntity) = bookDao.insertBookmark(bookmark)

    suspend fun deleteBookmark(id: String) = bookDao.deleteBookmarkById(id)

    // --- Unread Counts ---
    suspend fun getUnreadChapterCount(bookId: String): Int = bookDao.getUnreadChapterCount(bookId)

    fun getUnreadChapterCountFlow(bookId: String): Flow<Int> = bookDao.getUnreadChapterCountFlow(bookId)

    // --- Bulk Backup Helpers ---
    suspend fun getAllBookmarks(): List<BookmarkEntity> = bookDao.getAllBookmarks()
    suspend fun getAllGlossaries(): List<GlossaryEntity> = bookDao.getAllGlossaries()
    suspend fun insertBooks(books: List<BookEntity>) = bookDao.insertBooks(books)
    suspend fun insertGlossaries(glossaries: List<GlossaryEntity>) = bookDao.insertGlossaries(glossaries)
    suspend fun insertBookmarks(bookmarks: List<BookmarkEntity>) = bookDao.insertBookmarks(bookmarks)

    // --- Reading Sessions & Stats ---
    suspend fun recordReadingSession(bookId: String, chapterId: String, durationSeconds: Long, wordsRead: Int) {
        if (durationSeconds <= 0 && wordsRead <= 0) return
        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val todayStr = dateFormat.format(java.util.Date())
        val session = ReadingSessionEntity(
            bookId = bookId,
            chapterId = chapterId,
            date = todayStr,
            durationSeconds = durationSeconds,
            wordsRead = wordsRead,
            timestamp = System.currentTimeMillis()
        )
        bookDao.insertReadingSession(session)
    }

    fun getAllReadingSessionsFlow(): Flow<List<ReadingSessionEntity>> = bookDao.getAllReadingSessionsFlow()
    suspend fun getAllReadingSessions(): List<ReadingSessionEntity> = bookDao.getAllReadingSessions()
    fun getReadingSessionsForBookFlow(bookId: String): Flow<List<ReadingSessionEntity>> = bookDao.getReadingSessionsForBookFlow(bookId)
    suspend fun getTotalReadingTimeSeconds(): Long = bookDao.getTotalReadingTimeSeconds()
    fun getTotalReadingTimeSecondsFlow(): Flow<Long> = bookDao.getTotalReadingTimeSecondsFlow()
    suspend fun getTotalWordsRead(): Long = bookDao.getTotalWordsRead()
    fun getTotalWordsReadFlow(): Flow<Long> = bookDao.getTotalWordsReadFlow()
    suspend fun getDistinctReadingDates(): List<String> = bookDao.getDistinctReadingDates()
    suspend fun insertReadingSessions(sessions: List<ReadingSessionEntity>) = bookDao.insertReadingSessions(sessions)
    suspend fun clearAllReadingSessions() = bookDao.clearAllReadingSessions()

    // --- Text Replacement Rules ---
    fun getAllReplacementRulesFlow(): Flow<List<TextReplacementRuleEntity>> = bookDao.getAllReplacementRulesFlow()
    suspend fun getAllReplacementRules(): List<TextReplacementRuleEntity> = bookDao.getAllReplacementRules()
    fun getReplacementRulesForBookFlow(bookId: String): Flow<List<TextReplacementRuleEntity>> = bookDao.getReplacementRulesForBookFlow(bookId)
    suspend fun getReplacementRulesForBook(bookId: String): List<TextReplacementRuleEntity> = bookDao.getReplacementRulesForBook(bookId)
    suspend fun insertReplacementRule(rule: TextReplacementRuleEntity): Long = bookDao.insertReplacementRule(rule)
    suspend fun updateReplacementRule(rule: TextReplacementRuleEntity) = bookDao.updateReplacementRule(rule)
    suspend fun deleteReplacementRule(rule: TextReplacementRuleEntity) = bookDao.deleteReplacementRule(rule)
    suspend fun deleteReplacementRuleById(id: Long) = bookDao.deleteReplacementRuleById(id)
    suspend fun insertReplacementRules(rules: List<TextReplacementRuleEntity>) = bookDao.insertReplacementRules(rules)

    // --- Batch Stats (Eliminating N+1 Queries) ---
    val allBookStatsFlow: Flow<List<BookStats>> = bookDao.getAllBookStatsFlow()
    suspend fun getAllBookStats(): List<BookStats> = bookDao.getAllBookStats()

    // --- Category Management ---
    suspend fun updateBookCategory(bookId: String, category: String) = bookDao.updateBookCategory(bookId, category)
    suspend fun updateBooksCategory(bookIds: List<String>, category: String) = bookDao.updateBooksCategory(bookIds, category)

    // --- In-Novel & Global Chapter Search ---
    suspend fun searchChaptersInBook(bookId: String, query: String): List<ChapterEntity> = bookDao.searchChaptersInBook(bookId, query)
    suspend fun searchAllChapters(query: String, limit: Int = 100): List<ChapterEntity> = bookDao.searchAllChapters(query, limit)

    // --- Storage Space Reclamation ---
    suspend fun clearReadChaptersContent(bookId: String): Int = bookDao.clearReadChaptersContent(bookId)
    suspend fun clearAllReadChaptersContent(): Int = bookDao.clearAllReadChaptersContent()
    suspend fun getTotalDownloadedChapterCount(): Int = bookDao.getTotalDownloadedChapterCount()
    fun getTotalDownloadedChapterCountFlow(): Flow<Int> = bookDao.getTotalDownloadedChapterCountFlow()
    suspend fun deleteOtherAutoSaveBookmarks(bookId: String, keepId: String) = bookDao.deleteOtherAutoSaveBookmarks(bookId, keepId)

    // --- Glossary & Text Rule application helpers ---
    fun applyGlossary(text: String, glossary: List<GlossaryEntity>): String {
        var cleanText = text
        for (item in glossary) {
            if (item.originalText.isNotEmpty()) {
                cleanText = cleanText.replace(item.originalText, item.replacementText, ignoreCase = true)
            }
        }
        return cleanText
    }

    fun applyReplacementRules(text: String, rules: List<TextReplacementRuleEntity>): String {
        var cleanText = text
        for (rule in rules) {
            if (!rule.isEnabled || rule.pattern.isEmpty()) continue
            try {
                if (rule.isRegex) {
                    val regexOption = if (rule.isCaseSensitive) setOf() else setOf(RegexOption.IGNORE_CASE)
                    cleanText = cleanText.replace(Regex(rule.pattern, regexOption), rule.replacement)
                } else {
                    cleanText = cleanText.replace(rule.pattern, rule.replacement, ignoreCase = !rule.isCaseSensitive)
                }
            } catch (e: Exception) {
                // If regex pattern is invalid or execution fails, preserve original text gracefully
            }
        }
        return cleanText
    }

    suspend fun getOtherAutoSaveBookmarkIds(bookId: String, keepId: String): List<String> =
        bookDao.getOtherAutoSaveBookmarkIds(bookId, keepId)

    /**
     * Smart Space Saver:
     * Prunes text content from read chapters older than the latest [keepLastCount] read chapters for each book.
     * Skips imported local:// EPUB/TXT books and hand-added chapters (local:// or blank URL) because
     * they cannot be re-downloaded.
     * All metadata, chapter numbers, read flags, and bookmarks are preserved.
     * Returns the total count of chapters whose text was cleared to free device storage.
     */
    suspend fun pruneOldReadChapters(keepLastCount: Int): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val books = getAllBooks()
        var totalPruned = 0
        for (book in books) {
            if (book.url.startsWith("local://", ignoreCase = true) || book.url.isBlank()) continue
            val chapters = getChapters(book.id)
            val readWithContent = chapters
                .filter {
                    it.isRead &&
                        it.content.isNotBlank() &&
                        it.url.isNotBlank() &&
                        !it.url.startsWith("local://", ignoreCase = true)
                }
                .sortedBy { it.chapterNumber }

            if (readWithContent.size > keepLastCount) {
                val toPrune = readWithContent.take(readWithContent.size - keepLastCount)
                val ids = toPrune.map { it.id }
                val prunedCount = bookDao.clearChapterContents(ids)
                totalPruned += prunedCount
            }
        }
        totalPruned
    }

    // --- Chapter Revision History & Undo/Redo ---
    suspend fun saveChapterHistorySnapshot(chapterId: String, bookId: String, currentContent: String, description: String) {
        bookDao.insertChapterHistory(
            ChapterHistoryEntity(
                chapterId = chapterId,
                bookId = bookId,
                content = currentContent,
                description = description,
                timestamp = System.currentTimeMillis(),
                isRedo = false
            )
        )
    }

    suspend fun undoChapterContent(chapterId: String): Boolean {
        val undos = bookDao.getUndoHistoriesForChapter(chapterId)
        if (undos.isEmpty()) return false
        val targetSnapshot = undos.first()
        val chapter = bookDao.getChapterById(chapterId) ?: return false

        // Save current state as Redo candidate
        bookDao.insertChapterHistory(
            ChapterHistoryEntity(
                chapterId = chapterId,
                bookId = chapter.bookId,
                content = chapter.content,
                description = "State before Undo",
                timestamp = System.currentTimeMillis(),
                isRedo = true
            )
        )

        // Apply undone content
        bookDao.updateChapterContent(chapterId, targetSnapshot.content)
        bookDao.deleteChapterHistory(targetSnapshot.id)
        return true
    }

    suspend fun redoChapterContent(chapterId: String): Boolean {
        val redos = bookDao.getRedoHistoriesForChapter(chapterId)
        if (redos.isEmpty()) return false
        val targetSnapshot = redos.first()
        val chapter = bookDao.getChapterById(chapterId) ?: return false

        // Save current state as Undo candidate
        bookDao.insertChapterHistory(
            ChapterHistoryEntity(
                chapterId = chapterId,
                bookId = chapter.bookId,
                content = chapter.content,
                description = "State before Redo",
                timestamp = System.currentTimeMillis(),
                isRedo = false
            )
        )

        // Apply redone content
        bookDao.updateChapterContent(chapterId, targetSnapshot.content)
        bookDao.deleteChapterHistory(targetSnapshot.id)
        return true
    }

    suspend fun canUndoChapter(chapterId: String): Boolean =
        bookDao.getUndoHistoriesForChapter(chapterId).isNotEmpty()

    suspend fun canRedoChapter(chapterId: String): Boolean =
        bookDao.getRedoHistoriesForChapter(chapterId).isNotEmpty()

    suspend fun getChapterHistories(chapterId: String): List<ChapterHistoryEntity> =
        bookDao.getAllHistoryForChapter(chapterId)

    suspend fun getRecentHistoriesForBook(bookId: String): List<ChapterHistoryEntity> =
        bookDao.getAllHistoryForBook(bookId)

    suspend fun restoreChapterToSnapshot(chapterId: String, historyId: String): Boolean {
        val allHist = bookDao.getAllHistoryForChapter(chapterId)
        val snap = allHist.find { it.id == historyId } ?: return false
        val chapter = bookDao.getChapterById(chapterId) ?: return false

        // Save current before restoring
        bookDao.insertChapterHistory(
            ChapterHistoryEntity(
                chapterId = chapterId,
                bookId = chapter.bookId,
                content = chapter.content,
                description = "State before restoring revision",
                timestamp = System.currentTimeMillis(),
                isRedo = false
            )
        )

        bookDao.updateChapterContent(chapterId, snap.content)
        return true
    }

    // --- Book-level Deleted Chapters Restoration ---
    fun getDeletedChaptersForBookFlow(bookId: String): Flow<List<ChapterEntity>> =
        bookDao.getDeletedChaptersForBookFlow(bookId)

    suspend fun getDeletedChaptersForBook(bookId: String): List<ChapterEntity> =
        bookDao.getDeletedChaptersForBook(bookId)
}
