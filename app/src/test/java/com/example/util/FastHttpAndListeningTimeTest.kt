package com.example.util

import com.example.data.plugin.PluginConfig
import org.junit.Assert.*
import org.junit.Test

class FastHttpAndListeningTimeTest {

    private val samplePlugin = PluginConfig(
        id = "novelsite",
        name = "Sample Site",
        baseUrl = "https://example.com",
        chapterTitleSelector = "h1.ch-title",
        chapterBodySelector = "#chapter-body",
        junkSelectors = listOf(".promo-box")
    )

    @Test
    fun fastHttpExtractsPluginChapterAndStripsJunk() {
        val bodyParagraphs = (1..5).joinToString("\n") {
            "<p>Paragraph $it describes Lin Feng advancing through the misty mountain valley with calm determination.</p>"
        }
        val html = """
            <html>
              <head><title>Chapter 12 | Sample Site</title></head>
              <body>
                <h1 class="ch-title">Chapter 12: Into the Mist</h1>
                <div id="chapter-body">
                  $bodyParagraphs
                  <div class="promo-box">Read faster at spam-site.com!</div>
                  <script>console.log("ignore me")</script>
                </div>
              </body>
            </html>
        """.trimIndent()

        val result = FastHttpScraper.extractPluginChapter(html, "https://example.com/ch/12", samplePlugin)
        assertNotNull(result)
        val (title, body) = result!!
        assertEquals("Chapter 12: Into the Mist", title)
        assertTrue(body.contains("Paragraph 1 describes Lin Feng"))
        assertTrue(body.contains("Paragraph 5 describes Lin Feng"))
        assertFalse(body.contains("spam-site.com"))
        assertFalse(body.contains("console.log"))
    }

    @Test
    fun fastHttpBailsOutOnCloudflareChallengeForWebViewFallback() {
        val cfHtml = """
            <html>
              <head><title>Just a moment...</title></head>
              <body>
                <div id="challenge-running">Checking if the site connection is secure. Verify you are human.</div>
              </body>
            </html>
        """.trimIndent()

        assertNull(FastHttpScraper.extractPluginChapter(cfHtml, "https://example.com/ch/12", samplePlugin))
        assertNull(FastHttpScraper.extractGenericChapter(cfHtml, "https://example.com/ch/12"))
    }

    @Test
    fun fastHttpSkipsSpaHashUrlsAndCustomChapterJsPlugins() {
        assertFalse(FastHttpScraper.canTryPlugin("https://tomatomtl.com/#/book/1/ch/2", samplePlugin))
        val jsPlugin = samplePlugin.copy(customChapterJs = "(() => ({ ready: true }))()")
        assertFalse(FastHttpScraper.canTryPlugin("https://example.com/ch/1", jsPlugin))
        assertTrue(FastHttpScraper.canTryPlugin("https://example.com/ch/1", samplePlugin))
    }

    @Test
    fun fastHttpExtractsGenericChapterWhenClean() {
        val paragraphs = (1..6).joinToString("\n") {
            "<p>Section $it of the ancient chronicle revealed a forgotten sword technique buried beneath the temple.</p>"
        }
        val html = """
            <html>
              <head><title>Ch 44 - Ancient Sword | NovelBin</title></head>
              <body>
                <h1>Chapter 44: Ancient Sword</h1>
                <div id="chr-content">
                  $paragraphs
                  <div class="ads">Buy gold now</div>
                </div>
              </body>
            </html>
        """.trimIndent()

        val result = FastHttpScraper.extractGenericChapter(html, "https://novelbin.com/b/ch-44")
        assertNotNull(result)
        assertEquals("Chapter 44: Ancient Sword", result!!.first)
        assertTrue(result.second.contains("Section 6 of the ancient chronicle"))
        assertFalse(result.second.contains("Buy gold now"))
    }

    @Test
    fun listeningTimeEstimatorScalesWithPerNovelSpeedAndActualChars() {
        // 10 chapters, ~85,800 chars ≈ 16,500 words -> at 165 wpm (1.0x) = 100 mins = 1h 40m
        val at1x = ListeningTimeEstimator.estimatePure(
            chaptersLeft = 10,
            downloadedUnreadCount = 10,
            downloadedUnreadChars = 85_800L,
            speed = 1.0f
        )
        assertEquals(100, at1x.offlineMinutesLeft)
        assertEquals("~1h 40m", at1x.label)

        // At 2.0x speed -> 50 mins
        val at2x = ListeningTimeEstimator.estimatePure(
            chaptersLeft = 10,
            downloadedUnreadCount = 10,
            downloadedUnreadChars = 85_800L,
            speed = 2.0f
        )
        assertEquals(50, at2x.offlineMinutesLeft)
        assertEquals("~50m at 2x", at2x.label)

        // Caught up -> null label
        val caughtUp = ListeningTimeEstimator.estimatePure(
            chaptersLeft = 0,
            downloadedUnreadCount = 0,
            downloadedUnreadChars = 0L,
            speed = 1.5f
        )
        assertNull(caughtUp.label)
    }
}
