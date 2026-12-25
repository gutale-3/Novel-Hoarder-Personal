package com.example.util

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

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

    private val _queue = MutableStateFlow<List<String>>(emptyList())
    val queue: StateFlow<List<String>> = _queue.asStateFlow()

    @Volatile
    private var loaded = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_QUEUE, null)
        val parsed = runCatching {
            val arr = JSONArray(raw ?: "[]")
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
        _queue.value = parsed
        loaded = true
        return parsed
    }

    fun addedMap(context: Context): org.json.JSONObject =
        runCatching { org.json.JSONObject(prefs(context).getString(KEY_ADDED, "{}")!!) }.getOrDefault(org.json.JSONObject())

    fun deletedMap(context: Context): org.json.JSONObject =
        runCatching { org.json.JSONObject(prefs(context).getString(KEY_DELETED, "{}")!!) }.getOrDefault(org.json.JSONObject())

    fun applySyncedState(
        context: Context,
        list: List<String>,
        added: org.json.JSONObject,
        deleted: org.json.JSONObject
    ) {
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

    private fun ensureLoaded(context: Context) {
        if (!loaded) load(context)
    }

    fun contains(context: Context, bookId: String): Boolean {
        ensureLoaded(context)
        return bookId in _queue.value
    }

    fun enqueue(context: Context, bookId: String): List<String> {
        ensureLoaded(context)
        if (bookId.isBlank()) return _queue.value
        val now = System.currentTimeMillis()
        val added = addedMap(context).apply { put(bookId, now) }
        val deleted = deletedMap(context).apply { remove(bookId) }
        val updated = if (bookId in _queue.value) _queue.value else _queue.value + bookId
        applySyncedState(context, updated, added, deleted)
        return updated
    }

    fun remove(context: Context, bookId: String): List<String> {
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        val added = addedMap(context)
        val deleted = deletedMap(context).apply { put(bookId, now) }
        val updated = _queue.value.filterNot { it == bookId }
        applySyncedState(context, updated, added, deleted)
        return updated
    }

    fun move(context: Context, fromIndex: Int, toIndex: Int): List<String> {
        ensureLoaded(context)
        val list = _queue.value.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return list
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        save(context, list)
        return list
    }

    /** Removes and returns the next queued bookId that isn't [excludeBookId]. */
    fun popNext(context: Context, excludeBookId: String? = null): String? {
        ensureLoaded(context)
        val current = _queue.value.toMutableList()
        val idx = current.indexOfFirst { it != excludeBookId }
        if (idx == -1) return null
        val next = current.removeAt(idx)
        val added = addedMap(context)
        val deleted = deletedMap(context).apply { put(next, System.currentTimeMillis()) }
        applySyncedState(context, current, added, deleted)
        return next
    }

    fun clear(context: Context) {
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        val added = addedMap(context)
        val deleted = deletedMap(context)
        for (bid in _queue.value) deleted.put(bid, now)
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
