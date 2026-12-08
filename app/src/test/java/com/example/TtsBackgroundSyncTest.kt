package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.*
import com.example.data.repository.NovelRepository
import com.example.viewmodel.ReadingProgressManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsBackgroundSyncTest {

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var repository: NovelRepository

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = NovelRepository(db.bookDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun ttsProgressUpdatesActiveSessionAndStopPreservesFinalChapter() = runBlocking {
        val book = BookEntity(
            id = "book_tts",
            url = "https://example.com/book_tts",
            title = "Audio Test Novel",
            author = "Author",
            synopsis = "",
            coverUrl = null,
            coverLocalPath = null,
            lastReadChapterId = "ch_1",
            totalChapters = 2,
            lastReadChapterNumber = 1
        )
        val ch1 = ChapterEntity("ch_1", book.id, "1", 1, "Chapter 1", "https://example.com/1", "Para A\n\nPara B", hash = "h1")
        val ch2 = ChapterEntity("ch_2", book.id, "2", 2, "Chapter 2", "https://example.com/2", "Para C\n\nPara D\n\nPara E", hash = "h2")
        repository.insertBookAndChapters(book, listOf(ch1, ch2))

        val container = NovelHoarderApp.getContainer(app)
        val tts = container.tts
        val progress = ReadingProgressManager(app, repository, tts, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

        // User was reading chapter 1 before leaving the app
        progress.setActiveReaderSession(book.id, ch1.id, 1)
        assertEquals(ch1.id, progress.getActiveReaderChapterId())

        // TTS advances to chapter 2, paragraph 2 in the background
        tts.ttsPlayingBook = book
        tts.ttsPlayingChapter = ch2
        tts.ttsIsPlaying = true
        tts.ttsActiveParagraphIndex = 2
        tts.saveTtsProgress(notify = false)

        // Returning to app must see chapter 2, paragraph 2 — NOT chapter 1
        assertEquals(book.id, progress.getActiveReaderBookId())
        assertEquals(ch2.id, progress.getActiveReaderChapterId())
        assertEquals(2, progress.getActiveReaderParaIndex())
        assertEquals(ch2.id, progress.getSavedChapterId(book.id))
        assertEquals(2, progress.getSavedParagraphIndex(book.id, ch2.id))

        // Departing old chapter onDispose must NOT overwrite active_reading_chapter_id back to ch_1
        progress.saveChapterParagraphOnly(book.id, ch1.id, 1)
        assertEquals(ch2.id, progress.getActiveReaderChapterId())
        assertEquals(ch2.id, progress.getSavedChapterId(book.id))

        // Stopping TTS must preserve ch_2 paragraph 2 in active reading prefs
        tts.stopTts()
        assertEquals(ch2.id, progress.getActiveReaderChapterId())
        assertEquals(2, progress.getActiveReaderParaIndex())
    }

    @Test
    fun deleteBookFullyRemovesSessionsRulesAndHistory() = runBlocking {
        val book = BookEntity("b_del", "https://example.com/del", "Delete Me", "Auth", "", null, null, null, 1)
        val ch = ChapterEntity("b_del_1", book.id, "1", 1, "Ch 1", "https://example.com/1", "Body", hash = "h")
        repository.insertBookAndChapters(book, listOf(ch))
        repository.recordReadingSession(book.id, ch.id, 60L, 200)
        repository.insertReplacementRule(TextReplacementRuleEntity(bookId = book.id, pattern = "foo", replacement = "bar"))
        repository.saveChapterHistorySnapshot(ch.id, book.id, "Old body", "Snap")

        repository.deleteBook(book.id)

        assertNull(repository.getBook(book.id))
        assertTrue(repository.getAllReadingSessions().isEmpty())
        assertTrue(repository.getReplacementRulesForBook(book.id).isEmpty())
        assertTrue(repository.getRecentHistoriesForBook(book.id).isEmpty())
    }
}
