package com.example.util

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.NovelHoarderApp
import com.example.data.sync.CloudSync
import com.example.data.sync.SyncDevice
import com.example.data.sync.SyncDevices
import com.example.data.sync.SyncHistory
import com.example.ui.components.wordAt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EverydayHelpersTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun sharedLink_isFoundInWhatBrowsersShare() {
        assertEquals("https://site.com/novel/x?a=1", SharedLink.find("Read this!\nhttps://site.com/novel/x?a=1"))
        assertEquals("https://site.com/n", SharedLink.find("(see https://site.com/n)."))
        assertNull(SharedLink.find("no link here")); assertNull(SharedLink.find(null))
    }

    @Test fun wordAt_leavesOutPunctuation() {
        val text = "“Don't go,” said the half-elf."
        fun word(at: String) = wordAt(text, text.indexOf(at))?.let { text.substring(it) }
        assertEquals("Don't", word("n't")); assertEquals("go", word("go")); assertEquals("half-elf", word("elf"))
        assertNull(word(",")); assertNull(wordAt(text, text.length)); assertNull(wordAt("", 0))
    }

    @Test fun volumeButton_addsTimeOnce_inTheLastMinuteOnly() {
        val audio = app.getSystemService(android.media.AudioManager::class.java)
        fun volume(v: Int) = audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, 0)
        val tts = NovelHoarderApp.getContainer(app).tts
        fun tick(left: Int): Boolean { tts.sleepTimerRemainingSeconds = left; return tts.extendIfVolumeChanged(left) }
        volume(5)
        tts.startSleepTimer(30); tts.ttsIsPlaying = true
        tick(300); volume(6)
        assertFalse("too early", tick(200))
        assertFalse("changed before the last minute", tick(60))
        volume(5); assertTrue(tick(40))
        assertEquals(40 + 15 * 60, tts.sleepTimerRemainingSeconds)
        assertEquals("the chosen time stays", 30, tts.sleepTimerMinutes)
        volume(4); assertFalse("only once", tts.extendIfVolumeChanged(930)); tts.onVolumeKey()
        assertEquals(940, tts.sleepTimerRemainingSeconds)

        // The next last minute works again, with the time that was chosen in the settings.
        tts.updateVolumeKeyExtraMinutes(25)
        assertFalse(tick(59)); tts.onVolumeKey()
        assertEquals(59 + 25 * 60, tts.sleepTimerRemainingSeconds)
        tts.updateVolumeKeyExtraMinutes(500); assertEquals(60, tts.volumeKeyExtraMinutes)
        tts.updateVolumeKeyExtendsTimer(false); tick(50); volume(9); assertFalse(tick(49))
        tts.updateVolumeKeyExtendsTimer(true); tts.updateVolumeKeyExtraMinutes(15)
        tts.ttsIsPlaying = false; tts.startSleepTimer(0)
    }

    @Test fun aNovelsOwnLook_staysWithIt_andTravelsInABackup() {
        val s = NovelHoarderApp.getContainer(app).settings
        s.updateFontSize(18); s.updateReaderTheme("sepia")
        s.setOwnLook("b1", true)
        s.updateFontSize(26); s.updateReaderLineHeight(2f)
        s.useLookOf(null)
        assertEquals(18, s.readerFontSize)
        s.updateReaderTheme("light")
        s.useLookOf("b2"); assertEquals(18, s.readerFontSize); assertNull(s.lookBookId)
        s.useLookOf("b1")
        assertEquals(26, s.readerFontSize)
        assertEquals("what wasn't changed follows the general look", "light", s.readerTheme)
        s.useLookOf(null)

        val backup = JSONObject().also { BackupExtrasCodec.writeExtrasToJson(app, emptyList(), it) }
        s.setOwnLook("b1", false); s.useLookOf("b1"); assertEquals(18, s.readerFontSize)
        BackupExtrasCodec.restoreExtrasFromJson(app, JSONObject(backup.toString()))
        s.useLookOf("b1")
        assertEquals(26, s.readerFontSize); assertEquals(2f, s.readerLineHeight, 0f)
        s.setOwnLook("b1", false)
    }

    @Test fun deviceSummary_isPlain() {
        fun d(name: String, n: Int, lib: String, own: Boolean = false) = SyncDevice(name, name, n, lib, 1, own)
        assertEquals("Both devices have the same 21 novels.", SyncDevices.summary(listOf(d("Phone", 21, "L", true), d("Tab", 21, "L"))))
        assertTrue(SyncDevices.summary(listOf(d("Phone", 21, "L", true), d("Tab", 21, "M"))).contains("open Inkvault on Tab"))
        assertTrue(SyncDevices.summary(listOf(d("Phone", 1, "L", true))).startsWith("1 novel on this device"))
    }

    @Test fun history_saysWhereNovelsCameFrom_andDoesNotRepeatAnError() {
        val h = SyncHistory(app.getSharedPreferences("h", 0))
        assertNull(SyncHistory.describe(emptyList(), emptyList(), CloudSync.Summary(0, 0, 0, 0)))
        assertEquals("Got “X” from another device, sent changes to “Y”", SyncHistory.describe(listOf("X"), listOf("Y"), CloudSync.Summary(1, 0, 0, 0)))
        h.add("ok", now = 1); h.add("no net", true, 2); h.add("no net", true, 3)
        assertEquals(listOf(3L to "no net", 1L to "ok"), h.all().map { it.at to it.text })
    }
}
