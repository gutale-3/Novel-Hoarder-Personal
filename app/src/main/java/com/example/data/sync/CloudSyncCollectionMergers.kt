package com.example.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.local.GlossaryEntity
import com.example.data.local.TextReplacementRuleEntity
import com.example.data.repository.NovelRepository
import com.example.util.AudioQueueManager
import com.example.util.PronunciationRules
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal suspend fun CloudSyncMerger.sweepLiveChapterAndGlossaryState() {
    val liveDelGloss = readMap(CloudSync.KEY_GLOSSARY_DELETED)
    val liveUpdGloss = readMap(CloudSync.KEY_GLOSSARY_UPDATED)
    if (liveDelGloss.length() > 0) {
        for (g in repository.getAllGlossaries()) {
            val gKey = CloudSync.glossaryKey(g.bookId, g.originalText)
            val delAt = liveDelGloss.optLong(gKey, 0L)
            if (delAt > 0L && delAt >= liveUpdGloss.optLong(gKey, 0L)) repository.deleteGlossary(g)
        }
    }

    val finalUnread = readMap(CloudSync.KEY_UNREAD_MARKS)
    val finalReadMarks = readMap(CloudSync.KEY_READ_MARKS)
    if (finalUnread.length() > 0) {
        val chapters = repository.chapterFlags(finalUnread.keys().asSequence().toList())
        val batchUnread = ArrayList<String>()
        for (cid in finalUnread.keys()) {
            val unreadAt = finalUnread.optLong(cid, 0L)
            if (unreadAt <= 0L) continue
            val ch = chapters[cid] ?: continue
            val latestRead = maxOf(ch.readAt ?: 0L, finalReadMarks.optLong(cid, 0L))
            if (ch.isRead && unreadAt >= latestRead) batchUnread += cid
        }
        if (batchUnread.isNotEmpty()) repository.updateChaptersReadStatus(batchUnread, false, null)
    }

    val finalArchHidden = readMap(CloudSync.KEY_ARCHIVE_HIDDEN_AT)
    val finalArchVisible = readMap(CloudSync.KEY_ARCHIVE_VISIBLE_AT)
    if (finalArchHidden.length() > 0 || finalArchVisible.length() > 0) {
        val allArchIds = HashSet<String>().apply {
            for (k in finalArchHidden.keys()) add(k)
            for (k in finalArchVisible.keys()) add(k)
        }
        val chapters = repository.chapterFlags(allArchIds)
        val batchHide = ArrayList<String>()
        val batchUnhide = ArrayList<String>()
        for (cid in allArchIds) {
            val hAt = finalArchHidden.optLong(cid, 0L)
            val vAt = finalArchVisible.optLong(cid, 0L)
            val ch = chapters[cid] ?: continue
            if (hAt > vAt && !ch.isArchived) batchHide += cid
            else if (vAt > hAt && ch.isArchived) batchUnhide += cid
        }
        if (batchHide.isNotEmpty()) repository.updateChaptersArchiveStatus(batchHide, true)
        if (batchUnhide.isNotEmpty()) repository.updateChaptersArchiveStatus(batchUnhide, false)
        if (batchHide.isNotEmpty() || batchUnhide.isNotEmpty()) {
            synchronized(prefsLock) {
                val localAuto = readLocalAutoArchivedLocked()
                if (localAuto.removeAll(batchHide.toSet()) || localAuto.removeAll(batchUnhide.toSet())) {
                    syncPrefs.edit().putStringSet(CloudSync.KEY_LOCAL_AUTO_ARCHIVED, localAuto).apply()
                }
            }
        }
    }

    val finalDelCh = readMap(CloudSync.KEY_DELETED_CHAPTERS)
    val finalResCh = readMap(CloudSync.KEY_RESTORED_CHAPTERS)
    if (finalDelCh.length() > 0 || finalResCh.length() > 0) {
        val allChLifecycle = HashSet<String>().apply {
            for (k in finalDelCh.keys()) add(k)
            for (k in finalResCh.keys()) add(k)
        }
        val chapters = repository.chapterFlags(allChLifecycle)
        val batchDel = ArrayList<String>()
        val batchRes = ArrayList<String>()
        for (cid in allChLifecycle) {
            val dAt = finalDelCh.optLong(cid, 0L)
            val rAt = finalResCh.optLong(cid, 0L)
            val ch = chapters[cid] ?: continue
            if (dAt > rAt && !ch.isDeleted) batchDel += cid
            else if (rAt > dAt && ch.isDeleted) batchRes += cid
        }
        if (batchDel.isNotEmpty()) repository.softDeleteChapters(batchDel)
        if (batchRes.isNotEmpty()) repository.restoreChapters(batchRes)
    }
}

