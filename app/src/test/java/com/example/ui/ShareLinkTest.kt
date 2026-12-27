package com.example.ui

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.MainActivity
import com.example.NovelHoarderApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** "Share" on a novel's page in a browser fills in the download screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareLinkTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun share(text: String) {
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        assertTrue(app.packageManager.queryIntentActivities(Intent(intent).setPackage(app.packageName), 0).isNotEmpty())
        Robolectric.buildActivity(MainActivity::class.java, intent.setClass(app, MainActivity::class.java)).create()
    }

    @Test fun aSharedPage_isReadyToDownload() {
        val scraping = NovelHoarderApp.getContainer(app).scraping
        scraping.scrapeBookName = "Something typed before"
        share("Lantern Road - Novel Site https://site.com/novel/lantern-road")
        assertEquals("https://site.com/novel/lantern-road", scraping.scrapeUrl)
        assertEquals("", scraping.scrapeBookName)
    }

    @Test fun textWithoutALink_isExplained() {
        share("just some words")
        assertEquals("No web link in what was shared", ShadowToast.getTextOfLatestToast())
    }
}
