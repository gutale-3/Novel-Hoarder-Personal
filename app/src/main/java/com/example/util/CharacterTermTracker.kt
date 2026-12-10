package com.example.util

import com.example.data.local.ChapterEntity
import java.util.regex.Pattern

/**
 * 100% offline Character & Term Tracker ("Who Is This Again?").
 *
 * Searches downloaded chapters of a novel for any character name, sect, item, or term and
 * produces the first mention, total count, and recent appearances with context snippets —
 * zero AI or network required.
 */
object CharacterTermTracker {

    data class Appearance(
        val chapterId: String,
        val chapterNumber: Int,
        val chapterTitle: String,
        val matchCountInChapter: Int,
        val snippet: String,
        val paragraphIndex: Int
    )

    data class Report(
        val query: String,
        val totalMentions: Int,
        val chapterCount: Int,
        val firstMention: Appearance?,
        val recentAppearances: List<Appearance>
    )

    private val COMMON_WORDS = setOf(
        "the", "and", "that", "this", "with", "from", "they", "them", "their", "there", "then",
        "when", "what", "where", "which", "while", "were", "have", "been", "will", "would",
        "could", "should", "into", "onto", "over", "under", "after", "before", "about", "just",
        "only", "even", "also", "still", "very", "much", "more", "most", "some", "many", "such",
        "than", "because", "through", "between", "chapter", "however", "although", "suddenly",
        "finally", "slowly", "quickly", "looked", "asked", "replied", "thought", "heard", "said",
        "felt", "knew", "made", "took", "came", "went", "back", "down", "here", "well", "like",
        "good", "time", "eyes", "hand", "head", "face", "voice", "body", "mind", "world", "people"
    )

    /**
     * Extracts tappable candidate names & notable terms from a paragraph (capitalized multi-word
     * names first, then single capitalized proper nouns, then other notable words) so mobile users
     * can look up a character with 1 tap instead of typing.
     */
    fun extractCandidateTerms(paragraph: String, maxCandidates: Int = 10): List<String> {
        if (paragraph.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()

        // 1. Multi-word capitalized phrases (e.g. "Lin Feng", "Elder Zhang", "Azure Dragon Sect")
        val multiWordRe = Regex("\\b([A-Z][a-z'’-]{1,20}(?:\\s+[A-Z][a-z'’-]{1,20}){1,2})\\b")
        for (m in multiWordRe.findAll(paragraph)) {
            val phrase = m.groupValues[1].trim()
            val words = phrase.split(Regex("\\s+"))
            if (words.any { it.lowercase() !in COMMON_WORDS }) {
                seen.add(phrase)
            }
        }

        // 2. Single capitalized proper nouns (excluding very common sentence starters)
        val singleCapRe = Regex("\\b([A-Z][a-z'’-]{2,20})\\b")
        for (m in singleCapRe.findAll(paragraph)) {
            val word = m.groupValues[1].trim()
            if (word.lowercase() !in COMMON_WORDS) {
                seen.add(word)
            }
        }

        // 3. Fallback: notable longer words if paragraph has no capitalized names
        if (seen.size < 4) {
            val wordRe = Regex("\\b([A-Za-z][A-Za-z'’-]{3,20})\\b")
            for (m in wordRe.findAll(paragraph)) {
                val word = m.groupValues[1].trim()
                if (word.lowercase() !in COMMON_WORDS) {
                    seen.add(word)
                }
            }
        }

        return seen.take(maxCandidates)
    }

    /**
     * Analyzes matching [chapters] (ideally pre-filtered by SQLite `LIKE` query) for [query].
     * Returns first mention, total mentions, and recent appearances sorted newest-first.
     */
    fun analyze(
        query: String,
        chapters: List<ChapterEntity>,
        maxRecent: Int = 25
    ): Report {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return Report(clean, 0, 0, null, emptyList())
        }

        val regex = Regex(Pattern.quote(clean), RegexOption.IGNORE_CASE)
        val appearances = mutableListOf<Appearance>()
        var totalMentions = 0

        val sorted = chapters.filter { it.content.isNotBlank() && !it.isDeleted }
            .sortedBy { it.chapterNumber }

        for (ch in sorted) {
            val matches = regex.findAll(ch.content).toList()
            if (matches.isEmpty()) continue

            totalMentions += matches.size
            val firstMatch = matches.first()
            val snippet = buildSnippet(ch.content, firstMatch.range.first, firstMatch.range.last + 1)
            val paraIdx = findParagraphIndex(ch.content, firstMatch.range.first)

            appearances.add(
                Appearance(
                    chapterId = ch.id,
                    chapterNumber = ch.chapterNumber,
                    chapterTitle = ch.title.ifBlank { "Chapter ${ch.chapterNumber}" },
                    matchCountInChapter = matches.size,
                    snippet = snippet,
                    paragraphIndex = paraIdx
                )
            )
        }

        return Report(
            query = clean,
            totalMentions = totalMentions,
            chapterCount = appearances.size,
            firstMention = appearances.firstOrNull(),
            recentAppearances = appearances.asReversed().take(maxRecent)
        )
    }

    private fun buildSnippet(content: String, matchStart: Int, matchEnd: Int): String {
        val start = (matchStart - 75).coerceAtLeast(0)
        val end = (matchEnd + 115).coerceAtMost(content.length)
        val raw = content.substring(start, end).replace(Regex("\\s+"), " ").trim()
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < content.length) "…" else ""
        return "$prefix$raw$suffix"
    }

    private fun findParagraphIndex(content: String, charOffset: Int): Int {
        if (charOffset <= 0) return 0
        val safeOffset = charOffset.coerceAtMost(content.length)
        val prevNewline = content.lastIndexOf('\n', (safeOffset - 1).coerceAtLeast(0))
        if (prevNewline < 0) return 0
        return content.substring(0, prevNewline).split("\n").count { it.isNotBlank() }
    }
}
