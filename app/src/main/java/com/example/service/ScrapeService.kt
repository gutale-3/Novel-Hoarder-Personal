package com.example.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity

class ScrapeService : Service() {

    private lateinit var notificationManager: NotificationManager

    companion object {
        const val ACTION_START = "com.example.action.START_SCRAPING"
        const val ACTION_UPDATE = "com.example.action.UPDATE_SCRAPING"
        const val ACTION_STOP = "com.example.action.STOP_SCRAPING"

        const val EXTRA_BOOK_NAME = "book_name"
        const val EXTRA_TOTAL_CHAPTERS = "total_chapters"
        const val EXTRA_CURRENT_CHAPTER = "current_chapter"
        const val EXTRA_STATUS = "status"

        const val CHANNEL_ID = "scrape_service_channel"
        const val NOTIFICATION_ID = 1003

        fun start(context: Context, bookName: String, totalChapters: Int) {
            try {
                val intent = Intent(context, ScrapeService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_BOOK_NAME, bookName)
                    putExtra(EXTRA_TOTAL_CHAPTERS, totalChapters)
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) { android.util.Log.w("ScrapeService", "Failed to start foreground download service", e) }
        }

        fun update(context: Context, currentChapter: Int, status: String) {
            val intent = Intent(context, ScrapeService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_CURRENT_CHAPTER, currentChapter)
                putExtra(EXTRA_STATUS, status)
            }
            // Throws when the app is in the background and the service isn't running.
            try { context.startService(intent) } catch (e: Exception) { android.util.Log.w("ScrapeService", "Failed to update download service status", e) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScrapeService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                // Not running (or not allowed to start): just make sure no progress card is left.
                runCatching {
                    (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Novel Scraper Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress of background novel scraping"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private var bookName: String = "Novel"
    private var totalChapters: Int = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                bookName = intent.getStringExtra(EXTRA_BOOK_NAME) ?: "Novel"
                totalChapters = intent.getIntExtra(EXTRA_TOTAL_CHAPTERS, 0)
                
                val notification = buildNotification(0, "Starting...")
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                } catch (e: Exception) { android.util.Log.w("ScrapeService", "Failed to promote download service to foreground", e) }
            }
            ACTION_UPDATE -> {
                val currentChapter = intent.getIntExtra(EXTRA_CURRENT_CHAPTER, 0)
                val status = intent.getStringExtra(EXTRA_STATUS) ?: ""
                val notification = buildNotification(currentChapter, status)
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
            ACTION_STOP -> {
                stopForeground(true)
                notificationManager.cancel(NOTIFICATION_ID)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(currentChapter: Int, status: String): android.app.Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = "Scraping: $bookName"
        val contentText = if (totalChapters > 0) {
            "Chapter $currentChapter of $totalChapters ($status)"
        } else {
            status
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.example.R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)

        if (totalChapters > 0) {
            builder.setProgress(totalChapters, currentChapter, false)
        } else {
            builder.setProgress(100, 0, true)
        }

        return builder.build()
    }

    /**
     * Android 15+ allows a data-sync service about 6 hours a day; past that the app is killed
     * unless the service stops. The download itself keeps going while the app is open.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    @Deprecated("Pre-Android 15 signature")
    override fun onTimeout(startId: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
