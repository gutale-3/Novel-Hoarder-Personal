package com.example.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Thread-safe SharedPreferences store for all CloudSync tombstones, per-field edit timestamps,
 * Space Saver exclusions, handoff state, and cache keys.
 *
 * Isolating persistence here keeps [CloudSync] focused on transport & sync orchestration while
 * guaranteeing atomic read-modify-write updates across background syncs and UI edits.
 */
internal class CloudSyncStateStore(context: Context) {

    val prefsLock = Any()
    val progressPrefs: SharedPreferences = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
    val syncPrefs: SharedPreferences = context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)
    // Kept separate from cloud_sync.xml so Space Saver and edit metadata never bloat progress-sync writes.
    val spaceSaverPrefs: SharedPreferences = context.getSharedPreferences("cloud_sync_space_saver", Context.MODE_PRIVATE)
    val editedChaptersPrefs: SharedPreferences = context.getSharedPreferences("cloud_sync_edits", Context.MODE_PRIVATE)

    private val _handoffOffer = MutableStateFlow(loadSavedHandoff())
    val handoffOffer: StateFlow<CloudSync.HandoffOffer?> = _handoffOffer

    init {
        if (!syncPrefs.getBoolean(CloudSync.KEY_CTEXT_CLEANUP_V1, false)) {
            val legacySaved = syncPrefs.getString(CloudSync.KEY_LOCAL_SPACE_SAVED, null)
            if (!legacySaved.isNullOrBlank() && !spaceSaverPrefs.contains(CloudSync.KEY_LOCAL_SPACE_SAVED)) {
                spaceSaverPrefs.edit().putString(CloudSync.KEY_LOCAL_SPACE_SAVED, legacySaved).apply()
            }
            syncPrefs.edit().apply {
                remove(CloudSync.KEY_LOCAL_SPACE_SAVED)
                for (k in syncPrefs.all.keys) {
                    if (k.startsWith(CloudSync.KEY_CLOUD_TEXT_PREFIX)) remove(k)
                }
                putBoolean(CloudSync.KEY_CTEXT_CLEANUP_V1, true)
            }.apply()
        }
    }

    fun buildChangeTracker(): NovelRepository.SyncChangeTracker = object : NovelRepository.SyncChangeTracker {
        override fun onBooksFieldsChanged(bookIds: Collection<String>, changedFields: Set<String>) =
            recordBooksFieldsUpdate(bookIds, changedFields)

        override fun onBookSoftDeleted(bookId: String) = recordRemoval(bookId)

        override fun onBookRestored(bookId: String, onlyIfRemoved: Boolean) {
            if (!onlyIfRemoved || removalAt(bookId) > 0L) clearRemoval(bookId)
        }

        override fun onChaptersReadChanged(chapterIds: Collection<String>, isRead: Boolean) {
            if (isRead) clearChaptersUnread(chapterIds) else recordChaptersUnread(chapterIds)
        }

        override fun onChaptersArchivedChanged(chapterIds: Collection<String>, isArchived: Boolean) =
            recordChaptersArchived(chapterIds, isArchived)

        override fun onChaptersDeleted(chapterIds: Collection<String>) = recordChaptersDeleted(chapterIds)

        override fun onChaptersRestored(chapterIds: Collection<String>, onlyIfDeleted: Boolean) =
            recordChaptersRestored(chapterIds, onlyIfDeleted)

        override fun onChapterTitleChanged(chapterId: String) = recordChapterTitleChange(chapterId)

        override fun onChaptersTextUpdated(chapterIds: Collection<String>) = clearLocalSpaceSaved(chapterIds)

        override fun onChapterContentEdited(chapterId: String, editedAt: Long) =
            recordChapterContentEdited(chapterId, editedAt)

        override fun isChapterEdited(): (String) -> Boolean = readEditedChaptersMap()::has

        override fun onChaptersSpaceSaved(chapterIds: Collection<String>) = recordLocalSpaceSaved(chapterIds)

        override fun onGlossariesUpserted(glossaries: Collection<com.example.data.local.GlossaryEntity>) =
            recordGlossariesUpdate(glossaries.map { it.bookId to it.originalText })

        override fun onGlossariesDeleted(glossaries: Collection<com.example.data.local.GlossaryEntity>) =
            recordGlossariesRemoval(glossaries.map { it.bookId to it.originalText })

        override fun onBookmarkDeleted(bookmarkId: String) = recordBookmarkRemoval(bookmarkId)

        override fun onBookmarkUpserted(bookmarkId: String) = clearBookmarkRemoval(bookmarkId)

        override fun onReplacementRuleDeleted(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) =
            recordTextRuleRemoval(bookId, pattern, replacement, isRegex)

        override fun onReplacementRuleUpserted(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) =
            clearTextRuleRemoval(bookId, pattern, replacement, isRegex)

        override fun maxChapterUnreadAt(chapterIds: Collection<String>): Long =
            maxChapterUnreadTimestamp(chapterIds)
    }

    // ---------------- Handoff ----------------

    private fun loadSavedHandoff(): CloudSync.HandoffOffer? {
        val raw = syncPrefs.getString(CloudSync.KEY_HANDOFF, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val bookId = o.optString("bookId")
            val chapterId = o.optString("chapterId")
            if (bookId.isBlank() || chapterId.isBlank()) return null
            CloudSync.HandoffOffer(
                bookId = bookId,
                bookTitle = o.optString("bookTitle"),
                chapterId = chapterId,
                chapterNumber = o.optInt("chapterNumber"),
                paragraphIndex = o.optInt("para"),
                syncedAt = o.optLong("at")
            )
        }.getOrNull()
    }

    fun saveHandoff(offer: CloudSync.HandoffOffer) {
        val json = JSONObject()
            .put("bookId", offer.bookId)
            .put("bookTitle", offer.bookTitle)
            .put("chapterId", offer.chapterId)
            .put("chapterNumber", offer.chapterNumber)
            .put("para", offer.paragraphIndex)
            .put("at", offer.syncedAt)
            .toString()
        syncPrefs.edit().putString(CloudSync.KEY_HANDOFF, json).apply()
        _handoffOffer.value = offer
    }

    fun dismissHandoff() {
        syncPrefs.edit().remove(CloudSync.KEY_HANDOFF).apply()
        _handoffOffer.value = null
    }

    // ---------------- Cloud Cache Reset ----------------

    fun clearCloudSyncCache(editor: SharedPreferences.Editor) {
        editor.remove(CloudSync.KEY_PULLED + "_cloud")
            .remove(CloudSync.KEY_LOCAL_STAMPS + "_cloud")
            .remove(CloudSync.KEY_BOOK_WAITS)
            .remove(CloudSync.KEY_META_RECHECK)
            .remove("legacy_text_cleaned_cloud")
            .remove(CloudSync.KEY_TEXT_RUNNING)
            .remove(CloudSync.KEY_TEXT_MSG)
            .remove(CloudSync.KEY_TEXT_ERROR)
            .remove(CloudSync.KEY_TEXT_LAST)
            .remove(SyncDevices.KEY_SEEN)
        for (key in syncPrefs.all.keys) {
            if (key.startsWith("tpush_cloud_") ||
                key.startsWith("tpull_cloud_") ||
                key.startsWith("tpull2_cloud_") ||
                key.startsWith("tstate_cloud_") ||
                key.startsWith("tstate2_cloud_") ||
                key.startsWith("tstate3_cloud_") ||
                key.startsWith("twait_cloud_") ||
                key.startsWith("tunpub_cloud_") ||
                key.startsWith("towned_cloud_") ||
                key.startsWith("trecent_cloud_") ||
                key.startsWith("torphans_cloud_") ||
                key.startsWith("rtext_cloud_") ||
                key.startsWith(CloudSync.KEY_CLOUD_TEXT_PREFIX)
            ) {
                editor.remove(key)
            }
        }
    }

    // ---------------- Atomic Map Helpers ----------------

    fun readMapLocked(key: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString(key, "{}")!!) }.getOrDefault(JSONObject())

    fun readMap(key: String): JSONObject = synchronized(prefsLock) { readMapLocked(key) }

    fun mergeMapAtomic(key: String, incoming: JSONObject?): JSONObject = synchronized(prefsLock) {
        val live = readMapLocked(key)
        var changed = false
        if (incoming != null) {
            for (k in incoming.keys()) {
                val r = incoming.optLong(k, 0L)
                if (r > live.optLong(k, 0L)) {
                    live.put(k, r)
                    changed = true
                }
            }
        }
        if (changed) syncPrefs.edit().putString(key, live.toString()).apply()
        live
    }

    // ---------------- Books & Removals ----------------

    fun recordRemoval(bookId: String) {
        if (bookId.isBlank()) return
        synchronized(prefsLock) {
            val removedSet = readMapLocked(CloudSync.KEY_REMOVED)
            val restoredSet = readMapLocked(CloudSync.KEY_RESTORED)
            val prev = maxOf(removedSet.optLong(bookId, 0L), restoredSet.optLong(bookId, 0L))
            removedSet.put(bookId, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(CloudSync.KEY_REMOVED, removedSet.toString()).apply()
        }
    }

    fun removalAt(bookId: String): Long = synchronized(prefsLock) {
        readMapLocked(CloudSync.KEY_REMOVED).optLong(bookId, 0L)
    }

    fun clearRemoval(bookId: String) {
        if (bookId.isBlank()) return
        synchronized(prefsLock) {
            val removedSet = readMapLocked(CloudSync.KEY_REMOVED)
            val restoredSet = readMapLocked(CloudSync.KEY_RESTORED)
            val prev = maxOf(removedSet.optLong(bookId, 0L), restoredSet.optLong(bookId, 0L))
            restoredSet.put(bookId, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(CloudSync.KEY_RESTORED, restoredSet.toString()).apply()
        }
    }

    fun recordBooksFieldsUpdate(bookIds: Collection<String>, fields: Collection<String>) {
        if (bookIds.isEmpty() || fields.isEmpty()) return
        val validFields = fields.filter { it in CloudSync.BOOK_META_FIELDS }
        if (validFields.isEmpty()) return
        synchronized(prefsLock) {
            val fieldMap = readMapLocked(CloudSync.KEY_BOOK_FIELD_AT)
            val legacyMap = readMapLocked(CloudSync.KEY_BOOK_META_AT)
            val now = System.currentTimeMillis()
            var changed = false
            for (bid in bookIds) {
                if (bid.isBlank()) continue
                val legacyTs = legacyMap.optLong(bid, 0L)
                for (f in validFields) {
                    val fk = CloudSync.bookFieldKey(bid, f)
                    val prev = maxOf(fieldMap.optLong(fk, 0L), legacyTs)
                    fieldMap.put(fk, maxOf(now, prev + 1L))
                    changed = true
                }
            }
            if (changed) syncPrefs.edit().putString(CloudSync.KEY_BOOK_FIELD_AT, fieldMap.toString()).apply()
        }
    }

    fun bookFieldAt(bookId: String, field: String): Long = synchronized(prefsLock) {
        val fTs = readMapLocked(CloudSync.KEY_BOOK_FIELD_AT).optLong(CloudSync.bookFieldKey(bookId, field), 0L)
        if (fTs > 0L) fTs else readMapLocked(CloudSync.KEY_BOOK_META_AT).optLong(bookId, 0L)
    }

    fun bookMetaAt(bookId: String): Long = synchronized(prefsLock) {
        val fieldMap = readMapLocked(CloudSync.KEY_BOOK_FIELD_AT)
        var max = readMapLocked(CloudSync.KEY_BOOK_META_AT).optLong(bookId, 0L)
        for (f in CloudSync.BOOK_META_FIELDS) {
            val ts = fieldMap.optLong(CloudSync.bookFieldKey(bookId, f), 0L)
            if (ts > max) max = ts
        }
        max
    }

    // ---------------- Bookmarks & Text Rules ----------------

    fun recordBookmarkRemoval(bookmarkId: String) {
        if (bookmarkId.isBlank()) return
        synchronized(prefsLock) {
            val set = readMapLocked(CloudSync.KEY_DELETED_BOOKMARKS)
            val prev = set.optLong(bookmarkId, 0L)
            set.put(bookmarkId, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(CloudSync.KEY_DELETED_BOOKMARKS, set.toString()).apply()
        }
    }

    fun bookmarkDeletedAt(bookmarkId: String): Long =
        readMap(CloudSync.KEY_DELETED_BOOKMARKS).optLong(bookmarkId, 0L)

    fun clearBookmarkRemoval(bookmarkId: String) {
        if (bookmarkId.isBlank()) return
        synchronized(prefsLock) {
            val set = readMapLocked(CloudSync.KEY_DELETED_BOOKMARKS)
            if (set.has(bookmarkId)) {
                set.remove(bookmarkId)
                syncPrefs.edit().putString(CloudSync.KEY_DELETED_BOOKMARKS, set.toString()).apply()
            }
        }
    }

    fun recordTextRuleRemoval(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) {
        if (pattern.isBlank()) return
        val key = CloudSync.textRuleKey(bookId, pattern, replacement, isRegex)
        synchronized(prefsLock) {
            val set = readMapLocked(CloudSync.KEY_DELETED_TEXT_RULES)
            val prev = set.optLong(key, 0L)
            set.put(key, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(CloudSync.KEY_DELETED_TEXT_RULES, set.toString()).apply()
        }
    }

    fun textRuleDeletedAt(bookId: String?, pattern: String, replacement: String, isRegex: Boolean): Long =
        readMap(CloudSync.KEY_DELETED_TEXT_RULES).optLong(CloudSync.textRuleKey(bookId, pattern, replacement, isRegex), 0L)

    fun clearTextRuleRemoval(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) {
        if (pattern.isBlank()) return
        val key = CloudSync.textRuleKey(bookId, pattern, replacement, isRegex)
        synchronized(prefsLock) {
            val set = readMapLocked(CloudSync.KEY_DELETED_TEXT_RULES)
            if (set.has(key)) {
                set.remove(key)
                syncPrefs.edit().putString(CloudSync.KEY_DELETED_TEXT_RULES, set.toString()).apply()
            }
        }
    }

    // ---------------- Glossaries ----------------

    fun recordGlossariesUpdate(entries: Collection<Pair<String, String>>, timestamp: Long = System.currentTimeMillis()) {
        if (entries.isEmpty()) return
        synchronized(prefsLock) {
            val upd = readMapLocked(CloudSync.KEY_GLOSSARY_UPDATED)
            val del = readMapLocked(CloudSync.KEY_GLOSSARY_DELETED)
            var changed = false
            for ((bookId, originalText) in entries) {
                if (bookId.isBlank() || originalText.isBlank()) continue
                val key = CloudSync.glossaryKey(bookId, originalText)
                val prev = maxOf(upd.optLong(key, 0L), del.optLong(key, 0L))
                upd.put(key, maxOf(timestamp, prev + 1L))
                changed = true
            }
            if (changed) syncPrefs.edit().putString(CloudSync.KEY_GLOSSARY_UPDATED, upd.toString()).apply()
        }
    }

    fun recordGlossariesRemoval(entries: Collection<Pair<String, String>>) {
        if (entries.isEmpty()) return
        synchronized(prefsLock) {
            val upd = readMapLocked(CloudSync.KEY_GLOSSARY_UPDATED)
            val del = readMapLocked(CloudSync.KEY_GLOSSARY_DELETED)
            val now = System.currentTimeMillis()
            var changed = false
            for ((bookId, originalText) in entries) {
                if (bookId.isBlank() || originalText.isBlank()) continue
                val key = CloudSync.glossaryKey(bookId, originalText)
                val prev = maxOf(upd.optLong(key, 0L), del.optLong(key, 0L))
                del.put(key, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) syncPrefs.edit().putString(CloudSync.KEY_GLOSSARY_DELETED, del.toString()).apply()
        }
    }

    fun glossaryDeletedAt(bookId: String, originalText: String): Long =
        readMap(CloudSync.KEY_GLOSSARY_DELETED).optLong(CloudSync.glossaryKey(bookId, originalText), 0L)

    fun glossaryUpdatedAt(bookId: String, originalText: String): Long =
        readMap(CloudSync.KEY_GLOSSARY_UPDATED).optLong(CloudSync.glossaryKey(bookId, originalText), 0L)

    // ---------------- Chapters (Read, Archive, Delete, Rename, Space Saver, Edits) ----------------

    fun recordChaptersUnread(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val unread = readMapLocked(CloudSync.KEY_UNREAD_MARKS)
            val read = readMapLocked(CloudSync.KEY_READ_MARKS)
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val prev = maxOf(unread.optLong(cid, 0L), read.optLong(cid, 0L))
                unread.put(cid, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) syncPrefs.edit().putString(CloudSync.KEY_UNREAD_MARKS, unread.toString()).apply()
        }
    }

    fun chapterUnreadAt(chapterId: String): Long =
        readMap(CloudSync.KEY_UNREAD_MARKS).optLong(chapterId, 0L)

    fun maxChapterUnreadTimestamp(chapterIds: Collection<String>): Long {
        if (chapterIds.isEmpty()) return 0L
        synchronized(prefsLock) {
            val map = readMapLocked(CloudSync.KEY_UNREAD_MARKS)
            if (map.length() == 0) return 0L
            var max = 0L
            for (cid in chapterIds) {
                val ts = map.optLong(cid, 0L)
                if (ts > max) max = ts
            }
            return max
        }
    }

    fun clearChaptersUnread(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val unread = readMapLocked(CloudSync.KEY_UNREAD_MARKS)
            val read = readMapLocked(CloudSync.KEY_READ_MARKS)
            val now = System.currentTimeMillis()
            var unreadChanged = false
            var readChanged = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val u = unread.optLong(cid, 0L)
                if (u > 0L) {
                    val prev = maxOf(u, read.optLong(cid, 0L))
                    read.put(cid, maxOf(now, prev + 1L))
                    unread.remove(cid)
                    unreadChanged = true
                    readChanged = true
                }
            }
            if (unreadChanged || readChanged) {
                syncPrefs.edit().apply {
                    if (unreadChanged) putString(CloudSync.KEY_UNREAD_MARKS, unread.toString())
                    if (readChanged) putString(CloudSync.KEY_READ_MARKS, read.toString())
                }.apply()
            }
        }
    }

    fun recordChaptersArchived(chapterIds: Collection<String>, isArchived: Boolean) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val hidden = readMapLocked(CloudSync.KEY_ARCHIVE_HIDDEN_AT)
            val visible = readMapLocked(CloudSync.KEY_ARCHIVE_VISIBLE_AT)
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val prev = maxOf(hidden.optLong(cid, 0L), visible.optLong(cid, 0L))
                val ts = maxOf(now, prev + 1L)
                if (isArchived) hidden.put(cid, ts) else visible.put(cid, ts)
                changed = true
            }
            if (changed) {
                syncPrefs.edit().apply {
                    if (isArchived) putString(CloudSync.KEY_ARCHIVE_HIDDEN_AT, hidden.toString())
                    else putString(CloudSync.KEY_ARCHIVE_VISIBLE_AT, visible.toString())
                }.apply()
            }
            val localAuto = readLocalAutoArchivedLocked()
            if (localAuto.removeAll(chapterIds.toSet())) {
                syncPrefs.edit().putStringSet(CloudSync.KEY_LOCAL_AUTO_ARCHIVED, localAuto).apply()
            }
        }
    }

    fun recordLocalAutoArchived(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val set = readLocalAutoArchivedLocked()
            if (set.addAll(chapterIds)) {
                syncPrefs.edit().putStringSet(CloudSync.KEY_LOCAL_AUTO_ARCHIVED, set).apply()
            }
        }
    }

    fun chapterArchiveVisibleIds(): Set<String> {
        val map = readMap(CloudSync.KEY_ARCHIVE_VISIBLE_AT)
        if (map.length() == 0) return emptySet()
        val out = HashSet<String>(map.length())
        for (k in map.keys()) {
            if (map.optLong(k, 0L) > 0L) out.add(k)
        }
        return out
    }

    fun recordChapterTitleChange(chapterId: String) {
        if (chapterId.isBlank()) return
        synchronized(prefsLock) {
            val map = readMapLocked(CloudSync.KEY_CHAPTER_TITLE_AT)
            val prev = map.optLong(chapterId, 0L)
            map.put(chapterId, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(CloudSync.KEY_CHAPTER_TITLE_AT, map.toString()).apply()
        }
    }

    fun recordLocalSpaceSaved(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val saved = readSpaceSavedMapLocked()
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val prev = saved.optLong(cid, 0L)
                saved.put(cid, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) spaceSaverPrefs.edit().putString(CloudSync.KEY_LOCAL_SPACE_SAVED, saved.toString()).apply()
        }
    }

    fun clearLocalSpaceSaved(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val saved = readSpaceSavedMapLocked()
            if (saved.length() == 0) return
            var changed = false
            for (cid in chapterIds) {
                if (saved.has(cid)) {
                    saved.remove(cid)
                    changed = true
                }
            }
            if (changed) spaceSaverPrefs.edit().putString(CloudSync.KEY_LOCAL_SPACE_SAVED, saved.toString()).apply()
        }
    }

    private fun readSpaceSavedMapLocked(): JSONObject =
        runCatching { JSONObject(spaceSaverPrefs.getString(CloudSync.KEY_LOCAL_SPACE_SAVED, "{}")!!) }.getOrDefault(JSONObject())

    fun readSpaceSavedMap(): JSONObject = synchronized(prefsLock) { readSpaceSavedMapLocked() }

    fun recordChapterContentEdited(chapterId: String, editedAt: Long = System.currentTimeMillis()) {
        if (chapterId.isBlank() || editedAt <= 0L) return
        synchronized(prefsLock) {
            val map = readEditedChaptersMapLocked()
            val prev = map.optLong(chapterId, 0L)
            if (editedAt > prev) {
                map.put(chapterId, editedAt)
                editedChaptersPrefs.edit().putString(CloudSync.KEY_CHAPTER_EDITED_AT, map.toString()).apply()
            }
        }
    }

    private fun readEditedChaptersMapLocked(): JSONObject =
        runCatching { JSONObject(editedChaptersPrefs.getString(CloudSync.KEY_CHAPTER_EDITED_AT, "{}")!!) }.getOrDefault(JSONObject())

    fun readEditedChaptersMap(): JSONObject = synchronized(prefsLock) { readEditedChaptersMapLocked() }

    fun readLocalAutoArchivedLocked(): MutableSet<String> =
        syncPrefs.getStringSet(CloudSync.KEY_LOCAL_AUTO_ARCHIVED, emptySet()).orEmpty().toMutableSet()

    fun localAutoArchivedSet(): Set<String> = synchronized(prefsLock) { readLocalAutoArchivedLocked() }

    fun recordChaptersDeleted(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val del = readMapLocked(CloudSync.KEY_DELETED_CHAPTERS)
            val res = readMapLocked(CloudSync.KEY_RESTORED_CHAPTERS)
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val prev = maxOf(del.optLong(cid, 0L), res.optLong(cid, 0L))
                del.put(cid, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) syncPrefs.edit().putString(CloudSync.KEY_DELETED_CHAPTERS, del.toString()).apply()
        }
    }

    fun recordChaptersRestored(chapterIds: Collection<String>, onlyIfDeleted: Boolean = false) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val del = readMapLocked(CloudSync.KEY_DELETED_CHAPTERS)
            if (onlyIfDeleted && del.length() == 0) return
            val res = readMapLocked(CloudSync.KEY_RESTORED_CHAPTERS)
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val delAt = del.optLong(cid, 0L)
                if (onlyIfDeleted && delAt <= 0L) continue
                val prev = maxOf(delAt, res.optLong(cid, 0L))
                res.put(cid, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) syncPrefs.edit().putString(CloudSync.KEY_RESTORED_CHAPTERS, res.toString()).apply()
        }
    }
}
