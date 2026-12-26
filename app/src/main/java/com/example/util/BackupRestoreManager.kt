package com.example.util

import android.util.Log
import android.content.Context
import android.net.Uri
import com.example.data.local.*
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Full Offline Backup Archive & Restore Engine.
 * Packages all database tables (Books, Chapters, Bookmarks, Glossaries, Reading Sessions, Replacement Rules)
 * and cover images into a single compressed .nhbackup / .zip archive.
 * Also seamlessly supports restoring from legacy raw JSON backups.
 */
object BackupRestoreManager {

    private const val CHAPTER_ENTRY_PREFIX = "chapters/"

    /** Library plus Trash, so glossaries and bookmarks of trashed novels still have their novel. */
    private suspend fun backupBooks(repository: NovelRepository) =
        repository.getAllBooks() + repository.getDeletedBooks()

    private fun chapterToJson(ch: ChapterEntity) = JSONObject().apply {
        put("id", ch.id)
        put("bookId", ch.bookId)
        put("chapterId", ch.chapterId)
        put("chapterNumber", ch.chapterNumber)
        put("title", ch.title)
        put("url", ch.url)
        put("content", ch.content)
        put("hash", ch.hash)
        put("isRead", ch.isRead)
        put("readAt", ch.readAt ?: 0L)
        put("isArchived", ch.isArchived)
        put("isDeleted", ch.isDeleted)
        put("downloadedAt", ch.downloadedAt)
    }

    private fun chapterFromJson(c: JSONObject, index: Int) = ChapterEntity(
        id = c.getString("id"),
        bookId = c.getString("bookId"),
        chapterId = c.optString("chapterId", "ch_$index"),
        chapterNumber = c.optInt("chapterNumber", index + 1),
        title = c.optString("title", "Chapter ${index + 1}"),
        url = c.optString("url", ""),
        content = c.optString("content", ""),
        hash = c.optString("hash", ""),
        isRead = c.optBoolean("isRead", false),
        readAt = c.optLong("readAt", 0L).takeIf { it > 0 },
        isArchived = c.optBoolean("isArchived", false),
        isDeleted = c.optBoolean("isDeleted", false),
        downloadedAt = c.optLong("downloadedAt", 0L)
    )

    /**
     * Merges incoming backup chapters with local chapters without ever erasing newer or non-blank
     * chapter text already downloaded on this device.
     */
    private suspend fun mergeAndInsertChapters(
        repository: NovelRepository,
        incoming: List<ChapterEntity>,
        sync: com.example.data.sync.CloudSync? = null
    ) {
        if (incoming.isEmpty()) return
        val byBook = incoming.groupBy { it.bookId }
        val merged = ArrayList<ChapterEntity>(incoming.size)
        for ((bookId, list) in byBook) {
            val localById = repository.getAllChaptersIncludingHidden(bookId).associateBy { it.id }
            for (inc in list) {
                val existing = localById[inc.id]
                if (existing == null) {
                    merged += inc
                } else {
                    val keepExistingText = existing.content.isNotBlank() &&
                        (inc.content.isBlank() || existing.downloadedAt > inc.downloadedAt)
                    val finalContent = if (keepExistingText) existing.content else inc.content
                    val finalHash = if (keepExistingText) existing.hash else inc.hash
                    val finalDownloadedAt = if (keepExistingText) existing.downloadedAt else inc.downloadedAt
                    merged += inc.copy(
                        title = inc.title.ifBlank { existing.title },
                        url = inc.url.ifBlank { existing.url },
                        content = finalContent,
                        hash = finalHash,
                        downloadedAt = finalDownloadedAt,
                        isRead = existing.isRead || inc.isRead,
                        readAt = existing.readAt ?: inc.readAt,
                        isArchived = existing.isArchived,
                        isDeleted = existing.isDeleted && inc.isDeleted
                    )
                }
            }
        }
        repository.insertChapters(merged)
        if (sync != null) {
            val liveIds = merged.filter { !it.isDeleted }.map { it.id }
            if (liveIds.isNotEmpty()) sync.recordChaptersRestored(liveIds, onlyIfDeleted = true)
            val restoredTextIds = merged.filter { !it.isDeleted && it.content.isNotBlank() }.map { it.id }
            if (restoredTextIds.isNotEmpty()) sync.clearLocalSpaceSaved(restoredTextIds)
        }
    }

