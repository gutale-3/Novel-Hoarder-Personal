package com.example.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebViewFactoryTest {
    @Test
    fun rendererCrashIsHandledSoTheAppSurvives() {
        // onRenderProcessGone must return true or Android kills the host app with the renderer.
        assertTrue(WebViewFactory.SafeWebViewClient().onRenderProcessGone(null, null))
    }

    @Test
    @Suppress("DEPRECATION")
    fun safeWebViewClientUpgradesRemoteHttpAndStopsRedirectLoops() {
        val urls = mutableListOf<String>()
        val blockedMessages = mutableListOf<String>()
        val client = WebViewFactory.SafeWebViewClient(
            onUrlChanged = { urls += it },
            onBlockedInsecureSite = { blockedMessages += it }
        )

        // First attempt on legacy http:// upgrades to https://
        assertTrue(client.shouldOverrideUrlLoading(null, "http://legacy.example.com/ch/1"))
        assertEquals(listOf("https://legacy.example.com/ch/1"), urls)
        assertTrue(blockedMessages.isEmpty())

        // If the server bounces right back to http://, stop looping and explain HTTPS requirement
        assertTrue(client.shouldOverrideUrlLoading(null, "http://legacy.example.com/ch/1"))
        assertEquals(listOf(SecureUrls.HTTPS_ONLY_EXPLANATION), blockedMessages)

        // External ad/app schemes must always be blocked
        assertTrue(client.shouldOverrideUrlLoading(null, "intent://evil.app/#Intent;end"))
        assertTrue(client.shouldOverrideUrlLoading(null, "market://details?id=evil"))
    }
}
