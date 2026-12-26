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

internal fun ChapterTextSync.compactSmallBundles(
    store: ChapterTextSync.TextStore,
    bookId: String,
    bundles: LinkedHashMap<Int, ChapterTextSync.BundleMeta>,
    chapters: LinkedHashMap<String, ChapterTextSync.ChapterMeta>,
    ownedBundles: JSONObject,
    writtenBundles: LinkedHashMap<Int, String>,
    notFullyReceived: HashSet<Int>,
    localById: Map<String, ChapterEntity>
): Boolean {
    val liveByBundle = chapters.entries.groupBy { it.value.bundle }
    val candidates = bundles.keys
        .map { bId -> bId to liveByBundle[bId].orEmpty() }
        .filter { (_, list) -> list.isNotEmpty() && list.size < ChapterTextSync.TEXT_PER_BUCKET }
        .sortedBy { it.second.size }
    if (candidates.size < 2) return false

    val toMerge = ArrayList<Pair<Int, List<Map.Entry<String, ChapterTextSync.ChapterMeta>>>>()
    var total = 0
    for (entry in candidates) {
        if (total + entry.second.size <= ChapterTextSync.TEXT_PER_BUCKET) {
            toMerge += entry
            total += entry.second.size
        }
    }
    if (toMerge.size < 2) return false

    // Read every candidate bundle and abort cleanly if ANY listed chapter is missing or stale.
    val combined = LinkedHashMap<String, JSONObject>()
    for ((bId, expectedEntries) in toMerge) {
        val stored = readBundle(store, bookId, bId).associateBy { it.getString("id") }
        for ((cid, cMeta) in expectedEntries) {
            val obj = stored[cid] ?: return false
            if (obj.optString("c").isBlank() || obj.optString("h") != cMeta.sig) return false
            combined[cid] = obj
        }
    }
    if (combined.isEmpty()) return false

    val compactId = newBundleId(bundles.keys)
    val outArr = JSONArray()
    for (obj in combined.values) outArr.put(obj)
    store.write(ChapterTextSync.bundleFileName(bookId, compactId), JSONObject().put("chapters", outArr).toString())

    for ((cid, obj) in combined) {
        chapters[cid] = ChapterTextSync.ChapterMeta(compactId, obj.optString("h"), obj.optLong("at", 0L), obj.optLong("e", 0L))
    }
    val newStamp = ChapterTextSync.bucketStamp(combined.map { (cid, obj) -> cid to obj.optString("h") })
    bundles[compactId] = ChapterTextSync.BundleMeta(newStamp, combined.size)
    ownedBundles.put(compactId.toString(), newStamp)
    writtenBundles[compactId] = newStamp
    if (combined.keys.any { it !in localById }) notFullyReceived += compactId
    // Record compacted bundle in recentUploads so concurrent text_idx overwrites cannot lose its chapters.
    val recObj = JSONObject()
    for ((cid, obj) in combined) {
        recObj.put(cid, JSONObject().put("h", obj.optString("h")).put("a", obj.optLong("at", 0L)).put("e", obj.optLong("e", 0L)))
    }
    val recent = readJsonPref(recentKey(store.id, bookId))
    recent.put(compactId.toString(), recObj)
    saveJsonPref(recentKey(store.id, bookId), recent)
    return true
}

internal fun ChapterTextSync.recordOrphanBundle(storeId: String, bookId: String, bundleId: Int) {
    val map = readJsonPref(orphanKey(storeId, bookId))
    if (!map.has(bundleId.toString())) {
        map.put(bundleId.toString(), now())
        saveJsonPref(orphanKey(storeId, bookId), map)
    }
}

internal fun ChapterTextSync.clearLiveBundlesFromOrphans(storeId: String, bookId: String, liveIds: Set<Int>) {
    val map = readJsonPref(orphanKey(storeId, bookId))
    if (map.length() == 0) return
    var changed = false
    for (id in liveIds) {
        if (map.remove(id.toString()) != null) changed = true
    }
    if (changed) saveJsonPref(orphanKey(storeId, bookId), map)
}

