package com.example.data.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.background.AutoBackupWorker
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps several phones/tablets in step through the backup folder (pick a Google Drive folder and
 * the Drive app carries it between devices — no account setup here).
 *
 * The folder gets an "Inkvault-sync" subfolder with one small file per novel plus a manifest of
 * per-novel fingerprints, so a sync only reads and writes the novels that changed. Each novel's
 * file holds its details, chapter list and read marks, bookmarks and the exact reading
 * position, but not chapter text: a chapter opened on another device downloads itself on
 * demand. Merging is additive — nothing is lost if two devices were used offline — and the
 * most recent reading position wins.
 */
class CloudSync(private val context: Context, private val repository: NovelRepository) {

    data class Summary(
        val booksAdded: Int,
        val positionsUpdated: Int,
        val chaptersMarkedRead: Int,
        val removed: Int,
        /** Chapters whose text came from another device. */
        val chaptersFilled: Int = 0
    )

    data class HandoffOffer(
        val bookId: String,
        val bookTitle: String,
        val chapterId: String,
        val chapterNumber: Int,
        val paragraphIndex: Int,
        val syncedAt: Long
    )

    private val mutex = Mutex()
    private val prefsLock = Any()
    private val progressPrefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
    private val syncPrefs = context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)
    // Kept separate from cloud_sync.xml so Space Saver and edit metadata never bloat progress-sync writes.
    private val spaceSaverPrefs = context.getSharedPreferences("cloud_sync_space_saver", Context.MODE_PRIVATE)
    private val editedChaptersPrefs = context.getSharedPreferences("cloud_sync_edits", Context.MODE_PRIVATE)

    init {
        if (!syncPrefs.getBoolean(KEY_CTEXT_CLEANUP_V1, false)) {
            val legacySaved = syncPrefs.getString(KEY_LOCAL_SPACE_SAVED, null)
            if (!legacySaved.isNullOrBlank() && !spaceSaverPrefs.contains(KEY_LOCAL_SPACE_SAVED)) {
                spaceSaverPrefs.edit().putString(KEY_LOCAL_SPACE_SAVED, legacySaved).apply()
            }
            syncPrefs.edit().apply {
                remove(KEY_LOCAL_SPACE_SAVED)
                for (k in syncPrefs.all.keys) {
                    if (k.startsWith(KEY_CLOUD_TEXT_PREFIX)) remove(k)
                }
                putBoolean(KEY_CTEXT_CLEANUP_V1, true)
            }.apply()
        }
        repository.syncTracker = object : NovelRepository.SyncChangeTracker {
            override fun onBooksFieldsChanged(bookIds: Collection<String>, changedFields: Set<String>) {
                recordBooksFieldsUpdate(bookIds, changedFields)
            }

            override fun onBookSoftDeleted(bookId: String) {
                recordRemoval(bookId)
            }

            override fun onBookRestored(bookId: String, onlyIfRemoved: Boolean) {
                if (onlyIfRemoved) {
                    if (removalAt(bookId) > 0L) clearRemoval(bookId)
                } else {
                    clearRemoval(bookId)
                }
            }

            override fun onChaptersReadChanged(chapterIds: Collection<String>, isRead: Boolean) {
                if (isRead) clearChaptersUnread(chapterIds) else recordChaptersUnread(chapterIds)
            }

            override fun onChaptersArchivedChanged(chapterIds: Collection<String>, isArchived: Boolean) {
                recordChaptersArchived(chapterIds, isArchived)
            }

            override fun onChaptersDeleted(chapterIds: Collection<String>) {
                recordChaptersDeleted(chapterIds)
            }

            override fun onChaptersRestored(chapterIds: Collection<String>, onlyIfDeleted: Boolean) {
                recordChaptersRestored(chapterIds, onlyIfDeleted)
            }

            override fun onChapterTitleChanged(chapterId: String) {
                recordChapterTitleChange(chapterId)
            }

            override fun onChaptersTextUpdated(chapterIds: Collection<String>) {
                clearLocalSpaceSaved(chapterIds)
            }

            override fun onChapterContentEdited(chapterId: String, editedAt: Long) {
                recordChapterContentEdited(chapterId, editedAt)
            }

            override fun onChaptersSpaceSaved(chapterIds: Collection<String>) {
                recordLocalSpaceSaved(chapterIds)
            }

            override fun onGlossariesUpserted(glossaries: Collection<com.example.data.local.GlossaryEntity>) {
                recordGlossariesUpdate(glossaries.map { it.bookId to it.originalText })
            }

            override fun onGlossariesDeleted(glossaries: Collection<com.example.data.local.GlossaryEntity>) {
                recordGlossariesRemoval(glossaries.map { it.bookId to it.originalText })
            }

            override fun onBookmarkDeleted(bookmarkId: String) {
                recordBookmarkRemoval(bookmarkId)
            }

            override fun onBookmarkUpserted(bookmarkId: String) {
                clearBookmarkRemoval(bookmarkId)
            }

            override fun onReplacementRuleDeleted(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) {
                recordTextRuleRemoval(bookId, pattern, replacement, isRegex)
            }

            override fun onReplacementRuleUpserted(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) {
                clearTextRuleRemoval(bookId, pattern, replacement, isRegex)
            }

            override fun maxChapterUnreadAt(chapterIds: Collection<String>): Long =
                maxChapterUnreadTimestamp(chapterIds)
        }
    }

    private val _handoffOffer = kotlinx.coroutines.flow.MutableStateFlow<HandoffOffer?>(loadSavedHandoff())
    val handoffOffer: kotlinx.coroutines.flow.StateFlow<HandoffOffer?> = _handoffOffer

    private fun loadSavedHandoff(): HandoffOffer? {
        val raw = syncPrefs.getString(KEY_HANDOFF, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val bookId = o.optString("bookId")
            val chapterId = o.optString("chapterId")
            if (bookId.isBlank() || chapterId.isBlank()) return null
            HandoffOffer(
                bookId = bookId,
                bookTitle = o.optString("bookTitle"),
                chapterId = chapterId,
                chapterNumber = o.optInt("chapterNumber"),
                paragraphIndex = o.optInt("para"),
                syncedAt = o.optLong("at")
            )
        }.getOrNull()
    }

    private fun saveHandoff(offer: HandoffOffer) {
        val json = JSONObject()
            .put("bookId", offer.bookId)
            .put("bookTitle", offer.bookTitle)
            .put("chapterId", offer.chapterId)
            .put("chapterNumber", offer.chapterNumber)
            .put("para", offer.paragraphIndex)
            .put("at", offer.syncedAt)
            .toString()
        syncPrefs.edit().putString(KEY_HANDOFF, json).apply()
        _handoffOffer.value = offer
    }

    fun dismissHandoff() {
        syncPrefs.edit().remove(KEY_HANDOFF).apply()
        _handoffOffer.value = null
    }

    /** On when a sync password is set (cloud), or when folder sync is switched on. */
    val isEnabled: Boolean get() = isCloud || (syncPrefs.getBoolean(KEY_ENABLED, false) && folder() != null)
    fun setEnabled(on: Boolean) = syncPrefs.edit().putBoolean(KEY_ENABLED, on).apply()

    // ---------------- cloud sync (password) ----------------

    private fun cloudCrypto(): SyncCrypto? = SyncCrypto.import(syncPrefs.getString(KEY_CLOUD, null))
    val isCloud: Boolean get() = cloudCrypto() != null && serviceUrl().isNotBlank()
    fun hasPassword(): Boolean = cloudCrypto() != null
    /** 32-hex cloud space ID derived from the sync password (used for ALLOWED_SPACES on private servers). */
    fun spaceId(): String? = cloudCrypto()?.space

    fun serviceUrl(): String = syncPrefs.getString(KEY_SERVICE_URL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVICE_URL
    fun setServiceUrl(url: String) = syncPrefs.edit().putString(KEY_SERVICE_URL, url.trim()).apply()

    /**
     * Turns on cloud sync with [password] (the same on every phone) and syncs right away.
     * A new password means a different mailbox, so all cached manifest & chapter-text stamps are cleared.
     */
    suspend fun setPassword(password: String): Result<Summary> {
        cancelTextSync = false
        val crypto = withContext(Dispatchers.Default) { SyncCrypto.fromPassword(password) }
        syncPrefs.edit().apply {
            clearCloudSyncCache(this)
            putString(KEY_CLOUD, crypto.export())
        }.apply()
        return syncNow()
    }

    fun signOut() {
        runCatching { com.example.background.TextSyncWorker.cancelNow(context) }
        syncPrefs.edit().apply {
            remove(KEY_CLOUD)
            clearCloudSyncCache(this)
        }.apply()
    }

    private fun clearCloudSyncCache(editor: android.content.SharedPreferences.Editor) {
        editor.remove(KEY_PULLED + "_cloud")
            .remove(KEY_LOCAL_STAMPS + "_cloud")
            .remove(KEY_BOOK_WAITS)
            .remove("legacy_text_cleaned_cloud")
            .remove(KEY_TEXT_RUNNING)
            .remove(KEY_TEXT_MSG)
            .remove(KEY_TEXT_ERROR)
            .remove(KEY_TEXT_LAST)
        for (key in syncPrefs.all.keys) {
            if (key.startsWith("tpush_cloud_") ||
                key.startsWith("tpull_cloud_") ||
                key.startsWith("tpull2_cloud_") ||
                key.startsWith("tstate_cloud_") ||
                key.startsWith("tstate2_cloud_") ||
                key.startsWith("tstate3_cloud_") ||
                key.startsWith("twait_cloud_") ||
                key.startsWith("tunpub_cloud_") ||
                key.startsWith("rtext_cloud_") ||
                key.startsWith(KEY_CLOUD_TEXT_PREFIX)
            ) {
                editor.remove(key)
            }
        }
    }

    /** Where the novels' sync files live: the cloud mailbox when a password is set, else the folder. */
    private interface Store {
        fun readRaw(name: String): String?
        fun read(name: String): JSONObject? = readRaw(name)?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        fun write(name: String, text: String)
        fun deleteLegacyTextFiles(): Int = -1
        fun legacy(): JSONObject? = null
        val id: String
    }

    private fun openStore(): Store {
        cloudCrypto()?.takeIf { serviceUrl().isNotBlank() }?.let { crypto ->
            val cloud = CloudStore(serviceUrl(), crypto)
            return object : Store {
                override val id = "cloud"
                override fun readRaw(name: String) = cloud.read(name)
                override fun write(name: String, text: String) = cloud.write(name, text)
                override fun deleteLegacyTextFiles() = cloud.deleteLegacyTextFiles()
            }
        }
        val tree = folder() ?: throw IllegalStateException("Set a sync password (or choose a backup folder) first")
        val dir = SyncFolder(tree)
        return object : Store {
            override val id = "folder"
            override fun readRaw(name: String) = dir.file(name)?.let { readText(it) }
            override fun write(name: String, text: String) = dir.write(name, text)
            override fun legacy() = dir.legacyFile()?.let { read(it) }
        }
    }
    fun lastSync(): Long = syncPrefs.getLong(KEY_LAST, 0L)
    fun lastError(): String? = syncPrefs.getString(KEY_ERROR, null)

    private fun folder(): Uri? =
        AutoBackupWorker.prefs(context).getString(AutoBackupWorker.KEY_TREE, null)?.let(Uri::parse)

    private fun readMapLocked(key: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString(key, "{}")!!) }.getOrDefault(JSONObject())

    private fun readMap(key: String): JSONObject = synchronized(prefsLock) { readMapLocked(key) }

    /**
     * Atomically merges [incoming] into the LIVE map stored in [syncPrefs] under [key],
     * taking max(live[k], incoming[k]) for every key, persists it, and returns a snapshot copy.
     * Guarantees concurrent edits/deletions on other threads during sync are NEVER clobbered.
     */
    private fun mergeMapAtomic(key: String, incoming: JSONObject?): JSONObject = synchronized(prefsLock) {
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
        if (changed) {
            syncPrefs.edit().putString(key, live.toString()).apply()
        }
        JSONObject(live.toString())
    }

    /** Records a removed novel so other devices drop it too instead of bringing it back. */
    fun recordRemoval(bookId: String) {
        if (bookId.isBlank()) return
        synchronized(prefsLock) {
            val removedSet = readMapLocked(KEY_REMOVED)
            val restoredSet = readMapLocked(KEY_RESTORED)
            val prev = maxOf(removedSet.optLong(bookId, 0L), restoredSet.optLong(bookId, 0L))
            val ts = maxOf(System.currentTimeMillis(), prev + 1L)
            removedSet.put(bookId, ts)
            syncPrefs.edit().putString(KEY_REMOVED, removedSet.toString()).apply()
        }
    }

    private fun removalAt(bookId: String): Long = synchronized(prefsLock) {
        readMapLocked(KEY_REMOVED).optLong(bookId, 0L)
    }

    /** A novel restored from the Trash (or re-added) is live again everywhere without altering reading timestamps. */
    fun clearRemoval(bookId: String) {
        if (bookId.isBlank()) return
        synchronized(prefsLock) {
            val removedSet = readMapLocked(KEY_REMOVED)
            val restoredSet = readMapLocked(KEY_RESTORED)
            val prev = maxOf(removedSet.optLong(bookId, 0L), restoredSet.optLong(bookId, 0L))
            val ts = maxOf(System.currentTimeMillis(), prev + 1L)
            restoredSet.put(bookId, ts)
            syncPrefs.edit().putString(KEY_RESTORED, restoredSet.toString()).apply()
        }
    }

    /**
     * Stops any in-flight chapter-text upload first, then deletes all encrypted blobs stored on
     * the cloud sync server for this password and signs out so nothing can be re-uploaded after delete.
     */
    suspend fun deleteCloudData(): Result<Unit> = withContext(Dispatchers.IO) {
        cancelTextSync = true
        runCatching { com.example.background.TextSyncWorker.cancelNow(context) }
        try {
            mutex.withLock {
                textMutex.withLock {
                    runCatching {
                        val crypto = cloudCrypto() ?: throw IllegalStateException("Cloud sync is not signed in")
                        val url = serviceUrl().takeIf { it.isNotBlank() } ?: throw IllegalStateException("Sync service URL is empty")
                        CloudStore(url, crypto).deleteSpace()
                        signOut()
                    }
                }
            }
        } finally {
            cancelTextSync = false
        }
    }

    /** Records a deleted bookmark so sync does not re-insert it on this or other devices. */
    fun recordBookmarkRemoval(bookmarkId: String) {
        if (bookmarkId.isBlank()) return
        synchronized(prefsLock) {
            val set = readMapLocked(KEY_DELETED_BOOKMARKS)
            val prev = set.optLong(bookmarkId, 0L)
            set.put(bookmarkId, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(KEY_DELETED_BOOKMARKS, set.toString()).apply()
        }
    }

    fun bookmarkDeletedAt(bookmarkId: String): Long =
        readMap(KEY_DELETED_BOOKMARKS).optLong(bookmarkId, 0L)

    /** Clears a bookmark tombstone if the same bookmark ID is created again or restored from backup. */
    fun clearBookmarkRemoval(bookmarkId: String) {
        if (bookmarkId.isBlank()) return
        synchronized(prefsLock) {
            val set = readMapLocked(KEY_DELETED_BOOKMARKS)
            if (set.has(bookmarkId)) {
                set.remove(bookmarkId)
                syncPrefs.edit().putString(KEY_DELETED_BOOKMARKS, set.toString()).apply()
            }
        }
    }

    /** Records a deleted or replaced text rule so sync does not resurrect old copies. */
    fun recordTextRuleRemoval(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) {
        if (pattern.isBlank()) return
        val key = textRuleKey(bookId, pattern, replacement, isRegex)
        synchronized(prefsLock) {
            val set = readMapLocked(KEY_DELETED_TEXT_RULES)
            val prev = set.optLong(key, 0L)
            set.put(key, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(KEY_DELETED_TEXT_RULES, set.toString()).apply()
        }
    }

    fun textRuleDeletedAt(bookId: String?, pattern: String, replacement: String, isRegex: Boolean): Long =
        readMap(KEY_DELETED_TEXT_RULES).optLong(textRuleKey(bookId, pattern, replacement, isRegex), 0L)

    /** Clears a text rule tombstone if the user explicitly re-creates the same rule or restores from backup. */
    fun clearTextRuleRemoval(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) {
        if (pattern.isBlank()) return
        val key = textRuleKey(bookId, pattern, replacement, isRegex)
        synchronized(prefsLock) {
            val set = readMapLocked(KEY_DELETED_TEXT_RULES)
            if (set.has(key)) {
                set.remove(key)
                syncPrefs.edit().putString(KEY_DELETED_TEXT_RULES, set.toString()).apply()
            }
        }
    }

    /** Records a glossary term add/edit timestamp so edits propagate to other phones. */
    fun recordGlossaryUpdate(bookId: String, originalText: String, timestamp: Long = System.currentTimeMillis()) {
        if (bookId.isBlank() || originalText.isBlank()) return
        recordGlossariesUpdate(listOf(bookId to originalText), timestamp)
    }

    /** Batch O(N) glossary add/edit recorder (single lock, single SharedPreferences write). */
    fun recordGlossariesUpdate(entries: Collection<Pair<String, String>>, timestamp: Long = System.currentTimeMillis()) {
        if (entries.isEmpty()) return
        synchronized(prefsLock) {
            val upd = readMapLocked(KEY_GLOSSARY_UPDATED)
            val del = readMapLocked(KEY_GLOSSARY_DELETED)
            var changed = false
            for ((bookId, originalText) in entries) {
                if (bookId.isBlank() || originalText.isBlank()) continue
                val key = glossaryKey(bookId, originalText)
                val prev = maxOf(upd.optLong(key, 0L), del.optLong(key, 0L))
                upd.put(key, maxOf(timestamp, prev + 1L))
                changed = true
            }
            if (changed) {
                syncPrefs.edit().putString(KEY_GLOSSARY_UPDATED, upd.toString()).apply()
            }
        }
    }

    /** Records a glossary term deletion so sync removes it on other phones instead of resurrecting it. */
    fun recordGlossaryRemoval(bookId: String, originalText: String) {
        if (bookId.isBlank() || originalText.isBlank()) return
        recordGlossariesRemoval(listOf(bookId to originalText))
    }

    /** Batch O(N) glossary deletion recorder (single lock, single SharedPreferences write). */
    fun recordGlossariesRemoval(entries: Collection<Pair<String, String>>) {
        if (entries.isEmpty()) return
        synchronized(prefsLock) {
            val upd = readMapLocked(KEY_GLOSSARY_UPDATED)
            val del = readMapLocked(KEY_GLOSSARY_DELETED)
            val now = System.currentTimeMillis()
            var changed = false
            for ((bookId, originalText) in entries) {
                if (bookId.isBlank() || originalText.isBlank()) continue
                val key = glossaryKey(bookId, originalText)
                val prev = maxOf(upd.optLong(key, 0L), del.optLong(key, 0L))
                del.put(key, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) {
                syncPrefs.edit().putString(KEY_GLOSSARY_DELETED, del.toString()).apply()
            }
        }
    }

    fun glossaryDeletedAt(bookId: String, originalText: String): Long =
        readMap(KEY_GLOSSARY_DELETED).optLong(glossaryKey(bookId, originalText), 0L)

    fun glossaryUpdatedAt(bookId: String, originalText: String): Long =
        readMap(KEY_GLOSSARY_UPDATED).optLong(glossaryKey(bookId, originalText), 0L)

    /** Records a chapter explicitly marked as unread so sync does not flip it back to read. */
    fun recordChapterUnread(chapterId: String) {
        if (chapterId.isBlank()) return
        recordChaptersUnread(listOf(chapterId))
    }

    /** Batch O(N) mark-as-unread recorder — handles 2,000+ chapters in a few milliseconds. */
    fun recordChaptersUnread(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val unread = readMapLocked(KEY_UNREAD_MARKS)
            val read = readMapLocked(KEY_READ_MARKS)
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val prev = maxOf(unread.optLong(cid, 0L), read.optLong(cid, 0L))
                unread.put(cid, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) {
                syncPrefs.edit().putString(KEY_UNREAD_MARKS, unread.toString()).apply()
            }
        }
    }

    fun chapterUnreadAt(chapterId: String): Long =
        readMap(KEY_UNREAD_MARKS).optLong(chapterId, 0L)

    fun maxChapterUnreadTimestamp(chapterIds: Collection<String>): Long {
        if (chapterIds.isEmpty()) return 0L
        synchronized(prefsLock) {
            val map = readMapLocked(KEY_UNREAD_MARKS)
            if (map.length() == 0) return 0L
            var max = 0L
            for (cid in chapterIds) {
                val ts = map.optLong(cid, 0L)
                if (ts > max) max = ts
            }
            return max
        }
    }

    /** Clears an unread tombstone when a chapter is marked read again. */
    fun clearChapterUnread(chapterId: String) {
        if (chapterId.isBlank()) return
        clearChaptersUnread(listOf(chapterId))
    }

    /** Batch O(N) mark-as-read recorder so re-reading cleanly supersedes any earlier unread mark. */
    fun clearChaptersUnread(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val unread = readMapLocked(KEY_UNREAD_MARKS)
            val read = readMapLocked(KEY_READ_MARKS)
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
                    if (unreadChanged) putString(KEY_UNREAD_MARKS, unread.toString())
                    if (readChanged) putString(KEY_READ_MARKS, read.toString())
                }.apply()
            }
        }
    }

    /** Batch O(N) chapter hide/unhide (isArchived) recorder so hiding/unhiding syncs across phones. */
    fun recordChaptersArchived(chapterIds: Collection<String>, isArchived: Boolean) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val hidden = readMapLocked(KEY_ARCHIVE_HIDDEN_AT)
            val visible = readMapLocked(KEY_ARCHIVE_VISIBLE_AT)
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
                    if (isArchived) putString(KEY_ARCHIVE_HIDDEN_AT, hidden.toString())
                    else putString(KEY_ARCHIVE_VISIBLE_AT, visible.toString())
                }.apply()
            }
            // Any manual archive/unarchive clears local-only auto-archive tag for those chapters.
            val localAuto = readLocalAutoArchivedLocked()
            if (localAuto.removeAll(chapterIds.toSet())) {
                syncPrefs.edit().putStringSet(KEY_LOCAL_AUTO_ARCHIVED, localAuto).apply()
            }
        }
    }

    /** Marks chapters as auto-archived on THIS phone only (never synced to other devices). */
    fun recordLocalAutoArchived(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val set = readLocalAutoArchivedLocked()
            if (set.addAll(chapterIds)) {
                syncPrefs.edit().putStringSet(KEY_LOCAL_AUTO_ARCHIVED, set).apply()
            }
        }
    }

    /** Parses manually-unhidden chapter IDs once in O(N) for fast auto-archive checks. */
    fun chapterArchiveVisibleIds(): Set<String> {
        val map = readMap(KEY_ARCHIVE_VISIBLE_AT)
        if (map.length() == 0) return emptySet()
        val out = HashSet<String>(map.length())
        for (k in map.keys()) {
            if (map.optLong(k, 0L) > 0L) out.add(k)
        }
        return out
    }

    /** Records an explicit chapter rename so renamed chapter titles sync across phones. */
    fun recordChapterTitleChange(chapterId: String) {
        if (chapterId.isBlank()) return
        synchronized(prefsLock) {
            val map = readMapLocked(KEY_CHAPTER_TITLE_AT)
            val prev = map.optLong(chapterId, 0L)
            map.put(chapterId, maxOf(System.currentTimeMillis(), prev + 1L))
            syncPrefs.edit().putString(KEY_CHAPTER_TITLE_AT, map.toString()).apply()
        }
    }

    /** Marks chapters cleared locally by Space Saver so syncText() won't re-download them unless edited later. */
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
            if (changed) {
                spaceSaverPrefs.edit().putString(KEY_LOCAL_SPACE_SAVED, saved.toString()).apply()
            }
        }
    }

    /** Clears local Space Saver marks when a chapter's text is downloaded, edited, or restored from backup. */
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
            if (changed) {
                spaceSaverPrefs.edit().putString(KEY_LOCAL_SPACE_SAVED, saved.toString()).apply()
            }
        }
    }

    private fun readSpaceSavedMapLocked(): JSONObject =
        runCatching { JSONObject(spaceSaverPrefs.getString(KEY_LOCAL_SPACE_SAVED, "{}")!!) }.getOrDefault(JSONObject())

    private fun readSpaceSavedMap(): JSONObject = synchronized(prefsLock) { readSpaceSavedMapLocked() }

    /** Records a manual user edit timestamp so manual edits always beat later unedited scrapes. */
    fun recordChapterContentEdited(chapterId: String, editedAt: Long = System.currentTimeMillis()) {
        if (chapterId.isBlank() || editedAt <= 0L) return
        synchronized(prefsLock) {
            val map = readEditedChaptersMapLocked()
            val prev = map.optLong(chapterId, 0L)
            if (editedAt > prev) {
                map.put(chapterId, editedAt)
                editedChaptersPrefs.edit().putString(KEY_CHAPTER_EDITED_AT, map.toString()).apply()
            }
        }
    }

    private fun readEditedChaptersMapLocked(): JSONObject =
        runCatching { JSONObject(editedChaptersPrefs.getString(KEY_CHAPTER_EDITED_AT, "{}")!!) }.getOrDefault(JSONObject())

    private fun readEditedChaptersMap(): JSONObject = synchronized(prefsLock) { readEditedChaptersMapLocked() }

    private fun readLocalAutoArchivedLocked(): MutableSet<String> =
        syncPrefs.getStringSet(KEY_LOCAL_AUTO_ARCHIVED, emptySet()).orEmpty().toMutableSet()

    private fun localAutoArchivedSet(): Set<String> = synchronized(prefsLock) { readLocalAutoArchivedLocked() }

    /** Batch O(N) chapter deletion recorder so deleted chapters stay deleted across phones. */
    fun recordChaptersDeleted(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val del = readMapLocked(KEY_DELETED_CHAPTERS)
            val res = readMapLocked(KEY_RESTORED_CHAPTERS)
            val now = System.currentTimeMillis()
            var changed = false
            for (cid in chapterIds) {
                if (cid.isBlank()) continue
                val prev = maxOf(del.optLong(cid, 0L), res.optLong(cid, 0L))
                del.put(cid, maxOf(now, prev + 1L))
                changed = true
            }
            if (changed) {
                syncPrefs.edit().putString(KEY_DELETED_CHAPTERS, del.toString()).apply()
            }
        }
    }

    /** Batch O(N) chapter restoration recorder so restored/re-added chapters survive sync. */
    fun recordChaptersRestored(chapterIds: Collection<String>, onlyIfDeleted: Boolean = false) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val del = readMapLocked(KEY_DELETED_CHAPTERS)
            if (onlyIfDeleted && del.length() == 0) return
            val res = readMapLocked(KEY_RESTORED_CHAPTERS)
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
            if (changed) {
                syncPrefs.edit().putString(KEY_RESTORED_CHAPTERS, res.toString()).apply()
            }
        }
    }

    /** Records per-field edits (title, author, synopsis, coverUrl, category) independently. */
    fun recordBookFieldsUpdate(bookId: String, fields: Collection<String>) {
        if (bookId.isBlank() || fields.isEmpty()) return
        recordBooksFieldsUpdate(listOf(bookId), fields)
    }

    /** Batch O(N) per-field metadata edit recorder (e.g. moving many books to a shelf). */
    fun recordBooksFieldsUpdate(bookIds: Collection<String>, fields: Collection<String>) {
        if (bookIds.isEmpty() || fields.isEmpty()) return
        val validFields = fields.filter { it in BOOK_META_FIELDS }
        if (validFields.isEmpty()) return
        synchronized(prefsLock) {
            val fieldMap = readMapLocked(KEY_BOOK_FIELD_AT)
            val legacyMap = readMapLocked(KEY_BOOK_META_AT)
            val now = System.currentTimeMillis()
            var changed = false
            for (bid in bookIds) {
                if (bid.isBlank()) continue
                val legacyTs = legacyMap.optLong(bid, 0L)
                for (f in validFields) {
                    val fk = bookFieldKey(bid, f)
                    val prev = maxOf(fieldMap.optLong(fk, 0L), legacyTs)
                    fieldMap.put(fk, maxOf(now, prev + 1L))
                    changed = true
                }
            }
            if (changed) {
                syncPrefs.edit().putString(KEY_BOOK_FIELD_AT, fieldMap.toString()).apply()
            }
        }
    }

    /** Convenience method for legacy callers/tests updating all metadata fields of a book. */
    fun recordBookMetaUpdate(bookId: String) {
        recordBookFieldsUpdate(bookId, BOOK_META_FIELDS)
    }

    fun bookFieldAt(bookId: String, field: String): Long = synchronized(prefsLock) {
        val fTs = readMapLocked(KEY_BOOK_FIELD_AT).optLong(bookFieldKey(bookId, field), 0L)
        if (fTs > 0L) fTs else readMapLocked(KEY_BOOK_META_AT).optLong(bookId, 0L)
    }

    fun bookMetaAt(bookId: String): Long = synchronized(prefsLock) {
        val fieldMap = readMapLocked(KEY_BOOK_FIELD_AT)
        var max = readMapLocked(KEY_BOOK_META_AT).optLong(bookId, 0L)
        for (f in BOOK_META_FIELDS) {
            val ts = fieldMap.optLong(bookFieldKey(bookId, f), 0L)
            if (ts > max) max = ts
        }
        max
    }

    /** Automatic syncs (app opened/closed) respect [minGapMs]; "Sync now" always runs. */
    suspend fun syncIfDue(minGapMs: Long = 2 * 60 * 1000L) {
        if (!isEnabled) return
        if (System.currentTimeMillis() - lastSync() < minGapMs) return
        syncNow()
    }

    private fun removals(): JSONObject = readMap(KEY_REMOVED)
    private fun restores(): JSONObject = readMap(KEY_RESTORED)
    private fun deletedBookmarks(): JSONObject = readMap(KEY_DELETED_BOOKMARKS)
    private fun deletedTextRules(): JSONObject = readMap(KEY_DELETED_TEXT_RULES)
    private fun glossaryUpdated(): JSONObject = readMap(KEY_GLOSSARY_UPDATED)
    private fun deletedGlossary(): JSONObject = readMap(KEY_GLOSSARY_DELETED)
    private fun unreadMarks(): JSONObject = readMap(KEY_UNREAD_MARKS)
    private fun readMarks(): JSONObject = readMap(KEY_READ_MARKS)
    private fun archiveHiddenMarks(): JSONObject = readMap(KEY_ARCHIVE_HIDDEN_AT)
    private fun archiveVisibleMarks(): JSONObject = readMap(KEY_ARCHIVE_VISIBLE_AT)
    private fun deletedChapters(): JSONObject = readMap(KEY_DELETED_CHAPTERS)
    private fun restoredChapters(): JSONObject = readMap(KEY_RESTORED_CHAPTERS)

    /** Pull the other devices' changes, merge them in, then publish what changed here. */
    suspend fun syncNow(): Result<Summary> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val dir = openStore()
                val pulledKey = if (dir.id == "cloud") KEY_PULLED + "_cloud" else KEY_PULLED
                val localStampsKey = if (dir.id == "cloud") KEY_LOCAL_STAMPS + "_cloud" else KEY_LOCAL_STAMPS
                // One-time (text copy v2 / rules sync v1): re-read every novel file once so both
                // phones learn glossaries, pronunciation rules, and TTS presets.
                if (!syncPrefs.getBoolean(KEY_TEXT_V2, false) || !syncPrefs.getBoolean(KEY_RULES_V1, false)) {
                    syncPrefs.edit()
                        .remove(KEY_PULLED)
                        .remove(KEY_PULLED + "_cloud")
                        .putBoolean(KEY_TEXT_V2, true)
                        .putBoolean(KEY_RULES_V1, true)
                        .apply()
                }
                var total = Summary(0, 0, 0, 0)

                // One-time upgrade from the old single-file sync.
                if (dir.id == "folder" && !syncPrefs.getBoolean(KEY_LEGACY_DONE, false)) {
                    dir.legacy()?.let { total += merge(it) }
                    syncPrefs.edit().putBoolean(KEY_LEGACY_DONE, true).apply()
                }

                // Pull: only novels whose fingerprint differs from what was last seen here.
                val manifest = dir.read(MANIFEST) ?: JSONObject()
                val stampsAtStart = manifest.optJSONObject("books") ?: JSONObject()
                // What the store really holds: the manifest's stamps, corrected below where they are wrong.
                val remoteStamps = JSONObject(stampsAtStart.toString())
                val waits = stamps(KEY_BOOK_WAITS)
                val pulled = stamps(pulledKey)
                val lastLocalStamps = stamps(localStampsKey)
                val changed = JSONArray()
                val changedStamps = HashMap<String, String>()
                for (id in stampsAtStart.keys()) {
                    val stamp = stampsAtStart.getString(id)
                    if (pulled.optString(id) == stamp) {
                        waits.remove(id)
                        continue
                    }
                    val raw = dir.readRaw(bookFileName(id))
                    val actual = raw?.let { com.example.util.ContentHash.of(it) }.orEmpty()
                    if (actual != stamp) {
                        // Not there yet, or an older copy still being served (the cloud store and Drive can
                        // lag a little)? Leave it for the next sync. If it stays like this, two phones saved
                        // at the same moment and the manifest is wrong: go by the file itself.
                        if (!mismatchSettled(waits, id, "$stamp|$actual")) continue
                        if (raw == null) {
                            remoteStamps.remove(id)
                            continue
                        }
                        // Not forgotten yet: if this correction gets overwritten, the next sync repeats it at once.
                    } else {
                        waits.remove(id)
                    }
                    val book = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                    remoteStamps.put(id, actual)
                    changed.put(book)
                    changedStamps[id] = actual
                }
                val needsPush = HashSet<String>()
                total += merge(
                    JSONObject().put("books", changed)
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
                        .put("audioQueueDeleted", manifest.optJSONObject("audioQueueDeleted") ?: JSONObject()),
                    needsPush
                )
                for (i in 0 until changed.length()) {
                    val id = changed.getJSONObject(i).getString("id")
                    pulled.put(id, changedStamps.getValue(id))
                }

                // Push: write a novel ONLY if it is missing remotely, this device's own state changed
                // since the previous sync, OR merge() saw strictly newer local data than what is on
                // the server (heals concurrent-sync clobbers without ping-ponging legacy ties).
                val newStamps = JSONObject()
                val written = HashSet<String>()
                for (b in repository.getAllBooks()) {
                    val json = bookJson(b).toString()
                    val localStamp = com.example.util.ContentHash.of(json)
                    val remoteStamp = remoteStamps.optString(b.id)
                    val prevLocalStamp = lastLocalStamps.optString(b.id)
                    if (remoteStamp.isEmpty() || (localStamp != remoteStamp && (localStamp != prevLocalStamp || b.id in needsPush))) {
                        dir.write(bookFileName(b.id), json)
                        written += b.id
                        newStamps.put(b.id, localStamp)
                        pulled.put(b.id, localStamp)
                    } else {
                        newStamps.put(b.id, remoteStamp)
                    }
                    lastLocalStamps.put(b.id, localStamp)
                }
                // The manifest is only rewritten when something in it changed (keeps the cloud
                // service well inside its free daily writes).
                val newManifest = JSONObject().put("version", 2)
                    .put("books", newStamps)
                    .put("bookmarks", bookmarksJson())
                    .put("removed", removals())
                    .put("restored", restores())
                    .put("deletedBookmarks", deletedBookmarks())
                    .put("deletedTextRules", deletedTextRules())
                    .put("deletedGlossary", deletedGlossary())
                    .put("glossaryUpdated", glossaryUpdated())
                    .put("unreadMarks", unreadMarks())
                    .put("readMarks", readMarks())
                    .put("archiveHiddenAt", archiveHiddenMarks())
                    .put("archiveVisibleAt", archiveVisibleMarks())
                    .put("deletedChapters", deletedChapters())
                    .put("restoredChapters", restoredChapters())
                    .put("deletedPronunciation", com.example.util.PronunciationRules.deletedMap(context))
                    .put("globalPronunciation", pronunciationJson(null))
                    .put("textRules", textRulesJson())
                    .put("audioQueue", audioQueueJson())
                    .put("audioQueueAdded", com.example.util.AudioQueueManager.addedMap(context))
                    .put("audioQueueDeleted", com.example.util.AudioQueueManager.deletedMap(context))
                val oldComparable = JSONObject(manifest.toString()).apply { remove("savedAt") }.toString()
                if (newManifest.toString() != oldComparable) {
                    // Another phone may have saved novels since the manifest was read: keep its stamps.
                    dir.read(MANIFEST)?.optJSONObject("books")?.let { latest ->
                        for (id in latest.keys()) {
                            val st = latest.getString(id)
                            if (id !in written && st != stampsAtStart.optString(id)) newStamps.put(id, st)
                        }
                    }
                    dir.write(MANIFEST, JSONObject(newManifest.toString()).put("savedAt", System.currentTimeMillis()).toString())
                }
                syncPrefs.edit()
                    .putString(pulledKey, pulled.toString())
                    .putString(localStampsKey, lastLocalStamps.toString())
                    .putString(KEY_BOOK_WAITS, waits.toString())
                    .putLong(KEY_LAST, System.currentTimeMillis()).remove(KEY_ERROR).apply()
                runCatching { com.example.background.TextSyncWorker.runNow(context) }
                total
            }.onFailure { e ->
                syncPrefs.edit().putString(KEY_ERROR, e.message ?: e::class.simpleName).apply()
            }
        }
    }

    private operator fun Summary.plus(o: Summary) = Summary(
        booksAdded + o.booksAdded, positionsUpdated + o.positionsUpdated,
        chaptersMarkedRead + o.chaptersMarkedRead, removed + o.removed, chaptersFilled + o.chaptersFilled
    )

    /** True once the same mismatch ([signature]) of novel [id] has been seen for long enough to be real. */
    private fun mismatchSettled(waits: JSONObject, id: String, signature: String): Boolean {
        val t = textSyncClock()
        val seen = waits.optJSONObject(id)
        val since = seen?.optLong("t", t) ?: t
        if (seen?.optString("s") == signature && since <= t) return t - since >= ChapterTextSync.SETTLE_DELAY_MS
        waits.put(id, JSONObject().put("s", signature).put("t", t))
        return false
    }

    private fun stamps(key: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString(key, "{}")!!) }.getOrDefault(JSONObject())

    // ---------------- file access ----------------

    /** The "Inkvault-sync" subfolder; its listing is read once per sync. */
    private inner class SyncFolder(private val tree: Uri) {
        private val resolver = context.contentResolver
        private val rootId = DocumentsContract.getTreeDocumentId(tree)
        private val dirUri: Uri = childOf(rootId, SUBFOLDER)
            ?: DocumentsContract.createDocument(
                resolver, DocumentsContract.buildDocumentUriUsingTree(tree, rootId),
                DocumentsContract.Document.MIME_TYPE_DIR, SUBFOLDER
            ) ?: throw java.io.IOException("Could not create the $SUBFOLDER folder")
        private val files: MutableMap<String, Uri> = list(DocumentsContract.getDocumentId(dirUri))

        private fun list(parentId: String): MutableMap<String, Uri> {
            val out = HashMap<String, Uri>()
            resolver.query(
                DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) out[c.getString(1)] = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
            return out
        }

        private fun childOf(parentId: String, name: String): Uri? = list(parentId)[name]

        fun legacyFile(): Uri? = childOf(rootId, LEGACY_FILE_NAME)

        fun file(name: String): Uri? = files[name]

        fun write(name: String, text: String) {
            val doc = files[name] ?: DocumentsContract.createDocument(resolver, dirUri, "application/json", name)
                ?.also { files[name] = it }
                ?: throw java.io.IOException("Could not create $name")
            resolver.openOutputStream(doc, "wt")?.use { it.write(text.toByteArray()) }
                ?: throw java.io.IOException("Could not write $name")
        }
    }

    private fun readText(doc: Uri): String? = runCatching {
        context.contentResolver.openInputStream(doc)?.bufferedReader()?.use { it.readText() }
    }.getOrNull()

    private fun read(doc: Uri): JSONObject? =
        readText(doc)?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }

    // ---------------- snapshot ----------------

    private suspend fun bookJson(b: BookEntity): JSONObject {
        val rows = repository.getChapterSyncRows(b.id) // no text: fast even for big novels
        val localAutoArchived = localAutoArchivedSet()
        val titleAtMap = readMap(KEY_CHAPTER_TITLE_AT)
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
        val glossUpdated = glossaryUpdated()
        for (g in repository.getGlossary(b.id).sortedBy { it.originalText }) {
            val gAt = glossUpdated.optLong(glossaryKey(b.id, g.originalText), 0L)
            glossaryArr.put(JSONObject().put("o", g.originalText).put("r", g.replacementText).put("at", gAt))
        }
        val ttsObj = JSONObject().apply {
            val sp = progressPrefs.getFloat("tts_speed_${b.id}", -1f)
            val pi = progressPrefs.getFloat("tts_pitch_${b.id}", -1f)
            val vo = progressPrefs.getString("tts_voice_${b.id}", null)
            if (sp > 0f) put("speed", sp.toDouble())
            if (pi > 0f) put("pitch", pi.toDouble())
            if (!vo.isNullOrBlank()) put("voice", vo)
        }
        val chapterId = progressPrefs.getString("progress_chapter_${b.id}", null) ?: b.lastReadChapterId
        val fieldAtObj = JSONObject()
        var maxMetaAt = 0L
        synchronized(prefsLock) {
            val fieldMap = readMapLocked(KEY_BOOK_FIELD_AT)
            val legacyMetaAt = readMapLocked(KEY_BOOK_META_AT).optLong(b.id, 0L)
            maxMetaAt = legacyMetaAt
            for (f in BOOK_META_FIELDS) {
                val ts = fieldMap.optLong(bookFieldKey(b.id, f), 0L).takeIf { it > 0L } ?: legacyMetaAt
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
            .put("para", chapterId?.let { progressPrefs.getInt("progress_para_${b.id}_$it", 0) } ?: 0)
            .put("progressAt", progressAt(b.id))
            .put("chapters", chapters)
            .put("glossary", glossaryArr)
            .put("pronunciation", pronunciationJson(b.id))
            .put("tts", ttsObj)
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
        for (r in repository.getAllReplacementRules().sortedBy { textRuleKey(it.bookId, it.pattern, it.replacement, it.isRegex) }) {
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

    // ---------------- chapter text (delegated to ChapterTextSync) ----------------

    data class TextStatus(val running: Boolean, val message: String, val error: String?)

    fun textStatus() = TextStatus(
        syncPrefs.getBoolean(KEY_TEXT_RUNNING, false),
        syncPrefs.getString(KEY_TEXT_MSG, null).orEmpty(),
        syncPrefs.getString(KEY_TEXT_ERROR, null)
    )

    private fun setTextStatus(running: Boolean, message: String) =
        syncPrefs.edit().putBoolean(KEY_TEXT_RUNNING, running).putString(KEY_TEXT_MSG, message).apply()

    private val textMutex = Mutex()
    @Volatile private var cancelTextSync = false

    /** Replaced in tests so they don't have to wait out [ChapterTextSync.SETTLE_DELAY_MS]. */
    internal var textSyncClock: () -> Long = System::currentTimeMillis

    /**
     * Copies chapter text both ways via [ChapterTextSync], one bundle at a time.
     * Safe to stop at any point; the next run continues. Returns chapters filled in here.
     */
    suspend fun syncText(): Result<Int> = withContext(Dispatchers.IO) {
        if (!isEnabled || cancelTextSync) return@withContext Result.success(0)
        textMutex.withLock {
            if (!isEnabled || cancelTextSync) return@withLock Result.success(0)
            runCatching {
                val dir = openStore()
                val textStore = object : ChapterTextSync.TextStore {
                    override val id: String = dir.id
                    override fun read(name: String): JSONObject? = dir.read(name)
                    override fun write(name: String, text: String) = dir.write(name, text)
                    override fun deleteLegacyTextFiles(): Int = dir.deleteLegacyTextFiles()
                }
                val spaceSavedMap = readSpaceSavedMap()
                val editedMap = readEditedChaptersMap()
                val engine = ChapterTextSync(
                    repository = repository,
                    syncPrefs = syncPrefs,
                    spaceSavedTimestamp = { cid -> spaceSavedMap.optLong(cid, 0L) },
                    clearSpaceSaved = { ids -> clearLocalSpaceSaved(ids) },
                    editedTimestamp = { cid -> editedMap.optLong(cid, 0L) },
                    recordEdited = { cid, at ->
                        editedMap.put(cid, maxOf(editedMap.optLong(cid, 0L), at))
                        recordChapterContentEdited(cid, at)
                    },
                    setStatus = { running, msg -> setTextStatus(running, msg) },
                    isCancelled = { cancelTextSync || !isEnabled },
                    now = textSyncClock
                )
                val filled = engine.syncAll(textStore, repository.getAllBooks())
                if (engine.recheckNeeded) runCatching { com.example.background.TextSyncWorker.runAgainSoon(context) }
                setTextStatus(false, "All chapters copied" + if (filled > 0) " (received $filled)" else "")
                syncPrefs.edit().remove(KEY_TEXT_ERROR).putLong(KEY_TEXT_LAST, System.currentTimeMillis()).apply()
                filled
            }.onFailure { e ->
                if (e !is CloudStore.RateLimitException) {
                    setTextStatus(false, "Copying chapters paused")
                }
                syncPrefs.edit().putString(KEY_TEXT_ERROR, e.message ?: e::class.simpleName).apply()
            }
        }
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

    /** Everything in one object (the old single-file format; [merge] reads both). */
    internal suspend fun snapshot(): JSONObject {
        val books = JSONArray()
        for (b in repository.getAllBooks()) books.put(bookJson(b))
        return JSONObject()
            .put("version", 1)
            .put("savedAt", System.currentTimeMillis())
            .put("books", books)
            .put("bookmarks", bookmarksJson())
            .put("removed", removals())
            .put("restored", restores())
            .put("deletedBookmarks", deletedBookmarks())
            .put("deletedTextRules", deletedTextRules())
            .put("deletedGlossary", deletedGlossary())
            .put("glossaryUpdated", glossaryUpdated())
            .put("unreadMarks", unreadMarks())
            .put("readMarks", readMarks())
            .put("archiveHiddenAt", archiveHiddenMarks())
            .put("archiveVisibleAt", archiveVisibleMarks())
            .put("deletedChapters", deletedChapters())
            .put("restoredChapters", restoredChapters())
            .put("deletedPronunciation", com.example.util.PronunciationRules.deletedMap(context))
            .put("globalPronunciation", pronunciationJson(null))
            .put("textRules", textRulesJson())
            .put("audioQueue", audioQueueJson())
            .put("audioQueueAdded", com.example.util.AudioQueueManager.addedMap(context))
            .put("audioQueueDeleted", com.example.util.AudioQueueManager.deletedMap(context))
    }

    private fun progressAt(bookId: String) = progressPrefs.getLong("progress_at_$bookId", 0L)

    // ---------------- merge (delegated to modular CloudSyncMerger) ----------------

    private val merger by lazy {
        CloudSyncMerger(
            context = context,
            repository = repository,
            progressPrefs = progressPrefs,
            syncPrefs = syncPrefs,
            prefsLock = prefsLock,
            readMap = ::readMap,
            mergeMapAtomic = ::mergeMapAtomic,
            bookFieldAt = ::bookFieldAt,
            glossaryDeletedAt = ::glossaryDeletedAt,
            glossaryUpdatedAt = ::glossaryUpdatedAt,
            textRuleDeletedAt = ::textRuleDeletedAt,
            bookmarkDeletedAt = ::bookmarkDeletedAt,
            readLocalAutoArchivedLocked = ::readLocalAutoArchivedLocked,
            currentHandoff = { _handoffOffer.value },
            saveHandoff = ::saveHandoff
        )
    }

    internal suspend fun merge(
        remote: JSONObject,
        needsPush: MutableSet<String> = mutableSetOf()
    ): Summary = merger.merge(remote, needsPush)

    companion object {
        const val LEGACY_FILE_NAME = "NovelHoarder-sync.json"
        const val SUBFOLDER = "Inkvault-sync"
        private const val KEY_TEXT_RUNNING = "text_running"
        private const val KEY_TEXT_MSG = "text_message"
        private const val KEY_TEXT_ERROR = "text_error"
        private const val KEY_TEXT_LAST = "text_last"
        private const val KEY_TEXT_V2 = "text_v2_reset"
        private const val KEY_RULES_V1 = "rules_sync_v1_reset"
        private const val KEY_CTEXT_CLEANUP_V1 = "ctext_cleanup_v1"
        private const val MANIFEST = "manifest.json"
        private const val KEY_PULLED = "pulled_stamps"
        private const val KEY_BOOK_WAITS = "book_stamp_waits"
        private const val KEY_LOCAL_STAMPS = "local_book_stamps"
        private const val KEY_LEGACY_DONE = "legacy_imported"
        private const val KEY_CLOUD = "cloud_crypto"
        private const val KEY_SERVICE_URL = "service_url"
        private const val KEY_HANDOFF = "handoff_offer"
        /** The Inkvault sync service (sync-server/ in the repo), on the owner's Cloudflare account. */
        const val DEFAULT_SERVICE_URL = "https://inkvault-sync.ahmeddahirgutale.workers.dev"

        val BOOK_META_FIELDS = listOf("title", "author", "synopsis", "coverUrl", "category", "chapterOrder")

        /** Book ids can hold any character, so files are named by a fingerprint of the id. */
        fun bookFileName(id: String) = "book_" + com.example.util.ContentHash.of(id) + ".json"
        fun textRuleKey(bookId: String?, pattern: String, replacement: String, isRegex: Boolean): String =
            "${bookId.orEmpty()}|$pattern|$replacement|$isRegex"
        fun glossaryKey(bookId: String, originalText: String): String =
            "$bookId|${originalText.trim().lowercase()}"
        fun bookFieldKey(bookId: String, field: String): String = "$bookId|$field"

        private const val KEY_ENABLED = "enabled"
        private const val KEY_LAST = "last_sync"
        private const val KEY_ERROR = "last_error"
        internal const val KEY_REMOVED = "removed"
        internal const val KEY_RESTORED = "restored"
        internal const val KEY_DELETED_BOOKMARKS = "deleted_bookmarks"
        internal const val KEY_DELETED_TEXT_RULES = "deleted_text_rules"
        internal const val KEY_GLOSSARY_UPDATED = "glossary_updated"
        internal const val KEY_GLOSSARY_DELETED = "glossary_deleted"
        internal const val KEY_UNREAD_MARKS = "chapter_unread_at"
        internal const val KEY_READ_MARKS = "chapter_read_at"
        internal const val KEY_ARCHIVE_HIDDEN_AT = "chapter_archive_hidden_at"
        internal const val KEY_ARCHIVE_VISIBLE_AT = "chapter_archive_visible_at"
        internal const val KEY_LOCAL_AUTO_ARCHIVED = "local_auto_archived_ids"
        internal const val KEY_DELETED_CHAPTERS = "deleted_chapters"
        internal const val KEY_RESTORED_CHAPTERS = "restored_chapters"
        internal const val KEY_CHAPTER_TITLE_AT = "chapter_title_at"
        private const val KEY_LOCAL_SPACE_SAVED = "local_space_saved_at"
        private const val KEY_CHAPTER_EDITED_AT = "chapter_content_edited_at"
        private const val KEY_CLOUD_TEXT_PREFIX = "ctext_"
        private const val KEY_BOOK_META_AT = "book_meta_at"
        internal const val KEY_BOOK_FIELD_AT = "book_field_at"
    }
}
