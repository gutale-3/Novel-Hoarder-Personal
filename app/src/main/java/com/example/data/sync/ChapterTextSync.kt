package com.example.data.sync

import android.content.SharedPreferences
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.util.ContentHash
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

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
 *   5. Tiny local prefs: one ~100-byte `tstate_*` entry per book (independent of chapter count).
 */
internal class ChapterTextSync(
    private val repository: NovelRepository,
    private val syncPrefs: SharedPreferences,
    private val spaceSavedTimestamp: (String) -> Long,
    private val clearSpaceSaved: (Collection<String>) -> Unit,
    private val editedTimestamp: (String) -> Long,
    private val recordEdited: (String, Long) -> Unit,
    private val setStatus: (Boolean, String) -> Unit,
    private val isCancelled: () -> Boolean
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

    suspend fun syncAll(store: TextStore, books: List<BookEntity>): Int {
        val rawManifest = store.read(MANIFEST_NAME)
        var manifestExisted = rawManifest != null
        val manifestBooks = LinkedHashMap<String, String>()
        rawManifest?.optJSONObject("books")?.let { bObj ->
            for (bid in bObj.keys()) {
                val st = bObj.optString(bid)
                if (st.isNotEmpty()) manifestBooks[bid] = st
            }
        }

        var manifestDirty = false
        val pendingStates = LinkedHashMap<String, BookSyncState>()

        fun flushManifestAndStates() {
            if (manifestDirty) {
                val bObj = JSONObject()
                for ((bid, st) in manifestBooks) bObj.put(bid, st)
                store.write(MANIFEST_NAME, JSONObject().put("v", 2).put("books", bObj).toString())
                manifestDirty = false
                manifestExisted = true
            }
            if (pendingStates.isNotEmpty()) {
                val ed = syncPrefs.edit()
                for ((bid, st) in pendingStates) {
                    ed.putString(stateKey(store.id, bid), serializeBookState(st))
                }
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
                val hadLegacyPull = syncPrefs.contains(pullKey(store.id, book.id))
                // Nothing on cloud (according to manifest, or fresh pre-manifest space) and nothing local to upload.
                if (remoteIdxStamp.isEmpty() && !hasLocalText && (manifestExisted || !hadLegacyPull)) {
                    if (savedState.idxStamp.isNotEmpty() || savedState.localStamp != initialLocalStamp) {
                        saveBookState(store.id, book.id, BookSyncState("", initialLocalStamp))
                    }
                    syncedBooks++
                    return@forEachIndexed
                }

                setStatus(true, "Copying chapters: novel ${bi + 1} of ${books.size} (${book.title.take(40)})")
                val result = syncBook(store, book, initialRows, remoteIdxStamp, manifestExisted)
                filled += result.filled

                if (result.finalIdxStamp.isNotEmpty() && result.finalIdxStamp != remoteIdxStamp) {
                    manifestBooks[book.id] = result.finalIdxStamp
                    manifestDirty = true
                }
                if (result.completed) {
                    val finalState = BookSyncState(result.finalIdxStamp, result.finalLocalStamp)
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
        val finalIdxStamp: String,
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
        val rawIdx = if (manifestExisted && knownRemoteIdxStamp.isEmpty()) {
            // Manifest exists and doesn't list this book yet -> skip wasted 404 GET unless migrating from Build 118.
            if (syncPrefs.contains(pullKey(store.id, book.id))) store.read(idxName) else null
        } else {
            store.read(idxName)
        }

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

        var currentIdxStamp = if (rawIdx != null) {
            knownRemoteIdxStamp.ifEmpty { ContentHash.of(serializeIndex(nextBundle, bundles, chapters).toString()) }
        } else ""

        if (bundles.isEmpty() && initialRows.none { !it.hash.endsWith("/0") }) {
            return BookSyncResult(0, currentIdxStamp, computeLocalBookStamp(initialRows), completed = true)
        }

        val pulled = readPullRecord(store.id, book.id)
        val localById = initialRows.associateBy { it.id }
        var filled = 0
        var localMutated = false

        // ---------------- 1. DOWNLOAD bundles we haven't pulled yet ----------------
        if (bundles.isNotEmpty()) {
            val chaptersByBundle = chapters.entries.groupBy { it.value.bundle }
            for ((bId, bMeta) in bundles) {
                if (isCancelled()) return BookSyncResult(filled, currentIdxStamp, computeLocalBookStamp(repository.getChapterSyncRows(book.id)), completed = false)
                if (bMeta.stamp.isEmpty() || pulled.optString(bId.toString()) == bMeta.stamp) continue

                val bundleChapters = chaptersByBundle[bId].orEmpty()
                val allPresentLocally = bundleChapters.all { (cid, _) -> localById.containsKey(cid) }
                val needsAny = bundleChapters.any { (cid, cMeta) ->
                    val lr = localById[cid] ?: return@any false
                    val savedAt = spaceSavedTimestamp(cid)
                    val remoteEffectiveAt = maxOf(cMeta.at, cMeta.editedAt)
                    if (lr.contentLength == 0 && savedAt > 0L && remoteEffectiveAt <= savedAt) return@any false
                    lr.contentLength == 0 || (
                        lr.hash != cMeta.sig && isFirstPreferred(
                            cMeta.editedAt, cMeta.at, cMeta.sig,
                            editedTimestamp(cid), lr.downloadedAt, lr.hash
                        )
                    )
                }
                if (!needsAny) {
                    if (allPresentLocally) {
                        pulled.put(bId.toString(), bMeta.stamp)
                        savePullRecord(store.id, book.id, pulled)
                    }
                    continue
                }

                val bundleJson = store.read(bundleFileName(book.id, bId)) ?: continue
                val items = bundleJson.optJSONArray("chapters") ?: continue
                val list = (0 until items.length()).map { items.getJSONObject(it) }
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
                if (exactMatch && allPresentLocally) {
                    pulled.put(bId.toString(), bMeta.stamp)
                    savePullRecord(store.id, book.id, pulled)
                }
            }
        }

        // ---------------- 2. UPLOAD local chapters missing from or preferred over index ----------------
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
            return BookSyncResult(filled, currentIdxStamp, computeLocalBookStamp(freshRows), completed = true)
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
                    val created = nextBundle++
                    plannedCounts[created] = 1
                    openBundle = created
                    created
                }
            }
            dirtyByBundle.getOrPut(targetBundle) { ArrayList() }.add(r.id)
        }

        // Write one bundle at a time, committing the updated index after each bundle so progress is resumable.
        for ((bId, dirtyIds) in dirtyByBundle) {
            if (isCancelled()) {
                return BookSyncResult(filled, currentIdxStamp, computeLocalBookStamp(repository.getChapterSyncRows(book.id)), completed = false)
            }
            val mergedItems = LinkedHashMap<String, JSONObject>()

            // Preserve all previously uploaded chapters in this bundle (including any freed locally by Space Saver).
            if (bundles.containsKey(bId)) {
                store.read(bundleFileName(book.id, bId))?.optJSONArray("chapters")?.let { arr ->
                    for (k in 0 until arr.length()) {
                        val obj = arr.getJSONObject(k)
                        val id = obj.optString("id")
                        if (id.isNotEmpty() && obj.optString("c").isNotBlank()) {
                            mergedItems[id] = obj
                        }
                    }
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
                val sig = "${full.hash}/$exactLen"
                val editAt = editedTimestamp(full.id)
                val obj = JSONObject()
                    .put("id", full.id)
                    .put("c", full.content)
                    .put("hash", full.hash)
                    .put("h", sig)
                    .put("at", full.downloadedAt)
                if (editAt > 0L) obj.put("e", editAt)
                mergedItems[cid] = obj
            }
            if (mergedItems.isEmpty()) continue

            val outArr = JSONArray()
            val stampPairs = ArrayList<Pair<String, String>>(mergedItems.size)
            for ((cid, obj) in mergedItems) {
                outArr.put(obj)
                stampPairs += cid to obj.optString("h")
            }
            val newStamp = bucketStamp(stampPairs)

            // 1. Write bundle blob first.
            if (isCancelled()) {
                return BookSyncResult(filled, currentIdxStamp, computeLocalBookStamp(repository.getChapterSyncRows(book.id)), completed = false)
            }
            store.write(bundleFileName(book.id, bId), JSONObject().put("chapters", outArr).toString())

            // 2. Reconcile index strictly to what is actually inside this bundle (never promise missing chapters!).
            val staleForBundle = chapters.entries.filter { it.value.bundle == bId && !mergedItems.containsKey(it.key) }.map { it.key }
            for (staleId in staleForBundle) chapters.remove(staleId)
            for ((cid, obj) in mergedItems) {
                chapters[cid] = ChapterMeta(bId, obj.optString("h"), obj.optLong("at", 0L), obj.optLong("e", 0L))
            }
            bundles[bId] = BundleMeta(newStamp, mergedItems.size)

            // 3. Commit updated per-book index.
            val serializedIdx = serializeIndex(nextBundle, bundles, chapters).toString()
            store.write(idxName, serializedIdx)
            currentIdxStamp = ContentHash.of(serializedIdx)

            // 4. Mark pulled locally so this phone does not re-download what it just uploaded.
            pulled.put(bId.toString(), newStamp)
            savePullRecord(store.id, book.id, pulled)
        }

        val finalRows = if (localMutated) repository.getChapterSyncRows(book.id) else freshRows
        return BookSyncResult(filled, currentIdxStamp, computeLocalBookStamp(finalRows), completed = true)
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

    private fun pullKey(storeId: String, bookId: String) = "tpull_${storeId}_$bookId"
    private fun stateKey(storeId: String, bookId: String) = "tstate_${storeId}_$bookId"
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
        syncPrefs.edit().putString(stateKey(storeId, bookId), serializeBookState(st)).apply()
    }

    companion object {
        private const val TEXT_PER_BUCKET = 50
        private const val MANIFEST_FLUSH_INTERVAL = 10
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
