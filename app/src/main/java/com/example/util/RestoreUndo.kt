package com.example.util

import android.content.Context
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Remembers what a restore changed, so exactly that can be put back. Anything the restore didn't touch
 * (novels added or read afterwards) stays as it is.
 *
 * Kept in [dir]: undo.json (what was added, and earlier values of what was changed), chapters.gz (the
 * earlier version of changed chapters only) and the covers the restore replaced.
 */
internal object RestoreUndo {
    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private const val SETTINGS = "novel_hoarder_prefs"

    fun dir(context: Context) = File(context.filesDir, "restore_undo")
    fun stagingDir(context: Context) = File(context.filesDir, "restore_undo.part")
    private fun record(folder: File) = File(folder, "undo.json")
    private fun chapterFile(folder: File) = File(folder, "chapters.gz")

    /** When the last restore can still be undone: the time it ran. Older copies are deleted. */
    fun availableSince(context: Context): Long? {
        val at = record(dir(context)).takeIf { it.exists() }?.lastModified()
        if (at != null && System.currentTimeMillis() - at <= KEEP_MS) return at
        dir(context).deleteRecursively()
        return null
    }

    // ---------------- Remembering ----------------

    /** The library without chapter text. Lists are small; a chapter is one line of its other fields. */
    class State(
        val books: Map<String, BookEntity>,
        val chapters: Map<String, String>,
        val bookmarks: Map<String, BookmarkEntity>,
        val glossary: Set<String>,
        val rules: Set<String>,
        val sessions: Set<Long>,
        val settings: Map<String, Any?>,
        val pronunciation: Set<String>,
        val queue: Set<String>,
        val addOns: Set<String>
    )

    suspend fun capture(context: Context, repository: NovelRepository): State {
        val books = (repository.getAllBooks() + repository.getDeletedBooks()).associateBy { it.id }
        return State(
            books = books,
            chapters = repository.chapterStamps().associate { it.id to it.stamp },
            bookmarks = repository.getAllBookmarks().associateBy { it.id },
            glossary = repository.getAllGlossaries().map { key(it.bookId, it.originalText) }.toSet(),
            rules = repository.getAllReplacementRules().map { key(it.bookId, it.pattern, it.replacement, it.isRegex) }.toSet(),
            sessions = repository.getAllReadingSessions().map { it.id }.toSet(),
            settings = settings(context).all.filterKeys(BackupExtrasCodec::isBackedUp),
            pronunciation = (listOf<String?>(null) + books.keys)
                .flatMap { id -> PronunciationRules.load(context, id).map { key(id, it.written) } }.toSet(),
            queue = AudioQueueManager.load(context).toSet(),
            addOns = addOnDir(context).list().orEmpty().toSet()
        )
    }

    /** Every chapter before the restore. [keepChanges] cuts it down to the changed ones afterwards. */
    suspend fun copyChapters(repository: NovelRepository, before: State, folder: File) {
        GZIPOutputStream(chapterFile(folder).outputStream()).bufferedWriter().use { out ->
            for (bookId in before.books.keys) {
                var cursor: String? = null
                do {
                    val page = repository.backupPage(bookId, cursor)
                    for (ch in page) {
                        out.appendLine(JSONObject.quote(ch.id))
                        out.appendLine(BackupRestoreManager.chapterToJson(ch).toString())
                    }
                    cursor = page.lastOrNull()?.id
                } while (page.size == 300)
            }
        }
    }