/** Deletes retired bundle files that have settled past [settleDelayMs]. Returns true if any remain pending. */
internal fun ChapterTextSync.cleanupDueOrphans(store: ChapterTextSync.TextStore, bookId: String): Boolean {
    val map = readJsonPref(orphanKey(store.id, bookId))
    if (map.length() == 0) return false
    if (!store.supportsDelete) {
        syncPrefs.edit().remove(orphanKey(store.id, bookId)).apply()
        return false
    }
    val recent = readJsonPref(recentKey(store.id, bookId))
    val t = now()
    var changed = false
    var stillPending = false
    for (k in map.keys().asSequence().toList()) {
        val bId = k.toIntOrNull()
        val retiredAt = map.optLong(k, t)
        if (bId == null) {
            map.remove(k)
            changed = true
            continue
        }
        if (recent.has(k)) {
            stillPending = true
            continue
        }
        if (retiredAt <= t && t - retiredAt >= settleDelayMs) {
            runCatching { store.delete(ChapterTextSync.bundleFileName(bookId, bId)) }
            map.remove(k)
            changed = true
        } else {
            stillPending = true
        }
    }
    if (changed) {
        if (map.length() == 0) syncPrefs.edit().remove(orphanKey(store.id, bookId)).apply()
        else saveJsonPref(orphanKey(store.id, bookId), map)
    }
    return stillPending
}

internal fun ChapterTextSync.readBundle(store: ChapterTextSync.TextStore, bookId: String, bundleId: Int): List<JSONObject> {
    val items = store.read(ChapterTextSync.bundleFileName(bookId, bundleId))?.optJSONArray("chapters") ?: return emptyList()
    return (0 until items.length()).map { items.getJSONObject(it) }.filter { it.optString("id").isNotEmpty() }
}

/** Random, so two phones that add a bundle at the same moment never pick the same file. */
internal fun ChapterTextSync.newBundleId(taken: Set<Int>): Int {
    while (true) {
        val id = Random.nextInt(1_000, 1_000_000_000)
        if (id !in taken) return id
    }
}

