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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        File(pluginDir, "custom_site.json").writeText("""{"id":"custom_site","name":"Custom Site","baseUrl":"https://example.org"}""")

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

    @Test
    fun clearRemovalDoesNotMoveReadingPlaceBackwardsAcrossTwoPhones() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, "b1_5", 30, lastReadChapterNumber = 5)
        repoA.insertBook(book)
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("progress_chapter_b1", "b1_5")
            .putInt("progress_para_b1_b1_5", 2)
            .putLong("progress_at_b1", 1000L)
            .commit()

        val syncA = CloudSync(context, repoA)
        // Clearing removal (e.g. restoring or re-adding) must NEVER overwrite progress_at_b1!
        syncA.clearRemoval("b1")
        assertEquals(1000L, prefs.getLong("progress_at_b1", 0L))

        // Remote phone B is ahead at chapter 25 with progressAt = 5000L
        val remoteSnapshot = org.json.JSONObject().put(
            "books",
            org.json.JSONArray().put(
                org.json.JSONObject()
                    .put("id", "b1")
                    .put("url", "https://site/b1")
                    .put("title", "Novel One")
                    .put("lastReadChapterId", "b1_25")
                    .put("lastReadChapterNumber", 25)
                    .put("para", 12)
                    .put("progressAt", 5000L)
                    .put("chapters", org.json.JSONArray())
            )
        )
        syncA.merge(remoteSnapshot)
        assertEquals("b1_25", prefs.getString("progress_chapter_b1", null))
        assertEquals(12, prefs.getInt("progress_para_b1_b1_25", 0))
    }

    @Test
    fun spaceSaverProtectsHandAddedChaptersInsideOnlineNovel() = runBlocking {
        val onlineBook = BookEntity("web_1", "https://wtr-lab.com/en/novel/1/x", "Web Novel", "A", "", null, null, null, 3)
        repoA.insertBookAndChapters(
            onlineBook,
            listOf(
                ChapterEntity(
                    id = "web_1_1", bookId = "web_1", chapterId = "1", chapterNumber = 1,
                    title = "Ch 1", url = "https://wtr-lab.com/1", content = "Scraped 1", hash = "h1",
                    isRead = true, readAt = 1000L
                ),
                ChapterEntity(
                    id = "web_1_manual", bookId = "web_1", chapterId = "manual_1", chapterNumber = 2,
                    title = "My Typed Chapter", url = "local://web_1/ch/manual_1", content = "Hand-typed text", hash = "h2",
                    isRead = true, readAt = 2000L
                ),
                ChapterEntity(
                    id = "web_1_3", bookId = "web_1", chapterId = "3", chapterNumber = 3,
                    title = "Ch 3", url = "https://wtr-lab.com/3", content = "Scraped 3", hash = "h3",
                    isRead = true, readAt = 3000L
                )
            )
        )

        repoA.pruneOldReadChapters(keepLastCount = 0)
        assertEquals("", repoA.getChapter("web_1_1")!!.content)
        assertEquals("", repoA.getChapter("web_1_3")!!.content)
        assertEquals("Hand-typed text", repoA.getChapter("web_1_manual")!!.content)

        // Full clearAllReadChaptersContent must also protect the hand-added chapter
        repoA.clearAllReadChaptersContent()
        assertEquals("Hand-typed text", repoA.getChapter("web_1_manual")!!.content)
    }

    @Test
    fun backupRestoreClearsTrashTombstoneSoNextSyncKeepsNovelLive() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        val ch = ChapterEntity(
            id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1",
            url = "https://site/b1/1", content = "Body text", hash = "h1"
        )
        repoA.insertBookAndChapters(book, listOf(ch))
        val backupFile = BackupRestoreManager.createLocalAutoBackup(context, repoA).getOrThrow()

        // User trashes the novel and records sync removal
        val syncA = CloudSync(context, repoA)
        repoA.softDeleteBook("b1")
        syncA.recordRemoval("b1")
        val trashedSnapshot = syncA.snapshot()

        // Later, user restores from backup
        delay(5)
        BackupRestoreManager.restoreFullBackupZip(context, repoA, Uri.fromFile(backupFile)).getOrThrow()

        // Next sync against the older trashed snapshot MUST keep b1 live!
        syncA.merge(trashedSnapshot)
        val restoredBook = repoA.getBook("b1")
        assertNotNull(restoredBook)
        assertFalse("Novel restored from backup must not be re-trashed on sync", restoredBook!!.isDeleted)
    }

    @Test
    fun backupRoundTripPreservesAllFiveReportedSettings() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("tts_selected_voice", "en-us-x-sfg-local")
            .putFloat("tts_speed", 1.65f)
            .putBoolean("reader_page_turn_mode", true)
            .putInt("reader_paragraph_spacing", 20)
            .putBoolean("auto_download_next", false)
            .commit()

        val backupFile = BackupRestoreManager.createLocalAutoBackup(context, repoA).getOrThrow()
        prefs.edit().clear().commit()

        BackupRestoreManager.restoreFullBackupZip(context, repoB, Uri.fromFile(backupFile)).getOrThrow()
        assertEquals("en-us-x-sfg-local", prefs.getString("tts_selected_voice", null))
        assertEquals(1.65f, prefs.getFloat("tts_speed", 0f), 0.01f)
        assertTrue(prefs.getBoolean("reader_page_turn_mode", false))
        assertEquals(20, prefs.getInt("reader_paragraph_spacing", 0))
        assertFalse(prefs.getBoolean("auto_download_next", true))
    }

    @Test
    fun cloudSyncTombstonesKeepDeletedPronunciationRulesAndUpNextQueueRemoved() = runBlocking {
        val b1 = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        val b2 = BookEntity("b2", "https://site/b2", "Novel Two", "Author", "", null, null, null, 1)
        repoA.insertBook(b1)
        repoA.insertBook(b2)

        PronunciationRules.save(context, null, emptyList())
        PronunciationRules.save(context, "b1", emptyList())
        PronunciationRules.saveDeletedMap(context, org.json.JSONObject())
        AudioQueueManager.clear(context)
        AudioQueueManager.applySyncedState(context, emptyList(), org.json.JSONObject(), org.json.JSONObject())

        PronunciationRules.addOrUpdate(context, null, PronunciationRules.Rule("Dao", "Dow", true))
        PronunciationRules.addOrUpdate(context, "b1", PronunciationRules.Rule("Qi", "Chee", true))
        AudioQueueManager.enqueue(context, "b1")
        AudioQueueManager.enqueue(context, "b2")

        val syncA = CloudSync(context, repoA)
        val oldRemoteSnapshot = syncA.snapshot()

        delay(5)
        PronunciationRules.remove(context, null, "Dao")
        PronunciationRules.remove(context, "b1", "Qi")
        AudioQueueManager.remove(context, "b1")

        // Merging stale remote snapshot must NOT resurrect deleted pronunciation rules or removed Up Next novel!
        syncA.merge(oldRemoteSnapshot)
        assertTrue("Deleted global pronunciation rule must stay deleted", PronunciationRules.load(context, null).isEmpty())
        assertTrue("Deleted per-book pronunciation rule must stay deleted", PronunciationRules.load(context, "b1").isEmpty())
        assertEquals("Removed Up Next novel must stay removed while others remain", listOf("b2"), AudioQueueManager.load(context))
    }

    @Test
    fun legacyAutoSaveBookmarksStayGoneAfterSync() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 2)
        repoA.insertBook(book)
        repoA.insertBookmarks(
            listOf(
                BookmarkEntity("b1_ch1_2", "b1", "b1_ch1", 2, "Old spot 1", "Auto-saved Progress", timestamp = 1000L),
                BookmarkEntity("b1_ch1_8", "b1", "b1_ch1", 8, "Old spot 2", "Auto-saved Progress", timestamp = 2000L),
                BookmarkEntity("b1_ch2_4", "b1", "b1_ch2", 4, "Old spot 3", "Auto-saved Progress", timestamp = 3000L)
            )
        )
        val syncA = CloudSync(context, repoA)
        val oldRemoteSnapshot = syncA.snapshot()

        delay(5)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val container = com.example.NovelHoarderApp.getContainer(app)
            val progressMgr = ReadingProgressManager(app, repoA, container.tts, scope)
            progressMgr.autoSaveProgressAndBookmark("b1", "b1_ch2", 9, "Current spot")
            delay(150)

            // Syncing against old remote snapshot containing all 3 legacy auto-saves must NOT bring them back!
            syncA.merge(oldRemoteSnapshot)
            val autosaves = repoA.getAllBookmarks().filter { it.bookId == "b1" && it.note == "Auto-saved Progress" }
            assertEquals("Legacy Auto-saved Progress bookmarks must not return on sync", 1, autosaves.size)
            assertEquals("autosave_b1", autosaves.first().id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun webViewClientBlocksExternalIntentSchemes() {
        val client = WebViewFactory.SafeWebViewClient()
        @Suppress("DEPRECATION")
        assertTrue(client.shouldOverrideUrlLoading(null, "intent://ad.example/#Intent;scheme=market;end"))
        @Suppress("DEPRECATION")
        assertTrue(client.shouldOverrideUrlLoading(null, "market://details?id=com.spam.app"))
        @Suppress("DEPRECATION")
        assertFalse(client.shouldOverrideUrlLoading(null, "https://wtr-lab.com/en/novel/123"))
    }

    @Test
    fun cloudStoreDeleteSpaceFailsOn404InsteadOfReportingSuccess() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val msg = "not found".toByteArray()
            ex.sendResponseHeaders(404, msg.size.toLong())
            ex.responseBody.use { it.write(msg) }
        }
        server.start()
        try {
            val crypto = com.example.data.sync.SyncCrypto.fromPassword("test-strong-pass-123")
            val store = com.example.data.sync.CloudStore("http://127.0.0.1:${server.address.port}", crypto)
            var threw = false
            try {
                store.deleteSpace()
            } catch (e: java.io.IOException) {
                threw = true
            }
            assertTrue("HTTP 404 from an old sync server must fail, never report deletion success", threw)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun signOutClearsCloudTextBundleCachesSoChaptersReUpload() {
        val syncPrefs = context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)
        syncPrefs.edit()
            .putString("tpush_cloud_b1", """{"n":1,"s":["abc"]}""")
            .putString("tpull_cloud_b1", """{"n":1,"s":["def"]}""")
            .putString("rtext_cloud_b1", """{"n":1,"s":["ghi"]}""")
            .putString("pulled_stamps_cloud", """{"b1":"xyz"}""")
            .commit()

        val sync = CloudSync(context, repoA)
        sync.signOut()

        assertFalse(syncPrefs.contains("tpush_cloud_b1"))
        assertFalse(syncPrefs.contains("tpull_cloud_b1"))
        assertFalse(syncPrefs.contains("rtext_cloud_b1"))
        assertFalse(syncPrefs.contains("pulled_stamps_cloud"))
    }

    @Test
    fun backupRestoreKeepsRestoredBookmarksTextRulesAndPronunciationAfterSync() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        repoA.insertBookmark(BookmarkEntity("bm_keep", "b1", "b1_1", 5, "Great line", "Saved", timestamp = 1000L))
        val ruleId = repoA.insertReplacementRule(
            TextReplacementRuleEntity(
                bookId = "b1", pattern = "Cultivator", replacement = "Sage",
                isRegex = false, isCaseSensitive = false, isEnabled = true, createdAt = 1000L
            )
        )
        PronunciationRules.save(context, "b1", emptyList())
        PronunciationRules.saveDeletedMap(context, org.json.JSONObject())
        PronunciationRules.addOrUpdate(context, "b1", PronunciationRules.Rule("Qi", "Chee", true, updatedAt = 1000L))

        val backupFile = BackupRestoreManager.createLocalAutoBackup(context, repoA).getOrThrow()

        // Delete all 3 items and record sync tombstones
        val syncA = CloudSync(context, repoA)
        delay(5)
        repoA.deleteBookmark("bm_keep")
        syncA.recordBookmarkRemoval("bm_keep")
        val rule = repoA.getAllReplacementRules().first { it.id == ruleId }
        repoA.deleteReplacementRule(rule)
        syncA.recordTextRuleRemoval(rule.bookId, rule.pattern, rule.replacement, rule.isRegex)
        PronunciationRules.remove(context, "b1", "Qi")
        val deletedSnapshot = syncA.snapshot()

        // Restore from backup and then sync against the deleted snapshot
        delay(5)
        BackupRestoreManager.restoreFullBackupZip(context, repoA, Uri.fromFile(backupFile)).getOrThrow()
        syncA.merge(deletedSnapshot)

        assertTrue("Restored bookmark must survive next sync", repoA.getAllBookmarks().any { it.id == "bm_keep" })
        assertTrue("Restored text rule must survive next sync", repoA.getAllReplacementRules().any { it.pattern == "Cultivator" && it.replacement == "Sage" })
        assertTrue("Restored pronunciation rule must survive next sync", PronunciationRules.load(context, "b1").any { it.written == "Qi" && it.spoken == "Chee" })
    }

    @Test
    fun metadataJsonExportIncludesSettingsAndReloadsLiveWithoutRestart() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        val container = com.example.NovelHoarderApp.getContainer(app)
        val settings = container.settings
        settings.updateReaderPageTurnMode(true)
        settings.updateReaderParagraphSpacing(24)
        settings.updateAutoDownloadNextEnabled(false)

        val json = settings.exportLibraryMetadataJson(repoA)

        // Flip settings locally to opposite values
        settings.updateReaderPageTurnMode(false)
        settings.updateReaderParagraphSpacing(8)
        settings.updateAutoDownloadNextEnabled(true)

        // Importing metadata JSON must restore AND reload live settings immediately!
        settings.importLibraryMetadataJson(repoB, json)
        assertTrue(settings.readerPageTurnMode)
        assertEquals(24, settings.readerParagraphSpacing)
        assertFalse(settings.autoDownloadNextEnabled)
    }

    @Test
    fun cloudSyncPropagatesGlossaryDeletesAndEditsAcrossTwoPhones() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        repoB.insertBook(book)
        repoA.insertGlossary(com.example.data.local.GlossaryEntity(bookId = "b1", originalText = "Lin", replacementText = "Lynn"))
        repoA.insertGlossary(com.example.data.local.GlossaryEntity(bookId = "b1", originalText = "Dao", replacementText = "Path"))
        repoB.insertGlossary(com.example.data.local.GlossaryEntity(bookId = "b1", originalText = "Lin", replacementText = "Lynn"))
        repoB.insertGlossary(com.example.data.local.GlossaryEntity(bookId = "b1", originalText = "Dao", replacementText = "Path"))

        val syncA = CloudSync(context, repoA)
        val oldSnapshot = syncA.snapshot()

        // Phone A edits "Lin" -> "Lin Fan" and deletes "Dao"
        delay(5)
        val linEntry = repoA.getGlossary("b1").first { it.originalText == "Lin" }
        val daoEntry = repoA.getGlossary("b1").first { it.originalText == "Dao" }
        repoA.insertGlossary(linEntry.copy(replacementText = "Lin Fan"))
        syncA.recordGlossaryUpdate("b1", "Lin")
        repoA.deleteGlossary(daoEntry)
        syncA.recordGlossaryRemoval("b1", "Dao")

        // Merging stale snapshot back onto Phone A must keep edit and delete
        syncA.merge(oldSnapshot)
        val glossA = repoA.getGlossary("b1")
        assertEquals(1, glossA.size)
        assertEquals("Lin Fan", glossA.first().replacementText)

        // Merging Phone A's snapshot onto Phone B (with clean syncPrefs) propagates BOTH edit and delete!
        val updatedSnapshot = syncA.snapshot()
        context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        val syncB = CloudSync(context, repoB)
        syncB.merge(updatedSnapshot)
        val glossB = repoB.getGlossary("b1")
        assertEquals("Deleted glossary term must be removed on Phone B", 1, glossB.size)
        assertEquals("Edited glossary term must update on Phone B", "Lin Fan", glossB.first().replacementText)
    }

    @Test
    fun cloudSyncPreservesMarkAsUnreadAcrossPhones() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        val ch = ChapterEntity(
            id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1",
            url = "https://site/b1/1", content = "Text", hash = "h1", isRead = true, readAt = 1000L
        )
        repoA.insertBookAndChapters(book, listOf(ch))
        repoB.insertBookAndChapters(book, listOf(ch))

        val syncA = CloudSync(context, repoA)
        val oldReadSnapshot = syncA.snapshot()

        delay(5)
        repoA.updateChapterReadStatus("b1_1", false, null)
        syncA.recordChapterUnread("b1_1")

        // Merging old snapshot (where ch1 was read) must keep ch1 unread on Phone A!
        syncA.merge(oldReadSnapshot)
        assertFalse("Marked unread chapter must not flip back to read on sync", repoA.getChapter("b1_1")!!.isRead)

        // Merging Phone A's snapshot onto Phone B flips ch1 unread on Phone B too!
        val unreadSnapshot = syncA.snapshot()
        context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        val syncB = CloudSync(context, repoB)
        syncB.merge(unreadSnapshot)
        assertFalse("Mark as unread must propagate to Phone B", repoB.getChapter("b1_1")!!.isRead)
    }

    @Test
    fun cloudSyncPropagatesShelfAndTitleEditsAcrossPhones() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Original Title", "Old Author", "", null, null, null, 1, category = "Reading")
        repoA.insertBook(book)
        repoB.insertBook(book)

        val syncA = CloudSync(context, repoA)
        delay(5)
        repoA.updateBook(book.copy(title = "Edited Title", author = "New Author", category = "Completed"))
        syncA.recordBookMetaUpdate("b1")
        val updatedSnapshot = syncA.snapshot()

        context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        val syncB = CloudSync(context, repoB)
        syncB.merge(updatedSnapshot)

        val bookB = repoB.getBook("b1")!!
        assertEquals("Edited Title", bookB.title)
        assertEquals("New Author", bookB.author)
        assertEquals("Completed", bookB.category)
    }

    @Test
    fun deleteCloudDataStopsInFlightTextSyncSoNoFilesReUploadAfterDelete() = runBlocking {
        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val firstTextStarted = java.util.concurrent.CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) {
                        ex.sendResponseHeaders(404, -1)
                    } else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    val body = ex.requestBody.bufferedReader().use { it.readText() }
                    if (path.contains("/text_")) {
                        firstTextStarted.countDown()
                        Thread.sleep(150)
                    }
                    storeMap[path] = body
                    ex.sendResponseHeaders(204, -1)
                }
                "DELETE" -> {
                    val prefix = "$path/"
                    storeMap.keys.removeIf { it.startsWith(prefix) }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            // Two books with text so syncText has multiple bundles to upload
            repoA.insertBookAndChapters(
                BookEntity("b1", "https://site/b1", "Novel 1", "A", "", null, null, null, 1),
                listOf(ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b1/1", content = "Body 1", hash = "h1"))
            )
            repoA.insertBookAndChapters(
                BookEntity("b2", "https://site/b2", "Novel 2", "A", "", null, null, null, 1),
                listOf(ChapterEntity(id = "b2_1", bookId = "b2", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b2/1", content = "Body 2", hash = "h2"))
            )
            val sync = CloudSync(context, repoA)
            sync.setServiceUrl("http://127.0.0.1:${server.address.port}")
            sync.setPassword("strong-test-pass-xyz").getOrThrow()

            val uploadJob = launch(Dispatchers.IO) { sync.syncText() }
            assertTrue("syncText should start uploading", firstTextStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            sync.deleteCloudData().getOrThrow()
            uploadJob.join()

            assertTrue("No cloud files may remain or re-upload after deleteCloudData()", storeMap.isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun backupRestoreReloadsCustomSitePluginsImmediately() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        val pluginDir = File(context.filesDir, "plugins").apply { mkdirs() }
        val customJson = """
            {
              "id": "my_restored_site",
              "name": "My Restored Site",
              "baseUrl": "restored.example.com",
              "version": 1,
              "tocSelector": "a",
              "contentSelector": "div.content"
            }
        """.trimIndent()
        File(pluginDir, "my_restored_site.json").writeText(customJson)

        val backupFile = BackupRestoreManager.createLocalAutoBackup(context, repoA).getOrThrow()

        // Wipe plugins & reload PluginManager so custom plugin is gone
        pluginDir.deleteRecursively()
        val pluginManager = com.example.NovelHoarderApp.getContainer(app).pluginManager
        pluginManager.loadPlugins()
        assertFalse(pluginManager.plugins.value.any { it.id == "my_restored_site" })

        // Restoring backup must immediately reload PluginManager without app restart!
        BackupRestoreManager.restoreFullBackupZip(context, repoB, Uri.fromFile(backupFile)).getOrThrow()
        assertTrue(
            "Restored custom site plugin must appear immediately in PluginManager",
            pluginManager.plugins.value.any { it.id == "my_restored_site" && !it.isEnabled }
        )
    }

    @Test
    fun perFieldBookMetaSyncNeverLosesRenameWhenOtherPhoneMovesShelf() = runBlocking {
        // Isolate two separate SharedPreferences files (Phone A vs Phone B) via ContextWrapper.
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_meta")
        val ctxB = isolatedContext("phoneB_meta")
        ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        ctxB.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()

        val book = BookEntity("b1", "https://site/b1", "Old Title", "Author", "", null, null, null, 1, category = "Reading")
        repoA.insertBook(book)
        repoB.insertBook(book)
        val syncA = CloudSync(ctxA, repoA)
        val syncB = CloudSync(ctxB, repoB)

        // Phone A renames the novel (no manual sync hook — relies on centralized NovelRepository tracking!)
        repoA.updateBook(book.copy(title = "Renamed By Phone A"))
        delay(10)
        // Phone B moves its shelf to "Waiting" LATER (like AutoShelves does automatically)
        repoB.updateBookCategory("b1", "Waiting")

        val snapA = syncA.snapshot()
        val snapB = syncB.snapshot()
        syncA.merge(snapB)
        syncB.merge(snapA)

        // BOTH phones MUST keep BOTH the rename AND the new shelf!
        assertEquals("Renamed By Phone A", repoA.getBook("b1")!!.title)
        assertEquals("Waiting", repoA.getBook("b1")!!.category)
        assertEquals("Renamed By Phone A", repoB.getBook("b1")!!.title)
        assertEquals("Waiting", repoB.getBook("b1")!!.category)
    }

    @Test
    fun concurrentGlossaryDeletesDuringSyncAreNeverLost() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 1)
        repoA.insertBook(book)
        val terms = (1..63).map { i ->
            com.example.data.local.GlossaryEntity(bookId = "b1", originalText = "Term$i", replacementText = "Val$i")
        }
        repoA.insertGlossaries(terms)

        val syncA = CloudSync(context, repoA)
        val staleSnapshot = syncA.snapshot()
        val savedTerms = repoA.getGlossary("b1")
        assertEquals(63, savedTerms.size)

        // Stress test: delete all 63 glossary terms concurrently across threads WHILE merge() runs repeatedly!
        val mergeJob = launch(Dispatchers.IO) {
            repeat(15) {
                syncA.merge(staleSnapshot)
            }
        }
        val deleteJobs = savedTerms.map { entry ->
            launch(Dispatchers.IO) {
                repoA.deleteGlossary(entry)
            }
        }
        deleteJobs.forEach { it.join() }
        mergeJob.join()

        // Final merge with stale snapshot MUST keep all 63 deletions (0 resurrected!)
        syncA.merge(staleSnapshot)
        assertEquals("All 63 concurrent glossary deletions must survive sync", 0, repoA.getGlossary("b1").size)
    }

    @Test
    fun batchMark2000ChaptersUnreadIsFastAndSyncsCleanly() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Epic Novel", "Author", "", null, null, null, 2000)
        val chapters = (1..2000).map { n ->
            ChapterEntity(
                id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n,
                title = "Ch $n", url = "https://site/b1/$n", content = "Text $n",
                hash = "h$n", isRead = true, readAt = 1000L
            )
        }
        repoA.insertBookAndChapters(book, chapters)
        val syncA = CloudSync(context, repoA)
        val allReadSnapshot = syncA.snapshot()

        val ids = chapters.map { it.id }
        val startMs = System.currentTimeMillis()
        repoA.updateChaptersReadStatus(ids, false, null)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Marking 2,000 chapters unread must be fast O(N), took ${elapsedMs}ms", elapsedMs < 2000L)

        // Merging the old all-read snapshot must keep all 2,000 chapters unread!
        syncA.merge(allReadSnapshot)
        assertEquals(0, repoA.getChapters("b1").count { it.isRead })
    }

    @Test
    fun hideAndUnhideChaptersSyncAcrossBothPhones() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_hide")
        val ctxB = isolatedContext("phoneB_hide")
        ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        ctxB.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()

        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 2)
        val chapters = listOf(
            ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b1/1", content = "A", hash = "h1"),
            ChapterEntity(id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://site/b1/2", content = "B", hash = "h2")
        )
        repoA.insertBookAndChapters(book, chapters)
        repoB.insertBookAndChapters(book, chapters)
        val syncA = CloudSync(ctxA, repoA)
        val syncB = CloudSync(ctxB, repoB)

        // Phone A hides chapter 2 -> syncs to Phone B
        repoA.updateChapterArchiveStatus("b1_2", true)
        syncB.merge(syncA.snapshot())
        assertTrue("Hidden chapter must hide on Phone B", repoB.getChapter("b1_2")!!.isArchived)

        // Phone B unhides chapter 2 later -> syncs back to Phone A
        delay(10)
        repoB.updateChapterArchiveStatus("b1_2", false)
        syncA.merge(syncB.snapshot())
        assertFalse("Unhidden chapter must unhide on Phone A", repoA.getChapter("b1_2")!!.isArchived)
    }

    @Test
    fun paginatedDeleteSpaceCompletesAllBatches() {
        val remaining = java.util.concurrent.atomic.AtomicInteger(240)
        val deleteCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            if (ex.requestMethod == "DELETE") {
                deleteCalls.incrementAndGet()
                val left = remaining.addAndGet(-40)
                if (left > 0) {
                    val body = """{"complete":false,"deleted":40}""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(204, -1)
                }
            } else {
                ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val crypto = com.example.data.sync.SyncCrypto.fromPassword("strong-paginated-pass")
            val store = com.example.data.sync.CloudStore("http://127.0.0.1:${server.address.port}", crypto)
            store.deleteSpace()
            assertEquals(6, deleteCalls.get())
            assertEquals(0, remaining.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun secureUrlsUpgradesRemoteHttpNonDestructively() {
        assertEquals("https://legacy.example.com/ch/1", SecureUrls.toFetchUrl("http://legacy.example.com/ch/1"))
        assertEquals("https://already.example.com/ch/1", SecureUrls.toFetchUrl("https://already.example.com/ch/1"))
        assertEquals("http://127.0.0.1:8787/test", SecureUrls.toFetchUrl("http://127.0.0.1:8787/test"))
        assertEquals("local://epub/1", SecureUrls.toFetchUrl("local://epub/1"))
    }

    @Test
    fun contentLengthStaysExactAcrossWritesAndClears() = runBlocking {
        val book = BookEntity("b1", "https://site/b1", "Stats Novel", "A", "", null, null, null, 2)
        val ch1 = ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b1/1", content = "", hash = "")
        val ch2 = ChapterEntity(id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://site/b1/2", content = "Hello World", hash = "h2")
        repoA.insertBookAndChapters(book, listOf(ch1, ch2))

        var stats = repoA.getAllBookStats().first { it.bookId == "b1" }
        assertEquals(1, stats.downloadedCount)
        assertEquals(11L, stats.downloadedUnreadChars)

        repoA.setChapterText("b1_1", "Chapter One Body", "h1", 5000L)
        stats = repoA.getAllBookStats().first { it.bookId == "b1" }
        assertEquals(2, stats.downloadedCount)
        assertEquals(27L, stats.downloadedUnreadChars)

        repoA.updateChapterContent("b1_2", "Short")
        stats = repoA.getAllBookStats().first { it.bookId == "b1" }
        assertEquals(21L, stats.downloadedUnreadChars)
    }

    @Test
    fun emojiAndRareCjkChaptersDoNotLoopUploadsAcrossTenSyncRounds() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_emoji")
        val ctxB = isolatedContext("phoneB_emoji")
        ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        ctxB.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        ctxA.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctxB.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) {
                        ex.sendResponseHeaders(404, -1)
                    } else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val emojiBody = "Hero smiles 😀🔥🎉 and wins!"
            val cjkBody = "Ancient rune: 𠀀𠀁𪚥"
            val book = BookEntity("b1", "https://site/b1", "Emoji Novel 😀", "Author", "", null, null, null, 2)
            repoA.insertBookAndChapters(
                book,
                listOf(
                    ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1 😀", url = "https://site/b1/1", content = emojiBody, hash = "h1", downloadedAt = 1000L),
                    ChapterEntity(id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Ch 2 𠀀", url = "https://site/b1/2", content = cjkBody, hash = "h2", downloadedAt = 1000L)
                )
            )
            // Verify Kotlin codePointCount matches SQLite length() exactly
            assertEquals(emojiBody.codePointCount(0, emojiBody.length), repoA.getChapter("b1_1")!!.contentLength)
            assertEquals(cjkBody.codePointCount(0, cjkBody.length), repoA.getChapter("b1_2")!!.contentLength)
            assertEquals(0, repoA.fixMismatchedContentLengths())

            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }

            // Initial sync both ways
            syncA.setPassword("emoji-zero-loop-pass").getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.setPassword("emoji-zero-loop-pass").getOrThrow()
            assertEquals(2, syncB.syncText().getOrThrow())
            // One settle round so both phones share final stamps
            syncA.syncNow().getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.syncNow().getOrThrow()
            syncB.syncText().getOrThrow()

            assertEquals(emojiBody, repoB.getChapter("b1_1")!!.content)
            assertEquals(cjkBody, repoB.getChapter("b1_2")!!.content)
            assertEquals(repoA.getChapter("b1_1")!!.contentLength, repoB.getChapter("b1_1")!!.contentLength)
            assertEquals(repoA.getChapter("b1_2")!!.contentLength, repoB.getChapter("b1_2")!!.contentLength)

            // 10 full alternating sync rounds with nobody touching either phone MUST produce 0 uploads!
            val baselinePuts = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncA.syncText().getOrThrow()
                syncB.syncNow().getOrThrow()
                syncB.syncText().getOrThrow()
            }
            assertEquals(
                "Emoji/CJK chapters must produce 0 extra uploads across 10 idle sync rounds",
                0,
                putCount.get() - baselinePuts
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun localAutoArchiveDoesNotHideChaptersOnOtherPhoneOrOverrideManualUnhide() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_autoarch")
        val ctxB = isolatedContext("phoneB_autoarch")
        val ctxC = isolatedContext("phoneC_autoarch")
        listOf(ctxA, ctxB, ctxC).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val oldReadAt = System.currentTimeMillis() - 48L * 60 * 60 * 1000L
        val bookA = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 2, autoArchiveHours = 24)
        val bookB = bookA.copy(autoArchiveHours = 0)
        val chapters = listOf(
            ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b1/1", content = "A", hash = "h1", isRead = true, readAt = oldReadAt),
            ChapterEntity(id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://site/b1/2", content = "B", hash = "h2", isRead = false, readAt = null)
        )
        repoA.insertBookAndChapters(bookA, chapters)
        repoB.insertBookAndChapters(bookB, chapters)
        val syncA = CloudSync(ctxA, repoA)
        val syncB = CloudSync(ctxB, repoB)

        val dbC = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val repoC = NovelRepository(dbC.bookDao())
        val syncC = CloudSync(ctxC, repoC)

        val container = com.example.NovelHoarderApp.getContainer(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val progressA = ReadingProgressManager(app, repoA, container.tts, scope) { syncA }
            progressA.runAutoArchiveCheck()

            // Auto-archived locally on Phone A
            assertTrue("Phone A should auto-archive chapter 1 locally", repoA.getChapter("b1_1")!!.isArchived)

            // Sync Phone A -> existing Phone B (auto-archive OFF) AND fresh Phone C
            val snapA = syncA.snapshot()
            syncB.merge(snapA)
            syncC.merge(snapA)
            assertFalse("Phone B must NOT hide chapter 1 due to Phone A's auto-archive", repoB.getChapter("b1_1")!!.isArchived)
            assertFalse("Fresh Phone C must NOT hide chapter 1 due to Phone A's auto-archive", repoC.getChapter("b1_1")!!.isArchived)

            // If user manually unhides chapter 1 on Phone B, Phone A honors it and does NOT re-hide it!
            repoB.updateChapterArchiveStatus("b1_1", true)
            delay(5)
            repoB.updateChapterArchiveStatus("b1_1", false)
            syncA.merge(syncB.snapshot())
            assertFalse("Phone A should honor Phone B's manual unhide", repoA.getChapter("b1_1")!!.isArchived)

            progressA.runAutoArchiveCheck()
            assertFalse("Phone A must NOT auto-archive a manually unhidden chapter again", repoA.getChapter("b1_1")!!.isArchived)
        } finally {
            scope.cancel()
            dbC.close()
        }
    }

    @Test
    fun deletedChapterStaysDeletedAcrossTwoPhonesAndCanBeRestored() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_delch")
        val ctxB = isolatedContext("phoneB_delch")
        ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        ctxB.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()

        val book = BookEntity("b1", "https://site/b1", "Novel One", "Author", "", null, null, null, 3)
        val chapters = (1..3).map { n ->
            ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "Body $n", hash = "h$n")
        }
        repoA.insertBookAndChapters(book, chapters)
        repoB.insertBookAndChapters(book, chapters)
        val syncA = CloudSync(ctxA, repoA)
        val syncB = CloudSync(ctxB, repoB)

        // 1. Phone A permanently deletes chapter 2; Phone B still has it and merges first!
        repoA.deleteChapter("b1_2")
        assertNull(repoA.getChapter("b1_2"))

        // Even when Phone A receives Phone B's older snapshot containing ch 2, ch 2 stays deleted!
        syncA.merge(syncB.snapshot())
        assertNull("Permanently deleted chapter must NOT come back on Phone A", repoA.getChapter("b1_2"))

        // When Phone B receives Phone A's snapshot, ch 2 is removed from Phone B's live list too!
        syncB.merge(syncA.snapshot())
        assertEquals(listOf("b1_1", "b1_3"), repoB.getChapters("b1").map { it.id })
        assertTrue(repoB.getChapter("b1_2")!!.isDeleted)

        // Round-trip again: ch 2 never resurrects on either phone!
        syncA.merge(syncB.snapshot())
        assertNull(repoA.getChapter("b1_2"))
        assertEquals(listOf("b1_1", "b1_3"), repoB.getChapters("b1").map { it.id })

        // 2. Soft-delete chapter 3 on Phone A -> syncs to Phone B -> restore on Phone A -> restores on Phone B!
        repoA.softDeleteChapter("b1_3")
        syncB.merge(syncA.snapshot())
        assertTrue("Soft-deleted chapter 3 should be trashed on Phone B", repoB.getChapter("b1_3")!!.isDeleted)

        delay(10)
        repoA.restoreChapter("b1_3")
        syncB.merge(syncA.snapshot())
        assertFalse("Restored chapter 3 should be live again on Phone B", repoB.getChapter("b1_3")!!.isDeleted)
    }

    @Test
    fun backupRestoreBringsBackDeletedChaptersAndSurvivesSync() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_bak_ch")
        val ctxB = isolatedContext("phoneB_bak_ch")
        ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        ctxB.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()

        val book = BookEntity("b1", "https://site/b1", "Backup Novel", "Author", "", null, null, null, 3)
        val chapters = (1..3).map { n ->
            ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "Chapter body $n", hash = "h$n")
        }
        repoA.insertBookAndChapters(book, chapters)
        repoB.insertBookAndChapters(book, chapters)
        val syncA = CloudSync(ctxA, repoA)
        val syncB = CloudSync(ctxB, repoB)

        // Take a full ZIP backup BEFORE deleting chapters 2 and 3
        val backupFile = BackupRestoreManager.createLocalAutoBackup(ctxA, repoA).getOrThrow()

        // Delete chapters 2 (permanently) and 3 (soft-delete), and sync those deletions to Phone B
        repoA.deleteChapter("b1_2")
        repoA.softDeleteChapter("b1_3")
        syncB.merge(syncA.snapshot())
        assertEquals(listOf("b1_1"), repoA.getChapters("b1").map { it.id })
        assertEquals(listOf("b1_1"), repoB.getChapters("b1").map { it.id })

        // Restore the backup on Phone A -> chapters 2 and 3 MUST return AND survive the next sync on BOTH phones!
        delay(10)
        BackupRestoreManager.restoreFullBackupZip(ctxA, repoA, Uri.fromFile(backupFile)).getOrThrow()
        assertEquals(listOf("b1_1", "b1_2", "b1_3"), repoA.getChapters("b1").map { it.id })

        // Sync with Phone B (which still held the old deletion tombstones)
        syncA.merge(syncB.snapshot())
        assertEquals("Restored chapters must survive sync on Phone A", listOf("b1_1", "b1_2", "b1_3"), repoA.getChapters("b1").map { it.id })
        syncB.merge(syncA.snapshot())
        assertEquals("Restored chapters must also revive on Phone B", listOf("b1_1", "b1_2", "b1_3"), repoB.getChapters("b1").map { it.id })
    }

    @Test
    fun editedChapterTextFindAndReplaceAndRenamedChaptersSyncWithZeroUploadLoop() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_edit")
        val ctxB = isolatedContext("phoneB_edit")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val book = BookEntity("b1", "https://site/b1", "Edit Novel", "Author", "", null, null, null, 2)
            repoA.insertBookAndChapters(
                book,
                listOf(
                    ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b1/1", content = "Old cat prose.", hash = ContentHash.of("Old cat prose."), downloadedAt = 1000L),
                    ChapterEntity(id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://site/b1/2", content = "Second chapter.", hash = ContentHash.of("Second chapter."), downloadedAt = 1000L)
                )
            )
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }

            // Initial two-phone sync
            syncA.setPassword("edit-sync-test-pass").getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.setPassword("edit-sync-test-pass").getOrThrow()
            syncB.syncText().getOrThrow()
            assertEquals("Old cat prose.", repoB.getChapter("b1_1")!!.content)

            // 1. Edit chapter 1 text (same-length edit too, like Find & Replace "cat" -> "dog") AND rename chapter 2 on Phone A
            repoA.updateChapterContent("b1_1", "Old dog prose.")
            repoA.updateChapterTitle("b1_2", "Chapter 2: The Awakening")

            // Sync A -> B
            syncA.syncNow().getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.syncNow().getOrThrow()
            syncB.syncText().getOrThrow()

            // Phone B MUST have both the edited text AND the renamed title!
            assertEquals("Edited chapter text must sync to Phone B", "Old dog prose.", repoB.getChapter("b1_1")!!.content)
            assertEquals("Renamed chapter title must sync to Phone B", "Chapter 2: The Awakening", repoB.getChapter("b1_2")!!.title)

            // 10 idle alternating sync rounds MUST produce 0 uploads!
            val baselinePuts = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncA.syncText().getOrThrow()
                syncB.syncNow().getOrThrow()
                syncB.syncText().getOrThrow()
            }
            assertEquals("Edited/renamed chapters must produce 0 uploads across 10 idle rounds", 0, putCount.get() - baselinePuts)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun spaceSaverOnOnePhoneProducesZeroUploadLoopsAndPreservesOtherPhonesChapters() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_ss")
        val ctxB = isolatedContext("phoneB_ss")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val book = BookEntity("b1", "https://site/b1", "Space Saver Novel", "Author", "", null, null, null, 2)
            repoA.insertBookAndChapters(
                book,
                listOf(
                    ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://site/b1/1", content = "Chapter 1 text", hash = ContentHash.of("Chapter 1 text"), isRead = true, readAt = 1000L, downloadedAt = 1000L),
                    ChapterEntity(id = "b1_2", bookId = "b1", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://site/b1/2", content = "Chapter 2 text", hash = ContentHash.of("Chapter 2 text"), isRead = false, downloadedAt = 1000L)
                )
            )
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }

            // Initial two-phone sync
            syncA.setPassword("space-saver-zero-loop").getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.setPassword("space-saver-zero-loop").getOrThrow()
            syncB.syncText().getOrThrow()
            syncA.syncNow().getOrThrow(); syncA.syncText().getOrThrow()
            syncB.syncNow().getOrThrow(); syncB.syncText().getOrThrow()

            // Space Saver runs on Phone A ONLY (clears read chapter 1 on Phone A)
            assertEquals(1, repoA.pruneOldReadChapters(0))
            assertEquals("", repoA.getChapter("b1_1")!!.content)

            // 10 alternating sync rounds MUST produce 0 uploads AND keep Space Saver respected on A + text intact on B!
            val baselinePuts = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncA.syncText().getOrThrow()
                syncB.syncNow().getOrThrow()
                syncB.syncText().getOrThrow()
            }
            assertEquals("Space Saver on one phone must produce 0 uploads across 10 rounds", 0, putCount.get() - baselinePuts)
            assertEquals("Phone A should keep chapter 1 cleared", "", repoA.getChapter("b1_1")!!.content)
            assertEquals("Phone B must keep chapter 1 intact", "Chapter 1 text", repoB.getChapter("b1_1")!!.content)

            // Even if Phone A later downloads a new chapter 3 in the same bucket, it merges without dropping ch 1!
            repoA.insertChapter(
                ChapterEntity(id = "b1_3", bookId = "b1", chapterId = "3", chapterNumber = 3, title = "Ch 3", url = "https://site/b1/3", content = "Chapter 3 text", hash = ContentHash.of("Chapter 3 text"), downloadedAt = 2000L)
            )
            syncA.syncNow().getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.syncNow().getOrThrow()
            syncB.syncText().getOrThrow()
            assertEquals("Chapter 3 text", repoB.getChapter("b1_3")!!.content)
            assertEquals("Chapter 1 text", repoB.getChapter("b1_1")!!.content)

            val afterNewChPuts = putCount.get()
            repeat(5) {
                syncA.syncNow().getOrThrow(); syncA.syncText().getOrThrow()
                syncB.syncNow().getOrThrow(); syncB.syncText().getOrThrow()
            }
            assertEquals("After downloading ch 3 on Space-Saved phone, 5 idle rounds must produce 0 uploads", 0, putCount.get() - afterNewChPuts)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun autoArchiveCheckWith2000UnhiddenChaptersIsFastLinearTime() = runBlocking {
        val ctxA = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("phoneA_fastarch_$name", mode)
        }
        ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()

        val oldReadAt = System.currentTimeMillis() - 48L * 60 * 60 * 1000L
        val book = BookEntity("b1", "https://site/b1", "Mega Novel", "Author", "", null, null, null, 2000, autoArchiveHours = 24)
        val chapters = (1..2000).map { n ->
            ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "x", hash = "h$n", isRead = true, readAt = oldReadAt)
        }
        repoA.insertBookAndChapters(book, chapters)
        val syncA = CloudSync(ctxA, repoA)
        // Manually un-hide all 2,000 chapters
        repoA.updateChaptersArchiveStatus(chapters.map { it.id }, false)

        val container = com.example.NovelHoarderApp.getContainer(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val progressA = ReadingProgressManager(app, repoA, container.tts, scope) { syncA }
            val startMs = System.currentTimeMillis()
            progressA.runAutoArchiveCheck()
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Auto-archive check over 2,000 unhidden chapters must be fast O(N), took ${elapsedMs}ms", elapsedMs < 500L)
            assertEquals("None of the 2,000 manually unhidden chapters should be re-archived", 0, repoA.getChapters("b1").count { it.isArchived })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun spaceSaverBeforeFirstUploadStillDeliversAllRemainingChaptersToOtherPhone() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_ss_early")
        val ctxB = isolatedContext("phoneB_ss_early")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("cloud_sync_space_saver", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }

            // Book already synced once with 1 initial chapter so prior sync history exists
            val book = BookEntity("b1", "https://site/b1", "Early Prune Novel", "Author", "", null, null, null, 15)
            repoA.insertBookAndChapters(
                book,
                listOf(ChapterEntity(id = "b1_0", bookId = "b1", chapterId = "0", chapterNumber = 0, title = "Prologue", url = "https://site/b1/0", content = "Prologue text", hash = ContentHash.of("Prologue text"), downloadedAt = 1000L))
            )
            syncA.setPassword("early-space-saver-pass").getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.setPassword("early-space-saver-pass").getOrThrow()
            syncB.syncText().getOrThrow()

            // Download 15 more chapters on Phone A; mark chapter 1 read and let Space Saver clean it BEFORE syncText() runs!
            val batch = (1..15).map { n ->
                ChapterEntity(
                    id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n,
                    title = "Ch $n", url = "https://site/b1/$n", content = "Body of chapter $n",
                    hash = ContentHash.of("Body of chapter $n"), isRead = n == 1, readAt = if (n == 1) 2000L else null, downloadedAt = 2000L
                )
            }
            repoA.insertChapters(batch)
            assertEquals(1, repoA.pruneOldReadChapters(0))
            assertEquals("", repoA.getChapter("b1_1")!!.content)

            // Now sync A -> B: ALL 14 remaining downloaded chapters MUST arrive on Phone B!
            syncA.syncNow().getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.syncNow().getOrThrow()
            assertEquals(14, syncB.syncText().getOrThrow())
            for (n in 2..15) {
                assertEquals("Body of chapter $n", repoB.getChapter("b1_$n")!!.content)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun spaceSaverThenNovelGrowth40To60DeliversAllChaptersToNewPhone() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_ss_grow")
        val ctxC = isolatedContext("phoneC_ss_grow")
        listOf(ctxA, ctxC).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("cloud_sync_space_saver", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val book = BookEntity("b1", "https://site/b1", "Growing Novel", "Author", "", null, null, null, 40)
            val first40 = (1..40).map { n ->
                ChapterEntity(
                    id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n,
                    title = "Ch $n", url = "https://site/b1/$n", content = "Chapter $n body",
                    hash = ContentHash.of("Chapter $n body"), isRead = n <= 10, readAt = if (n <= 10) 1000L else null, downloadedAt = 1000L
                )
            }
            repoA.insertBookAndChapters(book, first40)
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            syncA.setPassword("grow-40-to-60-pass").getOrThrow()
            syncA.syncText().getOrThrow()

            // Space Saver cleans the 10 read chapters on Phone A
            assertEquals(10, repoA.pruneOldReadChapters(0))

            // Novel grows from 40 -> 60 chapters (crossing the 50-chapter bundle boundary!)
            val next20 = (41..60).map { n ->
                ChapterEntity(
                    id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n,
                    title = "Ch $n", url = "https://site/b1/$n", content = "Chapter $n body",
                    hash = ContentHash.of("Chapter $n body"), isRead = false, downloadedAt = 2000L
                )
            }
            repoA.insertChapters(next20)
            syncA.syncNow().getOrThrow()
            syncA.syncText().getOrThrow()

            // Brand-new Phone C joins -> MUST receive ALL 50 unread chapters (and even the 10 cloud-stored ones!)
            val syncC = CloudSync(ctxC, repoB).apply { setServiceUrl(url) }
            syncC.setPassword("grow-40-to-60-pass").getOrThrow()
            val filled = syncC.syncText().getOrThrow()
            assertEquals("Fresh Phone C must receive all 60 chapters", 60, filled)
            for (n in 11..60) {
                assertEquals("Chapter $n body", repoB.getChapter("b1_$n")!!.content)
            }
            // Also verify cloud_sync prefs stayed tiny (zero ctext_* keys!)
            val syncPrefsMap = ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).all
            assertTrue("cloud_sync must not contain bloated ctext_* keys", syncPrefsMap.keys.none { it.startsWith("ctext_") })
            assertFalse("cloud_sync must not store Space Saver map", syncPrefsMap.containsKey("local_space_saved_at"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyUntimestampedChapterRenameSurvivesUpgradeWithoutUploadLoop() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_legacy_ren")
        val ctxB = isolatedContext("phoneB_legacy_ren")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val book = BookEntity("b1", "https://site/b1", "Legacy Rename Novel", "Author", "", null, null, null, 1)
            // Pre-117 state: Phone A renamed "C1" -> "Beginning" BEFORE title timestamps existed (both have titleAt=0)
            repoA.insertBookAndChapters(book, listOf(ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "Beginning", url = "https://site/b1/1", content = "Text", hash = "h1")))
            repoB.insertBookAndChapters(book, listOf(ChapterEntity(id = "b1_1", bookId = "b1", chapterId = "1", chapterNumber = 1, title = "C1", url = "https://site/b1/1", content = "Text", hash = "h1")))

            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncA.setPassword("legacy-rename-pass").getOrThrow()
            syncB.setPassword("legacy-rename-pass").getOrThrow()
            syncA.syncNow().getOrThrow()
            syncB.syncNow().getOrThrow()

            // Phone A's pre-117 rename "Beginning" MUST NOT be overwritten by alphabetically-later "C1"!
            assertEquals("Beginning", repoA.getChapter("b1_1")!!.title)

            // And 10 quiet rounds MUST produce 0 uploads!
            val baseline = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncB.syncNow().getOrThrow()
            }
            assertEquals("Legacy un-timestamped title difference must not ping-pong uploads", 0, putCount.get() - baseline)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun movingChaptersAndInsertingInMiddleSyncOrderCleanlyWithZeroUploadLoop() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_order")
        val ctxB = isolatedContext("phoneB_order")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val book = BookEntity("b1", "https://site/b1", "Order Novel", "Author", "", null, null, null, 3)
            val chapters = (1..3).map { n ->
                ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "Text $n", hash = "h$n")
            }
            repoA.insertBookAndChapters(book, chapters)
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncA.setPassword("order-sync-pass").getOrThrow()
            syncB.setPassword("order-sync-pass").getOrThrow()

            // 1. Move chapter 3 up (swaps with chapter 2) -> order becomes [b1_1, b1_3, b1_2]
            repoA.moveChapterUp("b1", "b1_3")
            syncA.syncNow().getOrThrow()
            syncB.syncNow().getOrThrow()
            assertEquals(listOf("b1_1", "b1_3", "b1_2"), repoB.getChapters("b1").map { it.id })
            assertEquals(listOf(1, 2, 3), repoB.getChapters("b1").map { it.chapterNumber })

            val putsAfterMove = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncB.syncNow().getOrThrow()
            }
            assertEquals("Moved chapters must produce 0 uploads across 10 quiet rounds", 0, putCount.get() - putsAfterMove)

            // 2. Insert a brand-new chapter in the middle at position 2!
            delay(5)
            repoA.insertChapterAt(
                ChapterEntity(id = "b1_mid", bookId = "b1", chapterId = "mid", chapterNumber = 2, title = "Interlude", url = "local://mid", content = "Interlude text", hash = ContentHash.of("Interlude text"))
            )
            syncA.syncNow().getOrThrow()
            syncB.syncNow().getOrThrow()
            val bChapters = repoB.getChapters("b1")
            assertEquals(listOf("b1_1", "b1_mid", "b1_3", "b1_2"), bChapters.map { it.id })
            assertEquals("No duplicate chapter numbers allowed", listOf(1, 2, 3, 4), bChapters.map { it.chapterNumber })

            val putsAfterInsert = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncB.syncNow().getOrThrow()
            }
            assertEquals("Middle insert must produce 0 uploads across 10 quiet rounds", 0, putCount.get() - putsAfterInsert)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cloudStoreDistinguishesServerLockForbiddenFromWrongPassword() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        var bodyText = "forbidden"
        server.createContext("/") { ex ->
            val b = bodyText.toByteArray()
            ex.sendResponseHeaders(403, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.start()
        try {
            val crypto = com.example.data.sync.SyncCrypto.fromPassword("brand-new-password-1234")
            val store = com.example.data.sync.CloudStore("http://127.0.0.1:${server.address.port}", crypto)

            bodyText = "forbidden"
            val lockedErr = runCatching { store.read("manifest.json") }.exceptionOrNull()
            assertTrue("Expected SpaceLockedException for 403 forbidden, got $lockedErr", lockedErr is com.example.data.sync.CloudStore.SpaceLockedException)
            assertTrue("Message must include the new Space ID", lockedErr!!.message!!.contains(crypto.space))

            bodyText = "wrong password"
            val wrongErr = runCatching { store.read("manifest.json") }.exceptionOrNull()
            assertTrue("Expected WrongPasswordException for 403 wrong password, got $wrongErr", wrongErr is com.example.data.sync.CloudStore.WrongPasswordException)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun syncTextBeforeSyncNowStillDeliversNewChaptersAfterMetadataArrives() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_pretext")
        val ctxB = isolatedContext("phoneB_pretext")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("cloud_sync_space_saver", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val book = BookEntity("b1", "https://site/b1", "Pre-Text Novel", "Author", "", null, null, null, 10)
            val first10 = (1..10).map { n ->
                ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "Body $n", hash = ContentHash.of("Body $n"), downloadedAt = 1000L)
            }
            repoA.insertBookAndChapters(book, first10)
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncA.setPassword("pretext-order-pass").getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.setPassword("pretext-order-pass").getOrThrow()
            assertEquals(10, syncB.syncText().getOrThrow())

            // Phone A adds chapters 11..20 (still inside bundle 0) and uploads metadata + text.
            val next10 = (11..20).map { n ->
                ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "Body $n", hash = ContentHash.of("Body $n"), downloadedAt = 2000L)
            }
            repoA.insertChapters(next10)
            syncA.syncNow().getOrThrow()
            syncA.syncText().getOrThrow()

            // Phone B runs syncText() BEFORE syncNow() (chapters 11..20 don't exist locally yet!).
            assertEquals(0, syncB.syncText().getOrThrow())

            // Now Phone B runs syncNow() (inserts blank 11..20) and syncText() -> MUST receive all 10!
            syncB.syncNow().getOrThrow()
            assertEquals(10, syncB.syncText().getOrThrow())
            for (n in 11..20) {
                assertEquals("Body $n", repoB.getChapter("b1_$n")!!.content)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun concurrentMiddleInsertsOnBothPhonesHaveNoDuplicateNumbersAndZeroUploadLoop() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_cmid")
        val ctxB = isolatedContext("phoneB_cmid")
        listOf(ctxA, ctxB).forEach {
            it.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
            it.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val book = BookEntity("b1", "https://site/b1", "Concurrent Insert Novel", "Author", "", null, null, null, 3)
            val chapters = (1..3).map { n ->
                ChapterEntity(id = "b1_$n", bookId = "b1", chapterId = "$n", chapterNumber = n, title = "Ch $n", url = "https://site/b1/$n", content = "Text $n", hash = "h$n")
            }
            repoA.insertBookAndChapters(book, chapters)
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncA.setPassword("concurrent-mid-pass").getOrThrow()
            syncB.setPassword("concurrent-mid-pass").getOrThrow()

            // Offline on BOTH phones: each inserts a different chapter at position 2!
            repoA.insertChapterAt(
                ChapterEntity(id = "b1_midA", bookId = "b1", chapterId = "midA", chapterNumber = 2, title = "Mid A", url = "local://midA", content = "A", hash = "ha")
            )
            delay(5)
            repoB.insertChapterAt(
                ChapterEntity(id = "b1_midB", bookId = "b1", chapterId = "midB", chapterNumber = 2, title = "Mid B", url = "local://midB", content = "B", hash = "hb")
            )

            // Phone A syncs first, then Phone B, then Phone A & B converge
            syncA.syncNow().getOrThrow()
            syncB.syncNow().getOrThrow()
            syncA.syncNow().getOrThrow()
            syncB.syncNow().getOrThrow()

            val aChs = repoA.getChapters("b1")
            val bChs = repoB.getChapters("b1")
            assertEquals(5, aChs.size)
            assertEquals(5, bChs.size)
            assertEquals("Phone A must have strictly unique chapter numbers", 5, aChs.map { it.chapterNumber }.toSet().size)
            assertEquals("Phone B must have strictly unique chapter numbers", 5, bChs.map { it.chapterNumber }.toSet().size)
            assertEquals("Both phones must converge to identical chapter order", aChs.map { it.id to it.chapterNumber }, bChs.map { it.id to it.chapterNumber })

            val baseline = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncB.syncNow().getOrThrow()
            }
            assertEquals("Converged concurrent middle inserts must produce 0 uploads", 0, putCount.get() - baseline)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun idleTextSyncOn40LargeNovelsDownloadsUnder10KBWithSingleGet() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_40idle")
        listOf("cloud_sync", "cloud_sync_space_saver", "cloud_sync_edits", "novel_hoarder_prefs").forEach {
            ctxA.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val getCount = java.util.concurrent.atomic.AtomicInteger(0)
        val getBytes = java.util.concurrent.atomic.AtomicLong(0L)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    getCount.incrementAndGet()
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        getBytes.addAndGet(b.size.toLong())
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                "DELETE" -> ex.sendResponseHeaders(204, -1)
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            // Seed 40 novels with chapters on Phone A
            for (b in 1..40) {
                val book = BookEntity("b_$b", "https://site/b_$b", "Novel $b", "Author", "", null, null, null, 2)
                val chs = (1..2).map { n ->
                    ChapterEntity("b_${b}_$n", "b_$b", "$n", n, "Ch $n", "https://site/b_$b/$n", "Body $b-$n", hash = ContentHash.of("Body $b-$n"), downloadedAt = 1000L)
                }
                repoA.insertBookAndChapters(book, chs)
            }
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            syncA.setPassword("forty-novels-idle-pass").getOrThrow()
            syncA.syncText().getOrThrow()

            // Simulate large ~150 KB text_idx_* files per novel (~6 MB total across 40 novels)
            // already sitting on the server; idle sync must NOT fetch any of them!
            val getsBefore = getCount.get()
            val bytesBefore = getBytes.get()
            assertEquals(0, syncA.syncText().getOrThrow())
            val idleGets = getCount.get() - getsBefore
            val idleBytes = getBytes.get() - bytesBefore
            assertEquals("Idle sync across 40 novels must make exactly 1 GET (text_manifest.json)", 1, idleGets)
            assertTrue("Idle sync across 40 novels must download < 10 KB, got $idleBytes bytes", idleBytes < 10_000L)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun bigLibrary300NovelsResumesAcross240PerMinuteRateLimitAndIdlesWith1Request() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_300")
        listOf("cloud_sync", "cloud_sync_space_saver", "cloud_sync_edits", "novel_hoarder_prefs").forEach {
            ctxA.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val reqsInWindow = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            if (reqsInWindow.incrementAndGet() > 240) {
                val msg = "rate limit exceeded".toByteArray()
                ex.responseHeaders.add("Retry-After", "60")
                ex.sendResponseHeaders(429, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
                return@createContext
            }
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                "DELETE" -> ex.sendResponseHeaders(204, -1)
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            // Seed 300 novels (each with 1 downloaded chapter)
            for (b in 1..300) {
                val book = BookEntity("n_$b", "https://site/n_$b", "BigLib Novel $b", "Author", "", null, null, null, 1)
                val ch = ChapterEntity("n_${b}_1", "n_$b", "1", 1, "Ch 1", "https://site/n_$b/1", "Text $b", hash = ContentHash.of("Text $b"), downloadedAt = 1000L)
                repoA.insertBookAndChapters(book, listOf(ch))
            }
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            // Initialize password directly without consuming 300 book_*.json metadata puts in this window
            val crypto = com.example.data.sync.SyncCrypto.fromPassword("three-hundred-novels-pass")
            ctxA.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().putString("cloud_crypto", crypto.export()).commit()

            // Repeatedly call syncText(), resetting the 1-minute 240-req server window each time it pauses with 429.
            var attempts = 0
            var finished = false
            while (attempts < 10 && !finished) {
                attempts++
                reqsInWindow.set(0)
                val res = syncA.syncText()
                if (res.isSuccess) {
                    finished = true
                } else {
                    assertTrue(
                        "Expected RateLimitException on 240-req cap, got ${res.exceptionOrNull()}",
                        res.exceptionOrNull() is com.example.data.sync.CloudStore.RateLimitException
                    )
                }
            }
            assertTrue("300-novel library must finish syncing across rate-limit windows (took $attempts tries)", finished)
            assertTrue("Should complete in <= 6 windows instead of getting stuck forever (took $attempts)", attempts <= 6)

            // Now run 3 idle syncs across all 300 novels in ONE window -> must make only 3 requests total!
            reqsInWindow.set(0)
            repeat(3) { syncA.syncText().getOrThrow() }
            assertEquals("3 idle syncs across 300 novels must take exactly 3 GETs total", 3, reqsInWindow.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyPre118TextBundlesAreDeletedAfterCleanV2SyncAndNotBefore() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_legclean")
        val ctxB = isolatedContext("phoneB_legclean")
        listOf(ctxA, ctxB).forEach { c ->
            listOf("cloud_sync", "cloud_sync_space_saver", "cloud_sync_edits", "novel_hoarder_prefs").forEach {
                c.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val legacyKeyRe = Regex("^text_[0-9a-f]{16}_\\d+(?:_\\d+)?\\.json$")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.query.orEmpty()
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                "DELETE" -> {
                    if (query.contains("legacyText=1")) {
                        val prefix = "$path/"
                        var removed = 0
                        for (k in storeMap.keys.toList()) {
                            if (k.startsWith(prefix)) {
                                val item = k.removePrefix(prefix)
                                if (legacyKeyRe.matches(item)) {
                                    storeMap.remove(k)
                                    removed++
                                }
                            }
                        }
                        val resp = """{"complete":true,"deleted":$removed}""".toByteArray()
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.use { it.write(resp) }
                    } else {
                        ex.sendResponseHeaders(204, -1)
                    }
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val crypto = com.example.data.sync.SyncCrypto.fromPassword("legacy-cleanup-pass")
            // Seed orphaned pre-118 legacy chapter text files on the server
            val legacy1 = "/v1/${crypto.space}/text_0123456789abcdef_1_0.json"
            val legacy2 = "/v1/${crypto.space}/text_fedcba9876543210_0.json"
            storeMap[legacy1] = "old-bundle-1"
            storeMap[legacy2] = "old-bundle-2"

            // Phone B (empty library, before v2 exists) MUST NOT delete Phone A's legacy files!
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncB.setPassword("legacy-cleanup-pass").getOrThrow()
            syncB.syncText().getOrThrow()
            assertTrue("Empty phone before v2 upload must not delete legacy bundles", storeMap.containsKey(legacy1))

            // Phone A uploads v2 text -> text_manifest.json now exists -> legacy bundles MUST be cleaned up!
            val book = BookEntity("b1", "https://site/b1", "Migrated Novel", "Author", "", null, null, null, 1)
            val ch = ChapterEntity("b1_1", "b1", "1", 1, "Ch 1", "https://site/b1/1", "Fresh v2 text", hash = ContentHash.of("Fresh v2 text"), downloadedAt = 1000L)
            repoA.insertBookAndChapters(book, listOf(ch))
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            syncA.setPassword("legacy-cleanup-pass").getOrThrow()
            syncA.syncText().getOrThrow()

            assertFalse("Legacy pre-118 bundle 1 must be removed after clean v2 sync", storeMap.containsKey(legacy1))
            assertFalse("Legacy pre-118 bundle 2 must be removed after clean v2 sync", storeMap.containsKey(legacy2))
            assertTrue("v2 text_manifest.json must be preserved", storeMap.containsKey("/v1/${crypto.space}/${com.example.data.sync.ChapterTextSync.MANIFEST_NAME}"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun manualChapterEditBeatsLaterWebsiteDownloadOnOtherPhone() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_editwin")
        val ctxB = isolatedContext("phoneB_editwin")
        listOf(ctxA, ctxB).forEach { c ->
            listOf("cloud_sync", "cloud_sync_space_saver", "cloud_sync_edits", "novel_hoarder_prefs").forEach {
                c.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                "DELETE" -> ex.sendResponseHeaders(204, -1)
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val book = BookEntity("b1", "https://site/b1", "Edited Novel", "Author", "", null, null, null, 1)
            val rawText = "Raw machine translated text from website"
            val editedText = "Hand-polished text fixed by the user"
            repoA.insertBookAndChapters(book, listOf(ChapterEntity("b1_1", "b1", "1", 1, "Ch 1", "https://site/b1/1", rawText, hash = ContentHash.of(rawText), downloadedAt = 1000L)))

            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncA.setPassword("edit-beats-scrape-pass").getOrThrow()
            syncB.setPassword("edit-beats-scrape-pass").getOrThrow()

            // Phone A manually edits the chapter (at T = now)
            repoA.updateChapterContent("b1_1", editedText)
            val editTime = repoA.getChapter("b1_1")!!.downloadedAt

            // Phone B downloads the raw version from the website MUCH LATER (T = editTime + 60_000) and syncs FIRST!
            repoB.insertChapter(
                ChapterEntity("b1_1", "b1", "1", 1, "Ch 1", "https://site/b1/1", rawText, hash = ContentHash.of(rawText), downloadedAt = editTime + 60_000L)
            )
            syncB.syncText().getOrThrow()
            syncA.syncText().getOrThrow()
            syncB.syncText().getOrThrow()

            assertEquals("Phone A's manual edit must survive Phone B's later website download", editedText, repoA.getChapter("b1_1")!!.content)
            assertEquals("Phone B must adopt Phone A's manual edit over its later website download", editedText, repoB.getChapter("b1_1")!!.content)

            val baseline = putCount.get()
            repeat(5) {
                syncA.syncText().getOrThrow()
                syncB.syncText().getOrThrow()
            }
            assertEquals("Zero uploads after manual edit converges", 0, putCount.get() - baseline)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun addingChapterOnOnePhoneWhileMovingChapterOnOtherKeepsNewChapterAtPosition2() = runBlocking {
        fun isolatedContext(prefix: String): Context = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${prefix}_$name", mode)
        }
        val ctxA = isolatedContext("phoneA_insmove")
        val ctxB = isolatedContext("phoneB_insmove")
        listOf(ctxA, ctxB).forEach { c ->
            listOf("cloud_sync", "cloud_sync_space_saver", "cloud_sync_edits", "novel_hoarder_prefs").forEach {
                c.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }

        val storeMap = java.util.concurrent.ConcurrentHashMap<String, String>()
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod) {
                "GET" -> {
                    val v = storeMap[path]
                    if (v == null) ex.sendResponseHeaders(404, -1)
                    else {
                        val b = v.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storeMap[path] = ex.requestBody.bufferedReader().use { it.readText() }
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val book = BookEntity("b1", "https://site/b1", "Insert+Move Novel", "Author", "", null, null, null, 3)
            val chapters = (1..3).map { n ->
                ChapterEntity("b1_$n", "b1", "$n", n, "Ch $n", "https://site/b1/$n", "Text $n", hash = "h$n")
            }
            repoA.insertBookAndChapters(book, chapters)
            val url = "http://127.0.0.1:${server.address.port}"
            val syncA = CloudSync(ctxA, repoA).apply { setServiceUrl(url) }
            val syncB = CloudSync(ctxB, repoB).apply { setServiceUrl(url) }
            syncA.setPassword("insert-plus-move-pass").getOrThrow()
            syncB.setPassword("insert-plus-move-pass").getOrThrow()

            // Offline: Phone A inserts a new chapter at position 2; Phone B moves chapter 3 up (newer timestamp!)
            repoA.insertChapterAt(
                ChapterEntity("b1_new2", "b1", "new2", 2, "Extra Ch 2", "local://new2", "Extra", hash = "he")
            )
            delay(5)
            repoB.moveChapterUp("b1", "b1_3")

            // Phone B syncs first (so Phone A receives a newer remote chapterOrder!), then A, then B
            syncB.syncNow().getOrThrow()
            syncA.syncNow().getOrThrow()
            syncB.syncNow().getOrThrow()

            val expectedOrder = listOf("b1_1", "b1_new2", "b1_3", "b1_2")
            assertEquals("New chapter 2 must stay at position 2 on Phone A (not last!)", expectedOrder, repoA.getChapters("b1").map { it.id })
            assertEquals("New chapter 2 must stay at position 2 on Phone B (not last!)", expectedOrder, repoB.getChapters("b1").map { it.id })
            assertEquals(listOf(1, 2, 3, 4), repoA.getChapters("b1").map { it.chapterNumber })
            assertEquals(listOf(1, 2, 3, 4), repoB.getChapters("b1").map { it.chapterNumber })

            val baseline = putCount.get()
            repeat(10) {
                syncA.syncNow().getOrThrow()
                syncB.syncNow().getOrThrow()
            }
            assertEquals("Zero upload loop after insert+move converges", 0, putCount.get() - baseline)
        } finally {
            server.stop(0)
        }
    }
}