    /**
     * Writes a backup ZIP: library metadata, then one "chapters/<n>.jsonl" entry per novel (one
     * chapter per line, one novel in memory at a time), then covers.
     */
    private suspend fun writeArchive(context: Context, repository: NovelRepository, out: java.io.OutputStream) {
        val meta = generateBackupMetadataJson(repository, includeChapters = false, context = context)
        ZipOutputStream(BufferedOutputStream(out)).use { zipOut ->
            zipOut.putNextEntry(ZipEntry("backup_metadata.json"))
            zipOut.write(meta.toByteArray(Charsets.UTF_8))
            zipOut.closeEntry()

            backupBooks(repository).forEachIndexed { i, book ->
                zipOut.putNextEntry(ZipEntry("$CHAPTER_ENTRY_PREFIX$i.jsonl"))
                for (ch in repository.getAllChaptersIncludingHidden(book.id)) {
                    zipOut.write((chapterToJson(ch).toString() + "\n").toByteArray(Charsets.UTF_8))
                }
                zipOut.closeEntry()
            }

            val coversDir = File(context.filesDir, "covers")
            if (coversDir.exists() && coversDir.isDirectory) {
                coversDir.listFiles()?.forEach { coverFile ->
                    if (coverFile.isFile) {
                        zipOut.putNextEntry(ZipEntry("covers/${coverFile.name}"))
                        coverFile.inputStream().use { it.copyTo(zipOut) }
                        zipOut.closeEntry()
                    }
                }
            }
        }
    }

