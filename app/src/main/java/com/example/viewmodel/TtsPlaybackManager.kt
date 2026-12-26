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

    // Text To Speech (TTS) System state (Native Android Voices)
    private var tts: TextToSpeech? = null
    var isTtsReady by mutableStateOf(false)
    @Volatile
    private var isInitializingTts = false
    private val pendingInitCallbacks = mutableListOf<() -> Unit>()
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
        ttsVolumeMultiplier = volume.coerceIn(0.0f, 1.0f)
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
        val savedVoice = prefs.getString("tts_selected_voice", "") ?: ""
        selectedVoiceId = if (savedVoice.isNotBlank() && !isLegacyRemovedVoice(savedVoice)) {
            savedVoice
        } else {
            "default_system"
        }
    }

    private fun isLegacyRemovedVoice(voiceId: String): Boolean =
        voiceId.startsWith("vits-piper-") || voiceId.startsWith("kokoro-") || voiceId == "premium_piper"

    private fun cleanUpLegacyNeuralFiles() {
        try {
            val voicesDir = File(application.filesDir, "piper_voices")
            if (voicesDir.exists()) voicesDir.deleteRecursively()
            val gemmaModel = File(application.filesDir, "gemma.task")
            if (gemmaModel.exists()) gemmaModel.delete()
        } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
        try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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

    private fun recordBreadcrumb(reason: String, book: BookEntity? = ttsPlayingBook, chapter: ChapterEntity? = ttsPlayingChapter, para: Int? = ttsActiveParagraphIndex) {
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
        } catch (_: Exception) {
            try {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerElapsedRealtime, pendingIntent)
            } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
        } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
        if (minutes == -1) {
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
                    if (sleepTimerFadeOutEnabled && remainingSec in 1..60) {
                        val fadeFactor = (remainingSec.toFloat() / 60.0f).coerceIn(0.02f, 1.0f)
                        applyTtsVolume(fadeFactor)
                    } else if (remainingSec <= 0) {
                        applyTtsVolume(0.0f)
                    } else if (ttsVolumeMultiplier != 1.0f) {
                        applyTtsVolume(1.0f)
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

        addLog("Sleep timer expired ($sleepTimerMinutes min). Pausing playback.")
        recordBreadcrumb("Sleep timer")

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
                    Log.e("TtsPlaybackManager", "Couldn't save the sleep-timer bookmark", e)
                }
            }
        }

        pauseTts()

        coroutineScope.launch(Dispatchers.Main) {
            delay(150L)
            applyTtsVolume(1.0f)
        }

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
        } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
            } catch (_: Exception) {
                try {
                    context.registerReceiver(ttsReceiver, filter)
                } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
            }

            try {
                val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                ContextCompat.registerReceiver(
                    context,
                    noisyReceiver,
                    noisyFilter,
                    ContextCompat.RECEIVER_EXPORTED
                )
            } catch (_: Exception) {
                try {
                    context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
            }

            isReceiverRegistered = true
        }
    }

    fun unregisterTtsReceiver() {
        if (isReceiverRegistered) {
            val context = application.applicationContext
            try { context.unregisterReceiver(ttsReceiver) } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
            try { context.unregisterReceiver(noisyReceiver) } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
            try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
                    setTtsVoice(matched, restartIfPlaying = false)
                }

                val savedPitch = prefs.getFloat("tts_pitch", 1.0f)
                val savedSpeed = prefs.getFloat("tts_speed", 1.0f)
                ttsPitch = savedPitch
                ttsSpeed = savedSpeed
                try {
                    tts?.setPitch(savedPitch)
                    tts?.setSpeechRate(savedSpeed)
                } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }

                addLog("Android TTS ready with ${ttsVoices.size} system voices.")
                coroutineScope.launch(Dispatchers.Main) {
                    callbacks.forEach { it.invoke() }
                }
            } else {
                isTtsReady = false
                try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
                tts = null
                addLog("ERROR: Failed to initialize Android TextToSpeech engine!")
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

    private fun applyVoiceToEngine(voiceOption: VoiceOption) {
        if (voiceOption.id.startsWith("default_")) {
            try { tts?.language = voiceOption.locale } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
            try { tts?.language = voiceOption.locale } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
        }
    }

    fun setTtsVoice(voiceOption: VoiceOption, restartIfPlaying: Boolean = true) {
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

    private fun buildSpeechUnits(paragraphs: List<String>, startParagraph: Int, pronunciationRules: List<PronunciationRules.Rule>): List<SpeechUnit> {
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500) - 100
        } catch (_: Throwable) {
            3800
        }

        val cleanerOn = com.example.util.TtsSpeechCleaner.isEnabled(application)
        val skipStats = com.example.util.TtsSpeechCleaner.isSkipStatBoxes(application)

        val units = mutableListOf<SpeechUnit>()
        paragraphs.forEachIndexed { idx, rawParagraph ->
            if (idx < startParagraph) return@forEachIndexed
            val cleaned = com.example.util.TtsSpeechCleaner.cleanForSpeech(rawParagraph, cleanerOn, skipStats)
            if (cleaned.isBlank()) return@forEachIndexed
            val paragraph = PronunciationRules.apply(cleaned, pronunciationRules)
            if (paragraph.isBlank()) return@forEachIndexed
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
                    try { tts?.language = Locale.getDefault() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
                    val retryRes = tts?.speak(unit.text, TextToSpeech.QUEUE_ADD, params, id)
                    if (retryRes != TextToSpeech.ERROR) {
                        nextUnitToQueue++
                        continue
                    }
                }
                if (nextUnitToQueue == 0) {
                    addLog("Warning: tts.speak rejected speech unit. Reinitializing engine...")
                    isTtsReady = false
                    try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
                    try { tts?.language = Locale.US } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
                            try { tts?.language = Locale.getDefault() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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
                                            recordBreadcrumb("End of chapter")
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
                    val spokenTitle = PronunciationRules.apply(chapter.title, pronunciationRules)
                    speakResult = tts?.speak(spokenTitle, TextToSpeech.QUEUE_ADD, null, "title_${chapter.id}") ?: TextToSpeech.ERROR
                    ttsActiveParagraphIndex = -1
                } else {
                    ttsActiveParagraphIndex = startFromParagraphIndex
                }

                if (speakResult == TextToSpeech.ERROR) {
                    addLog("Warning: TextToSpeech.speak() returned ERROR. Attempting auto-recovery...")
                    isTtsReady = false
                    try { tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "TtsPlaybackManager error", e) }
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

    /** Attempts to advance playback into the next queued novel ("Up Next") when the current book ends. */
    private suspend fun tryAdvanceToQueuedBook(finishedBookId: String): Boolean {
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

    fun playNextChapterTts() {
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

    fun playPreviousChapterTts() {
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

    fun pauseTts(abandonFocus: Boolean = true, isTransientFocusLoss: Boolean = false) {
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

    private fun triggerQuickCloudSync() {
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                val sync = com.example.NovelHoarderApp.getContainer(application).cloudSync
                if (sync.isEnabled) sync.syncNow()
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
                val chapter = repository.getChapter(chapterId)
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
        recordBreadcrumb("Before seek")
        val clampedIndex = index.coerceIn(-1, (ttsTotalParagraphs - 1).coerceAtLeast(0))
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
