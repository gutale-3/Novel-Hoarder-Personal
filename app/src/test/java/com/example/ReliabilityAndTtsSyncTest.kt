package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.*
import com.example.data.repository.NovelRepository
import com.example.util.BackupRestoreManager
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
class ReliabilityAndTtsSyncTest {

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

        // Simulate user reading chapter 1 before leaving the app
        progress.saveReadingProgress(book.id, ch1.id, 1)
        assertEquals(ch1.id, progress.getActiveReaderChapterId())

        // Simulate TTS advancing to chapter 2, paragraph 2 in the background
        tts.ttsPlayingBook = book
        tts.ttsPlayingChapter = ch2
        tts.ttsIsPlaying = true
        tts.ttsActiveParagraphIndex = 2
        tts.saveTtsProgress(notify = false)

        // Returning to app must see chapter 2, paragraph 2 — NOT chapter 1!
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
    fun backupAndRestorePreservesAllFieldsAndTablesWithoutCascadeDeletion() = runBlocking {
        val book = BookEntity(
            id = "book_backup",
            url = "https://example.com/book_backup",
            title = "Backup Novel",
            author = "Tester",
            synopsis = "Synopsis",
            coverUrl = "https://example.com/cover.jpg",
            coverLocalPath = "/old/device/covers/cover_1.jpg",
            lastReadChapterId = "b_ch2",
            totalChapters = 2,
            category = "Favorites",
            lastReadChapterNumber = 2
        )
        val ch1 = ChapterEntity("b_ch1", book.id, "1", 1, "Ch 1", "https://example.com/1", "Body 1", isRead = true, hash = "h1")
        val ch2 = ChapterEntity("b_ch2", book.id, "2", 2, "Ch 2", "https://example.com/2", "Body 2", isArchived = true, hash = "h2")
        repository.insertBookAndChapters(book, listOf(ch1, ch2))
        repository.insertPolishedChapter(PolishedChapterEntity("b_ch1", book.id, "Polished Body 1"))
        repository.insertChapterRecap(ChapterRecapEntity("b_ch1", book.id, "Recap 1"))
        repository.saveChapterHistorySnapshot("b_ch1", book.id, "Old Body 1", "Before edit")

        val json = BackupRestoreManager.generateBackupMetadataJson(repository)

        // Restore into a fresh in-memory database
        val freshDb = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val freshRepo = NovelRepository(freshDb.bookDao())
            val count = BackupRestoreManager.importJsonString(freshRepo, json)
            assertEquals(1, count)

            val restoredBook = freshRepo.getBook(book.id)
            assertNotNull(restoredBook)
            assertEquals("Favorites", restoredBook!!.category)
            assertEquals(2, restoredBook.lastReadChapterNumber)
            assertEquals("Polished Body 1", freshRepo.getPolishedChapter("b_ch1")?.content)
            assertEquals("Recap 1", freshRepo.getChapterRecap("b_ch1")?.summary)
            assertEquals(1, freshRepo.getChapterHistories("b_ch1").size)
            assertEquals(1, freshRepo.getChapters(book.id).size)
            assertEquals(1, freshRepo.getArchivedChapters(book.id).size)

            // Re-importing book metadata alone must NOT cascade-delete existing chapters
            val bookOnlyJson = """{"books":[{"id":"${book.id}","title":"Backup Novel Updated","category":"Completed"}]}"""
            BackupRestoreManager.importJsonString(freshRepo, bookOnlyJson)
            assertEquals("Completed", freshRepo.getBook(book.id)?.category)
            assertEquals(1, freshRepo.getChapters(book.id).size)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun deleteBookFullyRemovesAllRelatedRowsIncludingSessionsRulesAndHistory() = runBlocking {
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

    @Test
    fun allDatabaseMigrations1Through11SucceedSequentially() {
        val dbName = "test_full_migration_1_to_11.db"
        app.deleteDatabase(dbName)
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(app)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `books` (`id` TEXT NOT NULL, `url` TEXT NOT NULL, `title` TEXT NOT NULL, `author` TEXT NOT NULL, `synopsis` TEXT NOT NULL, `coverUrl` TEXT, `coverLocalPath` TEXT, `lastReadChapterId` TEXT, `totalChapters` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `chapters` (`id` TEXT NOT NULL, `bookId` TEXT NOT NULL, `chapterId` TEXT NOT NULL, `chapterNumber` INTEGER NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, `content` TEXT NOT NULL, `isRead` INTEGER NOT NULL, `hash` TEXT NOT NULL, `downloadedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `glossaries` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bookId` TEXT NOT NULL, `originalText` TEXT NOT NULL, `replacementText` TEXT NOT NULL)"
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val writable = openHelper.writableDatabase
        try {
            val migrations = listOf(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11
            )
            migrations.forEach { it.migrate(writable) }

            // Verify key tables & columns introduced across all migrations exist
            writable.query("SELECT category, lastReadChapterNumber, isDeleted, autoArchiveHours FROM books").close()
            writable.query("SELECT isArchived, isDeleted, readAt FROM chapters").close()
            writable.query("SELECT id, chapterId, bookId, content, description, timestamp, isRedo FROM chapter_history").close()
            writable.query("SELECT id, bookId, pattern, replacement FROM replacement_rules").close()
            writable.query("SELECT id, bookId, durationSeconds, wordsRead FROM reading_sessions").close()
        } finally {
            writable.close()
            app.deleteDatabase(dbName)
        }
    }
}
