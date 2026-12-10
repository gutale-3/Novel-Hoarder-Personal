package com.example.util

import android.content.Context

/**
 * Spoken-only TTS cleaner for MTL & LitRPG web novels.
 *
 * Never modifies displayed chapter text — only cleans paragraphs right before they are handed
 * to Android TextToSpeech so robotic punctuation runs, divider bars, raw URLs, and optional
 * LitRPG status boxes don't ruin listening.
 */
object TtsSpeechCleaner {

    private const val PREFS = "novel_hoarder_prefs"
    private const val KEY_ENABLED = "tts_speech_cleaner_enabled"
    private const val KEY_SKIP_STAT_BOXES = "tts_skip_stat_boxes"

    // Pure decorative separator lines: "======", "***", "---", "~~~", "• • •", "___"
    private val PURE_DIVIDER_RE = Regex("^[\\s=*\\-~_•·◊◆◇★☆#/+|\\\\.…—–·]+$")

    // Inline runs of 3+ decorative characters that Android TTS reads literally ("equals equals equals")
    private val INLINE_DECORATION_RE = Regex("[=*~_#<>]{3,}|-{3,}|\\.{4,}")

    // Bare URLs that TTS spells out awkwardly
    private val URL_RE = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)

    // Common MTL / web-novel abbreviations -> natural speech
    private val LV_RE = Regex("\\b(?:Lv|Lvl)\\.?\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val CH_RE = Regex("\\b(?:Ch|Chap)\\.\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val VOL_RE = Regex("\\bVol\\.\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val NO_RE = Regex("\\bNo\\.\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val PLUS_NUM_RE = Regex("(\\d[\\d,.]*)\\+(?!\\d)")
    private val TL_NOTE_RE = Regex("^(?:TL|TN)\\s*:\\s*", RegexOption.IGNORE_CASE)
    private val ED_NOTE_RE = Regex("^(?:ED|PR)\\s*:\\s*", RegexOption.IGNORE_CASE)

    // LitRPG / System status box indicators
    private val STAT_LABEL_RE = Regex(
        "\\b(?:HP|MP|SP|XP|EXP|STR|AGI|DEX|INT|VIT|WIS|LUK|ATK|DEF|AGI|STA|END|PER|CHA|LV|LVL|LEVEL|CLASS|TITLE|SKILLS?|STATS?|STATUS|ATTRIBUTES?)\\s*[:=]",
        RegexOption.IGNORE_CASE
    )
    private val BRACKET_LINE_RE = Regex("^\\s*[\\[【〈《].*[\\]】〉》]\\s*$")

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isSkipStatBoxes(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SKIP_STAT_BOXES, false)

    fun setSkipStatBoxes(context: Context, skip: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SKIP_STAT_BOXES, skip).apply()
    }

    /**
     * Cleans a single paragraph for Android TTS playback.
     * Returns an empty string when the paragraph should be skipped completely in audio.
     */
    fun cleanForSpeech(
        paragraph: String,
        enabled: Boolean,
        skipStatBoxes: Boolean
    ): String {
        val trimmed = paragraph.trim()
        if (trimmed.isEmpty()) return ""
        if (!enabled && !skipStatBoxes) return trimmed

        if (enabled && isDecorativeDivider(trimmed)) return ""
        if (skipStatBoxes && looksLikeStatBoxLine(trimmed)) return ""
        if (!enabled) return trimmed

        var out = trimmed
        out = URL_RE.replace(out, "")
        out = INLINE_DECORATION_RE.replace(out, " ")
        out = LV_RE.replace(out) { "Level ${it.groupValues[1]}" }
        out = CH_RE.replace(out) { "Chapter ${it.groupValues[1]}" }
        out = VOL_RE.replace(out) { "Volume ${it.groupValues[1]}" }
        out = NO_RE.replace(out) { "Number ${it.groupValues[1]}" }
        out = PLUS_NUM_RE.replace(out) { "${it.groupValues[1]} plus" }
        out = TL_NOTE_RE.replace(out, "Translator note: ")
        out = ED_NOTE_RE.replace(out, "Editor note: ")
        out = out.replace("……", "... ").replace("——", " — ")
        out = out.replace(Regex("\\s{2,}"), " ").trim()

        if (out.isEmpty() || isDecorativeDivider(out)) return ""
        return out
    }

    fun isDecorativeDivider(line: String): Boolean {
        val t = line.trim()
        if (t.isEmpty()) return true
        // Must have zero letters/digits to be a pure divider
        if (t.any { it.isLetterOrDigit() }) return false
        return PURE_DIVIDER_RE.matches(t)
    }

    fun looksLikeStatBoxLine(line: String): Boolean {
        val t = line.trim()
        if (t.isEmpty()) return false
        // Markdown / ASCII table rows with 2+ pipes
        if (t.count { it == '|' } >= 2) return true
        // Explicit stat line like "HP: 1200/1200 | MP: 500" or "[STR: 45, AGI: 32]"
        val statMatches = STAT_LABEL_RE.findAll(t).count()
        if (statMatches >= 2) return true
        if (statMatches == 1 && t.length <= 120 && (BRACKET_LINE_RE.matches(t) || t.startsWith("•") || t.startsWith("-") || t.contains("/"))) {
            return true
        }
        // Pure short system bracket header like "[Status Window]" or "[System Notification]"
        if (BRACKET_LINE_RE.matches(t) && t.length <= 80 && t.lowercase().let {
                it.contains("status") || it.contains("system") || it.contains("stat") || it.contains("attribute") || it.contains("level up")
            }
        ) {
            return true
        }
        return false
    }
}
