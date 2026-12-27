package com.example.sync

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A shared folder kept in a temp directory. */
class FakeFolder : ContentProvider() {
    companion object {
        lateinit var root: File
        var lists = 0
        var writes = 0
        /** Listed as a second file with the same name, like Drive does. */
        var twin: String? = null
    }

    private fun file(id: String) = if (id == "root") root else File(root, id)
    private fun file(uri: Uri) = file(DocumentsContract.getDocumentId(uri))
    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
        lists++
        val out = MatrixCursor(p)
        fun row(f: File, name: String, at: Long) = out.addRow(p!!.map {
            when (it) {
                Document.COLUMN_DOCUMENT_ID -> f.relativeTo(root).path
                Document.COLUMN_LAST_MODIFIED -> at
                else -> name
            }
        })
        file(uri).listFiles()?.sorted()?.forEach { row(it, it.name, 2) }
        twin?.let { t -> file(uri).listFiles()?.find { it.name == t }?.let { row(File(it.parentFile, "stale"), t, 1) } }
        return out
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        @Suppress("DEPRECATION") val parent = extras!!.getParcelable<Uri>("uri")!!
        val f = File(file(parent), extras.getString(Document.COLUMN_DISPLAY_NAME)!!)
        if (extras.getString(Document.COLUMN_MIME_TYPE) == Document.MIME_TYPE_DIR) f.mkdirs() else f.createNewFile()
        return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(parent, f.relativeTo(root).path)) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if ('w' in mode) writes++
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode))
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

/** Damaged files in a shared folder must never lose novels, and never stop the phones for good. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FolderSyncRepairTest {
    private val base: Context = ApplicationProvider.getApplicationContext()
    private var time = System.currentTimeMillis()
    private val shared get() = File(FakeFolder.root, "Inkvault-sync")
    private val firstBook get() = File(shared, shared.list()!!.first { it.startsWith("book_") })
    private val manifest get() = File(shared, "manifest.json")

    private inner class Phone(private val tag: String) : ContextWrapper(base) {
        override fun getSharedPreferences(n: String?, m: Int): SharedPreferences = baseContext.getSharedPreferences("$tag-$n", m)
        override fun getApplicationContext(): Context = this
        val repo = NovelRepository(
            Room.inMemoryDatabaseBuilder(base, AppDatabase::class.java).allowMainThreadQueries().build().bookDao()
        )
        val sync = CloudSync(this, repo).apply { textSyncClock = { time } }
    }

    @Before fun folder() {
        FakeFolder.root = java.nio.file.Files.createTempDirectory("shared").toFile()
        FakeFolder.twin = null
        FakeFolder.lists = 0
        FakeFolder.writes = 0
        Robolectric.buildContentProvider(FakeFolder::class.java)
            .create(ProviderInfo().apply { authority = "fake.folder"; exported = true; grantUriPermissions = true })
    }

    private fun phones(novels: Int = 3): Pair<Phone, Phone> = runBlocking(Dispatchers.IO) {
        val tree = DocumentsContract.buildTreeDocumentUri("fake.folder", "root").toString()
        val (a, b) = List(2) { Phone("p$it${System.nanoTime()}") }
        for (p in listOf(a, b)) {
            p.getSharedPreferences("auto_backup", 0).edit().putString("tree_uri", tree).commit()
            p.sync.setEnabled(true)
        }
        for (i in 1..novels) a.repo.insertBookAndChapters(
            BookEntity("n$i", "https://s/$i", "N$i", "A", "", null, null, null, 0),
            (1..3).map { ChapterEntity("n${i}_$it", "n$i", "$it", it, "C$it", "https://s/$i/$it", "text $it", hash = "h") }
        )
        a.sync.syncNow().getOrThrow()
        a.sync.syncText().getOrThrow()
        a to b
    }

    private fun settle(vararg phones: Phone) = runBlocking(Dispatchers.IO) {
        repeat(4) { time += 5 * 60_000; for (p in phones) { p.sync.syncNow(); p.sync.syncText() } }
    }

    private fun assertInStep(a: Phone, b: Phone, novels: Int = 3) = runBlocking(Dispatchers.IO) {
        for (p in listOf(a, b)) {
            assertEquals(novels, p.repo.getAllBooks().size)
            for (i in 1..novels) assertEquals(3, p.repo.getChapters("n$i").count { it.content.isNotBlank() })
            p.sync.syncNow().getOrThrow()
            p.sync.syncText().getOrThrow()
        }
    }

    private fun damaged(breakIt: () -> Unit) {
        val (a, b) = phones()
        breakIt()
        settle(b, a)
        assertInStep(a, b)
    }

    @Test fun healthyFolder_syncsAndThenStaysQuiet() {
        val (a, b) = phones(12)
        assertTrue("${FakeFolder.lists} listings", FakeFolder.lists < 20)
        settle(a, b)
        assertInStep(a, b, 12)
        val before = FakeFolder.writes
        settle(a, b)
        assertEquals("idle phones must not rewrite files", before, FakeFolder.writes)
    }

    @Test fun halfWrittenNovel_isRepaired() = damaged { firstBook.writeText("{\"half") }
    @Test fun emptyNovel_isRepaired() = damaged { firstBook.writeText("") }
    @Test fun missingNovel_isRepaired() = damaged { firstBook.delete() }
    @Test fun damagedList_isRepaired() = damaged { manifest.writeText("{\"books\":{\"n1") }
    @Test fun emptyList_isRepaired() = damaged { manifest.writeText("") }
    @Test fun missingList_isRepaired() = damaged { manifest.delete() }
    @Test fun damagedChapterFiles_areRepaired() = damaged {
        shared.listFiles()!!.filter { it.name.startsWith("text_") }.forEach { it.writeText("{") }
    }

    @Test fun damagedList_isLeftAloneWhileItMayStillBeUploading() = runBlocking(Dispatchers.IO) {
        val (_, b) = phones()
        manifest.writeText("{\"books")
        assertTrue(b.sync.syncNow().isFailure)
        assertEquals("{\"books", manifest.readText())
    }

    @Test fun twoFilesWithOneName_usesTheNewest() = runBlocking(Dispatchers.IO) {
        val (a, b) = phones()
        File(shared, "stale").writeText("{}")
        FakeFolder.twin = "manifest.json"
        settle(b, a)
        assertInStep(a, b)
    }

    @Test fun novelSavedWithoutItsListEntry_isMergedNotStuck() = runBlocking(Dispatchers.IO) {
        val (a, b) = phones()
        settle(b, a)
        // Phone A saved the novel but stopped before updating the list.
        val list = manifest.readText()
        a.repo.updateChapterReadStatus("n1_1", true)
        a.sync.syncNow().getOrThrow()
        manifest.writeText(list)
        b.repo.updateChapterReadStatus("n1_2", true)
        settle(b, a)
        for (p in listOf(a, b)) assertEquals(listOf(true, true), listOf("n1_1", "n1_2").map { p.repo.getChapter(it)!!.isRead })
    }
}
