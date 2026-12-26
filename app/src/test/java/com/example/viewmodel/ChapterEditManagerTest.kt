package com.example.viewmodel

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Editing chapter text from the reader, and the novel data the screens change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChapterEditManagerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val repo = NovelRepository(db.bookDao())
    private val edits = ChapterEditManager(repo)
    private val sync by lazy { CloudSync(context, repo) }
    private val novels = NovelDataManager(repo) { sync }

    @After fun close() = db.close()

    private fun chapter(n: Int, text: String, title: String = "Chapter $n", hidden: Boolean = false, read: Boolean = false) =
        ChapterEntity("b_$n", "b", "$n", n, title, "https://site/b/$n", text, isRead = read, hash = "$n", isArchived = hidden)

    private suspend fun library(vararg chapters: ChapterEntity) = repo.insertBookAndChapters(
        BookEntity("b", "https://site/b", "Novel", "A", "", null, null, null, chapters.size), chapters.toList()
    )

    private suspend fun text(n: Int) = repo.getChapter("b_$n")!!.content

    @Test fun cutAt_keepsOrRemovesTheTappedLine_andUndoBringsItAllBack() = runBlocking {
        val original = "one\n\ntwo\n\nthree"
        library(chapter(1, original), chapter(2, original))
        assertTrue(edits.cutAt(repo.getChapter("b_1")!!, "two", 1, keepLine = true))
        assertTrue(edits.cutAt(repo.getChapter("b_2")!!, "two", 1, keepLine = false))
        assertEquals("one\n\ntwo", text(1))
        assertEquals("one", text(2))
        assertTrue(edits.canUndo("b_1"))
        assertTrue(edits.undo("b_1"))
        assertEquals(original, text(1))
        assertTrue(edits.redo("b_1"))
        assertEquals("one\n\ntwo", text(1))
    }

    @Test fun cutAt_cutsAtTheTappedCopyOfARepeatedLine() = runBlocking {
        library(chapter(1, "a\n***\nb\n***\nc"))
        edits.cutAt(repo.getChapter("b_1")!!, "***", 3, keepLine = false)
        assertEquals("a\n***\nb", text(1))
    }

    @Test fun cutAt_changesNothing_whenTheLineIsNotInTheStoredText() = runBlocking {
        library(chapter(1, "one\ntwo"))
        assertFalse(edits.cutAt(repo.getChapter("b_1")!!, "shown differently", 1, keepLine = false))
        assertEquals("one\ntwo", text(1))
        assertFalse(edits.canUndo("b_1"))
    }

    @Test fun cutAllAt_changesOnlyMatchingChapters_andBlankTextMatchesNothing() = runBlocking {
        library(chapter(1, "story\nRead more at site\njunk"), chapter(2, "story only"))
        assertEquals(0, edits.cutAllAt("b", "   "))
        assertEquals(1, edits.cutAllAt("b", "read more at SITE"))
        assertEquals("story", text(1))
        assertEquals("story only", text(2))
        assertTrue(edits.canUndo("b_1"))
        assertFalse(edits.canUndo("b_2"))
    }

    @Test fun deleteLinesLike_removesExactlyWhatThePreviewCounted() = runBlocking {
        library(chapter(1, "story\n#1Chapter 1 A\nend"), chapter(2, "#2Chapter 2 B\nmore", hidden = true), chapter(3, "plain"))
        val found = edits.findLinesLike("b", null, "#1Chapter 1 A")
        assertEquals(2 to 2, found.lines to found.chapters)
        assertEquals(1, edits.findLinesLike("b", "b_1", "#1Chapter 1 A").lines)
        assertEquals(2, edits.deleteLinesLike("b", null, "#1Chapter 1 A"))
        assertEquals(listOf("story\nend", "more", "plain"), (1..3).map { text(it) })
    }

    @Test fun removeDuplicates_keepsTheFirst_readIfAnyCopyWas() = runBlocking {
        library(chapter(1, "x"), chapter(2, "x", read = true), chapter(3, "y"))
        edits.removeDuplicates(listOf(listOf(repo.getChapter("b_1")!!, repo.getChapter("b_2")!!)))
        assertTrue(repo.getChapter("b_1")!!.isRead)
        assertEquals(listOf("b_2"), edits.trashedChapters("b").map { it.id })
        edits.restoreFromTrash(listOf("b_2"))
        assertEquals(emptyList<ChapterEntity>(), edits.trashedChapters("b"))
    }

    @Test fun lastRead_neverGoesBack_andKeepsOtherChangesToTheNovel() = runBlocking {
        library(chapter(1, "x"), chapter(9, "y"))
        novels.setLastRead("b", repo.getChapter("b_9")!!)
        novels.moveToShelf("b", "Favourites")
        novels.setLastRead("b", repo.getChapter("b_1")!!)
        val book = repo.getBook("b")!!
        assertEquals("b_1", book.lastReadChapterId)
        assertEquals(9, book.lastReadChapterNumber)
        assertEquals("Favourites", book.category)
    }

    @Test fun savingABookmarkTwice_keepsOne_andRenamingATermReplacesIt() = runBlocking {
        library(chapter(1, "x"))
        novels.saveBookmark("b", "b_1", 0, "x", "first")
        novels.saveBookmark("b", "b_1", 0, "x", "second")
        assertEquals(listOf("second"), novels.bookmarks("b").first().map { it.note })

        novels.saveGlossaryTerm("b", " Lin ", "Lin Feng")
        val term = novels.glossary("b").first().single()
        novels.saveGlossaryTerm("b", "Ling", "Lin Feng", editing = term)
        assertEquals(listOf("Ling"), novels.glossary("b").first().map { it.originalText })
    }
}
