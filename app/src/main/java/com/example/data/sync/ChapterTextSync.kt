package com.example.data.sync

import android.content.SharedPreferences
import com.example.data.local.BookEntity
import com.example.data.repository.NovelRepository
import com.example.util.ContentHash
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Index-based, resumable chapter text sync kept cleanly separate from novel metadata (`book_*.json`).
 *
 * Layout on the sync store (all keys start with `text_` so the server treats them as text storage):
 *   - `text_idx_<bookHash16>.json`: per-book index mapping each uploaded chapter to its permanent
 *     bundle number, `"hash/codePointLen"` signature, and `downloadedAt` timestamp, plus each
 *     bundle's stamp and chapter count.
 *   - `text_b_<bookHash16>_<b>.json`: bundle `b` holding up to [TEXT_PER_BUCKET] chapters.
 *
 * Key guarantees:
 *   1. Permanent bundle assignment: growing a novel from 40 -> 60 chapters appends new bundles
 *      without ever reshuffling or re-uploading old bundles.
 *   2. Never promises missing chapters: `text_idx` is only updated after the bundle blob is written,
 *      recording strictly the chapters actually inside that bundle.
 *   3. Space Saver safe: chapters cleared locally (`contentLength == 0`) are never promised as
 *      new uploads, never re-downloaded unless edited more recently (`at > savedAt`), and never
 *      dropped when appending new chapters to an existing cloud bundle.
 *   4. Tiny local prefs: only per-bundle pull stamps (`tpull_<store>_<bookId>`) are saved locally —
 *      zero per-chapter text entries in `cloud_sync.xml`.
 */
