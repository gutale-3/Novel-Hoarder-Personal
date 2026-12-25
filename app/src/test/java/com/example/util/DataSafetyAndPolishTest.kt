package com.example.util

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.TextReplacementRuleEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import com.example.viewmodel.ReadingProgressManager
import com.example.viewmodel.TextReplacementManager
import com.example.viewmodel.mergeScrapedBookWithExisting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DataSafetyAndPolishTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val context: Context = app
    private lateinit var dbA: AppDatabase
    private lateinit var dbB: AppDatabase
    private lateinit var repoA: NovelRepository
    private lateinit var repoB: NovelRepository

    @Before
    fun setUp() {
        dbA = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        dbB = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repoA = NovelRepository(dbA.bookDao())
        repoB = NovelRepository(dbB.bookDao())
        context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "backups").deleteRecursively()
        File(context.filesDir, "plugins").deleteRecursively()
    }

    @After
    fun tearDown() {
        dbA.close()
        dbB.close()
        File(context.filesDir, "backups").deleteRecursively()
        File(context.filesDir, "plugins").deleteRecursively()
    }

    @Test
    fun rescrapePreservesShelfProgressAutoArchiveAndCustomMetadata() {
        val customCoverFile = File(context.cacheDir, "custom_cover_b1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val existing = BookEntity(
                id = "b1",
                url = "https://wtr-lab.com/en/novel/123/test",
                title = "My Custom Novel Title",
                author = "Custom Author",
                synopsis = "Custom Synopsis",
                coverUrl = "https://example.com/custom.jpg",
                coverLocalPath = customCoverFile.absolutePath,
                lastReadChapterId = "b1_ch_42",
                totalChapters = 100,
                autoArchiveHours = 12,
                isDeleted = true,
                category = "Completed",
                lastReadChapterNumber = 42
            )
            val scraped = BookEntity(
                id = "b1",
                url = "https://wtr-lab.com/en/novel/123/test",
                title = "Scraped Default Title",
                author = "Unknown Author",
                synopsis = "",
                coverUrl = "https://example.com/new.jpg",
                coverLocalPath = null,
                lastReadChapterId = null,
                totalChapters = 120,
                category = "Reading"
            )
            val merged = mergeScrapedBookWithExisting(
                existing = existing,
                scraped = scraped
            )

            assertEquals("Completed", merged.category)
            assertEquals("b1_ch_42", merged.lastReadChapterId)
            assertEquals(42, merged.lastReadChapterNumber)
            assertEquals(12, merged.autoArchiveHours)
            assertEquals(120, merged.totalChapters)
            assertEquals("My Custom Novel Title", merged.title)
            assertEquals("Custom Author", merged.author)
            assertEquals("Custom Synopsis", merged.synopsis)
            assertEquals(customCoverFile.absolutePath, merged.coverLocalPath)
            assertFalse("Re-scraping a trashed novel should restore it", merged.isDeleted)
        } finally {
            customCoverFile.delete()
        }
    }

    @Test
    fun cloudSyncTombstonesKeepDeletedBookmarksAndEditedTextRulesFromReturning() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        val bm = BookmarkEntity("bm_1", "b1", "b1_1", 3, "Important line", "Note", timestamp = 1000L)
        repoA.insertBookmark(bm)
        val ruleId = repoA.insertReplacementRule(
            TextReplacementRuleEntity(
                bookId = "b1",
                pattern = "Daoist",
                replacement = "Cultivator",
                isRegex = false,
                isCaseSensitive = false,
                isEnabled = true,
                createdAt = 1000L
            )
        )

        val sync = CloudSync(context, repoA)
        val oldRemoteSnapshot = sync.snapshot()

        // User deletes bookmark and edits text rule locally.
        repoA.deleteBookmark("bm_1")
        sync.recordBookmarkRemoval("bm_1")

        val oldRule = repoA.getAllReplacementRules().first { it.id == ruleId }
        sync.recordTextRuleRemoval(oldRule.bookId, oldRule.pattern, oldRule.replacement, oldRule.isRegex)
        repoA.updateReplacementRule(oldRule.copy(replacement = "Immortal", createdAt = System.currentTimeMillis()))

        // Merging the stale remote snapshot (single-phone sync scenario) must NOT resurrect either item.
        sync.merge(oldRemoteSnapshot)

        assertTrue("Deleted bookmark must stay deleted", repoA.getAllBookmarks().none { it.id == "bm_1" })
        val rules = repoA.getAllReplacementRules()
        assertEquals("Edited rule must not duplicate", 1, rules.size)
        assertEquals("Immortal", rules.first().replacement)
    }

    @Test
    fun cloudSyncRestorePropagatesAndDeleteThenReAddStaysLive() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)

        val syncA = CloudSync(context, repoA)
        // Phone A trashes the novel
        repoA.softDeleteBook("b1")
        syncA.recordRemoval("b1")
        val deletedSnapshot = syncA.snapshot()

        // Wait a tick so restore timestamp is strictly greater than removal timestamp
        delay(5)
        // Phone A restores the novel from Trash
        repoA.restoreBook("b1")
        syncA.clearRemoval("b1")

        // Even if an older remote manifest still has b1 in "removed", b1 stays live locally!
        syncA.merge(deletedSnapshot)
        val localAfterStaleMerge = repoA.getBook("b1")
        assertNotNull(localAfterStaleMerge)
        assertFalse("Restored novel must not be re-trashed by older removal", localAfterStaleMerge!!.isDeleted)

        // And merging Phone A's post-restore snapshot onto Phone B (where b1 was trashed) restores it on Phone B!
        val restoredSnapshot = syncA.snapshot()
        repoB.insertBook(book.copy(isDeleted = true))
        val syncB = CloudSync(context, repoB)
        syncB.merge(restoredSnapshot)
        val bookOnB = repoB.getBook("b1")
        assertNotNull(bookOnB)
        assertFalse("Restore on Phone A must restore trashed novel on Phone B", bookOnB!!.isDeleted)
    }

    @Test
    fun restoringOlderBackupNeverErasesNewerDownloadedChapterTextAndRestoresExtras() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, "b1_1", 2, lastReadChapterNumber = 1)
        val ch1 = ChapterEntity(
            id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Chapter 1",
            url = "https://site/b1/1", content = "Chapter 1 text", hash = "h1", downloadedAt = 1000L
        )
        val ch2Stub = ChapterEntity(
            id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Chapter 2",
            url = "https://site/b1/2", content = "", hash = "", downloadedAt = 1000L
        )
        repoA.insertBookAndChapters(book, listOf(ch1, ch2Stub))

        // Save exact reading position, TTS preset, pronunciation rule, Up Next queue, setting, and custom plugin
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("progress_chapter_b1", "b1_1")
            .putInt("progress_para_b1_b1_1", 17)
            .putLong("progress_at_b1", 5000L)
            .putFloat("tts_speed_b1", 1.45f)
            .putInt("reader_font_size", 22)
            .commit()
        PronunciationRules.addOrUpdate(context, "b1", PronunciationRules.Rule("Qi", "Chee", true))
        AudioQueueManager.enqueue(context, "b1")
        val pluginDir = File(context.filesDir, "plugins").apply { mkdirs() }
        File(pluginDir, "custom_site.json").writeText("""{"id":"custom_site","name":"Custom Site"}""")

        // Create backup while ch2 is still blank
        val backupFile = BackupRestoreManager.createLocalAutoBackup(context, repoA).getOrThrow()

        // Later, user downloads ch2 text!
        repoA.insertChapters(listOf(ch2Stub.copy(content = "Newly downloaded chapter 2 content!", hash = "h2", downloadedAt = 9000L)))

        // Restoring the older backup over repoA MUST NOT blank out ch2!
        BackupRestoreManager.restoreFullBackupZip(context, repoA, Uri.fromFile(backupFile)).getOrThrow()
        assertEquals("Newly downloaded chapter 2 content!", repoA.getChapter("b1_2")?.content)

        // Now clear prefs/plugins and restore onto fresh repoB to verify extras round-trip!
        prefs.edit().clear().commit()
        File(context.filesDir, "plugins").deleteRecursively()
        PronunciationRules.save(context, "b1", emptyList())
        AudioQueueManager.clear(context)

        BackupRestoreManager.restoreFullBackupZip(context, repoB, Uri.fromFile(backupFile)).getOrThrow()
        assertEquals("b1_1", prefs.getString("progress_chapter_b1", null))
        assertEquals(17, prefs.getInt("progress_para_b1_b1_1", 0))
        assertEquals(1.45f, prefs.getFloat("tts_speed_b1", 0f), 0.01f)
        assertEquals(22, prefs.getInt("reader_font_size", 0))
        assertTrue(PronunciationRules.load(context, "b1").any { it.written == "Qi" && it.spoken == "Chee" })
        assertTrue(AudioQueueManager.load(context).contains("b1"))
        assertTrue(File(context.filesDir, "plugins/custom_site.json").exists())
    }

    @Test
    fun smartSpaceSaverProtectsImportedLocalBooks() = runBlocking {
        val localBook = BookEntity("local_1", "local://epub/mybook.epub", "My EPUB", "Me", "", null, null, null, 3)
        val onlineBook = BookEntity("web_1", "https://wtr-lab.com/en/novel/1/x", "Web Novel", "A", "", null, null, null, 3)
        repoA.insertBookAndChapters(
            localBook,
            (1..3).map { n ->
                ChapterEntity(
                    id = "local_1_$n", bookId = "local_1", chapterId = "$n", chapterNumber = n,
                    title = "Ch $n", url = "local://epub/$n", content = "Local text $n", hash = "h$n",
                    isRead = true, readAt = n * 1000L
                )
            }
        )
        repoA.insertBookAndChapters(
            onlineBook,
            (1..3).map { n ->
                ChapterEntity(
                    id = "web_1_$n", bookId = "web_1", chapterId = "$n", chapterNumber = n,
                    title = "Ch $n", url = "https://wtr-lab.com/$n", content = "Web text $n", hash = "h$n",
                    isRead = true, readAt = n * 1000L
                )
            }
        )

        // Prune keeping only last 1 read chapter
        repoA.pruneOldReadChapters(keepLastCount = 1)
        // All 3 local EPUB chapters must stay intact
        assertTrue((1..3).all { n -> repoA.getChapter("local_1_$n")!!.content.isNotBlank() })
        // Online book pruned ch 1 & 2, kept ch 3
        assertEquals("", repoA.getChapter("web_1_1")!!.content)
        assertEquals("", repoA.getChapter("web_1_2")!!.content)
        assertTrue(repoA.getChapter("web_1_3")!!.content.isNotBlank())

        // Even full clearAllReadChaptersContent must spare local:// books
        repoA.clearAllReadChaptersContent()
        assertTrue((1..3).all { n -> repoA.getChapter("local_1_$n")!!.content.isNotBlank() })
        assertEquals("", repoA.getChapter("web_1_3")!!.content)
    }

    @Test
    fun autoSaveProgressDoesNotPileUpBookmarks() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 2)
        repoA.insertBook(book)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val container = com.example.NovelHoarderApp.getContainer(app)
            val progressMgr = ReadingProgressManager(app, repoA, container.tts, scope)
            progressMgr.autoSaveProgressAndBookmark("b1", "b1_1", 1, "First paragraph")
            progressMgr.autoSaveProgressAndBookmark("b1", "b1_1", 8, "Eighth paragraph")
            progressMgr.autoSaveProgressAndBookmark("b1", "b1_2", 3, "Chapter 2 paragraph")
            // Also ensure a manual user bookmark is untouched!
            repoA.insertBookmark(BookmarkEntity("manual_1", "b1", "b1_1", 2, "Favorite quote", "Awesome scene"))
            progressMgr.autoSaveProgressAndBookmark("b1", "b1_2", 9, "Latest spot")
            delay(150)

            val all = repoA.getAllBookmarks().filter { it.bookId == "b1" }
            val autosaves = all.filter { it.note == "Auto-saved Progress" }
            assertEquals("Only one Auto-saved Progress bookmark should exist per book", 1, autosaves.size)
            assertEquals("Latest spot", autosaves.first().text)
            assertTrue("Manual bookmarks must be preserved", all.any { it.id == "manual_1" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bulkReplaceSavesUndoSnapshotInChapterHistory() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        val ch = ChapterEntity(
            id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1",
            url = "https://site/b1/1", content = "OldName walked in.", hash = "h1"
        )
        repoA.insertBookAndChapters(book, listOf(ch))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val mgr = TextReplacementManager(repoA, scope)
            val (modified, matches) = mgr.bulkFindAndReplace("b1", "OldName", "NewName", scopeAllBooks = false)
            assertEquals(1, modified)
            assertEquals(1, matches)
            assertEquals("NewName walked in.", repoA.getChapter("b1_1")?.content)

            val undone = repoA.undoChapterContent("b1_1")
            assertTrue("Bulk replace must be undoable via chapter history", undone)
            assertEquals("OldName walked in.", repoA.getChapter("b1_1")?.content)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun storageBreakdownCountsCompiledExportsAndBackupsAndCleansSafely() = runBlocking {
        val bookExportDir = File(context.filesDir, "book_abc").apply { mkdirs() }
        val epubFile = File(bookExportDir, "novel.epub").apply { writeBytes(ByteArray(2048)) }
        val backupDir = File(context.filesDir, "backups").apply { mkdirs() }
        val backupZip = File(backupDir, "backup_test.zip").apply { writeBytes(ByteArray(4096)) }

        try {
            val breakdown = StorageMaintenanceManager.computeStorageBreakdown(context, repoA)
            assertTrue("Compiled EPUB should be counted in exports", breakdown.tempExportsSizeBytes >= 2048L)
            assertTrue("Local backups should be counted", breakdown.localBackupsSizeBytes >= 4096L)

            val freed = StorageMaintenanceManager.cleanTempExportFiles(context)
            assertTrue(freed >= 2048L)
            assertFalse("Compiled EPUB export should be cleaned", epubFile.exists())
            assertTrue("Local backups must never be deleted by cache clean", backupZip.exists())
        } finally {
            bookExportDir.deleteRecursively()
        }
    }
}
