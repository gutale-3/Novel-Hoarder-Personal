/**
 * Manages native Android TTS audio playback state, foreground service lifecycle, audio focus,
 * notification media controls, sliding-window utterance queuing, sleep timer with volume fade,
 * per-novel voice/speed/pitch presets, spoken-only pronunciation overrides, listening breadcrumbs,
 * and automatic "Up Next" audio queue progression.
 */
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

class TtsPlaybackManager(
    internal val application: Application,
    internal val repository: NovelRepository,
    internal val settings: SettingsManager,
    internal val scraping: ScrapingManager,
    internal val coroutineScope: CoroutineScope
) {
    internal val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)

    var onSpeakStarted: (() -> Unit)? = null

    var focusModeEnabled by mutableStateOf(false)
    var ttsAutoScrollEnabled by mutableStateOf(true)
    var ttsTotalParagraphs by mutableStateOf(0)

    // --- Resumable session state & progress persistence ---
    var hasResumableSession by mutableStateOf(false)
    var resumeBookId by mutableStateOf("")
    var resumeChapterId by mutableStateOf("")
    var resumeParagraph by mutableStateOf(0)
    var resumeBookName by mutableStateOf("")
    var resumeChapterTitle by mutableStateOf("")

    // Text To Speech (TTS) System state (Native Android Voices)
    internal var tts: TextToSpeech? = null
    var isTtsReady by mutableStateOf(false)
    @Volatile
    internal var isInitializingTts = false
    internal val pendingInitCallbacks = mutableListOf<() -> Unit>()
    var ttsVoices by mutableStateOf<List<VoiceOption>>(emptyList())
    var selectedVoiceId by mutableStateOf("default_system")
    var previewingVoiceId by mutableStateOf<String?>(null)

    // TTS Playback state
    var ttsPlayingBook by mutableStateOf<BookEntity?>(null)
    var ttsPlayingChapter by mutableStateOf<ChapterEntity?>(null)
    var ttsIsPlaying by mutableStateOf(false)
    var ttsIsPaused by mutableStateOf(false)

    var ttsPitch by mutableStateOf(1.0f)
    var ttsSpeed by mutableStateOf(1.0f)
    var ttsActiveParagraphIndex by mutableStateOf<Int?>(-1)

    // Sleep Timer state
    var sleepTimerMinutes by mutableStateOf(prefs.getInt("tts_sleep_timer_minutes", 0)) // 0 = Off, -1 = End of Chapter
    var sleepTimerRemainingSeconds by mutableStateOf<Int?>(
        if (prefs.getInt("tts_sleep_timer_minutes", 0) > 0) prefs.getInt("tts_sleep_timer_minutes", 0) * 60 else null
    )
    /**
     * The timer always sticks: once chosen it stays until turned Off, and every play after a
     * pause, stop or the timer running out starts the full duration again.
     */
    val sleepTimerAutoRestart: Boolean = true
    var sleepTimerFadeOutEnabled by mutableStateOf(prefs.getBoolean("tts_sleep_timer_fade_out", true))
        private set
    internal var sleepTimerJob: Job? = null
    internal var sleepTimerTargetElapsedRealtime: Long? = null

    /**
     * A press of a volume button in the last minute of the sleep timer, while the voice fades, adds
     * [volumeKeyExtraMinutes]. More presses do nothing until the last minute comes round again.
     */
    var volumeKeyExtendsTimer by mutableStateOf(prefs.getBoolean("tts_volume_extends", true))
        private set
    var volumeKeyExtraMinutes by mutableStateOf(prefs.getInt("tts_volume_extra_minutes", 15).coerceIn(EXTRA_MINUTES))
        private set

    /** The phone's volume when the last minute began; null outside it. */
    private var volumeBeforeFade: Int? = null

    fun updateVolumeKeyExtendsTimer(enabled: Boolean) {
        volumeKeyExtendsTimer = enabled
        prefs.edit().putBoolean("tts_volume_extends", enabled).apply()
    }

    fun updateVolumeKeyExtraMinutes(minutes: Int) {
        volumeKeyExtraMinutes = minutes.coerceIn(EXTRA_MINUTES)
        prefs.edit().putInt("tts_volume_extra_minutes", volumeKeyExtraMinutes).apply()
    }

    /** Called every second of the countdown; works with the screen off too. True if time was added. */
    internal fun extendIfVolumeChanged(remainingSec: Int): Boolean {
        if (remainingSec > FADE_SECONDS) {
            volumeBeforeFade = null
            return false
        }
        val volume = (application.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)
            ?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: return false
        val before = volumeBeforeFade ?: volume.also { volumeBeforeFade = it }
        return volume != before && extendSleepTimer()
    }

    /** A volume button pressed with the app open, which counts even at the loudest setting. */
    fun onVolumeKey() {
        extendSleepTimer()
    }

    private fun extendSleepTimer(): Boolean {
        val left = sleepTimerRemainingSeconds ?: return false
        if (!volumeKeyExtendsTimer || !ttsIsPlaying || sleepTimerMinutes <= 0 || left > FADE_SECONDS) return false
        addLog("Volume button: $volumeKeyExtraMinutes more minutes.")
        volumeBeforeFade = null
        val faded = ttsVolumeMultiplier < 1.0f
        applyTtsVolume(1.0f)
        sleepTimerRemainingSeconds = left + volumeKeyExtraMinutes * 60
        startSleepTimerCountdown()
        if (faded) refreshCurrentPlayback() // this paragraph again, at full volume
        return true
    }

    /** What the skip buttons on earbuds and the lock screen do: a paragraph, or (as before) a chapter. */
    var skipByParagraph by mutableStateOf(prefs.getBoolean("tts_skip_by_paragraph", false))
        private set

    fun updateSkipByParagraph(enabled: Boolean) {
        skipByParagraph = enabled
        prefs.edit().putBoolean("tts_skip_by_paragraph", enabled).apply()
    }

    internal fun onSkipButton(direction: Int) {
        when {
            skipByParagraph -> skipParagraph(direction)
            direction > 0 -> playNextChapterTts()
            else -> playPreviousChapterTts()
        }
    }

    fun setSleepTimerFadeOut(enabled: Boolean) {
        sleepTimerFadeOutEnabled = enabled
        prefs.edit().putBoolean("tts_sleep_timer_fade_out", enabled).apply()
    }

    // Audio Fade & Volume Multiplier
    var ttsVolumeMultiplier by mutableFloatStateOf(1.0f)
        private set

    fun applyTtsVolume(volume: Float) {
        ttsVolumeMultiplier = volume.coerceIn(0.0f, 1.0f)
    }

    // Audio Focus & Noisy Receiver
    internal var pausedByFocusLoss = false
    internal val audioFocusHelper = AudioFocusHelper(
        context = application,
        onFocusLost = { isTransient ->
            if (ttsIsPlaying) {
                if (isTransient) {
                    pausedByFocusLoss = true
                    pauseTts(abandonFocus = false, isTransientFocusLoss = true)
                } else {
                    pausedByFocusLoss = false
                    pauseTts(abandonFocus = true, isTransientFocusLoss = false)
                }
            }
        },
        onFocusGained = {
            if (pausedByFocusLoss && ttsIsPaused) {
                pausedByFocusLoss = false
                resumeTts(isTransientFocusGain = true)
            }
        },
        onDuck = { duck -> if (ttsIsPlaying) applyTtsVolume(if (duck) 0.3f else 1.0f) }
    )

    internal val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (ttsIsPlaying) {
                    addLog("Headphones unplugged — pausing playback.")
                    pauseTts()
                }
            }
        }
    }

    // TTS Broadcast Receiver & Notification state
    internal var isReceiverRegistered = false
    internal val ttsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.example.ACTION_PLAY_PAUSE" -> {
                    if (ttsIsPlaying) pauseTts() else resumeTts()
                }
                "com.example.ACTION_PREV_CHAPTER" -> onSkipButton(-1)
                "com.example.ACTION_NEXT_CHAPTER" -> onSkipButton(1)
                "com.example.ACTION_STOP_TTS" -> stopTts()
                ACTION_SLEEP_TIMER_EXPIRED -> onSleepTimerFinished()
            }
        }
    }

    internal val channelId = "tts_player_channel"
    internal val notificationId = TtsPlaybackService.NOTIFICATION_ID
    internal var mediaSession: MediaSessionCompat? = null

    // Cover bitmap caching for notifications
    internal var cachedCoverBookId: String? = null
    internal var cachedCoverBitmap: Bitmap? = null

    // System TTS sliding window queue
    internal data class SpeechUnit(val paragraphIndex: Int, val text: String)
    internal var speechUnits: List<SpeechUnit> = emptyList()
    internal var nextUnitToQueue: Int = 0
    internal var speechGeneration = 0L

    /** What was already tried to get the current chapter speaking again; cleared for every new chapter. */
    internal var recoveryChapterId: String? = null
    internal var recoveryRestartedEngine = false
    internal var recoveryUsesDefaultVoice = false
    internal var activeChapterKey: String = ""

    internal var lastPersistMs: Long = 0L
    internal var lastNotificationMs: Long = 0L

    internal var settingsRestartJob: Job? = null

    internal var lastSavedPositionChapterId: String? = null

    companion object {
        const val QUEUE_WINDOW_SIZE = 5
        const val FADE_SECONDS = 60
        val EXTRA_MINUTES = 5..60
        const val QUEUE_REFILL_THRESHOLD = 2
        const val PERSIST_INTERVAL_MS = 3_000L
        const val NOTIFICATION_INTERVAL_MS = 1_000L
        const val ACTION_SLEEP_TIMER_EXPIRED = "com.example.ACTION_SLEEP_TIMER_EXPIRED"
        const val SLEEP_ALARM_REQUEST_CODE = 9982
    }

    init {
        reloadFromPrefs()

        TtsListeningHistory.load(application)
        AudioQueueManager.load(application)

        registerTtsReceiver()

        // Clean up any leftover neural voice packs / local LLM models from older installs and prime Android TTS.
        coroutineScope.launch(Dispatchers.IO) {
            cleanUpLegacyNeuralFiles()
            initTts()
        }
    }

    fun reloadFromPrefs() {
        focusModeEnabled = prefs.getBoolean("focus_mode", false)
        ttsAutoScrollEnabled = prefs.getBoolean("tts_auto_scroll", true)
        ttsPitch = prefs.getFloat("tts_pitch", 1.0f)
        ttsSpeed = prefs.getFloat("tts_speed", 1.0f)
        sleepTimerMinutes = prefs.getInt("tts_sleep_timer_minutes", 0)
        sleepTimerFadeOutEnabled = prefs.getBoolean("tts_sleep_timer_fade_out", true)
        volumeKeyExtendsTimer = prefs.getBoolean("tts_volume_extends", true)
        volumeKeyExtraMinutes = prefs.getInt("tts_volume_extra_minutes", 15).coerceIn(EXTRA_MINUTES)
        skipByParagraph = prefs.getBoolean("tts_skip_by_paragraph", false)
        val savedVoice = prefs.getString("tts_selected_voice", "") ?: ""
        selectedVoiceId = if (savedVoice.isNotBlank() && !isLegacyRemovedVoice(savedVoice)) {
            savedVoice
        } else {
            "default_system"
        }
    }

    internal fun isLegacyRemovedVoice(voiceId: String): Boolean =
        voiceId.startsWith("vits-piper-") || voiceId.startsWith("kokoro-") || voiceId == "premium_piper"

    private fun cleanUpLegacyNeuralFiles() {
        try {
            val voicesDir = File(application.filesDir, "piper_voices")
            if (voicesDir.exists()) voicesDir.deleteRecursively()
            val gemmaModel = File(application.filesDir, "gemma.task")
            if (gemmaModel.exists()) gemmaModel.delete()
        } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to remove legacy neural voice files", e) }
    }

    fun unregister() {
        unregisterTtsReceiver()
        cancelExactSleepAlarm()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerTargetElapsedRealtime = null
        settingsRestartJob?.cancel()
        audioFocusHelper.abandonFocus()
        tts?.stop()
        try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to shut down TTS engine", e) }
        tts = null
        isTtsReady = false
        ttsIsPlaying = false
        ttsIsPaused = false
        ttsPlayingBook = null
        ttsPlayingChapter = null
        ttsActiveParagraphIndex = -1
        mediaSession?.apply {
            isActive = false
            release()
        }
        mediaSession = null
        TtsPlaybackService.stop(application)
    }

    internal fun recordBreadcrumb(reason: String, book: BookEntity? = ttsPlayingBook, chapter: ChapterEntity? = ttsPlayingChapter, para: Int? = ttsActiveParagraphIndex) {
        val bk = book ?: return
        val ch = chapter ?: return
        TtsListeningHistory.record(
            application,
            TtsListeningHistory.Spot(
                bookId = bk.id,
                bookTitle = bk.title,
                chapterId = ch.id,
                chapterNumber = ch.chapterNumber,
                chapterTitle = ch.title,
                paragraphIndex = (para ?: 0).coerceAtLeast(0),
                timestamp = System.currentTimeMillis(),
                reason = reason
            )
        )
    }

    /** Jumps playback directly back to any recorded listening breadcrumb. */
    fun jumpToSpot(spot: TtsListeningHistory.Spot) {
        coroutineScope.launch(Dispatchers.IO) {
            val book = repository.getBook(spot.bookId) ?: return@launch
            val chapter = repository.getChapter(spot.chapterId) ?: return@launch
            if (chapter.content.isBlank()) return@launch
            withContext(Dispatchers.Main) {
                speak(chapter.content, book, chapter, startFromParagraphIndex = spot.paragraphIndex)
            }
        }
    }

    fun initTts(onReady: (() -> Unit)? = null) {
        if (tts != null && isTtsReady) {
            onReady?.invoke()
            return
        }

        synchronized(pendingInitCallbacks) {
            if (onReady != null) {
                pendingInitCallbacks.add(onReady)
            }
            if (isInitializingTts) {
                return
            }
            isInitializingTts = true
        }

        if (tts != null && !isTtsReady) {
            try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to shut down TTS engine", e) }
            tts = null
        }
        addLog("Initializing Android TextToSpeech engine...")
        tts = TextToSpeech(application) { status ->
            val callbacks: List<() -> Unit>
            synchronized(pendingInitCallbacks) {
                isInitializingTts = false
                callbacks = ArrayList(pendingInitCallbacks)
                pendingInitCallbacks.clear()
            }

            if (status == TextToSpeech.SUCCESS) {
                isTtsReady = true
                val availableVoices = mutableListOf<VoiceOption>()
                availableVoices.add(VoiceOption("default_system", "System Default", Locale.getDefault()))
                availableVoices.add(VoiceOption("default_en_us", "English (United States) - Default", Locale.US))
                availableVoices.add(VoiceOption("default_en_gb", "English (United Kingdom) - Default", Locale.UK))

                try {
                    val rawVoices = tts?.voices
                    if (rawVoices != null) {
                        val sysLocale = Locale.getDefault()
                        val installed = rawVoices.filter { v ->
                            val notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
                            !notInstalled && (v.locale.language == "en" || v.locale.language == sysLocale.language)
                        }.sortedWith(
                            compareBy<android.speech.tts.Voice>(
                                { it.isNetworkConnectionRequired }, // Offline voices first
                                { it.locale.displayCountry },
                                { it.name }
                            )
                        )
                        for (v in installed) {
                            val region = v.locale.displayCountry.ifEmpty { "Default" }
                            val cleanName = v.name.substringAfterLast(".").substringBefore("#").replace("_", " ").uppercase()
                            val netNote = if (v.isNetworkConnectionRequired) " (Online)" else ""
                            val displayName = "${v.locale.displayLanguage} ($region) - $cleanName$netNote"
                            availableVoices.add(VoiceOption(v.name, displayName, v.locale))
                        }
                    }
                } catch (e: Exception) {
                    addLog("Error querying Android TTS voices: ${e.message}")
                }

                ttsVoices = availableVoices.distinctBy { it.id }

                var savedVoice = prefs.getString("tts_selected_voice", "") ?: ""
                if (savedVoice.isBlank() || isLegacyRemovedVoice(savedVoice)) {
                    savedVoice = "default_system"
                }

                val matched = ttsVoices.find { it.id == savedVoice }
                    ?: ttsVoices.find { it.id == "default_system" }
                    ?: ttsVoices.firstOrNull()

                if (matched != null) {
                    // Not saved again: a restart must not overwrite the voice chosen for the novel being played.
                    selectedVoiceId = matched.id
                    applyVoiceToEngine(matched)
                }

                val savedPitch = prefs.getFloat("tts_pitch", 1.0f)
                val savedSpeed = prefs.getFloat("tts_speed", 1.0f)
                ttsPitch = savedPitch
                ttsSpeed = savedSpeed
                try {
                    tts?.setPitch(savedPitch)
                    tts?.setSpeechRate(savedSpeed)
                } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to apply saved pitch and speed to TTS engine", e) }

                addLog("Android TTS ready with ${ttsVoices.size} system voices.")
                coroutineScope.launch(Dispatchers.Main) {
                    callbacks.forEach { it.invoke() }
                }
            } else {
                isTtsReady = false
                try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to shut down TTS engine", e) }
                tts = null
                addLog("ERROR: Failed to initialize Android TextToSpeech engine!")
                coroutineScope.launch(Dispatchers.Main) { if (ttsIsPlaying) pauseTts() }
            }
        }
    }

    fun stopVoicePreview() {
        tts?.stop()
        previewingVoiceId = null
    }

    fun playVoicePreview(voiceOption: VoiceOption) {
        if (ttsIsPlaying && !ttsIsPaused) pauseTts()
        val sampleText = "Hello, this is how your chapters will sound with this voice."

        stopVoicePreview()

        initTts {
            coroutineScope.launch(Dispatchers.Main) {
                previewingVoiceId = voiceOption.id
                applyVoiceToEngine(voiceOption)
                tts?.setPitch(ttsPitch)
                tts?.setSpeechRate(ttsSpeed)

                tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        coroutineScope.launch(Dispatchers.Main) {
                            previewingVoiceId = voiceOption.id
                        }
                    }
                    override fun onDone(utteranceId: String?) {
                        coroutineScope.launch(Dispatchers.Main) {
                            if (previewingVoiceId == voiceOption.id) {
                                previewingVoiceId = null
                            }
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        coroutineScope.launch(Dispatchers.Main) {
                            if (previewingVoiceId == voiceOption.id) {
                                previewingVoiceId = null
                            }
                        }
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        coroutineScope.launch(Dispatchers.Main) {
                            if (previewingVoiceId == voiceOption.id) {
                                previewingVoiceId = null
                                addLog("Preview error for voice ${voiceOption.name} (code $errorCode)")
                            }
                        }
                    }
                })

                tts?.speak(sampleText, TextToSpeech.QUEUE_FLUSH, null, "preview_${voiceOption.id}")
            }
        }
    }

    internal fun applyVoiceToEngine(voiceOption: VoiceOption) {
        if (voiceOption.id.startsWith("default_")) {
            try { tts?.language = voiceOption.locale } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to set TTS voice locale", e) }
            return
        }
        try {
            val rawVoices = tts?.voices
            val actualVoice = rawVoices?.find { it.name == voiceOption.id }
            if (actualVoice != null) {
                val setRes = tts?.setVoice(actualVoice)
                if (setRes == TextToSpeech.ERROR) {
                    tts?.setLanguage(voiceOption.locale)
                }
            } else {
                tts?.setLanguage(voiceOption.locale)
            }
        } catch (_: Exception) {
            try { tts?.language = voiceOption.locale } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to set TTS voice locale", e) }
        }
    }

    fun setTtsVoice(voiceOption: VoiceOption, restartIfPlaying: Boolean = true) {
        recoveryChapterId = null
        selectedVoiceId = voiceOption.id
        prefs.edit().apply {
            putString("tts_selected_voice", voiceOption.id)
            // Remember this voice for the novel currently being listened to.
            ttsPlayingBook?.let { putString("tts_voice_${it.id}", voiceOption.id) }
        }.apply()

        applyVoiceToEngine(voiceOption)

        if (restartIfPlaying && ttsIsPlaying) {
            val book = ttsPlayingBook
            val chapter = ttsPlayingChapter
            if (book != null && chapter != null) {
                speak(chapter.content, book, chapter, startFromParagraphIndex = ttsActiveParagraphIndex ?: 0)
            }
        }
    }

    fun updateTtsSettings(pitch: Float, speed: Float) {
        ttsPitch = pitch
        ttsSpeed = speed
        prefs.edit()
            .putFloat("tts_pitch", pitch)
            .putFloat("tts_speed", speed)
            .apply {
                ttsPlayingBook?.let {
                    putFloat("tts_speed_${it.id}", speed)
                    putFloat("tts_pitch_${it.id}", pitch)
                }
            }
            .apply()
        tts?.setPitch(pitch)
        tts?.setSpeechRate(speed)

        settingsRestartJob?.cancel()
        settingsRestartJob = coroutineScope.launch(Dispatchers.Main) {
            delay(600)
            if (ttsIsPlaying) {
                val book = ttsPlayingBook
                val chapter = ttsPlayingChapter
                if (book != null && chapter != null) {
                    speak(chapter.content, book, chapter, startFromParagraphIndex = ttsActiveParagraphIndex ?: 0)
                }
            }
        }
    }

    /** Restarts playback at the current paragraph so newly added pronunciation rules take effect immediately. */
    fun refreshCurrentPlayback() {
        val book = ttsPlayingBook ?: return
        val chapter = ttsPlayingChapter ?: return
        if (ttsIsPlaying) {
            speak(chapter.content, book, chapter, startFromParagraphIndex = ttsActiveParagraphIndex ?: 0)
        }
    }

    fun toggleFocusMode() {
        focusModeEnabled = !focusModeEnabled
        prefs.edit().putBoolean("focus_mode", focusModeEnabled).apply()
    }

    fun toggleTtsAutoScroll() {
        ttsAutoScrollEnabled = !ttsAutoScrollEnabled
        prefs.edit().putBoolean("tts_auto_scroll", ttsAutoScrollEnabled).apply()
    }


    // --- Sleep Timer & Media Notification delegates (implemented in TtsMediaAndSleep.kt) ---
    fun updateSleepTimerAutoRestart(enabled: Boolean) = Unit
    fun startSleepTimer(minutes: Int) = startSleepTimerImpl(minutes)
    fun startSleepTimerCountdown() = startSleepTimerCountdownImpl()
    fun onSleepTimerFinished() = onSleepTimerFinishedImpl()
    fun initMediaSession() = initMediaSessionImpl()
    fun updatePlaybackState() = updatePlaybackStateImpl()
    fun buildTtsNotification(): Notification? = buildTtsNotificationImpl()
    fun showTtsNotification() = showTtsNotificationImpl()
    fun dismissTtsNotification() = dismissTtsNotificationImpl()
    fun registerTtsReceiver() = registerTtsReceiverImpl()
    fun unregisterTtsReceiver() = unregisterTtsReceiverImpl()

    // --- Speech Queue & Playback Lifecycle delegates (implemented in TtsSpeechEngine.kt) ---
    fun speak(text: String, book: BookEntity, chapter: ChapterEntity, startFromParagraphIndex: Int = -1) =
        speakImpl(text, book, chapter, startFromParagraphIndex)
    fun playNextChapterTts() = playNextChapterTtsImpl()
    fun playPreviousChapterTts() = playPreviousChapterTtsImpl()
    fun pauseTts(abandonFocus: Boolean = true, isTransientFocusLoss: Boolean = false) =
        pauseTtsImpl(abandonFocus, isTransientFocusLoss)
    fun resumeTts(isTransientFocusGain: Boolean = false) = resumeTtsImpl(isTransientFocusGain)
    fun stopTts() = stopTtsImpl()
    fun saveTtsProgress(notify: Boolean = true) = saveTtsProgressImpl(notify)
    fun clearTtsProgress() = clearTtsProgressImpl()
    fun loadResumableTtsSession() = loadResumableTtsSessionImpl()
    fun resumeLastSession() = resumeLastSessionImpl()
    fun seekToParagraph(index: Int) = seekToParagraphImpl(index)
    fun skipParagraph(delta: Int) = skipParagraphImpl(delta)

    fun addLog(msg: String) {
        scraping.addLog(msg)
    }
}
