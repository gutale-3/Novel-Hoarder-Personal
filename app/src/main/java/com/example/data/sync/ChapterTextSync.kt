package com.example.data.sync

import android.content.SharedPreferences
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.util.ContentHash
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Manifest + index-based, resumable chapter text sync kept cleanly separate from novel metadata (`book_*.json`).
 *
 * Layout on the sync store (all keys start with `text_` so the server treats them as text storage):
 *   - `text_manifest.json`: tiny single-file map of `bookId -> indexStamp` (~2 KB for 40 novels,
 *     ~15 KB for 300 novels). Idle sync reads ONLY this one file (1 HTTP GET, ~2 KB).
 *   - `text_idx_<bookHash16>.json`: per-book index mapping each uploaded chapter to its bundle
 *     number, `"hash/codePointLen"` signature, `downloadedAt`, and optional manual `editedAt`.
 *   - `text_b_<bookHash16>_<b>.json`: bundle `b` holding up to [TEXT_PER_BUCKET] chapters.
 *
 * Key guarantees:
 *   1. Low data usage: idle syncs download only `text_manifest.json` (1 GET) and skip every unchanged book.
 *   2. Big-library & rate-limit resilient: flushes `text_manifest.json` + local sync state every
 *      [MANIFEST_FLUSH_INTERVAL] books so an interrupted or 429 rate-limited run resumes cleanly.
 *   3. Non-overlapping bundles & Space Saver safety: a phone never overwrites a bundle created by
 *      another phone, and tracks recently uploaded bundles (`trecent_*`) so even if two phones
 *      overlap AND immediately run Space Saver, any clobbered index entry is healed directly from
 *      the untouched bundle on the server with zero data loss.
 *   4. Manual edits beat fresh scrapes: `(editedAt, downloadedAt, sig)` ordering guarantees user edits
 *      are never overwritten by a later raw website download from another phone.
 *   5. Self-healing compaction & deferred orphan GC: fragmented small bundles compact back into
 *      tidy bundles and superseded bundles are deleted after [settleDelayMs] once unreferenced.
 */
