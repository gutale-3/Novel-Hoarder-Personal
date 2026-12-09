package com.example.util

import android.content.Context
import com.example.data.local.BookEntity
import com.example.data.local.BookStats
import kotlin.math.roundToInt

/**
 * Estimates remaining Android TTS listening time for a novel using its saved per-novel
 * speech speed (falling back to the global TTS speed) and actual downloaded unread text length.
 */
object ListeningTimeEstimator {

    private const val PREFS = "novel_hoarder_prefs"
    /** Typical Android TTS narration speed at 1.0x in words per minute. */
    const val BASE_TTS_WPM = 165.0
    private const val CHARS_PER_WORD = 5.2
    private const val FALLBACK_WORDS_PER_CHAPTER = 1600.0

    data class Estimate(
        val totalMinutesLeft: Int,
        val offlineMinutesLeft: Int,
        val speed: Float
    ) {
        val label: String?
            get() {
                val mins = if (offlineMinutesLeft > 0) offlineMinutesLeft else totalMinutesLeft
                if (mins <= 0) return null
                val dur = formatDuration(mins)
                val speedSuffix = if (kotlin.math.abs(speed - 1.0f) >= 0.05f) {
                    " at ${formatSpeed(speed)}"
                } else ""
                return "~$dur$speedSuffix"
            }
    }

    fun effectiveSpeed(context: Context, bookId: String): Float {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val perBook = prefs.getFloat("tts_speed_$bookId", -1f)
        val raw = if (perBook > 0f) perBook else prefs.getFloat("tts_speed", 1.0f)
        return raw.coerceIn(0.5f, 3.0f)
    }

    fun estimate(context: Context, book: BookEntity, stats: BookStats?, progress: ReadingProgress): Estimate {
        val speed = effectiveSpeed(context, book.id)
        return estimatePure(
            chaptersLeft = progress.left,
            downloadedUnreadCount = stats?.downloadedUnreadCount ?: 0,
            downloadedUnreadChars = stats?.downloadedUnreadChars ?: 0L,
            speed = speed
        )
    }

    /** Pure calculation for easy unit testing. */
    fun estimatePure(
        chaptersLeft: Int,
        downloadedUnreadCount: Int,
        downloadedUnreadChars: Long,
        speed: Float
    ): Estimate {
        val clampedSpeed = speed.coerceIn(0.5f, 3.0f)
        val effectiveWpm = BASE_TTS_WPM * clampedSpeed

        val offlineWords = if (downloadedUnreadChars > 0L) {
            downloadedUnreadChars / CHARS_PER_WORD
        } else if (downloadedUnreadCount > 0) {
            downloadedUnreadCount * FALLBACK_WORDS_PER_CHAPTER
        } else 0.0

        val offlineMins = if (offlineWords > 0.0) {
            (offlineWords / effectiveWpm).roundToInt().coerceAtLeast(1)
        } else 0

        val totalWords = when {
            chaptersLeft <= 0 -> 0.0
            downloadedUnreadCount > 0 && downloadedUnreadChars > 0L -> {
                val avgWordsPerChap = (offlineWords / downloadedUnreadCount).coerceIn(350.0, 5000.0)
                val remainingUndownloaded = (chaptersLeft - downloadedUnreadCount).coerceAtLeast(0)
                offlineWords + remainingUndownloaded * avgWordsPerChap
            }
            else -> chaptersLeft * FALLBACK_WORDS_PER_CHAPTER
        }

        val totalMins = if (totalWords > 0.0) {
            (totalWords / effectiveWpm).roundToInt().coerceAtLeast(1)
        } else 0

        return Estimate(
            totalMinutesLeft = totalMins,
            offlineMinutesLeft = offlineMins,
            speed = clampedSpeed
        )
    }

    fun formatDuration(minutes: Int): String {
        if (minutes <= 0) return ""
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h == 0 -> "${m}m"
            m == 0 -> "${h}h"
            h >= 20 -> "${h}h"
            else -> "${h}h ${m}m"
        }
    }

    fun formatSpeed(speed: Float): String {
        val formatted = String.format(java.util.Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
        return "${formatted}x"
    }
}
