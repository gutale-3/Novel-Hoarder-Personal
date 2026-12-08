/**
 * Manages TTS audio playback state, foreground service lifecycle, audio focus,
 * notification media controls, system TTS chunking/sliding window, sleep timer with volume fade,
 * and pre-warming/priming of neural voice models.
 */
package com.example.viewmodel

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
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.example.data.ai.PiperVoice
import com.example.data.ai.PiperVoiceCatalog
import com.example.data.ai.SherpaOnnxTtsEngine
import com.example.data.local.BookEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.service.TtsPlaybackService
import com.example.util.AudioFocusHelper
import com.example.util.WatermarkCleaner
import kotlinx.coroutines.*
import java.io.File
import java.util.Locale

class TtsPlaybackManager(
    private val application: Application,
    private val repository: NovelRepository,
    private val settings: SettingsManager,
    private val scraping: ScrapingManager,
    private val coroutineScope: CoroutineScope
) {
    private val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)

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

    // Text To Speech (TTS) System state
    private var tts: TextToSpeech? = null
    var isTtsReady by mutableStateOf(false)
    @Volatile
    private var isInitializingTts = false
    private val pendingInitCallbacks = mutableListOf<() -> Unit>()
    var ttsVoices by mutableStateOf<List<VoiceOption>>(emptyList())
    var selectedVoiceId by mutableStateOf<String>("")
    var previewingVoiceId by mutableStateOf<String?>(null)

    // TTS Playback state
    var ttsPlayingBook by mutableStateOf<BookEntity?>(null)
    var ttsPlayingChapter by mutableStateOf<ChapterEntity?>(null)
    var ttsIsPlaying by mutableStateOf(false)
    var ttsIsPaused by mutableStateOf(false)

    var ttsPitch by mutableStateOf(1.0f)
    var ttsSpeed by mutableStateOf(1.0f)
    var ttsActiveParagraphIndex by mutableStateOf<Int?>(-1)

    // Premium Piper / Kokoro offline voice properties
    val sherpaOnnxTtsEngine by lazy { SherpaOnnxTtsEngine(application) }
    var premiumVoiceDownloading by mutableStateOf(false)
        private set
    var premiumVoiceDownloadProgress by mutableStateOf(0)
        private set
    var premiumVoiceDownloadError by mutableStateOf<String?>(null)
        private set

    var isPreparingVoice by mutableStateOf(false)
        private set

    // Sleep Timer state
    var sleepTimerMinutes by mutableStateOf(prefs.getInt("tts_sleep_timer_minutes", 0)) // 0 = Off, -1 = End of Chapter
    var sleepTimerRemainingSeconds by mutableStateOf<Int?>(
        if (prefs.getInt("tts_sleep_timer_minutes", 0) > 0) prefs.getInt("tts_sleep_timer_minutes", 0) * 60 else null
    )
    /**
     * The timer always sticks: once chosen it stays until turned Off, and every play after a
     * pause, stop or the timer running out starts the full duration again. (An old "auto-restart"
     * switch could be off, which made the timer switch itself off after it fired once.)
     */
    val sleepTimerAutoRestart: Boolean = true
    var sleepTimerFadeOutEnabled by mutableStateOf(prefs.getBoolean("tts_sleep_timer_fade_out", true))
        private set
    private var sleepTimerJob: Job? = null
    private var sleepTimerTargetElapsedRealtime: Long? = null

    fun setSleepTimerFadeOut(enabled: Boolean) {
        sleepTimerFadeOutEnabled = enabled
        prefs.edit().putBoolean("tts_sleep_timer_fade_out", enabled).apply()
    }

    // Audio Fade & Volume Multiplier
    var ttsVolumeMultiplier by mutableFloatStateOf(1.0f)
        private set

    fun applyTtsVolume(volume: Float) {
        val clamped = volume.coerceIn(0.0f, 1.0f)
        ttsVolumeMultiplier = clamped
        try {
            sherpaOnnxTtsEngine.setVolume(clamped)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // Audio Focus & Noisy Receiver
    private var pausedByFocusLoss = false
    private val audioFocusHelper = AudioFocusHelper(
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

    private val noisyReceiver = object : BroadcastReceiver() {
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
    private var isReceiverRegistered = false
    private val ttsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.example.ACTION_PLAY_PAUSE" -> {
                    if (ttsIsPlaying) pauseTts() else resumeTts()
                }
                "com.example.ACTION_PREV_CHAPTER" -> playPreviousChapterTts()
                "com.example.ACTION_NEXT_CHAPTER" -> playNextChapterTts()
                "com.example.ACTION_STOP_TTS" -> stopTts()
                ACTION_SLEEP_TIMER_EXPIRED -> onSleepTimerFinished()
            }
        }
    }

    private val channelId = "tts_player_channel"
    private val notificationId = TtsPlaybackService.NOTIFICATION_ID
    private var mediaSession: MediaSessionCompat? = null

    // Cover bitmap caching for notifications
    private var cachedCoverBookId: String? = null
    private var cachedCoverBitmap: Bitmap? = null

    // System TTS sliding window queue
    private data class SpeechUnit(val paragraphIndex: Int, val text: String)
    private var speechUnits: List<SpeechUnit> = emptyList()
    private var nextUnitToQueue: Int = 0
    private var activeChapterKey: String = ""

    private var lastPersistMs: Long = 0L
    private var lastNotificationMs: Long = 0L

    private var settingsRestartJob: Job? = null

    companion object {
        const val QUEUE_WINDOW_SIZE = 5
        const val QUEUE_REFILL_THRESHOLD = 2
        const val PERSIST_INTERVAL_MS = 3_000L
        const val NOTIFICATION_INTERVAL_MS = 1_000L
        const val ACTION_SLEEP_TIMER_EXPIRED = "com.example.ACTION_SLEEP_TIMER_EXPIRED"
        const val SLEEP_ALARM_REQUEST_CODE = 9982
    }

    init {
        // Load preferences
        focusModeEnabled = prefs.getBoolean("focus_mode", false)
        ttsAutoScrollEnabled = prefs.getBoolean("tts_auto_scroll", true)
        ttsPitch = prefs.getFloat("tts_pitch", 1.0f)
        ttsSpeed = prefs.getFloat("tts_speed", 1.0f)

        val savedVoice = prefs.getString("tts_selected_voice", "") ?: ""
        if (savedVoice.isNotEmpty() && !isLocalNeuralVoice(savedVoice)) {
            selectedVoiceId = savedVoice
        } else if (savedVoice.isNotEmpty() && isLocalNeuralVoice(savedVoice)) {
            val voice = PiperVoiceCatalog.getVoiceById(savedVoice)
            if (isVoiceDownloaded(voice)) {
                selectedVoiceId = savedVoice
            } else {
                selectedVoiceId = "default_system"
            }
        } else {
            selectedVoiceId = "default_system"
        }

        registerTtsReceiver()
        cleanUpRemovedVoiceModels()
        warmUpLocalVoice()

        // Eagerly initialize TTS engine in background so it's primed for immediate playback
        coroutineScope.launch(Dispatchers.IO) {
            initTts()
        }
    }

    fun unregister() {
        unregisterTtsReceiver()
        cancelExactSleepAlarm()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerTargetElapsedRealtime = null
        settingsRestartJob?.cancel()
        audioFocusHelper.abandonFocus()
        sherpaOnnxTtsEngine.stop()
        sherpaOnnxTtsEngine.shutdown()
        tts?.stop()
        try { tts?.shutdown() } catch (_: Exception) {}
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

    private fun isLocalNeuralVoice(voiceId: String): Boolean =
        PiperVoiceCatalog.ALL_VOICES.any { it.id == voiceId }

    fun warmUpLocalVoice() {
        if (!isLocalNeuralVoice(selectedVoiceId)) return
        val voice = PiperVoiceCatalog.getVoiceById(selectedVoiceId)
        if (!isVoiceDownloaded(voice) || isPreparingVoice) return

        isPreparingVoice = true
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                sherpaOnnxTtsEngine.selectedVoiceId = selectedVoiceId
                sherpaOnnxTtsEngine.initOnnx()
            }
            withContext(Dispatchers.Main) { isPreparingVoice = false }
        }
    }

    fun primeChapterOpening(chapterContent: String) {
        if (!isLocalNeuralVoice(selectedVoiceId)) return
        val voice = PiperVoiceCatalog.getVoiceById(selectedVoiceId)
        if (!isVoiceDownloaded(voice)) return
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                sherpaOnnxTtsEngine.selectedVoiceId = selectedVoiceId
                sherpaOnnxTtsEngine.selectedSpeakerId = getSpeakerId(selectedVoiceId)
                sherpaOnnxTtsEngine.primeOpening(chapterContent, ttsSpeed)
            }
        }
    }

    fun cleanUpRemovedVoiceModels() {
        try {
            val voicesDir = File(application.filesDir, "piper_voices")
            if (!voicesDir.isDirectory) return
            val keep = PiperVoiceCatalog.ALL_VOICES.map { it.folderName }.toSet()
            voicesDir.listFiles()?.forEach { folder ->
                if (folder.isDirectory && folder.name !in keep) folder.deleteRecursively()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun isVoiceDownloaded(voice: PiperVoice): Boolean {
        val oldId = sherpaOnnxTtsEngine.selectedVoiceId
        sherpaOnnxTtsEngine.selectedVoiceId = voice.id
        val res = sherpaOnnxTtsEngine.isModelDownloaded()
        sherpaOnnxTtsEngine.selectedVoiceId = oldId
        return res
    }

    fun voicesSharingFolder(voice: PiperVoice): List<PiperVoice> =
        sherpaOnnxTtsEngine.modelManager.voicesSharingFolder(voice)

    fun downloadPremiumVoice(voice: PiperVoice) = installPremiumVoice(voice, "downloaded successfully", "downloading") { onProgress, onSuccess, onFailure ->
        sherpaOnnxTtsEngine.downloadModel(onProgress = onProgress, onSuccess = onSuccess, onFailure = onFailure)
    }

    fun importPremiumVoice(uri: Uri, voice: PiperVoice) = installPremiumVoice(voice, "imported from archive", "importing") { onProgress, onSuccess, onFailure ->
        sherpaOnnxTtsEngine.importModel(uri = uri, onProgress = onProgress, onSuccess = onSuccess, onFailure = onFailure)
    }

    /** Shared by download and import: progress state, switching to the voice, and logging. */
    private fun installPremiumVoice(
        voice: PiperVoice,
        doneText: String,
        failVerb: String,
        install: suspend (onProgress: (Int) -> Unit, onSuccess: () -> Unit, onFailure: (String) -> Unit) -> Unit
    ) {
        if (premiumVoiceDownloading) return
        sherpaOnnxTtsEngine.selectedVoiceId = voice.id
        premiumVoiceDownloading = true
        premiumVoiceDownloadError = null
        premiumVoiceDownloadProgress = 0
        val prefix = if (voice.isKokoro) "Kokoro" else "Piper"
        coroutineScope.launch(Dispatchers.Main) {
            install(
                { progress -> premiumVoiceDownloadProgress = progress },
                {
                    premiumVoiceDownloading = false
                    setTtsVoice(VoiceOption(voice.id, "$prefix - ${voice.name}", Locale.US))
                    initTts()
                    addLog("$prefix Voice (${voice.name}) $doneText.")
                },
                { error ->
                    premiumVoiceDownloadError = error
                    premiumVoiceDownloading = false
                    addLog("Error $failVerb $prefix Voice (${voice.name}): $error")
                }
            )
        }
    }

    fun deletePremiumVoice(voice: PiperVoice) {
        val oldVoiceId = sherpaOnnxTtsEngine.selectedVoiceId
        sherpaOnnxTtsEngine.selectedVoiceId = voice.id
        if (sherpaOnnxTtsEngine.deleteVoicePack(voice)) {
            if (selectedVoiceId == voice.id || voicesSharingFolder(voice).any { it.id == selectedVoiceId }) {
                val defaultVoice = ttsVoices.find { it.id.startsWith("default_") } ?: ttsVoices.firstOrNull()
                defaultVoice?.let { setTtsVoice(it) }
            }
            initTts()
            val prefix = if (voice.isKokoro) "Kokoro" else "Piper"
            addLog("$prefix Voice pack (${voice.name}) deleted.")
        }
        sherpaOnnxTtsEngine.selectedVoiceId = selectedVoiceId
    }

    fun saveSpeakerId(voiceId: String, speakerId: Int) {
        prefs.edit().putInt("tts_speaker_id_$voiceId", speakerId).apply()
        if (selectedVoiceId == voiceId && ttsIsPlaying) {
            val book = ttsPlayingBook
            val chapter = ttsPlayingChapter
            if (book != null && chapter != null) {
                speak(chapter.content, book, chapter, startFromParagraphIndex = ttsActiveParagraphIndex ?: 0)
            }
        }
    }

    fun getSpeakerId(voiceId: String): Int {
        return prefs.getInt("tts_speaker_id_$voiceId", 0)
    }

    private fun scheduleExactSleepAlarm(triggerElapsedRealtime: Long) {
        val context = application.applicationContext
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(ACTION_SLEEP_TIMER_EXPIRED).apply { setPackage(context.packageName) }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            SLEEP_ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerElapsedRealtime,
                        pendingIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerElapsedRealtime,
                        pendingIntent
                    )
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerElapsedRealtime,
                    pendingIntent
                )
            } else {
                alarmManager.setExact(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerElapsedRealtime,
                    pendingIntent
                )
            }
        } catch (e: Exception) {
            try {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerElapsedRealtime, pendingIntent)
            } catch (ignored: Exception) {}
        }
    }

    private fun cancelExactSleepAlarm() {
        val context = application.applicationContext
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(ACTION_SLEEP_TIMER_EXPIRED).apply { setPackage(context.packageName) }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            SLEEP_ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.cancel(pendingIntent)
        } catch (ignored: Exception) {}
    }

    @Suppress("UNUSED_PARAMETER")
    fun updateSleepTimerAutoRestart(enabled: Boolean) = Unit

    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        cancelExactSleepAlarm()
        sleepTimerTargetElapsedRealtime = null

        sleepTimerMinutes = minutes
        prefs.edit().putInt("tts_sleep_timer_minutes", minutes).apply()

        if (minutes == 0) {
            sleepTimerRemainingSeconds = null
            addLog("Sleep timer turned off.")
            return
        }
        if (minutes == -1) { // End of Chapter mode
            sleepTimerRemainingSeconds = null
            addLog("Sleep timer set to end of current chapter.")
            return
        }

        sleepTimerRemainingSeconds = minutes * 60
        addLog("Sleep timer set for $minutes minutes.")
        if (ttsIsPlaying) {
            startSleepTimerCountdown()
        }
    }

    fun startSleepTimerCountdown() {
        sleepTimerJob?.cancel()
        cancelExactSleepAlarm()
        if (sleepTimerMinutes <= 0) return

        val totalSecs = if (sleepTimerRemainingSeconds == null || (sleepTimerRemainingSeconds ?: 0) <= 0) {
            sleepTimerMinutes * 60
        } else {
            sleepTimerRemainingSeconds ?: (sleepTimerMinutes * 60)
        }
        sleepTimerRemainingSeconds = totalSecs

        val targetTime = SystemClock.elapsedRealtime() + (totalSecs * 1000L)
        sleepTimerTargetElapsedRealtime = targetTime

        scheduleExactSleepAlarm(targetTime)

        sleepTimerJob = coroutineScope.launch(Dispatchers.Default) {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val remainingMs = targetTime - now
                val remainingSec = (remainingMs / 1000L).toInt()

                if (remainingMs <= 0L) {
                    withContext(Dispatchers.Main) {
                        onSleepTimerFinished()
                    }
                    break
                }

                withContext(Dispatchers.Main) {
                    sleepTimerRemainingSeconds = remainingSec
                    // Smoothly fade out audio over the last 60 seconds if enabled
                    if (sleepTimerFadeOutEnabled && remainingSec in 1..60) {
                        val fadeFactor = (remainingSec.toFloat() / 60.0f).coerceIn(0.02f, 1.0f)
                        applyTtsVolume(fadeFactor)
                    } else if (remainingSec <= 0) {
                        applyTtsVolume(0.0f)
                    } else {
                        if (ttsVolumeMultiplier != 1.0f) {
                            applyTtsVolume(1.0f)
                        }
                    }
                }

                val sleepDelay = minOf(1000L, maxOf(100L, remainingMs))
                delay(sleepDelay)
            }
        }
    }

    fun onSleepTimerFinished() {
        cancelExactSleepAlarm()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerTargetElapsedRealtime = null

        addLog("Sleep timer expired ($sleepTimerMinutes min). Volume smoothly faded out. Pausing playback.")

        // Auto-drop a "Fell Asleep" bookmark with current timestamp
        val currentBook = ttsPlayingBook
        val currentChap = ttsPlayingChapter
        val currentPara = (ttsActiveParagraphIndex ?: 0).coerceAtLeast(0)
        if (currentBook != null && currentChap != null) {
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val bId = "${currentBook.id}_${currentChap.id}_${currentPara}_sleep_${System.currentTimeMillis()}"
                    val sleepBookmark = BookmarkEntity(
                        id = bId,
                        bookId = currentBook.id,
                        chapterId = currentChap.id,
                        paragraphIndex = currentPara,
                        text = "Fell asleep here during audio playback (Sleep timer finished)",
                        note = "Fell Asleep (Sleep Timer)",
                        timestamp = System.currentTimeMillis()
                    )
                    repository.insertBookmark(sleepBookmark)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        pauseTts()

        // Wait brief delay to ensure audio stops cleanly before resetting volume back to 1.0f
        coroutineScope.launch(Dispatchers.Main) {
            delay(150L)
            applyTtsVolume(1.0f)
        }

        // Keep the chosen duration; the next play starts it again from the full length.
        sleepTimerRemainingSeconds = sleepTimerMinutes * 60
    }

    fun initMediaSession() {
        if (mediaSession == null) {
            val context = application.applicationContext
            mediaSession = MediaSessionCompat(context, "NovelHoarderTTS").apply {
                setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS)
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay() { coroutineScope.launch(Dispatchers.Main) { resumeTts() } }
                    override fun onPause() { coroutineScope.launch(Dispatchers.Main) { pauseTts() } }
                    override fun onSkipToNext() { coroutineScope.launch(Dispatchers.Main) { playNextChapterTts() } }
                    override fun onSkipToPrevious() { coroutineScope.launch(Dispatchers.Main) { playPreviousChapterTts() } }
                    override fun onStop() { coroutineScope.launch(Dispatchers.Main) { stopTts() } }
                    override fun onSeekTo(pos: Long) {
                        coroutineScope.launch(Dispatchers.Main) {
                            val paraIndex = (pos / 1000L).toInt()
                            seekToParagraph(paraIndex)
                        }
                    }
                })
                isActive = true
            }
        }
    }

    fun updatePlaybackState() {
        initMediaSession()
        val state = if (ttsIsPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val actions = PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_SEEK_TO

        val para = ttsActiveParagraphIndex ?: 0
        val total = ttsTotalParagraphs
        val currentPositionMs = if (para >= 0) para * 1000L else 0L

        val stateBuilder = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, currentPositionMs, 1.0f)

        mediaSession?.setPlaybackState(stateBuilder.build())

        val book = ttsPlayingBook
        val chapter = ttsPlayingChapter

        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapter?.title ?: "")
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, book?.title ?: "")
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, book?.author ?: "Unknown Author")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, total * 1000L)

        if (total > 0 && para >= 0) {
            val progressSubtitle = "Paragraph ${para + 1} of $total"
            metadataBuilder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, progressSubtitle)
        }

        val coverBitmap = getDownsampledCover(book?.coverLocalPath, book?.id)
        if (coverBitmap != null) {
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, coverBitmap)
        }

        mediaSession?.setMetadata(metadataBuilder.build())
    }

    private fun getDownsampledCover(coverPath: String?, bookId: String?): Bitmap? {
        if (coverPath.isNullOrEmpty() || bookId.isNullOrEmpty()) return null
        if (cachedCoverBookId == bookId && cachedCoverBitmap != null) {
            return cachedCoverBitmap
        }
        val file = File(coverPath)
        if (!file.exists()) return null

        return com.example.util.CoverBitmaps.decodeDownsampled(file, 256)?.also {
            cachedCoverBookId = bookId
            cachedCoverBitmap = it
        }
    }

    fun buildTtsNotification(): Notification? {
        val context = application.applicationContext
        val book = ttsPlayingBook ?: return null
        val chapter = ttsPlayingChapter ?: return null

        updatePlaybackState()

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Audio Playback Controls",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows TTS playback status and buttons"
            }
            notificationManager.createNotificationChannel(channel)
        }

        val playPauseIntent = Intent("com.example.ACTION_PLAY_PAUSE").apply { `package` = context.packageName }
        val playPausePendingIntent = PendingIntent.getBroadcast(
            context, 1, playPauseIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevIntent = Intent("com.example.ACTION_PREV_CHAPTER").apply { `package` = context.packageName }
        val prevPendingIntent = PendingIntent.getBroadcast(
            context, 4, prevIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nextIntent = Intent("com.example.ACTION_NEXT_CHAPTER").apply { `package` = context.packageName }
        val nextPendingIntent = PendingIntent.getBroadcast(
            context, 2, nextIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent("com.example.ACTION_STOP_TTS").apply { `package` = context.packageName }
        val stopPendingIntent = PendingIntent.getBroadcast(
            context, 3, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(context, com.example.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_reader_book", book.id)
            putExtra("open_reader_chapter", chapter.id)
            putExtra("open_reader_para", (ttsActiveParagraphIndex ?: 0).coerceAtLeast(0))
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            context, 0, openAppIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseIcon = if (ttsIsPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseText = if (ttsIsPlaying) "Pause" else "Play"

        val para = ttsActiveParagraphIndex ?: 0
        val total = ttsTotalParagraphs
        val subText = if (total > 0 && para >= 0) "Paragraph ${para + 1} of $total" else null

        val coverBmp = getDownsampledCover(book.coverLocalPath, book.id)

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(com.example.R.mipmap.ic_launcher)
            .setContentTitle(chapter.title)
            .setContentText(book.title)
            .setSubText(subText)
            .setOngoing(ttsIsPlaying)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .addAction(android.R.drawable.ic_media_previous, "Previous", prevPendingIntent)
            .addAction(playPauseIcon, playPauseText, playPausePendingIntent)
            .addAction(android.R.drawable.ic_media_next, "Next", nextPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)

        if (coverBmp != null) {
            builder.setLargeIcon(coverBmp)
        }

        return builder.build()
    }

    fun showTtsNotification() {
        val notification = buildTtsNotification() ?: return
        val context = application.applicationContext
        if (!TtsPlaybackService.isRunning) {
            TtsPlaybackService.start(context)
            return
        }
        try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(notificationId, notification)
        } catch (e: Exception) {
            // A missing POST_NOTIFICATIONS grant must never break playback.
        }
    }

    fun dismissTtsNotification() {
        val context = application.applicationContext
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(notificationId)
        TtsPlaybackService.stop(context)
    }

    fun registerTtsReceiver() {
        if (!isReceiverRegistered) {
            val context = application.applicationContext
            val filter = IntentFilter().apply {
                addAction("com.example.ACTION_PLAY_PAUSE")
                addAction("com.example.ACTION_PREV_CHAPTER")
                addAction("com.example.ACTION_NEXT_CHAPTER")
                addAction("com.example.ACTION_STOP_TTS")
                addAction(ACTION_SLEEP_TIMER_EXPIRED)
            }
            try {
                ContextCompat.registerReceiver(
                    context,
                    ttsReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            } catch (e: Exception) {
                try {
                    context.registerReceiver(ttsReceiver, filter)
                } catch (ignored: Exception) {}
            }

            try {
                val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                ContextCompat.registerReceiver(
                    context,
                    noisyReceiver,
                    noisyFilter,
                    ContextCompat.RECEIVER_EXPORTED
                )
            } catch (e: Exception) {
                try {
                    context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                } catch (ignored: Exception) {}
            }

            isReceiverRegistered = true
        }
    }

    fun unregisterTtsReceiver() {
        if (isReceiverRegistered) {
            val context = application.applicationContext
            try { context.unregisterReceiver(ttsReceiver) } catch (e: Exception) {}
            try { context.unregisterReceiver(noisyReceiver) } catch (e: Exception) {}
            isReceiverRegistered = false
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
            try { tts?.shutdown() } catch (_: Exception) {}
            tts = null
        }
        addLog("Initializing TextToSpeech engine...")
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
                // Always add the proven native system voices first
                availableVoices.add(VoiceOption("default_system", "System Default (Reliable)", Locale.getDefault()))
                availableVoices.add(VoiceOption("default_en_us", "English (United States) - Native", Locale.US))
                availableVoices.add(VoiceOption("default_en_gb", "English (United Kingdom) - Native", Locale.UK))

                try {
                    val rawVoices = tts?.voices
                    if (rawVoices != null) {
                        val sysLocale = Locale.getDefault()
                        for (v in rawVoices) {
                            // Filter out voices that are not installed on the device yet
                            val notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
                            if (notInstalled) continue

                            if (v.locale.language == "en" || v.locale.language == sysLocale.language) {
                                val region = v.locale.displayCountry.ifEmpty { "Default" }
                                val cleanName = v.name.substringAfterLast(".").substringBefore("#").replace("_", " ").uppercase()
                                val netNote = if (v.isNetworkConnectionRequired) " (Online)" else ""
                                val displayName = "${v.locale.displayLanguage} ($region) - Voice $cleanName$netNote"
                                availableVoices.add(VoiceOption(v.name, displayName, v.locale))
                            }
                        }
                    }
                } catch (e: Exception) {
                    addLog("Error querying TTS voices: ${e.message}")
                }

                var finalVoices = availableVoices.distinctBy { it.id }
                val piperVoiceOptions = PiperVoiceCatalog.ALL_VOICES.map { voice ->
                    val prefix = if (voice.isKokoro) "Kokoro" else "Piper"
                    VoiceOption(voice.id, "$prefix - ${voice.name}", Locale.US)
                }
                finalVoices = piperVoiceOptions + finalVoices
                ttsVoices = finalVoices

                var savedVoice = prefs.getString("tts_selected_voice", "") ?: ""
                if (savedVoice.startsWith("vits-piper-") || savedVoice.startsWith("kokoro-")) {
                    val voice = PiperVoiceCatalog.getVoiceById(savedVoice)
                    if (!isVoiceDownloaded(voice)) {
                        savedVoice = ""
                    }
                }
                if (savedVoice.isEmpty() || savedVoice == "premium_piper") {
                    val downloaded = PiperVoiceCatalog.ALL_VOICES.find { isVoiceDownloaded(it) }
                    savedVoice = downloaded?.id ?: "default_system"
                }

                val matched = ttsVoices.find { it.id == savedVoice }
                    ?: ttsVoices.find { it.id == "default_system" }
                    ?: ttsVoices.firstOrNull()

                if (matched != null) {
                    setTtsVoice(matched, restartIfPlaying = false)
                }

                val savedPitch = prefs.getFloat("tts_pitch", 1.0f)
                val savedSpeed = prefs.getFloat("tts_speed", 1.0f)
                ttsPitch = savedPitch
                ttsSpeed = savedSpeed
                try {
                    tts?.setPitch(savedPitch)
                    tts?.setSpeechRate(savedSpeed)
                } catch (_: Exception) {}

                addLog("TTS successfully initialized with ${ttsVoices.size} voices.")
                coroutineScope.launch(Dispatchers.Main) {
                    callbacks.forEach { it.invoke() }
                }
            } else {
                isTtsReady = false
                try { tts?.shutdown() } catch (_: Exception) {}
                tts = null
                addLog("ERROR: Failed to initialize TextToSpeech engine!")
            }
        }
    }

    fun stopVoicePreview() {
        sherpaOnnxTtsEngine.stop()
        tts?.stop()
        previewingVoiceId = null
    }

    fun playVoicePreview(voiceOption: VoiceOption) {
        // Previewing uses the same engine; pause narration properly instead of silently killing it.
        if (ttsIsPlaying && !ttsIsPaused) pauseTts()
        val cleanName = voiceOption.name
            .replace(" (Natural)", "").replace("Piper - ", "")
            .replace("Kokoro - ", "").replace("System: ", "")
        val sampleText = "Hello, I am $cleanName."

        val isSherpa = voiceOption.id.startsWith("vits-piper-") || voiceOption.id.startsWith("kokoro-")
        val piperVoice = if (isSherpa) PiperVoiceCatalog.getVoiceById(voiceOption.id) else null
        val isDownloaded = piperVoice != null && isVoiceDownloaded(piperVoice)

        stopVoicePreview()

        if (isSherpa && isDownloaded) {
            coroutineScope.launch(Dispatchers.Main) {
                previewingVoiceId = voiceOption.id
                sherpaOnnxTtsEngine.selectedVoiceId = voiceOption.id
                sherpaOnnxTtsEngine.selectedSpeakerId = getSpeakerId(voiceOption.id)
                withContext(Dispatchers.IO) {
                    sherpaOnnxTtsEngine.initOnnx()
                }
                sherpaOnnxTtsEngine.speak(
                    text = sampleText,
                    speed = ttsSpeed,
                    pitch = ttsPitch,
                    onStart = {
                        coroutineScope.launch(Dispatchers.Main) {
                            previewingVoiceId = voiceOption.id
                        }
                    },
                    onDone = {
                        coroutineScope.launch(Dispatchers.Main) {
                            if (previewingVoiceId == voiceOption.id) {
                                previewingVoiceId = null
                            }
                        }
                    },
                    onError = { _ ->
                        coroutineScope.launch(Dispatchers.Main) {
                            if (previewingVoiceId == voiceOption.id) {
                                previewingVoiceId = null
                            }
                        }
                    }
                )
            }
        } else if (!isSherpa) {
            initTts {
                coroutineScope.launch(Dispatchers.Main) {
                    previewingVoiceId = voiceOption.id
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
    }

    fun setTtsVoice(voiceOption: VoiceOption, restartIfPlaying: Boolean = true) {
        selectedVoiceId = voiceOption.id
        prefs.edit().putString("tts_selected_voice", voiceOption.id).apply()
        if (voiceOption.id.startsWith("vits-piper-") || voiceOption.id.startsWith("kokoro-")) {
            sherpaOnnxTtsEngine.selectedVoiceId = voiceOption.id
            sherpaOnnxTtsEngine.selectedSpeakerId = getSpeakerId(voiceOption.id)
            warmUpLocalVoice()
            try { tts?.language = Locale.getDefault() } catch (_: Exception) {}
        } else if (voiceOption.id.startsWith("default_")) {
            try { tts?.language = voiceOption.locale } catch (_: Exception) {}
        } else {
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
            } catch (e: Exception) {
                try { tts?.language = voiceOption.locale } catch (_: Exception) {}
            }
        }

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
                // Remember it for the novel being read aloud too.
                ttsPlayingBook?.let { putFloat("tts_speed_${it.id}", speed) }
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

    fun toggleFocusMode() {
        focusModeEnabled = !focusModeEnabled
        prefs.edit().putBoolean("focus_mode", focusModeEnabled).apply()
    }

    fun toggleTtsAutoScroll() {
        ttsAutoScrollEnabled = !ttsAutoScrollEnabled
        prefs.edit().putBoolean("tts_auto_scroll", ttsAutoScrollEnabled).apply()
    }

    private fun buildSpeechUnits(paragraphs: List<String>, startParagraph: Int): List<SpeechUnit> {
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500) - 100
        } catch (t: Throwable) {
            3800
        }

        val units = mutableListOf<SpeechUnit>()
        paragraphs.forEachIndexed { idx, paragraph ->
            if (idx < startParagraph) return@forEachIndexed
            if (paragraph.length <= maxLen) {
                units.add(SpeechUnit(idx, paragraph))
                return@forEachIndexed
            }
            var remaining = paragraph
            while (remaining.isNotEmpty()) {
                if (remaining.length <= maxLen) {
                    units.add(SpeechUnit(idx, remaining))
                    break
                }
                val sentenceCut = remaining.lastIndexOf('.', maxLen)
                val spaceCut = remaining.lastIndexOf(' ', maxLen)
                val cut = when {
                    sentenceCut > maxLen / 2 -> sentenceCut + 1
                    spaceCut > maxLen / 2 -> spaceCut
                    else -> maxLen
                }
                units.add(SpeechUnit(idx, remaining.substring(0, cut).trim()))
                remaining = remaining.substring(cut).trim()
            }
        }
        return units
    }

    private fun queueNextUnits() {
        if (!ttsIsPlaying || ttsIsPaused) {
            return
        }
        val end = minOf(nextUnitToQueue + QUEUE_WINDOW_SIZE, speechUnits.size)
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
                    try {
                        tts?.language = Locale.getDefault()
                    } catch (_: Exception) {}
                    val retryRes = tts?.speak(unit.text, TextToSpeech.QUEUE_ADD, params, id)
                    if (retryRes != TextToSpeech.ERROR) {
                        nextUnitToQueue++
                        continue
                    }
                }
                if (nextUnitToQueue == 0) {
                    addLog("Warning: tts.speak rejected speech unit. Reinitializing engine...")
                    isTtsReady = false
                    try { tts?.shutdown() } catch (_: Exception) {}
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

    private fun parseUnitIndex(utteranceId: String): Int? {
        if (!utteranceId.startsWith("unit_")) return null
        return utteranceId.split("#").getOrNull(1)?.toIntOrNull()
    }

    private fun parseParagraphIndex(utteranceId: String): Int? {
        if (!utteranceId.startsWith("unit_")) return null
        return utteranceId.split("#").getOrNull(2)?.toIntOrNull()
    }

    fun speak(text: String, book: BookEntity, chapter: ChapterEntity, startFromParagraphIndex: Int = -1) {
        onSpeakStarted?.invoke()
        // Each novel remembers its own speed (set the last time it was changed while playing it).
        prefs.getFloat("tts_speed_${book.id}", -1f).takeIf { it > 0f && it != ttsSpeed }?.let { ttsSpeed = it }
        TtsPlaybackService.updateWakeLock(true)

        if (!audioFocusHelper.requestFocus()) {
            addLog("Audio focus unavailable right now — starting playback anyway.")
        }

        // Save chapter progress & mark chapter as read
        coroutineScope.launch(Dispatchers.IO) {
            saveBookPosition(book.id, chapter)
            repository.updateChapterReadStatus(chapter.id, true)
        }

        val isSherpa = selectedVoiceId.startsWith("vits-piper-") || selectedVoiceId.startsWith("kokoro-")
        val piperVoice = if (isSherpa) PiperVoiceCatalog.getVoiceById(selectedVoiceId) else null
        val isDownloaded = piperVoice != null && isVoiceDownloaded(piperVoice)

        if (isSherpa && isDownloaded) {
            coroutineScope.launch(Dispatchers.Main) {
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

                tts?.stop()

                val glossary = repository.getGlossary(book.id)
                val cleanText = repository.applyGlossary(text, glossary)
                val baseParagraphs = cleanText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                val rawParagraphs = WatermarkCleaner.cleanParagraphs(
                    paragraphs = baseParagraphs,
                    enabled = prefs.getBoolean("watermark_removal_enabled", true),
                    customPhrases = (prefs.getString("custom_watermark_phrases", "") ?: "")
                        .split("\n", ",").map { it.trim() }.filter { it.isNotEmpty() }
                )
                ttsTotalParagraphs = rawParagraphs.size

                if (startFromParagraphIndex < 0) {
                    ttsActiveParagraphIndex = -1
                } else {
                    ttsActiveParagraphIndex = startFromParagraphIndex
                }

                val textToSpeak = if (startFromParagraphIndex >= 0) {
                    rawParagraphs.drop(startFromParagraphIndex).joinToString("\n")
                } else {
                    // The cleaned paragraphs, as the reader shows them, so highlighting and the
                    // saved position line up (index 0 is the title).
                    chapter.title.ifBlank { "Chapter ${chapter.chapterNumber}" } + "\n" + rawParagraphs.joinToString("\n")
                }

                sherpaOnnxTtsEngine.selectedVoiceId = selectedVoiceId
                sherpaOnnxTtsEngine.selectedSpeakerId = getSpeakerId(selectedVoiceId)
                withContext(Dispatchers.IO) {
                    sherpaOnnxTtsEngine.initOnnx()
                }
                sherpaOnnxTtsEngine.speak(
                    text = textToSpeak,
                    speed = ttsSpeed,
                    pitch = ttsPitch,
                    onStart = { premiumIdx ->
                        coroutineScope.launch(Dispatchers.Main) {
                            ttsActiveParagraphIndex = if (startFromParagraphIndex >= 0) {
                                startFromParagraphIndex + premiumIdx
                            } else {
                                premiumIdx - 1
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastPersistMs >= PERSIST_INTERVAL_MS) {
                                lastPersistMs = now
                                saveTtsProgress(notify = false)
                                loadResumableTtsSession()
                            }
                            if (now - lastNotificationMs >= NOTIFICATION_INTERVAL_MS) {
                                lastNotificationMs = now
                                showTtsNotification()
                            }
                        }
                    },
                    onDone = {
                        coroutineScope.launch(Dispatchers.Main) {
                            if (!ttsIsPlaying || ttsIsPaused) return@launch
                            if (sleepTimerMinutes == -1) {
                                addLog("End of chapter reached for sleep timer. Pausing playback.")
                                pauseTts()
                            } else {
                                playNextChapterTts()
                            }
                        }
                    },
                    onError = { errorMsg ->
                        coroutineScope.launch(Dispatchers.Main) {
                            addLog("Piper TTS Error: $errorMsg")
                            stopTts()
                        }
                    }
                )

                showTtsNotification()
            }
            return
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

                // Ensure language is set
                try {
                    if (tts?.language == null) {
                        tts?.language = Locale.getDefault()
                    }
                } catch (_: Exception) {
                    try { tts?.language = Locale.US } catch (_: Exception) {}
                }

                tts?.setPitch(ttsPitch)
                tts?.setSpeechRate(ttsSpeed)

                val glossary = repository.getGlossary(book.id)
                val cleanText = repository.applyGlossary(text, glossary)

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
                speechUnits = buildSpeechUnits(rawParagraphs, startIdx)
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
                            try { tts?.language = Locale.getDefault() } catch (_: Exception) {}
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
                                    if (now - lastPersistMs >= PERSIST_INTERVAL_MS) {
                                        lastPersistMs = now
                                        saveTtsProgress(notify = false)
                                        loadResumableTtsSession()
                                    }
                                    if (now - lastNotificationMs >= NOTIFICATION_INTERVAL_MS) {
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
                                            pauseTts()
                                        } else {
                                            playNextChapterTts()
                                        }
                                    }
                                } else if (unitIdx >= nextUnitToQueue - QUEUE_REFILL_THRESHOLD) {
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
                    speakResult = tts?.speak(chapter.title, TextToSpeech.QUEUE_ADD, null, "title_${chapter.id}") ?: TextToSpeech.ERROR
                    ttsActiveParagraphIndex = -1
                } else {
                    ttsActiveParagraphIndex = startFromParagraphIndex
                }

                if (speakResult == TextToSpeech.ERROR) {
                    addLog("Warning: TextToSpeech.speak() returned ERROR. Attempting auto-recovery...")
                    isTtsReady = false
                    try { tts?.shutdown() } catch (_: Exception) {}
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

    private var lastSavedPositionChapterId: String? = null

    /**
     * Updates only the reading position, on a fresh copy of the book: the book captured when
     * playback started is stale, and writing it back would undo downloads and edits made since.
     */
    private suspend fun saveBookPosition(bookId: String, chapter: ChapterEntity) {
        val fresh = repository.getBook(bookId) ?: return
        repository.updateBook(
            fresh.copy(
                lastReadChapterId = chapter.id,
                lastReadChapterNumber = maxOf(fresh.lastReadChapterNumber, chapter.chapterNumber)
            )
        )
    }

    fun playNextChapterTts() {
        if (!ttsIsPlaying && !ttsIsPaused) return
        val book = ttsPlayingBook ?: return
        val currentChapter = ttsPlayingChapter ?: return

        coroutineScope.launch(Dispatchers.IO) {
            val freshBook = repository.getBook(book.id) ?: book
            val chapters = repository.getChapters(book.id)
            val currentIdx = chapters.indexOfFirst { it.id == currentChapter.id }
            if (currentIdx != -1 && currentIdx < chapters.size - 1) {
                var nextChapter = chapters[currentIdx + 1]
                // Not downloaded yet: fetch it first. Speaking an empty chapter stalled playback
                // (nothing to advance from) or marked it read without reading it.
                if (nextChapter.content.isBlank()) {
                    scraping.downloadSingleChapter(nextChapter)
                    nextChapter = repository.getChapter(nextChapter.id) ?: nextChapter
                }
                if (nextChapter.content.isBlank()) {
                    addLog("Next chapter couldn't be downloaded; stopping read-aloud.")
                    withContext(Dispatchers.Main) { stopTts() }
                    return@launch
                }
                // Read the polished text when the novel has polish on.
                val text = com.example.NovelHoarderApp.getContainer(application).polisher.contentFor(nextChapter)
                val shown = nextChapter.copy(content = text)
                withContext(Dispatchers.Main) {
                    speak(shown.content, freshBook, shown)
                }
            } else {
                withContext(Dispatchers.Main) {
                    stopTts()
                }
            }
        }
    }

    fun playPreviousChapterTts() {
        val book = ttsPlayingBook ?: return
        val currentChapter = ttsPlayingChapter ?: return

        coroutineScope.launch(Dispatchers.IO) {
            val freshBook = repository.getBook(book.id) ?: book
            val chapters = repository.getChapters(book.id)
            val currentIdx = chapters.indexOfFirst { it.id == currentChapter.id }
            if (currentIdx > 0) {
                val prev = chapters[currentIdx - 1]
                val prevChapter = prev.copy(
                    content = com.example.NovelHoarderApp.getContainer(application).polisher.contentFor(prev)
                )
                withContext(Dispatchers.Main) {
                    speak(prevChapter.content, freshBook, prevChapter)
                }
            } else {
                withContext(Dispatchers.Main) {
                    speak(currentChapter.content, freshBook, currentChapter, startFromParagraphIndex = -1)
                }
            }
        }
    }

    fun pauseTts(abandonFocus: Boolean = true, isTransientFocusLoss: Boolean = false) {
        ttsIsPlaying = false
        ttsIsPaused = true
        TtsPlaybackService.updateWakeLock(false)

        sherpaOnnxTtsEngine.stop()
        tts?.stop()
        speechUnits = emptyList()
        nextUnitToQueue = 0

        if (abandonFocus) {
            audioFocusHelper.abandonFocus()
        }
        saveTtsProgress(notify = true)
        loadResumableTtsSession()

        // Persistent timer handling:
        if (!isTransientFocusLoss) {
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

    fun resumeTts(isTransientFocusGain: Boolean = false) {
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

    fun stopTts() {
        // Persist final chapter & paragraph BEFORE clearing TTS state so returning to the app
        // stays right where listening stopped instead of jumping back to an earlier chapter.
        val finalBook = ttsPlayingBook
        val finalChapter = ttsPlayingChapter
        val finalPara = (ttsActiveParagraphIndex ?: 0).coerceAtLeast(0)
        if (finalBook != null && finalChapter != null) {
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
            }
            runCatching { com.example.background.ContinueReadingWidget.refresh(application) }
        }

        ttsIsPlaying = false
        ttsIsPaused = false
        TtsPlaybackService.updateWakeLock(false)

        sherpaOnnxTtsEngine.stop()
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

    fun saveTtsProgress(notify: Boolean = true) {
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

    fun clearTtsProgress() {
        prefs.edit()
            .remove("tts_resume_book_id")
            .remove("tts_resume_chapter_id")
            .remove("tts_resume_para")
            .remove("tts_was_playing")
            .apply()
    }

    fun loadResumableTtsSession() {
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

    fun resumeLastSession() {
        val bookId = prefs.getString("tts_resume_book_id", "") ?: ""
        val chapterId = prefs.getString("tts_resume_chapter_id", "") ?: ""
        val para = prefs.getInt("tts_resume_para", -1)
        if (bookId.isNotEmpty() && chapterId.isNotEmpty()) {
            coroutineScope.launch(Dispatchers.IO) {
                val book = repository.getBook(bookId)
                val chapter = repository.getChapter(chapterId)?.let {
                    it.copy(content = com.example.NovelHoarderApp.getContainer(application).polisher.contentFor(it))
                }
                if (book != null && chapter != null) {
                    withContext(Dispatchers.Main) {
                        speak(chapter.content, book, chapter, startFromParagraphIndex = para)
                    }
                }
            }
        }
    }

    fun seekToParagraph(index: Int) {
        val book = ttsPlayingBook ?: return
        val chapter = ttsPlayingChapter ?: return
        val clampedIndex = index.coerceIn(-1, ttsTotalParagraphs - 1)
        speak(chapter.content, book, chapter, startFromParagraphIndex = clampedIndex)
    }

    fun skipParagraph(delta: Int) {
        val current = ttsActiveParagraphIndex ?: -1
        val next = current + delta
        seekToParagraph(next)
    }

    fun addLog(msg: String) {
        scraping.addLog(msg)
    }
}
