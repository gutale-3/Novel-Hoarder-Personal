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
import com.example.util.ContentHash
import com.example.viewmodel.NovelDataManager
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Adversarial two-phone & three-phone sync hardening suite covering every race condition,
 * Space Saver interaction, KV propagation lag, orphan bundle GC, bookmark edit sync,
 * and zero-burst upgrade guarantees.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SyncHardeningTest {

    private class ControllableServer {
        val files = ConcurrentHashMap<String, String>()
        val gets = AtomicInteger()
        val puts = AtomicInteger()
        val deletes = AtomicInteger()

        @Volatile var onGet: ((path: String, current: String?) -> Pair<Int, String>?)? = null
        @Volatile var onPut: ((path: String, body: String) -> Unit)? = null

        private val pool = Executors.newCachedThreadPool()
        private val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = pool
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val (code, body) = when (ex.requestMethod) {
                    "GET" -> {
                        gets.incrementAndGet()
                        val custom = onGet?.invoke(path, files[path])
                        if (custom != null) custom
                        else {
                            val v = files[path]
                            if (v == null) 404 to "" else 200 to v
                        }
                    }
                    "PUT" -> {
                        val v = ex.requestBody.bufferedReader().readText()
                        onPut?.invoke(path, v)
                        files[path] = v
                        puts.incrementAndGet()
                        204 to ""
                    }
                    "DELETE" -> {
                        deletes.incrementAndGet()
                        val wholeSpace = path.removePrefix("/v1/").count { it == '/' } == 0
                        if (!wholeSpace) {
                            files.remove(path)
                            204 to ""
                        } else if (ex.requestURI.query == "legacyText=1") {
                            200 to """{"complete":true,"deleted":0}"""
                        } else {
                            files.keys.removeIf { it.startsWith("$path/") }
                            204 to ""
                        }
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
        fun fileKey(contains: String): String = files.keys.first { contains in it }
        fun stop() { http.stop(0); pool.shutdownNow() }
    }

    private class Phone(base: Context, private val tag: String, clock: () -> Long) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences("$tag-$name", mode)
        override fun getApplicationContext(): Context = this
        val db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java).allowMainThreadQueries().build()
        val repo = NovelRepository(db.bookDao())
        val sync = CloudSync(this, repo).apply { textSyncClock = clock }
        val novels = NovelDataManager(repo) { sync }

        suspend fun addNovel(id: String, chapters: Int) = repo.insertBookAndChapters(
            BookEntity(id, "https://site/$id", "Novel $id", "A", "", null, null, null, chapters),
            (1..chapters).map { chapter(id, it) }
        )
        suspend fun join(url: String) {
            sync.setServiceUrl(url)
            sync.setPassword("correct horse battery").getOrThrow()
        }
        suspend fun text(chapterId: String) = repo.getChapter(chapterId)?.content
        suspend fun fullSync() {
            sync.syncNow().getOrThrow()
            sync.syncText().getOrThrow()
        }
    }

    private val base: Context = ApplicationProvider.getApplicationContext()
    private var time = System.currentTimeMillis()
    private lateinit var server: ControllableServer
    private lateinit var a: Phone
    private lateinit var b: Phone

    @Before fun setUp() {
        val t = System.nanoTime()
        server = ControllableServer()
        a = Phone(base, "hardA$t") { time }
        b = Phone(base, "hardB$t") { time }
    }

    @After fun tearDown() {
        server.stop()
        a.db.close()
        b.db.close()
    }

    private fun minutesPass(m: Int) { time += m * 60_000L }

    @Test fun overlappingMetadataSync_crossedOrder_convergesAndFlagsMetaRecheck() = runBlocking {
        a.addNovel("x", 5)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.repo.insertChapters(listOf(chapter("x", 6)))
        b.repo.insertChapters(listOf(chapter("x", 7)))

        val bothReadManifest = CountDownLatch(2)
        val bBookDone = CountDownLatch(1)
        val aManifestDone = CountDownLatch(1)
        val poolB = Executors.newCachedThreadPool()
        val httpB = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = poolB
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val (code, body) = when (ex.requestMethod) {
                    "GET" -> {
                        if ("/manifest.json" in path) {
                            bothReadManifest.countDown()
                            bothReadManifest.await(5, TimeUnit.SECONDS)
                        }
                        server.files[path]?.let { 200 to it } ?: (404 to "")
                    }
                    "PUT" -> {
                        val v = ex.requestBody.bufferedReader().readText()
                        if ("/book_" in path) {
                            server.files[path] = v
                            bBookDone.countDown()
                        } else if ("/manifest.json" in path) {
                            aManifestDone.await(5, TimeUnit.SECONDS)
                            server.files[path] = v
                        } else server.files[path] = v
                        204 to ""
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
        server.onGet = { path, _ ->
            if ("/manifest.json" in path) {
                bothReadManifest.countDown()
                bothReadManifest.await(5, TimeUnit.SECONDS)
            }
            null
        }
        server.onPut = { path, _ -> if ("/book_" in path) bBookDone.await(5, TimeUnit.SECONDS) }
        b.sync.setServiceUrl("http://127.0.0.1:${httpB.address.port}")
        try {
            coroutineScope {
                launch(Dispatchers.IO) { a.sync.syncNow().getOrThrow(); aManifestDone.countDown() }
                launch(Dispatchers.IO) { b.sync.syncNow().getOrThrow() }
            }
        } finally {
            server.onGet = null; server.onPut = null
            b.sync.setServiceUrl(server.url); httpB.stop(0); poolB.shutdownNow()
        }

        // First retry sees the mismatch and flags isMetaRecheckPending so background worker schedules a follow-up.
        a.sync.syncNow().getOrThrow()
        assertTrue("Phone A should flag background meta recheck while mismatch settles", a.sync.isMetaRecheckPending)

        repeat(4) { minutesPass(4); a.fullSync(); b.fullSync() }
        assertTrue("Phone A should have x_7", a.repo.getChapter("x_7") != null)
        assertTrue("Phone B should have x_6", b.repo.getChapter("x_6") != null)
        assertFalse("Meta recheck flag should clear once settled", a.sync.isMetaRecheckPending)
    }

    @Test fun kvLagOnNewBook_preservesRemoteBookInManifest() = runBlocking {
        a.addNovel("x", 3)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.addNovel("y", 3)
        a.sync.syncNow().getOrThrow()

        b.repo.updateBookCategory("x", "Completed")
        val yFile = ContentHash.of("y").take(16)
        server.onGet = { path, _ -> if (yFile in path && "/book_" in path) 404 to "" else null }
        b.sync.syncNow().getOrThrow()
        server.onGet = null

        val c = Phone(base, "hardC2_${System.nanoTime()}") { time }
        c.join(server.url)
        b.sync.syncNow().getOrThrow()
        assertTrue("Phone B must recover novel y after KV lag clears", b.repo.getBook("y") != null)
        assertTrue("Fresh Phone C must see novel y even while Phone A is closed", c.repo.getBook("y") != null)
        c.db.close()
    }

    @Test fun overlappingSameNovelTextSync_plusSpaceSaver_losesZeroChapters() = runBlocking {
        a.addNovel("x", 5)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.repo.insertChapters(listOf(chapter("x", 6)))
        b.repo.insertChapters(listOf(chapter("x", 7)))
        a.sync.syncNow().getOrThrow()
        b.sync.syncNow().getOrThrow()
        a.sync.syncNow().getOrThrow()

        // Force both phones to syncText() simultaneously, reading the exact same index before either commits!
        val bothReadIdx = CountDownLatch(2)
        server.onGet = { path, _ ->
            if ("/text_idx_" in path) {
                bothReadIdx.countDown()
                bothReadIdx.await(5, TimeUnit.SECONDS)
            }
            null
        }
        val idxPuts = AtomicInteger()
        server.onPut = { path, _ ->
            if ("/text_idx_" in path && idxPuts.incrementAndGet() == 2) Thread.sleep(150)
        }
        coroutineScope {
            launch(Dispatchers.IO) { a.sync.syncText().getOrThrow() }
            launch(Dispatchers.IO) { b.sync.syncText().getOrThrow() }
        }
        server.onGet = null
        server.onPut = null

        // Immediately Space-Save the newly read chapters on BOTH phones!
        a.repo.updateChapterReadStatus("x_6", true)
        a.repo.clearReadChaptersContent("x")
        b.repo.updateChapterReadStatus("x_7", true)
        b.repo.clearReadChaptersContent("x")

        repeat(6) { minutesPass(4); a.fullSync(); b.fullSync() }
        assertEquals("Phone B must still receive x_6 despite concurrent sync + Space Saver", "text 6", b.text("x_6"))
        assertEquals("Phone A must still receive x_7 despite concurrent sync + Space Saver", "text 7", a.text("x_7"))
    }

    @Test fun spaceSaver_keepsEditedChapters() = runBlocking {
        a.addNovel("x", 4)
        (1..4).forEach { a.repo.updateChapterReadStatus("x_$it", true) }
        a.repo.updateChapterContent("x_1", "my edit")

        assertEquals(1, a.repo.pruneOldReadChapters(2))
        assertEquals("my edit", a.text("x_1"))
        assertEquals("", a.text("x_2"))
        assertEquals("text 3", a.text("x_3"))
        assertEquals(2, a.repo.clearAllReadChaptersContent())
        assertEquals("my edit", a.text("x_1"))
        assertEquals("", a.text("x_4"))
        assertEquals(0, a.repo.clearReadChaptersContent("x"))
    }

    /** The restored state reaches the other phone first; undoing it must still win on both, and stay. */
    @Test fun undoneRestore_isNotBroughtBackByTheOtherPhone() = runBlocking {
        fun place(p: Phone, chapter: Int, at: Long) = p.getSharedPreferences("novel_hoarder_prefs", 0).edit()
            .putString("progress_chapter_x", "x_$chapter").putLong("progress_at_x", at).commit()
        a.addNovel("x", 4)
        a.repo.insertBook(a.repo.getBook("x")!!.copy(lastReadChapterId = "x_1", lastReadChapterNumber = 1))
        place(a, 1, 1_000)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        val backup = Phone(base, "backup${System.nanoTime()}") { time }
        backup.addNovel("x", 4)
        backup.repo.insertBook(backup.repo.getBook("x")!!.copy(title = "Backup name", lastReadChapterId = "x_4", lastReadChapterNumber = 4))
        place(backup, 4, 5_000)
        backup.repo.insertChapters(listOf(chapter("x", 2).copy(content = "backup text", hash = ContentHash.of("backup text"), isRead = true, downloadedAt = time + 60_000)))
        val zip = com.example.util.BackupRestoreManager.createLocalAutoBackup(backup, backup.repo).getOrThrow()
        com.example.util.BackupRestoreManager.withUndo(a, a.repo, { it.isSuccess }) {
            com.example.util.BackupRestoreManager.restoreLocalBackup(a, a.repo, zip)
        }.getOrThrow()
        repeat(3) { minutesPass(4); a.fullSync(); b.fullSync() }
        assertEquals("backup text", b.text("x_2"))
        assertEquals("x_4", b.repo.getBook("x")!!.lastReadChapterId)

        com.example.util.BackupRestoreManager.undoLastRestore(a, a.repo).getOrThrow()
        repeat(4) { minutesPass(4); a.fullSync(); b.fullSync() }
        for (p in listOf(a, b)) {
            assertEquals("text 2", p.text("x_2"))
            assertFalse(p.repo.getChapter("x_2")!!.isRead)
            assertEquals("x_1", p.repo.getBook("x")!!.lastReadChapterId)
            assertEquals("Novel x", p.repo.getBook("x")!!.title)
        }
        assertEquals(1, a.repo.getBook("x")!!.lastReadChapterNumber)
        backup.db.close()
    }

    /** A phone that died between uploading a novel and the list: its changes are taken in, not overwritten. */
    @Test fun novelUploadedWithoutTheList_isMergedInTheCloud() = runBlocking {
        a.addNovel("x", 3)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()
        val manifest = server.files.getValue(server.fileKey("/manifest"))
        val key = server.fileKey("/manifest")
        b.repo.updateChapterReadStatus("x_3", true)
        b.sync.syncNow().getOrThrow()
        server.files[key] = manifest // b's list never arrived

        a.repo.updateChapterReadStatus("x_1", true)
        a.sync.syncNow().getOrThrow()
        assertTrue("b's change is kept", a.repo.getChapter("x_3")!!.isRead)
        assertTrue(a.repo.getChapter("x_1")!!.isRead)
    }

    @Test fun droppedNovelFromTextManifest_receiverFindsExistingIndexWhileSenderClosed() = runBlocking {
        a.addNovel("x", 3)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.addNovel("z", 5)
        a.sync.syncNow().getOrThrow()
        b.sync.syncNow().getOrThrow()

        val manifestKey = server.fileKey(ChapterTextSync.MANIFEST_NAME)
        val oldManifest = server.files[manifestKey]!!
        a.sync.syncText().getOrThrow()
        server.files[manifestKey] = oldManifest

        // Phone A is closed. Phone B and fresh Phone C must immediately fetch all 5 chapters of z!
        b.sync.syncText().getOrThrow()
        assertEquals(5, (1..5).count { b.text("z_$it") == "text $it" })

        val c = Phone(base, "hardC4_${System.nanoTime()}") { time }
        c.join(server.url)
        c.sync.syncText().getOrThrow()
        assertEquals(5, (1..5).count { c.text("z_$it") == "text $it" })
        c.db.close()

        // After settle delay, Phone B also heals text_manifest.json so idle syncs drop back to 1 GET.
        minutesPass(4)
        b.sync.syncText().getOrThrow()
        server.gets.set(0)
        b.sync.syncText().getOrThrow()
        assertEquals("Idle sync after repair should only GET text_manifest.json", 1, server.gets.get())
    }

    @Test fun staleBundleDuringEdit_compactsAndGarbageCollectsOrphanBundles() = runBlocking {
        a.addNovel("x", 5)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        val bundleKey = server.fileKey("/text_b_")
        val oldBundle = server.files[bundleKey]!!

        a.repo.updateChapterContent("x_1", "A edit 1")
        a.sync.syncText().getOrThrow()

        b.repo.updateChapterContent("x_2", "B edit 2")
        server.onGet = { path, _ -> if (path == bundleKey) 200 to oldBundle else null }
        b.sync.syncText().getOrThrow()
        server.onGet = null

        repeat(4) { minutesPass(4); a.fullSync(); b.fullSync() }
        val bundleFiles = server.files.keys.filter { "/text_b_" in it }
        assertEquals("Orphan bundles must compact and be garbage-collected back to 1 bundle", 1, bundleFiles.size)
        assertEquals("A edit 1", b.text("x_1"))
        assertEquals("B edit 2", a.text("x_2"))

        // Quiet rounds after compaction make 0 PUTs.
        server.puts.set(0)
        repeat(3) { minutesPass(4); a.fullSync(); b.fullSync() }
        assertEquals(0, server.puts.get())
    }

    @Test fun updatedBookmarkNote_syncsToOtherPhone() = runBlocking {
        a.addNovel("x", 3)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.novels.saveBookmark("x", "x_1", 2, "Some text", "Original note")
        a.sync.syncNow().getOrThrow()
        b.sync.syncNow().getOrThrow()
        assertEquals("Original note", b.repo.getAllBookmarks().single().note)

        Thread.sleep(10)
        a.novels.saveBookmark("x", "x_1", 2, "Some text", "Updated note")
        a.sync.syncNow().getOrThrow()
        b.sync.syncNow().getOrThrow()

        assertEquals("Updated note", b.repo.getAllBookmarks().single().note)
    }

    @Test fun upgradeFromBuild121_300UnchangedNovels_makesOnlyOneGet() = runBlocking {
        val books = (1..300).map { i -> BookEntity("b$i", "https://site/b$i", "Novel $i", "A", "", null, null, null, 1) }
        val chapters = (1..300).map { i -> chapter("b$i", 1) }
        a.repo.insertBooks(books)
        a.repo.insertChapters(chapters)
        a.join(server.url)
        a.sync.syncText().getOrThrow()

        // Build 121 already stored tstate3_ + tpull2_; Build 122 reuses them with 1 GET total!
        server.gets.set(0)
        server.puts.set(0)
        a.sync.syncText().getOrThrow()
        assertEquals("Idle/upgrade sync on 300 novels must make only 1 GET (text_manifest.json)", 1, server.gets.get())
        assertEquals(0, server.puts.get())
    }

    @Test fun unpublishedKey_neverTrustsStaleIndexWhenManifestAlreadyAdvanced() = runBlocking {
        a.addNovel("x", 5)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.repo.insertChapters(listOf(chapter("x", 6)))
        a.sync.syncNow().getOrThrow()
        server.onPut = { path, _ ->
            if (ChapterTextSync.MANIFEST_NAME in path) throw java.io.IOException("simulated drop before manifest flush")
        }
        assertTrue(a.sync.syncText().isFailure)
        server.onPut = null
        val idxKey = server.fileKey("/text_idx_")
        val staleIdxA = server.files[idxKey]!!

        // Phone B adds x_7 and syncs until text_idx = S_B and text_manifest = S_B are published.
        b.repo.insertChapters(listOf(chapter("x", 7)))
        b.sync.syncNow().getOrThrow()
        b.sync.syncText().getOrThrow()
        minutesPass(4)
        b.sync.syncText().getOrThrow()
        // Now x_7 is truly in S_B on the server, so Space Saver clears it locally on Phone B.
        b.repo.updateChapterReadStatus("x_7", true)
        b.repo.clearReadChaptersContent("x")

        // Phone A adds x_8 and retries while KV serves staleIdxA even though text_manifest already says S_B!
        a.repo.insertChapters(listOf(chapter("x", 8)))
        a.sync.syncNow().getOrThrow()
        server.onGet = { path, _ -> if (path == idxKey) 200 to staleIdxA else null }
        a.sync.syncText().getOrThrow()
        server.onGet = null

        repeat(5) { minutesPass(4); a.fullSync(); b.fullSync() }
        assertEquals("Phone A must still receive B's x_7", "text 7", a.text("x_7"))
        assertEquals("Phone B must receive A's x_8", "text 8", b.text("x_8"))
    }

    @Test fun overlappingManifestWrite_preservesBookmarksRulesAndDeletions() = runBlocking {
        a.addNovel("x", 3)
        a.join(server.url); a.fullSync()
        b.join(server.url); b.fullSync()

        a.novels.saveBookmark("x", "x_1", 1, "Important line", "A's bookmark")
        b.repo.updateBookCategory("x", "Completed")

        // Realistic overlap: both phones read initial manifest_0 concurrently, then A commits
        // manifest_A while B is uploading book_x; B's pre-write re-read must merge A's bookmark
        // so neither B nor a fresh Phone C loses it even if Phone A is now closed!
        val bothReadInitialManifest = CountDownLatch(2)
        val aManifestWritten = CountDownLatch(1)
        val bManifestReads = AtomicInteger()
        val poolB = Executors.newCachedThreadPool()
        val httpB = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = poolB
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val (code, body) = when (ex.requestMethod) {
                    "GET" -> {
                        if ("/manifest.json" in path) {
                            if (bManifestReads.incrementAndGet() == 1) {
                                bothReadInitialManifest.countDown()
                                bothReadInitialManifest.await(5, TimeUnit.SECONDS)
                            } else {
                                // 2nd read (pre-write merge check) happens after A finished its manifest PUT.
                                aManifestWritten.await(5, TimeUnit.SECONDS)
                            }
                        }
                        server.files[path]?.let { 200 to it } ?: (404 to "")
                    }
                    "PUT" -> {
                        val v = ex.requestBody.bufferedReader().readText()
                        server.files[path] = v
                        204 to ""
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
        server.onGet = { path, _ ->
            if ("/manifest.json" in path && bothReadInitialManifest.count > 0) {
                bothReadInitialManifest.countDown()
                bothReadInitialManifest.await(5, TimeUnit.SECONDS)
            }
            null
        }
        b.sync.setServiceUrl("http://127.0.0.1:${httpB.address.port}")
        try {
            coroutineScope {
                launch(Dispatchers.IO) { a.sync.syncNow().getOrThrow(); aManifestWritten.countDown() }
                launch(Dispatchers.IO) { b.sync.syncNow().getOrThrow() }
            }
        } finally {
            server.onGet = null
            b.sync.setServiceUrl(server.url); httpB.stop(0); poolB.shutdownNow()
        }

        val c = Phone(base, "hardC9_${System.nanoTime()}") { time }
        c.join(server.url)
        assertEquals("Phone B must keep Phone A's bookmark", 1, b.repo.getAllBookmarks().size)
        assertEquals("Fresh Phone C must receive Phone A's bookmark", 1, c.repo.getAllBookmarks().size)
        assertEquals("Phone C must also see Phone B's shelf", "Completed", c.repo.getBook("x")?.category)
        c.db.close()
    }

    @Test fun randomizedThreePhones_withSpaceSaverBookmarksAndNewNovels_converge() = runBlocking(Dispatchers.IO) {
        val random = Random(42)
        val versions = ConcurrentHashMap<String, CopyOnWriteArrayList<Pair<Long, String?>>>()
        val pool = Executors.newCachedThreadPool()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = pool
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val (code, body) = when (ex.requestMethod) {
                    "GET" -> {
                        val asOf = time - synchronized(random) { random.nextLong(0, 45_000) }
                        versions[path]?.lastOrNull { it.first <= asOf }?.second?.let { 200 to it } ?: (404 to "")
                    }
                    "PUT" -> {
                        val v = ex.requestBody.bufferedReader().readText()
                        Thread.sleep(synchronized(random) { random.nextLong(0, 20) })
                        versions.getOrPut(path) { CopyOnWriteArrayList() }.add(time to v)
                        204 to ""
                    }
                    "DELETE" -> {
                        if (path.removePrefix("/v1/").contains('/')) {
                            versions.getOrPut(path) { CopyOnWriteArrayList() }.add(time to null)
                            204 to ""
                        } else 200 to """{"complete":true,"deleted":0}"""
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
        val phones = (0..2).map { Phone(base, "fuzz3-$it-${System.nanoTime()}") { time } }
        val expectedText = HashMap<String, String>()
        val spaceSavedByPhone = Array(3) { HashSet<String>() }
        try {
            phones[0].addNovel("x", 4)
            (1..4).forEach { expectedText["x_$it"] = "text $it" }
            for (p in phones) {
                p.join(url)
                time += 60_000
                p.fullSync()
            }
            repeat(3) { time += 60_000; phones.forEach { it.fullSync() } }

            var nextCh = 5
            var addedNovelY = false
            repeat(8) { round ->
                phones.forEachIndexed { idx, p ->
                    when {
                        !addedNovelY && idx == 1 && round == 2 -> {
                            addedNovelY = true
                            p.addNovel("y", 4)
                            (1..4).forEach { expectedText["y_$it"] = "text $it" }
                        }
                        round % 3 == 0 -> {
                            val chNum = nextCh++
                            val ch = chapter("x", chNum)
                            p.repo.insertChapters(listOf(ch))
                            expectedText[ch.id] = ch.content
                        }
                        else -> {
                            val live = expectedText.keys.filter { !p.text(it).isNullOrBlank() }
                            if (live.isNotEmpty()) {
                                val cid = live[random.nextInt(live.size)]
                                delay(2)
                                val newText = "edited r$round p$idx"
                                p.repo.updateChapterContent(cid, newText)
                                expectedText[cid] = newText
                                // Any phone that previously Space-Saved this chapter will re-download the newer edit!
                                spaceSavedByPhone.forEach { it.remove(cid) }
                            }
                        }
                    }
                    // Also update a shared bookmark note on round 4
                    if (round == 4 && idx == 0) {
                        p.novels.saveBookmark("x", "x_1", 0, "text 1", "note r4")
                    } else if (round == 6 && idx == 2) {
                        delay(5)
                        p.novels.saveBookmark("x", "x_1", 0, "text 1", "note r6")
                    }
                }
                time += random.nextLong(2_000, 120_000)
                phones.map { p -> launch { delay(random.nextLong(0, 40)); p.fullSync() } }.joinAll()

                // Periodically run Space Saver on phone 0 for an older read chapter
                if (round == 3) {
                    phones[0].repo.updateChapterReadStatus("x_1", true)
                    phones[0].repo.clearReadChaptersContent("x")
                    spaceSavedByPhone[0].add("x_1")
                }
            }

            // Settle and verify all 3 phones converge completely!
            repeat(10) { time += 240_000; phones.forEach { it.fullSync(); time += 15_000 } }
            phones.forEachIndexed { idx, p ->
                assertTrue("Phone $idx must have novel y", p.repo.getBook("y") != null)
                assertEquals("Phone $idx bookmark note", "note r6", p.repo.getAllBookmarks().single { it.id == "x_x_1_0" }.note)
                for ((cid, expected) in expectedText) {
                    if (cid in spaceSavedByPhone[idx]) continue
                    assertEquals("Phone $idx chapter $cid", expected, p.text(cid))
                }
            }
        } finally {
            http.stop(0)
            pool.shutdownNow()
            phones.forEach { it.db.close() }
        }
    }

    private companion object {
        fun chapter(book: String, n: Int) = ChapterEntity(
            id = "${book}_$n", bookId = book, chapterId = "$n", chapterNumber = n, title = "Chapter $n",
            url = "https://site/$book/$n", content = "text $n", hash = ContentHash.of("text $n")
        )
    }
}
