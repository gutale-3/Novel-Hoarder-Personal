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

/**
 * Modular CRDT / LWW merge engine extracted from [CloudSync] so each domain (book lifecycle,
 * per-field metadata, chapter state & order, reading position, glossaries, rules, bookmarks, and
 * live tombstone sweeps) lives in a small, testable function.
 */
internal class CloudSyncMerger(
    private val context: Context,
    private val repository: NovelRepository,
    private val progressPrefs: SharedPreferences,
    private val syncPrefs: SharedPreferences,
    private val prefsLock: Any,
    private val readMap: (String) -> JSONObject,
    private val mergeMapAtomic: (String, JSONObject?) -> JSONObject,
    private val bookFieldAt: (String, String) -> Long,
    private val glossaryDeletedAt: (String, String) -> Long,
    private val glossaryUpdatedAt: (String, String) -> Long,
    private val textRuleDeletedAt: (String?, String, String, Boolean) -> Long,
    private val bookmarkDeletedAt: (String) -> Long,
    private val readLocalAutoArchivedLocked: () -> MutableSet<String>,
    private val currentHandoff: () -> CloudSync.HandoffOffer?,
    private val saveHandoff: (CloudSync.HandoffOffer) -> Unit
) {
    private data class MergeCounts(
        var added: Int = 0,
        var positions: Int = 0,
        var marked: Int = 0,
        var removed: Int = 0
    )

    suspend fun merge(
        remote: JSONObject,
        needsPush: MutableSet<String> = mutableSetOf()
    ): CloudSync.Summary = withContext(NovelRepository.SuppressSyncTracking) {
        val counts = MergeCounts()

        // 1. Atomically merge all remote CRDT timestamp maps into LIVE local maps first so
        //    concurrent user actions on other threads during merge() are never overwritten.
        PronunciationRules.mergeDeletedMap(context, remote.optJSONObject("deletedPronunciation"))
        mergeMapAtomic(CloudSync.KEY_GLOSSARY_DELETED, remote.optJSONObject("deletedGlossary"))
        mergeMapAtomic(CloudSync.KEY_UNREAD_MARKS, remote.optJSONObject("unreadMarks"))
        mergeMapAtomic(CloudSync.KEY_READ_MARKS, remote.optJSONObject("readMarks"))
        mergeMapAtomic(CloudSync.KEY_ARCHIVE_HIDDEN_AT, remote.optJSONObject("archiveHiddenAt"))
        mergeMapAtomic(CloudSync.KEY_ARCHIVE_VISIBLE_AT, remote.optJSONObject("archiveVisibleAt"))
        mergeMapAtomic(CloudSync.KEY_DELETED_CHAPTERS, remote.optJSONObject("deletedChapters"))
        mergeMapAtomic(CloudSync.KEY_RESTORED_CHAPTERS, remote.optJSONObject("restoredChapters"))
        val mergedRemovals = mergeMapAtomic(CloudSync.KEY_REMOVED, remote.optJSONObject("removed"))
        val mergedRestores = mergeMapAtomic(CloudSync.KEY_RESTORED, remote.optJSONObject("restored"))

        // 2. Reconcile book Trash vs Restore across all books.
        reconcileBookLifecycle(mergedRemovals, mergedRestores, counts)

        // 3. Reconcile each changed remote book (metadata, chapters & order, progress, glossary, TTS).
        val books = remote.optJSONArray("books") ?: JSONArray()
        for (i in 0 until books.length()) {
            mergeSingleBook(books.getJSONObject(i), counts, needsPush)
        }

        // 4. Final live tombstone sweeps across all books + global collections.
        sweepLiveChapterAndGlossaryState()
        mergePronunciationAndTextRules(remote)
        mergeAudioQueue(remote)
        mergeBookmarks(remote)

        CloudSync.Summary(counts.added, counts.positions, counts.marked, counts.removed)
    }

    private fun progressAt(bookId: String): Long = progressPrefs.getLong("progress_at_$bookId", 0L)

    private suspend fun reconcileBookLifecycle(
        mergedRemovals: JSONObject,
        mergedRestores: JSONObject,
        counts: MergeCounts
    ) {
        val allIds = HashSet<String>().apply {
            for (k in mergedRemovals.keys()) add(k)
            for (k in mergedRestores.keys()) add(k)
        }
        for (id in allIds) {
            val remAt = readMap(CloudSync.KEY_REMOVED).optLong(id, 0L)
            val resAt = readMap(CloudSync.KEY_RESTORED).optLong(id, 0L)
            val book = repository.getBook(id) ?: continue
            if (resAt > remAt && book.isDeleted) {
                repository.restoreBook(id)
            } else if (remAt > resAt && !book.isDeleted && remAt > progressAt(id)) {
                repository.softDeleteBook(id)
                counts.removed++
            }
        }
    }

    private suspend fun mergeSingleBook(
        rb: JSONObject,
        counts: MergeCounts,
        needsPush: MutableSet<String>
    ) {
        val id = rb.getString("id")
        val remAt = readMap(CloudSync.KEY_REMOVED).optLong(id, 0L)
        val resAt = readMap(CloudSync.KEY_RESTORED).optLong(id, 0L)
        val remoteProgressAt = rb.optLong("progressAt", 0L)
        if (remAt > 0L && remAt >= maxOf(remoteProgressAt, resAt)) return

        val remoteChapters = rb.optJSONArray("chapters") ?: JSONArray()
        val remoteFieldAtObj = rb.optJSONObject("fieldAt")
        val remoteLegacyMetaAt = rb.optLong("metaAt", 0L)
        fun remoteTsFor(field: String): Long =
            if (remoteFieldAtObj != null) remoteFieldAtObj.optLong(field, 0L) else remoteLegacyMetaAt

        var localNewer = false
        val metaResult = mergeBookMetadata(id, rb, remoteChapters.length(), remAt, resAt, remoteProgressAt, ::remoteTsFor, counts)
        val local = metaResult.book
        if (metaResult.localNewer) localNewer = true

        if (mergeBookChapters(id, local, remoteChapters, ::remoteTsFor, counts)) localNewer = true

        val posResult = mergeReadingPosition(id, local, rb, counts)
        if (posResult.localNewer) localNewer = true

        if (mergeBookGlossary(id, rb.optJSONArray("glossary"))) localNewer = true
        rb.optJSONArray("pronunciation")?.let { PronunciationRules.mergeRemoteRules(context, id, it) }
        mergeBookTtsPresets(id, rb.optJSONObject("tts"), posResult.remoteIsNewer)

        if (localNewer) needsPush += id
    }

    private data class BookMetaResult(val book: BookEntity, val localNewer: Boolean)

    private suspend fun mergeBookMetadata(
        id: String,
        rb: JSONObject,
        remoteChapterCount: Int,
        remAt: Long,
        resAt: Long,
        remoteProgressAt: Long,
        remoteTsFor: (String) -> Long,
        counts: MergeCounts
    ): BookMetaResult {
        var local = repository.getBook(id)
        if (local == null) {
            val inserted = BookEntity(
                id = id, url = rb.getString("url"), title = rb.optString("title"),
                author = rb.optString("author"), synopsis = rb.optString("synopsis"),
                coverUrl = rb.optString("coverUrl").ifBlank { null }, coverLocalPath = null,
                lastReadChapterId = null, totalChapters = remoteChapterCount,
                category = rb.optString("category", "Reading")
            )
            repository.insertBook(inserted)
            val incomingFields = JSONObject()
            for (f in CloudSync.BOOK_META_FIELDS) {
                val ts = remoteTsFor(f)
                if (ts > 0L) incomingFields.put(CloudSync.bookFieldKey(id, f), ts)
            }
            if (incomingFields.length() > 0) mergeMapAtomic(CloudSync.KEY_BOOK_FIELD_AT, incomingFields)
            counts.added++
            return BookMetaResult(inserted, localNewer = false)
        }

        if (local.isDeleted && maxOf(remoteProgressAt, resAt) > remAt) {
            repository.restoreBook(id)
            local = local.copy(isDeleted = false)
        }

        var localNewer = false
        val winningFields = JSONObject()
        var newTitle = local.title
        var newAuthor = local.author
        var newSynopsis = local.synopsis
        var newCoverUrl = local.coverUrl
        var newCategory = local.category

        fun reconcileField(field: String, current: String, incoming: String, apply: (String) -> Unit) {
            val rAt = remoteTsFor(field)
            val lAt = bookFieldAt(id, field)
            if (rAt > lAt) {
                apply(incoming.ifBlank { current })
                winningFields.put(CloudSync.bookFieldKey(id, field), rAt)
            } else if (lAt > rAt) {
                localNewer = true
            }
        }

        reconcileField("title", local.title, rb.optString("title")) { newTitle = it }
        reconcileField("author", local.author, rb.optString("author")) { newAuthor = it }
        reconcileField("synopsis", local.synopsis, rb.optString("synopsis")) { newSynopsis = it }
        reconcileField("category", local.category, rb.optString("category")) { newCategory = it }

        val rCoverAt = remoteTsFor("coverUrl")
        val lCoverAt = bookFieldAt(id, "coverUrl")
        if (rCoverAt > lCoverAt) {
            newCoverUrl = rb.optString("coverUrl").ifBlank { null } ?: local.coverUrl
            winningFields.put(CloudSync.bookFieldKey(id, "coverUrl"), rCoverAt)
        } else if (lCoverAt > rCoverAt) {
            localNewer = true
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
        if (winningFields.length() > 0) mergeMapAtomic(CloudSync.KEY_BOOK_FIELD_AT, winningFields)
        return BookMetaResult(local, localNewer)
    }

    private suspend fun mergeBookChapters(
        bookId: String,
        localBook: BookEntity,
        remoteChapters: JSONArray,
        remoteTsFor: (String) -> Long,
        counts: MergeCounts
    ): Boolean {
        val localChapters = repository.getAllChaptersIncludingHidden(bookId).associateBy { it.id }
        val liveUnread = readMap(CloudSync.KEY_UNREAD_MARKS)
        val liveReadMarks = readMap(CloudSync.KEY_READ_MARKS)
        val liveArchHidden = readMap(CloudSync.KEY_ARCHIVE_HIDDEN_AT)
        val liveArchVisible = readMap(CloudSync.KEY_ARCHIVE_VISIBLE_AT)
        val liveDelCh = readMap(CloudSync.KEY_DELETED_CHAPTERS)
        val liveResCh = readMap(CloudSync.KEY_RESTORED_CHAPTERS)
        val liveTitleAt = readMap(CloudSync.KEY_CHAPTER_TITLE_AT)

        val rOrderAt = remoteTsFor("chapterOrder")
        val lOrderAt = bookFieldAt(bookId, "chapterOrder")
        val applyRemoteOrder = rOrderAt > lOrderAt
        var localNewer = lOrderAt > rOrderAt

        val newOnes = ArrayList<ChapterEntity>()
        val toMarkUnread = ArrayList<String>()
        val toHide = ArrayList<String>()
        val toUnhide = ArrayList<String>()
        val toSoftDelete = ArrayList<String>()
        val toRestoreCh = ArrayList<String>()
        val toRename = ArrayList<Pair<String, String>>()
        val winningTitleAt = JSONObject()
        val remoteOrderedNums = LinkedHashMap<String, Int>()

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
            if (lc != null && lc.isDeleted && chResAt > chDelAt) toRestoreCh += cid

            val remoteNum = rc.optInt("n")
            remoteOrderedNums[cid] = remoteNum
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
                    id = cid, bookId = bookId, chapterId = rc.optString("chapterId"),
                    chapterNumber = remoteNum, title = remoteTitle, url = rc.optString("url"),
                    content = "", hash = "", downloadedAt = 0L, isRead = finalRead,
                    readAt = if (finalRead) effectiveReadAt.takeIf { it > 0 } else null,
                    isArchived = finalArchived
                )
                if (remoteTitleAt > 0L) winningTitleAt.put(cid, remoteTitleAt)
            } else {
                val latestReadAt = maxOf(
                    if (lc.isRead) lc.readAt ?: 0L else 0L,
                    if (remoteRead) remoteReadAt else 0L,
                    readMarkAt
                )
                if (unreadAt > 0L && unreadAt >= latestReadAt) {
                    if (lc.isRead) toMarkUnread += cid
                } else if (remoteRead && !lc.isRead && (unreadAt == 0L || maxOf(remoteReadAt, readMarkAt) > unreadAt)) {
                    repository.updateChapterReadStatus(cid, true, remoteReadAt.takeIf { it > 0 } ?: System.currentTimeMillis())
                    counts.marked++
                } else if (lc.isRead && !remoteRead && latestReadAt > unreadAt) {
                    localNewer = true
                }

                // Renames made before Build 117 carry no time. A bare "Chapter 12" says nothing the number
                // doesn't, so a real title beats it on both phones; two real titles are left as they are.
                val localTitleAt = liveTitleAt.optLong(cid, 0L)
                val undated = remoteTitleAt == 0L && localTitleAt == 0L
                val remoteTitleWins = remoteTitleAt > localTitleAt ||
                    (remoteTitleAt > 0L && remoteTitleAt == localTitleAt && remoteTitle > lc.title) ||
                    (undated && isPlainChapterTitle(lc.title) && !isPlainChapterTitle(remoteTitle))
                if (remoteTitle.isNotBlank() && remoteTitle != lc.title && remoteTitleWins) {
                    toRename += cid to remoteTitle
                    if (remoteTitleAt > 0L) winningTitleAt.put(cid, remoteTitleAt)
                } else if (lc.title != remoteTitle && (localTitleAt > remoteTitleAt ||
                        (undated && isPlainChapterTitle(remoteTitle) && !isPlainChapterTitle(lc.title)))
                ) {
                    localNewer = true
                }

                // Only sync explicit manual hide/unhide timestamps (never local auto-archive).
                if (hiddenAt > visibleAt && !lc.isArchived) toHide += cid
                else if (visibleAt > hiddenAt && lc.isArchived) toUnhide += cid
            }
        }

        val liveLocalOnly = localChapters.values.filter { lc ->
            !lc.isDeleted && lc.id !in remoteOrderedNums && run {
                val d = liveDelCh.optLong(lc.id, 0L)
                !(d > 0L && d >= liveResCh.optLong(lc.id, 0L))
            }
        }
        if (liveLocalOnly.isNotEmpty()) localNewer = true

        // Reconcile chapter order with position-preserving splicing when concurrent insert + move collide.
        if (reconcileChapterOrder(bookId, localChapters, liveLocalOnly, remoteOrderedNums, newOnes, applyRemoteOrder, lOrderAt, rOrderAt)) {
            localNewer = true
        }

        if (newOnes.isNotEmpty()) {
            repository.insertChapters(newOnes)
            repository.updateBook(localBook.copy(totalChapters = repository.getChapters(bookId).size))
        }
        if (toMarkUnread.isNotEmpty()) repository.updateChaptersReadStatus(toMarkUnread, false, null)
        if (toHide.isNotEmpty()) repository.updateChaptersArchiveStatus(toHide, true)
        if (toUnhide.isNotEmpty()) repository.updateChaptersArchiveStatus(toUnhide, false)
        if (toSoftDelete.isNotEmpty()) repository.softDeleteChapters(toSoftDelete)
        if (toRestoreCh.isNotEmpty()) repository.restoreChapters(toRestoreCh)
        for ((cid, newTitle) in toRename) repository.updateChapterTitle(cid, newTitle)
        if (winningTitleAt.length() > 0) mergeMapAtomic(CloudSync.KEY_CHAPTER_TITLE_AT, winningTitleAt)
        return localNewer
    }

    /**
     * Reconciles chapter numbers across two devices. When a chapter added on one phone collides with
     * a move or insert on the other phone, splices the colliding chapter at its intended 1-based
     * position (`chapterNumber - 1`) instead of appending it to the end, keeping both edits intact
     * and producing identical order on both devices regardless of sync order.
     */
    private suspend fun reconcileChapterOrder(
        bookId: String,
        localChapters: Map<String, ChapterEntity>,
        liveLocalOnly: List<ChapterEntity>,
        remoteOrderedNums: Map<String, Int>,
        newOnes: MutableList<ChapterEntity>,
        applyRemoteOrder: Boolean,
        lOrderAt: Long,
        rOrderAt: Long
    ): Boolean {
        if (applyRemoteOrder) {
            val remoteUsedNums = remoteOrderedNums.values.filter { it > 0 }.toSet()
            val hasCollision = liveLocalOnly.any { it.chapterNumber in remoteUsedNums }
            if (!hasCollision) {
                val toRenumber = ArrayList<Pair<String, Int>>()
                for ((cid, rNum) in remoteOrderedNums) {
                    val lc = localChapters[cid] ?: continue
                    if (rNum > 0 && rNum != lc.chapterNumber) toRenumber += cid to rNum
                }
                for ((cid, n) in toRenumber) repository.updateChapterNumber(cid, n)
                mergeMapAtomic(CloudSync.KEY_BOOK_FIELD_AT, JSONObject().put(CloudSync.bookFieldKey(bookId, "chapterOrder"), rOrderAt))
                return false
            }

            // Splice local-only chapters at their intended position inside the winning remote order.
            val ordered = remoteOrderedNums.entries
                .sortedWith(compareBy<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .map { it.key }
                .toMutableList()
            for (lc in liveLocalOnly.sortedWith(compareBy<ChapterEntity> { it.chapterNumber }.thenBy { it.id })) {
                val targetIdx = (lc.chapterNumber - 1).coerceIn(0, ordered.size)
                ordered.add(targetIdx, lc.id)
            }
            applyDenseOrder(ordered, localChapters, newOnes)
            val resolvedTs = maxOf(lOrderAt, rOrderAt, System.currentTimeMillis()) + 1L
            mergeMapAtomic(CloudSync.KEY_BOOK_FIELD_AT, JSONObject().put(CloudSync.bookFieldKey(bookId, "chapterOrder"), resolvedTs))
            return true
        }

        // Local order won (or tied): check if any incoming remote-only chapter collides with local numbers.
        val localLive = localChapters.values.filter { !it.isDeleted }
        val localUsedNums = localLive.map { it.chapterNumber }.toSet()
        val hasCollision = newOnes.any { it.chapterNumber > 0 && it.chapterNumber in localUsedNums }
        if (!hasCollision) return false

        val ordered = localLive
            .sortedWith(compareBy<ChapterEntity> { it.chapterNumber }.thenBy { it.id })
            .map { it.id }
            .toMutableList()
        for (nc in newOnes.sortedWith(compareBy<ChapterEntity> { it.chapterNumber }.thenBy { it.id })) {
            val targetIdx = (nc.chapterNumber - 1).coerceIn(0, ordered.size)
            ordered.add(targetIdx, nc.id)
        }
        applyDenseOrder(ordered, localChapters, newOnes)
        val resolvedTs = maxOf(lOrderAt, rOrderAt, System.currentTimeMillis()) + 1L
        mergeMapAtomic(CloudSync.KEY_BOOK_FIELD_AT, JSONObject().put(CloudSync.bookFieldKey(bookId, "chapterOrder"), resolvedTs))
        return true
    }

    private suspend fun applyDenseOrder(
        orderedIds: List<String>,
        localChapters: Map<String, ChapterEntity>,
        newOnes: MutableList<ChapterEntity>
    ) {
        val finalNumById = HashMap<String, Int>(orderedIds.size)
        orderedIds.forEachIndexed { idx, cid -> finalNumById[cid] = idx + 1 }
        for ((cid, finalNum) in finalNumById) {
            val lc = localChapters[cid] ?: continue
            if (lc.chapterNumber != finalNum) repository.updateChapterNumber(cid, finalNum)
        }
        for (i in newOnes.indices) {
            val finalNum = finalNumById[newOnes[i].id]
            if (finalNum != null && newOnes[i].chapterNumber != finalNum) {
                newOnes[i] = newOnes[i].copy(chapterNumber = finalNum)
            }
        }
    }

    private data class PositionResult(val remoteIsNewer: Boolean, val localNewer: Boolean)

    private suspend fun mergeReadingPosition(
        bookId: String,
        local: BookEntity,
        rb: JSONObject,
        counts: MergeCounts
    ): PositionResult {
        val remoteAt = rb.optLong("progressAt")
        val chapterId = rb.optString("lastReadChapterId")
        val remotePara = rb.optInt("para")
        val prevChapterId = progressPrefs.getString("progress_chapter_$bookId", null) ?: local.lastReadChapterId
        val prevPara = prevChapterId?.let { progressPrefs.getInt("progress_para_${bookId}_$it", 0) } ?: 0
        val localProgressAt = progressAt(bookId)
        val remoteIsNewer = remoteAt > localProgressAt

        if (remoteIsNewer && chapterId.isNotBlank()) {
            val fresh = repository.getBook(bookId) ?: local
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
                .putString("progress_chapter_$bookId", chapterId)
                .putInt("progress_para_${bookId}_$chapterId", remotePara)
                .putLong("progress_at_$bookId", remoteAt)
            if (progressPrefs.getString("active_reading_book_id", null) == bookId) {
                editor.putString("active_reading_chapter_id", chapterId)
                editor.putInt("active_reading_para_index", remotePara)
            }
            editor.apply()
            counts.positions++

            val moved = chapterId != prevChapterId || remotePara != prevPara
            val currentOffer = currentHandoff()
            if (moved && (currentOffer == null || remoteAt >= currentOffer.syncedAt)) {
                saveHandoff(
                    CloudSync.HandoffOffer(
                        bookId = bookId,
                        bookTitle = fresh.title.ifBlank { rb.optString("title") },
                        chapterId = chapterId,
                        chapterNumber = syncedChapterNum,
                        paragraphIndex = remotePara,
                        syncedAt = remoteAt
                    )
                )
            }
        }
        return PositionResult(remoteIsNewer = remoteIsNewer, localNewer = localProgressAt > remoteAt)
    }

    private suspend fun mergeBookGlossary(bookId: String, arr: JSONArray?): Boolean {
        if (arr == null) return false
        val existingByOrig = repository.getGlossary(bookId)
            .associateBy { it.originalText.trim().lowercase() }
            .toMutableMap()
        val remoteGlossKeys = HashSet<String>()
        val updatedTimestamps = JSONObject()
        var localNewer = false

        for (gIdx in 0 until arr.length()) {
            val go = arr.optJSONObject(gIdx) ?: continue
            val orig = go.optString("o").trim()
            val repl = go.optString("r").trim()
            if (orig.isEmpty()) continue
            val lower = orig.lowercase()
            remoteGlossKeys += lower
            val gKey = CloudSync.glossaryKey(bookId, orig)
            val remoteGlossAt = go.optLong("at", 0L)
            val liveDelAt = glossaryDeletedAt(bookId, orig)
            val liveUpdAt = glossaryUpdatedAt(bookId, orig)
            if (liveDelAt > 0L && liveDelAt >= remoteGlossAt) continue

            val cur = existingByOrig[lower]
            if (cur == null) {
                val entity = GlossaryEntity(bookId = bookId, originalText = orig, replacementText = repl)
                repository.insertGlossary(entity)
                existingByOrig[lower] = entity
                if (remoteGlossAt > liveUpdAt) updatedTimestamps.put(gKey, remoteGlossAt)
            } else if (cur.replacementText != repl && remoteGlossAt > liveUpdAt) {
                val updated = cur.copy(replacementText = repl)
                repository.insertGlossary(updated)
                existingByOrig[lower] = updated
                updatedTimestamps.put(gKey, remoteGlossAt)
            } else if (cur.replacementText != repl && liveUpdAt > remoteGlossAt) {
                localNewer = true
            }
        }
        if (existingByOrig.values.any { g ->
                val lower = g.originalText.trim().lowercase()
                lower !in remoteGlossKeys && run {
                    val d = glossaryDeletedAt(bookId, g.originalText)
                    !(d > 0L && d >= glossaryUpdatedAt(bookId, g.originalText))
                }
            }
        ) {
            localNewer = true
        }
        if (updatedTimestamps.length() > 0) mergeMapAtomic(CloudSync.KEY_GLOSSARY_UPDATED, updatedTimestamps)
        return localNewer
    }

    private fun mergeBookTtsPresets(bookId: String, ttsObj: JSONObject?, remoteIsNewer: Boolean) {
        if (ttsObj == null) return
        val ed = progressPrefs.edit()
        var changedTts = false
        if (ttsObj.has("speed") && (remoteIsNewer || !progressPrefs.contains("tts_speed_$bookId"))) {
            val sp = ttsObj.optDouble("speed", -1.0).toFloat()
            if (sp in 0.5f..3.0f) { ed.putFloat("tts_speed_$bookId", sp); changedTts = true }
        }
        if (ttsObj.has("pitch") && (remoteIsNewer || !progressPrefs.contains("tts_pitch_$bookId"))) {
            val pi = ttsObj.optDouble("pitch", -1.0).toFloat()
            if (pi in 0.5f..2.0f) { ed.putFloat("tts_pitch_$bookId", pi); changedTts = true }
        }
        val vo = ttsObj.optString("voice").trim()
        if (vo.isNotEmpty() && (remoteIsNewer || !progressPrefs.contains("tts_voice_$bookId"))) {
            ed.putString("tts_voice_$bookId", vo); changedTts = true
        }
        if (changedTts) ed.apply()
    }

    private suspend fun sweepLiveChapterAndGlossaryState() {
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
            val batchUnread = ArrayList<String>()
            for (cid in finalUnread.keys()) {
                val unreadAt = finalUnread.optLong(cid, 0L)
                if (unreadAt <= 0L) continue
                val ch = repository.getChapter(cid) ?: continue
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
    }

    private suspend fun mergePronunciationAndTextRules(remote: JSONObject) {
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
                val deletedAt = textRuleDeletedAt(bid, find, replace, regex)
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

    private suspend fun mergeAudioQueue(remote: JSONObject) {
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

    private suspend fun mergeBookmarks(remote: JSONObject) {
        mergeMapAtomic(CloudSync.KEY_DELETED_BOOKMARKS, remote.optJSONObject("deletedBookmarks"))
        val liveDelBm = readMap(CloudSync.KEY_DELETED_BOOKMARKS)
        for (localBm in repository.getAllBookmarks()) {
            val deletedAt = liveDelBm.optLong(localBm.id, 0L)
            if (deletedAt > 0L && deletedAt >= localBm.timestamp) repository.deleteBookmark(localBm.id)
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
        if (extraLegacyDeletes.length() > 0) mergeMapAtomic(CloudSync.KEY_DELETED_BOOKMARKS, extraLegacyDeletes)

        val postBmDeletes = readMap(CloudSync.KEY_DELETED_BOOKMARKS)
        if (postBmDeletes.length() > 0) {
            for (localBm in repository.getAllBookmarks()) {
                val delAt = postBmDeletes.optLong(localBm.id, 0L)
                if (delAt > 0L && delAt >= localBm.timestamp) repository.deleteBookmark(localBm.id)
            }
        }
    }

    companion object {
        private val PLAIN_CHAPTER_TITLE = Regex("""(?:(?:chapter|chap|ch|c|episode|ep)\b?)?[\s.#:_-]*\d+(?:\.\d+)?[\s.:-]*""", RegexOption.IGNORE_CASE)

        /** "Chapter 12", "Ch. 12", "12": a title that only repeats the chapter's number. */
        internal fun isPlainChapterTitle(title: String): Boolean =
            title.isBlank() || PLAIN_CHAPTER_TITLE.matches(title.trim())
    }
}
