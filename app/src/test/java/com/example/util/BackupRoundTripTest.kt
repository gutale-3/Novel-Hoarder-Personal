package com.example.util

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupRoundTripTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var sourceDb: AppDatabase
    private lateinit var targetDb: AppDatabase

    private fun book(id: String) = BookEntity(id, "https://site/$id", "Book $id", "A", "", null, null, null, 0)
    private fun ch(book: String, n: Int) = ChapterEntity(
        id = "${book}_$n", bookId = book, chapterId = "$n", chapterNumber = n, title = "Chapter $n",
        url = "https://site/$book/$n", content = "Line one of $n\nline \"two\"", hash = "h$n",
        isRead = n == 1, readAt = if (n == 1) 1234L else null
    )

    @Before
    fun setUp() {
        sourceDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        targetDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() { sourceDb.close(); targetDb.close() }

    @Test
    fun invalidRowAfterBatchCannotModifyLibrary(): Unit = runBlocking {
        val target = NovelRepository(targetDb.bookDao())
        target.insertBook(book("keep"))
        val file = File.createTempFile("invalid", ".zip", context.cacheDir)
        java.util.zip.ZipOutputStream(file.outputStream()).use { out ->
            out.putNextEntry(java.util.zip.ZipEntry("backup_metadata.json"))
            out.write("""{"version":3,"books":[{"id":"a","title":"Incoming"}]}""".toByteArray())
            out.putNextEntry(java.util.zip.ZipEntry("chapters/0.jsonl"))
            repeat(300) { n ->
                out.write(("""{"id":"a_$n","bookId":"a","content":"text"}""" + "\n").toByteArray())
            }
            out.write("bad row".toByteArray())
        }
        assertTrue(BackupRestoreManager.restoreLocalBackup(context, target, file).isFailure)
        assertEquals(listOf("keep"), target.getAllBooks().map { it.id })
        assertTrue(target.getChapters("a").isEmpty())
    }

    @Test
    fun unexpectedJsonCannotReplaceMetadataOrCovers(): Unit = runBlocking {
        val target = NovelRepository(targetDb.bookDao())
        val cover = File(context.filesDir, "covers/test.jpg").apply { parentFile!!.mkdirs(); writeText("old") }
        val zip = File.createTempFile("duplicate", ".zip", context.cacheDir)
        java.util.zip.ZipOutputStream(zip.outputStream()).use { out ->
            for ((name, data) in listOf("covers/test.jpg" to "new", "backup_metadata.json" to
                """{"version":2,"books":[]}""", "unrelated.json" to """{"books":[]}""")) {
                out.putNextEntry(java.util.zip.ZipEntry(name))
                out.write(data.toByteArray())
            }
        }
        assertTrue(BackupRestoreManager.restoreLocalBackup(context, target, zip).isFailure)
        assertEquals("old", cover.readText())
        assertTrue(target.getAllBooks().isEmpty())
    }

    @Test
    fun blankChapterDoesNotReplaceAnExistingExport() {
        val dest = File.createTempFile("book", ".epub", context.cacheDir)
        dest.writeText("original")
        assertTrue(!NovelCompiler.compileEpub(context, book("a"), listOf(ch("a", 1).copy(content = "")), dest))
        assertEquals("original", dest.readText())
    }

    @Test
    fun failedTransactionRollsBackBook(): Unit = runBlocking {
        val target = NovelRepository(targetDb.bookDao())
        val result = runCatching {
            target.restoreAtomically {
                target.insertBook(book("transient"))
                error("failed chapter")
            }
        }
        assertTrue(result.isFailure)
        assertTrue(target.getAllBooks().isEmpty())
    }

    @Test
    fun undoPutsTheLibraryBackAndTrashesWhatTheRestoreAdded(): Unit = runBlocking {
        val other = NovelRepository(sourceDb.bookDao())
        other.insertBookAndChapters(book("mine").copy(title = "Old name"), (1..3).map { ch("mine", it) })
        other.insertBookAndChapters(book("extra"), listOf(ch("extra", 1)))
        val backup = BackupRestoreManager.createLocalAutoBackup(context, other).getOrThrow()

        val repo = NovelRepository(targetDb.bookDao())
        repo.insertBookAndChapters(book("mine").copy(title = "My name"), (1..2).map { ch("mine", it) })
        BackupRestoreManager.withUndo(context, repo, { it.isSuccess }) {
            BackupRestoreManager.restoreLocalBackup(context, repo, backup)
        }.getOrThrow()
        assertEquals("Old name", repo.getBook("mine")!!.title)
        assertEquals(3, repo.getChapters("mine").size)
        assertTrue(BackupRestoreManager.undoableRestoreAt(context) != null)

        assertEquals(1, BackupRestoreManager.undoLastRestore(context, repo).getOrThrow())
        assertEquals(listOf("mine"), repo.getAllBooks().map { it.id })
        assertEquals("My name", repo.getBook("mine")!!.title)
        assertEquals(listOf(1, 2), repo.getChapters("mine").map { it.chapterNumber })
        assertTrue("kept in Trash", repo.getBook("extra")!!.isDeleted)
        assertEquals(null, BackupRestoreManager.undoableRestoreAt(context))
        File(context.filesDir, "backups").deleteRecursively()
    }

    @Test
    fun aFailedRestoreLeavesTheEarlierUndoAlone(): Unit = runBlocking {
        val repo = NovelRepository(targetDb.bookDao())
        repo.insertBook(book("keep"))
        val bad = File.createTempFile("bad", ".zip", context.cacheDir).apply { writeText("PK broken") }
        val r = BackupRestoreManager.withUndo(context, repo, { it.isSuccess }) {
            BackupRestoreManager.restoreLocalBackup(context, repo, bad)
        }
        assertTrue(r.isFailure)
        assertEquals(null, BackupRestoreManager.undoableRestoreAt(context))
    }

    @Test
    fun startingMidwayIsCaughtUpAndOnlyDownloadedChaptersCountAsSkipped(): Unit = runBlocking {
        val repo = NovelRepository(targetDb.bookDao())
        repo.insertBookAndChapters(
            book("a").copy(totalChapters = 100, lastReadChapterNumber = 100),
            (1..100).map { ch("a", it).copy(isRead = it >= 90, content = if (it >= 85) "text" else "") }
        )
        val stats = repo.allBookStatsFlow.first().first()
        val p = ReadingProgress.of(repo.getBook("a")!!, stats)
        assertTrue(p.caughtUp)
        assertEquals(5, p.skipped)
    }

    @Test
    fun streamedBackupRestoresEveryChapter(): Unit = runBlocking {
        val source = NovelRepository(sourceDb.bookDao())
        source.insertBookAndChapters(book("a"), (1..650).map { ch("a", it) })
        source.insertBookAndChapters(book("b"), (1..3).map { ch("b", it) })

        val file = BackupRestoreManager.createLocalAutoBackup(context, source).getOrThrow()
        ZipFile(file).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertTrue(names.contains("backup_metadata.json"))
            assertEquals(2, names.count { it.startsWith("chapters/") })
        }

        val target = NovelRepository(targetDb.bookDao())
        val restored = BackupRestoreManager.restoreFullBackupZip(context, target, Uri.fromFile(file)).getOrThrow()
        assertEquals(2, restored)
        val chaptersA = target.getChapters("a")
        assertEquals(650, chaptersA.size)
        assertEquals(3, target.getChapters("b").size)
        val first = chaptersA.first { it.chapterNumber == 1 }
        assertEquals("Line one of 1\nline \"two\"", first.content)
        assertTrue(first.isRead)
        assertEquals(1234L, first.readAt)
        File(context.filesDir, "backups").deleteRecursively()
    }

    @Test
    fun restoringOverTheLibraryKeepsNewerAndHiddenChapters(): Unit = runBlocking {
        val repo = NovelRepository(sourceDb.bookDao())
        repo.insertBookAndChapters(book("a"), (1..3).map { ch("a", it) }.toMutableList().also {
            it[2] = it[2].copy(isArchived = true) // hidden chapter 3
        } )
        val file = BackupRestoreManager.createLocalAutoBackup(context, repo).getOrThrow()
        repo.insertChapters(listOf(ch("a", 4))) // downloaded after the backup

        BackupRestoreManager.restoreFullBackupZip(context, repo, Uri.fromFile(file)).getOrThrow()
        BackupRestoreManager.restoreFullBackupZip(context, repo, Uri.fromFile(file)).getOrThrow()
        val all = repo.getAllChaptersIncludingHidden("a")
        assertEquals(listOf(1, 2, 3, 4), all.map { it.chapterNumber })
        assertTrue(all.first { it.chapterNumber == 3 }.isArchived)
        File(context.filesDir, "backups").deleteRecursively()
    }
}
