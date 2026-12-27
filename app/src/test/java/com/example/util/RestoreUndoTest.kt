package com.example.util

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.data.local.ReadingSessionEntity
import com.example.data.local.TextReplacementRuleEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RestoreUndoTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbs = mutableListOf<AppDatabase>()
    private val prefs get() = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
    private val covers = File(context.filesDir, "covers").apply { mkdirs() }

    private fun library() = NovelRepository(
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build().also { dbs += it }.bookDao()
    )

    @After fun close() = dbs.forEach { it.close() }

    private fun book(id: String, place: Int, updatedAt: Long, title: String = "Book") = BookEntity(
        id, "https://site/$id", title, "A", "", null, null, "${id}_$place", 60, updatedAt = updatedAt, lastReadChapterNumber = place
    )

    private fun ch(book: String, n: Int, text: String, at: Long, read: Boolean) = ChapterEntity(
        "${book}_$n", book, "$n", n, "Chapter $n", "https://site/$book/$n", text, hash = ContentHash.of(text),
        isRead = read, readAt = if (read) at else null, downloadedAt = at
    )

    /** A backup further along than the phone: place 50, newer text, everything read, and extras of every kind. */
    private suspend fun backupFromAnotherTime(): File {
        val other = library()
        val cover = File(covers, "theirs.jpg").apply { writeText("their cover") }
        other.insertBookAndChapters(
            book("m", 50, 2000, "Backup name").copy(coverLocalPath = cover.path),
            listOf(ch("m", 1, "backup text", 2000, true), ch("m", 2, "two", 1, true), ch("m", 3, "three", 1, true), ch("m", 4, "new", 1, true))
        )
        other.insertBookAndChapters(book("extra", 1, 2000), listOf(ch("extra", 1, "e", 1, true)))
        other.insertBookmarks(listOf(
            BookmarkEntity("bm_new", "m", "m_1", 0, "t", "n", 5), BookmarkEntity("bm_mine", "m", "m_2", 0, "t", "backup note", 5)
        ))
        other.insertGlossaries(listOf(GlossaryEntity(0, "m", "sect", "Backup Sect")))
        other.insertReplacementRules(listOf(TextReplacementRuleEntity(pattern = "foo", replacement = "bar")))
        other.insertReadingSessions(listOf(ReadingSessionEntity(0, "m", "m_1", "2026-01-01", 60, 100, 7)))
        PronunciationRules.save(context, null, listOf(PronunciationRules.Rule("Qi", "chee", updatedAt = 5)))
        PronunciationRules.save(context, "m", listOf(PronunciationRules.Rule("Li", "lee", updatedAt = 5)))
        AudioQueueManager.enqueue(context, "m")
        prefs.edit().putString("progress_chapter_m", "m_50").putLong("progress_at_m", 2000).putInt("progress_para_m_m_50", 9)
            .putInt("reader_font_size", 30).putString("tts_voice_m", "robot").putBoolean("focus_mode", true).commit()
        val zip = BackupRestoreManager.createLocalAutoBackup(context, other).getOrThrow()
        PronunciationRules.save(context, null, emptyList())
        PronunciationRules.save(context, "m", emptyList())
        AudioQueueManager.clear(context)
        prefs.edit().clear().putString("progress_chapter_m", "m_5").putLong("progress_at_m", 1000)
            .putInt("reader_font_size", 18).commit()
        cover.delete()
        return zip
    }

    private suspend fun myLibrary() = library().also { repo ->
        val cover = File(covers, "mine.jpg").apply { writeText("my cover") }
        repo.insertBookAndChapters(
            book("m", 5, 1000, "My name").copy(coverLocalPath = cover.path),
            listOf(ch("m", 1, "my text", 1000, true), ch("m", 2, "two", 1, false), ch("m", 3, "", 0, false))
        )
        repo.insertBookAndChapters(book("other", 3, 1000), listOf(ch("other", 1, "o", 1, false)))
        repo.insertBookmarks(listOf(BookmarkEntity("bm_mine", "m", "m_2", 0, "t", "my note", 5)))
    }

    private suspend fun restore(repo: NovelRepository, zip: File) = BackupRestoreManager.withUndo(context, repo, { it.isSuccess }) {
        BackupRestoreManager.restoreLocalBackup(context, repo, zip)
    }

    private suspend fun everything(repo: NovelRepository) = listOf(
        repo.getAllBooks().sortedBy { it.id },
        listOf("m", "other").flatMap { repo.getChapters(it) }.map { listOf(it.id, it.content, it.isRead, it.readAt, it.downloadedAt) },
        repo.getAllBookmarks().map { it.copy(timestamp = 0) }, repo.getAllGlossaries(), repo.getAllReplacementRules(), repo.getAllReadingSessions(),
        PronunciationRules.load(context, null), PronunciationRules.load(context, "m"), AudioQueueManager.load(context),
        prefs.all.toSortedMap().toString()
    )

    @Test fun undoPutsEverythingBackExactly(): Unit = runBlocking {
        val zip = backupFromAnotherTime()
        val repo = myLibrary()
        val before = everything(repo)

        restore(repo, zip).getOrThrow()
        assertEquals(50, repo.getBook("m")!!.lastReadChapterNumber)
        assertEquals("backup text", repo.getChapter("m_1")!!.content)
        assertEquals(30, prefs.getInt("reader_font_size", 0))
        assertEquals(1, repo.getAllGlossaries().size)

        assertEquals(1, BackupRestoreManager.undoLastRestore(context, repo).getOrThrow())
        // Text that comes back is stamped just after the restored text; everything else is identical.
        val after = everything(repo)
        assertEquals(2001L, repo.getChapter("m_1")!!.downloadedAt)
        assertEquals(before.toString().replace("1000, 1000]", "1000, 2001]"), after.toString())
        assertEquals("my cover", File(repo.getBook("m")!!.coverLocalPath!!).readText())
        assertEquals("nothing left behind", listOf("mine.jpg"), covers.list()!!.toList().filter { it == "mine.jpg" || !isUsed(repo, it) })
        assertTrue(repo.getBook("extra")!!.isDeleted)
        assertNull(BackupRestoreManager.undoableRestoreAt(context))
    }

    private suspend fun isUsed(repo: NovelRepository, name: String) =
        (repo.getAllBooks() + repo.getDeletedBooks()).any { it.coverLocalPath?.endsWith(name) == true }

    @Test fun whatYouDidAfterTheRestoreIsKept(): Unit = runBlocking {
        val zip = backupFromAnotherTime()
        val repo = myLibrary()
        restore(repo, zip).getOrThrow()
        repo.insertBookAndChapters(book("later", 2, 3000), listOf(ch("later", 1, "l", 1, true)))
        repo.insertBook(repo.getBook("other")!!.copy(lastReadChapterNumber = 9))
        repo.updateChapterContent("other_1", "my later edit")

        BackupRestoreManager.undoLastRestore(context, repo).getOrThrow()
        assertEquals(listOf("later", "m", "other"), repo.getAllBooks().map { it.id }.sorted())
        assertEquals(9, repo.getBook("other")!!.lastReadChapterNumber)
        assertEquals("my later edit", repo.getChapter("other_1")!!.content)
        assertEquals(5, repo.getBook("m")!!.lastReadChapterNumber)
    }

    @Test fun otherPhonesAreToldSoTheyDoNotBringItBack(): Unit = runBlocking {
        val zip = backupFromAnotherTime()
        val repo = myLibrary()
        val sync = CloudSync(context, repo)
        restore(repo, zip).getOrThrow()
        BackupRestoreManager.undoLastRestore(context, repo).getOrThrow()
        assertTrue("unread again", sync.chapterUnreadAt("m_2") > 0)
        assertTrue("bookmark removed", sync.bookmarkDeletedAt("bm_new") > 0)
        assertTrue("word removed", sync.glossaryDeletedAt("m", "sect") > 0)
        assertTrue("rule removed", sync.textRuleDeletedAt(null, "foo", "bar", false) > 0)
        assertTrue("title is the newest edit", sync.bookFieldAt("m", "title") > 0)
        assertTrue(com.example.data.sync.CloudSyncStateStore(context).removalAt("extra") > 0)
    }

    @Test fun failedRestoreLeavesNoCoverBehind(): Unit = runBlocking {
        val zip = backupFromAnotherTime()
        val repo = library()
        repo.insertBookAndChapters(book("clash", 1, 1), listOf(ch("m", 1, "x", 1, false).copy(bookId = "clash")))
        val had = covers.list()!!.toSet()
        assertTrue(restore(repo, zip).isFailure)
        assertEquals(had, covers.list()!!.toSet())
        assertNull(BackupRestoreManager.undoableRestoreAt(context))
    }

    @Test fun theUndoCopyIsSmallCountedAndExpires(): Unit = runBlocking {
        val zip = backupFromAnotherTime()
        val repo = myLibrary()
        val random = java.util.Random(1)
        val big = List(200) { n -> ch("other", n + 10, String(CharArray(5000) { 'a' + random.nextInt(26) }), 1, false) }
        repo.insertChapters(big)
        restore(repo, zip).getOrThrow()
        val dir = File(context.filesDir, "restore_undo")
        val size = dir.walk().filter { it.isFile }.sumOf { it.length() }
        assertTrue("only changed chapters are kept, not the library: $size", size in 1..20_000)
        val snapshots = File(context.filesDir, "backups").walk().filter { it.isFile }.sumOf { it.length() }
        assertEquals(snapshots + size, StorageMaintenanceManager.computeStorageBreakdown(context, repo).localBackupsSizeBytes)

        File(dir, "undo.json").setLastModified(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)
        assertNull(BackupRestoreManager.undoableRestoreAt(context))
        assertFalse(dir.exists())
    }

    @Test fun backupsLeaveOutCoversNoNovelUses(): Unit = runBlocking {
        val repo = myLibrary()
        File(covers, "leftover.img").writeText("old")
        val zip = BackupRestoreManager.createLocalAutoBackup(context, repo).getOrThrow()
        val names = java.util.zip.ZipFile(zip).use { z -> z.entries().toList().map { it.name } }
        assertTrue("covers/mine.jpg" in names)
        assertFalse("covers/leftover.img" in names)
    }
}