    /**
     * Reads a backup ZIP: metadata (old backups also carry chapters inside it), covers, and
     * per-novel chapter entries, which are staged to temporary files and inserted in batches
     * after the novels exist (chapters reference their novel).
     */
    private suspend fun readArchive(
        context: Context,
        repository: NovelRepository,
        open: () -> java.io.InputStream?
    ): Int? {
        var jsonString: String? = null
        val coversDir = File(context.filesDir, "covers").apply { mkdirs() }
        val staging = File(context.cacheDir, "restore_chapters").apply { deleteRecursively(); mkdirs() }
        try {
            open()?.use { inputStream ->
                ZipInputStream(BufferedInputStream(inputStream)).use { zipIn ->
                    var entry: ZipEntry? = zipIn.nextEntry
                    var staged = 0
                    while (entry != null) {
                        when {
                            entry.name.startsWith(CHAPTER_ENTRY_PREFIX) && entry.name.endsWith(".jsonl") ->
                                File(staging, "${staged++}.jsonl").outputStream().use { zipIn.copyTo(it) }
                            entry.name == "backup_metadata.json" || entry.name.endsWith(".json") -> {
                                val baos = ByteArrayOutputStream()
                                zipIn.copyTo(baos)
                                jsonString = baos.toString("UTF-8")
                            }
                            entry.name.startsWith("covers/") && !entry.isDirectory ->
                                File(coversDir, File(entry.name).name).outputStream().use { zipIn.copyTo(it) }
                        }
                        zipIn.closeEntry()
                        entry = zipIn.nextEntry
                    }
                }
            }
            val json = jsonString ?: return null
            val books = importJsonString(repository, json, context = context)
            val prevTracker = repository.syncTracker
            val sync = com.example.data.sync.CloudSync(context, repository)
            repository.syncTracker = prevTracker
            withContext(NovelRepository.SuppressSyncTracking) {
                staging.listFiles()?.sortedBy { it.nameWithoutExtension.toIntOrNull() ?: 0 }?.forEach { file ->
                    val batch = ArrayList<ChapterEntity>(300)
                    file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.filter { it.isNotBlank() }.forEachIndexed { i, line ->
                            batch += chapterFromJson(JSONObject(line), i)
                            if (batch.size >= 300) { mergeAndInsertChapters(repository, batch.toList(), sync); batch.clear() }
                        }
                    }
                    if (batch.isNotEmpty()) mergeAndInsertChapters(repository, batch, sync)
                }
            }
            return books
        } finally {
            staging.deleteRecursively()
        }
    }

    suspend fun createFullBackupZip(
        context: Context,
        repository: NovelRepository,
        outputUri: Uri
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val out = context.contentResolver.openOutputStream(outputUri)
                ?: throw java.io.IOException("Could not open the backup file for writing")
            writeArchive(context, repository, out)
            Result.success(repository.getAllBooks().size)
        } catch (e: Exception) {
            Log.e("BackupRestoreManager", "Full backup failed", e)
            Result.failure(e)
        }
    }

    /**
     * @param includeChapters false for ZIP backups, which stream chapters into per-novel entries
     * instead (a whole library as one string runs out of memory on large libraries).
     */
    suspend fun generateBackupMetadataJson(
        repository: NovelRepository,
        includeChapters: Boolean = true,
        context: Context? = null
    ): String = withContext(Dispatchers.IO) {
        val books = backupBooks(repository)
        val allChapters = mutableListOf<ChapterEntity>()
        if (includeChapters) for (book in books) {
            allChapters.addAll(repository.getAllChaptersIncludingHidden(book.id))
        }
        val bookmarks = repository.getAllBookmarks()
        val glossaries = repository.getAllGlossaries()
        val readingSessions = repository.getAllReadingSessions()
        val replacementRules = repository.getAllReplacementRules()

        val root = JSONObject().apply {
            put("format", "novel_hoarder_archive")
            put("version", if (includeChapters) 2 else 3)
            put("chaptersInEntries", !includeChapters)
            put("exportedAt", System.currentTimeMillis())

            // Books
            val booksArray = JSONArray()
            for (book in books) {
                booksArray.put(JSONObject().apply {
                    put("id", book.id)
                    put("url", book.url)
                    put("title", book.title)
                    put("author", book.author)
                    put("synopsis", book.synopsis)
                    put("coverUrl", book.coverUrl ?: "")
                    put("coverLocalPath", book.coverLocalPath ?: "")
                    put("lastReadChapterId", book.lastReadChapterId ?: "")
                    put("totalChapters", book.totalChapters)
                    put("autoArchiveHours", book.autoArchiveHours)
                    put("isDeleted", book.isDeleted)
                    put("updatedAt", book.updatedAt)
                    put("category", book.category)
                    put("lastReadChapterNumber", book.lastReadChapterNumber)
                })
            }
            put("books", booksArray)

            // Chapters
            val chaptersArray = JSONArray()
            for (ch in allChapters) {
                chaptersArray.put(JSONObject().apply {
                    put("id", ch.id)
                    put("bookId", ch.bookId)
                    put("chapterId", ch.chapterId)
                    put("chapterNumber", ch.chapterNumber)
                    put("title", ch.title)
                    put("url", ch.url)
                    put("content", ch.content)
                    put("hash", ch.hash)
                    put("isRead", ch.isRead)
                    put("readAt", ch.readAt ?: 0L)
                    put("isArchived", ch.isArchived)
                    put("isDeleted", ch.isDeleted)
                    put("downloadedAt", ch.downloadedAt)
                })
            }
            put("chapters", chaptersArray)

            // Bookmarks
            val bookmarksArray = JSONArray()
            for (bm in bookmarks) {
                bookmarksArray.put(JSONObject().apply {
                    put("id", bm.id)
                    put("bookId", bm.bookId)
                    put("chapterId", bm.chapterId)
                    put("paragraphIndex", bm.paragraphIndex)
                    put("text", bm.text)
                    put("note", bm.note)
                    put("timestamp", bm.timestamp)
                })
            }
            put("bookmarks", bookmarksArray)

            // Glossaries
            val glossariesArray = JSONArray()
            for (gl in glossaries) {
                glossariesArray.put(JSONObject().apply {
                    put("id", gl.id)
                    put("bookId", gl.bookId)
                    put("originalText", gl.originalText)
                    put("replacementText", gl.replacementText)
                })
            }
            put("glossaries", glossariesArray)

            // Reading Sessions
            val sessionsArray = JSONArray()
            for (sess in readingSessions) {
                sessionsArray.put(JSONObject().apply {
                    put("id", sess.id)
                    put("bookId", sess.bookId)
                    put("chapterId", sess.chapterId)
                    put("date", sess.date)
                    put("durationSeconds", sess.durationSeconds)
                    put("wordsRead", sess.wordsRead)
                    put("timestamp", sess.timestamp)
                })
            }
            put("readingSessions", sessionsArray)

            // Text Replacement Rules
            val rulesArray = JSONArray()
            for (rule in replacementRules) {
                rulesArray.put(JSONObject().apply {
                    put("id", rule.id)
                    put("bookId", rule.bookId ?: "")
                    put("pattern", rule.pattern)
                    put("replacement", rule.replacement)
                    put("isRegex", rule.isRegex)
                    put("isCaseSensitive", rule.isCaseSensitive)
                    put("isEnabled", rule.isEnabled)
                    put("createdAt", rule.createdAt)
                })
            }
            put("replacementRules", rulesArray)

            if (context != null) {
                writeExtrasToJson(context, books, this)
            }
        }

        root.toString(2)
    }

    suspend fun restoreFullBackupZip(
        context: Context,
        repository: NovelRepository,
        inputUri: Uri
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            // 1. A ZIP backup (new streamed format or the older single-file one)
            // Only a file that isn't a ZIP falls through to JSON; a real restore error is reported.
            val fromZip = try {
                readArchive(context, repository) { context.contentResolver.openInputStream(inputUri) }
            } catch (e: java.util.zip.ZipException) {
                null
            }
            if (fromZip != null) return@withContext Result.success(fromZip)

            // 2. Otherwise a raw JSON export
            val jsonString = context.contentResolver.openInputStream(inputUri)?.use { inputStream ->
                inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            if (jsonString.isNullOrBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Invalid or empty backup file"))
            }
            Result.success(importJsonString(repository, jsonString, context = context))
        } catch (e: Exception) {
            Log.e("BackupRestoreManager", "Restoring the full backup failed", e)
            Result.failure(e)
        }
    }

    suspend fun importJsonString(
        repository: NovelRepository,
        jsonString: String,
        context: Context? = null
    ): Int = withContext(Dispatchers.IO) {
        val root = JSONObject(jsonString)
        val booksArray = root.optJSONArray("books") ?: JSONArray()
        var importedBooksCount = 0

        val booksList = mutableListOf<BookEntity>()
        val chaptersList = mutableListOf<ChapterEntity>()
        val glossariesList = mutableListOf<GlossaryEntity>()
        val bookmarksList = mutableListOf<BookmarkEntity>()
        val sessionsList = mutableListOf<ReadingSessionEntity>()
        val rulesList = mutableListOf<TextReplacementRuleEntity>()

        for (i in 0 until booksArray.length()) {
            val b = booksArray.getJSONObject(i)
            val bookId = b.getString("id")
            val book = BookEntity(
                id = bookId,
                url = b.optString("url", ""),
                title = b.getString("title"),
                author = b.optString("author", "Unknown Author"),
                synopsis = b.optString("synopsis", ""),
                coverUrl = b.optString("coverUrl", "").takeIf { it.isNotEmpty() },
                coverLocalPath = b.optString("coverLocalPath", "").takeIf { it.isNotEmpty() },
                lastReadChapterId = b.optString("lastReadChapterId", "").takeIf { it.isNotEmpty() },
                totalChapters = b.optInt("totalChapters", 0),
                autoArchiveHours = b.optInt("autoArchiveHours", 0),
                isDeleted = b.optBoolean("isDeleted", false),
                updatedAt = b.optLong("updatedAt", System.currentTimeMillis()),
                category = b.optString("category", "Reading").ifBlank { "Reading" },
                lastReadChapterNumber = b.optInt("lastReadChapterNumber", 0)
            )
            booksList.add(book)
            importedBooksCount++

            // Check if chapters/glossaries are nested inside this book object (legacy format)
            val nestedChapters = b.optJSONArray("chapters")
            if (nestedChapters != null) {
                for (j in 0 until nestedChapters.length()) {
                    val c = nestedChapters.getJSONObject(j)
                    chaptersList.add(
                        ChapterEntity(
                            id = c.optString("id", "${bookId}_ch_${j+1}"),
                            bookId = bookId,
                            chapterId = c.optString("chapterId", "ch_${j+1}"),
                            chapterNumber = c.optInt("chapterNumber", j + 1),
                            title = c.optString("title", "Chapter ${j+1}"),
                            url = c.optString("url", ""),
                            content = c.optString("content", ""),
                            hash = c.optString("hash", ""),
                            isRead = c.optBoolean("isRead", false),
                            readAt = if (c.has("readAt") && c.getLong("readAt") > 0) c.getLong("readAt") else null,
                            isArchived = c.optBoolean("isArchived", false),
                            isDeleted = c.optBoolean("isDeleted", false),
                            downloadedAt = c.optLong("downloadedAt", 0L)
                        )
                    )
                }
            }

            val nestedGlossaries = b.optJSONArray("glossaries")
            if (nestedGlossaries != null) {
                for (j in 0 until nestedGlossaries.length()) {
                    val gl = nestedGlossaries.getJSONObject(j)
                    glossariesList.add(
                        GlossaryEntity(
                            id = 0,
                            bookId = bookId,
                            originalText = gl.getString("originalText"),
                            replacementText = gl.getString("replacementText")
                        )
                    )
                }
            }
        }

        // Top-level chapters
        val topChapters = root.optJSONArray("chapters")
        if (topChapters != null) {
            for (i in 0 until topChapters.length()) {
                val c = topChapters.getJSONObject(i)
                chaptersList.add(
                    ChapterEntity(
                        id = c.getString("id"),
                        bookId = c.getString("bookId"),
                        chapterId = c.optString("chapterId", "ch_$i"),
                        chapterNumber = c.optInt("chapterNumber", i + 1),
                        title = c.getString("title"),
                        url = c.optString("url", ""),
                        content = c.optString("content", ""),
                        hash = c.optString("hash", ""),
                        isRead = c.optBoolean("isRead", false),
                        readAt = if (c.has("readAt") && c.getLong("readAt") > 0) c.getLong("readAt") else null,
                        isArchived = c.optBoolean("isArchived", false),
                        isDeleted = c.optBoolean("isDeleted", false),
                        downloadedAt = c.optLong("downloadedAt", 0L)
                    )
                )
            }
        }

        // Top-level bookmarks
        val topBookmarks = root.optJSONArray("bookmarks")
        if (topBookmarks != null) {
            for (i in 0 until topBookmarks.length()) {
                val bm = topBookmarks.getJSONObject(i)
                bookmarksList.add(
                    BookmarkEntity(
                        id = bm.getString("id"),
                        bookId = bm.getString("bookId"),
                        chapterId = bm.getString("chapterId"),
                        paragraphIndex = bm.getInt("paragraphIndex"),
                        text = bm.getString("text"),
                        note = bm.optString("note", ""),
                        timestamp = bm.optLong("timestamp", System.currentTimeMillis())
                    )
                )
            }
        }

        // Top-level glossaries
        val topGlossaries = root.optJSONArray("glossaries")
        if (topGlossaries != null) {
            for (i in 0 until topGlossaries.length()) {
                val gl = topGlossaries.getJSONObject(i)
                glossariesList.add(
                    GlossaryEntity(
                        id = 0,
                        bookId = gl.getString("bookId"),
                        originalText = gl.getString("originalText"),
                        replacementText = gl.getString("replacementText")
                    )
                )
            }
        }

        // Top-level reading sessions
        val topSessions = root.optJSONArray("readingSessions")
        if (topSessions != null) {
            for (i in 0 until topSessions.length()) {
                val s = topSessions.getJSONObject(i)
                sessionsList.add(
                    ReadingSessionEntity(
                        id = 0,
                        bookId = s.getString("bookId"),
                        chapterId = s.getString("chapterId"),
                        date = s.getString("date"),
                        durationSeconds = s.getLong("durationSeconds"),
                        wordsRead = s.getInt("wordsRead"),
                        timestamp = s.optLong("timestamp", System.currentTimeMillis())
                    )
                )
            }
        }

        // Top-level text replacement rules
        val topRules = root.optJSONArray("replacementRules")
        if (topRules != null) {
            for (i in 0 until topRules.length()) {
                val r = topRules.getJSONObject(i)
                rulesList.add(
                    TextReplacementRuleEntity(
                        id = 0,
                        bookId = r.optString("bookId", "").takeIf { it.isNotEmpty() },
                        pattern = r.getString("pattern"),
                        replacement = r.getString("replacement"),
                        isRegex = r.optBoolean("isRegex", false),
                        isCaseSensitive = r.optBoolean("isCaseSensitive", false),
                        isEnabled = r.optBoolean("isEnabled", true),
                        createdAt = r.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        }

        // Insert-or-update non-destructively under SuppressSyncTracking so backup restores never
        // overwrite newer per-field edit timestamps on other phones, while preserving explicit
        // tombstone clearing below.
        val prevTracker = repository.syncTracker
        val sync = context?.let { com.example.data.sync.CloudSync(it, repository) }
        repository.syncTracker = prevTracker
        val restoreNow = System.currentTimeMillis()

        withContext(NovelRepository.SuppressSyncTracking) {
            booksList.forEach { incoming ->
                val existing = repository.getBook(incoming.id)
                if (existing == null) {
                    repository.insertBook(incoming)
                } else {
                    val localIsAhead = existing.updatedAt > incoming.updatedAt &&
                        existing.lastReadChapterNumber >= incoming.lastReadChapterNumber
                    repository.insertBook(
                        incoming.copy(
                            totalChapters = maxOf(existing.totalChapters, incoming.totalChapters),
                            lastReadChapterId = if (localIsAhead && !existing.lastReadChapterId.isNullOrBlank()) {
                                existing.lastReadChapterId
                            } else {
                                incoming.lastReadChapterId ?: existing.lastReadChapterId
                            },
                            lastReadChapterNumber = if (localIsAhead) {
                                existing.lastReadChapterNumber
                            } else {
                                maxOf(existing.lastReadChapterNumber, incoming.lastReadChapterNumber)
                            },
                            updatedAt = maxOf(existing.updatedAt, incoming.updatedAt)
                        )
                    )
                }
            }
            if (chaptersList.isNotEmpty()) mergeAndInsertChapters(repository, chaptersList, sync)

            // Rows that point at a novel that isn't in this library would fail the whole restore.
            val known = HashMap<String, Boolean>()
            suspend fun ok(id: String) = known.getOrPut(id) { repository.getBook(id) != null }

            val validBookmarks = bookmarksList.filter { ok(it.bookId) }.map { bm ->
                if (sync != null) {
                    val delAt = sync.bookmarkDeletedAt(bm.id)
                    sync.clearBookmarkRemoval(bm.id)
                    if (delAt >= bm.timestamp && delAt > 0L) bm.copy(timestamp = maxOf(restoreNow, delAt + 1)) else bm
                } else bm
            }
            validBookmarks.takeIf { it.isNotEmpty() }?.let { repository.insertBookmarks(it) }

            // Restoring the same backup twice must not double glossaries, stats or text rules.
            val haveGloss = repository.getAllGlossaries().map { it.bookId to it.originalText }.toSet()
            val glossToInsert = glossariesList.filter { ok(it.bookId) && (it.bookId to it.originalText) !in haveGloss }
                .distinctBy { it.bookId to it.originalText }
            glossToInsert.takeIf { it.isNotEmpty() }?.let { repository.insertGlossaries(it) }
            if (sync != null) {
                for (g in glossToInsert) {
                    val delAt = sync.glossaryDeletedAt(g.bookId, g.originalText)
                    if (delAt > 0L) {
                        sync.recordGlossaryUpdate(g.bookId, g.originalText, maxOf(restoreNow, delAt + 1))
                    }
                }
            }
            val haveSessions = repository.getAllReadingSessions().map { Triple(it.bookId, it.chapterId, it.timestamp) }.toSet()
            sessionsList.filter { Triple(it.bookId, it.chapterId, it.timestamp) !in haveSessions }
                .takeIf { it.isNotEmpty() }?.let { repository.insertReadingSessions(it) }
            val haveRules = repository.getAllReplacementRules().map { Triple(it.bookId, it.pattern, it.replacement) }.toSet()
            val rulesToInsert = rulesList.filter { Triple(it.bookId, it.pattern, it.replacement) !in haveRules }.map { rule ->
                if (sync != null) {
                    val delAt = sync.textRuleDeletedAt(rule.bookId, rule.pattern, rule.replacement, rule.isRegex)
                    sync.clearTextRuleRemoval(rule.bookId, rule.pattern, rule.replacement, rule.isRegex)
                    if (delAt >= rule.createdAt && delAt > 0L) rule.copy(createdAt = maxOf(restoreNow, delAt + 1)) else rule
                } else rule
            }
            rulesToInsert.takeIf { it.isNotEmpty() }?.let { repository.insertReplacementRules(it) }
        }

        // Restore exact reading positions, TTS presets, pronunciation rules, Up Next queue, settings, and custom plugins.
        if (context != null) {
            // If any restored active novel had a local Trash tombstone in CloudSync, clear it so
            // the next sync does not move the restored novel back into Trash.
            for (b in booksList) {
                if (!b.isDeleted) {
                    sync?.clearRemoval(b.id)
                }
            }
            restoreExtrasFromJson(context, root)
        }

        importedBooksCount
    }

    private fun writeExtrasToJson(context: Context, books: List<BookEntity>, root: JSONObject) {
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        val allPrefs = prefs.all

        // Exact reading positions & active reading session
        val readingProgress = JSONObject()
        val ttsPresets = JSONObject()
        for ((k, v) in allPrefs) {
            when {
                k.startsWith("progress_chapter_") || k.startsWith("progress_para_") || k.startsWith("progress_at_") ||
                    k == "active_reading_book_id" || k == "active_reading_chapter_id" || k == "active_reading_para_index" -> {
                    when (v) {
                        is String -> readingProgress.put(k, v)
                        is Int -> readingProgress.put(k, v)
                        is Long -> readingProgress.put(k, v)
                    }
                }
                k.startsWith("tts_speed_") || k.startsWith("tts_pitch_") || k.startsWith("tts_voice_") -> {
                    when (v) {
                        is String -> ttsPresets.put(k, v)
                        is Float -> ttsPresets.put(k, v.toDouble())
                    }
                }
            }
        }
        root.put("readingProgress", readingProgress)
        root.put("ttsPresets", ttsPresets)

        // Spoken pronunciation rules (global + per-book)
        val pronObj = JSONObject()
        val globalArr = JSONArray()
        for (r in PronunciationRules.load(context, null)) {
            globalArr.put(JSONObject().put("w", r.written).put("s", r.spoken).put("ww", r.wholeWord).put("at", r.updatedAt))
        }
        pronObj.put("global", globalArr)
        val booksPronObj = JSONObject()
        for (b in books) {
            val rules = PronunciationRules.load(context, b.id)
            if (rules.isNotEmpty()) {
                val arr = JSONArray()
                for (r in rules) arr.put(JSONObject().put("w", r.written).put("s", r.spoken).put("ww", r.wholeWord).put("at", r.updatedAt))
                booksPronObj.put(b.id, arr)
            }
        }
        pronObj.put("books", booksPronObj)
        root.put("pronunciationRules", pronObj)

        // Smart Audio Queue ("Up Next")
        val queueArr = JSONArray()
        for (bid in AudioQueueManager.load(context)) queueArr.put(bid)
        root.put("audioQueue", queueArr)

        // Key App & Reader Settings
        val settingsObj = JSONObject()
        for (k in BACKUP_SETTING_KEYS) {
            val v = allPrefs[k] ?: continue
            when (v) {
                is Boolean -> settingsObj.put(k, v)
                is Int -> settingsObj.put(k, v)
                is Long -> settingsObj.put(k, v)
                is Float -> settingsObj.put(k, v.toDouble())
                is String -> settingsObj.put(k, v)
            }
        }
        root.put("appSettings", settingsObj)

        // Custom Site Plugins
        val pluginsObj = JSONObject()
        val pluginDir = File(context.filesDir, "plugins")
        if (pluginDir.exists() && pluginDir.isDirectory) {
            pluginDir.listFiles { f -> f.isFile && f.extension.equals("json", ignoreCase = true) }?.forEach { file ->
                runCatching { pluginsObj.put(file.name, file.readText(Charsets.UTF_8)) }
            }
        }
        root.put("customPlugins", pluginsObj)
    }

    private fun restoreExtrasFromJson(context: Context, root: JSONObject) {
        val prefs = context.getSharedPreferences("novel_hoarder_prefs", Context.MODE_PRIVATE)
        val editor = prefs.edit()

        // Reading positions (only overwrite a book's progress if backup is newer or local has none)
        root.optJSONObject("readingProgress")?.let { prog ->
            val keysToSkip = HashSet<String>()
            for (k in prog.keys()) {
                if (k.startsWith("progress_at_")) {
                    val bookId = k.removePrefix("progress_at_")
                    val backupAt = prog.optLong(k, 0L)
                    val localAt = prefs.getLong(k, 0L)
                    if (localAt > backupAt) {
                        keysToSkip.add(bookId)
                    }
                }
            }
            for (k in prog.keys()) {
                val bookId = when {
                    k.startsWith("progress_chapter_") -> k.removePrefix("progress_chapter_")
                    k.startsWith("progress_at_") -> k.removePrefix("progress_at_")
                    k.startsWith("progress_para_") -> {
                        val rest = k.removePrefix("progress_para_")
                        keysToSkip.firstOrNull { rest.startsWith("${it}_") }
                    }
                    else -> null
                }
                if (bookId != null && bookId in keysToSkip) continue
                val v = prog.opt(k)
                when {
                    k.startsWith("progress_at_") -> editor.putLong(k, prog.optLong(k, 0L))
                    k.startsWith("progress_para_") || k == "active_reading_para_index" -> editor.putInt(k, prog.optInt(k, 0))
                    v is String -> editor.putString(k, v)
                    v is Number -> editor.putInt(k, v.toInt())
                }
            }
        }

        // Per-book TTS presets
        root.optJSONObject("ttsPresets")?.let { tts ->
            for (k in tts.keys()) {
                when {
                    k.startsWith("tts_speed_") || k.startsWith("tts_pitch_") -> {
                        val f = tts.optDouble(k, -1.0).toFloat()
                        if (f > 0f) editor.putFloat(k, f)
                    }
                    k.startsWith("tts_voice_") -> {
                        val s = tts.optString(k)
                        if (s.isNotBlank()) editor.putString(k, s)
                    }
                }
            }
        }

        // Key App & Reader Settings (with backwards-compatible fallback for Build 111 key aliases)
        root.optJSONObject("appSettings")?.let { s ->
            if (!s.has("auto_download_next") && s.has("auto_download_next_enabled")) {
                editor.putBoolean("auto_download_next", s.optBoolean("auto_download_next_enabled"))
            }
            if (!s.has("tts_speed") && s.has("tts_speech_rate")) {
                editor.putFloat("tts_speed", s.optDouble("tts_speech_rate").toFloat())
            }
            for (k in BACKUP_SETTING_KEYS) {
                if (!s.has(k)) continue
                when (k) {
                    in BACKUP_FLOAT_SETTING_KEYS -> editor.putFloat(k, s.optDouble(k).toFloat())
                    in BACKUP_INT_SETTING_KEYS -> editor.putInt(k, s.optInt(k))
                    in BACKUP_BOOL_SETTING_KEYS -> editor.putBoolean(k, s.optBoolean(k))
                    else -> editor.putString(k, s.optString(k))
                }
            }
        }
        editor.apply()

        // Spoken pronunciation rules (clear any tombstone and bump updatedAt if previously deleted so sync keeps them)
        val pronDeleted = PronunciationRules.deletedMap(context)
        val pronRestoreNow = System.currentTimeMillis()
        root.optJSONObject("pronunciationRules")?.let { pron ->
            fun mergeArr(bookId: String?, arr: JSONArray?) {
                if (arr == null) return
                val existing = PronunciationRules.load(context, bookId).map { it.written.lowercase() }.toHashSet()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val w = o.optString("w").trim()
                    if (w.isNotEmpty() && existing.add(w.lowercase())) {
                        val delAt = pronDeleted.optLong(PronunciationRules.ruleKey(bookId, w), 0L)
                        val backupAt = o.optLong("at", 0L)
                        val restoredAt = if (delAt > 0L) maxOf(pronRestoreNow, delAt + 1) else backupAt
                        PronunciationRules.addOrUpdate(
                            context,
                            bookId,
                            PronunciationRules.Rule(w, o.optString("s").trim(), o.optBoolean("ww", true), restoredAt)
                        )
                    }
                }
            }
            mergeArr(null, pron.optJSONArray("global"))
            pron.optJSONObject("books")?.let { byBook ->
                for (bookId in byBook.keys()) {
                    mergeArr(bookId, byBook.optJSONArray(bookId))
                }
            }
        }

        // Up Next Audio Queue
        root.optJSONArray("audioQueue")?.let { q ->
            for (i in 0 until q.length()) {
                val bid = q.optString(i)
                if (bid.isNotBlank()) AudioQueueManager.enqueue(context, bid)
            }
        }

        // Custom Site Plugins
        root.optJSONObject("customPlugins")?.let { pluginsObj ->
            val pluginDir = File(context.filesDir, "plugins").apply { mkdirs() }
            for (name in pluginsObj.keys()) {
                val safeName = File(name).name
                if (!safeName.endsWith(".json", ignoreCase = true)) continue
                val content = pluginsObj.optString(name)
                if (content.isNotBlank()) {
                    runCatching { File(pluginDir, safeName).writeText(content, Charsets.UTF_8) }
                }
            }
        }

        // Refresh in-memory SettingsManager, TtsPlaybackManager, and PluginManager immediately so
        // restored settings and custom site add-ons appear right away without restarting.
        runCatching {
            val app = context.applicationContext as? android.app.Application
            if (app != null) {
                val container = com.example.NovelHoarderApp.getContainer(app)
                container.settings.reloadFromPrefs()
                container.tts.reloadFromPrefs()
                container.pluginManager.loadPlugins()
            }
        }
    }

    private val BACKUP_FLOAT_SETTING_KEYS = setOf(
        "reader_line_height", "reader_letter_spacing", "reader_word_spacing",
        "reading_guide_opacity", "tts_speed", "tts_pitch"
    )
    private val BACKUP_INT_SETTING_KEYS = setOf(
        "reader_font_size", "reader_margin", "reader_paragraph_spacing",
        "user_reading_wpm", "rsvp_wpm", "reading_guide_height",
        "update_check_interval_hours", "reader_extra_dim_percent",
        "keep_last_read_chapters_count", "default_toc_batch_size",
        "request_delay_ms", "chapter_timeout_seconds", "batch_size",
        "tts_sleep_timer_minutes"
    )
    private val BACKUP_BOOL_SETTING_KEYS = setOf(
        "auto_download_next", "source_fallback_enabled", "auto_fetch_while_reading",
        "reader_page_turn_mode", "reader_first_line_indent_enabled",
        "reader_justification_enabled", "reader_hyphenation_enabled", "reader_ambient_sync_enabled",
        "reader_tap_zones_enabled", "reader_keep_screen_on_enabled", "aggressive_clean_default",
        "enable_reading_stats", "enable_bionic_reading", "bionic_reading_active",
        "enable_rsvp_speed_reading", "enable_volume_keys_nav", "enable_tap_zones_custom",
        "enable_reading_guide", "enable_auto_check_updates", "auto_grab_new_chapters",
        "update_check_wifi_only", "enable_auto_apply_text_rules", "reader_extra_dim_enabled",
        "watermark_removal_enabled", "auto_prune_read_chapters_enabled",
        "tts_speech_cleaner_enabled", "tts_skip_stat_boxes",
        "tts_sleep_timer_fade_out", "focus_mode", "tts_auto_scroll"
    )
    private val BACKUP_STRING_SETTING_KEYS = setOf(
        "selected_theme", "reader_theme", "reader_font_family", "reader_paging_mode",
        "tts_selected_voice", "reading_guide_color", "library_sort", "library_view",
        "chapter_numbering_mode", "default_toc_subdivision_mode", "custom_watermark_phrases",
        "tap_zone_tl", "tap_zone_tc", "tap_zone_tr", "tap_zone_ml", "tap_zone_mc", "tap_zone_mr",
        "tap_zone_bl", "tap_zone_bc", "tap_zone_br"
    )
    private val BACKUP_SETTING_KEYS = BACKUP_FLOAT_SETTING_KEYS + BACKUP_INT_SETTING_KEYS +
        BACKUP_BOOL_SETTING_KEYS + BACKUP_STRING_SETTING_KEYS

    suspend fun createLocalAutoBackup(
        context: Context,
        repository: NovelRepository
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val backupsDir = File(context.filesDir, "backups").apply { if (!exists()) mkdirs() }
            val sdf = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            val backupFile = File(backupsDir, "backup_${sdf.format(java.util.Date())}.zip")
            backupFile.outputStream().use { writeArchive(context, repository, it) }
            Result.success(backupFile)
        } catch (e: Exception) {
            Log.e("BackupRestoreManager", "Local snapshot failed", e)
            Result.failure(e)
        }
    }

    fun listLocalBackups(context: Context): List<File> {
        val backupsDir = File(context.filesDir, "backups")
        if (!backupsDir.exists() || !backupsDir.isDirectory) return emptyList()
        return backupsDir.listFiles { file -> file.isFile && file.extension.equals("zip", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun deleteLocalBackup(file: File): Boolean {
        return try {
            if (file.exists()) file.delete() else false
        } catch (e: Exception) {
            false
        }
    }

    suspend fun restoreLocalBackup(
        context: Context,
        repository: NovelRepository,
        backupFile: File
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!backupFile.exists()) {
                return@withContext Result.failure(IllegalArgumentException("Backup file not found"))
            }
            val books = readArchive(context, repository) { backupFile.inputStream() }
                ?: return@withContext Result.failure(IllegalArgumentException("No readable data in backup file"))
            Result.success(books)
        } catch (e: Exception) {
            Log.e("BackupRestoreManager", "Restoring the snapshot failed", e)
            Result.failure(e)
        }
    }
}

