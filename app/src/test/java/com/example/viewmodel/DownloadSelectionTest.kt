package com.example.viewmodel

import org.junit.Assert.*
import org.junit.Test

class DownloadSelectionTest {
    private val links = (1..100).map { "chapter-$it" }

    @Test fun speechRefusalsAreBounded() {
        var attempts = 0
        assertFalse(enqueueSpeech { attempts++; -1 })
        assertEquals(2, attempts)
        assertFalse(enqueueSpeech { null })
        assertTrue(enqueueSpeech { 0 })
    }

    @Test fun proseIsNotAChallengePage() {
        assertTrue(usableChapter("“Just a moment,” she said."))
        assertFalse(usableChapter("Just a moment..."))
        assertFalse(usableChapter("Please log in to continue " + " ".repeat(800)))
        assertFalse(usableChapter("  "))
    }

    @Test fun charactersMaySayAccessDenied() {
        val story = "He ran down the long corridor and did not look back. ".repeat(12)
        assertTrue(usableChapter("\"Access denied,\" the System said. $story"))
        assertTrue(usableChapter("\"An unauthorized intruder!\" the guard yelled. $story"))
        assertFalse(usableChapter("Access denied. You are not authorized to view this page."))
        assertFalse(usableChapter("This chapter is locked. $story"))
    }

    @Test fun continuingPastTheLastChapterMeansUpToDate() {
        assertTrue(nothingNew(links, "101"))
        assertFalse(nothingNew(links, "100"))
        assertFalse(nothingNew(emptyList(), "101"))
    }

    @Test fun rangesAreInclusiveAndBounded() {
        assertEquals(100, selectDownloads(links, "book", "", "", "").size)
        assertEquals(listOf(99, 100), selectDownloads(links, "book", "99", "100", "4").map { it.chapterNumber })
        assertEquals(3, selectDownloads(links, "book", "1", "90", "3").size)
        assertEquals("single", selectDownloads(emptyList(), "single", "", "", "").single().url)
    }

    @Test fun badRangesNeverSelectTheBookUrl() {
        for (start in listOf("101", "0", "x", "-3", "999999999999")) {
            assertTrue(runCatching { selectDownloads(links, "book", start, "", "") }.isFailure)
        }
        assertTrue(runCatching { selectDownloads(links, "book", "50", "20", "") }.isFailure)
        assertTrue(runCatching { selectDownloads(emptyList(), "book", "10", "", "") }.isFailure)
    }
}
