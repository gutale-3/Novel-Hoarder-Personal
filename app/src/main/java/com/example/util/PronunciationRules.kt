package com.example.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.regex.Pattern

/**
 * Per-novel spoken pronunciation overrides for Android TTS.
 *
 * Unlike Glossary / Text Replacement rules, these NEVER alter the displayed chapter text —
 * they only rewrite what is handed to TextToSpeech so mispronounced names, acronyms, or
 * cultivation terms sound right when listening aloud.
 */
object PronunciationRules {

    private const val PREFS = "tts_pronunciation_rules"
    private const val GLOBAL_KEY = "rules_global"
    private const val DELETED_KEY = "deleted_rules"
    private val lock = Any()

    data class Rule(
        val written: String,
        val spoken: String,
        val wholeWord: Boolean = true,
        val updatedAt: Long = 0L
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyFor(bookId: String?) =
        if (bookId.isNullOrBlank()) GLOBAL_KEY else "rules_$bookId"

    fun ruleKey(bookId: String?, written: String): String =
        "${bookId.orEmpty()}|${written.trim().lowercase()}"

    fun load(context: Context, bookId: String?): List<Rule> = synchronized(lock) {
        val raw = prefs(context).getString(keyFor(bookId), null) ?: return emptyList()
        parseJson(raw)
    }

    /** Returns book-specific rules first, then global rules (book-specific wins on overlap). */
    fun loadEffective(context: Context, bookId: String): List<Rule> = synchronized(lock) {
        val bookRules = load(context, bookId)
        val globalRules = load(context, null)
        bookRules + globalRules
    }

    fun save(context: Context, bookId: String?, rules: List<Rule>) = synchronized(lock) {
        val arr = JSONArray()
        for (r in rules) {
            if (r.written.isBlank()) continue
            arr.put(
                JSONObject()
                    .put("w", r.written.trim())
                    .put("s", r.spoken.trim())
                    .put("ww", r.wholeWord)
                    .put("at", r.updatedAt)
            )
        }
        prefs(context).edit().putString(keyFor(bookId), arr.toString()).apply()
    }

    fun deletedMap(context: Context): JSONObject = synchronized(lock) {
        runCatching { JSONObject(prefs(context).getString(DELETED_KEY, "{}")!!) }.getOrDefault(JSONObject())
    }

    fun saveDeletedMap(context: Context, map: JSONObject) = synchronized(lock) {
        prefs(context).edit().putString(DELETED_KEY, map.toString()).apply()
    }

    /** Atomically merges [remoteDeleted] into the live deleted map without clobbering concurrent local edits. */
    fun mergeDeletedMap(context: Context, remoteDeleted: JSONObject?): JSONObject = synchronized(lock) {
        val live = deletedMap(context)
        var changed = false
        if (remoteDeleted != null) {
            for (k in remoteDeleted.keys()) {
                val r = remoteDeleted.optLong(k, 0L)
                if (r > live.optLong(k, 0L)) {
                    live.put(k, r)
                    changed = true
                }
            }
        }
        if (changed) saveDeletedMap(context, live)
        JSONObject(live.toString())
    }

    fun addOrUpdate(context: Context, bookId: String?, rule: Rule): List<Rule> = synchronized(lock) {
        val cleanWritten = rule.written.trim()
        if (cleanWritten.isEmpty()) return load(context, bookId)
        val rk = ruleKey(bookId, cleanWritten)
        val del = deletedMap(context)
        val prevDel = del.optLong(rk, 0L)
        val baseNow = if (rule.updatedAt > 0L) rule.updatedAt else System.currentTimeMillis()
        val now = maxOf(baseNow, prevDel + 1L)
        val current = load(context, bookId).toMutableList()
        val idx = current.indexOfFirst { it.written.equals(cleanWritten, ignoreCase = true) }
        val clean = rule.copy(written = cleanWritten, spoken = rule.spoken.trim(), updatedAt = now)
        if (idx >= 0) current[idx] = clean else current.add(0, clean)
        save(context, bookId, current)
        if (del.has(rk)) {
            del.remove(rk)
            saveDeletedMap(context, del)
        }
        current
    }

    fun remove(context: Context, bookId: String?, written: String): List<Rule> = synchronized(lock) {
        val current = load(context, bookId)
        val existingAt = current.firstOrNull { it.written.equals(written, ignoreCase = true) }?.updatedAt ?: 0L
        val kept = current.filterNot { it.written.equals(written, ignoreCase = true) }
        save(context, bookId, kept)
        val cleanWritten = written.trim()
        if (cleanWritten.isNotEmpty()) {
            val rk = ruleKey(bookId, cleanWritten)
            val del = deletedMap(context)
            val prev = maxOf(del.optLong(rk, 0L), existingAt)
            del.put(rk, maxOf(System.currentTimeMillis(), prev + 1L))
            saveDeletedMap(context, del)
        }
        kept
    }

    /** Atomically applies remote pronunciation rules while respecting live local deletions and newer edits. */
    fun mergeRemoteRules(context: Context, bookId: String?, arr: JSONArray) = synchronized(lock) {
        val delMap = deletedMap(context)
        val existingByKey = load(context, bookId)
            .filterNot { r ->
                val delAt = delMap.optLong(ruleKey(bookId, r.written), 0L)
                delAt > 0L && delAt >= r.updatedAt
            }
            .associateBy { it.written.lowercase() }
            .toMutableMap()
        val initialCount = load(context, bookId).size
        var changed = existingByKey.size != initialCount
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val w = o.optString("w").trim()
            if (w.isEmpty()) continue
            val remoteAt = o.optLong("at", 0L)
            val delAt = delMap.optLong(ruleKey(bookId, w), 0L)
            if (delAt > 0L && delAt >= remoteAt) continue
            val lower = w.lowercase()
            val cur = existingByKey[lower]
            val incoming = Rule(
                written = w,
                spoken = o.optString("s").trim(),
                wholeWord = o.optBoolean("ww", true),
                updatedAt = remoteAt
            )
            if (cur == null || remoteAt > cur.updatedAt) {
                existingByKey[lower] = incoming
                changed = true
            }
        }
        if (changed) {
            save(context, bookId, existingByKey.values.toList())
        }
    }

    /** Pure transform for both runtime TTS and unit tests. */
    fun apply(text: String, rules: List<Rule>): String {
        if (text.isEmpty() || rules.isEmpty()) return text
        var result = text
        // Apply longer phrases first so multi-word terms beat sub-words.
        val ordered = rules.filter { it.written.isNotBlank() }.sortedByDescending { it.written.length }
        for (rule in ordered) {
            val escaped = Pattern.quote(rule.written)
            val patternStr = if (rule.wholeWord) {
                val startsWord = rule.written.firstOrNull()?.let { it.isLetterOrDigit() || it == '_' } == true
                val endsWord = rule.written.lastOrNull()?.let { it.isLetterOrDigit() || it == '_' } == true
                val prefix = if (startsWord) "\\b" else ""
                val suffix = if (endsWord) "\\b" else ""
                "$prefix$escaped$suffix"
            } else {
                escaped
            }
            val regex = Regex(patternStr, RegexOption.IGNORE_CASE)
            result = regex.replace(result) { rule.spoken }
        }
        return result
    }

    internal fun parseJson(raw: String): List<Rule> = runCatching {
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val w = o.optString("w").trim()
            if (w.isEmpty()) return@mapNotNull null
            Rule(
                written = w,
                spoken = o.optString("s").trim(),
                wholeWord = o.optBoolean("ww", true),
                updatedAt = o.optLong("at", 0L)
            )
        }
    }.getOrDefault(emptyList())
}
