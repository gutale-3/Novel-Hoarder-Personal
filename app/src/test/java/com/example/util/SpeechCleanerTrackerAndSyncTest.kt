package com.example.util

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.*
import com.example.data.plugin.PluginConfig
import com.example.data.plugin.PluginManager
import com.example.data.repository.NovelRepository
import com.example.data.scraper.NovelSearch
import com.example.data.sync.CloudSync
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeechCleanerTrackerAndSyncTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repository: NovelRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = NovelRepository(db.bookDao())
        context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("tts_pronunciation_rules", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("tts_audio_queue", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------- 1. Smart TTS Speech Cleaner ----------

    @Test
    fun speechCleaner_skipsDividersStripsUrlsAndExpandsMtlAbbreviations() {
        assertEquals("", TtsSpeechCleaner.cleanForSpeech("==========", enabled = true, skipStatBoxes = false))
        assertEquals("", TtsSpeechCleaner.cleanForSpeech("* * * * *", enabled = true, skipStatBoxes = false))
        assertEquals("", TtsSpeechCleaner.cleanForSpeech("~~~~~~~~~", enabled = true, skipStatBoxes = false))

        val cleaned = TtsSpeechCleaner.cleanForSpeech(
            "TL: Lin Feng reached Lv. 99 in Ch. 412 of Vol. 3, ranked No. 1 with 10,000+ power! Visit https://spam.example.com/ad now.",
            enabled = true,
            skipStatBoxes = false
        )
        assertTrue(cleaned.startsWith("Translator note:"))
        assertTrue(cleaned.contains("Level 99"))
        assertTrue(cleaned.contains("Chapter 412"))
        assertTrue(cleaned.contains("Volume 3"))
        assertTrue(cleaned.contains("Number 1"))
        assertTrue(cleaned.contains("10,000 plus"))
        assertFalse(cleaned.contains("https://"))
    }

    @Test
    fun speechCleaner_litRpgStatBoxToggleWorks() {
        val statLine = "HP: 1200/1200 | MP: 500/500 | STR: 88"
        val statusHeader = "[Status Window]"
        val prose = "He gripped the rusted sword and stepped into the mist."

        assertNotEquals("", TtsSpeechCleaner.cleanForSpeech(statLine, enabled = true, skipStatBoxes = false))
        assertEquals("", TtsSpeechCleaner.cleanForSpeech(statLine, enabled = true, skipStatBoxes = true))
        assertEquals("", TtsSpeechCleaner.cleanForSpeech(statusHeader, enabled = true, skipStatBoxes = true))
        assertEquals(prose, TtsSpeechCleaner.cleanForSpeech(prose, enabled = true, skipStatBoxes = true))
    }

    // ---------- 2. Offline Character & Term Tracker ----------

    @Test
    fun termTracker_extractsCandidateNamesAndBuildsFirstAndRecentReport() {
        val para = "Suddenly, Elder Zhang glared at Lin Feng from across the Azure Dragon Sect courtyard."
        val candidates = CharacterTermTracker.extractCandidateTerms(para)
        assertTrue("Expected Elder Zhang in $candidates", candidates.contains("Elder Zhang"))
        assertTrue("Expected Lin Feng in $candidates", candidates.contains("Lin Feng"))

        val ch1 = ChapterEntity(
            id = "c1", bookId = "b1", chapterId = "1", chapterNumber = 1,
            title = "Chapter 1: Awakening", url = "https://ex/1",
            content = "Rain poured outside.\n\nElder Zhang handed Lin Feng a jade token.\n\nThe gate closed.",
            hash = "h1"
        )
        val ch12 = ChapterEntity(
            id = "c12", bookId = "b1", chapterId = "12", chapterNumber = 12,
            title = "Chapter 12: Trial", url = "https://ex/12",
            content = "Elder Zhang nodded twice. Elder Zhang smiled coldly.",
            hash = "h12"
        )
        val deletedCh = ChapterEntity(
            id = "c99", bookId = "b1", chapterId = "99", chapterNumber = 99,
            title = "Deleted", url = "https://ex/99",
            content = "Elder Zhang should be ignored here.",
            hash = "h99", isDeleted = true
        )

        val report = CharacterTermTracker.analyze("Elder Zhang", listOf(ch12, ch1, deletedCh))
        assertEquals(3, report.totalMentions)
        assertEquals(2, report.chapterCount)
        assertEquals("c1", report.firstMention?.chapterId)
        assertEquals(1, report.firstMention?.paragraphIndex)
        assertEquals("c12", report.recentAppearances.first().chapterId)
        assertEquals(2, report.recentAppearances.first().matchCountInChapter)
    }

    // ---------- 3. FastHttpScraper Book Info, TOC, Search & GB18030 ----------

    @Test
    fun fastHttpScraper_extractsPluginBookInfoTocPaginationAndSearch() {
        val cfg = PluginConfig(
            id = "novelfull",
            name = "NovelFull",
            baseUrl = "novelfull.com",
            titleSelector = "h3.title",
            authorSelector = ".info a",
            synopsisSelector = ".desc-text",
            coverSelector = ".book img",
            chapterListSelector = "ul.list-chapter li a",
            tocPaginationMode = "query",
            tocPageParam = "page",
            tocFirstPage = 1,
            tocLastPageSelector = "ul.pagination a"
        )
        val html = """
            <html><head><title>Martial Peak</title></head><body>
              <div class="book"><img data-src="/covers/mp.jpg" /></div>
              <h3 class="title">Martial Peak</h3>
              <div class="info"><a href="/author/momo">Momo</a></div>
              <div class="desc-text">The journey to the martial peak is lonely.</div>
              <ul class="list-chapter">
                <li><a href="/martial-peak/chapter-1.html">Chapter 1: Sweeping</a></li>
                <li><a href="/martial-peak/chapter-2.html">Chapter 2: Black Book</a></li>
              </ul>
              <ul class="pagination">
                <li><a href="/martial-peak.html?page=1">1</a></li>
                <li><a href="/martial-peak.html?page=7">Last</a></li>
              </ul>
            </body></html>
        """.trimIndent()

        val book = FastHttpScraper.extractPluginBookInfo(html, "https://novelfull.com/martial-peak.html", cfg, "b-mp")
        assertNotNull(book)
        assertEquals("Martial Peak", book!!.title)
        assertEquals("Momo", book.author)
        assertEquals("https://novelfull.com/covers/mp.jpg", book.coverUrl)

        val doc = Jsoup.parse(html, "https://novelfull.com/martial-peak.html")
        val entries = FastHttpScraper.extractTocEntriesFromDoc(doc, cfg.chapterListSelector)
        assertEquals(2, entries.size)
        assertEquals(7, FastHttpScraper.detectLastTocPage(doc, cfg))
        assertEquals(
            "https://novelfull.com/martial-peak.html?page=3",
            FastHttpScraper.buildPaginatedUrl("https://novelfull.com/martial-peak.html?page=1", "page", 3)
        )

        val searchHtml = """
            <html><body>
              <div class="list-novel">
                <div class="row">
                  <img data-src="/img/a.jpg" />
                  <h3><a href="/novel-book/shadow-slave">Shadow Slave</a></h3>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val searchSource = NovelSearch.SearchSource(
            key = "novelbin",
            name = "NovelBin",
            urlTemplate = "https://novelbin.me/search?keyword={query}",
            resultSelector = ".list-novel .row h3 a",
            bookUrlRegex = "/novel-book/"
        )
        val results = FastHttpScraper.extractSearchResults(searchHtml, "https://novelbin.me/search?keyword=shadow", searchSource)
        assertNotNull(results)
        assertEquals(1, results!!.size)
        assertEquals("Shadow Slave", results[0].title)
        assertEquals("https://novelbin.me/novel-book/shadow-slave", results[0].url)
        assertEquals("https://novelbin.me/img/a.jpg", results[0].cover)
    }

    @Test
    fun fastHttpScraper_detectsGb18030CharsetForChineseRawSites() {
        val gbkHtml = "<meta charset=\"gbk\"><title>测试</title>".toByteArray(Charsets.ISO_8859_1)
        assertEquals("GB18030", FastHttpScraper.detectCharset("text/html", gbkHtml).name())
        val utf8Html = "<meta charset=\"utf-8\"><title>Test</title>".toByteArray(Charsets.UTF_8)
        assertEquals("UTF-8", FastHttpScraper.detectCharset("text/html; charset=utf-8", utf8Html).name())
    }

    // ---------- 4. Full Two-Phone Rules, Presets, Queue & Active Spot Sync ----------

    @Test
    fun cloudSync_mergesGlossaryPronunciationTextRulesTtsPresetsQueueAndActivePosition() = runBlocking {
        // Phone A creates a book, rules, presets, queue, and reads to ch2 para 14
        val book = BookEntity(
            id = "b_sync",
            url = "https://novelbin.me/novel-book/test",
            title = "Eternal Sword",
            author = "Author A",
            synopsis = "Synopsis",
            coverUrl = null,
            coverLocalPath = null,
            lastReadChapterId = "ch2",
            lastReadChapterNumber = 2,
            totalChapters = 2
        )
        repository.insertBook(book)
        repository.insertChapters(
            listOf(
                ChapterEntity(id = "ch1", bookId = "b_sync", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://ex/1", content = "One", hash = "1"),
                ChapterEntity(id = "ch2", bookId = "b_sync", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://ex/2", content = "Two", hash = "2")
            )
        )
        repository.insertGlossary(GlossaryEntity(bookId = "b_sync", originalText = "Xiao Yan", replacementText = "Xiao Yan (MC)"))
        repository.insertReplacementRule(TextReplacementRuleEntity(bookId = "b_sync", pattern = "daoist", replacement = "Daoist"))
        PronunciationRules.addOrUpdate(context, "b_sync", PronunciationRules.Rule("Qi", "Chee", true))
        PronunciationRules.addOrUpdate(context, null, PronunciationRules.Rule("MTL", "Machine Translation", true))
        AudioQueueManager.enqueue(context, "b_sync")

        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("progress_chapter_b_sync", "ch2")
            .putInt("progress_para_b_sync_ch2", 14)
            .putLong("progress_at_b_sync", 5000L)
            .putFloat("tts_speed_b_sync", 1.75f)
            .putFloat("tts_pitch_b_sync", 0.9f)
            .putString("tts_voice_b_sync", "en-us-x-sfg-local")
            .commit()

        val phoneA = CloudSync(context, repository)
        val snap = phoneA.snapshot()

        // Wipe local state to simulate Phone B already having the book open on ch1 para 2
        db.close()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = NovelRepository(db.bookDao())
        repository.insertBook(book.copy(lastReadChapterId = "ch1", lastReadChapterNumber = 1))
        repository.insertChapters(
            listOf(
                ChapterEntity(id = "ch1", bookId = "b_sync", chapterId = "1", chapterNumber = 1, title = "Ch 1", url = "https://ex/1", content = "One", hash = "1"),
                ChapterEntity(id = "ch2", bookId = "b_sync", chapterId = "2", chapterNumber = 2, title = "Ch 2", url = "https://ex/2", content = "Two", hash = "2")
            )
        )
        prefs.edit().clear()
            .putString("active_reading_book_id", "b_sync")
            .putString("active_reading_chapter_id", "ch1")
            .putInt("active_reading_para_index", 2)
            .putString("progress_chapter_b_sync", "ch1")
            .putInt("progress_para_b_sync_ch1", 2)
            .putLong("progress_at_b_sync", 1000L)
            .commit()
        context.getSharedPreferences("tts_pronunciation_rules", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("tts_audio_queue", Context.MODE_PRIVATE).edit().clear().commit()
        AudioQueueManager.load(context)

        val phoneB = CloudSync(context, repository)
        val summary = phoneB.merge(snap)

        assertEquals(1, summary.positionsUpdated)
        assertEquals("ch2", prefs.getString("progress_chapter_b_sync", null))
        assertEquals(14, prefs.getInt("progress_para_b_sync_ch2", -1))
        // Active session aligned immediately too
        assertEquals("ch2", prefs.getString("active_reading_chapter_id", null))
        assertEquals(14, prefs.getInt("active_reading_para_index", -1))
        // Handoff offer emitted for in-Reader banner
        assertEquals("ch2", phoneB.handoffOffer.value?.chapterId)
        assertEquals(14, phoneB.handoffOffer.value?.paragraphIndex)
        // Glossary, Text Rules, Pronunciation, TTS Presets & Audio Queue synced
        assertEquals(1, repository.getGlossary("b_sync").size)
        assertEquals("Xiao Yan", repository.getGlossary("b_sync").first().originalText)
        assertEquals(1, repository.getAllReplacementRules().size)
        assertEquals("daoist", repository.getAllReplacementRules().first().pattern)
        assertEquals("Chee", PronunciationRules.load(context, "b_sync").first().spoken)
        assertEquals("Machine Translation", PronunciationRules.load(context, null).first().spoken)
        assertEquals(1.75f, prefs.getFloat("tts_speed_b_sync", 0f), 0.01f)
        assertEquals(0.9f, prefs.getFloat("tts_pitch_b_sync", 0f), 0.01f)
        assertEquals("en-us-x-sfg-local", prefs.getString("tts_voice_b_sync", null))
        assertEquals(listOf("b_sync"), AudioQueueManager.load(context))
    }

    // ---------- 5. New & Upgraded Bundled Novel Sources ----------

    @Test
    fun bundledPlugins_includeNewSourcesAndSearchTemplates() {
        val pluginDir = File(context.filesDir, "plugins")
        pluginDir.deleteRecursively()
        pluginDir.mkdirs()
        val pm = PluginManager(context)
        val byId = pm.plugins.value.associateBy { it.id }

        for (id in listOf("fanmtl", "novelhi", "freewebnovel", "novelfull", "royalroad", "scribblehub", "ranobes")) {
            val plugin = byId[id]
            assertNotNull("Expected bundled plugin '$id'", plugin)
            assertTrue("Expected searchUrlTemplate on '$id'", plugin!!.searchUrlTemplate.isNotBlank())
            assertTrue("Expected searchResultSelector on '$id'", plugin.searchResultSelector.isNotBlank())
            assertTrue("Expected browseUrl on '$id'", plugin.browseUrl.isNotBlank())
        }
    }
}
