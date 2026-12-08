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

    private val _queue = MutableStateFlow<List<String>>(emptyList())
    val queue: StateFlow<List<String>> = _queue.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_QUEUE, null)
        val parsed = runCatching {
            val arr = JSONArray(raw ?: "[]")
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
        _queue.value = parsed
        loaded = true
        return parsed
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
        if (bookId.isBlank() || bookId in _queue.value) return _queue.value
        val updated = _queue.value + bookId
        save(context, updated)
        return updated
    }

    fun remove(context: Context, bookId: String): List<String> {
        ensureLoaded(context)
        val updated = _queue.value.filterNot { it == bookId }
        save(context, updated)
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
        save(context, current)
        return next
    }

    fun clear(context: Context) {
        save(context, emptyList())
    }

    private fun save(context: Context, list: List<String>) {
        _queue.value = list
        loaded = true
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_QUEUE, arr.toString())
            .apply()
    }
}
