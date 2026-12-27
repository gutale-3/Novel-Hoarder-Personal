package com.example.data.sync

import android.content.Context
import com.example.data.local.BookEntity
import com.example.data.repository.NovelRepository
import org.json.JSONArray
import org.json.JSONObject

/**
 * Serializes local library metadata, bookmarks, rules, queues, and sync tombstones into the
 * wire JSON payloads read and written by [CloudSync].
 */
internal class CloudSyncSerializer(
    private val context: Context,
    private val repository: NovelRepository,
    private val state: CloudSyncStateStore
) {
    suspend fun bookJson(b: BookEntity): JSONObject {
        val rows = repository.getChapterSyncRows(b.id)
        val localAutoArchived = state.localAutoArchivedSet()
        val titleAtMap = state.readMap(CloudSync.KEY_CHAPTER_TITLE_AT)
        val chapters = JSONArray()
        for (c in rows) {
            chapters.put(
                JSONObject()
                    .put("id", c.id).put("chapterId", c.chapterId).put("n", c.chapterNumber)
                    .put("title", c.title).put("titleAt", titleAtMap.optLong(c.id, 0L))
                    .put("url", c.url)
                    .put("read", c.isRead).put("readAt", c.readAt ?: 0L)
                    .put("hidden", c.isArchived && c.id !in localAutoArchived)
            )
        }
        val glossaryArr = JSONArray()
        val glossUpdated = state.readMap(CloudSync.KEY_GLOSSARY_UPDATED)
        for (g in repository.getGlossary(b.id).sortedBy { it.originalText }) {
            val gAt = glossUpdated.optLong(CloudSync.glossaryKey(b.id, g.originalText), 0L)
            glossaryArr.put(JSONObject().put("o", g.originalText).put("r", g.replacementText).put("at", gAt))
        }
        val ttsObj = JSONObject().apply {
            val sp = state.progressPrefs.getFloat("tts_speed_${b.id}", -1f)
            val pi = state.progressPrefs.getFloat("tts_pitch_${b.id}", -1f)
            val vo = state.progressPrefs.getString("tts_voice_${b.id}", null)
            if (sp > 0f) put("speed", sp.toDouble())
            if (pi > 0f) put("pitch", pi.toDouble())
            if (!vo.isNullOrBlank()) put("voice", vo)
        }
        val chapterId = state.progressPrefs.getString("progress_chapter_${b.id}", null) ?: b.lastReadChapterId
        val fieldAtObj = JSONObject()
        var maxMetaAt: Long
        synchronized(state.prefsLock) {
            val fieldMap = state.readMapLocked(CloudSync.KEY_BOOK_FIELD_AT)
            val legacyMetaAt = state.readMapLocked(CloudSync.KEY_BOOK_META_AT).optLong(b.id, 0L)
            maxMetaAt = legacyMetaAt
            for (f in CloudSync.BOOK_META_FIELDS) {
                val ts = fieldMap.optLong(CloudSync.bookFieldKey(b.id, f), 0L).takeIf { it > 0L } ?: legacyMetaAt
                if (ts > 0L) {
                    fieldAtObj.put(f, ts)
                    if (ts > maxMetaAt) maxMetaAt = ts
                }
            }
        }
        return JSONObject()
            .put("id", b.id).put("url", b.url).put("title", b.title).put("author", b.author)
            .put("synopsis", b.synopsis).put("coverUrl", b.coverUrl ?: "").put("category", b.category)
            .put("metaAt", maxMetaAt)
            .put("fieldAt", fieldAtObj)
            .put("lastReadChapterId", chapterId ?: "")
            .put("lastReadChapterNumber", b.lastReadChapterNumber)
            .put("para", chapterId?.let { state.progressPrefs.getInt("progress_para_${b.id}_$it", 0) } ?: 0)
            .put("progressAt", state.progressPrefs.getLong("progress_at_${b.id}", 0L))
            .put("chapters", chapters)
            .put("glossary", glossaryArr)
            .put("pronunciation", pronunciationJson(b.id))
            .put("tts", ttsObj)
    }

    suspend fun buildManifest(bookStamps: JSONObject): JSONObject = JSONObject()
        .put("version", 2)
        // In a fixed order: phones list novels differently, and must not rewrite the list over that.
        .put("books", JSONObject().apply { for (id in bookStamps.keys().asSequence().sorted()) put(id, bookStamps.get(id)) })
        .put("bookmarks", bookmarksJson())
        .put("removed", state.readMap(CloudSync.KEY_REMOVED))
        .put("restored", state.readMap(CloudSync.KEY_RESTORED))
        .put("deletedBookmarks", state.readMap(CloudSync.KEY_DELETED_BOOKMARKS))
        .put("deletedTextRules", state.readMap(CloudSync.KEY_DELETED_TEXT_RULES))
        .put("deletedGlossary", state.readMap(CloudSync.KEY_GLOSSARY_DELETED))
        .put("glossaryUpdated", state.readMap(CloudSync.KEY_GLOSSARY_UPDATED))
        .put("unreadMarks", state.readMap(CloudSync.KEY_UNREAD_MARKS))
        .put("readMarks", state.readMap(CloudSync.KEY_READ_MARKS))
        .put("archiveHiddenAt", state.readMap(CloudSync.KEY_ARCHIVE_HIDDEN_AT))
        .put("archiveVisibleAt", state.readMap(CloudSync.KEY_ARCHIVE_VISIBLE_AT))
        .put("deletedChapters", state.readMap(CloudSync.KEY_DELETED_CHAPTERS))
        .put("restoredChapters", state.readMap(CloudSync.KEY_RESTORED_CHAPTERS))
        .put("deletedPronunciation", com.example.util.PronunciationRules.deletedMap(context))
        .put("globalPronunciation", pronunciationJson(null))
        .put("textRules", textRulesJson())
        .put("audioQueue", audioQueueJson())
        .put("audioQueueAdded", com.example.util.AudioQueueManager.addedMap(context))
        .put("audioQueueDeleted", com.example.util.AudioQueueManager.deletedMap(context))

    /** Packages the non-book fields of a remote manifest together with [books] for [CloudSyncMerger.merge]. */
    fun mergePayloadFromManifest(manifest: JSONObject, books: JSONArray = JSONArray()): JSONObject = JSONObject()
        .put("books", books)
        .put("bookmarks", manifest.optJSONArray("bookmarks") ?: JSONArray())
        .put("removed", manifest.optJSONObject("removed") ?: JSONObject())
        .put("restored", manifest.optJSONObject("restored") ?: JSONObject())
        .put("deletedBookmarks", manifest.optJSONObject("deletedBookmarks") ?: JSONObject())
        .put("deletedTextRules", manifest.optJSONObject("deletedTextRules") ?: JSONObject())
        .put("deletedGlossary", manifest.optJSONObject("deletedGlossary") ?: JSONObject())
        .put("glossaryUpdated", manifest.optJSONObject("glossaryUpdated") ?: JSONObject())
        .put("unreadMarks", manifest.optJSONObject("unreadMarks") ?: JSONObject())
        .put("readMarks", manifest.optJSONObject("readMarks") ?: JSONObject())
        .put("archiveHiddenAt", manifest.optJSONObject("archiveHiddenAt") ?: JSONObject())
        .put("archiveVisibleAt", manifest.optJSONObject("archiveVisibleAt") ?: JSONObject())
        .put("deletedChapters", manifest.optJSONObject("deletedChapters") ?: JSONObject())
        .put("restoredChapters", manifest.optJSONObject("restoredChapters") ?: JSONObject())
        .put("deletedPronunciation", manifest.optJSONObject("deletedPronunciation") ?: JSONObject())
        .put("globalPronunciation", manifest.optJSONArray("globalPronunciation") ?: JSONArray())
        .put("textRules", manifest.optJSONArray("textRules") ?: JSONArray())
        .put("audioQueue", manifest.optJSONArray("audioQueue") ?: JSONArray())
        .put("audioQueueAdded", manifest.optJSONObject("audioQueueAdded") ?: JSONObject())
        .put("audioQueueDeleted", manifest.optJSONObject("audioQueueDeleted") ?: JSONObject())

    suspend fun snapshot(): JSONObject {
        val books = JSONArray()
        for (b in repository.getAllBooks()) books.put(bookJson(b))
        return buildManifest(JSONObject())
            .apply { remove("books") }
            .put("version", 1)
            .put("savedAt", System.currentTimeMillis())
            .put("books", books)
    }

    private fun pronunciationJson(bookId: String?): JSONArray {
        val arr = JSONArray()
        for (r in com.example.util.PronunciationRules.load(context, bookId).sortedBy { it.written.lowercase() }) {
            arr.put(JSONObject().put("w", r.written).put("s", r.spoken).put("ww", r.wholeWord).put("at", r.updatedAt))
        }
        return arr
    }

    private suspend fun textRulesJson(): JSONArray {
        val arr = JSONArray()
        for (r in repository.getAllReplacementRules().sortedBy { CloudSync.textRuleKey(it.bookId, it.pattern, it.replacement, it.isRegex) }) {
            arr.put(
                JSONObject()
                    .put("bookId", r.bookId ?: "")
                    .put("find", r.pattern)
                    .put("replace", r.replacement)
                    .put("regex", r.isRegex)
                    .put("case", r.isCaseSensitive)
                    .put("enabled", r.isEnabled)
                    .put("createdAt", r.createdAt)
            )
        }
        return arr
    }

    private fun audioQueueJson(): JSONArray {
        val arr = JSONArray()
        for (id in com.example.util.AudioQueueManager.load(context)) arr.put(id)
        return arr
    }

    private suspend fun bookmarksJson(): JSONArray {
        val bookmarks = JSONArray()
        for (m in repository.getAllBookmarks().sortedBy { it.id }) {
            bookmarks.put(
                JSONObject().put("id", m.id).put("bookId", m.bookId).put("chapterId", m.chapterId)
                    .put("para", m.paragraphIndex).put("text", m.text).put("note", m.note).put("at", m.timestamp)
            )
        }
        return bookmarks
    }
}