internal fun ChapterTextSync.parseManifest(raw: JSONObject?): LinkedHashMap<String, String> {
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

internal fun ChapterTextSync.readWaits(storeId: String, bookId: String): JSONObject =
    readJsonPref(waitKey(storeId, bookId))

/** True once the same mismatch ([signature]) of [what] has been seen for at least [settleDelayMs]. */
internal fun ChapterTextSync.hasSettled(storeId: String, bookId: String, what: String, signature: String): Boolean {
    val waits = readWaits(storeId, bookId)
    val seen = waits.optJSONObject(what)
    val t = now()
    val since = seen?.optLong("t", t) ?: t
    if (seen?.optString("s") == signature && since <= t) return t - since >= settleDelayMs
    waits.put(what, JSONObject().put("s", signature).put("t", t))
    saveJsonPref(waitKey(storeId, bookId), waits)
    return settleDelayMs <= 0L
}

internal fun ChapterTextSync.clearWait(storeId: String, bookId: String, what: String) {
    val waits = readWaits(storeId, bookId)
    if (waits.remove(what) == null) return
    syncPrefs.edit().apply {
        if (waits.length() == 0) remove(waitKey(storeId, bookId)) else putString(waitKey(storeId, bookId), waits.toString())
    }.apply()
}

internal fun ChapterTextSync.readJsonPref(key: String): JSONObject =
    runCatching { JSONObject(syncPrefs.getString(key, "{}")!!) }.getOrDefault(JSONObject())

internal fun ChapterTextSync.saveJsonPref(key: String, obj: JSONObject) {
    syncPrefs.edit().apply {
        if (obj.length() == 0) remove(key) else putString(key, obj.toString())
    }.apply()
}

internal fun ChapterTextSync.readRecentUploads(storeId: String, bookId: String): JSONObject = readJsonPref(recentKey(storeId, bookId))

/**
 * Compact digest of a book's local chapter-text state (downloaded signatures, timestamps, manual edits,
 * and non-Space-Saved blank placeholders). Any download, manual edit, or newly-synced blank chapter
 * changes this digest so [syncAll] immediately inspects the book while skipping unchanged books in O(1).
 */
internal fun ChapterTextSync.computeLocalBookStamp(rows: List<ChapterEntity>): String {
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

internal fun ChapterTextSync.serializeIndex(
    nextBundle: Int,
    bundles: Map<Int, ChapterTextSync.BundleMeta>,
    chapters: Map<String, ChapterTextSync.ChapterMeta>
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

// Keep Build 121's tpull2_ / tstate3_ keys so upgrading Build 121 -> 122 causes ZERO index re-read burst!
internal fun ChapterTextSync.pullKey(storeId: String, bookId: String) = "tpull2_${storeId}_$bookId"
internal fun ChapterTextSync.oldPullKey(storeId: String, bookId: String) = "tpull_${storeId}_$bookId"
internal fun ChapterTextSync.stateKey(storeId: String, bookId: String) = "tstate3_${storeId}_$bookId"
internal fun ChapterTextSync.oldStateKeys(storeId: String, bookId: String) = listOf("tstate_${storeId}_$bookId", "tstate2_${storeId}_$bookId")
internal fun ChapterTextSync.waitKey(storeId: String, bookId: String) = "twait_${storeId}_$bookId"
internal fun ChapterTextSync.unpublishedKey(storeId: String, bookId: String) = "tunpub_${storeId}_$bookId"
internal fun ChapterTextSync.ownedKey(storeId: String, bookId: String) = "towned_${storeId}_$bookId"
internal fun ChapterTextSync.recentKey(storeId: String, bookId: String) = "trecent_${storeId}_$bookId"
internal fun ChapterTextSync.orphanKey(storeId: String, bookId: String) = "torphans_${storeId}_$bookId"
internal fun ChapterTextSync.legacyCleanedKey(storeId: String) = "legacy_text_cleaned_$storeId"

internal fun ChapterTextSync.readPullRecord(storeId: String, bookId: String): JSONObject =
    readJsonPref(pullKey(storeId, bookId))

internal fun ChapterTextSync.savePullRecord(storeId: String, bookId: String, rec: JSONObject) {
    syncPrefs.edit().putString(pullKey(storeId, bookId), rec.toString()).apply()
}

internal fun ChapterTextSync.readBookState(storeId: String, bookId: String): ChapterTextSync.BookSyncState {
    val raw = syncPrefs.getString(stateKey(storeId, bookId), null) ?: return ChapterTextSync.BookSyncState("", "")
    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return ChapterTextSync.BookSyncState("", "")
    return ChapterTextSync.BookSyncState(obj.optString("idx"), obj.optString("loc"))
}

internal fun ChapterTextSync.serializeBookState(st: ChapterTextSync.BookSyncState): String =
    JSONObject().put("idx", st.idxStamp).put("loc", st.localStamp).toString()

internal fun ChapterTextSync.saveBookState(storeId: String, bookId: String, st: ChapterTextSync.BookSyncState) {
    syncPrefs.edit().also { putBookState(it, storeId, bookId, st) }.apply()
}

internal fun ChapterTextSync.putBookState(ed: SharedPreferences.Editor, storeId: String, bookId: String, st: ChapterTextSync.BookSyncState) {
    ed.putString(stateKey(storeId, bookId), serializeBookState(st))
        .remove(oldPullKey(storeId, bookId))
        .also { e -> oldStateKeys(storeId, bookId).forEach { e.remove(it) } }
        .remove(waitKey(storeId, bookId))
        .remove(unpublishedKey(storeId, bookId))
}

