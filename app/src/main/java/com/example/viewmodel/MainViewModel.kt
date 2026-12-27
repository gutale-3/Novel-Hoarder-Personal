package com.example.viewmodel

import android.util.Log
import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.NovelHoarderApp
import com.example.data.ai.AiProviderRegistry
import com.example.data.local.*
import com.example.data.plugin.PluginManager
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudSync
import com.example.ui.theme.AppTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container: AppContainer = NovelHoarderApp.getContainer(application)

    private val repository: NovelRepository get() = container.repository
    val settings: SettingsManager get() = container.settings
    val pluginManager: PluginManager get() = container.pluginManager
    val aiRegistry: AiProviderRegistry get() = container.aiRegistry
    val aiFeatures: AiFeaturesManager get() = container.aiFeatures
    val cloudSync: CloudSync get() = container.cloudSync
    val scraping: ScrapingManager get() = container.scraping
    val tts: TtsPlaybackManager get() = container.tts
    val library: LibraryManager get() = container.library
    val progress: ReadingProgressManager get() = container.progress
    val stats: ReadingStatsManager get() = container.stats
    val textRules: TextReplacementManager get() = container.textRules
    val sourceMigration: SourceMigrationManager get() = container.sourceMigration
    val manualCapture: ManualCaptureManager get() = container.manualCapture
    val chapterTags: ChapterTagManager get() = container.chapterTags
    val batch = BatchImport(application)
    fun importBatch(uris: List<android.net.Uri>) = batch.run(viewModelScope, novels, uris)
    val novels: NovelDataManager get() = container.novels
    val chapterEdits: ChapterEditManager get() = container.chapterEdits
    val backups: BackupManager get() = container.backups

    private val prefs = application.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)

    var focusModeEnabled: Boolean
        get() = tts.focusModeEnabled
        set(value) { tts.focusModeEnabled = value }

    var ttsAutoScrollEnabled: Boolean
        get() = tts.ttsAutoScrollEnabled
        set(value) { tts.ttsAutoScrollEnabled = value }

    var ttsTotalParagraphs: Int
        get() = tts.ttsTotalParagraphs
        set(value) { tts.ttsTotalParagraphs = value }

    var showTtsSpeedDialog by mutableStateOf(false)
    var showTtsPitchDialog by mutableStateOf(false)
    var showTtsEngineDialog by mutableStateOf(false)
    var showTtsVoiceDialog by mutableStateOf(false)

    // Resumable session state
    var hasResumableSession: Boolean
        get() = progress.hasResumableSession
        set(value) { progress.hasResumableSession = value }

    var resumeBookId: String
        get() = progress.resumeBookId
        set(value) { progress.resumeBookId = value }

    var resumeChapterId: String
        get() = progress.resumeChapterId
        set(value) { progress.resumeChapterId = value }

    var resumeParagraph: Int
        get() = progress.resumeParagraph
        set(value) { progress.resumeParagraph = value }

    var resumeBookName: String
        get() = progress.resumeBookName
        set(value) { progress.resumeBookName = value }

    var resumeChapterTitle: String
        get() = progress.resumeChapterTitle
        set(value) { progress.resumeChapterTitle = value }

    val currentTheme: AppTheme get() = settings.currentTheme
    val readerFontSize: Int get() = settings.readerFontSize
    val readerFontFamily: String get() = settings.readerFontFamily
    val defaultUserAgent: String get() = settings.defaultUserAgent

    // --- Auto-download / Reading Queue ---
    val autoDownloadNextEnabled: Boolean get() = settings.autoDownloadNextEnabled

    // --- Reader Settings ---
    val readerTheme: String get() = settings.readerTheme
    val readerLineHeight: Float get() = settings.readerLineHeight
    val readerMargin: Int get() = settings.readerMargin
    val readerLetterSpacing: Float get() = settings.readerLetterSpacing
    val readerCustomFontPath: String get() = settings.readerCustomFontPath
    val readerCustomFontName: String get() = settings.readerCustomFontName
    val readerJustificationEnabled: Boolean get() = settings.readerJustificationEnabled
    val readerHyphenationEnabled: Boolean get() = settings.readerHyphenationEnabled
    val readerAmbientSyncEnabled: Boolean get() = settings.readerAmbientSyncEnabled

    // --- Summary Prompt ---
    val recapPrompt: String get() = settings.recapPrompt

    // --- Multi-Select Mode for Library ---
    var isLibraryMultiSelectMode by mutableStateOf(false)
    var selectedLibraryBookIds by mutableStateOf<Set<String>>(emptySet())

    // --- Deleted Items (Trash) Flows ---
    val deletedBooks get() = repository.deletedBooks
    val deletedChapters get() = repository.deletedChapters

    // --- Scraper State Delegations ---
    var failedChaptersList: List<MissingChapter>
        get() = scraping.failedChaptersList
        set(value) { scraping.failedChaptersList = value }

    var scrapeUrl: String
        get() = scraping.scrapeUrl
        set(value) { scraping.scrapeUrl = value }

    var scrapeBookName: String
        get() = scraping.scrapeBookName
        set(value) { scraping.scrapeBookName = value }

    var maxChaptersInput: String
        get() = scraping.maxChaptersInput
        set(value) { scraping.maxChaptersInput = value }

    var fromChapterInput: String
        get() = scraping.fromChapterInput
        set(value) { scraping.fromChapterInput = value }

    var toChapterInput: String
        get() = scraping.toChapterInput
        set(value) { scraping.toChapterInput = value }

    var selectedFormat: String
        get() = scraping.selectedFormat
        set(value) { scraping.selectedFormat = value }

    var aggressiveClean: Boolean
        get() = scraping.aggressiveClean
        set(value) { scraping.aggressiveClean = value }

    val scrapeLogs get() = scraping.scrapeLogs

    var isScraping: Boolean
        get() = scraping.isScraping
        set(value) { scraping.isScraping = value }

    var isScrapePaused: Boolean
        get() = scraping.isScrapePaused
        set(value) { scraping.isScrapePaused = value }

    var shouldSkipCurrentChapter: Boolean
        get() = scraping.shouldSkipCurrentChapter
        set(value) { scraping.shouldSkipCurrentChapter = value }

    var isSearchingMissing: Boolean
        get() = scraping.isSearchingMissing
        set(value) { scraping.isSearchingMissing = value }

    var missingChaptersToScrape: List<MissingChapter>
        get() = scraping.missingChaptersToScrape
        set(value) { scraping.missingChaptersToScrape = value }

    var missingChaptersSummary: String
        get() = scraping.missingChaptersSummary
        set(value) { scraping.missingChaptersSummary = value }

    var checkingNewChaptersBookId: String?
        get() = scraping.checkingNewChaptersBookId
        set(value) { scraping.checkingNewChaptersBookId = value }

    var isCheckingNewChapters: Boolean
        get() = scraping.isCheckingNewChapters
        set(value) { scraping.isCheckingNewChapters = value }

    var showNewChaptersDialog: Boolean
        get() = scraping.showNewChaptersDialog
        set(value) { scraping.showNewChaptersDialog = value }

    var newChaptersFoundCount: Int
        get() = scraping.newChaptersFoundCount
        set(value) { scraping.newChaptersFoundCount = value }

    var checkedBookEntity: BookEntity?
        get() = scraping.checkedBookEntity
        set(value) { scraping.checkedBookEntity = value }

    var newChaptersList: List<MissingChapter>
        get() = scraping.newChaptersList
        set(value) { scraping.newChaptersList = value }

    var scrapingStatus: String
        get() = scraping.scrapingStatus
        set(value) { scraping.scrapingStatus = value }

    var currentChapterNum: Int
        get() = scraping.currentChapterNum
        set(value) { scraping.currentChapterNum = value }

    var totalChaptersToScrape: Int
        get() = scraping.totalChaptersToScrape
        set(value) { scraping.totalChaptersToScrape = value }

    var scrapeProgress: Float
        get() = scraping.scrapeProgress
        set(value) { scraping.scrapeProgress = value }

    var showCaptchaDialog: Boolean
        get() = scraping.showCaptchaDialog
        set(value) { scraping.showCaptchaDialog = value }

    var captchaUrl: String
        get() = scraping.captchaUrl
        set(value) { scraping.captchaUrl = value }

    var showManualBrowser: Boolean
        get() = scraping.showManualBrowser
        set(value) { scraping.showManualBrowser = value }

    var manualBrowserUrl: String
        get() = scraping.manualBrowserUrl
        set(value) { scraping.manualBrowserUrl = value }

    var rescrapingChapterId: String?
        get() = scraping.rescrapingChapterId
        set(value) { scraping.rescrapingChapterId = value }

    var isRescrapingBookId: String?
        get() = scraping.isRescrapingBookId
        set(value) { scraping.isRescrapingBookId = value }

    var rescrapeBookProgress: Float
        get() = scraping.rescrapeBookProgress
        set(value) { scraping.rescrapeBookProgress = value }

    init {
        container.library.onClearSelection = {
            isLibraryMultiSelectMode = false
            selectedLibraryBookIds = emptySet()
        }
        container.aiFeatures.aggressiveCleanProvider = { container.scraping.aggressiveClean }
        container.library.scheduleChapterUpdatesCheck()
    }

    // --- Stats state (Optimized Reactive Flows) ---
    val allBookStatsMap: StateFlow<Map<String, BookStats>> = repository.allBookStatsFlow
        .map { list -> list.associateBy { it.bookId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val totalBooks = repository.allBooks.map { it.size }
    val totalChapters: StateFlow<Int> = repository.allBookStatsFlow
        .map { list -> list.sumOf { it.totalChapters } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val totalDownloadedChapters: StateFlow<Int> = repository.allBookStatsFlow
        .map { list -> list.sumOf { it.downloadedCount } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    // --- Search Helper ---
    suspend fun searchChapters(bookId: String?, query: String): List<ChapterEntity> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        if (bookId.isNullOrEmpty()) {
            repository.searchAllChapters(query.trim())
        } else {
            repository.searchChaptersInBook(bookId, query.trim())
        }
    }

    // --- Storage Maintenance ---
    suspend fun getStorageBreakdown(context: Context) = com.example.util.StorageMaintenanceManager.computeStorageBreakdown(context, repository)
    suspend fun cleanTempExportFiles(context: Context) = com.example.util.StorageMaintenanceManager.cleanTempExportFiles(context)
    suspend fun cleanOrphanedCovers(context: Context) = com.example.util.StorageMaintenanceManager.cleanOrphanedCovers(context, repository)
    suspend fun vacuumDatabase(context: Context) = com.example.util.StorageMaintenanceManager.vacuumDatabase(context)
    suspend fun purgeReadChaptersContent() = com.example.util.StorageMaintenanceManager.purgeReadChaptersContent(repository)

    // --- TTS Minimize State ---
    var isTtsPlayerBarMinimized by mutableStateOf(true)

    // --- Text To Speech (TTS) System (Native Android Voices) ---
    var isTtsReady: Boolean
        get() = tts.isTtsReady
        set(value) { tts.isTtsReady = value }

    var ttsVoices: List<VoiceOption>
        get() = tts.ttsVoices
        set(value) { tts.ttsVoices = value }

    var selectedVoiceId: String
        get() = tts.selectedVoiceId
        set(value) { tts.selectedVoiceId = value }

    var previewingVoiceId: String?
        get() = tts.previewingVoiceId
        set(value) { tts.previewingVoiceId = value }

    // TTS Playback state
    var ttsPlayingBook: BookEntity?
        get() = tts.ttsPlayingBook
        set(value) { tts.ttsPlayingBook = value }

    var ttsPlayingChapter: ChapterEntity?
        get() = tts.ttsPlayingChapter
        set(value) { tts.ttsPlayingChapter = value }

    var ttsIsPlaying: Boolean
        get() = tts.ttsIsPlaying
        set(value) { tts.ttsIsPlaying = value }

    var ttsIsPaused: Boolean
        get() = tts.ttsIsPaused
        set(value) { tts.ttsIsPaused = value }

    var ttsPitch: Float
        get() = tts.ttsPitch
        set(value) { tts.ttsPitch = value }

    var ttsSpeed: Float
        get() = tts.ttsSpeed
        set(value) { tts.ttsSpeed = value }

    var ttsActiveParagraphIndex: Int?
        get() = tts.ttsActiveParagraphIndex
        set(value) { tts.ttsActiveParagraphIndex = value }

    var sleepTimerMinutes: Int
        get() = tts.sleepTimerMinutes
        set(value) { tts.sleepTimerMinutes = value }

    var sleepTimerRemainingSeconds: Int?
        get() = tts.sleepTimerRemainingSeconds
        set(value) { tts.sleepTimerRemainingSeconds = value }

    var sleepTimerAutoRestart: Boolean
        get() = tts.sleepTimerAutoRestart
        set(value) { tts.updateSleepTimerAutoRestart(value) }

    var sleepTimerFadeOutEnabled: Boolean
        get() = tts.sleepTimerFadeOutEnabled
        set(value) { tts.setSleepTimerFadeOut(value) }

    var autoGrabNewChapters: Boolean
        get() = settings.autoGrabNewChapters
        set(value) { settings.updateAutoGrabNewChapters(value) }

    // --- Chapter Recap & Novel Summary State ---
    private val _chapterRecapLoading = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val chapterRecapLoading = _chapterRecapLoading.asStateFlow()

    // --- Chapter Recap ---
    private fun recapRevision(chapter: ChapterEntity) = com.example.util.ContentHash.of(
        listOf("v1", chapter.title, chapter.content, settings.recapPrompt,
            aiRegistry.geminiProvider.modelChoice).joinToString("\u0000")
    )

    suspend fun cachedRecap(id: String): String? {
        val chapter = repository.getChapter(id) ?: return null
        if (prefs.getString("recap_revision_$id", null) != recapRevision(chapter)) return null
        return repository.getChapterRecap(id)?.summary
    }

    suspend fun getChapterRecap(passed: ChapterEntity, force: Boolean = false): String? {
        if (!force) cachedRecap(passed.id)?.let { return it }
        val chapter = repository.getChapter(passed.id) ?: passed
        val cacheKey = "recap_revision_" + chapter.id
        val revision = recapRevision(chapter)

        _chapterRecapLoading.update { it + (chapter.id to true) }
        try {
            val provider = aiRegistry.best()
            if (!provider.isAvailable()) {
                return "Add a free Gemini API key in Settings → Summaries to enable chapter recaps and novel summaries."
            }

            val basePrompt = settings.recapPrompt.ifBlank {
                "Provide a concise summary ('Previously on...') of the following chapter. Focus on key plot points and character actions in 2-3 sentences. Do not add metadata or conversational padding."
            }

            val prompt = """
                $basePrompt

                Chapter Title: ${chapter.title}

                Chapter Content:
                ${recapExcerpt(chapter.content)}
            """.trimIndent()

            val response = provider.generate(prompt, jsonMode = false)
            if (!response.startsWith("Error:")) {
                val recap = response.trim()
                repository.insertChapterRecap(
                    ChapterRecapEntity(
                        chapterId = chapter.id,
                        bookId = chapter.bookId,
                        summary = recap
                    )
                )
                prefs.edit().putString(cacheKey, revision).apply()
                return recap
            }
            return response
        } catch (e: Exception) {
            Log.e("MainViewModel", "Chapter recap failed", e)
        } finally {
            _chapterRecapLoading.update { it - chapter.id }
        }
        return null
    }

    /** Cached "Story So Far" novel summary up to the reader's current chapter. */
    fun getCachedNovelSummary(bookId: String): String? =
        prefs.getString("novel_summary_$bookId", null)?.takeIf { it.isNotBlank() }

    /**
     * Summarizes the novel's premise plus the last few chapters up to [currentChapter] so returning
     * to a long novel after days or weeks is effortless. Uses the user's lightweight Gemini key.
     */
    suspend fun getNovelSummary(book: BookEntity, currentChapter: ChapterEntity?, force: Boolean = false): String? =
        withContext(Dispatchers.IO) {
            val cacheKey = "novel_summary_${book.id}"
            val chapterTagKey = "novel_summary_ch_${book.id}"
            val targetChId = currentChapter?.id ?: book.lastReadChapterId.orEmpty()
            if (!force) {
                val cached = prefs.getString(cacheKey, null)
                val cachedCh = prefs.getString(chapterTagKey, null)
                if (!cached.isNullOrBlank() && (targetChId.isBlank() || cachedCh == targetChId)) {
                    return@withContext cached
                }
            }

            val provider = aiRegistry.best()
            if (!provider.isAvailable()) {
                return@withContext "Add a free Gemini API key in Settings → Summaries to generate a 'Story So Far' novel summary."
            }

            val allChapters = repository.getChapters(book.id)
            val currentIdx = currentChapter?.let { ch -> allChapters.indexOfFirst { it.id == ch.id } }
                ?.takeIf { it >= 0 }
                ?: allChapters.indexOfLast { it.isRead }.takeIf { it >= 0 }
                ?: (allChapters.size - 1).coerceAtLeast(0)

            val recentChapters = allChapters
                .take(currentIdx + 1)
                .filter { it.content.isNotBlank() }
                .takeLast(4)

            if (recentChapters.isEmpty() && book.synopsis.isBlank()) {
                return@withContext "No downloaded chapters or synopsis available to summarize yet."
            }

            val excerptBlock = recentChapters.joinToString("\n\n---\n\n") { ch ->
                "Chapter ${ch.chapterNumber}: ${ch.title}\n${ch.content.take(2600)}"
            }.take(10_500)

            val prompt = """
                Write a spoiler-free "Story So Far" catch-up summary for the web novel "${book.title}".
                Cover:
                1. Premise & main character's current goal (2 sentences).
                2. Recent events & active plot threads from the latest chapters (3-4 bullet points).
                3. Key characters currently involved (brief list).
                Keep it crisp, clear, and easy to skim. Do not mention anything beyond the provided text.

                Synopsis:
                ${book.synopsis.take(1200)}

                Recent Chapters Read:
                $excerptBlock
            """.trimIndent()

            val response = provider.generate(prompt, jsonMode = false)
            if (!response.startsWith("Error:")) {
                val clean = response.trim()
                prefs.edit()
                    .putString(cacheKey, clean)
                    .putString(chapterTagKey, targetChId)
                    .apply()
                return@withContext clean
            }
            response
        }

    /** The start and, most importantly, the end of the chapter (where "previously" left off). */
    private fun recapExcerpt(text: String): String =
        if (text.length <= 6000) text else text.take(2000) + "\n…\n" + text.takeLast(4000)

    // --- Bulk Find & Replace (Non-AI Utility) ---
    suspend fun bulkFindAndReplace(
        bookId: String?,
        findText: String,
        replaceText: String,
        scopeAllBooks: Boolean
    ): Pair<Int, Int> = textRules.bulkFindAndReplace(bookId, findText, replaceText, scopeAllBooks)

    override fun onCleared() {
        super.onCleared()
        // Note: TtsPlaybackManager is an Application-level singleton managed by AppContainer.
        // It persists background playback and service lifecycle independently of Activity recreation.
    }
}

data class VoiceOption(
    val id: String,
    val name: String,
    val locale: java.util.Locale
)
