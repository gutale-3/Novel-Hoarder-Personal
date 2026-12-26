package com.example.viewmodel
import android.util.Log
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.service.TtsPlaybackService
import com.example.util.AudioFocusHelper
import com.example.util.AudioQueueManager
import com.example.util.PronunciationRules
import com.example.util.TtsListeningHistory
import com.example.util.WatermarkCleaner
import kotlinx.coroutines.*
import java.io.File
import java.util.Locale

internal fun TtsPlaybackManager.buildSpeechUnits(paragraphs: List<String>, startParagraph: Int, pronunciationRules: List<PronunciationRules.Rule>): List<TtsPlaybackManager.SpeechUnit> {
    val maxLen = try {
        TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500) - 100
    } catch (_: Throwable) {
        3800
    }

    val cleanerOn = com.example.util.TtsSpeechCleaner.isEnabled(application)
    val skipStats = com.example.util.TtsSpeechCleaner.isSkipStatBoxes(application)

    val units = mutableListOf<TtsPlaybackManager.SpeechUnit>()
    paragraphs.forEachIndexed { idx, rawParagraph ->
        if (idx < startParagraph) return@forEachIndexed
        val cleaned = com.example.util.TtsSpeechCleaner.cleanForSpeech(rawParagraph, cleanerOn, skipStats)
        if (cleaned.isBlank()) return@forEachIndexed
        val paragraph = PronunciationRules.apply(cleaned, pronunciationRules)
        if (paragraph.isBlank()) return@forEachIndexed
        if (paragraph.length <= maxLen) {
            units.add(TtsPlaybackManager.SpeechUnit(idx, paragraph))
            return@forEachIndexed
        }
        var remaining = paragraph
        while (remaining.isNotEmpty()) {
            if (remaining.length <= maxLen) {
                units.add(TtsPlaybackManager.SpeechUnit(idx, remaining))
                break
            }
            val sentenceCut = remaining.lastIndexOf('.', maxLen)
            val spaceCut = remaining.lastIndexOf(' ', maxLen)
            val cut = when {
                sentenceCut > maxLen / 2 -> sentenceCut + 1
                spaceCut > maxLen / 2 -> spaceCut
                else -> maxLen
            }
            units.add(TtsPlaybackManager.SpeechUnit(idx, remaining.substring(0, cut).trim()))
            remaining = remaining.substring(cut).trim()
        }
    }
    return units
}

internal fun TtsPlaybackManager.queueNextUnits() {
    if (!ttsIsPlaying || ttsIsPaused) {
        return
    }
    val end = minOf(nextUnitToQueue + TtsPlaybackManager.QUEUE_WINDOW_SIZE, speechUnits.size)
    while (nextUnitToQueue < end) {
        if (!ttsIsPlaying || ttsIsPaused) {
            return
        }
        val unit = speechUnits.getOrNull(nextUnitToQueue) ?: break
        val id = "unit_${activeChapterKey}#${nextUnitToQueue}#${unit.paragraphIndex}"
        val params = android.os.Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, ttsVolumeMultiplier)
        }
        val res = tts?.speak(unit.text, TextToSpeech.QUEUE_ADD, params, id)
        if (res == TextToSpeech.ERROR) {
            if (selectedVoiceId != "default_system") {
                addLog("Warning: Voice '$selectedVoiceId' rejected speech unit. Auto-recovering to System Default voice.")
                selectedVoiceId = "default_system"
                try { tts?.language = Locale.getDefault() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to fall back to default TTS locale", e) }
                val retryRes = tts?.speak(unit.text, TextToSpeech.QUEUE_ADD, params, id)
                if (retryRes != TextToSpeech.ERROR) {
                    nextUnitToQueue++
                    continue
                }
            }
            if (nextUnitToQueue == 0) {
                addLog("Warning: tts.speak rejected speech unit. Reinitializing engine...")
                isTtsReady = false
                try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to shut down TTS engine", e) }
                tts = null
                initTts {
                    coroutineScope.launch(Dispatchers.Main) {
                        if (!ttsIsPlaying || ttsIsPaused) return@launch
                        val bk = ttsPlayingBook
                        val ch = ttsPlayingChapter
                        if (bk != null && ch != null) {
                            speak(ch.content, bk, ch, ttsActiveParagraphIndex ?: 0)
                        }
                    }
                }
                return
            }
        }
        nextUnitToQueue++
    }
}

