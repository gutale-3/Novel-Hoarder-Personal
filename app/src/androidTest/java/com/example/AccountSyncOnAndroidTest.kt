package com.example

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import com.example.util.ContentHash
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two phones sharing one account, on Android's own system code. The same scenario passes in the unit
 * tests even when it can't work on a phone, because those run on Java's libraries.
 * Needs the sync server on the computer: node sync-server/local-server.mjs 8787
 */
@RunWith(AndroidJUnit4::class)
class AccountSyncOnAndroidTest {
    private val target: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val run = System.currentTimeMillis()

    private inner class Phone(private val tag: String) : ContextWrapper(target) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences("test$run-$tag-$name", mode)
        override fun getApplicationContext(): Context = this
        val db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java).build()
        val repo = NovelRepository(db.bookDao())
        val sync = CloudSync(this, repo).apply { setServiceUrl("http://10.0.2.2:8787") }
        val progress: SharedPreferences get() = getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)

        suspend fun add(id: String) = repo.insertBookAndChapters(
            BookEntity(id, "https://site/$id", "Novel $id", "A", "", null, null, null, 2),
            (1..2).map {
                ChapterEntity(
                    "${id}_$it", id, "$it", it, "Chapter $it", "https://site/$id/$it",
                    "text $it of $id", hash = ContentHash.of("text $it of $id")
                )
            }
        )
        suspend fun full() { sync.syncNow().getOrThrow(); sync.syncText().getOrThrow() }
        suspend fun novels() = repo.getAllBooks().map { it.id }.sorted()
    }

    @Test
    fun aSecondPhoneGetsTheWholeLibrary(): Unit = runBlocking {
        val a = Phone("a")
        val b = Phone("b")
        try {
            a.add("x")
            b.add("x")
            b.add("y")
            a.progress.edit().putString("progress_chapter_x", "x_2").putLong("progress_at_x", run).commit()

            a.sync.signIn("tester$run", "my secret 1", create = true).getOrThrow()
            a.full()
            b.sync.signIn("tester$run", "my secret 1", create = false).getOrThrow()
            b.full()
            a.full()

            assertEquals(listOf("x", "y"), a.novels())
            assertEquals(listOf("x", "y"), b.novels())
            assertEquals("text 1 of y", a.repo.getChapter("y_1")?.content)
            assertEquals("x_2", b.progress.getString("progress_chapter_x", null))
        } finally {
            a.db.close()
            b.db.close()
        }
    }
}
