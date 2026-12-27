package com.example.util

import android.util.Log
import android.content.Context
import android.net.Uri
import com.example.data.local.*
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal object BackupExtrasCodec {
    fun writeExtrasToJson(context: Context, books: List<BookEntity>, root: JSONObject) {
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        val allPrefs = prefs.all

        // Exact reading positions & active reading session
        val readingProgress = JSONObject()
        val ttsPresets = JSONObject()
        val novelLooks = JSONObject()
        for ((k, v) in allPrefs) {
            when {
                k.startsWith("progress_chapter_") || k.startsWith("progress_para_") || k.startsWith("progress_at_") ||
                    k == "active_reading_book_id" || k == "active_reading_chapter_id" || k == "active_reading_para_index" -> {
                    when (v) {
                        is String -> readingProgress.put(k, v)
                        is Int -> readingProgress.put(k, v)
                        is Long -> readingProgress.put(k, v)
                    }
                }
                k.startsWith("tts_speed_") || k.startsWith("tts_pitch_") || k.startsWith("tts_voice_") -> {
                    when (v) {
                        is String -> ttsPresets.put(k, v)
                        is Float -> ttsPresets.put(k, v.toDouble())
                    }
                }
                k.startsWith(LOOK_PREFIX) -> novelLooks.put(k, if (v is Float) v.toDouble() else v)
            }
        }
        root.put("readingProgress", readingProgress)
        root.put("ttsPresets", ttsPresets)
        root.put("novelLooks", novelLooks)

        // Spoken pronunciation rules (global + per-book)
        val pronObj = JSONObject()
        val globalArr = JSONArray()
        for (r in PronunciationRules.load(context, null)) {
            globalArr.put(JSONObject().put("w", r.written).put("s", r.spoken).put("ww", r.wholeWord).put("at", r.updatedAt))
        }
        pronObj.put("global", globalArr)
        val booksPronObj = JSONObject()
        for (b in books) {
            val rules = PronunciationRules.load(context, b.id)
            if (rules.isNotEmpty()) {
                val arr = JSONArray()
                for (r in rules) arr.put(JSONObject().put("w", r.written).put("s", r.spoken).put("ww", r.wholeWord).put("at", r.updatedAt))
                booksPronObj.put(b.id, arr)
            }
        }
        pronObj.put("books", booksPronObj)
        root.put("pronunciationRules", pronObj)

        // Smart Audio Queue ("Up Next")
        val queueArr = JSONArray()
        for (bid in AudioQueueManager.load(context)) queueArr.put(bid)
        root.put("audioQueue", queueArr)

        // Key App & Reader Settings
        val settingsObj = JSONObject()
        for (k in BACKUP_SETTING_KEYS) {
            val v = allPrefs[k] ?: continue
            when (v) {
                is Boolean -> settingsObj.put(k, v)
                is Int -> settingsObj.put(k, v)
                is Long -> settingsObj.put(k, v)
                is Float -> settingsObj.put(k, v.toDouble())
                is String -> settingsObj.put(k, v)
            }
        }
        root.put("appSettings", settingsObj)

        // Custom Site Plugins
        val pluginsObj = JSONObject()
        val pluginDir = File(context.filesDir, "plugins")
        if (pluginDir.exists() && pluginDir.isDirectory) {
            pluginDir.listFiles { f -> f.isFile && f.extension.equals("json", ignoreCase = true) }?.forEach { file ->
                runCatching { pluginsObj.put(file.name, file.readText(Charsets.UTF_8)) }
            }
        }
        root.put("customPlugins", pluginsObj)
    }

    fun restoreExtrasFromJson(context: Context, root: JSONObject) {
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        val editor = prefs.edit()

        // Reading positions (only overwrite a book's progress if backup is newer or local has none)
        root.optJSONObject("readingProgress")?.let { prog ->
            val keysToSkip = HashSet<String>()
            for (k in prog.keys()) {
                if (k.startsWith("progress_at_")) {
                    val bookId = k.removePrefix("progress_at_")
                    val backupAt = prog.optLong(k, 0L)
                    val localAt = prefs.getLong(k, 0L)
                    if (localAt > backupAt) {
                        keysToSkip.add(bookId)
                    }
                }
            }
            for (k in prog.keys()) {
                if (!k.startsWith("progress_at_") && !k.startsWith("progress_chapter_") &&
                    !k.startsWith("progress_para_") && k !in setOf("active_reading_book_id",
                        "active_reading_chapter_id", "active_reading_para_index")) continue
                val bookId = when {
                    k.startsWith("progress_chapter_") -> k.removePrefix("progress_chapter_")
                    k.startsWith("progress_at_") -> k.removePrefix("progress_at_")
                    k.startsWith("progress_para_") -> {
                        val rest = k.removePrefix("progress_para_")
                        keysToSkip.firstOrNull { rest.startsWith("${it}_") }
                    }
                    else -> null
                }
                if (bookId != null && bookId in keysToSkip) continue
                val v = prog.opt(k)
                when {
                    k.startsWith("progress_at_") -> editor.putLong(k, prog.optLong(k, 0L))
                    k.startsWith("progress_para_") || k == "active_reading_para_index" -> editor.putInt(k, prog.optInt(k, 0))
                    v is String -> editor.putString(k, v)
                    else -> continue
                }
            }
        }

        // Per-book TTS presets
        root.optJSONObject("ttsPresets")?.let { tts ->
            for (k in tts.keys()) {
                when {
                    k.startsWith("tts_speed_") || k.startsWith("tts_pitch_") -> {
                        val f = tts.optDouble(k, -1.0).toFloat()
                        if (f > 0f) editor.putFloat(k, f)
                    }
                    k.startsWith("tts_voice_") -> {
                        val s = tts.optString(k)
                        if (s.isNotBlank()) editor.putString(k, s)
                    }
                }
            }
        }

        // Per-novel reading looks
        root.optJSONObject("novelLooks")?.let { looks ->
            for (k in looks.keys()) {
                if (!k.startsWith(LOOK_PREFIX)) continue
                val v = looks.opt(k)
                when {
                    BACKUP_FLOAT_SETTING_KEYS.any { k.endsWith("_$it") } -> if (v is Number) editor.putFloat(k, v.toFloat())
                    v is Boolean -> editor.putBoolean(k, v)
                    v is Number -> editor.putInt(k, v.toInt())
                    // A font file stays on the phone it was added to.
                    v is String -> if (!k.endsWith("_reader_custom_font_path")) editor.putString(k, v)
                }
            }
        }

        // Key App & Reader Settings (with backwards-compatible fallback for Build 111 key aliases)
        root.optJSONObject("appSettings")?.let { s ->
            if (!s.has("auto_download_next") && s.has("auto_download_next_enabled")) {
                editor.putBoolean("auto_download_next", s.optBoolean("auto_download_next_enabled"))
            }
            if (!s.has("tts_speed") && s.has("tts_speech_rate")) {
                editor.putFloat("tts_speed", s.optDouble("tts_speech_rate").toFloat())
            }
            for (k in BACKUP_SETTING_KEYS) {
                if (!s.has(k)) continue
                when (k) {
                    in BACKUP_FLOAT_SETTING_KEYS -> editor.putFloat(k, s.optDouble(k).toFloat())
                    in BACKUP_INT_SETTING_KEYS -> editor.putInt(k, s.optInt(k))
                    in BACKUP_BOOL_SETTING_KEYS -> editor.putBoolean(k, s.optBoolean(k))
                    else -> editor.putString(k, s.optString(k))
                }
            }
        }
        editor.apply()

        // Spoken pronunciation rules (clear any tombstone and bump updatedAt if previously deleted so sync keeps them)
        val pronDeleted = PronunciationRules.deletedMap(context)
        val pronRestoreNow = System.currentTimeMillis()
        root.optJSONObject("pronunciationRules")?.let { pron ->
            fun mergeArr(bookId: String?, arr: JSONArray?) {
                if (arr == null) return
                val existing = PronunciationRules.load(context, bookId).map { it.written.lowercase() }.toHashSet()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val w = o.optString("w").trim()
                    if (w.isNotEmpty() && existing.add(w.lowercase())) {
                        val delAt = pronDeleted.optLong(PronunciationRules.ruleKey(bookId, w), 0L)
                        val backupAt = o.optLong("at", 0L)
                        val restoredAt = if (delAt > 0L) maxOf(pronRestoreNow, delAt + 1) else backupAt
                        PronunciationRules.addOrUpdate(
                            context,
                            bookId,
                            PronunciationRules.Rule(w, o.optString("s").trim(), o.optBoolean("ww", true), restoredAt)
                        )
                    }
                }
            }
            mergeArr(null, pron.optJSONArray("global"))
            pron.optJSONObject("books")?.let { byBook ->
                for (bookId in byBook.keys()) {
                    mergeArr(bookId, byBook.optJSONArray(bookId))
                }
            }
        }

        // Up Next Audio Queue
        root.optJSONArray("audioQueue")?.let { q ->
            for (i in 0 until q.length()) {
                val bid = q.optString(i)
                if (bid.isNotBlank()) AudioQueueManager.enqueue(context, bid)
            }
        }

        // Validate like manual imports. Never overwrite existing files or shadow bundled sites.
        root.optJSONObject("customPlugins")?.let { plugins ->
            val manager = com.example.data.plugin.PluginManager(context)
            val installed = manager.loadPlugins().map { it.id }.toMutableSet()
            val dir = File(context.filesDir, "plugins").apply { mkdirs() }
            val skipped = mutableListOf<String>()
            for (name in plugins.keys()) {
                runCatching {
                    val json = plugins.getString(name)
                    val cfg = manager.validatePluginJson(json)
                    require(installed.add(cfg.id))
                    val target = File(dir, "${cfg.id}.json")
                    require(!target.exists())
                    val temp = File.createTempFile("addon", ".part", dir)
                    try {
                        temp.writeText(JSONObject(json).put("isEnabled", false).toString())
                        check(temp.renameTo(target))
                    } finally { temp.delete() }
                }.onFailure { skipped += name }
            }
            if (skipped.isNotEmpty()) android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, "Skipped conflicting or invalid add-ons: " +
                    skipped.take(5).joinToString(), android.widget.Toast.LENGTH_LONG).show()
            }
        }

        refreshRunningApp(context)
    }

    /** Makes changed settings and site add-ons show right away, without restarting. */
    fun refreshRunningApp(context: Context) {
        runCatching {
            val app = context.applicationContext as? android.app.Application
            if (app != null) {
                val container = com.example.NovelHoarderApp.getContainer(app)
                container.settings.reloadFromPrefs()
                container.tts.reloadFromPrefs()
                container.pluginManager.loadPlugins()
            }
        }
    }

    /** True for the saved values a backup carries: reading places, voices per novel and settings. */
    fun isBackedUp(key: String): Boolean = key in BACKUP_SETTING_KEYS || key.startsWith("active_reading_") ||
        key.startsWith("progress_chapter_") || key.startsWith("progress_para_") || key.startsWith("progress_at_") ||
        key.startsWith("tts_speed_") || key.startsWith("tts_pitch_") || key.startsWith("tts_voice_") || key.startsWith(LOOK_PREFIX)

    /** Starts the saved font, size and colours of one novel ("look_<novel>_<setting>"). */
    const val LOOK_PREFIX = "look_"

    private val BACKUP_FLOAT_SETTING_KEYS = setOf(
        "reader_line_height", "reader_letter_spacing", "reader_word_spacing",
        "reading_guide_opacity", "tts_speed", "tts_pitch"
    )
    private val BACKUP_INT_SETTING_KEYS = setOf(
        "reader_font_size", "reader_margin", "reader_paragraph_spacing",
        "user_reading_wpm", "rsvp_wpm", "reading_guide_height",
        "update_check_interval_hours", "reader_extra_dim_percent",
        "keep_last_read_chapters_count", "default_toc_batch_size",
        "request_delay_ms", "chapter_timeout_seconds", "batch_size",
        "tts_sleep_timer_minutes", "tts_volume_extra_minutes"
    )
    private val BACKUP_BOOL_SETTING_KEYS = setOf(
        "auto_download_next", "source_fallback_enabled", "auto_fetch_while_reading",
        "reader_page_turn_mode", "reader_first_line_indent_enabled",
        "reader_justification_enabled", "reader_hyphenation_enabled", "reader_ambient_sync_enabled",
        "reader_tap_zones_enabled", "reader_keep_screen_on_enabled", "aggressive_clean_default",
        "enable_reading_stats", "enable_bionic_reading", "bionic_reading_active",
        "enable_rsvp_speed_reading", "enable_volume_keys_nav", "enable_tap_zones_custom",
        "enable_reading_guide", "enable_auto_check_updates", "auto_grab_new_chapters",
        "update_check_wifi_only", "enable_auto_apply_text_rules", "reader_extra_dim_enabled",
        "watermark_removal_enabled", "auto_prune_read_chapters_enabled",
        "tts_speech_cleaner_enabled", "tts_skip_stat_boxes",
        "tts_sleep_timer_fade_out", "tts_volume_extends", "tts_skip_by_paragraph", "focus_mode", "tts_auto_scroll"
    )
    private val BACKUP_STRING_SETTING_KEYS = setOf(
        "selected_theme", "reader_theme", "reader_font_family", "reader_paging_mode",
        "tts_selected_voice", "reading_guide_color", "library_sort", "library_view",
        "chapter_numbering_mode", "default_toc_subdivision_mode", "custom_watermark_phrases",
        "tap_zone_tl", "tap_zone_tc", "tap_zone_tr", "tap_zone_ml", "tap_zone_mc", "tap_zone_mr",
        "tap_zone_bl", "tap_zone_bc", "tap_zone_br"
    )
    private val BACKUP_SETTING_KEYS = BACKUP_FLOAT_SETTING_KEYS + BACKUP_INT_SETTING_KEYS +
        BACKUP_BOOL_SETTING_KEYS + BACKUP_STRING_SETTING_KEYS

}
