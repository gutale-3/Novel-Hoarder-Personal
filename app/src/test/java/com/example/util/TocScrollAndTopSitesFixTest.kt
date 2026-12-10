package com.example.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.ChapterEntity
import com.example.data.plugin.PluginManager
import com.example.ui.components.findCurrentChapterLazyIndex
import com.example.ui.components.hiddenRunSegments
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TocScrollAndTopSitesFixTest {

    private fun chapter(num: Int, archived: Boolean = false) = ChapterEntity(
        id = "ch_$num",
        bookId = "b1",
        chapterId = "$num",
        chapterNumber = num,
        title = "Chapter $num",
        url = "https://example.com/ch/$num",
        content = "Body",
        hash = "h$num",
        isArchived = archived
    )

    // ---------- 1. Chapter Index / TOC Auto-Scroll Locator ----------

    @Test
    fun tocLocator_findsExactIndexInLargeFlatList() {
        val chapters = (1..1000).map { chapter(it) }
        val idx = findCurrentChapterLazyIndex(
            currentChapterId = "ch_642",
            subdivisionMode = TocSubdivisionMode.AS_IS,
            hiddenInPlace = false,
            hiddenSegments = emptyList(),
            flatList = chapters,
            groups = emptyList(),
            expandedGroupIds = emptySet()
        )
        assertEquals(641, idx)
    }

    @Test
    fun tocLocator_findsExactSegmentWithFoldedHiddenRuns() {
        // Chapters 1..50 hidden (folded into 1 single segment), 51..60 visible
        val hidden = (1..50).map { chapter(it, archived = true) }
        val visible = (51..60).map { chapter(it, archived = false) }
        val segments = hiddenRunSegments(visible, hidden)
        // Segment 0 = hidden run 1..50, Segment 1 = ch_51, ..., Segment 5 = ch_55
        val idx = findCurrentChapterLazyIndex(
            currentChapterId = "ch_55",
            subdivisionMode = TocSubdivisionMode.AS_IS,
            hiddenInPlace = true,
            hiddenSegments = segments,
            flatList = visible,
            groups = emptyList(),
            expandedGroupIds = emptySet()
        )
        assertEquals(5, idx)
    }

    @Test
    fun tocLocator_findsExactIndexInGroupedBatches() {
        val chapters = (1..300).map { chapter(it) }
        val groups = ChapterSubdivisionHelper.subdivideChapters(
            chapters = chapters,
            mode = TocSubdivisionMode.BATCH_CHAPTERS,
            batchSize = 50
        )
        // Active chapter is ch_175 -> sits in group index 3 (chapters 151..200)
        val activeGroupId = ChapterSubdivisionHelper.findGroupIdForChapter(groups, "ch_175")!!
        // Only the active group is expanded:
        // item 0 = header(1..50), item 1 = header(51..100), item 2 = header(101..150),
        // item 3 = header(151..200), item 4 = ch_151, ..., item 28 = ch_175
        val idx = findCurrentChapterLazyIndex(
            currentChapterId = "ch_175",
            subdivisionMode = TocSubdivisionMode.BATCH_CHAPTERS,
            hiddenInPlace = false,
            hiddenSegments = emptyList(),
            flatList = chapters,
            groups = groups,
            expandedGroupIds = setOf(activeGroupId)
        )
        assertEquals(28, idx)
    }

    // ---------- 2. WuxiaBox Real Fixture Pagination & Config ----------

    @Test
    fun wuxiabox_ignoresTotalCountBadgeAndPreservesPaginationParams() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pluginDir = File(context.filesDir, "plugins")
        pluginDir.deleteRecursively()
        pluginDir.mkdirs()
        val pm = PluginManager(context)
        val wuxiabox = pm.plugins.value.first { it.id == "wuxiabox" }

        assertEquals("WuxiaBox uses 0-indexed pagination so page=1 is page 2", 0, wuxiabox.tocFirstPage)
        assertTrue(wuxiabox.extraHosts.contains("www.wuxiabox.com"))
        assertTrue(wuxiabox.junkSelectors.isNotEmpty())

        val stream = javaClass.classLoader!!.getResourceAsStream("fixtures/wb_search.html")!!
        val doc = Jsoup.parse(stream, "UTF-8", "https://www.wuxiabox.com/e/search/result/index.php?searchid=1711")

        // Real WuxiaBox fixture has `<a title="总数"><b>1738</b></a>` AND `href="...page=86&searchid=1711"`
        // Must detect 86 (NOT 1738 / tocMaxPages=200)!
        assertEquals(86, FastHttpScraper.detectLastTocPage(doc, wuxiabox))

        val template = FastHttpScraper.findPaginationTemplateUrl(doc, wuxiabox)
        assertNotNull(template)
        val page5 = FastHttpScraper.buildPaginatedUrl(template!!, wuxiabox.tocPageParam, 5)
        assertTrue("Expected searchid preserved in $page5", page5.contains("searchid=1711"))
        assertTrue("Expected page=5 in $page5", page5.contains("page=5"))
    }

    // ---------- 3. WTR Lab Double-Hit Prevention & Selector Safety ----------

    @Test
    fun wtrlab_neverDoubleHitsViaFastHttpScraperAndUsesStrictSelectors() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pluginDir = File(context.filesDir, "plugins")
        pluginDir.deleteRecursively()
        pluginDir.mkdirs()
        val pm = PluginManager(context)
        val wtr = pm.plugins.value.first { it.id == "wtrlab" }

        val url = "https://wtr-lab.com/en/serie-1234/my-novel/chapter-5"
        assertFalse(FastHttpScraper.canTryPlugin(url, wtr))
        assertFalse(FastHttpScraper.canTryPluginBookInfo(url, wtr))
        assertFalse(FastHttpScraper.canTryPluginToc(url, wtr))
        assertFalse(FastHttpScraper.canTryGeneric(url))

        assertFalse("WTR Lab chapterBodySelector must not match generic <main>", wtr.chapterBodySelector.contains("main"))
        assertTrue(wtr.extraHosts.contains("www.wtr-lab.com"))
        assertTrue(wtr.junkSelectors.isNotEmpty())
        assertEquals(wtr.id, pm.findPluginForUrl("https://www.wtr-lab.com/en/novel/1234/my-novel")?.id)
    }

    // ---------- 4. TomatoMTL URL Parsing ----------

    @Test
    fun tomatoScraper_stripsQueryAndFragmentFromBookAndChapterIds() {
        assertEquals(
            "12345",
            TomatoScraper.parseBookId("https://tomatomtl.com/book/12345/?utm_source=share#top")
        )
        assertEquals(
            "67890",
            TomatoScraper.parseChapterId("https://tomatomtl.com/book/12345/67890?ref=abc#p10")
        )
        assertEquals(
            "12345",
            TomatoScraper.parseBookId("https://www.tomatoy.com/book/12345/67890?x=1")
        )
    }
}
