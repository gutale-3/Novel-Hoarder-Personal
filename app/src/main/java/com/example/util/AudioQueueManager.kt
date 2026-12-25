package com.example.util

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Smart "Up Next" audio queue of novel IDs for continuous background TTS listening.
 * When the current novel finishes its last available chapter, TTS automatically starts
 * the next novel in this queue from its saved reading position.
 */
object AudioQueueManager {

    private const val PREFS = "tts_audio_queue"
    private const val KEY_QUEUE = "book_ids"
    private const val KEY_ADDED = "book_added_at"
    private const val KEY_DELETED = "book_deleted_at"
    private val lock = Any()

    private val _queue = MutableStateFlow<List<String>>(emptyList())
    val queue: StateFlow<List<String>> = _queue.asStateFlow()

    @Volatile
    private var loaded = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): List<String> = synchronized(lock) {
        val raw = prefs(context).getString(KEY_QUEUE, null)
        val parsed = runCatching {
            val arr = JSONArray(raw ?: "[]")
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
        _queue.value = parsed
        loaded = true
        parsed
    }

    fun addedMap(context: Context): JSONObject = synchronized(lock) {
        runCatching { JSONObject(prefs(context).getString(KEY_ADDED, "{}")!!) }.getOrDefault(JSONObject())
    }

    fun deletedMap(context: Context): JSONObject = synchronized(lock) {
        runCatching { JSONObject(prefs(context).getString(KEY_DELETED, "{}")!!) }.getOrDefault(JSONObject())
    }

    fun applySyncedState(
        context: Context,
        list: List<String>,
        added: JSONObject,
        deleted: JSONObject
    ) = synchronized(lock) {
        _queue.value = list
        loaded = true
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs(context).edit()
            .putString(KEY_QUEUE, arr.toString())
            .putString(KEY_ADDED, added.toString())
            .putString(KEY_DELETED, deleted.toString())
            .apply()
    }

    /**
     * Atomically reconciles remote queue items + timestamps with live local state under [lock]
     * so concurrent enqueue/remove calls made during sync are never lost.
     */
    fun mergeRemoteState(
        context: Context,
        remoteIds: List<String>,
        remoteAdded: JSONObject?,
        remoteDeleted: JSONObject?,
        existingBookIds: Set<String>
    ) = synchronized(lock) {
        val mergedAdded = addedMap(context)
        if (remoteAdded != null) {
            for (k in remoteAdded.keys()) {
                val r = remoteAdded.optLong(k, 0L)
                if (r > mergedAdded.optLong(k, 0L)) mergedAdded.put(k, r)
            }
        }
        val mergedDeleted = deletedMap(context)
        if (remoteDeleted != null) {
            for (k in remoteDeleted.keys()) {
                val r = remoteDeleted.optLong(k, 0L)
                if (r > mergedDeleted.optLong(k, 0L)) mergedDeleted.put(k, r)
            }
        }
        val current = load(context)
        val reconciled = current.filter { bid ->
            val delAt = mergedDeleted.optLong(bid, 0L)
            val addAt = mergedAdded.optLong(bid, 0L)
            !(delAt > 0L && delAt >= addAt)
        }.toMutableList()
        for (bid in remoteIds) {
            if (bid.isBlank() || bid in reconciled) continue
            if (bid !in existingBookIds) continue
            val delAt = mergedDeleted.optLong(bid, 0L)
            val addAt = mergedAdded.optLong(bid, 0L)
            if (delAt > 0L && delAt >= addAt) continue
            reconciled.add(bid)
        }
        applySyncedState(context, reconciled, mergedAdded, mergedDeleted)
    }

    private fun ensureLoaded(context: Context) {
        if (!loaded) load(context)
    }

    fun contains(context: Context, bookId: String): Boolean = synchronized(lock) {
        ensureLoaded(context)
        bookId in _queue.value
    }

    fun enqueue(context: Context, bookId: String): List<String> = synchronized(lock) {
        ensureLoaded(context)
        if (bookId.isBlank()) return _queue.value
        val added = addedMap(context)
        val deleted = deletedMap(context)
        val prev = maxOf(added.optLong(bookId, 0L), deleted.optLong(bookId, 0L))
        added.put(bookId, maxOf(System.currentTimeMillis(), prev + 1L))
        deleted.remove(bookId)
        val updated = if (bookId in _queue.value) _queue.value else _queue.value + bookId
        applySyncedState(context, updated, added, deleted)
        updated
    }

    fun remove(context: Context, bookId: String): List<String> = synchronized(lock) {
        ensureLoaded(context)
        val added = addedMap(context)
        val deleted = deletedMap(context)
        val prev = maxOf(added.optLong(bookId, 0L), deleted.optLong(bookId, 0L))
        deleted.put(bookId, maxOf(System.currentTimeMillis(), prev + 1L))
        val updated = _queue.value.filterNot { it == bookId }
        applySyncedState(context, updated, added, deleted)
        updated
    }

    fun move(context: Context, fromIndex: Int, toIndex: Int): List<String> = synchronized(lock) {
        ensureLoaded(context)
        val list = _queue.value.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return list
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        save(context, list)
        list
    }

    /** Removes and returns the next queued bookId that isn't [excludeBookId]. */
    fun popNext(context: Context, excludeBookId: String? = null): String? = synchronized(lock) {
        ensureLoaded(context)
        val current = _queue.value.toMutableList()
        val idx = current.indexOfFirst { it != excludeBookId }
        if (idx == -1) return null
        val next = current.removeAt(idx)
        val added = addedMap(context)
        val deleted = deletedMap(context)
        val prev = maxOf(added.optLong(next, 0L), deleted.optLong(next, 0L))
        deleted.put(next, maxOf(System.currentTimeMillis(), prev + 1L))
        applySyncedState(context, current, added, deleted)
        next
    }

    fun clear(context: Context) = synchronized(lock) {
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        val added = addedMap(context)
        val deleted = deletedMap(context)
        for (bid in _queue.value) {
            val prev = maxOf(added.optLong(bid, 0L), deleted.optLong(bid, 0L))
            deleted.put(bid, maxOf(now, prev + 1L))
        }
        applySyncedState(context, emptyList(), added, deleted)
    }

    private fun save(context: Context, list: List<String>) {
        _queue.value = list
        loaded = true
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs(context)
            .edit()
            .putString(KEY_QUEUE, arr.toString())
            .apply()
    }
}
