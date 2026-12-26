package com.example.viewmodel

import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import kotlinx.coroutines.flow.Flow

/** What the screens read and change about novels, so no screen talks to the database itself. */
class NovelDataManager(
    private val repository: NovelRepository,
    private val cloudSync: () -> CloudSync
) {
    // ---------------- Novels ----------------
    val allBooks: Flow<List<BookEntity>> get() = repository.allBooks
    fun book(bookId: String): Flow<BookEntity?> = repository.getBookFlow(bookId)
    suspend fun libraryUrls(): List<String> = repository.getAllBooks().map { it.url }
    suspend fun addNovel(book: BookEntity, chapters: List<ChapterEntity>) = repository.insertBookAndChapters(book, chapters)
    suspend fun moveToShelf(bookId: String, shelf: String) = repository.updateBookCategory(bookId, shelf)
    suspend fun setAutoArchiveHours(bookId: String, hours: Int) = updateBook(bookId) { it.copy(autoArchiveHours = hours) }
    suspend fun downloadedChapterCount(bookId: String): Int = repository.getDownloadedChapterCount(bookId)
    suspend fun pendingDownloadCount(bookId: String): Int = repository.getPendingVisibleCount(bookId)

    /** Remembers the chapter being read; the furthest chapter reached never goes back. */
    suspend fun setLastRead(bookId: String, chapter: ChapterEntity) = updateBook(bookId) {
        it.copy(
            lastReadChapterId = chapter.id,
            lastReadChapterNumber = maxOf(it.lastReadChapterNumber, chapter.chapterNumber)
        )
    }

    /** Marks everything before [chapter] as read; returns how many chapters changed. */
    suspend fun markEarlierChaptersRead(chapter: ChapterEntity): Int {
        val marked = repository.markChaptersReadBefore(chapter.bookId, chapter.chapterNumber)
        updateBook(chapter.bookId) {
            it.copy(lastReadChapterNumber = maxOf(it.lastReadChapterNumber, chapter.chapterNumber))
        }
        return marked
    }

    /** Changes the novel as it is stored now, so an older copy held by a screen can't undo other changes. */
    private suspend fun updateBook(bookId: String, change: (BookEntity) -> BookEntity) {
        val current = repository.getBook(bookId) ?: return
        val updated = change(current)
        if (updated != current) repository.updateBook(updated)
    }

    // ---------------- Chapters ----------------
    /** Chapter lists carry no text ("…" stands for "downloaded"); [chapter] and [getChapter] do. */
    fun chapters(bookId: String): Flow<List<ChapterEntity>> = repository.getChapterOutlineFlow(bookId)
    fun hiddenChapters(bookId: String): Flow<List<ChapterEntity>> = repository.getArchivedChapterOutlineFlow(bookId)
    fun chapter(chapterId: String): Flow<ChapterEntity?> = repository.getChapterFlow(chapterId)
    suspend fun allChapters(bookId: String): List<ChapterEntity> = repository.getChapters(bookId)
    suspend fun getChapter(chapterId: String): ChapterEntity? = repository.getChapter(chapterId)
    suspend fun searchInNovel(bookId: String, text: String): List<ChapterEntity> = repository.searchChaptersInBook(bookId, text)
    suspend fun savedRecap(chapterId: String): String? = repository.getChapterRecap(chapterId)?.summary

    // ---------------- Bookmarks ----------------
    fun bookmarks(bookId: String): Flow<List<BookmarkEntity>> = repository.getBookmarksFlow(bookId)

    /** One bookmark per paragraph: saving again replaces it. */
    suspend fun saveBookmark(bookId: String, chapterId: String, paragraph: Int, text: String, note: String) =
        repository.insertBookmark(
            BookmarkEntity(
                id = "${bookId}_${chapterId}_$paragraph",
                bookId = bookId,
                chapterId = chapterId,
                paragraphIndex = paragraph,
                text = text,
                note = note,
                timestamp = System.currentTimeMillis()
            )
        )

    suspend fun deleteBookmark(bookmarkId: String) {
        repository.deleteBookmark(bookmarkId)
        cloudSync().recordBookmarkRemoval(bookmarkId)
    }

    // ---------------- Glossary ----------------
    fun glossary(bookId: String): Flow<List<GlossaryEntity>> = repository.getGlossaryFlow(bookId)
    fun applyGlossary(text: String, glossary: List<GlossaryEntity>): String = repository.applyGlossary(text, glossary)

    /** Adds a term, or changes [editing] when given (also when its original wording changes). */
    suspend fun saveGlossaryTerm(bookId: String, original: String, replacement: String, editing: GlossaryEntity? = null) {
        val term = editing?.copy(originalText = original.trim(), replacementText = replacement.trim())
            ?: GlossaryEntity(bookId = bookId, originalText = original.trim(), replacementText = replacement.trim())
        repository.insertGlossary(term)
        val previous = editing?.originalText
        if (!previous.isNullOrBlank() && !previous.equals(term.originalText, ignoreCase = true)) {
            cloudSync().recordGlossaryRemoval(bookId, previous)
        }
        cloudSync().recordGlossaryUpdate(bookId, term.originalText)
    }

    suspend fun deleteGlossaryTerm(term: GlossaryEntity) {
        repository.deleteGlossary(term)
        cloudSync().recordGlossaryRemoval(term.bookId, term.originalText)
    }
}