    /** Writes down the difference between [before] and [after] in [folder]. Returns the old covers, now safe to delete. */
    fun keepChanges(context: Context, before: State, after: State, folder: File): List<File> {
        val changedChapters = before.chapters.filter { (id, stamp) -> after.chapters[id].let { it != null && it != stamp } }.keys
        if (chapterFile(folder).exists()) {
            val kept = File(folder, "changed.part")
            GZIPOutputStream(kept.outputStream()).bufferedWriter().use { out ->
                forEachChapter(folder) { id, json -> if (id in changedChapters) out.appendLine(JSONObject.quote(id)).appendLine(json) }
            }
            check(kept.renameTo(chapterFile(folder)))
        }

        val changedBooks = before.books.values.filter { b -> after.books[b.id].let { it != null && it != b } }
        // Covers the library no longer uses are kept with the undo instead.
        val replaced = ArrayList<File>()
        val inUse = after.books.values.mapNotNull { it.coverLocalPath }.toSet()
        for (path in changedBooks.mapNotNull { it.coverLocalPath }.distinct()) {
            val cover = File(path)
            if (path !in inUse && cover.parentFile == coverDir(context) && cover.isFile) {
                replaced += cover.copyTo(File(folder, "covers").apply { mkdirs() }.resolve(cover.name)).let { cover }
            }
        }

        val changedSettings = JSONObject()
        for (k in before.settings.keys + after.settings.keys) {
            val old = before.settings[k]
            if (old != after.settings[k]) changedSettings.put(k, settingJson(old))
        }
        val changedBookmarks = before.bookmarks.values.filter { b -> after.bookmarks[b.id].let { it != null && it != b } }
        record(folder).writeText(
            JSONObject()
                .put("books", JSONArray(after.books.keys - before.books.keys))
                .put("chapters", JSONArray(after.chapters.keys - before.chapters.keys))
                .put("bookmarks", JSONArray(after.bookmarks.keys - before.bookmarks.keys))
                .put("glossary", JSONArray(after.glossary - before.glossary))
                .put("rules", JSONArray(after.rules - before.rules))
                .put("sessions", JSONArray(after.sessions - before.sessions))
                .put("pronunciation", JSONArray(after.pronunciation - before.pronunciation))
                .put("queue", JSONArray(after.queue - before.queue))
                .put("addOns", JSONArray(after.addOns - before.addOns))
                .put("oldBooks", JSONArray(changedBooks.map(::bookJson)))
                .put("oldBookmarks", JSONArray(changedBookmarks.map(::bookmarkJson)))
                .put("oldSettings", changedSettings)
                .put("textKept", chapterFile(folder).exists() || changedChapters.isEmpty())
                .toString()
        )
        return replaced
    }

    // ---------------- Undoing ----------------

    /** Puts everything the restore changed back in one step. What it added goes to Trash. Returns the novels moved there. */
    suspend fun undo(context: Context, repository: NovelRepository, syncOn: Boolean): Int {
        val folder = dir(context)
        val was = JSONObject(record(folder).readText())
        check(was.getBoolean("textKept")) { "There wasn't enough free space to keep a copy before that restore" }
        val tellSync = ArrayList<(NovelRepository.SyncChangeTracker) -> Unit>()
        val newBooks = was.strings("books").toSet()
        val addedBooks = newBooks.filter { repository.getBook(it)?.isDeleted == false }

        File(folder, "covers").listFiles()?.forEach { it.copyTo(File(coverDir(context), it.name), overwrite = true) }
        val replacedCovers = ArrayList<String>()
        repository.restoreAtomically {
            kotlinx.coroutines.withContext(NovelRepository.SuppressSyncTracking) {
                for (id in addedBooks) {
                    repository.softDeleteBook(id)
                    tellSync += { it.onBookSoftDeleted(id) }
                }
                val addedChapters = repository.chaptersInChunks(was.strings("chapters"))
                    .filter { !it.isDeleted && it.bookId !in newBooks }.map { it.id }
                repository.softDeleteChapters(addedChapters)
                if (addedChapters.isNotEmpty()) tellSync += { it.onChaptersDeleted(addedChapters) }

                putBackBooks(repository, was.getJSONArray("oldBooks"), replacedCovers, tellSync)
                val batch = ArrayList<ChapterEntity>()
                forEachChapterSuspending(folder) { json ->
                    batch += BackupRestoreManager.chapterFromJson(JSONObject(json), 0)
                    if (batch.size == 200) { putBackChapters(repository, batch.toList(), tellSync); batch.clear() }
                }
                putBackChapters(repository, batch.toList(), tellSync)
                putBackLists(repository, was, newBooks, tellSync)
            }
            0
        }
        repository.syncTracker?.let { tracker -> tellSync.forEach { it(tracker) } }

        val inUse = (repository.getAllBooks() + repository.getDeletedBooks()).mapNotNull { it.coverLocalPath }.toSet()
        replacedCovers.filter { it !in inUse }.map(::File).filter { it.parentFile == coverDir(context) }.forEach { it.delete() }
        putBackSettings(context, was.getJSONObject("oldSettings"), syncOn)
        for (rule in was.strings("pronunciation").map(::JSONArray)) {
            val bookId = rule.getString(0).ifEmpty { null }
            if (bookId == null || bookId !in newBooks) PronunciationRules.remove(context, bookId, rule.getString(1))
        }
        was.strings("queue").forEach { AudioQueueManager.remove(context, it) }
        was.strings("addOns").forEach { File(addOnDir(context), File(it).name).delete() }
        BackupExtrasCodec.refreshRunningApp(context)
        folder.deleteRecursively()
        return addedBooks.size
    }

