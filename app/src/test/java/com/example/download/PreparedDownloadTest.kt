package com.example.download

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.NovelHoarderApp
import com.example.data.plugin.PluginConfig
import com.example.data.scraper.ChapterPrefetcher
import com.example.viewmodel.MissingChapter
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Downloading several chapters at once, against a small web site on this computer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PreparedDownloadTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val container get() = NovelHoarderApp.getContainer(app)

    @Before fun work() { runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) } }

    @Test fun chaptersArriveInOrder_andNeverMoreThanThreeAtOnce(): Unit = runBlocking {
        val now = AtomicInteger(); val most = AtomicInteger()
        val p = ChapterPrefetcher(currentCoroutineContext(), gapMs = { 1L }) { url ->
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf); delay(30); now.decrementAndGet(); url to "text of $url"
        }
        val urls = (1..12).map { "u$it" }
        val got = urls.mapIndexed { i, u -> p.prepare(urls.drop(i)); p.take(u) }
        p.close()
        assertEquals(urls.map { it to "text of $it" }, got)
        assertEquals(3, most.get())
    }

    @Test fun aPageThatCantBeRead_stopsLoadingAhead_untilTenChaptersWentWell(): Unit = runBlocking {
        val asked = mutableListOf<String>()
        val p = ChapterPrefetcher(currentCoroutineContext(), parallel = 1, gapMs = { 0L }) { synchronized(asked) { asked += it }; null }
        p.prepare(listOf("a")); assertNull(p.take("a")); assertFalse(p.isWorking)
        p.prepare(listOf("b")); assertNull(p.take("b")); assertEquals(listOf("a"), asked)
        repeat(9) { p.savedNormally() }; assertFalse(p.isWorking)
        p.savedNormally(); assertTrue(p.isWorking)
        repeat(2) { p.prepare(listOf("c")); p.take("c"); repeat(10) { p.savedNormally() } }
        p.prepare(listOf("d")); p.take("d"); repeat(50) { p.savedNormally() }
        assertFalse("gives up after three tries", p.isWorking)
        p.close()
    }

    @Test fun wholeDownload_savesEveryChapter_severalAtOnce() {
        val pool = Executors.newCachedThreadPool(); val now = AtomicInteger(); val most = AtomicInteger()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply { executor = pool }
        http.createContext("/") { x ->
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            Thread.sleep(1200)
            val n = x.requestURI.path.substringAfter("/c/", "").toIntOrNull()
            val html = if (n == null) "<html><h1>Test Novel</h1>" + (1..12).joinToString("") { "<a class='ch' href='/c/$it'>Chapter $it</a>" } + "x".repeat(300) + "</html>"
                else "<html><h1>Chapter $n</h1><article>" + (1..12).joinToString("") { "<p>Chapter $n has line $it with enough ordinary words to count as text.</p>" } + "</article></html>"
            now.decrementAndGet()
            x.responseHeaders.add("Content-Type", "text/html"); val b = html.toByteArray()
            x.sendResponseHeaders(200, b.size.toLong()); x.responseBody.write(b)
            x.close()
        }
        http.start()
        val site = "http://127.0.0.1:${http.address.port}"
        try {
            runBlocking {
                container.pluginManager.savePluginConfig(
                    PluginConfig(id = "local", name = "Local", baseUrl = "127.0.0.1", chapterListSelector = "a.ch", chapterBodySelector = "article", chapterTitleSelector = "h1")
                ).getOrThrow()
            }
            val s = container.scraping
            s.scrapeUrl = "$site/novel"; s.scrapeBookName = "Test Novel"
            s.missingChaptersToScrape = (1..12).map { MissingChapter("$site/c/$it", it) }
            val start = System.nanoTime()
            s.startScrapingMissing()
            val end = System.currentTimeMillis() + 60_000
            while (s.isScraping && System.currentTimeMillis() < end) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20) }
            println("DOWNLOAD 12 chapters ${(System.nanoTime() - start) / 1_000_000} ms, ${s.scrapingStatus}")
            assertFalse("still running: ${s.scrapeLogs.value.takeLast(5)}", s.isScraping)
            val chapters = runBlocking { container.repository.getAllBooks().single { it.title == "Test Novel" }.let { container.repository.getChapters(it.id) } }
            assertEquals((1..12).toList(), chapters.map { it.chapterNumber })
            chapters.forEach { assertTrue(it.content, it.content.contains("Chapter ${it.chapterNumber} has line 12")) }
            assertTrue("loaded ${most.get()} at once", most.get() in 2..3)
            assertEquals(emptyList<Any>(), s.failedDownloads)
        } finally { http.stop(0); pool.shutdownNow() }
    }

    @Test fun failuresAreKeptPerNovel_untilThatChapterIsTriedAgain() {
        val s = container.scraping
        fun ch(vararg n: Int) = n.map { MissingChapter("x/$it", it) }
        s.saveRetry("novelA", "A", ch(3, 5), setOf("x/3", "x/4", "x/5"))
        s.saveRetry("novelB", "B", ch(9), setOf("x/9"))
        assertEquals(listOf("B", "A"), s.failedDownloads.map { it.title })
        // Downloading only new chapters of A says nothing about its old failures.
        s.saveRetry("novelA", "A", emptyList(), setOf("x/6", "x/7"))
        assertEquals(listOf(3, 5), s.failedDownloads.single { it.title == "A" }.chapters.map { it.chapterNumber })
        s.saveRetry("novelA", "A", ch(8), setOf("x/3", "x/8"))
        assertEquals(listOf(5, 8), s.failedDownloads.single { it.title == "A" }.chapters.map { it.chapterNumber })
        val again = com.example.viewmodel.ScrapingManager(app, container.repository, container.settings, container.appScope)
        assertEquals(s.failedDownloads, again.failedDownloads)
        s.saveRetry("novelA", "A", emptyList(), setOf("x/5", "x/8"))
        s.forgetFailed(s.failedDownloads.single())
        assertTrue(s.failedDownloads.isEmpty())
    }

    @Test fun failuresSavedByOlderVersionsAreKept() {
        app.getSharedPreferences("download_retry", 0).edit().clear().putString("url", "u").putString("title", "Old")
            .putString("items", """[{"url":"x/2","number":2}]""").commit()
        val s = com.example.viewmodel.ScrapingManager(app, container.repository, container.settings, container.appScope)
        assertEquals("Old", s.failedDownloads.single().title)
        assertEquals(2, s.failedDownloads.single().chapters.single().chapterNumber)
    }
}
