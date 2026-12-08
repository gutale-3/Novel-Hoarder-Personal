package com.example.util

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the last 15 TTS listening spots ("Jump Back" breadcrumbs) so an accidental seek,
 * chapter skip, or falling asleep never makes you hunt for where you were listening.
 */
object TtsListeningHistory {

    private const val PREFS = "tts_listening_history"
    private const val KEY_ITEMS = "items"
    const val MAX_ITEMS = 15

    data class Spot(
        val bookId: String,
        val bookTitle: String,
        val chapterId: String,
        val chapterNumber: Int,
        val chapterTitle: String,
        val paragraphIndex: Int,
        val timestamp: Long,
        val reason: String
    )

    private val _spots = MutableStateFlow<List<Spot>>(emptyList())
    val spots: StateFlow<List<Spot>> = _spots.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context): List<Spot> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ITEMS, null)
        val parsed = if (raw.isNullOrBlank()) emptyList() else parseJson(raw)
        _spots.value = parsed
        loaded = true
        return parsed
    }

    fun record(context: Context, spot: Spot) {
        if (!loaded) load(context)
        val updated = mergeSpot(_spots.value, spot)
        _spots.value = updated
        persist(context, updated)
    }

    fun clear(context: Context) {
        _spots.value = emptyList()
        loaded = true
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_ITEMS).apply()
    }

    /**
     * Prepends [spot], collapsing an identical (bookId, chapterId, paragraphIndex) entry
     * at the top or duplicate within the list so rapid taps never flood the history.
     */
    internal fun mergeSpot(existing: List<Spot>, spot: Spot, maxItems: Int = MAX_ITEMS): List<Spot> {
        val filtered = existing.filterNot {
            it.bookId == spot.bookId &&
                it.chapterId == spot.chapterId &&
                it.paragraphIndex == spot.paragraphIndex
        }
        return (listOf(spot) + filtered).take(maxItems)
    }

    private fun persist(context: Context, list: List<Spot>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject()
                    .put("b", s.bookId)
                    .put("bt", s.bookTitle)
                    .put("c", s.chapterId)
                    .put("cn", s.chapterNumber)
                    .put("ct", s.chapterTitle)
                    .put("p", s.paragraphIndex)
                    .put("t", s.timestamp)
                    .put("r", s.reason)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }

    private fun parseJson(raw: String): List<Spot> = runCatching {
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val b = o.optString("b")
            val c = o.optString("c")
            if (b.isBlank() || c.isBlank()) return@mapNotNull null
            Spot(
                bookId = b,
                bookTitle = o.optString("bt"),
                chapterId = c,
                chapterNumber = o.optInt("cn"),
                chapterTitle = o.optString("ct"),
                paragraphIndex = o.optInt("p"),
                timestamp = o.optLong("t"),
                reason = o.optString("r", "Paused")
            )
        }
    }.getOrDefault(emptyList())

    fun formatRelativeTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val diffSec = ((nowMs - timestampMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60 -> "Just now"
            diffSec < 3600 -> "${diffSec / 60}m ago"
            diffSec < 86_400 -> "${diffSec / 3600}h ago"
            else -> "${diffSec / 86_400}d ago"
        }
    }
}
