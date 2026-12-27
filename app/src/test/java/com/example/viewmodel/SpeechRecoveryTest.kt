package com.example.viewmodel

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.example.NovelHoarderApp
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** An engine that refuses speech until it has been restarted [refuseUntilEngine] times. */
@Implements(TextToSpeech::class)
class FlakyEngine : org.robolectric.shadows.ShadowTextToSpeech() {
    companion object {
        var engines = 0
        var refuseUntilEngine = 0
        val accepted = mutableListOf<String>()
        val volumes = mutableListOf<Float>()
    }

    private val number = ++engines

    @Implementation
    override fun speak(text: CharSequence?, queueMode: Int, params: Bundle?, id: String?): Int {
        if (number < refuseUntilEngine) return TextToSpeech.ERROR
        accepted += id.orEmpty()
        if (id.orEmpty().startsWith("unit_")) volumes += params!!.getFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME)
        return TextToSpeech.SUCCESS
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [FlakyEngine::class])
class SpeechRecoveryTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val book = BookEntity("b", "https://s/b", "B", "A", "", null, null, null, 1)
    private val chapter = ChapterEntity("b_1", "b", "1", 1, "One", "https://s/b/1", "First.\nSecond.", hash = "h")

    private fun idle() = repeat(60) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }

    private fun play(refuseUntil: Int, voice: String = "default_system", then: (TtsPlaybackManager) -> Unit) {
        FlakyEngine.engines = 0
        FlakyEngine.refuseUntilEngine = refuseUntil
        FlakyEngine.accepted.clear()
        app.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE).edit()
            .putString("tts_selected_voice", voice).commit()
        val container = NovelHoarderApp.getContainer(app)
        runBlocking { container.repository.insertBookAndChapters(book, listOf(chapter)) }
        container.tts.speak(chapter.content, book, chapter)
        // The fake reports readiness only when told to, like a real engine starting up.
        repeat(6) {
            idle()
            container.tts.tts?.let { t ->
                if (!container.tts.isTtsReady) shadowOf(t).onInitListener.onInit(TextToSpeech.SUCCESS)
            }
        }
        idle()
        then(container.tts)
    }

    @Test fun healthyEngine_speaksWithoutRestarting() = play(0) {
        assertTrue(it.ttsIsPlaying)
        assertEquals(1, FlakyEngine.engines)
        assertTrue(FlakyEngine.accepted.any { id -> id.startsWith("unit_") })
    }

    @Test fun deadEngine_isRestartedAndKeepsSpeaking() = play(2) {
        assertTrue(it.ttsIsPlaying)
        assertEquals(2, FlakyEngine.engines)
        assertTrue(FlakyEngine.accepted.any { id -> id.startsWith("unit_") })
    }

    @Test fun brokenVoice_fallsBackToTheDefaultWithoutForgettingTheChoice() = play(0, "default_en_gb") {
        assertEquals("default_en_gb", it.selectedVoiceId)
        it.recoverSpeech(engineRefused = false)
        idle()
        assertTrue(it.ttsIsPlaying)
        assertEquals("default_system", it.selectedVoiceId)
        assertEquals("default_en_gb", app.getSharedPreferences("novel_hoarder_prefs", 0).getString("tts_selected_voice", null))
    }

    @Test fun engineThatNeverWorks_pausesInsteadOfRestartingForever() = play(99) {
        assertFalse(it.ttsIsPlaying)
        assertTrue(it.ttsIsPaused)
        assertTrue("${FlakyEngine.engines} engines", FlakyEngine.engines <= 2)
    }

    @Test fun volumeButtonDuringTheFade_bringsTheVoiceBackAtFullVolume() = play(0) {
        it.startSleepTimer(30)
        it.sleepTimerRemainingSeconds = 40
        it.startSleepTimerCountdown()
        idle()
        FlakyEngine.volumes.clear()
        it.refreshCurrentPlayback(); idle()
        assertEquals("one paragraph at a time while it fades", 1, FlakyEngine.volumes.size)
        assertTrue("${FlakyEngine.volumes}", FlakyEngine.volumes.single() in 0.3f..0.7f)

        FlakyEngine.volumes.clear()
        app.getSystemService(android.media.AudioManager::class.java).run {
            val v = getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            setStreamVolume(android.media.AudioManager.STREAM_MUSIC, if (v > 3) v - 1 else v + 1, 0)
        }
        // The countdown notices by itself, a second later.
        repeat(4) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300)); idle() }
        assertTrue("${it.sleepTimerRemainingSeconds}", it.sleepTimerRemainingSeconds!! in 900..945)
        assertEquals("both paragraphs again, at full volume", listOf(1f, 1f), FlakyEngine.volumes)
        it.startSleepTimer(0)
    }
}
