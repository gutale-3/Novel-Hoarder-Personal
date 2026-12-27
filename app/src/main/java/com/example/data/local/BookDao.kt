package com.example.data.local

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {
    @Transaction
    suspend fun restoreAtomically(block: suspend () -> Int): Int = block()

    @Query("SELECT * FROM chapters WHERE id IN (:ids)")
    suspend fun chaptersByIds(ids: List<String>): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND (:after IS NULL OR id > :after) ORDER BY id LIMIT 300")
    suspend fun backupPage(bookId: String, after: String?): List<ChapterEntity>

    @Query("SELECT COALESCE(MAX(chapterNumber),0) FROM chapters WHERE bookId = :bookId AND isDeleted = 0 AND isArchived = 0 AND contentLength > 0")
    suspend fun latestDownload(bookId: String): Int

    /** Every chapter with everything but its text in one line, to see what a restore changed. */
    @Query("SELECT id, title || '|' || url || '|' || chapterId || '|' || chapterNumber || '|' || hash || '|' || contentLength || '|' || isRead || '|' || COALESCE(readAt, 0) || '|' || isArchived || '|' || isDeleted || '|' || downloadedAt AS stamp FROM chapters")
    suspend fun chapterStamps(): List<ChapterStamp>

    @Query("SELECT id, isRead, readAt, isArchived, isDeleted FROM chapters WHERE id IN (:ids)")
    suspend fun chapterFlags(ids: List<String>): List<ChapterFlags>

    @Query("DELETE FROM reading_sessions WHERE id IN (:ids)")
    suspend fun deleteReadingSessions(ids: List<Long>)

    @Query("SELECT id, url, chapterId, chapterNumber, isDeleted FROM chapters WHERE bookId = :bookId")
    suspend fun downloadIndex(bookId: String): List<DownloadRow>

    // --- Books ---
    @Query("SELECT * FROM books WHERE isDeleted = 0 ORDER BY updatedAt DESC")
    fun getAllBooksFlow(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE isDeleted = 0 ORDER BY updatedAt DESC")
    suspend fun getAllBooks(): List<BookEntity>

    @Query("SELECT * FROM books WHERE isDeleted = 1 ORDER BY updatedAt DESC")
    fun getDeletedBooksFlow(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE isDeleted = 1 ORDER BY updatedAt DESC")
    suspend fun getDeletedBooks(): List<BookEntity>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun getBookById(id: String): BookEntity?

    @Query("SELECT * FROM books WHERE id = :id")
    fun getBookByIdFlow(id: String): Flow<BookEntity?>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBookInternal(book: BookEntity): Long

    @Update
    suspend fun updateBook(book: BookEntity)

    @Transaction
    suspend fun insertBook(book: BookEntity) {
        val rowId = insertBookInternal(book)
        if (rowId == -1L) {
            updateBook(book)
        }
    }

    @Transaction
    suspend fun insertBookAndChapters(book: BookEntity, chapters: List<ChapterEntity>) {
        insertBook(book)
        insertChapters(chapters)
    }

    // Soft delete / restore books
    @Query("UPDATE books SET isDeleted = 1 WHERE id = :id")
    suspend fun softDeleteBookById(id: String)

    @Query("UPDATE chapters SET isDeleted = 1 WHERE bookId = :bookId")
    suspend fun softDeleteChaptersByBookId(bookId: String)

    /**
     * Trashing a novel leaves its chapters' own Trash flags alone, so restoring it doesn't also
     * bring back chapters that were deleted on their own earlier.
     */
    @Transaction
    suspend fun softDeleteBookFully(bookId: String) {
        softDeleteBookById(bookId)
    }

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId")
    suspend fun countAllChapters(bookId: String): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND isDeleted = 0")
    suspend fun countLiveChapters(bookId: String): Int

    @Query("UPDATE books SET isDeleted = 0 WHERE id = :id")
    suspend fun restoreBookById(id: String)

    @Query("UPDATE chapters SET isDeleted = 0 WHERE bookId = :bookId")
    suspend fun restoreChaptersByBookId(bookId: String)

    @Transaction
    suspend fun restoreBookFully(bookId: String) {
        restoreBookById(bookId)
        // Novels trashed by older versions had every chapter flagged too; only then undo that.
        if (countAllChapters(bookId) > 0 && countLiveChapters(bookId) == 0) restoreChaptersByBookId(bookId)
    }

    @Query("DELETE FROM books WHERE id = :id")
    suspend fun deleteBookById(id: String)

    @Query("DELETE FROM chapters WHERE bookId = :bookId")
    suspend fun deleteChaptersByBookId(bookId: String)

    @Query("DELETE FROM glossaries WHERE bookId = :bookId")
    suspend fun deleteGlossariesByBookId(bookId: String)

    @Query("DELETE FROM bookmarks WHERE bookId = :bookId")
    suspend fun deleteBookmarksByBookId(bookId: String)

    @Query("DELETE FROM polished_chapters WHERE bookId = :bookId")
    suspend fun deletePolishedChaptersByBookId(bookId: String)

    @Query("DELETE FROM chapter_recaps WHERE bookId = :bookId")
    suspend fun deleteRecapsByBookId(bookId: String)

    @Query("DELETE FROM replacement_rules WHERE bookId = :bookId")
    suspend fun deleteReplacementRulesByBookId(bookId: String)

    @Query("DELETE FROM chapter_history WHERE bookId = :bookId")
    suspend fun deleteChapterHistoryByBookId(bookId: String)

    @Transaction
    suspend fun deleteBookFully(bookId: String) {
        deleteBookById(bookId)
        deleteChaptersByBookId(bookId)
        deleteGlossariesByBookId(bookId)
        deleteBookmarksByBookId(bookId)
        deletePolishedChaptersByBookId(bookId)
        deleteRecapsByBookId(bookId)
        deleteReadingSessionsForBook(bookId)
        deleteReplacementRulesByBookId(bookId)
        deleteChapterHistoryByBookId(bookId)
    }

    @Query("DELETE FROM books WHERE isDeleted = 1")
    suspend fun permanentlyDeleteAllDeletedBooks()

    @Query("DELETE FROM chapters WHERE isDeleted = 1")
    suspend fun permanentlyDeleteAllDeletedChapters()

    @Query("SELECT COUNT(*) FROM books WHERE isDeleted = 0")
    suspend fun getBookCount(): Int

    // --- Chapters ---
    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND isArchived = 0 AND isDeleted = 0 ORDER BY chapterNumber ASC")
    fun getChaptersForBookFlow(bookId: String): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND isArchived = 0 AND isDeleted = 0 ORDER BY chapterNumber ASC")
    suspend fun getChaptersForBook(bookId: String): List<ChapterEntity>

    /**
     * The chapter list without the text (which is replaced by "…" when downloaded, "" when not):
     * reading every chapter's full text just to show the list made opening a long novel slow.
     * Never write these rows back to the database.
     */
    @Query("SELECT id, bookId, chapterId, chapterNumber, title, url, CASE WHEN contentLength = 0 THEN '' ELSE '…' END AS content, isRead, hash, downloadedAt, isArchived, readAt, isDeleted, contentLength FROM chapters WHERE bookId = :bookId AND isArchived = 0 AND isDeleted = 0 ORDER BY chapterNumber ASC")
    fun getChapterOutlineFlow(bookId: String): Flow<List<ChapterEntity>>

    @Query("SELECT id, bookId, chapterId, chapterNumber, title, url, CASE WHEN contentLength = 0 THEN '' ELSE '…' END AS content, isRead, hash, downloadedAt, isArchived, readAt, isDeleted, contentLength FROM chapters WHERE bookId = :bookId AND isArchived = 1 AND isDeleted = 0 ORDER BY chapterNumber ASC")
    fun getArchivedChapterOutlineFlow(bookId: String): Flow<List<ChapterEntity>>

    /**
     * For sync: every chapter except trashed ones, without its text; `hash` carries
     * "<hash>/<contentLength>" so a change of text is noticed without ever reading the text column.
     */
    @Query("SELECT id, bookId, chapterId, chapterNumber, title, url, '' AS content, isRead, hash || '/' || contentLength AS hash, downloadedAt, isArchived, readAt, isDeleted, contentLength FROM chapters WHERE bookId = :bookId AND isDeleted = 0 ORDER BY chapterNumber ASC")
    suspend fun getChapterSyncRows(bookId: String): List<ChapterEntity>

    @Query("UPDATE chapters SET content = :content, contentLength = length(:content), hash = :hash, downloadedAt = :downloadedAt WHERE id = :id")
    suspend fun setChapterText(id: String, content: String, hash: String, downloadedAt: Long)

    /** Every chapter of a book, hidden and trashed ones included (for backups and sync). */
    @Query("SELECT * FROM chapters WHERE bookId = :bookId ORDER BY chapterNumber ASC")
    suspend fun getAllChaptersForBookIncludingHidden(bookId: String): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE isDeleted = 1 ORDER BY downloadedAt DESC")
    fun getDeletedChaptersFlow(): Flow<List<ChapterEntity>>

    /** Makes room at [position] by moving it and every later chapter (hidden ones too) down one. */
    @Query("UPDATE chapters SET chapterNumber = chapterNumber + 1 WHERE bookId = :bookId AND chapterNumber >= :position")
    suspend fun shiftChaptersFrom(bookId: String, position: Int)

    @Query("SELECT * FROM chapters WHERE isDeleted = 1 ORDER BY downloadedAt DESC")
    suspend fun getDeletedChapters(): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND isArchived = 1 AND isDeleted = 0 ORDER BY chapterNumber ASC")
    fun getArchivedChaptersForBookFlow(bookId: String): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND isArchived = 1 AND isDeleted = 0 ORDER BY chapterNumber ASC")
    suspend fun getArchivedChaptersForBook(bookId: String): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE id = :id")
    suspend fun getChapterById(id: String): ChapterEntity?

    @Query("SELECT * FROM chapters WHERE id = :id")
    fun getChapterByIdFlow(id: String): Flow<ChapterEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapter(chapter: ChapterEntity)

    @Query("SELECT bookId FROM chapters WHERE id = :id")
    suspend fun getBookIdForChapter(id: String): String?

    @Query("UPDATE chapters SET chapterNumber = :chapterNumber WHERE id = :id")
    suspend fun updateChapterNumber(id: String, chapterNumber: Int)

    @Query("UPDATE chapters SET isRead = :isRead, readAt = :readAt WHERE id = :chapterId")
    suspend fun updateChapterReadStatus(chapterId: String, isRead: Boolean, readAt: Long?)

    @Query("UPDATE chapters SET isRead = 1, readAt = COALESCE(readAt, :now) WHERE bookId = :bookId AND chapterNumber < :number AND isRead = 0")
    suspend fun markChaptersReadBefore(bookId: String, number: Int, now: Long): Int

    @Query("UPDATE chapters SET isRead = :isRead, readAt = :readAt WHERE id IN (:chapterIds)")
    suspend fun updateChaptersReadStatus(chapterIds: List<String>, isRead: Boolean, readAt: Long?)

    @Query("UPDATE chapters SET isArchived = :isArchived WHERE id = :chapterId")
    suspend fun updateChapterArchiveStatus(chapterId: String, isArchived: Boolean)

    @Query("UPDATE chapters SET isArchived = :isArchived WHERE id IN (:chapterIds)")
    suspend fun updateChaptersArchiveStatus(chapterIds: List<String>, isArchived: Boolean)

    @Query("UPDATE chapters SET content = '', contentLength = 0 WHERE id IN (:chapterIds)")
    suspend fun clearChapterContents(chapterIds: List<String>): Int

    @Query("UPDATE chapters SET contentLength = length(content) WHERE contentLength != length(content)")
    suspend fun fixMismatchedContentLengths(): Int

    // Soft Delete / Restore Chapters
    @Query("UPDATE chapters SET isDeleted = 1 WHERE id = :id")
    suspend fun softDeleteChapterById(id: String)

    @Query("UPDATE chapters SET isDeleted = 1 WHERE id IN (:ids)")
    suspend fun softDeleteChaptersByIds(ids: List<String>)

    @Query("UPDATE chapters SET isDeleted = 0 WHERE id = :id")
    suspend fun restoreChapterById(id: String)

    @Query("UPDATE chapters SET isDeleted = 0 WHERE id IN (:ids)")
    suspend fun restoreChaptersByIds(ids: List<String>)

    @Query("DELETE FROM chapters WHERE id = :id")
    suspend fun deleteChapterById(id: String)

    @Query("DELETE FROM chapters WHERE id IN (:ids)")
    suspend fun deleteChaptersByIds(ids: List<String>)

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND isDeleted = 0")
    suspend fun getChapterCountForBook(bookId: String): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND contentLength > 0 AND isDeleted = 0")
    suspend fun getDownloadedChapterCount(bookId: String): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND contentLength > 0 AND isDeleted = 0")
    fun getDownloadedChapterCountFlow(bookId: String): Flow<Int>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND contentLength = 0 AND isDeleted = 0 ORDER BY chapterNumber ASC LIMIT :limit")
    suspend fun getPendingChapters(bookId: String, limit: Int): List<ChapterEntity>

    /** Not-yet-downloaded chapters the user still wants (hidden ones are skipped). */
    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND contentLength = 0 AND isDeleted = 0 AND isArchived = 0 ORDER BY chapterNumber ASC LIMIT :limit")
    suspend fun getPendingVisibleChapters(bookId: String, limit: Int): List<ChapterEntity>

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND contentLength = 0 AND isDeleted = 0 AND isArchived = 0")
    fun getPendingVisibleCountFlow(bookId: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND contentLength = 0 AND isDeleted = 0 AND isArchived = 0")
    suspend fun getPendingVisibleCount(bookId: String): Int

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND contentLength = 0 AND isDeleted = 0 AND chapterNumber > :afterNumber ORDER BY chapterNumber ASC LIMIT 1")
    suspend fun getNextPendingChapter(bookId: String, afterNumber: Int): ChapterEntity?

    @Query("SELECT COUNT(*) FROM chapters WHERE isDeleted = 0")
    suspend fun getTotalChapterCount(): Int

    // --- Glossaries ---
    @Query("SELECT * FROM glossaries WHERE bookId = :bookId")
    fun getGlossaryForBookFlow(bookId: String): Flow<List<GlossaryEntity>>

    @Query("SELECT * FROM glossaries WHERE bookId = :bookId")
    suspend fun getGlossaryForBook(bookId: String): List<GlossaryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGlossary(glossary: GlossaryEntity)

    @Delete
    suspend fun deleteGlossary(glossary: GlossaryEntity)

    @Query("DELETE FROM glossaries WHERE bookId = :bookId")
    suspend fun clearGlossaryForBook(bookId: String)

    // --- Polished Chapters ---
    @Query("SELECT * FROM polished_chapters WHERE chapterId = :chapterId")
    suspend fun getPolishedChapter(chapterId: String): PolishedChapterEntity?

    @Query("SELECT * FROM polished_chapters WHERE chapterId = :chapterId")
    fun getPolishedChapterFlow(chapterId: String): Flow<PolishedChapterEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPolishedChapter(polished: PolishedChapterEntity)

    @Query("DELETE FROM polished_chapters WHERE chapterId = :chapterId")
    suspend fun deletePolishedChapter(chapterId: String)

    // --- Chapter Recaps ---
    @Query("SELECT * FROM chapter_recaps WHERE chapterId = :chapterId")
    suspend fun getChapterRecap(chapterId: String): ChapterRecapEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapterRecap(recap: ChapterRecapEntity)

    @Query("DELETE FROM chapter_recaps WHERE chapterId = :chapterId")
    suspend fun deleteChapterRecap(chapterId: String)

    // --- Bulk Updates / Find-and-Replace ---
    @Query("SELECT downloadedAt FROM chapters WHERE id = :id")
    suspend fun getChapterDownloadedAt(id: String): Long?

    @Query("UPDATE chapters SET content = :content, contentLength = length(:content), hash = :hash, downloadedAt = :downloadedAt WHERE id = :id")
    suspend fun updateChapterContent(id: String, content: String, hash: String, downloadedAt: Long)

    @Query("UPDATE chapters SET title = :title WHERE id = :id")
    suspend fun updateChapterTitle(id: String, title: String)

    // --- Bookmarks ---
    @Query("SELECT * FROM bookmarks WHERE bookId = :bookId ORDER BY timestamp DESC")
    fun getBookmarksForBookFlow(bookId: String): Flow<List<BookmarkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteBookmarkById(id: String)

    // --- Unread Counts ---
    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND isRead = 0")
    suspend fun getUnreadChapterCount(bookId: String): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND isRead = 0")
    fun getUnreadChapterCountFlow(bookId: String): Flow<Int>

    // --- Bulk Backup Queries ---
    @Query("SELECT * FROM bookmarks")
    suspend fun getAllBookmarks(): List<BookmarkEntity>

    @Query("SELECT * FROM glossaries")
    suspend fun getAllGlossaries(): List<GlossaryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBooks(books: List<BookEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGlossaries(glossaries: List<GlossaryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmarks(bookmarks: List<BookmarkEntity>)

    // --- Reading Sessions & Stats ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReadingSession(session: ReadingSessionEntity)

    @Query("SELECT * FROM reading_sessions ORDER BY timestamp DESC")
    fun getAllReadingSessionsFlow(): Flow<List<ReadingSessionEntity>>

    @Query("SELECT * FROM reading_sessions ORDER BY timestamp DESC")
    suspend fun getAllReadingSessions(): List<ReadingSessionEntity>

    @Query("SELECT * FROM reading_sessions WHERE bookId = :bookId ORDER BY timestamp DESC")
    fun getReadingSessionsForBookFlow(bookId: String): Flow<List<ReadingSessionEntity>>

    @Query("SELECT COALESCE(SUM(durationSeconds), 0) FROM reading_sessions")
    suspend fun getTotalReadingTimeSeconds(): Long

    @Query("SELECT COALESCE(SUM(durationSeconds), 0) FROM reading_sessions")
    fun getTotalReadingTimeSecondsFlow(): Flow<Long>

    @Query("SELECT COALESCE(SUM(wordsRead), 0) FROM reading_sessions")
    suspend fun getTotalWordsRead(): Long

    @Query("SELECT COALESCE(SUM(wordsRead), 0) FROM reading_sessions")
    fun getTotalWordsReadFlow(): Flow<Long>

    @Query("SELECT DISTINCT date FROM reading_sessions ORDER BY date DESC")
    suspend fun getDistinctReadingDates(): List<String>

    @Query("DELETE FROM reading_sessions WHERE bookId = :bookId")
    suspend fun deleteReadingSessionsForBook(bookId: String)

    @Query("DELETE FROM reading_sessions")
    suspend fun clearAllReadingSessions()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReadingSessions(sessions: List<ReadingSessionEntity>)

    // --- Text Replacement Rules ---
    @Query("SELECT * FROM replacement_rules ORDER BY createdAt DESC")
    fun getAllReplacementRulesFlow(): Flow<List<TextReplacementRuleEntity>>

    @Query("SELECT * FROM replacement_rules ORDER BY createdAt DESC")
    suspend fun getAllReplacementRules(): List<TextReplacementRuleEntity>

    @Query("SELECT * FROM replacement_rules WHERE id = :id")
    suspend fun getReplacementRuleById(id: Long): TextReplacementRuleEntity?

    @Query("SELECT * FROM replacement_rules WHERE bookId IS NULL OR bookId = :bookId ORDER BY createdAt DESC")
    fun getReplacementRulesForBookFlow(bookId: String): Flow<List<TextReplacementRuleEntity>>

    @Query("SELECT * FROM replacement_rules WHERE bookId IS NULL OR bookId = :bookId ORDER BY createdAt DESC")
    suspend fun getReplacementRulesForBook(bookId: String): List<TextReplacementRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReplacementRule(rule: TextReplacementRuleEntity): Long

    @Update
    suspend fun updateReplacementRule(rule: TextReplacementRuleEntity)

    @Delete
    suspend fun deleteReplacementRule(rule: TextReplacementRuleEntity)

    @Query("DELETE FROM replacement_rules WHERE id = :id")
    suspend fun deleteReplacementRuleById(id: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReplacementRules(rules: List<TextReplacementRuleEntity>)

    // --- Batch Aggregated Stats (Covering-Index Query — Zero Chapter Text Reads) ---
    @Query("""
        SELECT 
            b.id AS bookId,
            MAX(b.totalChapters) AS totalChapters,
            COUNT(CASE WHEN c.isRead = 0 AND c.isDeleted = 0 AND c.isArchived = 0 THEN 1 END) AS unreadCount,
            COUNT(CASE WHEN c.contentLength > 0 AND c.isDeleted = 0 THEN 1 END) AS downloadedCount,
            COALESCE(MAX(c.chapterNumber), 0) AS maxChapterNumber,
            COALESCE(MAX(CASE WHEN c.isRead = 1 AND c.isDeleted = 0 THEN c.chapterNumber ELSE 0 END), 0) AS maxReadChapterNumber,
            COUNT(CASE WHEN c.isRead = 1 AND c.isDeleted = 0 THEN 1 END) AS readCount,
            COUNT(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 AND (c.chapterNumber > b.lastReadChapterNumber OR b.lastReadChapterNumber = 0) THEN 1 END) AS downloadedUnreadCount,
            COUNT(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 AND c.chapterNumber < b.lastReadChapterNumber THEN 1 END) AS skippedCount,
            COALESCE(SUM(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 AND (c.chapterNumber > b.lastReadChapterNumber OR b.lastReadChapterNumber = 0) THEN c.contentLength ELSE 0 END), 0) AS downloadedUnreadChars
        FROM books b
        LEFT JOIN chapters c ON b.id = c.bookId
        WHERE b.isDeleted = 0
        GROUP BY b.id
    """)
    fun getAllBookStatsFlow(): Flow<List<BookStats>>

    @Query("""
        SELECT 
            b.id AS bookId,
            MAX(b.totalChapters) AS totalChapters,
            COUNT(CASE WHEN c.isRead = 0 AND c.isDeleted = 0 AND c.isArchived = 0 THEN 1 END) AS unreadCount,
            COUNT(CASE WHEN c.contentLength > 0 AND c.isDeleted = 0 THEN 1 END) AS downloadedCount,
            COALESCE(MAX(c.chapterNumber), 0) AS maxChapterNumber,
            COALESCE(MAX(CASE WHEN c.isRead = 1 AND c.isDeleted = 0 THEN c.chapterNumber ELSE 0 END), 0) AS maxReadChapterNumber,
            COUNT(CASE WHEN c.isRead = 1 AND c.isDeleted = 0 THEN 1 END) AS readCount,
            COUNT(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 AND (c.chapterNumber > b.lastReadChapterNumber OR b.lastReadChapterNumber = 0) THEN 1 END) AS downloadedUnreadCount,
            COUNT(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 AND c.chapterNumber < b.lastReadChapterNumber THEN 1 END) AS skippedCount,
            COALESCE(SUM(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 AND (c.chapterNumber > b.lastReadChapterNumber OR b.lastReadChapterNumber = 0) THEN c.contentLength ELSE 0 END), 0) AS downloadedUnreadChars
        FROM books b
        LEFT JOIN chapters c ON b.id = c.bookId
        WHERE b.isDeleted = 0
        GROUP BY b.id
    """)
    suspend fun getAllBookStats(): List<BookStats>

    // --- Category Management ---
    @Query("UPDATE books SET category = :category WHERE id = :bookId")
    suspend fun updateBookCategory(bookId: String, category: String)

    @Query("UPDATE books SET category = :category WHERE id IN (:bookIds)")
    suspend fun updateBooksCategory(bookIds: List<String>, category: String)

    // --- In-Novel & Global Chapter Full-Text Search ---
    @Query("""
        SELECT * FROM chapters 
        WHERE bookId = :bookId 
          AND isDeleted = 0 
          AND (title LIKE '%' || :query || '%' OR content LIKE '%' || :query || '%')
        ORDER BY chapterNumber ASC
    """)
    suspend fun searchChaptersInBook(bookId: String, query: String): List<ChapterEntity>

    @Query("""
        SELECT * FROM chapters 
        WHERE isDeleted = 0 
          AND (title LIKE '%' || :query || '%' OR content LIKE '%' || :query || '%')
        ORDER BY bookId, chapterNumber ASC
        LIMIT :limit
    """)
    suspend fun searchAllChapters(query: String, limit: Int = 100): List<ChapterEntity>

    // --- Storage Maintenance / Space Reclamation ---
    @Query("SELECT COUNT(*) FROM chapters WHERE contentLength > 0 AND isDeleted = 0")
    suspend fun getTotalDownloadedChapterCount(): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE contentLength > 0 AND isDeleted = 0")
    fun getTotalDownloadedChapterCountFlow(): Flow<Int>

    @Query("SELECT id FROM bookmarks WHERE bookId = :bookId AND note = 'Auto-saved Progress' AND id != :keepId")
    suspend fun getOtherAutoSaveBookmarkIds(bookId: String, keepId: String): List<String>

    @Query("DELETE FROM bookmarks WHERE bookId = :bookId AND note = 'Auto-saved Progress' AND id != :keepId")
    suspend fun deleteOtherAutoSaveBookmarks(bookId: String, keepId: String)

    // --- Chapter Revision History & Undo/Redo ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapterHistory(history: ChapterHistoryEntity)

    @Query("SELECT * FROM chapter_history WHERE chapterId = :chapterId AND isRedo = 0 ORDER BY timestamp DESC")
    suspend fun getUndoHistoriesForChapter(chapterId: String): List<ChapterHistoryEntity>

    @Query("SELECT * FROM chapter_history WHERE chapterId = :chapterId AND isRedo = 1 ORDER BY timestamp DESC")
    suspend fun getRedoHistoriesForChapter(chapterId: String): List<ChapterHistoryEntity>

    @Query("SELECT * FROM chapter_history WHERE chapterId = :chapterId ORDER BY timestamp DESC")
    suspend fun getAllHistoryForChapter(chapterId: String): List<ChapterHistoryEntity>

    @Query("SELECT * FROM chapter_history WHERE bookId = :bookId ORDER BY timestamp DESC LIMIT 100")
    suspend fun getAllHistoryForBook(bookId: String): List<ChapterHistoryEntity>

    @Query("DELETE FROM chapter_history WHERE id = :id")
    suspend fun deleteChapterHistory(id: String)

    @Query("DELETE FROM chapter_history WHERE chapterId = :chapterId")
    suspend fun clearHistoryForChapter(chapterId: String)

    // --- Book-Specific Deleted Chapters (for instant restore/undo) ---
    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND isDeleted = 1 ORDER BY chapterNumber ASC")
    fun getDeletedChaptersForBookFlow(bookId: String): kotlinx.coroutines.flow.Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND isDeleted = 1 ORDER BY chapterNumber ASC")
    suspend fun getDeletedChaptersForBook(bookId: String): List<ChapterEntity>
}

data class BookStats(
    val bookId: String,
    val totalChapters: Int,
    val unreadCount: Int,
    val downloadedCount: Int,
    val maxChapterNumber: Int = 0,
    val maxReadChapterNumber: Int = 0,
    val readCount: Int = 0,
    val downloadedUnreadCount: Int = 0,
    val downloadedUnreadChars: Long = 0L,
    /** Downloaded but unread chapters before the furthest one reached. */
    val skippedCount: Int = 0
)

/** What sync compares about a chapter, without loading its text. */
data class ChapterFlags(val id: String, val isRead: Boolean, val readAt: Long?, val isArchived: Boolean, val isDeleted: Boolean)
data class ChapterStamp(val id: String, val stamp: String)
data class DownloadRow(val id: String, val url: String, val chapterId: String, val chapterNumber: Int, val isDeleted: Boolean)