internal fun TtsPlaybackManager.parseUnitIndex(utteranceId: String): Int? {
    if (!utteranceId.startsWith("unit_")) return null
    return utteranceId.split("#").getOrNull(1)?.toIntOrNull()
}

internal fun TtsPlaybackManager.parseParagraphIndex(utteranceId: String): Int? {
    if (!utteranceId.startsWith("unit_")) return null
    return utteranceId.split("#").getOrNull(2)?.toIntOrNull()
}

internal fun TtsPlaybackManager.speakImpl(text: String, book: BookEntity, chapter: ChapterEntity, startFromParagraphIndex: Int = -1) {
    onSpeakStarted?.invoke()

    // Apply per-novel voice, speed, and pitch presets if the user customized them for this book.
    val bookSpeed = prefs.getFloat("tts_speed_${book.id}", -1f)
    if (bookSpeed > 0f) ttsSpeed = bookSpeed
    val bookPitch = prefs.getFloat("tts_pitch_${book.id}", -1f)
    if (bookPitch > 0f) ttsPitch = bookPitch
    val bookVoiceId = prefs.getString("tts_voice_${book.id}", null)
    if (!bookVoiceId.isNullOrBlank() && !isLegacyRemovedVoice(bookVoiceId) && bookVoiceId != selectedVoiceId) {
        ttsVoices.find { it.id == bookVoiceId }?.let { opt ->
            selectedVoiceId = opt.id
            applyVoiceToEngine(opt)
        }
    }

    TtsPlaybackService.updateWakeLock(true)

    if (!audioFocusHelper.requestFocus()) {
        addLog("Audio focus unavailable right now — starting playback anyway.")
    }

    // Save chapter progress & mark chapter as read
    coroutineScope.launch(Dispatchers.IO) {
        saveBookPosition(book.id, chapter)
        repository.updateChapterReadStatus(chapter.id, true)
    }

    ttsPlayingBook = book
    ttsPlayingChapter = chapter
    ttsIsPlaying = true
    ttsIsPaused = false
    ttsActiveParagraphIndex = if (startFromParagraphIndex < 0) -1 else startFromParagraphIndex
    saveTtsProgress(notify = false)
    loadResumableTtsSession()

    if (sleepTimerMinutes > 0 && sleepTimerJob?.isActive != true) {
        startSleepTimerCountdown()
    }

    initTts {
        coroutineScope.launch(Dispatchers.Main) {
            if (!ttsIsPlaying || ttsPlayingChapter?.id != chapter.id) {
                return@launch
            }

            // Re-apply selected voice & parameters cleanly on engine ready.
            ttsVoices.find { it.id == selectedVoiceId }?.let { applyVoiceToEngine(it) }
            try {
                if (tts?.language == null) {
                    tts?.language = Locale.getDefault()
                }
            } catch (_: Exception) {
                try { tts?.language = Locale.US } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to fall back to Locale.US for TTS", e) }
            }

            tts?.setPitch(ttsPitch)
            tts?.setSpeechRate(ttsSpeed)

            val glossary = repository.getGlossary(book.id)
            val glossaryApplied = repository.applyGlossary(text, glossary)
            val cleanText = if (settings.enableAutoApplyTextRules) {
                val replacementRules = repository.getReplacementRulesForBook(book.id)
                repository.applyReplacementRules(glossaryApplied, replacementRules)
            } else {
                glossaryApplied
            }
            val pronunciationRules = PronunciationRules.loadEffective(application, book.id)

            val baseParagraphs = cleanText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            val rawParagraphs = WatermarkCleaner.cleanParagraphs(
                paragraphs = baseParagraphs,
                enabled = prefs.getBoolean("watermark_removal_enabled", true),
                customPhrases = (prefs.getString("custom_watermark_phrases", "") ?: "")
                    .split("\n", ",").map { it.trim() }.filter { it.isNotEmpty() }
            )
            ttsTotalParagraphs = rawParagraphs.size

            tts?.stop()

            val startIdx = if (startFromParagraphIndex < 0) 0 else startFromParagraphIndex
            speechUnits = buildSpeechUnits(rawParagraphs, startIdx, pronunciationRules)
            nextUnitToQueue = 0
            activeChapterKey = chapter.id

            var consecutiveFailures = 0

            fun handleUtteranceError(utteranceId: String?, errorCode: Int) {
                consecutiveFailures++
                addLog("TTS utterance error on $utteranceId (code $errorCode, consecutive: $consecutiveFailures)")
                if (consecutiveFailures in 2..4 && selectedVoiceId != "default_system") {
                    addLog("Voice '$selectedVoiceId' encountered errors. Auto-switching to System Default voice.")
                    coroutineScope.launch(Dispatchers.Main) {
                        selectedVoiceId = "default_system"
                        try { tts?.language = Locale.getDefault() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to fall back to default TTS locale", e) }
                        consecutiveFailures = 0
                        queueNextUnits()
                    }
                    return
                }
                if (consecutiveFailures >= 5) {
                    coroutineScope.launch(Dispatchers.Main) {
                        addLog("5 consecutive speech utterance errors — stopping playback.")
                        stopTts()
                    }
                }
            }

            tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    consecutiveFailures = 0
                    if (!ttsIsPlaying || ttsIsPaused) return
                    if (utteranceId != null) {
                        val paraIdx = parseParagraphIndex(utteranceId)
                        if (paraIdx != null) {
                            coroutineScope.launch(Dispatchers.Main) {
                                if (!ttsIsPlaying || ttsIsPaused) return@launch
                                ttsActiveParagraphIndex = paraIdx
                                val now = System.currentTimeMillis()
                                if (now - lastPersistMs >= TtsPlaybackManager.PERSIST_INTERVAL_MS) {
                                    lastPersistMs = now
                                    saveTtsProgress(notify = false)
                                    loadResumableTtsSession()
                                }
                                if (now - lastNotificationMs >= TtsPlaybackManager.NOTIFICATION_INTERVAL_MS) {
                                    lastNotificationMs = now
                                    showTtsNotification()
                                }
                            }
                        } else if (utteranceId.startsWith("title_")) {
                            coroutineScope.launch(Dispatchers.Main) {
                                if (!ttsIsPlaying || ttsIsPaused) return@launch
                                ttsActiveParagraphIndex = -1
                                saveTtsProgress(notify = false)
                                loadResumableTtsSession()
                            }
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    consecutiveFailures = 0
                    if (!ttsIsPlaying || ttsIsPaused) return
                    if (utteranceId != null) {
                        val unitIdx = parseUnitIndex(utteranceId)
                        if (unitIdx != null) {
                            if (unitIdx >= speechUnits.size - 1) {
                                coroutineScope.launch(Dispatchers.Main) {
                                    if (!ttsIsPlaying || ttsIsPaused) return@launch
                                    if (sleepTimerMinutes == -1) {
                                        addLog("End of chapter reached for sleep timer. Pausing playback.")
                                        recordBreadcrumb("End of chapter")
                                        pauseTts()
                                    } else {
                                        playNextChapterTts()
                                    }
                                }
                            } else if (unitIdx >= nextUnitToQueue - TtsPlaybackManager.QUEUE_REFILL_THRESHOLD) {
                                coroutineScope.launch(Dispatchers.Main) {
                                    if (!ttsIsPlaying || ttsIsPaused) return@launch
                                    queueNextUnits()
                                }
                            }
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (!ttsIsPlaying || ttsIsPaused) return
                    handleUtteranceError(utteranceId, -1)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (!ttsIsPlaying || ttsIsPaused) return
                    handleUtteranceError(utteranceId, errorCode)
                }
            })

            var speakResult = TextToSpeech.SUCCESS
            if (startFromParagraphIndex < 0) {
                val spokenTitle = PronunciationRules.apply(chapter.title, pronunciationRules)
                speakResult = tts?.speak(spokenTitle, TextToSpeech.QUEUE_ADD, null, "title_${chapter.id}") ?: TextToSpeech.ERROR
                ttsActiveParagraphIndex = -1
            } else {
                ttsActiveParagraphIndex = startFromParagraphIndex
            }

            if (speakResult == TextToSpeech.ERROR) {
                addLog("Warning: TextToSpeech.speak() returned ERROR. Attempting auto-recovery...")
                isTtsReady = false
                try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to shut down TTS engine", e) }
                tts = null
                initTts {
                    coroutineScope.launch(Dispatchers.Main) {
                        speak(text, book, chapter, startFromParagraphIndex)
                    }
                }
                return@launch
            }

            queueNextUnits()
            showTtsNotification()
        }
    }
}

/**
 * Updates only the reading position, on a fresh copy of the book: the book captured when
 * playback started is stale, and writing it back would undo downloads and edits made since.
 */
internal suspend fun TtsPlaybackManager.saveBookPosition(bookId: String, chapter: ChapterEntity) {
    val fresh = repository.getBook(bookId) ?: return
    repository.updateBook(
        fresh.copy(
            lastReadChapterId = chapter.id,
            lastReadChapterNumber = maxOf(fresh.lastReadChapterNumber, chapter.chapterNumber)
        )
    )
}

/** Attempts to advance playback into the next queued novel ("Up Next") when the current book ends. */
internal suspend fun TtsPlaybackManager.tryAdvanceToQueuedBook(finishedBookId: String): Boolean {
    while (true) {
        val nextBookId = AudioQueueManager.popNext(application, excludeBookId = finishedBookId) ?: return false
        val nextBook = repository.getBook(nextBookId) ?: continue
        val nextChapters = repository.getChapters(nextBook.id)
        if (nextChapters.isEmpty()) continue
        val savedChapterId = prefs.getString("progress_chapter_${nextBook.id}", null) ?: nextBook.lastReadChapterId
        val targetChapter = nextChapters.find { it.id == savedChapterId && it.content.isNotBlank() }
            ?: nextChapters.firstOrNull { !it.isRead && it.content.isNotBlank() }
            ?: nextChapters.firstOrNull { it.content.isNotBlank() }
            ?: continue
        val savedPara = prefs.getInt("progress_para_${nextBook.id}_${targetChapter.id}", 0)
        addLog("Up Next queue: continuing with \"${nextBook.title}\" (${targetChapter.title}).")
        withContext(Dispatchers.Main) {
            speak(targetChapter.content, nextBook, targetChapter, startFromParagraphIndex = if (savedPara > 0) savedPara else -1)
        }
        return true
    }
}

internal fun TtsPlaybackManager.playNextChapterTtsImpl() {
    if (!ttsIsPlaying && !ttsIsPaused) return
    val book = ttsPlayingBook ?: return
    val currentChapter = ttsPlayingChapter ?: return
    recordBreadcrumb("Before next ch.")

    coroutineScope.launch(Dispatchers.IO) {
        val freshBook = repository.getBook(book.id) ?: book
        val chapters = repository.getChapters(book.id)
        val currentIdx = chapters.indexOfFirst { it.id == currentChapter.id }
        if (currentIdx != -1 && currentIdx < chapters.size - 1) {
            var nextChapter = chapters[currentIdx + 1]
            if (nextChapter.content.isBlank()) {
                scraping.downloadSingleChapter(nextChapter)
                nextChapter = repository.getChapter(nextChapter.id) ?: nextChapter
            }
            if (nextChapter.content.isBlank()) {
                if (!tryAdvanceToQueuedBook(book.id)) {
                    addLog("Next chapter couldn't be downloaded; stopping read-aloud.")
                    withContext(Dispatchers.Main) { stopTts() }
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                speak(nextChapter.content, freshBook, nextChapter)
            }
        } else {
            if (!tryAdvanceToQueuedBook(book.id)) {
                withContext(Dispatchers.Main) {
                    stopTts()
                }
            }
        }
    }
}

internal fun TtsPlaybackManager.playPreviousChapterTtsImpl() {
    val book = ttsPlayingBook ?: return
    val currentChapter = ttsPlayingChapter ?: return
    recordBreadcrumb("Before prev ch.")

    coroutineScope.launch(Dispatchers.IO) {
        val freshBook = repository.getBook(book.id) ?: book
        val chapters = repository.getChapters(book.id)
        val currentIdx = chapters.indexOfFirst { it.id == currentChapter.id }
        if (currentIdx > 0) {
            val prev = chapters[currentIdx - 1]
            withContext(Dispatchers.Main) {
                speak(prev.content, freshBook, prev)
            }
        } else {
            withContext(Dispatchers.Main) {
                speak(currentChapter.content, freshBook, currentChapter, startFromParagraphIndex = -1)
            }
        }
    }
}

internal fun TtsPlaybackManager.pauseTtsImpl(abandonFocus: Boolean = true, isTransientFocusLoss: Boolean = false) {
    if (!isTransientFocusLoss) {
        recordBreadcrumb("Paused")
    }
    ttsIsPlaying = false
    ttsIsPaused = true
    TtsPlaybackService.updateWakeLock(false)

    tts?.stop()
    speechUnits = emptyList()
    nextUnitToQueue = 0

    if (abandonFocus) {
        audioFocusHelper.abandonFocus()
    }
    saveTtsProgress(notify = true)
    loadResumableTtsSession()

    if (!isTransientFocusLoss) {
        triggerQuickCloudSync()
        cancelExactSleepAlarm()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (sleepTimerMinutes > 0) {
            if (sleepTimerAutoRestart) {
                sleepTimerRemainingSeconds = sleepTimerMinutes * 60
                sleepTimerTargetElapsedRealtime = null
            } else {
                sleepTimerTargetElapsedRealtime?.let { target ->
                    val remMs = target - SystemClock.elapsedRealtime()
                    sleepTimerRemainingSeconds = maxOf(0, (remMs / 1000L).toInt())
                }
                sleepTimerTargetElapsedRealtime = null
            }
        }
    }
}

internal fun TtsPlaybackManager.triggerQuickCloudSync() {
    coroutineScope.launch(Dispatchers.IO) {
        runCatching {
            val sync = com.example.NovelHoarderApp.getContainer(application).cloudSync
            if (sync.isEnabled) sync.syncNow()
        }
    }
}

internal fun TtsPlaybackManager.resumeTtsImpl(isTransientFocusGain: Boolean = false) {
    applyTtsVolume(1.0f)
    TtsPlaybackService.updateWakeLock(true)

    if (sleepTimerMinutes > 0) {
        if (!isTransientFocusGain && sleepTimerAutoRestart && (sleepTimerRemainingSeconds == null || (sleepTimerRemainingSeconds ?: 0) <= 0)) {
            sleepTimerRemainingSeconds = sleepTimerMinutes * 60
        }
        startSleepTimerCountdown()
    }
    val book = ttsPlayingBook
    val chapter = ttsPlayingChapter
    if (book != null && chapter != null) {
        speak(chapter.content, book, chapter, startFromParagraphIndex = ttsActiveParagraphIndex ?: 0)
    } else {
        resumeLastSession()
    }
}

internal fun TtsPlaybackManager.stopTtsImpl() {
    // Persist final chapter & paragraph BEFORE clearing TTS state so returning to the app
    // stays right where listening stopped instead of jumping back to an earlier chapter.
    val finalBook = ttsPlayingBook
    val finalChapter = ttsPlayingChapter
    val finalPara = (ttsActiveParagraphIndex ?: 0).coerceAtLeast(0)
    if (finalBook != null && finalChapter != null) {
        recordBreadcrumb("Stopped", finalBook, finalChapter, finalPara)
        prefs.edit()
            .putInt("progress_para_${finalBook.id}_${finalChapter.id}", finalPara)
            .putString("progress_chapter_${finalBook.id}", finalChapter.id)
            .putLong("progress_at_${finalBook.id}", System.currentTimeMillis())
            .putString("active_reading_book_id", finalBook.id)
            .putString("active_reading_chapter_id", finalChapter.id)
            .putInt("active_reading_para_index", finalPara)
            .apply()
        coroutineScope.launch(Dispatchers.IO) {
            saveBookPosition(finalBook.id, finalChapter)
            triggerQuickCloudSync()
        }
        runCatching { com.example.background.ContinueReadingWidget.refresh(application) }
    }

    ttsIsPlaying = false
    ttsIsPaused = false
    TtsPlaybackService.updateWakeLock(false)

    tts?.stop()
    speechUnits = emptyList()
    nextUnitToQueue = 0

    audioFocusHelper.abandonFocus()
    ttsPlayingBook = null
    ttsPlayingChapter = null
    ttsActiveParagraphIndex = -1
    dismissTtsNotification()
    clearTtsProgress()
    hasResumableSession = false

    cancelExactSleepAlarm()
    sleepTimerJob?.cancel()
    sleepTimerJob = null
    sleepTimerTargetElapsedRealtime = null

    if (sleepTimerMinutes > 0 && sleepTimerAutoRestart) {
        sleepTimerRemainingSeconds = sleepTimerMinutes * 60
    } else {
        sleepTimerRemainingSeconds = null
    }

    mediaSession?.apply {
        isActive = false
        release()
    }
    mediaSession = null
    TtsPlaybackService.stop(application)
}

internal fun TtsPlaybackManager.saveTtsProgressImpl(notify: Boolean = true) {
    val book = ttsPlayingBook ?: return
    val chapter = ttsPlayingChapter ?: return
    val para = ttsActiveParagraphIndex ?: -1
    val clampedPara = para.coerceAtLeast(0)
    val prevActiveChapter = prefs.getString("active_reading_chapter_id", null)

    prefs.edit()
        .putString("tts_resume_book_id", book.id)
        .putString("tts_resume_chapter_id", chapter.id)
        .putInt("tts_resume_para", para)
        .putBoolean("tts_was_playing", ttsIsPlaying)
        .putInt("progress_para_${book.id}_${chapter.id}", clampedPara)
        .putString("progress_chapter_${book.id}", chapter.id)
        .putLong("progress_at_${book.id}", System.currentTimeMillis()) // listening counts as reading
        .putString("active_reading_book_id", book.id)
        .putString("active_reading_chapter_id", chapter.id)
        .putInt("active_reading_para_index", clampedPara)
        .apply()

    if (prevActiveChapter != chapter.id) {
        runCatching { com.example.background.ContinueReadingWidget.refresh(application) }
    }

    if (lastSavedPositionChapterId != chapter.id) {
        lastSavedPositionChapterId = chapter.id
        coroutineScope.launch(Dispatchers.IO) {
            saveBookPosition(book.id, chapter)
        }
    }

    if (notify) {
        showTtsNotification()
    }
}

internal fun TtsPlaybackManager.clearTtsProgressImpl() {
    prefs.edit()
        .remove("tts_resume_book_id")
        .remove("tts_resume_chapter_id")
        .remove("tts_resume_para")
        .remove("tts_was_playing")
        .apply()
}

internal fun TtsPlaybackManager.loadResumableTtsSessionImpl() {
    val bookId = prefs.getString("tts_resume_book_id", "") ?: ""
    val chapterId = prefs.getString("tts_resume_chapter_id", "") ?: ""
    val para = prefs.getInt("tts_resume_para", -1)
    if (bookId.isNotEmpty() && chapterId.isNotEmpty()) {
        coroutineScope.launch(Dispatchers.IO) {
            val book = repository.getBook(bookId)
            val chapter = repository.getChapter(chapterId)
            if (book != null && chapter != null) {
                withContext(Dispatchers.Main) {
                    resumeBookId = bookId
                    resumeChapterId = chapterId
                    resumeParagraph = para
                    resumeBookName = book.title
                    resumeChapterTitle = chapter.title
                    hasResumableSession = true
                }
            }
        }
    } else {
        hasResumableSession = false
    }
}

internal fun TtsPlaybackManager.resumeLastSessionImpl() {
    val bookId = prefs.getString("tts_resume_book_id", "") ?: ""
    val chapterId = prefs.getString("tts_resume_chapter_id", "") ?: ""
    val para = prefs.getInt("tts_resume_para", -1)
    if (bookId.isNotEmpty() && chapterId.isNotEmpty()) {
        coroutineScope.launch(Dispatchers.IO) {
            val book = repository.getBook(bookId)
            val chapter = repository.getChapter(chapterId)
            if (book != null && chapter != null) {
                withContext(Dispatchers.Main) {
                    speak(chapter.content, book, chapter, startFromParagraphIndex = para)
                }
            }
        }
    }
}

internal fun TtsPlaybackManager.seekToParagraphImpl(index: Int) {
    val book = ttsPlayingBook ?: return
    val chapter = ttsPlayingChapter ?: return
    recordBreadcrumb("Before seek")
    val clampedIndex = index.coerceIn(-1, (ttsTotalParagraphs - 1).coerceAtLeast(0))
    speak(chapter.content, book, chapter, startFromParagraphIndex = clampedIndex)
}

internal fun TtsPlaybackManager.skipParagraphImpl(delta: Int) {
    val current = ttsActiveParagraphIndex ?: -1
    val next = current + delta
    seekToParagraph(next)
}

