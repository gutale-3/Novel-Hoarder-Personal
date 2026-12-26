package com.example.viewmodel

import com.example.data.local.ChapterEntity
import com.example.data.local.ChapterHistoryEntity
import com.example.data.repository.NovelRepository
import com.example.util.LinePattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Edits to chapter text made in the reader. Every edit saves a copy first (Undo & history), and
 * an edit that has started always finishes, even when the dialog that started it is closed.
 */
class ChapterEditManager(private val repository: NovelRepository) {

    // ---------------- Undo & history ----------------
    suspend fun canUndo(chapterId: String): Boolean = repository.canUndoChapter(chapterId)
    suspend fun canRedo(chapterId: String): Boolean = repository.canRedoChapter(chapterId)
    suspend fun undo(chapterId: String): Boolean = finish { repository.undoChapterContent(chapterId) }
    suspend fun redo(chapterId: String): Boolean = finish { repository.redoChapterContent(chapterId) }
    suspend fun history(chapterId: String): List<ChapterHistoryEntity> = repository.getChapterHistories(chapterId)
    suspend fun restoreVersion(chapterId: String, historyId: String): Boolean =
        finish { repository.restoreChapterToSnapshot(chapterId, historyId) }

    // ---------------- Trash ----------------
    suspend fun trashedChapters(bookId: String): List<ChapterEntity> = repository.getDeletedChaptersForBook(bookId)
    suspend fun restoreFromTrash(chapterIds: List<String>) = finish { repository.restoreChapters(chapterIds) }

    // ---------------- Cutting text ----------------
    /**
     * Cuts [chapter] at the tapped paragraph, keeping that line itself when [keepLine].
     * False when the line isn't in the stored text (e.g. a replacement rule changed what is shown).
     */
    suspend fun cutAt(chapter: ChapterEntity, paragraphText: String, paragraphIndex: Int, keepLine: Boolean): Boolean = finish {
        val lines = chapter.content.split("\n")
        val at = locateParagraphLine(lines, paragraphText, paragraphIndex)
        if (at == -1) return@finish false
        val what = if (keepLine) "Truncated after line" else "Deleted from line"
        saveEdit(chapter, lines.take(if (keepLine) at + 1 else at), "$what: ${paragraphText.trim().take(30)}...")
        true
    }

    /** Cuts every chapter from the first line containing [text] to its end; returns how many changed. */
    suspend fun cutAllAt(bookId: String, text: String): Int = finish {
        val query = text.trim()
        if (query.isEmpty()) return@finish 0
        var changed = 0
        for (chapter in repository.getChapters(bookId)) {
            val lines = chapter.content.split("\n")
            val at = lines.indexOfFirst { it.contains(query, ignoreCase = true) }
            if (at == -1) continue
            saveEdit(chapter, lines.take(at), "Bulk truncated matching: ${query.take(30)}...")
            changed++
        }
        changed
    }

    // ---------------- Removing lines ----------------
    data class SimilarLines(val lines: Int, val chapters: Int, val examples: List<String>)

    /** What [deleteLinesLike] would remove. [chapterId] null = the whole novel, hidden chapters included. */
    suspend fun findLinesLike(bookId: String, chapterId: String?, line: String): SimilarLines = withContext(Dispatchers.IO) {
        val pattern = LinePattern.forLine(line)
        var lines = 0
        var chapters = 0
        val examples = LinkedHashSet<String>()
        for (chapter in chaptersToEdit(bookId, chapterId)) {
            val hits = chapter.content.split("\n").filter { LinePattern.matches(pattern, it) }
            if (hits.isEmpty()) continue
            lines += hits.size
            chapters++
            hits.take(2).forEach { if (examples.size < 4) examples += it.trim() }
        }
        SimilarLines(lines, chapters, examples.toList())
    }

    /** Removes every line shaped like [line] (numbers may differ); returns how many chapters changed. */
    suspend fun deleteLinesLike(bookId: String, chapterId: String?, line: String): Int = finish {
        val pattern = LinePattern.forLine(line)
        var changed = 0
        for (chapter in chaptersToEdit(bookId, chapterId)) {
            val lines = chapter.content.split("\n")
            val kept = lines.filterNot { LinePattern.matches(pattern, it) }
            if (kept.size == lines.size) continue
            saveEdit(chapter, kept, "Removed lines like: ${line.trim().take(30)}")
            changed++
        }
        changed
    }

    // ---------------- Duplicates ----------------
    suspend fun findDuplicates(bookId: String): List<List<ChapterEntity>> = withContext(Dispatchers.IO) {
        DuplicateChapters.find(repository.getAllChaptersIncludingHidden(bookId))
    }

    /** Keeps the first of each group (marked read if any copy was) and moves the others to the Trash. */
    suspend fun removeDuplicates(groups: List<List<ChapterEntity>>) = finish {
        for (group in groups) {
            val keep = group.first()
            if (!keep.isRead && group.any { it.isRead }) repository.updateChapterReadStatus(keep.id, true)
        }
        repository.softDeleteChapters(groups.flatMap { it.drop(1) }.map { it.id })
    }

    private suspend fun chaptersToEdit(bookId: String, chapterId: String?): List<ChapterEntity> =
        if (chapterId != null) listOfNotNull(repository.getChapter(chapterId))
        else repository.getAllChaptersIncludingHidden(bookId).filter { !it.isDeleted }

    private suspend fun saveEdit(chapter: ChapterEntity, lines: List<String>, description: String) {
        repository.saveChapterHistorySnapshot(chapter.id, chapter.bookId, chapter.content, description)
        repository.updateChapterContent(chapter.id, lines.joinToString("\n").trim())
    }

    private suspend fun <T> finish(edit: suspend () -> T): T = withContext(NonCancellable + Dispatchers.IO) { edit() }
}

/**
 * The line of [lines] that the tapped paragraph came from. Repeated lines ("***", "…") match
 * several places, so the copy nearest the paragraph's position wins instead of the first one.
 * -1 when the text isn't found as-is (e.g. a text-replacement rule changed what is shown).
 */
internal fun locateParagraphLine(lines: List<String>, paragraphText: String, paragraphIndex: Int): Int {
    val target = paragraphText.trim()
    if (target.isEmpty()) return -1
    var visible = -1
    var best = -1
    var bestDistance = Int.MAX_VALUE
    lines.forEachIndexed { i, line ->
        if (line.isBlank()) return@forEachIndexed
        visible++
        if (line.trim() == target) {
            val d = kotlin.math.abs(visible - paragraphIndex)
            if (d < bestDistance) { bestDistance = d; best = i }
        }
    }
    return best
}