internal suspend fun CloudSyncMerger.mergePronunciationAndTextRules(remote: JSONObject) {
    PronunciationRules.mergeRemoteRules(context, null, remote.optJSONArray("globalPronunciation") ?: JSONArray())
    for (b in repository.getAllBooks()) {
        PronunciationRules.mergeRemoteRules(context, b.id, JSONArray())
    }

    mergeMapAtomic(CloudSync.KEY_DELETED_TEXT_RULES, remote.optJSONObject("deletedTextRules"))
    val liveDeletedRules = readMap(CloudSync.KEY_DELETED_TEXT_RULES)
    val existingRuleByKey = HashMap<String, TextReplacementRuleEntity>()
    for (localRule in repository.getAllReplacementRules()) {
        val key = CloudSync.textRuleKey(localRule.bookId, localRule.pattern, localRule.replacement, localRule.isRegex)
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
            val key = CloudSync.textRuleKey(bid, find, replace, regex)
            val remoteCreatedAt = o.optLong("createdAt", 0L)
            val deletedAt = liveDeletedRules.optLong(key, 0L)
            if (deletedAt > 0L && deletedAt >= remoteCreatedAt) continue
            val existing = existingRuleByKey[key]
            val remoteCase = o.optBoolean("case", false)
            val remoteEnabled = o.optBoolean("enabled", true)
            if (existing == null) {
                val inserted = TextReplacementRuleEntity(
                    bookId = bid, pattern = find, replacement = replace,
                    isRegex = regex, isCaseSensitive = remoteCase, isEnabled = remoteEnabled,
                    createdAt = remoteCreatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                )
                repository.insertReplacementRule(inserted)
                existingRuleByKey[key] = inserted
            } else if (remoteCreatedAt > existing.createdAt &&
                (existing.isEnabled != remoteEnabled || existing.isCaseSensitive != remoteCase)
            ) {
                val updated = existing.copy(isEnabled = remoteEnabled, isCaseSensitive = remoteCase, createdAt = remoteCreatedAt)
                repository.updateReplacementRule(updated)
                existingRuleByKey[key] = updated
            }
        }
    }

    val postRuleDeletes = readMap(CloudSync.KEY_DELETED_TEXT_RULES)
    if (postRuleDeletes.length() > 0) {
        for (r in repository.getAllReplacementRules()) {
            val k = CloudSync.textRuleKey(r.bookId, r.pattern, r.replacement, r.isRegex)
            val delAt = postRuleDeletes.optLong(k, 0L)
            if (delAt > 0L && delAt >= r.createdAt) repository.deleteReplacementRule(r)
        }
    }
}

internal suspend fun CloudSyncMerger.mergeAudioQueue(remote: JSONObject) {
    val remoteQueueIds = ArrayList<String>()
    remote.optJSONArray("audioQueue")?.let { arr ->
        for (idx in 0 until arr.length()) {
            val bid = arr.optString(idx)
            if (bid.isNotBlank()) remoteQueueIds.add(bid)
        }
    }
    val existingBookIds = repository.getAllBooks().mapTo(HashSet()) { it.id }
    AudioQueueManager.mergeRemoteState(
        context = context,
        remoteIds = remoteQueueIds,
        remoteAdded = remote.optJSONObject("audioQueueAdded"),
        remoteDeleted = remote.optJSONObject("audioQueueDeleted"),
        existingBookIds = existingBookIds
    )
}

