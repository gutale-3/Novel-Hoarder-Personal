package com.example.sync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.ChapterTextSync
import com.example.data.sync.CloudSync
import com.example.data.sync.CloudSyncMerger
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Two phones that sync at the same moment, or see an old copy of a file, must still end up the same. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TextSyncConvergenceTest {

    /** The sync service: a file store that can be slow, serve old copies, and be older than Build 119. */
    private class FakeServer {
        val files = ConcurrentHashMap<String, String>()
        val puts = AtomicInteger()
        @Volatile var textPutDelayMs = 0L
        @Volatile var knowsLegacyCleanup = true
        /** File name part -> old copy to serve in place of the current one ("" = not found). */
        val oldCopies = ConcurrentHashMap<String, String>()
        private val pool = Executors.newCachedThreadPool()
        private val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = pool
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val (code, body) = when (ex.requestMethod) {
                    "GET" -> {
                        val old = oldCopies.entries.firstOrNull { it.key in path }?.value
                        val v = if (old != null) old.ifEmpty { null } else files[path]
                        if (v == null) 404 to "" else 200 to v
                    }
                    "PUT" -> {
                        val v = ex.requestBody.bufferedReader().readText()
                        if ("/text_" in path) Thread.sleep(textPutDelayMs)
                        files[path] = v
                        puts.incrementAndGet()
                        204 to ""
                    }
                    "DELETE" -> delete(path, ex.requestURI.query)
                    else -> 405 to ""
                }
                val bytes = body.toByteArray()
                ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
                ex.close()
            }
            start()
        }
        val url = "http://127.0.0.1:${http.address.port}"

        private fun delete(path: String, query: String?): Pair<Int, String> {
            val wholeSpace = path.removePrefix("/v1/").count { it == '/' } == 0
            return when {
                !wholeSpace -> if (knowsLegacyCleanup) { files.remove(path); 204 to "" } else 405 to ""
                knowsLegacyCleanup && query == "legacyText=1" -> {
                    files.keys.removeIf { LEGACY.matches(it.substringAfterLast('/')) }
                    200 to """{"complete":true,"deleted":1}"""
                }
                else -> { files.keys.removeIf { it.startsWith("$path/") }; 204 to "" }
            }
        }

        fun file(namePart: String): String = files.entries.first { namePart in it.key }.value
        fun stop() { http.stop(0); pool.shutdownNow() }

        companion object { val LEGACY = Regex("""text_[0-9a-f]{16}_\d+(?:_\d+)?\.json""") }
    }

    private class Phone(base: Context, private val tag: String, clock: () -> Long) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences("$tag-$name", mode)
        override fun getApplicationContext(): Context = this
        val db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java).allowMainThreadQueries().build()
        val repo = NovelRepository(db.bookDao())
        val sync = CloudSync(this, repo).apply { textSyncClock = clock }

        suspend fun addNovel(id: String, chapters: Int) = repo.insertBookAndChapters(
            BookEntity(id, "https://site/$id", "Novel $id", "A", "", null, null, null, 0), (1..chapters).map { chapter(id, it) }
        )
        suspend fun join(url: String) { sync.setServiceUrl(url); sync.setPassword("correct horse battery").getOrThrow() }
        suspend fun text(chapterId: String) = repo.getChapter(chapterId)?.content
        suspend fun fullSync() { sync.syncNow().getOrThrow(); sync.syncText().getOrThrow() }
    }

    private val base: Context = ApplicationProvider.getApplicationContext()
    private var time = System.currentTimeMillis()
    private lateinit var server: FakeServer
    private lateinit var a: Phone
    private lateinit var b: Phone

    @Before fun setUp() {
        val t = System.nanoTime()
        server = FakeServer()
        a = Phone(base, "a$t") { time }
        b = Phone(base, "b$t") { time }
    }

    @After fun tearDown() { server.stop(); a.db.close(); b.db.close() }

    private fun minutesPass(minutes: Int) { time += minutes * 60_000L }

    /** Both phones keep syncing every few minutes, as the app does. */
    private suspend fun keepSyncing(rounds: Int) = repeat(rounds) { minutesPass(4); a.fullSync(); b.fullSync() }

    private suspend fun shareNovels(vararg ids: String) {
        for (id in ids) a.addNovel(id, 5)
        a.join(server.url); a.sync.syncText().getOrThrow()
        b.join(server.url); b.sync.syncText().getOrThrow()
        keepSyncing(1)
    }

    private suspend fun syncTextTogether(delayB: Long) = coroutineScope {
        launch(Dispatchers.IO) { a.sync.syncText().getOrThrow() }
        launch(Dispatchers.IO) { delay(delayB); b.sync.syncText().getOrThrow() }
    }

    @Test fun overlappingSyncs_ofDifferentNovels_loseNothing() = runBlocking {
        for (delayB in listOf(0L, 30L, 60L, 100L)) {
            tearDown(); setUp()
            shareNovels("x", "y")
            a.repo.insertChapters((6..9).map { chapter("x", it) })
            b.repo.insertChapters((6..9).map { chapter("y", it) })
            a.sync.syncNow().getOrThrow(); b.sync.syncNow().getOrThrow(); a.sync.syncNow().getOrThrow()
            server.textPutDelayMs = 60
            syncTextTogether(delayB)
            server.textPutDelayMs = 0
            keepSyncing(4)
            assertEquals("A, delay $delayB", emptyList<Int>(), (1..9).filter { a.text("y_$it").isNullOrEmpty() })
            assertEquals("B, delay $delayB", emptyList<Int>(), (1..9).filter { b.text("x_$it").isNullOrEmpty() })
        }
    }

    @Test fun overlappingSyncs_ofTheSameNovel_loseNothing_andSettle() = runBlocking {
        for (delayB in listOf(0L, 40L, 90L)) {
            tearDown(); setUp()
            shareNovels("x")
            // Together these overflow the shared bundle of 50, so both phones also open new ones.
            a.repo.insertChapters((6..70).map { chapter("x", it) })
            b.repo.insertChapters((71..140).map { chapter("x", it) })
            a.sync.syncNow().getOrThrow(); b.sync.syncNow().getOrThrow()
            server.textPutDelayMs = 40
            syncTextTogether(delayB)
            server.textPutDelayMs = 0
            keepSyncing(8)
            for ((name, phone) in listOf("A" to a, "B" to b)) {
                assertEquals("$name, delay $delayB", emptyList<Int>(), (1..140).filter { phone.text("x_$it").isNullOrEmpty() })
            }
            server.puts.set(0)
            keepSyncing(5)
            assertEquals("uploads once both phones agree", 0, server.puts.get())
        }
    }

    @Test fun aNormalUpdate_arrivesOnTheNextSync_withoutWaiting() = runBlocking {
        a.addNovel("x", 60); a.join(server.url); a.sync.syncText().getOrThrow()
        b.join(server.url); b.sync.syncText().getOrThrow()
        a.repo.updateChapterContent("x_55", "A edit"); a.sync.syncText().getOrThrow()
        b.sync.syncText().getOrThrow()
        assertEquals("A edit", b.text("x_55"))
        b.repo.updateChapterContent("x_3", "B edit"); b.sync.syncText().getOrThrow()
        a.sync.syncText().getOrThrow()
        assertEquals("B edit", a.text("x_3"))
    }

    @Test fun oldCopyOfTheList_doesNotLoseTheOtherPhonesEdit() = runBlocking {
        shareNovels("x", "y")
        val old = server.file(ChapterTextSync.MANIFEST_NAME)
        a.repo.updateChapterContent("x_1", "A edit"); a.sync.syncText().getOrThrow()
        server.oldCopies[ChapterTextSync.MANIFEST_NAME] = old
        b.repo.updateChapterContent("y_1", "B edit"); b.sync.syncText().getOrThrow()
        server.oldCopies.clear()
        keepSyncing(4)
        assertEquals(listOf("A edit", "B edit"), listOf(a.text("x_1"), a.text("y_1")))
        assertEquals(listOf("A edit", "B edit"), listOf(b.text("x_1"), b.text("y_1")))
    }

    @Test fun oldCopyOfAnIndexOrBundle_isLookedAtAgain_andNeverOverwritten() = runBlocking {
        for (file in listOf("text_idx_", "text_b_")) {
            tearDown(); setUp()
            shareNovels("x")
            val old = server.file(file)
            // A adds chapters, then frees one with Space Saver: the store now holds the only copy.
            a.repo.insertChapters((6..8).map { chapter("x", it) }); a.fullSync()
            a.repo.updateChapterReadStatus("x_6", true); a.repo.clearReadChaptersContent("x"); a.fullSync()
            server.oldCopies[file] = old
            b.sync.syncNow().getOrThrow()
            b.repo.updateChapterContent("x_1", "B edit"); b.sync.syncText().getOrThrow()
            server.oldCopies.clear()
            b.sync.syncText().getOrThrow()
            assertEquals("$file: B catches up on the very next sync", "text 6", b.text("x_6"))
            keepSyncing(3)
            assertEquals(file, "B edit", a.text("x_1"))
            assertEquals(file, "", a.text("x_6"))
        }
    }

    @Test fun missingBundle_isUploadedAgainByThePhoneThatHasTheText() = runBlocking {
        shareNovels("x")
        server.files.keys.removeIf { "/text_b_" in it }
        val c = Phone(base, "c${System.nanoTime()}") { time }
        c.join(server.url)
        repeat(3) { minutesPass(4); c.fullSync(); a.fullSync() }
        c.fullSync()
        assertEquals((1..5).map { "text $it" }, (1..5).map { c.text("x_$it") })
        c.db.close()
    }

    @Test fun updateLostByBuild119_isRecoveredAfterUpdating() = runBlocking {
        shareNovels("x", "y")
        val old = server.file(ChapterTextSync.MANIFEST_NAME)
        val name = server.files.keys.first { ChapterTextSync.MANIFEST_NAME in it }
        a.repo.updateChapterContent("x_1", "A edit"); a.sync.syncText().getOrThrow()
        // What Build 119 left behind: the entry is gone and A believes everything is done.
        server.files[name] = old
        val prefs = a.getSharedPreferences("cloud_sync", 0)
        prefs.edit().apply { prefs.all.keys.filter { it.startsWith("tstate2_") }.forEach { remove(it) } }.commit()
        keepSyncing(3)
        assertEquals("A edit", b.text("x_1"))
    }

    @Test fun oldServer_neverHasItsFilesDeletedByTheCleanup() = runBlocking {
        server.knowsLegacyCleanup = false
        shareNovels("x")
        assertTrue(server.files.keys.any { "/manifest.json" in it })
        assertTrue(server.files.keys.any { "/text_b_" in it })
    }

    @Test fun currentServer_losesOnlyTheOldBundles() = runBlocking {
        a.addNovel("x", 5); a.join(server.url)
        val space = server.files.keys.first().substringBeforeLast('/')
        val legacy = "$space/text_0123456789abcdef_4_1.json"
        server.files[legacy] = "old"
        a.sync.syncText().getOrThrow()
        assertFalse(server.files.containsKey(legacy))
        assertTrue(server.files.keys.any { "/text_b_" in it })
    }

    @Test fun undatedRename_replacesAPlainNumberOnTheOtherPhone_butNeverARealTitle() = runBlocking {
        a.addNovel("x", 2); a.join(server.url); b.join(server.url); keepSyncing(1)
        suspend fun undated(p: Phone, id: String, title: String) =
            withContext(NovelRepository.SuppressSyncTracking) { p.repo.updateChapterTitle(id, title) }
        undated(a, "x_1", "Beginning")
        undated(a, "x_2", "The Gate"); undated(b, "x_2", "A Different Name")
        keepSyncing(3)
        assertEquals(listOf("Beginning", "Beginning"), listOf(a, b).map { it.repo.getChapter("x_1")!!.title })
        assertEquals(listOf("The Gate", "A Different Name"), listOf(a, b).map { it.repo.getChapter("x_2")!!.title })
        server.puts.set(0); keepSyncing(4)
        assertEquals("quiet uploads", 0, server.puts.get())
    }

    @Test fun plainChapterTitles() {
        for (t in listOf("Chapter 12", "Ch. 12", "ch12", "12", "Chapter 12.5", "Episode 3", "Chapter 7:")) assertTrue(t, CloudSyncMerger.isPlainChapterTitle(t))
        for (t in listOf("Chapter 12: The Gate", "Beginning", "1984 Revisited", "Cat 9")) assertFalse(t, CloudSyncMerger.isPlainChapterTitle(t))
    }

    private companion object {
        fun chapter(book: String, n: Int) = ChapterEntity(
            id = "${book}_$n", bookId = book, chapterId = "$n", chapterNumber = n, title = "Chapter $n",
            url = "https://site/$book/$n", content = "text $n", hash = "h$n"
        )
    }
}