    private suspend fun putBackBooks(
        repository: NovelRepository, old: JSONArray, replacedCovers: MutableList<String>,
        tellSync: MutableList<(NovelRepository.SyncChangeTracker) -> Unit>
    ) {
        for (i in 0 until old.length()) {
            val was = bookFrom(old.getJSONObject(i))
            val now = repository.getBook(was.id) ?: continue
            now.coverLocalPath?.let { if (it != was.coverLocalPath) replacedCovers += it }
            repository.insertBook(was.copy(totalChapters = maxOf(was.totalChapters, repository.getChapterCount(was.id))))
            val fields = repository.diffBookFields(now, was)
            if (fields.isNotEmpty()) tellSync += { it.onBooksFieldsChanged(listOf(was.id), fields) }
            if (was.isDeleted && !now.isDeleted) tellSync += { it.onBookSoftDeleted(was.id) }
        }
    }

    private suspend fun putBackChapters(
        repository: NovelRepository, old: List<ChapterEntity>,
        tellSync: MutableList<(NovelRepository.SyncChangeTracker) -> Unit>
    ) {
        if (old.isEmpty()) return
        val current = repository.chaptersInChunks(old.map { it.id }).associateBy { it.id }
        // A chapter or novel deleted for good since then stays deleted.
        val changes = old.mapNotNull { was -> current[was.id]?.let { it to was } }
        repository.insertChapters(changes.map { (now, was) ->
            // Newer than the restored text, or another phone that already received that would send it back.
            if (was.content.isBlank() || was.content == now.content) was
            else was.copy(downloadedAt = maxOf(was.downloadedAt, now.downloadedAt + 1))
        })
        fun ids(which: (ChapterEntity, ChapterEntity) -> Boolean) =
            changes.filter { (now, was) -> which(now, was) }.map { it.second.id }
        val unread = ids { now, was -> now.isRead && !was.isRead }
        val deleted = ids { now, was -> !now.isDeleted && was.isDeleted }
        val cleared = ids { now, was -> now.content.isNotBlank() && was.content.isBlank() && was.isRead }
        val titles = ids { now, was -> now.title != was.title }
        val moved = changes.filter { (now, was) -> now.chapterNumber != was.chapterNumber }.map { it.second.bookId }.distinct()
        tellSync += { sync ->
            if (unread.isNotEmpty()) sync.onChaptersReadChanged(unread, false)
            if (deleted.isNotEmpty()) sync.onChaptersDeleted(deleted)
            if (cleared.isNotEmpty()) sync.onChaptersSpaceSaved(cleared)
            titles.forEach(sync::onChapterTitleChanged)
            if (moved.isNotEmpty()) sync.onBooksFieldsChanged(moved, setOf("chapterOrder"))
        }
    }

    private suspend fun putBackLists(
        repository: NovelRepository, was: JSONObject, newBooks: Set<String>,
        tellSync: MutableList<(NovelRepository.SyncChangeTracker) -> Unit>
    ) {
        // A novel that goes to Trash keeps its own bookmarks, word lists and rules, in case it is wanted after all.
        val marks = repository.getAllBookmarks().associateBy { it.id }
        for (mark in was.strings("bookmarks").mapNotNull { marks[it] }.filter { it.bookId !in newBooks }) {
            repository.deleteBookmark(mark.id)
            tellSync += { it.onBookmarkDeleted(mark.id) }
        }
        val old = was.getJSONArray("oldBookmarks")
        repository.insertBookmarks((0 until old.length()).map { bookmarkFrom(old.getJSONObject(it)) }.mapNotNull { mark ->
            marks[mark.id]?.let { now -> mark.copy(timestamp = maxOf(mark.timestamp, now.timestamp + 1)) }
        })
        val words = was.strings("glossary").toSet()
        val addedWords = repository.getAllGlossaries().filter { it.bookId !in newBooks && key(it.bookId, it.originalText) in words }
        addedWords.forEach { repository.deleteGlossary(it) }
        if (addedWords.isNotEmpty()) tellSync += { it.onGlossariesDeleted(addedWords) }
        val rules = was.strings("rules").toSet()
        for (r in repository.getAllReplacementRules()) {
            if (r.bookId in newBooks || key(r.bookId, r.pattern, r.replacement, r.isRegex) !in rules) continue
            repository.deleteReplacementRule(r)
            tellSync += { it.onReplacementRuleDeleted(r.bookId, r.pattern, r.replacement, r.isRegex) }
        }
        val sessions = was.getJSONArray("sessions")
        repository.deleteReadingSessions(List(sessions.length()) { sessions.getLong(it) })
    }

