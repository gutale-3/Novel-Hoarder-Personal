package com.example.ui

import com.example.ui.screens.resolveChapterOnResume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderChapterSwitchTest {

    private val chapters = setOf("ch_1", "ch_49", "ch_50", "ch_52", "ch_53")

    @Test
    fun onResume_neverRevertsChapterUserSwitchedToInForeground() {
        // User tapped ch_50 while old savedChapterId was ch_49 (saved before backgrounding)
        val resolved = resolveChapterOnResume(
            currentChapterId = "ch_50",
            ttsPlayingChapterId = null,
            savedChapterId = "ch_49",
            progressUpdatedAtMs = 1000L,
            backgroundedAtMs = 2000L,
            knownChapterIds = chapters
        )
        assertNull("Must never revert a user-selected chapter back to stale savedChapterId", resolved)
    }

    @Test
    fun onResume_followsActivelyPlayingTtsChapterAfterBackgrounding() {
        // User locked screen on ch_49 while listening; TTS advanced to ch_52 in background
        val resolved = resolveChapterOnResume(
            currentChapterId = "ch_49",
            ttsPlayingChapterId = "ch_52",
            savedChapterId = "ch_52",
            progressUpdatedAtMs = 3000L,
            backgroundedAtMs = 2000L,
            knownChapterIds = chapters
        )
        assertEquals("ch_52", resolved)
    }

    @Test
    fun onResume_followsProgressUpdatedWhileBackgrounded() {
        // Background TTS finished or CloudSync updated progress to ch_53 while app was paused
        val resolved = resolveChapterOnResume(
            currentChapterId = "ch_50",
            ttsPlayingChapterId = null,
            savedChapterId = "ch_53",
            progressUpdatedAtMs = 5000L,
            backgroundedAtMs = 2000L,
            knownChapterIds = chapters
        )
        assertEquals("ch_53", resolved)
    }

    @Test
    fun onResume_ignoresUnknownSavedChapterId() {
        val resolved = resolveChapterOnResume(
            currentChapterId = "ch_50",
            ttsPlayingChapterId = null,
            savedChapterId = "deleted_ch",
            progressUpdatedAtMs = 5000L,
            backgroundedAtMs = 2000L,
            knownChapterIds = chapters
        )
        assertNull(resolved)
    }
}