internal class ChapterTextSync(
    internal val repository: NovelRepository,
    internal val syncPrefs: SharedPreferences,
    internal val spaceSavedTimestamp: (String) -> Long,
    internal val clearSpaceSaved: (Collection<String>) -> Unit,
    internal val editedTimestamp: (String) -> Long,
    internal val recordEdited: (String, Long) -> Unit,
    internal val setStatus: (Boolean, String) -> Unit,
    internal val isCancelled: () -> Boolean,
    internal val now: () -> Long = System::currentTimeMillis,
    internal val settleDelayMs: Long = SETTLE_DELAY_MS
) {
    interface TextStore {
        val id: String
        val supportsDelete: Boolean get() = false
        fun read(name: String): JSONObject?
        fun write(name: String, text: String)
        /** Deletes a single obsolete bundle file when supported by the server. */
        fun delete(name: String): Boolean = false
        /** Optional one-time cleanup of orphaned pre-118 `text_<hash16>_<n>_<i>.json` bundles. Returns >=0 when complete, -1 if unsupported. */
        fun deleteLegacyTextFiles(): Int = -1
    }

    internal data class BundleMeta(var stamp: String, var count: Int)
    internal data class ChapterMeta(val bundle: Int, val sig: String, val at: Long, val editedAt: Long)
    internal data class BookSyncState(val idxStamp: String, val localStamp: String)

    /** True when something looked out of date or has a deferred cleanup and should be rechecked after [settleDelayMs]. */
    var recheckNeeded = false
        internal set

    suspend fun syncAll(store: TextStore, books: List<BookEntity>): Int {
        val rawManifest = store.read(MANIFEST_NAME)
        var manifestExisted = rawManifest != null
        val manifestAtStart = manifestExisted
        val manifestBooks = parseManifest(rawManifest)

        // Index stamps this run has to publish ("" = the index is gone, drop the entry).
        val myStamps = LinkedHashMap<String, String>()
        var manifestDirty = false
        val pendingStates = LinkedHashMap<String, BookSyncState>()

        fun flushManifestAndStates() {
            if (manifestDirty) {
                // Another phone may have saved its own entries since we read the file: keep them.
                val latest = store.read(MANIFEST_NAME)?.let { parseManifest(it) }
                if (latest != null) {
                    manifestBooks.clear()
                    manifestBooks.putAll(latest)
                }
                for ((bid, st) in myStamps) {
                    if (st.isEmpty()) manifestBooks.remove(bid) else manifestBooks[bid] = st
                }
                if (latest == null || latest != manifestBooks) {
                    val bObj = JSONObject()
                    for ((bid, st) in manifestBooks) bObj.put(bid, st)
                    store.write(MANIFEST_NAME, JSONObject().put("v", 2).put("books", bObj).toString())
                }
                myStamps.clear()
                manifestDirty = false
                manifestExisted = true
            }
            if (pendingStates.isNotEmpty()) {
                val ed = syncPrefs.edit()
                for ((bid, st) in pendingStates) putBookState(ed, store.id, bid, st)
                ed.apply()
                pendingStates.clear()
            }
        }

        var filled = 0
        var syncedBooks = 0
        var booksTouchedSinceFlush = 0
        try {
            books.forEachIndexed { bi, book ->
                if (isCancelled()) return filled
                val initialRows = repository.getChapterSyncRows(book.id)
                val initialLocalStamp = computeLocalBookStamp(initialRows)
                val remoteIdxStamp = manifestBooks[book.id].orEmpty()
                val savedState = readBookState(store.id, book.id)

                // If nobody changed this book's index since we retired obsolete bundles, delete settled orphans now.
                if (manifestExisted && remoteIdxStamp == savedState.idxStamp) {
                    if (cleanupDueOrphans(store, book.id)) recheckNeeded = true
                }

                // Fast-path skip: 0 HTTP requests if neither the cloud index nor local chapter state changed!
                if (manifestExisted && remoteIdxStamp == savedState.idxStamp && initialLocalStamp == savedState.localStamp) {
                    syncedBooks++
                    return@forEachIndexed
                }

                val hasLocalText = initialRows.any { !it.hash.endsWith("/0") }
                val hasPendingBlank = initialRows.any { it.hash.endsWith("/0") && spaceSavedTimestamp(it.id) == 0L }
                val hadLegacyPull = syncPrefs.contains(pullKey(store.id, book.id)) || syncPrefs.contains(oldPullKey(store.id, book.id))
                // Nothing on cloud (according to manifest), nothing local to upload, and no un-probed blank chapters waiting.
                if (remoteIdxStamp.isEmpty() && !hasLocalText && !hasPendingBlank && (manifestExisted || !hadLegacyPull)) {
                    if (savedState.idxStamp.isNotEmpty() || savedState.localStamp != initialLocalStamp) {
                        saveBookState(store.id, book.id, BookSyncState("", initialLocalStamp))
                    }
                    syncedBooks++
                    return@forEachIndexed
                }

                setStatus(true, "Copying chapters: novel ${bi + 1} of ${books.size} (${book.title.take(40)})")
                val result = syncBook(store, book, initialRows, remoteIdxStamp, manifestAtStart)
                filled += result.filled
                if (!result.completed) recheckNeeded = true

                if (result.finalIdxStamp != null && result.finalIdxStamp != remoteIdxStamp) {
                    myStamps[book.id] = result.finalIdxStamp
                    manifestDirty = true
                }
                if (result.completed) {
                    val finalState = BookSyncState(result.finalIdxStamp.orEmpty(), result.finalLocalStamp)
                    if (manifestDirty) {
                        pendingStates[book.id] = finalState
                    } else {
                        saveBookState(store.id, book.id, finalState)
                    }
                    syncedBooks++
                    booksTouchedSinceFlush++
                    if (manifestDirty && booksTouchedSinceFlush >= MANIFEST_FLUSH_INTERVAL) {
                        flushManifestAndStates()
                        booksTouchedSinceFlush = 0
                    }
                }
            }
            flushManifestAndStates()
        } catch (e: CloudStore.RateLimitException) {
            setStatus(false, "Paused by server rate limit after $syncedBooks of ${books.size} novels — will resume automatically")
            throw e
        } finally {
            if (manifestDirty) {
                runCatching { flushManifestAndStates() }
            }
        }

        // One-time cleanup of orphaned pre-118 `text_<hash16>_<n>_<i>.json` bundles ONLY after a full
        // clean v2 sync confirms `text_manifest.json` exists with migrated books on the server.
        if (!isCancelled() && manifestExisted && manifestBooks.isNotEmpty() && !syncPrefs.getBoolean(legacyCleanedKey(store.id), false)) {
            val cleaned = runCatching { store.deleteLegacyTextFiles() }.getOrDefault(-1)
            if (cleaned >= 0) {
                syncPrefs.edit().putBoolean(legacyCleanedKey(store.id), true).apply()
            }
        }
        return filled
    }

    private data class BookSyncResult(
        val filled: Int,
        /** Stamp of the index now on the store, or null while it can't be trusted yet (leave the manifest alone). */
        val finalIdxStamp: String?,
        val finalLocalStamp: String,
        val completed: Boolean
    )

    private suspend fun syncBook(
        store: TextStore,
        book: BookEntity,
        initialRows: List<ChapterEntity>,
        knownRemoteIdxStamp: String,
        manifestExisted: Boolean
    ): BookSyncResult {
        val idxName = indexFileName(book.id)
        val rawIdx = store.read(idxName)

        var nextBundle = rawIdx?.optInt("nextBundle", 0) ?: 0
        val bundles = LinkedHashMap<Int, BundleMeta>()
        val chapters = LinkedHashMap<String, ChapterMeta>()

        rawIdx?.optJSONObject("bundles")?.let { bObj ->
            for (k in bObj.keys()) {
                val bId = k.toIntOrNull() ?: continue
                val entry = bObj.optJSONObject(k) ?: continue
                bundles[bId] = BundleMeta(entry.optString("s"), entry.optInt("n", 0))
                if (bId >= nextBundle) nextBundle = bId + 1
            }
        }
        rawIdx?.optJSONObject("chapters")?.let { cObj ->
            for (cid in cObj.keys()) {
                val entry = cObj.optJSONObject(cid) ?: continue
                val bId = entry.optInt("b", -1)
                val sig = entry.optString("h")
                if (bId >= 0 && sig.isNotEmpty() && !sig.endsWith("/0")) {
                    chapters[cid] = ChapterMeta(bId, sig, entry.optLong("a", 0L), entry.optLong("e", 0L))
                    if (bId >= nextBundle) nextBundle = bId + 1
                }
            }
        }

        // Fingerprint the file as stored, not our normalised view of it: it must equal the writer's stamp.
        var currentIdxStamp = rawIdx?.let { ContentHash.of(it.toString()) }.orEmpty()
        val unpubExpected = "$knownRemoteIdxStamp|$currentIdxStamp"
        // Only trust our own unpublished stamp when the manifest is STILL at the same base stamp we wrote from —
        // never when another phone has already advanced text_manifest.json to a newer stamp!
        val matchesOwnUnpublished = currentIdxStamp.isNotEmpty() &&
            syncPrefs.getString(unpublishedKey(store.id, book.id), null) == unpubExpected
        val indexTrusted = !manifestExisted || currentIdxStamp == knownRemoteIdxStamp ||
            matchesOwnUnpublished ||
            hasSettled(store.id, book.id, "idx", "$knownRemoteIdxStamp|$currentIdxStamp")
        if (indexTrusted) clearWait(store.id, book.id, "idx")
        var allResolved = indexTrusted
        fun result(filled: Int, rows: List<ChapterEntity>, completed: Boolean) = BookSyncResult(
            filled, if (indexTrusted) currentIdxStamp else null, computeLocalBookStamp(rows), completed && allResolved
        )

        if (bundles.isEmpty() && initialRows.none { !it.hash.endsWith("/0") } && readRecentUploads(store.id, book.id).length() == 0) {
            return result(0, initialRows, completed = true)
        }

        val pulled = readPullRecord(store.id, book.id)
        val ownedBundles = readJsonPref(ownedKey(store.id, book.id))
        val recentUploads = readJsonPref(recentKey(store.id, book.id))
        val localById = initialRows.associateBy { it.id }
        var filled = 0
        var localMutated = false
        var indexDirty = false
        var sawStaleBundle = false
        val writtenBundles = LinkedHashMap<Int, String>()
        // Written bundles that also hold another phone's chapters this phone hasn't received yet.
        val notFullyReceived = HashSet<Int>()

        fun commitIndex() {
            if (!indexDirty) return
            // Drop any bundle entry that no longer has any chapters pointing to it and schedule it for deferred GC.
            val activeBundles = chapters.values.mapTo(HashSet()) { it.bundle }
            val retired = bundles.keys.filter { it !in activeBundles }
            for (oldId in retired) {
                bundles.remove(oldId)
                ownedBundles.remove(oldId.toString())
                pulled.remove(oldId.toString())
                recordOrphanBundle(store.id, book.id, oldId)
            }
            val serialized = serializeIndex(nextBundle, bundles, chapters).toString()
            store.write(idxName, serialized)
            currentIdxStamp = ContentHash.of(serialized)
            // Mark pulled so this phone does not re-download what it just uploaded.
            for ((bId, stamp) in writtenBundles) {
                if (bId in notFullyReceived) pulled.remove(bId.toString()) else pulled.put(bId.toString(), stamp)
            }
            writtenBundles.clear()
            syncPrefs.edit()
                .putString(pullKey(store.id, book.id), pulled.toString())
                .putString(ownedKey(store.id, book.id), ownedBundles.toString())
                .putString(unpublishedKey(store.id, book.id), "$knownRemoteIdxStamp|$currentIdxStamp")
                .apply()
            indexDirty = false
        }

        // ---------------- 1. DOWNLOAD bundles we haven't pulled yet ----------------
        if (bundles.isNotEmpty()) {
            val chaptersByBundle = chapters.entries.groupBy { it.value.bundle }
            for ((bId, bMeta) in bundles.toMap()) {
                if (isCancelled()) return result(filled, repository.getChapterSyncRows(book.id), completed = false)
                if (bMeta.stamp.isEmpty() || pulled.optString(bId.toString()) == bMeta.stamp) continue

                val bundleChapters = chaptersByBundle[bId].orEmpty()
                val allPresentLocally = bundleChapters.all { (cid, _) -> localById.containsKey(cid) }
                val needed = bundleChapters.filter { (cid, cMeta) ->
                    val lr = localById[cid] ?: return@filter false
                    val savedAt = spaceSavedTimestamp(cid)
                    val remoteEffectiveAt = maxOf(cMeta.at, cMeta.editedAt)
                    if (lr.contentLength == 0 && savedAt > 0L && remoteEffectiveAt <= savedAt) return@filter false
                    lr.contentLength == 0 || (
                        lr.hash != cMeta.sig && isFirstPreferred(
                            cMeta.editedAt, cMeta.at, cMeta.sig,
                            editedTimestamp(cid), lr.downloadedAt, lr.hash
                        )
                    )
                }
                if (needed.isEmpty()) {
                    if (allPresentLocally) {
                        pulled.put(bId.toString(), bMeta.stamp)
                        savePullRecord(store.id, book.id, pulled)
                    }
                    continue
                }

                val list = readBundle(store, book.id, bId)
                val actualStamp = bucketStamp(list.map { it.getString("id") to it.optString("h") })
                val exactMatch = actualStamp == bMeta.stamp

                val clearedSpaceSaved = ArrayList<String>()
                for (o in list) {
                    val cid = o.getString("id")
                    val local = repository.getChapter(cid) ?: continue
                    if (local.isDeleted) continue
                    val content = o.getString("c")
                    if (content.isBlank()) continue
                    val at = o.optLong("at")
                    val remoteEditedAt = o.optLong("e", 0L)
                    val remoteHash = o.optString("hash")
                    val exactLen = content.codePointCount(0, content.length)
                    val savedAt = spaceSavedTimestamp(cid)
                    if (local.content.isBlank() && savedAt > 0L && maxOf(at, remoteEditedAt) <= savedAt) continue

                    val remoteSig = o.optString("h")
                    val localSig = "${local.hash}/${local.contentLength}"
                    val localEditedAt = editedTimestamp(cid)
                    val remotePreferred = isFirstPreferred(
                        remoteEditedAt, at, remoteSig,
                        localEditedAt, local.downloadedAt, localSig
                    )
                    if (local.content.isBlank() || (remotePreferred && local.content != content)) {
                        withContext(NovelRepository.SuppressSyncTracking) {
                            repository.setChapterText(local.id, content, remoteHash, at)
                        }
                        if (remoteEditedAt > localEditedAt) recordEdited(local.id, remoteEditedAt)
                        if (savedAt > 0L) clearedSpaceSaved += local.id
                        filled++
                        localMutated = true
                    } else if (local.content == content) {
                        if (remoteEditedAt > localEditedAt) {
                            recordEdited(local.id, remoteEditedAt)
                            localMutated = true
                        }
                        if (local.contentLength != exactLen || (remoteHash.isNotEmpty() && local.hash != remoteHash)) {
                            withContext(NovelRepository.SuppressSyncTracking) {
                                repository.setChapterText(local.id, content, remoteHash.ifEmpty { local.hash }, maxOf(local.downloadedAt, at))
                            }
                            localMutated = true
                        }
                    }
                }
                if (clearedSpaceSaved.isNotEmpty()) clearSpaceSaved(clearedSpaceSaved)

                // The index lists a version of a chapter we need that this bundle doesn't hold.
                val bySig = list.associate { it.getString("id") to it.optString("h") }
                if (needed.any { (cid, cMeta) -> bySig[cid] != cMeta.sig }) {
                    sawStaleBundle = true
                    if (!indexTrusted || !hasSettled(store.id, book.id, "b$bId", "${bMeta.stamp}|$actualStamp")) {
                        allResolved = false
                        continue
                    }
                    clearWait(store.id, book.id, "b$bId")
                    for ((cid, _) in bundleChapters) chapters.remove(cid)
                    for (o in list) {
                        val cid = o.getString("id")
                        if (cid !in chapters && o.optString("c").isNotBlank()) {
                            chapters[cid] = ChapterMeta(bId, o.optString("h"), o.optLong("at", 0L), o.optLong("e", 0L))
                        }
                    }
                    if (list.isEmpty()) bundles.remove(bId) else bundles[bId] = BundleMeta(actualStamp, list.size)
                    writtenBundles[bId] = actualStamp
                    if (list.any { it.getString("id") !in localById }) notFullyReceived += bId
                    indexDirty = true
                    continue
                }
                if (exactMatch && allPresentLocally) {
                    pulled.put(bId.toString(), bMeta.stamp)
                    savePullRecord(store.id, book.id, pulled)
                }
            }
        }

        // ---------------- 2. RECOVER clobbered own bundles (Space Saver safe!) ----------------
        // Never write on top of an index that may be an old copy: that would drop the other phone's chapters.
        if (!indexTrusted) return result(filled, repository.getChapterSyncRows(book.id), completed = false)

        // If another phone's concurrent text_idx write overwrote our previous index commit, our own
        // bundles are still untouched on the server — re-merge their chapters even if Space Saver
        // already cleared them locally on this phone!
        var recentChanged = false
        val recentBundleKeys = recentUploads.keys().asSequence().toList()
        for (bIdStr in recentBundleKeys) {
            val bId = bIdStr.toIntOrNull() ?: continue
            val chMap = recentUploads.optJSONObject(bIdStr) ?: continue
            var needsRecovery = false
            for (cid in chMap.keys()) {
                val rec = chMap.optJSONObject(cid) ?: continue
                val recSig = rec.optString("h")
                val recAt = rec.optLong("a", 0L)
                val recEdit = rec.optLong("e", 0L)
                val inIdx = chapters[cid]
                if (inIdx == null || (inIdx.sig != recSig && isFirstPreferred(recEdit, recAt, recSig, inIdx.editedAt, inIdx.at, inIdx.sig))) {
                    needsRecovery = true
                    break
                }
            }
            if (!needsRecovery) {
                // Every chapter from this bundle is already safely reflected in the trusted server index.
                recentUploads.remove(bIdStr)
                recentChanged = true
                continue
            }
            val stored = readBundle(store, book.id, bId)
            if (stored.isEmpty()) {
                recentUploads.remove(bIdStr)
                recentChanged = true
                continue
            }
            var mergedAny = false
            for (o in stored) {
                val cid = o.getString("id")
                val sig = o.optString("h")
                val at = o.optLong("at", 0L)
                val editAt = o.optLong("e", 0L)
                if (o.optString("c").isBlank() || sig.isEmpty()) continue
                val inIdx = chapters[cid]
                if (inIdx == null || (inIdx.sig != sig && isFirstPreferred(editAt, at, sig, inIdx.editedAt, inIdx.at, inIdx.sig))) {
                    chapters[cid] = ChapterMeta(bId, sig, at, editAt)
                    mergedAny = true
                }
            }
            if (mergedAny) {
                val stamp = bucketStamp(stored.map { it.getString("id") to it.optString("h") })
                bundles[bId] = BundleMeta(stamp, stored.size)
                if (bId >= nextBundle) nextBundle = bId + 1
                writtenBundles[bId] = stamp
                if (stored.any { it.getString("id") !in localById }) notFullyReceived += bId
                indexDirty = true
            }
        }
        if (recentChanged) saveJsonPref(recentKey(store.id, book.id), recentUploads)

        // Ensure any still-referenced bundle is never deleted as an orphan.
        clearLiveBundlesFromOrphans(store.id, book.id, bundles.keys)

        // ---------------- 3. UPLOAD local chapters missing from or preferred over index ----------------
        val freshRows = if (localMutated) repository.getChapterSyncRows(book.id) else initialRows
        val toUpload = freshRows.filter { r ->
            if (r.hash.endsWith("/0")) return@filter false
            val existing = chapters[r.id]
            val localEdit = editedTimestamp(r.id)
            when {
                existing == null -> true
                r.hash == existing.sig && localEdit <= existing.editedAt -> false
                else -> isFirstPreferred(localEdit, r.downloadedAt, r.hash, existing.editedAt, existing.at, existing.sig)
            }
        }
        if (toUpload.isEmpty()) {
            // Compact fragmented small bundles once converged so stale reads / small edits never leak keys.
            if (!sawStaleBundle && !indexDirty && store.supportsDelete) {
                if (compactSmallBundles(store, book.id, bundles, chapters, ownedBundles, writtenBundles, notFullyReceived, localById)) {
                    indexDirty = true
                }
            }
            commitIndex()
            if (cleanupDueOrphans(store, book.id)) recheckNeeded = true
            return result(filled, freshRows, completed = true)
        }

        // Assign each chapter to a bundle OWNED by THIS phone (or a fresh random bundle ID).
        // Never overwrite a bundle created by another phone: concurrent PUTs can never clobber each other!
        val dirtyByBundle = LinkedHashMap<Int, MutableList<String>>()
        val plannedCounts = HashMap<Int, Int>().apply {
            for ((bId, meta) in bundles) put(bId, meta.count)
        }
        var openOwnedBundle: Int? = bundles.keys.sorted().lastOrNull { bId ->
            ownedBundles.optString(bId.toString()).isNotEmpty() && (plannedCounts[bId] ?: 0) < TEXT_PER_BUCKET
        }

        for (r in toUpload) {
            val existing = chapters[r.id]
            val canReuseExisting = existing != null && ownedBundles.optString(existing.bundle.toString()).isNotEmpty()
            val targetBundle = if (canReuseExisting) {
                existing!!.bundle
            } else {
                val cur = openOwnedBundle
                if (cur != null && (plannedCounts[cur] ?: 0) < TEXT_PER_BUCKET) {
                    plannedCounts[cur] = (plannedCounts[cur] ?: 0) + 1
                    cur
                } else {
                    val created = newBundleId(bundles.keys + plannedCounts.keys)
                    plannedCounts[created] = 1
                    openOwnedBundle = created
                    created
                }
            }
            dirtyByBundle.getOrPut(targetBundle) { ArrayList() }.add(r.id)
        }

        // Write one bundle at a time, saving the index every few bundles so an interrupted copy resumes
        // without rewriting the index file more often than the store accepts (one write a second per file).
        var lastCommitAt = now()
        try {
            for ((plannedId, dirtyIds) in dirtyByBundle) {
                if (isCancelled()) break
                var bId = plannedId
                val mergedItems = LinkedHashMap<String, JSONObject>()
                var hadAllBefore = false

                // Preserve all previously uploaded chapters in this owned bundle (including any freed by Space Saver).
                if (bundles.containsKey(bId)) {
                    val stored = readBundle(store, book.id, bId)
                    for (obj in stored) {
                        if (obj.optString("c").isNotBlank()) mergedItems[obj.getString("id")] = obj
                    }
                    val actualStoredStamp = bucketStamp(stored.map { it.getString("id") to it.optString("h") })
                    val expectedOwnedStamp = ownedBundles.optString(bId.toString())
                    hadAllBefore = pulled.optString(bId.toString()) == actualStoredStamp
                    val holdsEverythingListed = chapters.all { (cid, meta) ->
                        meta.bundle != bId || mergedItems[cid]?.optString("h") == meta.sig
                    }
                    if (!holdsEverythingListed || (expectedOwnedStamp.isNotEmpty() && actualStoredStamp != expectedOwnedStamp)) {
                        // Old copy, or unexpected content: leave it untouched and use a fresh bundle of our own.
                        mergedItems.clear()
                        hadAllBefore = false
                        bId = newBundleId(bundles.keys + dirtyByBundle.keys)
                    }
                }

                // Overlay this phone's newer / manually-edited / new chapters.
                val uploadedMeta = JSONObject()
                for (cid in dirtyIds) {
                    val full = repository.getChapter(cid) ?: continue
                    if (full.isDeleted || full.content.isBlank()) continue
                    val exactLen = full.content.codePointCount(0, full.content.length)
                    if (full.contentLength != exactLen) {
                        withContext(NovelRepository.SuppressSyncTracking) {
                            repository.setChapterText(full.id, full.content, full.hash, full.downloadedAt)
                        }
                        localMutated = true
                    }
                    val editAt = editedTimestamp(full.id)
                    val sig = "${full.hash}/$exactLen"
                    val obj = JSONObject()
                        .put("id", full.id)
                        .put("c", full.content)
                        .put("hash", full.hash)
                        .put("h", sig)
                        .put("at", full.downloadedAt)
                    if (editAt > 0L) obj.put("e", editAt)
                    mergedItems[cid] = obj
                    uploadedMeta.put(cid, JSONObject().put("h", sig).put("a", full.downloadedAt).put("e", editAt))
                }
                if (mergedItems.isEmpty()) continue

                // Bundle first, index afterwards: the index never lists a chapter that isn't stored yet.
                val outArr = JSONArray()
                for (obj in mergedItems.values) outArr.put(obj)
                store.write(bundleFileName(book.id, bId), JSONObject().put("chapters", outArr).toString())

                for ((cid, obj) in mergedItems) {
                    // A chapter that has since moved to another bundle keeps its place there.
                    if (cid !in dirtyIds && chapters[cid].let { it != null && it.bundle != bId }) continue
                    chapters[cid] = ChapterMeta(bId, obj.optString("h"), obj.optLong("at", 0L), obj.optLong("e", 0L))
                }
                val newStamp = bucketStamp(mergedItems.map { (cid, obj) -> cid to obj.optString("h") })
                if (!hadAllBefore && mergedItems.keys.any { it !in dirtyIds }) notFullyReceived += bId else notFullyReceived -= bId
                bundles[bId] = BundleMeta(newStamp, mergedItems.size)
                if (bId >= nextBundle) nextBundle = bId + 1
                ownedBundles.put(bId.toString(), newStamp)
                writtenBundles[bId] = newStamp
                // Record in recentUploads so even if another phone overwrites text_idx AND Space Saver
                // cleans these chapters locally, the next sync heals text_idx right from this bundle!
                if (uploadedMeta.length() > 0) {
                    val existingRec = recentUploads.optJSONObject(bId.toString()) ?: JSONObject()
                    for (k in uploadedMeta.keys()) existingRec.put(k, uploadedMeta.getJSONObject(k))
                    recentUploads.put(bId.toString(), existingRec)
                    saveJsonPref(recentKey(store.id, book.id), recentUploads)
                }
                indexDirty = true
                if (writtenBundles.size >= INDEX_COMMIT_BUNDLES || now() - lastCommitAt >= INDEX_COMMIT_MS) {
                    commitIndex()
                    lastCommitAt = now()
                }
            }
        } catch (e: Exception) {
            runCatching { commitIndex() }.onFailure { e.addSuppressed(it) }
            throw e
        }
        commitIndex()

        val finalRows = if (localMutated) repository.getChapterSyncRows(book.id) else freshRows
        return result(filled, finalRows, completed = !isCancelled())
    }

    /**
     * Merges fragmented small bundles (whose combined live chapter count fits in one bundle)
     * into a single clean bundle, scheduling the replaced bundle files for deferred deletion.
     */
    companion object {
        internal const val TEXT_PER_BUCKET = 50
        private const val MANIFEST_FLUSH_INTERVAL = 10
        private const val INDEX_COMMIT_BUNDLES = 5
        private const val INDEX_COMMIT_MS = 10_000L

        /** Cloudflare KV can serve a copy up to about a minute old; well past that, a mismatch is real. */
        const val SETTLE_DELAY_MS = 3 * 60_000L
        const val MANIFEST_NAME = "text_manifest.json"

        /**
         * Precedence order for chapter text:
         *   1. Higher manual [editA] always wins (a user edit beats any later unedited scrape).
         *   2. Higher [atA] (`downloadedAt`) wins when edit timestamps match.
         *   3. Lexicographically greater `"hash/len"` breaks same-millisecond ties deterministically.
         */
        internal fun isFirstPreferred(
            editA: Long, atA: Long, sigA: String,
            editB: Long, atB: Long, sigB: String
        ): Boolean = when {
            editA != editB -> editA > editB
            atA != atB -> atA > atB
            else -> sigA > sigB
        }

        fun indexFileName(bookId: String): String =
            "text_idx_" + ContentHash.of(bookId).take(16) + ".json"

        fun bundleFileName(bookId: String, bundleIndex: Int): String =
            "text_b_" + ContentHash.of(bookId).take(16) + "_$bundleIndex.json"

        fun bucketStamp(rows: List<Pair<String, String>>): String =
            if (rows.isEmpty()) "" else ContentHash.of(rows.sortedBy { it.first }.joinToString("\n") { "${it.first}:${it.second}" })
    }
}
