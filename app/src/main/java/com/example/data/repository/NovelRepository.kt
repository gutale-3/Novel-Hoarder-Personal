package com.example.data.repository

import com.example.data.local.*
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

class NovelRepository(private val bookDao: BookDao) {
    suspend fun restoreAtomically(block: suspend () -> Int) = bookDao.restoreAtomically(block)
    suspend fun chaptersByIds(ids: List<String>) = bookDao.chaptersByIds(ids)
    suspend fun backupPage(bookId: String, after: String?) = bookDao.backupPage(bookId, after)
    suspend fun allChapterIds() = bookDao.allChapterIds()
    suspend fun latestDownload(bookId: String) = bookDao.latestDownload(bookId)
    suspend fun downloadIndex(bookId: String) = bookDao.downloadIndex(bookId)

    /**
     * Coroutine context element used by CloudSync.merge() and BackupRestoreManager so pulled or
     * restored writes do not re-stamp local user-edit timestamps.
     */
    object SuppressSyncTracking : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<SuppressSyncTracking>
    }

    /**
     * Centralized sync change observer attached by CloudSync so ANY screen, ViewModel, worker, or
     * test mutating the repository automatically records accurate per-field / batch sync metadata.
     */
    interface SyncChangeTracker {
        fun onBooksFieldsChanged(bookIds: Collection<String>, changedFields: Set<String>)
        fun onBookSoftDeleted(bookId: String)
        fun onBookRestored(bookId: String, onlyIfRemoved: Boolean = false)
        fun onChaptersReadChanged(chapterIds: Collection<String>, isRead: Boolean)
        fun onChaptersArchivedChanged(chapterIds: Collection<String>, isArchived: Boolean)
        fun onChaptersDeleted(chapterIds: Collection<String>)
        fun onChaptersRestored(chapterIds: Collection<String>, onlyIfDeleted: Boolean = false)
        fun onChapterTitleChanged(chapterId: String)
        fun onChaptersTextUpdated(chapterIds: Collection<String>)
        fun onChapterContentEdited(chapterId: String, editedAt: Long) {}
        fun onChaptersSpaceSaved(chapterIds: Collection<String>)
        fun onGlossariesUpserted(glossaries: Collection<GlossaryEntity>)
        fun onGlossariesDeleted(glossaries: Collection<GlossaryEntity>)
        fun onBookmarkDeleted(bookmarkId: String)
        fun onBookmarkUpserted(bookmarkId: String)
        fun onReplacementRuleDeleted(bookId: String?, pattern: String, replacement: String, isRegex: Boolean)
        fun onReplacementRuleUpserted(bookId: String?, pattern: String, replacement: String, isRegex: Boolean)
        fun maxChapterUnreadAt(chapterIds: Collection<String>): Long = 0L
    }

    @Volatile
    var syncTracker: SyncChangeTracker? = null

    private suspend inline fun activeTracker(): SyncChangeTracker? =
        if (coroutineContext[SuppressSyncTracking.Key] != null) null else syncTracker

    private fun ChapterEntity.withExactLength(): ChapterEntity {
        val exact = content.codePointCount(0, content.length)
        return if (contentLength == exact) this else copy(contentLength = exact)
    }

    private fun diffBookFields(old: BookEntity, new: BookEntity): Set<String> {
        val changed = LinkedHashSet<String>()
        if (old.title != new.title) changed.add("title")
        if (old.author != new.author) changed.add("author")
        if (old.synopsis != new.synopsis) changed.add("synopsis")
        if (old.coverUrl != new.coverUrl) changed.add("coverUrl")
        if (old.category != new.category) changed.add("category")
        return changed
    }

    val allBooks: Flow<List<BookEntity>> = bookDao.getAllBooksFlow()
    val deletedBooks: Flow<List<BookEntity>> = bookDao.getDeletedBooksFlow()
    val deletedChapters: Flow<List<ChapterEntity>> = bookDao.getDeletedChaptersFlow()

    suspend fun getAllBooks(): List<BookEntity> = bookDao.getAllBooks()

    suspend fun getBook(id: String): BookEntity? = bookDao.getBookById(id)

    fun getBookFlow(id: String): Flow<BookEntity?> = bookDao.getBookByIdFlow(id)

    suspend fun insertBook(book: BookEntity) {
        val tracker = activeTracker()
        val old = if (tracker != null) bookDao.getBookById(book.id) else null
        bookDao.insertBook(book)
        if (tracker != null) {
            if (old == null) {
                tracker.onBookRestored(book.id, onlyIfRemoved = true)
            } else {
                val changed = diffBookFields(old, book)
                if (changed.isNotEmpty()) tracker.onBooksFieldsChanged(listOf(book.id), changed)
                if (old.isDeleted && !book.isDeleted) tracker.onBookRestored(book.id, onlyIfRemoved = false)
            }
        }
    }

    suspend fun insertBookAndChapters(book: BookEntity, chapters: List<ChapterEntity>) {
        val tracker = activeTracker()
        val old = if (tracker != null) bookDao.getBookById(book.id) else null
        bookDao.insertBookAndChapters(book, chapters.map { it.withExactLength() })
        if (tracker != null) {
            if (old == null) {
                tracker.onBookRestored(book.id, onlyIfRemoved = true)
            } else {
                val changed = diffBookFields(old, book)
                if (changed.isNotEmpty()) tracker.onBooksFieldsChanged(listOf(book.id), changed)
                if (old.isDeleted && !book.isDeleted) tracker.onBookRestored(book.id, onlyIfRemoved = false)
            }
            val liveChapterIds = chapters.filter { !it.isDeleted }.map { it.id }
            if (liveChapterIds.isNotEmpty()) tracker.onChaptersRestored(liveChapterIds, onlyIfDeleted = true)
            val withTextIds = chapters.filter { !it.isDeleted && it.content.isNotBlank() }.map { it.id }
            if (withTextIds.isNotEmpty()) tracker.onChaptersTextUpdated(withTextIds)
        }
    }

    suspend fun updateBook(book: BookEntity) {
        val tracker = activeTracker()
        val old = if (tracker != null) bookDao.getBookById(book.id) else null
        bookDao.updateBook(book)
        if (tracker != null && old != null) {
            val changed = diffBookFields(old, book)
            if (changed.isNotEmpty()) tracker.onBooksFieldsChanged(listOf(book.id), changed)
            if (old.isDeleted && !book.isDeleted) tracker.onBookRestored(book.id, onlyIfRemoved = false)
            if (!old.isDeleted && book.isDeleted) tracker.onBookSoftDeleted(book.id)
        }
    }

    // Soft delete book (move to trash)
    suspend fun softDeleteBook(id: String) {
        bookDao.softDeleteBookFully(id)
        activeTracker()?.onBookSoftDeleted(id)
    }

    // Restore book from trash
    suspend fun restoreBook(id: String) {
        bookDao.restoreBookFully(id)
        activeTracker()?.onBookRestored(id, onlyIfRemoved = false)
    }

    // Permanently delete book
    suspend fun deleteBook(id: String) {
        bookDao.deleteBookFully(id)
        activeTracker()?.onBookSoftDeleted(id)
    }

    suspend fun getBookCount(): Int = bookDao.getBookCount()

    // --- Chapters ---
    fun getChaptersFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getChaptersForBookFlow(bookId)

    suspend fun getChapters(bookId: String): List<ChapterEntity> = bookDao.getChaptersForBook(bookId)

    suspend fun getChapterSyncRows(bookId: String): List<ChapterEntity> = bookDao.getChapterSyncRows(bookId)
    suspend fun setChapterText(id: String, content: String, hash: String, downloadedAt: Long) {
        bookDao.setChapterText(id, content, hash, downloadedAt)
        if (content.isNotBlank()) activeTracker()?.onChaptersTextUpdated(listOf(id))
    }

    /** Hidden and trashed chapters too. */
    suspend fun getAllChaptersIncludingHidden(bookId: String): List<ChapterEntity> =
        bookDao.getAllChaptersForBookIncludingHidden(bookId)

    suspend fun getDeletedBooks(): List<BookEntity> = bookDao.getDeletedBooks()

    suspend fun getDeletedChapters(): List<ChapterEntity> = bookDao.getDeletedChapters()

    /** Inserts [chapter] at its chapterNumber, moving that slot and everything after it down one. */
    suspend fun insertChapterAt(chapter: ChapterEntity) {
        bookDao.shiftChaptersFrom(chapter.bookId, chapter.chapterNumber)
        bookDao.insertChapter(chapter.withExactLength())
        val tracker = activeTracker()
        if (tracker != null) {
            tracker.onBooksFieldsChanged(listOf(chapter.bookId), setOf("chapterOrder"))
            if (!chapter.isDeleted) {
                tracker.onChaptersRestored(listOf(chapter.id), onlyIfDeleted = true)
                if (chapter.content.isNotBlank()) tracker.onChaptersTextUpdated(listOf(chapter.id))
            }
        }
    }

    fun getArchivedChaptersFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getArchivedChaptersForBookFlow(bookId)

    suspend fun getArchivedChapters(bookId: String): List<ChapterEntity> = bookDao.getArchivedChaptersForBook(bookId)

    suspend fun getChapter(id: String): ChapterEntity? = bookDao.getChapterById(id)

    fun getChapterFlow(id: String): Flow<ChapterEntity?> = bookDao.getChapterByIdFlow(id)

    /** Light chapter lists for display (no text); see BookDao.getChapterOutlineFlow. */
    fun getChapterOutlineFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getChapterOutlineFlow(bookId)
    fun getArchivedChapterOutlineFlow(bookId: String): Flow<List<ChapterEntity>> = bookDao.getArchivedChapterOutlineFlow(bookId)

    suspend fun insertChapter(chapter: ChapterEntity) {
        bookDao.insertChapter(chapter.withExactLength())
        val tracker = activeTracker()
        if (tracker != null && !chapter.isDeleted) {
            tracker.onChaptersRestored(listOf(chapter.id), onlyIfDeleted = true)
            if (chapter.content.isNotBlank()) tracker.onChaptersTextUpdated(listOf(chapter.id))
        }
    }

    suspend fun updateChapterTitle(id: String, title: String) {
        bookDao.updateChapterTitle(id, title)
        activeTracker()?.onChapterTitleChanged(id)
    }

    suspend fun updateChapterNumber(id: String, number: Int) {
        bookDao.updateChapterNumber(id, number)
        val tracker = activeTracker()
        if (tracker != null) {
            bookDao.getBookIdForChapter(id)?.let { bookId ->
                tracker.onBooksFieldsChanged(listOf(bookId), setOf("chapterOrder"))
            }
        }
    }

    suspend fun updateChapterNumbers(bookId: String, updates: List<Pair<String, Int>>) {
        if (updates.isEmpty()) return
        for ((id, number) in updates) {
            bookDao.updateChapterNumber(id, number)
        }
        activeTracker()?.onBooksFieldsChanged(listOf(bookId), setOf("chapterOrder"))
    }

    suspend fun insertChapters(chapters: List<ChapterEntity>) {
        bookDao.insertChapters(chapters.map { it.withExactLength() })
        val tracker = activeTracker() ?: return
        val liveIds = chapters.filter { !it.isDeleted }.map { it.id }
        if (liveIds.isNotEmpty()) tracker.onChaptersRestored(liveIds, onlyIfDeleted = true)
        val withTextIds = chapters.filter { !it.isDeleted && it.content.isNotBlank() }.map { it.id }
        if (withTextIds.isNotEmpty()) tracker.onChaptersTextUpdated(withTextIds)
    }

    suspend fun fixMismatchedContentLengths(): Int = bookDao.fixMismatchedContentLengths()

    // Move Chapter Up / Down (Reordering)
    suspend fun moveChapterUp(bookId: String, chapterId: String) {
        val chapters = bookDao.getChaptersForBook(bookId)
        val idx = chapters.indexOfFirst { it.id == chapterId }
        if (idx > 0) {
            val curr = chapters[idx]
            val prev = chapters[idx - 1]
            bookDao.updateChapterNumber(curr.id, prev.chapterNumber)
            bookDao.updateChapterNumber(prev.id, curr.chapterNumber)
            activeTracker()?.onBooksFieldsChanged(listOf(bookId), setOf("chapterOrder"))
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
            activeTracker()?.onBooksFieldsChanged(listOf(bookId), setOf("chapterOrder"))
        }
    }

    suspend fun moveChaptersUp(bookId: String, chapterIds: List<String>) {
        val chapters = bookDao.getChaptersForBook(bookId).toMutableList()
        val sortedIds = chapters.map { it.id }.filter { chapterIds.contains(it) }
        var moved = false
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
                moved = true
            }
        }
        if (moved) activeTracker()?.onBooksFieldsChanged(listOf(bookId), setOf("chapterOrder"))
    }

    suspend fun moveChaptersDown(bookId: String, chapterIds: List<String>) {
        val chapters = bookDao.getChaptersForBook(bookId).toMutableList()
        val sortedIds = chapters.map { it.id }.filter { chapterIds.contains(it) }.reversed()
        var moved = false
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
                moved = true
            }
        }
        if (moved) activeTracker()?.onBooksFieldsChanged(listOf(bookId), setOf("chapterOrder"))
    }

    /** "I've read everything up to here": marks every earlier chapter read. Returns how many changed. */
    suspend fun markChaptersReadBefore(bookId: String, number: Int): Int {
        val tracker = activeTracker()
        val idsToMark = if (tracker != null) {
            bookDao.getChapterSyncRows(bookId).filter { it.chapterNumber < number && !it.isRead }.map { it.id }
        } else emptyList()
        val now = if (tracker != null && idsToMark.isNotEmpty()) {
            maxOf(System.currentTimeMillis(), tracker.maxChapterUnreadAt(idsToMark) + 1L)
        } else System.currentTimeMillis()
        val changed = bookDao.markChaptersReadBefore(bookId, number, now)
        if (tracker != null && idsToMark.isNotEmpty()) {
            tracker.onChaptersReadChanged(idsToMark, true)
        }
        return changed
    }

    suspend fun updateChapterReadStatus(chapterId: String, isRead: Boolean, readAt: Long? = if (isRead) System.currentTimeMillis() else null) {
        val tracker = activeTracker()
        val effectiveReadAt = if (isRead) {
            val base = readAt ?: System.currentTimeMillis()
            if (tracker != null) maxOf(base, tracker.maxChapterUnreadAt(listOf(chapterId)) + 1L) else base
        } else null
        bookDao.updateChapterReadStatus(chapterId, isRead, effectiveReadAt)
        tracker?.onChaptersReadChanged(listOf(chapterId), isRead)
    }

    suspend fun updateChaptersReadStatus(chapterIds: List<String>, isRead: Boolean, readAt: Long? = if (isRead) System.currentTimeMillis() else null) {
        if (chapterIds.isEmpty()) return
        val tracker = activeTracker()
        val effectiveReadAt = if (isRead) {
            val base = readAt ?: System.currentTimeMillis()
            if (tracker != null) maxOf(base, tracker.maxChapterUnreadAt(chapterIds) + 1L) else base
        } else null
        for (chunk in chapterIds.chunked(500)) {
            bookDao.updateChaptersReadStatus(chunk, isRead, effectiveReadAt)
        }
        tracker?.onChaptersReadChanged(chapterIds, isRead)
    }

    suspend fun updateChapterArchiveStatus(chapterId: String, isArchived: Boolean) {
        bookDao.updateChapterArchiveStatus(chapterId, isArchived)
        activeTracker()?.onChaptersArchivedChanged(listOf(chapterId), isArchived)
    }

    suspend fun updateChaptersArchiveStatus(chapterIds: List<String>, isArchived: Boolean) {
        if (chapterIds.isEmpty()) return
        for (chunk in chapterIds.chunked(500)) {
            bookDao.updateChaptersArchiveStatus(chunk, isArchived)
        }
        activeTracker()?.onChaptersArchivedChanged(chapterIds, isArchived)
    }

    // Soft delete / restore chapters
    suspend fun softDeleteChapter(id: String) {
        bookDao.softDeleteChapterById(id)
        activeTracker()?.onChaptersDeleted(listOf(id))
    }

    suspend fun softDeleteChapters(ids: List<String>) {
        if (ids.isEmpty()) return
        for (chunk in ids.chunked(500)) bookDao.softDeleteChaptersByIds(chunk)
        activeTracker()?.onChaptersDeleted(ids)
    }

    suspend fun restoreChapter(id: String) {
        bookDao.restoreChapterById(id)
        activeTracker()?.onChaptersRestored(listOf(id), onlyIfDeleted = false)
    }

    suspend fun restoreChapters(ids: List<String>) {
        if (ids.isEmpty()) return
        for (chunk in ids.chunked(500)) bookDao.restoreChaptersByIds(chunk)
        activeTracker()?.onChaptersRestored(ids, onlyIfDeleted = false)
    }

    // Permanently delete chapters
    suspend fun deleteChapter(id: String) {
        bookDao.deleteChapterById(id)
        activeTracker()?.onChaptersDeleted(listOf(id))
    }

    suspend fun deleteChapters(ids: List<String>) {
        if (ids.isEmpty()) return
        for (chunk in ids.chunked(500)) bookDao.deleteChaptersByIds(chunk)
        activeTracker()?.onChaptersDeleted(ids)
    }

    // Trash management
    /** Also removes trashed novels' bookmarks, recaps, glossaries and polished copies. */
    suspend fun emptyTrash() {
        val tracker = activeTracker()
        val deletedChIds = if (tracker != null) bookDao.getDeletedChapters().map { it.id } else emptyList()
        for (book in bookDao.getDeletedBooks()) {
            bookDao.deleteBookFully(book.id)
            tracker?.onBookSoftDeleted(book.id)
        }
        bookDao.permanentlyDeleteAllDeletedChapters()
        if (tracker != null && deletedChIds.isNotEmpty()) tracker.onChaptersDeleted(deletedChIds)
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

    suspend fun insertGlossary(glossary: GlossaryEntity) {
        bookDao.insertGlossary(glossary)
        activeTracker()?.onGlossariesUpserted(listOf(glossary))
    }

    suspend fun deleteGlossary(glossary: GlossaryEntity) {
        bookDao.deleteGlossary(glossary)
        activeTracker()?.onGlossariesDeleted(listOf(glossary))
    }

    suspend fun clearGlossary(bookId: String) {
        val tracker = activeTracker()
        val existing = if (tracker != null) bookDao.getGlossaryForBook(bookId) else emptyList()
        bookDao.clearGlossaryForBook(bookId)
        if (tracker != null && existing.isNotEmpty()) tracker.onGlossariesDeleted(existing)
    }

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
    suspend fun updateChapterContent(id: String, content: String) {
        val prevAt = bookDao.getChapterDownloadedAt(id) ?: 0L
        val newHash = com.example.util.ContentHash.of(content)
        val newAt = maxOf(System.currentTimeMillis(), prevAt + 1L)
        bookDao.updateChapterContent(id, content, newHash, newAt)
        if (content.isNotBlank()) {
            activeTracker()?.let {
                it.onChaptersTextUpdated(listOf(id))
                it.onChapterContentEdited(id, newAt)
            }
        }
    }

    // --- Bookmarks ---
    fun getBookmarksFlow(bookId: String): Flow<List<BookmarkEntity>> = bookDao.getBookmarksForBookFlow(bookId)

    suspend fun insertBookmark(bookmark: BookmarkEntity) {
        bookDao.insertBookmark(bookmark)
        activeTracker()?.onBookmarkUpserted(bookmark.id)
    }

    suspend fun deleteBookmark(id: String) {
        bookDao.deleteBookmarkById(id)
        activeTracker()?.onBookmarkDeleted(id)
    }

    // --- Unread Counts ---
    suspend fun getUnreadChapterCount(bookId: String): Int = bookDao.getUnreadChapterCount(bookId)

    fun getUnreadChapterCountFlow(bookId: String): Flow<Int> = bookDao.getUnreadChapterCountFlow(bookId)

    // --- Bulk Backup Helpers ---
    suspend fun getAllBookmarks(): List<BookmarkEntity> = bookDao.getAllBookmarks()
    suspend fun getAllGlossaries(): List<GlossaryEntity> = bookDao.getAllGlossaries()
    suspend fun insertBooks(books: List<BookEntity>) = bookDao.insertBooks(books)
    suspend fun insertGlossaries(glossaries: List<GlossaryEntity>) {
        bookDao.insertGlossaries(glossaries)
        if (glossaries.isNotEmpty()) activeTracker()?.onGlossariesUpserted(glossaries)
    }
    suspend fun insertBookmarks(bookmarks: List<BookmarkEntity>) {
        bookDao.insertBookmarks(bookmarks)
        val tracker = activeTracker()
        if (tracker != null) for (b in bookmarks) tracker.onBookmarkUpserted(b.id)
    }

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

    suspend fun insertReplacementRule(rule: TextReplacementRuleEntity): Long {
        val id = bookDao.insertReplacementRule(rule)
        activeTracker()?.onReplacementRuleUpserted(rule.bookId, rule.pattern, rule.replacement, rule.isRegex)
        return id
    }

    suspend fun updateReplacementRule(rule: TextReplacementRuleEntity) {
        val tracker = activeTracker()
        val old = if (tracker != null) bookDao.getReplacementRuleById(rule.id) else null
        bookDao.updateReplacementRule(rule)
        if (tracker != null) {
            if (old != null && (old.bookId != rule.bookId || old.pattern != rule.pattern || old.replacement != rule.replacement || old.isRegex != rule.isRegex)) {
                tracker.onReplacementRuleDeleted(old.bookId, old.pattern, old.replacement, old.isRegex)
            }
            tracker.onReplacementRuleUpserted(rule.bookId, rule.pattern, rule.replacement, rule.isRegex)
        }
    }

    suspend fun deleteReplacementRule(rule: TextReplacementRuleEntity) {
        bookDao.deleteReplacementRule(rule)
        activeTracker()?.onReplacementRuleDeleted(rule.bookId, rule.pattern, rule.replacement, rule.isRegex)
    }

    suspend fun deleteReplacementRuleById(id: Long) {
        val tracker = activeTracker()
        val old = if (tracker != null) bookDao.getReplacementRuleById(id) else null
        bookDao.deleteReplacementRuleById(id)
        if (tracker != null && old != null) {
            tracker.onReplacementRuleDeleted(old.bookId, old.pattern, old.replacement, old.isRegex)
        }
    }

    suspend fun insertReplacementRules(rules: List<TextReplacementRuleEntity>) {
        bookDao.insertReplacementRules(rules)
        val tracker = activeTracker()
        if (tracker != null) {
            for (r in rules) tracker.onReplacementRuleUpserted(r.bookId, r.pattern, r.replacement, r.isRegex)
        }
    }

    // --- Batch Stats (Eliminating N+1 Queries & Chapter Text Scans) ---
    val allBookStatsFlow: Flow<List<BookStats>> = bookDao.getAllBookStatsFlow()
    suspend fun getAllBookStats(): List<BookStats> = bookDao.getAllBookStats()

    // --- Category Management ---
    suspend fun updateBookCategory(bookId: String, category: String) {
        bookDao.updateBookCategory(bookId, category)
        activeTracker()?.onBooksFieldsChanged(listOf(bookId), setOf("category"))
    }

    suspend fun updateBooksCategory(bookIds: List<String>, category: String) {
        if (bookIds.isEmpty()) return
        for (chunk in bookIds.chunked(500)) {
            bookDao.updateBooksCategory(chunk, category)
        }
        activeTracker()?.onBooksFieldsChanged(bookIds, setOf("category"))
    }

    // --- In-Novel & Global Chapter Search ---
    suspend fun searchChaptersInBook(bookId: String, query: String): List<ChapterEntity> = bookDao.searchChaptersInBook(bookId, query)
    suspend fun searchAllChapters(query: String, limit: Int = 100): List<ChapterEntity> = bookDao.searchAllChapters(query, limit)

    // --- Storage Space Reclamation ---
    suspend fun clearReadChaptersContent(bookId: String): Int {
        val tracker = activeTracker()
        val book = if (tracker != null) bookDao.getBookById(bookId) else null
        val clearedIds = if (tracker != null && book != null && book.url.isNotBlank() && !book.url.startsWith("local://", ignoreCase = true)) {
            bookDao.getChapterSyncRows(bookId).filter {
                it.isRead && it.contentLength > 0 && it.url.isNotBlank() && !it.url.startsWith("local://", ignoreCase = true)
            }.map { it.id }
        } else emptyList()
        val count = bookDao.clearReadChaptersContent(bookId)
        if (tracker != null && clearedIds.isNotEmpty()) tracker.onChaptersSpaceSaved(clearedIds)
        return count
    }

    suspend fun clearAllReadChaptersContent(): Int {
        val tracker = activeTracker()
        val clearedIds = if (tracker != null) {
            getAllBooks()
                .filter { it.url.isNotBlank() && !it.url.startsWith("local://", ignoreCase = true) }
                .flatMap { b ->
                    bookDao.getChapterSyncRows(b.id).filter {
                        it.isRead && it.contentLength > 0 && it.url.isNotBlank() && !it.url.startsWith("local://", ignoreCase = true)
                    }.map { it.id }
                }
        } else emptyList()
        val count = bookDao.clearAllReadChaptersContent()
        if (tracker != null && clearedIds.isNotEmpty()) tracker.onChaptersSpaceSaved(clearedIds)
        return count
    }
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
            } catch (e: Exception) { android.util.Log.w("NovelRepository", "Invalid text replacement rule pattern: ${rule.pattern}", e) }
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
        val tracker = activeTracker()
        val books = getAllBooks()
        var totalPruned = 0
        for (book in books) {
            if (book.url.startsWith("local://", ignoreCase = true) || book.url.isBlank()) continue
            val chapters = bookDao.getChapterSyncRows(book.id)
            val readWithContent = chapters
                .filter {
                    it.isRead &&
                        it.contentLength > 0 &&
                        it.url.isNotBlank() &&
                        !it.url.startsWith("local://", ignoreCase = true)
                }
                .sortedBy { it.chapterNumber }

            if (readWithContent.size > keepLastCount) {
                val toPrune = readWithContent.take(readWithContent.size - keepLastCount)
                val ids = toPrune.map { it.id }
                for (chunk in ids.chunked(500)) {
                    totalPruned += bookDao.clearChapterContents(chunk)
                }
                tracker?.onChaptersSpaceSaved(ids)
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

        updateChapterContent(chapterId, targetSnapshot.content)
        bookDao.deleteChapterHistory(targetSnapshot.id)
        return true
    }

    suspend fun redoChapterContent(chapterId: String): Boolean {
        val redos = bookDao.getRedoHistoriesForChapter(chapterId)
        if (redos.isEmpty()) return false
        val targetSnapshot = redos.first()
        val chapter = bookDao.getChapterById(chapterId) ?: return false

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

        updateChapterContent(chapterId, targetSnapshot.content)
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

        updateChapterContent(chapterId, snap.content)
        return true
    }

    // --- Book-level Deleted Chapters Restoration ---
    fun getDeletedChaptersForBookFlow(bookId: String): Flow<List<ChapterEntity>> =
        bookDao.getDeletedChaptersForBookFlow(bookId)

    suspend fun getDeletedChaptersForBook(bookId: String): List<ChapterEntity> =
        bookDao.getDeletedChaptersForBook(bookId)
}
