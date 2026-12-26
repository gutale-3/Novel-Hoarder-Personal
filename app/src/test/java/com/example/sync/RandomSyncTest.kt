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
import com.example.data.sync.CloudSync
import com.example.util.ContentHash
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Phones add and edit chapters at random and sync, often at the same moment, against a store that can
 * serve old copies. Afterwards every phone must hold every chapter with its newest text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RandomSyncTest {
    @Volatile private var time = System.currentTimeMillis()

    // Seeds whose runs ended with missing chapters in Build 120.
    @Test fun phonesSyncingAtTheSameMoment() = check(seed = 2, phones = 2, staleReads = false, overlap = true)
    @Test fun phonesTakingTurnsOnASlowStore() = check(seed = 5, phones = 2, staleReads = true, overlap = false)
    @Test fun threePhonesOnASlowStore() = check(seed = 3, phones = 3, staleReads = true, overlap = true)

    private fun check(seed: Int, phones: Int, staleReads: Boolean, overlap: Boolean): Unit = runBlocking(Dispatchers.IO) {
        val random = Random(seed)
        val store = Store(Random(seed + 100), staleReads)
        val all = (0 until phones).map { Phone("random$seed-$it-${System.nanoTime()}") }
        val expected = HashMap<String, String>()
        try {
            for (bookId in listOf("x", "y")) {
                val chapters = (1..5).map { chapter(bookId, it, "start $bookId $it") }
                chapters.forEach { expected[it.id] = it.content }
                all[0].repo.insertBookAndChapters(
                    BookEntity(bookId, "https://site/$bookId", "Novel $bookId", "A", "", null, null, null, 0), chapters
                )
            }
            for (p in all) {
                p.sync.setServiceUrl(store.url)
                p.sync.setPassword("correct horse battery").getOrThrow()
                time += 90_000
                p.fullSync()
            }
            repeat(4) { time += 90_000; all.forEach { it.fullSync() } }

            var next = 6
            repeat(12) { round ->
                all.forEachIndexed { i, p ->
                    val bookId = if (random.nextBoolean()) "x" else "y"
                    if (random.nextInt(3) > 0) {
                        val count = random.nextInt(1, 30)
                        val added = (next until next + count).map { chapter(bookId, it, "new $it from phone $i") }
                        next += count
                        p.repo.insertChapters(added)
                        added.forEach { expected[it.id] = it.content }
                    } else {
                        val id = expected.keys.filter { !p.repo.getChapter(it)?.content.isNullOrBlank() }.random(random)
                        delay(2) // a later millisecond than any earlier edit
                        p.repo.updateChapterContent(id, "edit $round by phone $i")
                        expected[id] = "edit $round by phone $i"
                    }
                }
                time += random.nextLong(1_000, 200_000)
                store.maxWriteDelayMs = 25
                val syncing = all.filter { random.nextInt(4) > 0 }
                if (overlap) {
                    syncing.map { p -> launch { delay(random.nextLong(0, 60)); p.fullSync() } }.joinAll()
                } else {
                    syncing.forEach { it.fullSync(); time += random.nextLong(1_000, 50_000) }
                }
            }

            store.maxWriteDelayMs = 0
            repeat(10) { time += 240_000; all.forEach { it.fullSync(); time += 20_000 } }
            all.forEachIndexed { i, p ->
                val wrong = expected.filter { (id, text) -> p.repo.getChapter(id)?.content != text }.keys.sorted()
                assertEquals("Phone $i is missing or has old text for", emptyList<String>(), wrong)
            }
        } finally {
            store.close()
            all.forEach { it.db.close() }
        }
    }

    private fun chapter(bookId: String, n: Int, text: String) = ChapterEntity(
        "${bookId}_$n", bookId, "$n", n, "Chapter $n", "https://site/$bookId/$n", text, hash = ContentHash.of(text)
    )

    private inner class Phone(private val tag: String) : ContextWrapper(ApplicationProvider.getApplicationContext()) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences("$tag-$name", mode)
        override fun getApplicationContext(): Context = this
        val db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java).allowMainThreadQueries().build()
        val repo = NovelRepository(db.bookDao())
        val sync = CloudSync(this, repo).apply { textSyncClock = { time } }

        suspend fun fullSync() {
            sync.syncNow().getOrThrow()
            sync.syncText().getOrThrow()
        }
    }

    /** Remembers every version of a file, so a read can return what was there up to a minute ago. */
    private inner class Store(private val random: Random, private val staleReads: Boolean) {
        private val versions = ConcurrentHashMap<String, CopyOnWriteArrayList<Pair<Long, String?>>>()
        private val pool = Executors.newCachedThreadPool()
        @Volatile var maxWriteDelayMs = 0L

        private fun below(limit: Long) = synchronized(random) { random.nextLong(0, limit) }
        private fun save(path: String, text: String?) {
            versions.getOrPut(path) { CopyOnWriteArrayList() }.add(time to text)
        }
        private fun read(path: String): String? {
            val asOf = if (staleReads) time - below(60_000) else time
            return versions[path]?.lastOrNull { it.first <= asOf }?.second
        }

        private val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = pool
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val (code, body) = when (ex.requestMethod) {
                    "GET" -> read(path)?.let { 200 to it } ?: (404 to "")
                    "PUT" -> {
                        val text = ex.requestBody.bufferedReader().readText()
                        if (maxWriteDelayMs > 0) Thread.sleep(below(maxWriteDelayMs))
                        save(path, text)
                        204 to ""
                    }
                    "DELETE" -> if (path.removePrefix("/v1/").contains('/')) {
                        save(path, null)
                        204 to ""
                    } else {
                        200 to """{"complete":true,"deleted":0}"""
                    }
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

        fun close() {
            http.stop(0)
            pool.shutdownNow()
        }
    }
}
