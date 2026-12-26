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
 *   - `text_idx_<bookHash16>.json`: per-book index mapping each uploaded chapter to its permanent
 *     bundle number, `"hash/codePointLen"` signature, `downloadedAt`, and optional manual `editedAt`.
 *   - `text_b_<bookHash16>_<b>.json`: bundle `b` holding up to [TEXT_PER_BUCKET] chapters.
 *
 * Key guarantees:
 *   1. Low data usage: idle syncs download only `text_manifest.json` (1 GET) and skip every unchanged book.
 *   2. Big-library & rate-limit resilient: flushes `text_manifest.json` + local sync state every
 *      [MANIFEST_FLUSH_INTERVAL] books so an interrupted or 429 rate-limited run resumes from the next
 *      unsynced novel with 0 requests for already-synced ones.
 *   3. Permanent bundle assignment & Space Saver safety: growing 40 -> 60 appends new bundles without
 *      reshuffling old ones, and `text_idx` only lists chapters actually written inside each bundle.
 *   4. Manual edits beat fresh scrapes: `(editedAt, downloadedAt, sig)` ordering guarantees user edits
 *      are never overwritten by a later raw website download from another phone.
 *   5. Tiny local prefs: one ~100-byte `tstate2_*` entry per book (independent of chapter count).
 *   6. Two phones may sync at the same moment, and the store may briefly serve an old copy of a file.
 *      `text_manifest.json` is therefore re-read and merged right before it is saved, and every index
 *      that is read is fingerprinted and compared with the manifest. A mismatch that persists for
 *      [settleDelayMs] is a lost update, not a slow store: the manifest (or an index listing chapters
 *      its bundle doesn't hold) is then corrected, so the other phone notices and catches up.
 */
internal class ChapterTextSync(
    private val repository: NovelRepository,
    private val syncPrefs: SharedPreferences,
    private val spaceSavedTimestamp: (String) -> Long,
    private val clearSpaceSaved: (Collection<String>) -> Unit,
    private val editedTimestamp: (String) -> Long,
    private val recordEdited: (String, Long) -> Unit,
    private val setStatus: (Boolean, String) -> Unit,
    private val isCancelled: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val settleDelayMs: Long = SETTLE_DELAY_MS
) {
    interface TextStore {
        val id: String
        fun read(name: String): JSONObject?
        fun write(name: String, text: String)
        /** Optional one-time cleanup of orphaned pre-118 `text_<hash16>_<n>_<i>.json` bundles. Returns >=0 when complete, -1 if unsupported. */
        fun deleteLegacyTextFiles(): Int = -1
    }

    private data class BundleMeta(var stamp: String, var count: Int)
    private data class ChapterMeta(val bundle: Int, val sig: String, val at: Long, val editedAt: Long)
    private data class BookSyncState(val idxStamp: String, val localStamp: String)

    /** True when something looked out of date and has to be looked at again after [settleDelayMs]. */
    var recheckNeeded = false
        private set

    suspend fun syncAll(store: TextStore, books: List<BookEntity>): Int {
        val rawManifest = store.read(MANIFEST_NAME)
        var manifestExisted = rawManifest != null
        // Whether books missing from the manifest were possibly dropped from it (false on the first v2 sync).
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

                // Fast-path skip: 0 HTTP requests if neither the cloud index nor local chapter state changed!
                if (manifestExisted && remoteIdxStamp == savedState.idxStamp && initialLocalStamp == savedState.localStamp) {
                    syncedBooks++
                    return@forEachIndexed
                }

                val hasLocalText = initialRows.any { !it.hash.endsWith("/0") }
                val hadLegacyPull = syncPrefs.contains(pullKey(store.id, book.id)) || syncPrefs.contains(oldPullKey(store.id, book.id))
                // Nothing on cloud (according to manifest, or fresh pre-manifest space) and nothing local to upload.
                if (remoteIdxStamp.isEmpty() && !hasLocalText && (manifestExisted || !hadLegacyPull)) {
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
                        // Defer saving tstate until text_manifest.json is persisted on the server so an
                        // aborted run never skips recording this book into text_manifest.json on retry.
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
        // Always look, even when the manifest doesn't list the book: its entry may have been lost, and
        // starting a new index would then overwrite the other phone's.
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
        val indexTrusted = !manifestExisted || currentIdxStamp == knownRemoteIdxStamp ||
            // Our own write whose manifest entry never got saved (interrupted run).
            (currentIdxStamp.isNotEmpty() && currentIdxStamp == syncPrefs.getString(unpublishedKey(store.id, book.id), null)) ||
            hasSettled(store.id, book.id, "idx", "$knownRemoteIdxStamp|$currentIdxStamp")
        if (indexTrusted) clearWait(store.id, book.id, "idx")
        var allResolved = indexTrusted
        fun result(filled: Int, rows: List<ChapterEntity>, completed: Boolean) = BookSyncResult(
            filled, if (indexTrusted) currentIdxStamp else null, computeLocalBookStamp(rows), completed && allResolved
        )

        if (bundles.isEmpty() && initialRows.none { !it.hash.endsWith("/0") }) {
            return result(0, initialRows, completed = true)
        }

        val pulled = readPullRecord(store.id, book.id)
        val localById = initialRows.associateBy { it.id }
        var filled = 0
        var localMutated = false
        var indexDirty = false
        val writtenBundles = LinkedHashMap<Int, String>()
        // Written bundles that also hold another phone's chapters this phone hasn't received yet.
        val notFullyReceived = HashSet<Int>()

        fun commitIndex() {
            if (!indexDirty) return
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
                .putString(unpublishedKey(store.id, book.id), currentIdxStamp)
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

                // The index lists a version of a chapter we need that this bundle doesn't hold. Either the
                // store is still serving an old copy (look again next time), or two phones wrote the bundle
                // at once: then list what is really there, so whoever has the missing text uploads it again.
                val bySig = list.associate { it.getString("id") to it.optString("h") }
                if (needed.any { (cid, cMeta) -> bySig[cid] != cMeta.sig }) {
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

        // ---------------- 2. UPLOAD local chapters missing from or preferred over index ----------------
        // Never write on top of an index that may be an old copy: that would drop the other phone's chapters.
        if (!indexTrusted) return result(filled, repository.getChapterSyncRows(book.id), completed = false)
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
            commitIndex()
            return result(filled, freshRows, completed = true)
        }

        // Assign each chapter to its permanent bundle (existing bundle if already indexed,
        // otherwise pack into the last non-full bundle or allocate a new one).
        val dirtyByBundle = LinkedHashMap<Int, MutableList<String>>()
        val plannedCounts = HashMap<Int, Int>().apply {
            for ((bId, meta) in bundles) put(bId, meta.count)
        }
        var openBundle: Int? = bundles.keys.sorted().lastOrNull { (plannedCounts[it] ?: 0) < TEXT_PER_BUCKET }

        for (r in toUpload) {
            val existing = chapters[r.id]
            val targetBundle = if (existing != null) {
                existing.bundle
            } else {
                val cur = openBundle
                if (cur != null && (plannedCounts[cur] ?: 0) < TEXT_PER_BUCKET) {
                    plannedCounts[cur] = (plannedCounts[cur] ?: 0) + 1
                    cur
                } else {
                    val created = newBundleId(bundles.keys + plannedCounts.keys)
                    plannedCounts[created] = 1
                    openBundle = created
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

                // Preserve all previously uploaded chapters in this bundle (including any freed locally by Space Saver).
                if (bundles.containsKey(bId)) {
                    val stored = readBundle(store, book.id, bId)
                    for (obj in stored) {
                        if (obj.optString("c").isNotBlank()) mergedItems[obj.getString("id")] = obj
                    }
                    // Compare what is stored, not what is listed: another phone may have just added to it.
                    hadAllBefore = pulled.optString(bId.toString()) ==
                        bucketStamp(stored.map { it.getString("id") to it.optString("h") })
                    val holdsEverythingListed = chapters.all { (cid, meta) ->
                        meta.bundle != bId || mergedItems[cid]?.optString("h") == meta.sig
                    }
                    if (!holdsEverythingListed) {
                        // Old copy, or another phone is writing it: leave it alone and use a bundle of our own.
                        mergedItems.clear()
                        bId = newBundleId(bundles.keys + dirtyByBundle.keys)
                    }
                }

                // Overlay this phone's newer / manually-edited / new chapters.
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
                    val obj = JSONObject()
                        .put("id", full.id)
                        .put("c", full.content)
                        .put("hash", full.hash)
                        .put("h", "${full.hash}/$exactLen")
                        .put("at", full.downloadedAt)
                    if (editAt > 0L) obj.put("e", editAt)
                    mergedItems[cid] = obj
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
                writtenBundles[bId] = newStamp
                indexDirty = true
                if (writtenBundles.size >= INDEX_COMMIT_BUNDLES || now() - lastCommitAt >= INDEX_COMMIT_MS) {
                    commitIndex()
                    lastCommitAt = now()
                }
            }
        } catch (e: Exception) {
            // Keep what was already uploaded; the original failure is what the caller must see.
            runCatching { commitIndex() }.onFailure { e.addSuppressed(it) }
            throw e
        }
        commitIndex()

        val finalRows = if (localMutated) repository.getChapterSyncRows(book.id) else freshRows
        return result(filled, finalRows, completed = !isCancelled())
    }

    private fun readBundle(store: TextStore, bookId: String, bundleId: Int): List<JSONObject> {
        val items = store.read(bundleFileName(bookId, bundleId))?.optJSONArray("chapters") ?: return emptyList()
        return (0 until items.length()).map { items.getJSONObject(it) }.filter { it.optString("id").isNotEmpty() }
    }

    /** Random, so two phones that add a bundle at the same moment never pick the same file. */
    private fun newBundleId(taken: Set<Int>): Int {
        while (true) {
            val id = Random.nextInt(1_000, 1_000_000_000)
            if (id !in taken) return id
        }
    }

    private fun parseManifest(raw: JSONObject?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        raw?.optJSONObject("books")?.let { bObj ->
            for (bid in bObj.keys()) {
                val st = bObj.optString(bid)
                if (st.isNotEmpty()) out[bid] = st
            }
        }
        return out
    }

    // ---------------- "is this an old copy, or really wrong?" ----------------

    private fun readWaits(storeId: String, bookId: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString(waitKey(storeId, bookId), "{}")!!) }.getOrDefault(JSONObject())

    /** True once the same mismatch ([signature]) of [what] has been seen for at least [settleDelayMs]. */
    private fun hasSettled(storeId: String, bookId: String, what: String, signature: String): Boolean {
        val waits = readWaits(storeId, bookId)
        val seen = waits.optJSONObject(what)
        val t = now()
        val since = seen?.optLong("t", t) ?: t
        if (seen?.optString("s") == signature && since <= t) return t - since >= settleDelayMs
        waits.put(what, JSONObject().put("s", signature).put("t", t))
        syncPrefs.edit().putString(waitKey(storeId, bookId), waits.toString()).apply()
        return settleDelayMs <= 0L
    }

    private fun clearWait(storeId: String, bookId: String, what: String) {
        val waits = readWaits(storeId, bookId)
        if (waits.remove(what) == null) return
        syncPrefs.edit().apply {
            if (waits.length() == 0) remove(waitKey(storeId, bookId)) else putString(waitKey(storeId, bookId), waits.toString())
        }.apply()
    }

    /**
     * Compact digest of a book's local chapter-text state (downloaded signatures, timestamps, manual edits,
     * and non-Space-Saved blank placeholders). Any download, manual edit, or newly-synced blank chapter
     * changes this digest so [syncAll] immediately inspects the book while skipping unchanged books in O(1).
     */
    private fun computeLocalBookStamp(rows: List<ChapterEntity>): String {
        if (rows.isEmpty()) return "empty"
        val sb = StringBuilder(rows.size * 32)
        for (r in rows.sortedBy { it.id }) {
            if (r.hash.endsWith("/0")) {
                val savedAt = spaceSavedTimestamp(r.id)
                sb.append(r.id).append(":0:").append(savedAt).append('\n')
            } else {
                val editAt = editedTimestamp(r.id)
                sb.append(r.id).append(':').append(r.hash).append(':').append(r.downloadedAt)
                if (editAt > 0L) sb.append(':').append(editAt)
                sb.append('\n')
            }
        }
        return ContentHash.of(sb.toString())
    }

    private fun serializeIndex(
        nextBundle: Int,
        bundles: Map<Int, BundleMeta>,
        chapters: Map<String, ChapterMeta>
    ): JSONObject {
        val bObj = JSONObject()
        for ((bId, meta) in bundles) {
            bObj.put(bId.toString(), JSONObject().put("s", meta.stamp).put("n", meta.count))
        }
        val cObj = JSONObject()
        for ((cid, meta) in chapters) {
            val ch = JSONObject().put("b", meta.bundle).put("h", meta.sig).put("a", meta.at)
            if (meta.editedAt > 0L) ch.put("e", meta.editedAt)
            cObj.put(cid, ch)
        }
        return JSONObject()
            .put("v", 2)
            .put("nextBundle", nextBundle)
            .put("bundles", bObj)
            .put("chapters", cObj)
    }

    // "tpull2_" and "tstate3_": up to Build 120 the older entries could list chapters as received that never
    // were, so they are not trusted and every novel is checked once more.
    private fun pullKey(storeId: String, bookId: String) = "tpull2_${storeId}_$bookId"
    private fun oldPullKey(storeId: String, bookId: String) = "tpull_${storeId}_$bookId"
    private fun stateKey(storeId: String, bookId: String) = "tstate3_${storeId}_$bookId"
    private fun oldStateKeys(storeId: String, bookId: String) = listOf("tstate_${storeId}_$bookId", "tstate2_${storeId}_$bookId")
    private fun waitKey(storeId: String, bookId: String) = "twait_${storeId}_$bookId"
    private fun unpublishedKey(storeId: String, bookId: String) = "tunpub_${storeId}_$bookId"
    private fun legacyCleanedKey(storeId: String) = "legacy_text_cleaned_$storeId"

    private fun readPullRecord(storeId: String, bookId: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString(pullKey(storeId, bookId), "{}")!!) }.getOrDefault(JSONObject())

    private fun savePullRecord(storeId: String, bookId: String, rec: JSONObject) {
        syncPrefs.edit().putString(pullKey(storeId, bookId), rec.toString()).apply()
    }

    private fun readBookState(storeId: String, bookId: String): BookSyncState {
        val raw = syncPrefs.getString(stateKey(storeId, bookId), null) ?: return BookSyncState("", "")
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return BookSyncState("", "")
        return BookSyncState(obj.optString("idx"), obj.optString("loc"))
    }

    private fun serializeBookState(st: BookSyncState): String =
        JSONObject().put("idx", st.idxStamp).put("loc", st.localStamp).toString()

    private fun saveBookState(storeId: String, bookId: String, st: BookSyncState) {
        syncPrefs.edit().also { putBookState(it, storeId, bookId, st) }.apply()
    }

    private fun putBookState(ed: SharedPreferences.Editor, storeId: String, bookId: String, st: BookSyncState) {
        ed.putString(stateKey(storeId, bookId), serializeBookState(st))
            .remove(oldPullKey(storeId, bookId))
            .also { e -> oldStateKeys(storeId, bookId).forEach { e.remove(it) } }
            .remove(waitKey(storeId, bookId))
            .remove(unpublishedKey(storeId, bookId))
    }

    companion object {
        private const val TEXT_PER_BUCKET = 50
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
