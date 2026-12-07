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

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var currentBookName: String = "Novel"

        @Volatile
        private var currentTotalChapters: Int = 0

        fun start(context: Context, bookName: String, totalChapters: Int) {
            currentBookName = bookName
            currentTotalChapters = totalChapters
            try {
                val intent = Intent(context, ScrapeService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_BOOK_NAME, bookName)
                    putExtra(EXTRA_TOTAL_CHAPTERS, totalChapters)
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // Background start restrictions — scraping continues without FGS
            }
        }

        fun update(context: Context, currentChapter: Int, status: String) {
            if (!isRunning) return
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val notification = buildNotification(context, currentBookName, currentTotalChapters, currentChapter, status)
                nm.notify(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
                // Ignore notification update errors if permission revoked or background restricted
            }
        }

        fun stop(context: Context) {
            isRunning = false
            try {
                context.stopService(Intent(context, ScrapeService::class.java))
            } catch (_: Exception) {
                // Ignore if service was not running
            }
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {}
        }

        private fun buildNotification(
            context: Context,
            bookName: String,
            totalChapters: Int,
            currentChapter: Int,
            status: String
        ): android.app.Notification {
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = "Scraping: $bookName"
            val contentText = if (totalChapters > 0) {
                "Chapter $currentChapter of $totalChapters ($status)"
            } else {
                status
            }

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(com.example.R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(contentText)
                .setContentIntent(pendingIntent)
                .setOngoing(true)

            if (totalChapters > 0) {
                builder.setProgress(totalChapters, currentChapter, false)
            } else {
                builder.setProgress(100, 0, true)
            }

            return builder.build()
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                currentBookName = intent.getStringExtra(EXTRA_BOOK_NAME) ?: "Novel"
                currentTotalChapters = intent.getIntExtra(EXTRA_TOTAL_CHAPTERS, 0)

                val notification = buildNotification(this, currentBookName, currentTotalChapters, 0, "Starting...")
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
                    isRunning = true
                } catch (e: Exception) {
                    isRunning = false
                }
            }
            ACTION_UPDATE -> {
                val currentChapter = intent.getIntExtra(EXTRA_CURRENT_CHAPTER, 0)
                val status = intent.getStringExtra(EXTRA_STATUS) ?: ""
                val notification = buildNotification(this, currentBookName, currentTotalChapters, currentChapter, status)
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
            ACTION_STOP -> {
                isRunning = false
                androidx.core.app.ServiceCompat.stopForeground(this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