internal suspend fun CloudSyncMerger.mergeBookmarks(remote: JSONObject) {
    mergeMapAtomic(CloudSync.KEY_DELETED_BOOKMARKS, remote.optJSONObject("deletedBookmarks"))
    val liveDelBm = readMap(CloudSync.KEY_DELETED_BOOKMARKS)
    for (localBm in repository.getAllBookmarks()) {
        val deletedAt = liveDelBm.optLong(localBm.id, 0L)
        if (deletedAt > 0L && deletedAt >= localBm.timestamp) repository.deleteBookmark(localBm.id)
    }

    val bookmarks = remote.optJSONArray("bookmarks") ?: JSONArray()
    val currentBookmarks = repository.getAllBookmarks()
    val knownById = currentBookmarks.associateBy { it.id }
    val booksWithCanonicalAutoSave = currentBookmarks
        .filter { it.id == "autosave_${it.bookId}" }
        .mapTo(HashSet()) { it.bookId }
    for (i in 0 until bookmarks.length()) {
        val o = bookmarks.getJSONObject(i)
        val bid = o.optString("bookId")
        if (o.optString("id") == "autosave_$bid") booksWithCanonicalAutoSave.add(bid)
    }

    val extraLegacyDeletes = JSONObject()
    val toUpsert = (0 until bookmarks.length()).map { bookmarks.getJSONObject(it) }
        .filter {
            val bmId = it.getString("id")
            val bid = it.getString("bookId")
            val bmAt = it.optLong("at", 0L)
            val deletedAt = liveDelBm.optLong(bmId, 0L)
            val isTombstoned = deletedAt > 0L && deletedAt >= bmAt
            val isLegacyDuplicateAutoSave = it.optString("note") == "Auto-saved Progress" &&
                bmId != "autosave_$bid" &&
                bid in booksWithCanonicalAutoSave
            if (isLegacyDuplicateAutoSave) {
                extraLegacyDeletes.put(bmId, maxOf(deletedAt, System.currentTimeMillis()))
            }
            if (isTombstoned || isLegacyDuplicateAutoSave || repository.getBook(bid) == null) {
                false
            } else {
                val local = knownById[bmId]
                if (local == null) {
                    true
                } else {
                    val remoteNote = it.optString("note")
                    val remoteText = it.optString("text")
                    val remotePara = it.optInt("para")
                    val differs = remoteNote != local.note || remoteText != local.text || remotePara != local.paragraphIndex
                    differs && (bmAt > local.timestamp ||
                        (bmAt == local.timestamp && (remoteNote > local.note || (remoteNote == local.note && remoteText > local.text))))
                }
            }
        }
        .map {
            BookmarkEntity(
                id = it.getString("id"), bookId = it.getString("bookId"), chapterId = it.getString("chapterId"),
                paragraphIndex = it.optInt("para"), text = it.optString("text"), note = it.optString("note"),
                timestamp = it.optLong("at")
            )
        }
    if (toUpsert.isNotEmpty()) repository.insertBookmarks(toUpsert)
    if (extraLegacyDeletes.length() > 0) mergeMapAtomic(CloudSync.KEY_DELETED_BOOKMARKS, extraLegacyDeletes)

    val postBmDeletes = readMap(CloudSync.KEY_DELETED_BOOKMARKS)
    if (postBmDeletes.length() > 0) {
        for (localBm in repository.getAllBookmarks()) {
            val delAt = postBmDeletes.optLong(localBm.id, 0L)
            if (delAt > 0L && delAt >= localBm.timestamp) repository.deleteBookmark(localBm.id)
        }
    }
}
