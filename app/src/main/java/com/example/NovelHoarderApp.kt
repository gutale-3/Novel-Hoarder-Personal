/**
 * NovelHoarderApp Application class and AppContainer dependency holder.
 *
 * Provides application-level singletons for offline database, repository, settings,
 * scraping, and TTS playback. Centralizing TtsPlaybackManager in AppContainer guarantees
 * that TtsPlaybackService and MainViewModel share the exact same playback engine instance.
 */
package com.example

import android.app.Application
import android.content.Intent
import android.util.Log
import com.example.data.ai.AiProviderRegistry
import com.example.data.local.AppDatabase
import com.example.data.plugin.PluginManager
import com.example.data.repository.NovelRepository
import com.example.data.scraper.SourceManager
import com.example.ui.CrashActivity
import com.example.viewmodel.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AppContainer(val application: Application) {

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val database by lazy { AppDatabase.getDatabase(application) }
    val repository by lazy { NovelRepository(database.bookDao()) }
    val settings by lazy { SettingsManager(application) }

    val pluginManager by lazy { PluginManager(application) }
    val aiRegistry by lazy { AiProviderRegistry(application) }

    val manualCapture by lazy {
        ManualCaptureManager(application, repository, appScope)
    }

    val scraping by lazy {
        ScrapingManager(
            application = application,
            repository = repository,
            settings = settings,
            coroutineScope = appScope,
            pluginManager = pluginManager,
            manualCapture = manualCapture
        )
    }

    val cloudSync by lazy { com.example.data.sync.CloudSync(application, repository) }
    val novelSearch by lazy { com.example.data.scraper.NovelSearch(application, pluginManager) }
    val sourceFallback by lazy { com.example.data.scraper.SourceFallback(application, novelSearch) }

    val aiFeatures by lazy {
        AiFeaturesManager(repository, settings)
    }

    val tts by lazy {
        TtsPlaybackManager(application, repository, settings, scraping, appScope)
    }

    val library by lazy {
        LibraryManager(application, repository, scraping)
    }

    val progress by lazy {
        ReadingProgressManager(application, repository, tts, appScope)
    }

    val stats by lazy {
        ReadingStatsManager(application, repository, appScope)
    }

    val textRules by lazy {
        TextReplacementManager(repository, appScope) { cloudSync }
    }

    val sourceMigration by lazy {
        SourceMigrationManager(application, repository, appScope)
    }

    val novels by lazy { com.example.viewmodel.NovelDataManager(repository) { cloudSync } }
    val chapterEdits by lazy { com.example.viewmodel.ChapterEditManager(repository) }
    val backups by lazy { com.example.viewmodel.BackupManager(application, repository, settings) }

    val chapterTags by lazy {
        ChapterTagManager(application)
    }

    init {
        SourceManager.pluginManagerProvider = { pluginManager }
    }
}

class NovelHoarderApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        setupCrashHandler()
        container = AppContainer(this)
        // Ensure CloudSync attaches its centralized change tracker to NovelRepository from app launch.
        container.cloudSync
        container.appScope.launch {
            // Picks up site fixes pushed to the GitHub repo without needing a new app build.
            runCatching { container.pluginManager.updateFromRemoteIfDue() }
                .onFailure { Log.w("NovelHoarderApp", "Remote plugin update failed", it) }
            com.example.util.AppUpdater.checkIfDue(this@NovelHoarderApp)
            com.example.util.BackupRestoreManager.undoableRestoreAt(this@NovelHoarderApp) // deletes an undo copy past its 7 days
            // Smart Space Saver: when enabled, prune old read chapters of online novels at most once every 24h.
            if (container.settings.autoPruneReadChaptersEnabled) {
                val p = getSharedPreferences("novel_hoarder_prefs", MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val lastPrune = p.getLong("last_auto_prune_at", 0L)
                if (now - lastPrune >= 24L * 60L * 60L * 1000L) {
                    runCatching {
                        container.repository.pruneOldReadChapters(container.settings.keepLastReadChaptersCount)
                        p.edit().putLong("last_auto_prune_at", now).apply()
                    }.onFailure { Log.w("NovelHoarderApp", "Smart Space Saver auto-prune failed", it) }
                }
            }
        }
        try {
            com.example.background.ChapterUpdateWorker.schedulePeriodicUpdates(this)
            com.example.background.AutoBackupWorker.schedule(this)
            com.example.background.DownloadQueue.schedule(this)
            com.example.background.SiteHealthWorker.schedule(this)
            com.example.background.ChapterAlerts.scheduleDigest(this)
            com.example.background.TextSyncWorker.schedule(this)
            com.example.viewmodel.AutoShelves.start(this, container.repository, container.appScope)
            // One-time: undo pauses left on Tomato by the false "security check" prompts of builds 17–23.
            getSharedPreferences("novel_hoarder_prefs", MODE_PRIVATE).let { p ->
                if (!p.getBoolean("tomato_false_check_cleared", false)) {
                    com.example.data.scraper.DownloadQuota.get(this)
                        .clearChallenge(com.example.data.scraper.SourceKeys.TOMATO)
                    p.edit().putBoolean("tomato_false_check_cleared", true).apply()
                }
            }
        } catch (t: Throwable) {
            Log.e("NovelHoarderApp", "Failed to schedule background chapter updates", t)
        }
    }

    private fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e("NovelHoarderCrash", "Uncaught exception on thread: ${thread.name}", throwable)
                val stackTrace = throwable.stackTraceToString()
                com.example.util.CrashReports.save(
                    this,
                    com.example.util.CrashReports.build(
                        thread.name, throwable.message ?: throwable.javaClass.simpleName, stackTrace
                    )
                )

                val intent = Intent(applicationContext, CrashActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    putExtra("crash_stack_trace", stackTrace)
                    putExtra("crash_error_message", throwable.message ?: throwable.javaClass.simpleName)
                    putExtra("crash_thread", thread.name)
                }
                startActivity(intent)
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            } catch (_: Throwable) {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    companion object {
        @Volatile private var instance: NovelHoarderApp? = null
        @Volatile private var fallbackContainer: AppContainer? = null

        fun getContainer(app: Application): AppContainer {
            (app as? NovelHoarderApp)?.let { return it.container }
            (app.applicationContext as? NovelHoarderApp)?.let { return it.container }
            instance?.let { return it.container }
            return fallbackContainer ?: synchronized(this) {
                fallbackContainer ?: AppContainer(app).also { fallbackContainer = it }
            }
        }
    }
}
