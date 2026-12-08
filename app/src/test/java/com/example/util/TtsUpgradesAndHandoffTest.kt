package com.example.util

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsUpgradesAndHandoffTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: NovelRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NovelRepository(db.bookDao())
        TtsListeningHistory.clear(context)
        AudioQueueManager.clear(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun pronunciationRulesApplyWholeWordAndLongestFirst() {
        val rules = listOf(
            PronunciationRules.Rule("Qi", "Chee", wholeWord = true),
            PronunciationRules.Rule("Qi Condensation", "Chee Con-den-say-shun", wholeWord = true),
            PronunciationRules.Rule("MC", "Main Character", wholeWord = true)
        )
        val spoken = PronunciationRules.apply(
            "The MC reached Qi Condensation while checking his Qi and equipping armor.",
            rules
        )
        assertEquals(
            "The Main Character reached Chee Con-den-say-shun while checking his Chee and equipping armor.",
            spoken
        )
    }

    @Test
    fun pronunciationRulesPersistPerBookAndGlobal() {
        PronunciationRules.addOrUpdate(context, "book_a", PronunciationRules.Rule("Xuan", "Shoo-an"))
        PronunciationRules.addOrUpdate(context, null, PronunciationRules.Rule("Lvl", "Level"))

        val effective = PronunciationRules.loadEffective(context, "book_a")
        assertEquals(2, effective.size)
        assertEquals("Xuan", effective[0].written)
        assertEquals("Lvl", effective[1].written)

        PronunciationRules.remove(context, "book_a", "Xuan")
        assertEquals(0, PronunciationRules.load(context, "book_a").size)
        assertEquals(1, PronunciationRules.load(context, null).size)
    }

    @Test
    fun listeningHistoryDeduplicatesAndCapsAtMaxItems() {
        for (i in 1..20) {
            TtsListeningHistory.record(
                context,
                TtsListeningHistory.Spot(
                    bookId = "b1",
                    bookTitle = "Novel",
                    chapterId = "c$i",
                    chapterNumber = i,
                    chapterTitle = "Chapter $i",
                    paragraphIndex = i,
                    timestamp = i * 1000L,
                    reason = "Paused"
                )
            )
        }
        val list = TtsListeningHistory.load(context)
        assertEquals(TtsListeningHistory.MAX_ITEMS, list.size)
        assertEquals("c20", list.first().chapterId)

        // Recording an already-present spot moves it to the top without duplicating.
        TtsListeningHistory.record(
            context,
            TtsListeningHistory.Spot(
                bookId = "b1",
                bookTitle = "Novel",
                chapterId = "c10",
                chapterNumber = 10,
                chapterTitle = "Chapter 10",
                paragraphIndex = 10,
                timestamp = 99_000L,
                reason = "Before seek"
            )
        )
        val after = TtsListeningHistory.load(context)
        assertEquals(TtsListeningHistory.MAX_ITEMS, after.size)
        assertEquals("c10", after.first().chapterId)
        assertEquals(1, after.count { it.chapterId == "c10" })
    }

    @Test
    fun audioQueueEnqueueMoveAndPopNextWorks() {
        AudioQueueManager.enqueue(context, "b1")
        AudioQueueManager.enqueue(context, "b2")
        AudioQueueManager.enqueue(context, "b3")
        AudioQueueManager.enqueue(context, "b2") // duplicate ignored

        assertEquals(listOf("b1", "b2", "b3"), AudioQueueManager.load(context))

        AudioQueueManager.move(context, 2, 0)
        assertEquals(listOf("b3", "b1", "b2"), AudioQueueManager.load(context))

        // Exclude currently finished book "b3" -> pops "b1"
        val next = AudioQueueManager.popNext(context, excludeBookId = "b3")
        assertEquals("b1", next)
        assertEquals(listOf("b3", "b2"), AudioQueueManager.load(context))
    }

    @Test
    fun cloudSyncRecordsAndDismissesTwoPhoneHandoffOffer() = runBlocking {
        val sync = CloudSync(context, repo)
        sync.dismissHandoff()

        val book = BookEntity(
            id = "b_handoff",
            url = "https://example.com/n/1",
            title = "Martial Peak",
            author = "Author",
            synopsis = "",
            coverUrl = null,
            coverLocalPath = null,
            lastReadChapterId = "c1",
            lastReadChapterNumber = 1,
            totalChapters = 2
        )
        repo.insertBook(book)
        repo.insertChapters(
            listOf(
                ChapterEntity(id = "c1", bookId = book.id, chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "u1", content = "Body 1", hash = "h1"),
                ChapterEntity(id = "c2", bookId = book.id, chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "u2", content = "Body 2", hash = "h2")
            )
        )

        val remoteBook = JSONObject()
            .put("id", book.id)
            .put("url", book.url)
            .put("title", book.title)
            .put("author", book.author)
            .put("synopsis", "")
            .put("coverUrl", "")
            .put("category", "Reading")
            .put("lastReadChapterId", "c2")
            .put("lastReadChapterNumber", 2)
            .put("para", 14)
            .put("progressAt", System.currentTimeMillis() + 5000L)
            .put("chapters", JSONArray())

        val remotePayload = JSONObject()
            .put("books", JSONArray().put(remoteBook))
            .put("bookmarks", JSONArray())
            .put("removed", JSONObject())

        sync.merge(remotePayload)

        val offer = sync.handoffOffer.value
        assertNotNull(offer)
        assertEquals("b_handoff", offer!!.bookId)
        assertEquals("c2", offer.chapterId)
        assertEquals(2, offer.chapterNumber)
        assertEquals(14, offer.paragraphIndex)

        sync.dismissHandoff()
        assertNull(sync.handoffOffer.value)
    }
}