internal class ChapterTextSync(
    private val repository: NovelRepository,
    private val syncPrefs: SharedPreferences,
    private val spaceSavedTimestamp: (String) -> Long,
    private val clearSpaceSaved: (Collection<String>) -> Unit,
    private val setStatus: (Boolean, String) -> Unit,
    private val isCancelled: () -> Boolean
) {
    interface TextStore {
        val id: String
        fun read(name: String): JSONObject?
        fun write(name: String, text: String)
    }

    private data class BundleMeta(var stamp: String, var count: Int)
    private data class ChapterMeta(val bundle: Int, val sig: String, val at: Long)

    suspend fun syncAll(store: TextStore, books: List<BookEntity>): Int {
        var filled = 0
        books.forEachIndexed { bi, book ->
            if (isCancelled()) return filled
            setStatus(true, "Copying chapters: novel ${bi + 1} of ${books.size} (${book.title.take(40)})")
            filled += syncBook(store, book)
        }
        return filled
    }

    private suspend fun syncBook(store: TextStore, book: BookEntity): Int {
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
                    chapters[cid] = ChapterMeta(bId, sig, entry.optLong("a", 0L))
                    if (bId >= nextBundle) nextBundle = bId + 1
                }
            }
        }

        val initialRows = repository.getChapterSyncRows(book.id)
        if (bundles.isEmpty() && initialRows.none { !it.hash.endsWith("/0") }) {
            return 0
        }

        val pulled = readPullRecord(store.id, book.id)
        val localById = initialRows.associateBy { it.id }
        var filled = 0

        // ---------------- 1. DOWNLOAD bundles we haven't pulled yet ----------------
        if (bundles.isNotEmpty()) {
            val chaptersByBundle = chapters.entries.groupBy { it.value.bundle }
            for ((bId, bMeta) in bundles) {
                if (isCancelled()) return filled
                if (bMeta.stamp.isEmpty() || pulled.optString(bId.toString()) == bMeta.stamp) continue

                // Skip fetching the bundle blob if this phone doesn't need any chapter in it
                // (e.g. already has them all, or missing ones were locally freed by Space Saver).
                val bundleChapters = chaptersByBundle[bId].orEmpty()
                val allPresentLocally = bundleChapters.all { (cid, _) -> localById.containsKey(cid) }
                val needsAny = bundleChapters.any { (cid, cMeta) ->
                    val lr = localById[cid] ?: return@any false
                    val savedAt = spaceSavedTimestamp(cid)
                    if (lr.contentLength == 0 && savedAt > 0L && cMeta.at <= savedAt) return@any false
                    lr.contentLength == 0 ||
                        (cMeta.at > lr.downloadedAt && lr.hash != cMeta.sig) ||
                        (cMeta.at == lr.downloadedAt && cMeta.sig > lr.hash)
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
                    val remoteHash = o.optString("hash")
                    val exactLen = content.codePointCount(0, content.length)
                    val savedAt = spaceSavedTimestamp(cid)
                    if (local.content.isBlank() && savedAt > 0L && at <= savedAt) continue

                    val remoteSig = o.optString("h")
                    val localSig = "${local.hash}/${local.contentLength}"
                    val remoteNewer = at > local.downloadedAt || (at == local.downloadedAt && remoteSig > localSig)
                    if (local.content.isBlank() || (remoteNewer && local.content != content)) {
                        withContext(NovelRepository.SuppressSyncTracking) {
                            repository.setChapterText(local.id, content, remoteHash, at)
                        }
                        if (savedAt > 0L) clearedSpaceSaved += local.id
                        filled++
                    } else if (local.content == content && (local.contentLength != exactLen || (remoteHash.isNotEmpty() && local.hash != remoteHash))) {
                        withContext(NovelRepository.SuppressSyncTracking) {
                            repository.setChapterText(local.id, content, remoteHash.ifEmpty { local.hash }, maxOf(local.downloadedAt, at))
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

        // ---------------- 2. UPLOAD local chapters missing from or newer than index ----------------
        val freshRows = repository.getChapterSyncRows(book.id)
        val toUpload = freshRows.filter { r ->
            if (r.hash.endsWith("/0")) return@filter false
            val existing = chapters[r.id]
            when {
                existing == null -> true
                r.downloadedAt > existing.at && r.hash != existing.sig -> true
                r.downloadedAt == existing.at && r.hash > existing.sig -> true
                else -> false
            }
        }
        if (toUpload.isEmpty()) return filled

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
            if (isCancelled()) return filled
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

            // Overlay this phone's newer / new chapters.
            for (cid in dirtyIds) {
                val full = repository.getChapter(cid) ?: continue
                if (full.isDeleted || full.content.isBlank()) continue
                val exactLen = full.content.codePointCount(0, full.content.length)
                if (full.contentLength != exactLen) {
                    withContext(NovelRepository.SuppressSyncTracking) {
                        repository.setChapterText(full.id, full.content, full.hash, full.downloadedAt)
                    }
                }
                val sig = "${full.hash}/$exactLen"
                mergedItems[cid] = JSONObject()
                    .put("id", full.id)
                    .put("c", full.content)
                    .put("hash", full.hash)
                    .put("h", sig)
                    .put("at", full.downloadedAt)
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
            if (isCancelled()) return filled
            store.write(bundleFileName(book.id, bId), JSONObject().put("chapters", outArr).toString())

            // 2. Reconcile index strictly to what is actually inside this bundle (never promise missing chapters!).
            val staleForBundle = chapters.entries.filter { it.value.bundle == bId && !mergedItems.containsKey(it.key) }.map { it.key }
            for (staleId in staleForBundle) chapters.remove(staleId)
            for ((cid, obj) in mergedItems) {
                chapters[cid] = ChapterMeta(bId, obj.optString("h"), obj.optLong("at", 0L))
            }
            bundles[bId] = BundleMeta(newStamp, mergedItems.size)

            // 3. Commit updated per-book index.
            store.write(idxName, serializeIndex(nextBundle, bundles, chapters).toString())

            // 4. Mark pulled locally so this phone does not re-download what it just uploaded.
            pulled.put(bId.toString(), newStamp)
            savePullRecord(store.id, book.id, pulled)
        }
        return filled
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
            cObj.put(cid, JSONObject().put("b", meta.bundle).put("h", meta.sig).put("a", meta.at))
        }
        return JSONObject()
            .put("v", 2)
            .put("nextBundle", nextBundle)
            .put("bundles", bObj)
            .put("chapters", cObj)
    }

    private fun readPullRecord(storeId: String, bookId: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString("tpull_${storeId}_$bookId", "{}")!!) }.getOrDefault(JSONObject())

    private fun savePullRecord(storeId: String, bookId: String, rec: JSONObject) {
        syncPrefs.edit().putString("tpull_${storeId}_$bookId", rec.toString()).apply()
    }

    companion object {
        private const val TEXT_PER_BUCKET = 50

        fun indexFileName(bookId: String): String =
            "text_idx_" + ContentHash.of(bookId).take(16) + ".json"

        fun bundleFileName(bookId: String, bundleIndex: Int): String =
            "text_b_" + ContentHash.of(bookId).take(16) + "_$bundleIndex.json"

        fun bucketStamp(rows: List<Pair<String, String>>): String =
            if (rows.isEmpty()) "" else ContentHash.of(rows.sortedBy { it.first }.joinToString("\n") { "${it.first}:${it.second}" })
    }
}
