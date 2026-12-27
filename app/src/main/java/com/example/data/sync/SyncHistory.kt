package com.example.data.sync

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** What recent syncs did, in plain words. Syncs with nothing new are not listed. */
internal class SyncHistory(private val prefs: SharedPreferences) {
    data class Entry(val at: Long, val text: String, val failed: Boolean)

    @Synchronized
    fun add(text: String, failed: Boolean = false, now: Long = System.currentTimeMillis()) {
        val entries = all().toMutableList()
        // The same problem again only moves the time, so a day offline doesn't push out everything else.
        if (failed && entries.firstOrNull()?.let { it.failed && it.text == text } == true) entries.removeAt(0)
        entries.add(0, Entry(now, text, failed))
        val array = JSONArray()
        entries.take(MAX).forEach { array.put(JSONObject().put("at", it.at).put("text", it.text).put("failed", it.failed)) }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    fun all(): List<Entry> = runCatching {
        val array = JSONArray(prefs.getString(KEY, "[]"))
        List(array.length()) { i -> array.getJSONObject(i).let { Entry(it.getLong("at"), it.getString("text"), it.optBoolean("failed")) } }
    }.getOrDefault(emptyList())

    companion object {
        private const val KEY = "sync_history"
        private const val MAX = 40

        fun titles(titles: List<String>): String =
            titles.take(3).joinToString(", ") { "“$it”" } + if (titles.size > 3) " and ${titles.size - 3} more" else ""

        /** Null when nothing worth telling happened. */
        fun describe(got: List<String>, sent: List<String>, done: CloudSync.Summary): String? = buildList {
            if (got.isNotEmpty()) add("Got ${titles(got)} from another device")
            if (done.positionsUpdated > 0) add("updated your place in ${done.positionsUpdated} novel${if (done.positionsUpdated == 1) "" else "s"}")
            if (done.chaptersMarkedRead > 0) add("marked ${done.chaptersMarkedRead} chapters read")
            if (sent.isNotEmpty()) add("sent changes to ${titles(sent)}")
        }.takeIf { it.isNotEmpty() }?.joinToString(", ")?.replaceFirstChar { it.uppercase() }
    }
}
