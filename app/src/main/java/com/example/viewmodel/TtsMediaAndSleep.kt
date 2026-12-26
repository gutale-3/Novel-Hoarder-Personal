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

internal fun TtsPlaybackManager.scheduleExactSleepAlarm(triggerElapsedRealtime: Long) {
    val context = application.applicationContext
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
    val intent = Intent(TtsPlaybackManager.ACTION_SLEEP_TIMER_EXPIRED).apply { setPackage(context.packageName) }
    val pendingIntent = PendingIntent.getBroadcast(
        context,
        TtsPlaybackManager.SLEEP_ALARM_REQUEST_CODE,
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
        } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to schedule fallback sleep alarm", e) }
    }
}

internal fun TtsPlaybackManager.cancelExactSleepAlarm() {
    val context = application.applicationContext
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
    val intent = Intent(TtsPlaybackManager.ACTION_SLEEP_TIMER_EXPIRED).apply { setPackage(context.packageName) }
    val pendingIntent = PendingIntent.getBroadcast(
        context,
        TtsPlaybackManager.SLEEP_ALARM_REQUEST_CODE,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    try {
        alarmManager.cancel(pendingIntent)
    } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to cancel sleep alarm", e) }
}

@Suppress("UNUSED_PARAMETER")

internal fun TtsPlaybackManager.startSleepTimerImpl(minutes: Int) {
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

internal fun TtsPlaybackManager.startSleepTimerCountdownImpl() {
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

internal fun TtsPlaybackManager.onSleepTimerFinishedImpl() {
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

internal fun TtsPlaybackManager.initMediaSessionImpl() {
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

internal fun TtsPlaybackManager.updatePlaybackStateImpl() {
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

internal fun TtsPlaybackManager.getDownsampledCover(coverPath: String?, bookId: String?): Bitmap? {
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

internal fun TtsPlaybackManager.buildTtsNotificationImpl(): Notification? {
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

internal fun TtsPlaybackManager.showTtsNotificationImpl() {
    val notification = buildTtsNotification() ?: return
    val context = application.applicationContext
    if (!TtsPlaybackService.isRunning) {
        TtsPlaybackService.start(context)
        return
    }
    try {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(notificationId, notification)
    } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to post TTS playback notification", e) }
}

internal fun TtsPlaybackManager.dismissTtsNotificationImpl() {
    val context = application.applicationContext
    val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    notificationManager.cancel(notificationId)
    TtsPlaybackService.stop(context)
}

internal fun TtsPlaybackManager.registerTtsReceiverImpl() {
    if (!isReceiverRegistered) {
        val context = application.applicationContext
        val filter = IntentFilter().apply {
            addAction("com.example.ACTION_PLAY_PAUSE")
            addAction("com.example.ACTION_PREV_CHAPTER")
            addAction("com.example.ACTION_NEXT_CHAPTER")
            addAction("com.example.ACTION_STOP_TTS")
            addAction(TtsPlaybackManager.ACTION_SLEEP_TIMER_EXPIRED)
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
            } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to register TTS broadcast receiver", e) }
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
            } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to register audio-becoming-noisy receiver", e) }
        }

        isReceiverRegistered = true
    }
}

internal fun TtsPlaybackManager.unregisterTtsReceiverImpl() {
    if (isReceiverRegistered) {
        val context = application.applicationContext
        try { context.unregisterReceiver(ttsReceiver) } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to unregister TTS broadcast receiver", e) }
        try { context.unregisterReceiver(noisyReceiver) } catch (e: Exception) { android.util.Log.w("TtsPlaybackManager", "Failed to unregister audio-becoming-noisy receiver", e) }
        isReceiverRegistered = false
    }
}