    private fun putBackSettings(context: Context, old: JSONObject, syncOn: Boolean) {
        val prefs = settings(context)
        val edit = prefs.edit()
        for (k in old.keys()) {
            val entry = old.getJSONObject(k)
            when (entry.getString("t")) {
                "none" -> edit.remove(k)
                "bool" -> edit.putBoolean(k, entry.getBoolean("v"))
                "int" -> edit.putInt(k, entry.getInt("v"))
                "long" -> edit.putLong(k, entry.getLong("v"))
                "float" -> edit.putFloat(k, entry.getDouble("v").toFloat())
                else -> edit.putString(k, entry.getString("v"))
            }
            // The place that comes back must count as newer than the restored one, which other phones may have by now.
            if (syncOn && k.startsWith("progress_at_")) edit.putLong(k, maxOf(entry.optLong("v"), prefs.getLong(k, 0L) + 1))
        }
        edit.apply()
    }

    // ---------------- Helpers ----------------

    private fun settings(context: Context) = context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
    private fun coverDir(context: Context) = File(context.filesDir, "covers").apply { mkdirs() }
    private fun addOnDir(context: Context) = File(context.filesDir, "plugins")
    private fun key(vararg parts: Any?) = JSONArray(parts.map { it?.toString().orEmpty() }).toString()
    private fun JSONObject.strings(name: String) = getJSONArray(name).let { a -> List(a.length()) { a.getString(it) } }
    private suspend fun NovelRepository.chaptersInChunks(ids: List<String>) = ids.chunked(300).flatMap { chaptersByIds(it) }

    private inline fun forEachChapter(folder: File, action: (id: String, json: String) -> Unit) {
        val file = chapterFile(folder)
        if (!file.exists()) return
        GZIPInputStream(file.inputStream()).bufferedReader().use { lines ->
            while (true) {
                val id = lines.readLine() ?: break
                action(org.json.JSONTokener(id).nextValue() as String, lines.readLine() ?: error("Damaged undo copy"))
            }
        }
    }

    private suspend inline fun forEachChapterSuspending(folder: File, action: (json: String) -> Unit) =
        forEachChapter(folder) { _, json -> action(json) }

    private fun settingJson(value: Any?): JSONObject = when (value) {
        null -> JSONObject().put("t", "none")
        is Boolean -> JSONObject().put("t", "bool").put("v", value)
        is Int -> JSONObject().put("t", "int").put("v", value)
        is Long -> JSONObject().put("t", "long").put("v", value)
        is Float -> JSONObject().put("t", "float").put("v", value.toDouble())
        else -> JSONObject().put("t", "text").put("v", value.toString())
    }

    private fun bookJson(b: BookEntity) = JSONObject()
        .put("id", b.id).put("url", b.url).put("title", b.title).put("author", b.author).put("synopsis", b.synopsis)
        .putOpt("coverUrl", b.coverUrl).putOpt("cover", b.coverLocalPath).putOpt("place", b.lastReadChapterId)
        .put("number", b.lastReadChapterNumber).put("total", b.totalChapters).put("updatedAt", b.updatedAt)
        .put("hide", b.autoArchiveHours).put("deleted", b.isDeleted).put("shelf", b.category)

    private fun bookFrom(o: JSONObject): BookEntity {
        fun text(k: String) = if (o.has(k)) o.getString(k) else null
        return BookEntity(
            o.getString("id"), o.getString("url"), o.getString("title"), o.getString("author"), o.getString("synopsis"),
            text("coverUrl"), text("cover"), text("place"), o.getInt("total"), o.getLong("updatedAt"),
            o.getInt("hide"), o.getBoolean("deleted"), o.getString("shelf"), o.getInt("number")
        )
    }

    private fun bookmarkJson(b: BookmarkEntity) = JSONObject()
        .put("id", b.id).put("book", b.bookId).put("chapter", b.chapterId).put("para", b.paragraphIndex)
        .put("text", b.text).put("note", b.note).put("at", b.timestamp)

    private fun bookmarkFrom(o: JSONObject) = BookmarkEntity(
        o.getString("id"), o.getString("book"), o.getString("chapter"), o.getInt("para"),
        o.getString("text"), o.getString("note"), o.getLong("at")
    )
}
