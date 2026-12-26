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

    init {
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

            override fun onChaptersSpaceSaved(bookId: String, chapters: Collection<ChapterEntity>) {
                recordLocalSpaceSaved(bookId, chapters)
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
            .remove(KEY_TEXT_RUNNING)
            .remove(KEY_TEXT_MSG)
            .remove(KEY_TEXT_ERROR)
            .remove(KEY_TEXT_LAST)
        for (key in syncPrefs.all.keys) {
            if (key.startsWith("tpush_cloud_") ||
                key.startsWith("tpull_cloud_") ||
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

    fun chapterArchiveVisibleAt(chapterId: String): Long =
        readMap(KEY_ARCHIVE_VISIBLE_AT).optLong(chapterId, 0L)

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

    /**
     * Records chapters whose text was cleared locally by Space Saver:
     * - Marked in [KEY_LOCAL_SPACE_SAVED] so syncText() does not re-download them on this phone
     *   unless the chapter text is later edited more recently on another device.
     * - If this book was already synced with a store, preserves their pre-clear (hash/len, downloadedAt)
     *   signatures in `ctext_<bookId>` so bookJson() stays identical to other phones (0 ping-pong!).
     */
    fun recordLocalSpaceSaved(bookId: String, clearedRows: Collection<ChapterEntity>) {
        if (clearedRows.isEmpty()) return
        synchronized(prefsLock) {
            val saved = readMapLocked(KEY_LOCAL_SPACE_SAVED)
            val now = System.currentTimeMillis()
            val bookWasSynced = syncPrefs.contains("tpush_cloud_$bookId") ||
                syncPrefs.contains("rtext_cloud_$bookId") ||
                syncPrefs.contains("tpush_folder_$bookId") ||
                syncPrefs.contains("rtext_folder_$bookId") ||
                syncPrefs.contains("${KEY_CLOUD_TEXT_PREFIX}$bookId")
            val ctextKey = "${KEY_CLOUD_TEXT_PREFIX}$bookId"
            val ctext = if (bookWasSynced) readMapLocked(ctextKey) else null
            var savedChanged = false
            var ctextChanged = false
            for (r in clearedRows) {
                if (r.id.isBlank()) continue
                val prev = saved.optLong(r.id, 0L)
                saved.put(r.id, maxOf(now, prev + 1L))
                savedChanged = true
                if (ctext != null && r.contentLength > 0) {
                    val sig = if (r.hash.contains('/')) r.hash else "${r.hash}/${r.contentLength}"
                    if (!sig.endsWith("/0") && putBetterCloudText(ctext, r.id, sig, r.downloadedAt)) {
                        ctextChanged = true
                    }
                }
            }
            if (savedChanged || ctextChanged) {
                syncPrefs.edit().apply {
                    if (savedChanged) putString(KEY_LOCAL_SPACE_SAVED, saved.toString())
                    if (ctextChanged && ctext != null) putString(ctextKey, ctext.toString())
                }.apply()
            }
        }
    }

    /** Clears local Space Saver marks when a chapter's text is downloaded, edited, or restored from backup. */
    fun clearLocalSpaceSaved(chapterIds: Collection<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(prefsLock) {
            val saved = readMapLocked(KEY_LOCAL_SPACE_SAVED)
            if (saved.length() == 0) return
            var changed = false
            for (cid in chapterIds) {
                if (saved.has(cid)) {
                    saved.remove(cid)
                    changed = true
                }
            }
            if (changed) {
                syncPrefs.edit().putString(KEY_LOCAL_SPACE_SAVED, saved.toString()).apply()
            }
        }
    }

    private fun putBetterCloudText(target: JSONObject, cid: String, sig: String, at: Long): Boolean {
        if (sig.isEmpty() || sig.endsWith("/0")) return false
        val existing = target.optJSONObject(cid)
        val curSig = existing?.optString("s").orEmpty()
        val curAt = existing?.optLong("a", 0L) ?: 0L
        if (curSig.isEmpty() || at > curAt || (at == curAt && sig > curSig)) {
            target.put(cid, JSONObject().put("s", sig).put("a", at))
            return true
        }
        return false
    }

    private fun mergeCloudText(bookId: String, incoming: Map<String, Pair<String, Long>>) {
        if (incoming.isEmpty()) return
        synchronized(prefsLock) {
            val key = "${KEY_CLOUD_TEXT_PREFIX}$bookId"
            val map = readMapLocked(key)
            var changed = false
            for ((cid, pair) in incoming) {
                if (putBetterCloudText(map, cid, pair.first, pair.second)) changed = true
            }
            if (changed) {
                syncPrefs.edit().putString(key, map.toString()).apply()
            }
        }
    }

    private fun readCloudTextMap(bookId: String): Map<String, Pair<String, Long>> {
        val raw = readMap("${KEY_CLOUD_TEXT_PREFIX}$bookId")
        if (raw.length() == 0) return emptyMap()
        val out = HashMap<String, Pair<String, Long>>(raw.length())
        for (cid in raw.keys()) {
            val obj = raw.optJSONObject(cid) ?: continue
            val sig = obj.optString("s")
            if (sig.isNotEmpty() && !sig.endsWith("/0")) {
                out[cid] = sig to obj.optLong("a", 0L)
            }
        }
        return out
    }

    /**
     * Deterministic CRDT join of local downloaded chapter text signatures and cloud-known chapter
     * text signatures so two devices (e.g. one running Space Saver, or one still downloading text)
     * converge to the exact same bookJson and bundle stamps with zero upload oscillation.
     */
    private fun resolvedTextEntries(bookId: String, rows: List<ChapterEntity>): Map<String, Pair<String, Long>> {
        val cloud = readCloudTextMap(bookId)
        val out = LinkedHashMap<String, Pair<String, Long>>(rows.size)
        for (c in rows) {
            val hasLocal = !c.hash.endsWith("/0")
            val cPair = cloud[c.id]
            val winner: Pair<String, Long>? = when {
                hasLocal && cPair != null -> {
                    val lSig = c.hash
                    val lAt = c.downloadedAt
                    val (rSig, rAt) = cPair
                    when {
                        lAt > rAt -> lSig to lAt
                        rAt > lAt -> rSig to rAt
                        lSig >= rSig -> lSig to lAt
                        else -> rSig to rAt
                    }
                }
                hasLocal -> c.hash to c.downloadedAt
                cPair != null -> cPair
                else -> null
            }
            if (winner != null) out[c.id] = winner
        }
        return out
    }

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
                // One-time (text copy v2 / rules sync v1): re-read every novel file once so both
                // phones learn text bundles, glossaries, pronunciation rules, and TTS presets.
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
                val remoteStamps = manifest.optJSONObject("books") ?: JSONObject()
                val pulled = stamps(pulledKey)
                val changed = JSONArray()
                val changedStamps = HashMap<String, String>()
                for (id in remoteStamps.keys()) {
                    val stamp = remoteStamps.getString(id)
                    if (pulled.optString(id) == stamp) continue
                    // Not there yet, or an older copy still being served (the cloud store and
                    // Drive can lag a little)? Leave it for the next sync.
                    val raw = dir.readRaw(bookFileName(id)) ?: continue
                    if (com.example.util.ContentHash.of(raw) != stamp) continue
                    val book = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    changed.put(book)
                    changedStamps[id] = stamp
                }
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
                        .put("audioQueueDeleted", manifest.optJSONObject("audioQueueDeleted") ?: JSONObject())
                )
                // Chapter text is copied afterwards by [syncText] (in the background, resumable);
                // here we only note which bundles the other device has.
                for (i in 0 until changed.length()) {
                    val rb = changed.getJSONObject(i)
                    val id = rb.getString("id")
                    rb.optJSONObject("text")?.let { saveTextRecord("rtext", dir.id, id, it) }
                    pulled.put(id, changedStamps.getValue(id))
                }

                // Push: rewrite only the novels that differ from the folder's copy.
                val newStamps = JSONObject()
                for (b in repository.getAllBooks()) {
                    val json = bookJson(b).toString()
                    val stamp = com.example.util.ContentHash.of(json)
                    newStamps.put(b.id, stamp)
                    if (remoteStamps.optString(b.id) != stamp) dir.write(bookFileName(b.id), json)
                    pulled.put(b.id, stamp)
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
                    dir.write(MANIFEST, JSONObject(newManifest.toString()).put("savedAt", System.currentTimeMillis()).toString())
                }
                syncPrefs.edit()
                    .putString(pulledKey, pulled.toString())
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
        val resolvedText = resolvedTextEntries(b.id, rows)
        val chapters = JSONArray()
        for (c in rows) {
            val chObj = JSONObject()
                .put("id", c.id).put("chapterId", c.chapterId).put("n", c.chapterNumber)
                .put("title", c.title).put("titleAt", titleAtMap.optLong(c.id, 0L))
                .put("url", c.url)
                .put("read", c.isRead).put("readAt", c.readAt ?: 0L)
                .put("hidden", c.isArchived && c.id !in localAutoArchived)
            resolvedText[c.id]?.let { (sig, at) ->
                chObj.put("textSig", sig).put("textAt", at)
            }
            chapters.put(chObj)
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
        val textSummary = textInfoPairs(resolvedText.entries.map { it.key to it.value.first })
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
            .put("text", textSummary)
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

    // ---------------- chapter text ----------------
    // A novel's downloaded chapters are spread over a few bundles (about 50 chapters each, by
    // chapter id), each with a fingerprint; only bundles whose fingerprint changed are sent.

    private fun bucketCount(chapters: Int): Int {
        var n = 1
        while (n * TEXT_PER_BUCKET < chapters && n < 64) n *= 2
        return n
    }

    private fun bucketOf(id: String, n: Int) = (id.hashCode() and 0x7fffffff) % n

    private fun bucketStamp(rows: List<Pair<String, String>>): String =
        if (rows.isEmpty()) "" else com.example.util.ContentHash.of(rows.sortedBy { it.first }.joinToString("\n") { "${it.first}:${it.second}" })

    /** {"n": bundles, "s": [fingerprint per bundle]} from chapter (id -> "hash/length") pairs. */
    private fun textInfoPairs(entries: List<Pair<String, String>>): JSONObject {
        val withText = entries.filter { it.second.isNotEmpty() && !it.second.endsWith("/0") }
        val n = bucketCount(withText.size)
        val groups = withText.groupBy { bucketOf(it.first, n) }
        val s = JSONArray()
        for (i in 0 until n) s.put(bucketStamp(groups[i].orEmpty()))
        return JSONObject().put("n", n).put("s", s)
    }

    private fun textFileName(bookId: String, n: Int, i: Int) =
        "text_" + com.example.util.ContentHash.of(bookId).take(16) + "_${n}_$i.json"

    // Per novel and store: "rtext" = bundles the other device announced, "tpull" = bundles
    // copied in from it, "tpush" = bundles this device uploaded. Each is {"n": .., "s": [..]}
    // and is saved after every single bundle, so an interrupted copy picks up where it stopped.
    private fun textRecord(kind: String, storeId: String, bookId: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString("${kind}_${storeId}_$bookId", "{}")!!) }.getOrDefault(JSONObject())

    private fun saveTextRecord(kind: String, storeId: String, bookId: String, rec: JSONObject) =
        syncPrefs.edit().putString("${kind}_${storeId}_$bookId", rec.toString()).apply()

    /** [rec] with bundle [i] set to [stamp], starting a fresh record when the layout ([n]) differs. */
    private fun withBundle(rec: JSONObject, n: Int, i: Int, stamp: String): JSONObject {
        val out = if (rec.optInt("n") == n) JSONObject(rec.toString())
        else JSONObject().put("n", n).put("s", JSONArray().apply { repeat(n) { put("") } })
        out.getJSONArray("s").put(i, stamp)
        return out
    }

    private fun stampAt(rec: JSONObject, n: Int, i: Int): String =
        if (rec.optInt("n") == n) rec.optJSONArray("s")?.optString(i).orEmpty() else ""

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

    /**
     * Copies chapter text both ways, one bundle at a time: downloads the other device's bundles
     * this device hasn't applied, then uploads this device's bundles the other hasn't got.
     * Safe to stop at any point; the next run continues. Returns chapters filled in here.
     */
    suspend fun syncText(): Result<Int> = withContext(Dispatchers.IO) {
        if (!isEnabled || cancelTextSync) return@withContext Result.success(0)
        textMutex.withLock {
            if (!isEnabled || cancelTextSync) return@withLock Result.success(0)
            runCatching {
                val dir = openStore()
                val books = repository.getAllBooks()
                var filled = 0
                var uploaded = 0
                val spaceSavedMap = readMap(KEY_LOCAL_SPACE_SAVED)
                books.forEachIndexed { bi, b ->
                    if (cancelTextSync || !isEnabled) return@runCatching filled
                    setTextStatus(true, "Copying chapters: novel ${bi + 1} of ${books.size} (${b.title.take(40)})")

                    // Download what the other device has.
                    val remote = textRecord("rtext", dir.id, b.id)
                    val rn = remote.optInt("n")
                    val rs = remote.optJSONArray("s")
                    var pulledRec = textRecord("tpull", dir.id, b.id)
                    if (rn > 0 && rs != null) for (i in 0 until rn) {
                        if (cancelTextSync || !isEnabled) return@runCatching filled
                        val want = rs.optString(i)
                        if (want.isEmpty() || stampAt(pulledRec, rn, i) == want) continue
                        val bundle = dir.read(textFileName(b.id, rn, i)) ?: continue // not uploaded yet
                        val items = bundle.optJSONArray("chapters") ?: continue
                        val list = (0 until items.length()).map { items.getJSONObject(it) }
                        val bundleActualStamp = bucketStamp(list.map { it.getString("id") to it.getString("h") })
                        val exactMatch = bundleActualStamp == want
                        val seenCloudText = HashMap<String, Pair<String, Long>>()
                        for (o in list) {
                            val cid = o.getString("id")
                            val hSig = o.optString("h")
                            val at = o.optLong("at")
                            if (hSig.isNotEmpty() && !hSig.endsWith("/0")) {
                                seenCloudText[cid] = hSig to at
                            }
                            val local = repository.getChapter(cid) ?: continue
                            if (local.isDeleted) continue
                            val content = o.getString("c")
                            val remoteHash = o.optString("hash")
                            val exactLen = content.codePointCount(0, content.length)
                            val savedAt = spaceSavedMap.optLong(local.id, 0L)
                            // Respect local Space Saver unless the chapter was edited more recently (at > savedAt).
                            if (local.content.isBlank() && savedAt > 0L && at <= savedAt) continue
                            if ((exactMatch && local.content.isBlank()) || (at > local.downloadedAt && local.content != content)) {
                                withContext(NovelRepository.SuppressSyncTracking) {
                                    repository.setChapterText(local.id, content, remoteHash, at)
                                }
                                if (savedAt > 0L) clearLocalSpaceSaved(listOf(local.id))
                                filled++
                            } else if (exactMatch && local.content == content && (local.contentLength != exactLen || (remoteHash.isNotEmpty() && local.hash != remoteHash))) {
                                withContext(NovelRepository.SuppressSyncTracking) {
                                    repository.setChapterText(local.id, content, remoteHash.ifEmpty { local.hash }, maxOf(local.downloadedAt, at))
                                }
                            }
                        }
                        if (seenCloudText.isNotEmpty()) mergeCloudText(b.id, seenCloudText)
                        if (exactMatch) {
                            pulledRec = withBundle(pulledRec, rn, i, want)
                            saveTextRecord("tpull", dir.id, b.id, pulledRec)
                        }
                    }

                    // Upload what the other device hasn't got (merging with existing cloud bundle if Space Saver cleared some chapters locally).
                    val allRows = repository.getChapterSyncRows(b.id)
                    val localById = allRows.associateBy { it.id }
                    val resolved = resolvedTextEntries(b.id, allRows)
                    val resolvedPairs = resolved.entries.map { it.key to it.value.first }
                    val targetInfo = textInfoPairs(resolvedPairs)
                    val n = targetInfo.getInt("n")
                    val ls = targetInfo.getJSONArray("s")
                    var pushedRec = textRecord("tpush", dir.id, b.id)
                    val groups = resolvedPairs.groupBy { bucketOf(it.first, n) }
                    for (i in 0 until n) {
                        if (cancelTextSync || !isEnabled) return@runCatching filled
                        val have = ls.getString(i)
                        if (have.isEmpty() || stampAt(pushedRec, n, i) == have) continue
                        // We already verified and pulled this exact bundle from the cloud: no need to re-upload it.
                        if (stampAt(pulledRec, n, i) == have) {
                            pushedRec = withBundle(pushedRec, n, i, have); saveTextRecord("tpush", dir.id, b.id, pushedRec); continue
                        }
                        val bucketEntries = groups[i].orEmpty()
                        var hasLocalWinning = false
                        var needsExistingRemote = false
                        for ((cid, winSig) in bucketEntries) {
                            val lr = localById[cid]
                            if (lr != null && !lr.hash.endsWith("/0") && lr.hash == winSig) {
                                hasLocalWinning = true
                            } else {
                                needsExistingRemote = true
                            }
                        }
                        if (!hasLocalWinning) continue

                        // Check existing remote bundle when merging Space-Saver-cleared chapters or simultaneous bucket edits.
                        val existingRemoteItems = HashMap<String, JSONObject>()
                        var existingRemoteStamp = ""
                        if (needsExistingRemote || stampAt(remote, n, i) == have) {
                            dir.read(textFileName(b.id, n, i))?.optJSONArray("chapters")?.let { arr ->
                                val remPairs = ArrayList<Pair<String, String>>(arr.length())
                                for (k in 0 until arr.length()) {
                                    val obj = arr.getJSONObject(k)
                                    existingRemoteItems[obj.getString("id")] = obj
                                    remPairs += obj.getString("id") to obj.optString("h")
                                }
                                existingRemoteStamp = bucketStamp(remPairs)
                            }
                        }
                        if (existingRemoteStamp == have) {
                            pushedRec = withBundle(pushedRec, n, i, have); saveTextRecord("tpush", dir.id, b.id, pushedRec); continue
                        }

                        val out = JSONArray()
                        val builtPairs = ArrayList<Pair<String, String>>(bucketEntries.size)
                        for ((cid, winSig) in bucketEntries) {
                            val lr = localById[cid]
                            val remObj = existingRemoteItems[cid]
                            if (lr != null && !lr.hash.endsWith("/0") && lr.hash == winSig) {
                                val full = repository.getChapter(cid) ?: continue
                                out.put(JSONObject().put("id", full.id).put("c", full.content).put("hash", full.hash).put("h", lr.hash).put("at", full.downloadedAt))
                                builtPairs += cid to lr.hash
                            } else if (remObj != null) {
                                out.put(remObj)
                                builtPairs += cid to remObj.optString("h")
                            } else if (lr != null && !lr.hash.endsWith("/0")) {
                                val full = repository.getChapter(cid) ?: continue
                                out.put(JSONObject().put("id", full.id).put("c", full.content).put("hash", full.hash).put("h", lr.hash).put("at", full.downloadedAt))
                                builtPairs += cid to lr.hash
                            }
                        }
                        val actualStamp = bucketStamp(builtPairs)
                        if (actualStamp.isEmpty() || actualStamp == existingRemoteStamp || stampAt(pushedRec, n, i) == actualStamp) {
                            continue
                        }
                        if (cancelTextSync || !isEnabled) return@runCatching filled
                        dir.write(textFileName(b.id, n, i), JSONObject().put("chapters", out).toString())
                        uploaded++
                        pushedRec = withBundle(pushedRec, n, i, actualStamp)
                        saveTextRecord("tpush", dir.id, b.id, pushedRec)
                    }
                }
                setTextStatus(false, "All chapters copied" + if (filled > 0) " (received $filled)" else "")
                syncPrefs.edit().remove(KEY_TEXT_ERROR).putLong(KEY_TEXT_LAST, System.currentTimeMillis()).apply()
                filled
            }.onFailure { e ->
                setTextStatus(false, "Copying chapters paused")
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

    // ---------------- merge ----------------

    internal suspend fun merge(remote: JSONObject): Summary = withContext(NovelRepository.SuppressSyncTracking) {
        var added = 0
        var positions = 0
        var marked = 0
        var removed = 0

        // 1. Atomically merge all remote CRDT timestamp maps into LIVE local maps first.
        //    NEVER overwrite syncPrefs with pre-loop snapshots at the end of merge(), so any user
        //    deletions, edits, unread marks, or shelf moves made on other threads during sync survive!
        com.example.util.PronunciationRules.mergeDeletedMap(context, remote.optJSONObject("deletedPronunciation"))
        mergeMapAtomic(KEY_GLOSSARY_DELETED, remote.optJSONObject("deletedGlossary"))
        mergeMapAtomic(KEY_UNREAD_MARKS, remote.optJSONObject("unreadMarks"))
        mergeMapAtomic(KEY_READ_MARKS, remote.optJSONObject("readMarks"))
        mergeMapAtomic(KEY_ARCHIVE_HIDDEN_AT, remote.optJSONObject("archiveHiddenAt"))
        mergeMapAtomic(KEY_ARCHIVE_VISIBLE_AT, remote.optJSONObject("archiveVisibleAt"))
        mergeMapAtomic(KEY_DELETED_CHAPTERS, remote.optJSONObject("deletedChapters"))
        mergeMapAtomic(KEY_RESTORED_CHAPTERS, remote.optJSONObject("restoredChapters"))
        val mergedRemovals = mergeMapAtomic(KEY_REMOVED, remote.optJSONObject("removed"))
        val mergedRestores = mergeMapAtomic(KEY_RESTORED, remote.optJSONObject("restored"))

        // 2. Reconcile book Trash vs Restore by latest timestamp.
        val allBookLifecycleIds = HashSet<String>().apply {
            for (k in mergedRemovals.keys()) add(k)
            for (k in mergedRestores.keys()) add(k)
        }
        for (id in allBookLifecycleIds) {
            val remAt = readMap(KEY_REMOVED).optLong(id, 0L)
            val resAt = readMap(KEY_RESTORED).optLong(id, 0L)
            val book = repository.getBook(id)
            if (resAt > remAt) {
                if (book != null && book.isDeleted) {
                    repository.restoreBook(id)
                }
            } else if (remAt > resAt) {
                if (book != null && !book.isDeleted && remAt > progressAt(id)) {
                    repository.softDeleteBook(id) // to the Trash, so a mistake can still be undone
                    removed++
                }
            }
        }

        val books = remote.optJSONArray("books") ?: JSONArray()
        for (i in 0 until books.length()) {
            val rb = books.getJSONObject(i)
            val id = rb.getString("id")
            val remAt = readMap(KEY_REMOVED).optLong(id, 0L)
            val resAt = readMap(KEY_RESTORED).optLong(id, 0L)
            val remoteProgressAt = rb.optLong("progressAt", 0L)
            if (remAt > 0L && remAt >= maxOf(remoteProgressAt, resAt)) continue

            var local = repository.getBook(id)
            val remoteChapters = rb.optJSONArray("chapters") ?: JSONArray()
            val remoteFieldAtObj = rb.optJSONObject("fieldAt")
            val remoteLegacyMetaAt = rb.optLong("metaAt", 0L)
            fun remoteTsFor(field: String): Long =
                if (remoteFieldAtObj != null) remoteFieldAtObj.optLong(field, 0L) else remoteLegacyMetaAt

            if (local == null) {
                local = BookEntity(
                    id = id, url = rb.getString("url"), title = rb.optString("title"),
                    author = rb.optString("author"), synopsis = rb.optString("synopsis"),
                    coverUrl = rb.optString("coverUrl").ifBlank { null }, coverLocalPath = null,
                    lastReadChapterId = null, totalChapters = remoteChapters.length(),
                    category = rb.optString("category", "Reading")
                )
                repository.insertBook(local)
                val incomingFields = JSONObject()
                for (f in BOOK_META_FIELDS) {
                    val ts = remoteTsFor(f)
                    if (ts > 0L) incomingFields.put(bookFieldKey(id, f), ts)
                }
                if (incomingFields.length() > 0) mergeMapAtomic(KEY_BOOK_FIELD_AT, incomingFields)
                added++
            } else {
                if (local.isDeleted && maxOf(remoteProgressAt, resAt) > remAt) {
                    repository.restoreBook(id)
                    local = local.copy(isDeleted = false)
                }
                // Sync title, author, synopsis, coverUrl, and category (shelf) INDEPENDENTLY by
                // per-field timestamp so renaming on one phone and moving shelf on another both survive!
                val winningFields = JSONObject()
                var newTitle = local.title
                var newAuthor = local.author
                var newSynopsis = local.synopsis
                var newCoverUrl = local.coverUrl
                var newCategory = local.category

                val rTitleAt = remoteTsFor("title")
                if (rTitleAt > bookFieldAt(id, "title")) {
                    newTitle = rb.optString("title").ifBlank { local.title }
                    winningFields.put(bookFieldKey(id, "title"), rTitleAt)
                }
                val rAuthorAt = remoteTsFor("author")
                if (rAuthorAt > bookFieldAt(id, "author")) {
                    newAuthor = rb.optString("author").ifBlank { local.author }
                    winningFields.put(bookFieldKey(id, "author"), rAuthorAt)
                }
                val rSynopsisAt = remoteTsFor("synopsis")
                if (rSynopsisAt > bookFieldAt(id, "synopsis")) {
                    newSynopsis = rb.optString("synopsis").ifBlank { local.synopsis }
                    winningFields.put(bookFieldKey(id, "synopsis"), rSynopsisAt)
                }
                val rCoverAt = remoteTsFor("coverUrl")
                if (rCoverAt > bookFieldAt(id, "coverUrl")) {
                    newCoverUrl = rb.optString("coverUrl").ifBlank { null } ?: local.coverUrl
                    winningFields.put(bookFieldKey(id, "coverUrl"), rCoverAt)
                }
                val rCategoryAt = remoteTsFor("category")
                if (rCategoryAt > bookFieldAt(id, "category")) {
                    newCategory = rb.optString("category").ifBlank { local.category }
                    winningFields.put(bookFieldKey(id, "category"), rCategoryAt)
                }

                if (newTitle != local.title || newAuthor != local.author ||
                    newSynopsis != local.synopsis || newCoverUrl != local.coverUrl ||
                    newCategory != local.category
                ) {
                    local = local.copy(
                        title = newTitle,
                        author = newAuthor,
                        synopsis = newSynopsis,
                        coverUrl = newCoverUrl,
                        category = newCategory
                    )
                    repository.updateBook(local)
                }
                if (winningFields.length() > 0) mergeMapAtomic(KEY_BOOK_FIELD_AT, winningFields)
            }

            // Chapters: add missing (non-deleted) chapters, reconcile read/unread, manual hide/unhide, titles, text metadata, and deletions.
            val localChapters = repository.getAllChaptersIncludingHidden(id).associateBy { it.id }
            val liveUnread = readMap(KEY_UNREAD_MARKS)
            val liveReadMarks = readMap(KEY_READ_MARKS)
            val liveArchHidden = readMap(KEY_ARCHIVE_HIDDEN_AT)
            val liveArchVisible = readMap(KEY_ARCHIVE_VISIBLE_AT)
            val liveDelCh = readMap(KEY_DELETED_CHAPTERS)
            val liveResCh = readMap(KEY_RESTORED_CHAPTERS)
            val liveTitleAt = readMap(KEY_CHAPTER_TITLE_AT)
            val newOnes = ArrayList<ChapterEntity>()
            val toMarkUnread = ArrayList<String>()
            val toHide = ArrayList<String>()
            val toUnhide = ArrayList<String>()
            val toSoftDelete = ArrayList<String>()
            val toRestoreCh = ArrayList<String>()
            val toRename = ArrayList<Pair<String, String>>()
            val winningTitleAt = JSONObject()
            val incomingCloudText = HashMap<String, Pair<String, Long>>()

            for (j in 0 until remoteChapters.length()) {
                val rc = remoteChapters.getJSONObject(j)
                val cid = rc.getString("id")
                val chDelAt = liveDelCh.optLong(cid, 0L)
                val chResAt = liveResCh.optLong(cid, 0L)
                val isTombstoned = chDelAt > 0L && chDelAt >= chResAt
                val lc = localChapters[cid]
                if (isTombstoned) {
                    if (lc != null && !lc.isDeleted) toSoftDelete += cid
                    continue
                }
                if (lc != null && lc.isDeleted && chResAt > chDelAt) {
                    toRestoreCh += cid
                }
                val rTextSig = rc.optString("textSig")
                if (rTextSig.isNotEmpty() && !rTextSig.endsWith("/0")) {
                    incomingCloudText[cid] = rTextSig to rc.optLong("textAt", 0L)
                }
                val remoteTitle = rc.optString("title")
                val remoteTitleAt = rc.optLong("titleAt", 0L)
                val remoteRead = rc.optBoolean("read")
                val remoteReadAt = rc.optLong("readAt", 0L)
                val unreadAt = liveUnread.optLong(cid, 0L)
                val readMarkAt = liveReadMarks.optLong(cid, 0L)
                val hiddenAt = liveArchHidden.optLong(cid, 0L)
                val visibleAt = liveArchVisible.optLong(cid, 0L)
                val remoteHidden = rc.optBoolean("hidden")

                if (lc == null) {
                    val effectiveReadAt = maxOf(if (remoteRead) remoteReadAt else 0L, readMarkAt)
                    val finalRead = (remoteRead || readMarkAt > 0L) && !(unreadAt > 0L && unreadAt >= effectiveReadAt)
                    val finalArchived = when {
                        hiddenAt > visibleAt -> true
                        visibleAt > hiddenAt -> false
                        else -> remoteHidden
                    }
                    newOnes += ChapterEntity(
                        id = cid, bookId = id, chapterId = rc.optString("chapterId"),
                        chapterNumber = rc.optInt("n"), title = remoteTitle, url = rc.optString("url"),
                        content = "", hash = "", isRead = finalRead,
                        readAt = if (finalRead) effectiveReadAt.takeIf { it > 0 } else null,
                        isArchived = finalArchived
                    )
                    if (remoteTitleAt > 0L) winningTitleAt.put(cid, remoteTitleAt)
                } else {
                    val localReadAt = lc.readAt ?: 0L
                    val latestReadAt = maxOf(
                        if (lc.isRead) localReadAt else 0L,
                        if (remoteRead) remoteReadAt else 0L,
                        readMarkAt
                    )
                    if (unreadAt > 0L && unreadAt >= latestReadAt) {
                        if (lc.isRead) toMarkUnread += cid
                    } else if (remoteRead && !lc.isRead && (unreadAt == 0L || maxOf(remoteReadAt, readMarkAt) > unreadAt)) {
                        repository.updateChapterReadStatus(cid, true, remoteReadAt.takeIf { it > 0 } ?: System.currentTimeMillis())
                        marked++
                    }

                    // Reconcile chapter title by LWW timestamp (deterministic tie-break prevents ping-pong).
                    val localTitleAt = liveTitleAt.optLong(cid, 0L)
                    if (remoteTitle.isNotBlank() && remoteTitle != lc.title && (
                            remoteTitleAt > localTitleAt ||
                                (remoteTitleAt == localTitleAt && remoteTitle > lc.title)
                            )
                    ) {
                        toRename += cid to remoteTitle
                        if (remoteTitleAt > localTitleAt) winningTitleAt.put(cid, remoteTitleAt)
                    }

                    // Reconcile ONLY explicit manual hide / unhide timestamps on existing chapters
                    // (never propagate another phone's local auto-archive setting).
                    if (hiddenAt > visibleAt && !lc.isArchived) toHide += cid
                    else if (visibleAt > hiddenAt && lc.isArchived) toUnhide += cid
                }
            }
            if (newOnes.isNotEmpty()) {
                repository.insertChapters(newOnes)
                repository.updateBook(local.copy(totalChapters = repository.getChapters(id).size))
            }
            if (toMarkUnread.isNotEmpty()) repository.updateChaptersReadStatus(toMarkUnread, false, null)
            if (toHide.isNotEmpty()) repository.updateChaptersArchiveStatus(toHide, true)
            if (toUnhide.isNotEmpty()) repository.updateChaptersArchiveStatus(toUnhide, false)
            if (toSoftDelete.isNotEmpty()) repository.softDeleteChapters(toSoftDelete)
            if (toRestoreCh.isNotEmpty()) repository.restoreChapters(toRestoreCh)
            for ((cid, newTitle) in toRename) {
                repository.updateChapterTitle(cid, newTitle)
            }
            if (winningTitleAt.length() > 0) mergeMapAtomic(KEY_CHAPTER_TITLE_AT, winningTitleAt)
            if (incomingCloudText.isNotEmpty()) mergeCloudText(id, incomingCloudText)

            // Reading position: whichever device read most recently wins.
            val remoteAt = rb.optLong("progressAt")
            val chapterId = rb.optString("lastReadChapterId")
            val remotePara = rb.optInt("para")
            val prevChapterId = progressPrefs.getString("progress_chapter_$id", null) ?: local.lastReadChapterId
            val prevPara = prevChapterId?.let { progressPrefs.getInt("progress_para_${id}_$it", 0) } ?: 0
            val remoteIsNewer = remoteAt > progressAt(id)
            if (remoteIsNewer && chapterId.isNotBlank()) {
                val fresh = repository.getBook(id) ?: local
                val syncedChapterNum = repository.getChapter(chapterId)?.chapterNumber
                    ?: rb.optInt("lastReadChapterNumber").takeIf { it > 0 }
                    ?: fresh.lastReadChapterNumber
                repository.updateBook(
                    fresh.copy(
                        lastReadChapterId = chapterId,
                        lastReadChapterNumber = maxOf(fresh.lastReadChapterNumber, rb.optInt("lastReadChapterNumber"))
                    )
                )
                val editor = progressPrefs.edit()
                    .putString("progress_chapter_$id", chapterId)
                    .putInt("progress_para_${id}_$chapterId", remotePara)
                    .putLong("progress_at_$id", remoteAt)
                // If this novel is the active reader session on this phone, keep its launch spot aligned too.
                if (progressPrefs.getString("active_reading_book_id", null) == id) {
                    editor.putString("active_reading_chapter_id", chapterId)
                    editor.putInt("active_reading_para_index", remotePara)
                }
                editor.apply()
                positions++
                val moved = chapterId != prevChapterId || remotePara != prevPara
                val currentOffer = _handoffOffer.value
                if (moved && (currentOffer == null || remoteAt >= currentOffer.syncedAt)) {
                    saveHandoff(
                        HandoffOffer(
                            bookId = id,
                            bookTitle = fresh.title.ifBlank { rb.optString("title") },
                            chapterId = chapterId,
                            chapterNumber = syncedChapterNum,
                            paragraphIndex = remotePara,
                            syncedAt = remoteAt
                        )
                    )
                }
            }

            // Per-book Glossary (live lock-checked LWW merge by originalText)
            rb.optJSONArray("glossary")?.let { arr ->
                val existingByOrig = repository.getGlossary(id)
                    .associateBy { it.originalText.trim().lowercase() }
                    .toMutableMap()
                val updatedTimestamps = JSONObject()
                for (gIdx in 0 until arr.length()) {
                    val go = arr.optJSONObject(gIdx) ?: continue
                    val orig = go.optString("o").trim()
                    val repl = go.optString("r").trim()
                    if (orig.isEmpty()) continue
                    val gKey = glossaryKey(id, orig)
                    val remoteGlossAt = go.optLong("at", 0L)
                    // Check LIVE timestamps right before applying so concurrent deletes are never resurrected.
                    val liveDelAt = glossaryDeletedAt(id, orig)
                    val liveUpdAt = glossaryUpdatedAt(id, orig)
                    if (liveDelAt > 0L && liveDelAt >= remoteGlossAt) continue
                    val lower = orig.lowercase()
                    val cur = existingByOrig[lower]
                    if (cur == null) {
                        val entity = com.example.data.local.GlossaryEntity(
                            bookId = id,
                            originalText = orig,
                            replacementText = repl
                        )
                        repository.insertGlossary(entity)
                        existingByOrig[lower] = entity
                        if (remoteGlossAt > liveUpdAt) updatedTimestamps.put(gKey, remoteGlossAt)
                    } else if (cur.replacementText != repl && remoteGlossAt > liveUpdAt) {
                        val updated = cur.copy(replacementText = repl)
                        repository.insertGlossary(updated)
                        existingByOrig[lower] = updated
                        updatedTimestamps.put(gKey, remoteGlossAt)
                    }
                }
                if (updatedTimestamps.length() > 0) {
                    mergeMapAtomic(KEY_GLOSSARY_UPDATED, updatedTimestamps)
                }
            }

            // Per-book Spoken Pronunciation Dictionary (atomic lock-protected merge)
            rb.optJSONArray("pronunciation")?.let { arr ->
                com.example.util.PronunciationRules.mergeRemoteRules(context, id, arr)
            }

            // Per-novel TTS presets (apply if remote is newer or unset locally)
            rb.optJSONObject("tts")?.let { ttsObj ->
                val ed = progressPrefs.edit()
                var changedTts = false
                if (ttsObj.has("speed") && (remoteIsNewer || !progressPrefs.contains("tts_speed_$id"))) {
                    val sp = ttsObj.optDouble("speed", -1.0).toFloat()
                    if (sp in 0.5f..3.0f) { ed.putFloat("tts_speed_$id", sp); changedTts = true }
                }
                if (ttsObj.has("pitch") && (remoteIsNewer || !progressPrefs.contains("tts_pitch_$id"))) {
                    val pi = ttsObj.optDouble("pitch", -1.0).toFloat()
                    if (pi in 0.5f..2.0f) { ed.putFloat("tts_pitch_$id", pi); changedTts = true }
                }
                val vo = ttsObj.optString("voice").trim()
                if (vo.isNotEmpty() && (remoteIsNewer || !progressPrefs.contains("tts_voice_$id"))) {
                    ed.putString("tts_voice_$id", vo); changedTts = true
                }
                if (changedTts) ed.apply()
            }
        }

        // 3. Final LIVE sweep across ALL local books (picks up BOTH remote deletes/unreads/hides AND
        //    any concurrent user actions performed on another thread while merge() was running!).
        val liveDelGloss = readMap(KEY_GLOSSARY_DELETED)
        val liveUpdGloss = readMap(KEY_GLOSSARY_UPDATED)
        if (liveDelGloss.length() > 0) {
            for (g in repository.getAllGlossaries()) {
                val gKey = glossaryKey(g.bookId, g.originalText)
                val delAt = liveDelGloss.optLong(gKey, 0L)
                val updAt = liveUpdGloss.optLong(gKey, 0L)
                if (delAt > 0L && delAt >= updAt) {
                    repository.deleteGlossary(g)
                }
            }
        }
        val finalUnread = readMap(KEY_UNREAD_MARKS)
        val finalReadMarks = readMap(KEY_READ_MARKS)
        if (finalUnread.length() > 0) {
            val batchUnread = ArrayList<String>()
            for (cid in finalUnread.keys()) {
                val unreadAt = finalUnread.optLong(cid, 0L)
                if (unreadAt <= 0L) continue
                val ch = repository.getChapter(cid) ?: continue
                val latestRead = maxOf(ch.readAt ?: 0L, finalReadMarks.optLong(cid, 0L))
                if (ch.isRead && unreadAt >= latestRead) {
                    batchUnread += cid
                }
            }
            if (batchUnread.isNotEmpty()) repository.updateChaptersReadStatus(batchUnread, false, null)
        }
        val finalArchHidden = readMap(KEY_ARCHIVE_HIDDEN_AT)
        val finalArchVisible = readMap(KEY_ARCHIVE_VISIBLE_AT)
        if (finalArchHidden.length() > 0 || finalArchVisible.length() > 0) {
            val allArchIds = HashSet<String>().apply {
                for (k in finalArchHidden.keys()) add(k)
                for (k in finalArchVisible.keys()) add(k)
            }
            val batchHide = ArrayList<String>()
            val batchUnhide = ArrayList<String>()
            for (cid in allArchIds) {
                val hAt = finalArchHidden.optLong(cid, 0L)
                val vAt = finalArchVisible.optLong(cid, 0L)
                val ch = repository.getChapter(cid) ?: continue
                if (hAt > vAt && !ch.isArchived) batchHide += cid
                else if (vAt > hAt && ch.isArchived) batchUnhide += cid
            }
            if (batchHide.isNotEmpty()) repository.updateChaptersArchiveStatus(batchHide, true)
            if (batchUnhide.isNotEmpty()) repository.updateChaptersArchiveStatus(batchUnhide, false)
            if (batchHide.isNotEmpty() || batchUnhide.isNotEmpty()) {
                synchronized(prefsLock) {
                    val localAuto = readLocalAutoArchivedLocked()
                    if (localAuto.removeAll(batchHide.toSet()) || localAuto.removeAll(batchUnhide.toSet())) {
                        syncPrefs.edit().putStringSet(KEY_LOCAL_AUTO_ARCHIVED, localAuto).apply()
                    }
                }
            }
        }
        val finalDelCh = readMap(KEY_DELETED_CHAPTERS)
        val finalResCh = readMap(KEY_RESTORED_CHAPTERS)
        if (finalDelCh.length() > 0 || finalResCh.length() > 0) {
            val allChLifecycle = HashSet<String>().apply {
                for (k in finalDelCh.keys()) add(k)
                for (k in finalResCh.keys()) add(k)
            }
            val batchDel = ArrayList<String>()
            val batchRes = ArrayList<String>()
            for (cid in allChLifecycle) {
                val dAt = finalDelCh.optLong(cid, 0L)
                val rAt = finalResCh.optLong(cid, 0L)
                val ch = repository.getChapter(cid) ?: continue
                if (dAt > rAt && !ch.isDeleted) batchDel += cid
                else if (rAt > dAt && ch.isDeleted) batchRes += cid
            }
            if (batchDel.isNotEmpty()) repository.softDeleteChapters(batchDel)
            if (batchRes.isNotEmpty()) repository.restoreChapters(batchRes)
        }

        // Global Spoken Pronunciation Dictionary & tombstone sweep across all local books (atomic!)
        com.example.util.PronunciationRules.mergeRemoteRules(
            context, null, remote.optJSONArray("globalPronunciation") ?: JSONArray()
        )
        for (b in repository.getAllBooks()) {
            com.example.util.PronunciationRules.mergeRemoteRules(context, b.id, JSONArray())
        }

        // Text Replacement Rules (atomic tombstone-aware merge)
        mergeMapAtomic(KEY_DELETED_TEXT_RULES, remote.optJSONObject("deletedTextRules"))
        val liveDeletedRules = readMap(KEY_DELETED_TEXT_RULES)
        val currentLocalRules = repository.getAllReplacementRules()
        val existingRuleByKey = HashMap<String, com.example.data.local.TextReplacementRuleEntity>()
        for (localRule in currentLocalRules) {
            val key = textRuleKey(localRule.bookId, localRule.pattern, localRule.replacement, localRule.isRegex)
            val deletedAt = liveDeletedRules.optLong(key, 0L)
            if (deletedAt > 0L && deletedAt >= localRule.createdAt) {
                repository.deleteReplacementRule(localRule)
            } else {
                existingRuleByKey[key] = localRule
            }
        }
        remote.optJSONArray("textRules")?.let { arr ->
            for (idx in 0 until arr.length()) {
                val o = arr.optJSONObject(idx) ?: continue
                val bid = o.optString("bookId").takeIf { it.isNotBlank() }
                val find = o.optString("find")
                if (find.isBlank()) continue
                if (bid != null && repository.getBook(bid) == null) continue
                val replace = o.optString("replace")
                val regex = o.optBoolean("regex", false)
                val key = textRuleKey(bid, find, replace, regex)
                val remoteCreatedAt = o.optLong("createdAt", 0L)
                val deletedAt = textRuleDeletedAt(bid, find, replace, regex)
                if (deletedAt > 0L && deletedAt >= remoteCreatedAt) continue
                val existing = existingRuleByKey[key]
                val remoteCase = o.optBoolean("case", false)
                val remoteEnabled = o.optBoolean("enabled", true)
                if (existing == null) {
                    val inserted = com.example.data.local.TextReplacementRuleEntity(
                        bookId = bid,
                        pattern = find,
                        replacement = replace,
                        isRegex = regex,
                        isCaseSensitive = remoteCase,
                        isEnabled = remoteEnabled,
                        createdAt = remoteCreatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    )
                    repository.insertReplacementRule(inserted)
                    existingRuleByKey[key] = inserted
                } else if (remoteCreatedAt > existing.createdAt &&
                    (existing.isEnabled != remoteEnabled || existing.isCaseSensitive != remoteCase)
                ) {
                    val updated = existing.copy(
                        isEnabled = remoteEnabled,
                        isCaseSensitive = remoteCase,
                        createdAt = remoteCreatedAt
                    )
                    repository.updateReplacementRule(updated)
                    existingRuleByKey[key] = updated
                }
            }
        }
        // Final live sweep in case a text rule was deleted on another thread while merge() ran
        val postRuleDeletes = readMap(KEY_DELETED_TEXT_RULES)
        if (postRuleDeletes.length() > 0) {
            for (r in repository.getAllReplacementRules()) {
                val k = textRuleKey(r.bookId, r.pattern, r.replacement, r.isRegex)
                val delAt = postRuleDeletes.optLong(k, 0L)
                if (delAt > 0L && delAt >= r.createdAt) repository.deleteReplacementRule(r)
            }
        }

        // Smart Audio Reading Queue ("Up Next") — atomic lock-protected merge
        val remoteQueueIds = ArrayList<String>()
        remote.optJSONArray("audioQueue")?.let { arr ->
            for (idx in 0 until arr.length()) {
                val bid = arr.optString(idx)
                if (bid.isNotBlank()) remoteQueueIds.add(bid)
            }
        }
        val existingBookIds = repository.getAllBooks().mapTo(HashSet()) { it.id }
        com.example.util.AudioQueueManager.mergeRemoteState(
            context = context,
            remoteIds = remoteQueueIds,
            remoteAdded = remote.optJSONObject("audioQueueAdded"),
            remoteDeleted = remote.optJSONObject("audioQueueDeleted"),
            existingBookIds = existingBookIds
        )

        // Bookmarks (atomic tombstone-aware merge so deleted & legacy auto-save bookmarks never come back)
        mergeMapAtomic(KEY_DELETED_BOOKMARKS, remote.optJSONObject("deletedBookmarks"))
        val liveDelBm = readMap(KEY_DELETED_BOOKMARKS)
        for (localBm in repository.getAllBookmarks()) {
            val deletedAt = liveDelBm.optLong(localBm.id, 0L)
            if (deletedAt > 0L && deletedAt >= localBm.timestamp) {
                repository.deleteBookmark(localBm.id)
            }
        }
        val bookmarks = remote.optJSONArray("bookmarks") ?: JSONArray()
        val currentBookmarks = repository.getAllBookmarks()
        val known = currentBookmarks.map { it.id }.toSet()
        val booksWithCanonicalAutoSave = currentBookmarks
            .filter { it.id == "autosave_${it.bookId}" }
            .mapTo(HashSet()) { it.bookId }
        for (i in 0 until bookmarks.length()) {
            val o = bookmarks.getJSONObject(i)
            val bid = o.optString("bookId")
            if (o.optString("id") == "autosave_$bid") booksWithCanonicalAutoSave.add(bid)
        }
        val extraLegacyDeletes = JSONObject()
        val missing = (0 until bookmarks.length()).map { bookmarks.getJSONObject(it) }
            .filter {
                val bmId = it.getString("id")
                val bid = it.getString("bookId")
                val bmAt = it.optLong("at", 0L)
                val deletedAt = bookmarkDeletedAt(bmId)
                val isTombstoned = deletedAt > 0L && deletedAt >= bmAt
                val isLegacyDuplicateAutoSave = it.optString("note") == "Auto-saved Progress" &&
                    bmId != "autosave_$bid" &&
                    bid in booksWithCanonicalAutoSave
                if (isLegacyDuplicateAutoSave) {
                    extraLegacyDeletes.put(bmId, maxOf(deletedAt, System.currentTimeMillis()))
                }
                !isTombstoned && !isLegacyDuplicateAutoSave && bmId !in known && repository.getBook(bid) != null
            }
            .map {
                BookmarkEntity(
                    id = it.getString("id"), bookId = it.getString("bookId"), chapterId = it.getString("chapterId"),
                    paragraphIndex = it.optInt("para"), text = it.optString("text"), note = it.optString("note"),
                    timestamp = it.optLong("at")
                )
            }
        if (missing.isNotEmpty()) repository.insertBookmarks(missing)
        if (extraLegacyDeletes.length() > 0) mergeMapAtomic(KEY_DELETED_BOOKMARKS, extraLegacyDeletes)
        // Final live bookmark delete sweep in case a bookmark was deleted concurrently during merge()
        val postBmDeletes = readMap(KEY_DELETED_BOOKMARKS)
        if (postBmDeletes.length() > 0) {
            for (localBm in repository.getAllBookmarks()) {
                val delAt = postBmDeletes.optLong(localBm.id, 0L)
                if (delAt > 0L && delAt >= localBm.timestamp) repository.deleteBookmark(localBm.id)
            }
        }

        Summary(added, positions, marked, removed)
    }

    companion object {
        const val LEGACY_FILE_NAME = "NovelHoarder-sync.json"
        const val SUBFOLDER = "Inkvault-sync"
        private const val TEXT_PER_BUCKET = 50
        private const val KEY_TEXT_RUNNING = "text_running"
        private const val KEY_TEXT_MSG = "text_message"
        private const val KEY_TEXT_ERROR = "text_error"
        private const val KEY_TEXT_LAST = "text_last"
        private const val KEY_TEXT_V2 = "text_v2_reset"
        private const val KEY_RULES_V1 = "rules_sync_v1_reset"
        private const val MANIFEST = "manifest.json"
        private const val KEY_PULLED = "pulled_stamps"
        private const val KEY_LEGACY_DONE = "legacy_imported"
        private const val KEY_CLOUD = "cloud_crypto"
        private const val KEY_SERVICE_URL = "service_url"
        private const val KEY_HANDOFF = "handoff_offer"
        /** The Inkvault sync service (sync-server/ in the repo), on the owner's Cloudflare account. */
        const val DEFAULT_SERVICE_URL = "https://inkvault-sync.ahmeddahirgutale.workers.dev"

        val BOOK_META_FIELDS = listOf("title", "author", "synopsis", "coverUrl", "category")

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
        private const val KEY_REMOVED = "removed"
        private const val KEY_RESTORED = "restored"
        private const val KEY_DELETED_BOOKMARKS = "deleted_bookmarks"
        private const val KEY_DELETED_TEXT_RULES = "deleted_text_rules"
        private const val KEY_GLOSSARY_UPDATED = "glossary_updated"
        private const val KEY_GLOSSARY_DELETED = "glossary_deleted"
        private const val KEY_UNREAD_MARKS = "chapter_unread_at"
        private const val KEY_READ_MARKS = "chapter_read_at"
        private const val KEY_ARCHIVE_HIDDEN_AT = "chapter_archive_hidden_at"
        private const val KEY_ARCHIVE_VISIBLE_AT = "chapter_archive_visible_at"
        private const val KEY_LOCAL_AUTO_ARCHIVED = "local_auto_archived_ids"
        private const val KEY_DELETED_CHAPTERS = "deleted_chapters"
        private const val KEY_RESTORED_CHAPTERS = "restored_chapters"
        private const val KEY_CHAPTER_TITLE_AT = "chapter_title_at"
        private const val KEY_LOCAL_SPACE_SAVED = "local_space_saved_at"
        private const val KEY_CLOUD_TEXT_PREFIX = "ctext_"
        private const val KEY_BOOK_META_AT = "book_meta_at"
        private const val KEY_BOOK_FIELD_AT = "book_field_at"
    }
}
