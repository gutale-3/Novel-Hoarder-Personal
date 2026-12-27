package com.example.util

import android.util.Log
import android.content.Context
import android.net.Uri
import com.example.data.local.*
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.sync.withLock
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

    private val restoreLock = kotlinx.coroutines.sync.Mutex()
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
        sync: com.example.data.sync.CloudSync?,
        afterCommit: MutableList<() -> Unit>
    ) {
        if (incoming.isEmpty()) return
        val byBook = incoming.groupBy { it.bookId }
        val merged = ArrayList<ChapterEntity>(incoming.size)
        for ((bookId, list) in byBook) {
            val localById = list.map { it.id }.chunked(300).flatMap { repository.chaptersByIds(it) }.associateBy { it.id }
            require(localById.values.all { it.bookId == bookId }) { "Conflicting chapter ID" }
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
            if (liveIds.isNotEmpty()) afterCommit += { sync.recordChaptersRestored(liveIds, onlyIfDeleted = true) }
            val restoredTextIds = merged.filter { !it.isDeleted && it.content.isNotBlank() }.map { it.id }
            if (restoredTextIds.isNotEmpty()) afterCommit += { sync.clearLocalSpaceSaved(restoredTextIds) }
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

            val books = JSONObject(meta).getJSONArray("books")
            for (i in 0 until books.length()) {
                zipOut.putNextEntry(ZipEntry("$CHAPTER_ENTRY_PREFIX$i.jsonl"))
                val bookId = books.getJSONObject(i).getString("id")
                var cursor: String? = null
                while (true) {
                    val page = repository.backupPage(bookId, cursor)
                    for (ch in page) {
                        val row = (chapterToJson(ch).toString() + "\n").toByteArray()
                        require(row.size <= BackupArchive.MAX_ROW) { "Chapter exceeds backup limit: ${ch.title}" }
                        zipOut.write(row)
                    }
                    if (page.size < 300) break
                    cursor = page.last().id
                }
                zipOut.closeEntry()
            }

            val coversDir = File(context.filesDir, "covers")
            if (coversDir.exists() && coversDir.isDirectory) {
                coversDir.listFiles()?.forEach { coverFile ->
                    if (coverFile.isFile && coverFile.length() <= BackupArchive.MAX_COVER) {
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
    ): Int? = restoreLock.withLock {
        val input = open()?.buffered() ?: throw IOException("Cannot read backup")
        input.use {
            it.mark(4)
            if (it.read() != 80 || it.read() != 75) return@withLock null
            it.reset()
            BackupArchive.stage(context, it) { root, chapters ->
                applyRestore(repository, root, context, chapters)
            }
        }
    }

    suspend fun createFullBackupZip(
        context: Context,
        repository: NovelRepository,
        outputUri: Uri
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val tmp = File.createTempFile("backup", ".part", context.cacheDir)
            try {
                tmp.outputStream().use { writeArchive(context, repository, it) }
                BackupArchive.verify(tmp)
                val out = context.contentResolver.openOutputStream(outputUri, "wt")
                    ?: throw IOException("Could not open the backup file for writing")
                out.use { dest -> tmp.inputStream().use { check(it.copyTo(dest) == tmp.length()) } }
                Result.success(repository.getAllBooks().size)
            } finally { tmp.delete() }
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
                BackupExtrasCodec.writeExtrasToJson(context, books, this)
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
            val fromZip = readArchive(context, repository) { context.contentResolver.openInputStream(inputUri) }
            if (fromZip != null) return@withContext Result.success(fromZip)

            // 2. Otherwise a raw JSON export
            val jsonString = context.contentResolver.openInputStream(inputUri)?.use { inputStream ->
                BackupArchive.metadata(inputStream)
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
        restoreLock.withLock {
            val root = JSONObject(jsonString)
            require(root.optInt("version") != 3) { "A streamed backup must include the ZIP chapter files" }
            applyRestore(repository, root, context, emptyList())
        }
    }

    private suspend fun applyRestore(
        repository: NovelRepository, root: JSONObject, context: Context?, staged: List<File>
    ): Int {
        BackupArchive.validate(root)
        val booksArray = root.getJSONArray("books")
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

        val afterCommit = mutableListOf<() -> Unit>()
        repository.restoreAtomically {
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
                            coverLocalPath = incoming.coverLocalPath ?: existing.coverLocalPath,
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
            if (chaptersList.isNotEmpty()) mergeAndInsertChapters(repository, chaptersList, sync, afterCommit)
            for (file in staged) {
                val batch = ArrayList<ChapterEntity>(300)
                file.bufferedReader().useLines { lines ->
                    lines.forEachIndexed { i, line ->
                        batch.add(chapterFromJson(JSONObject(line), i))
                        if (batch.size == 300) {
                            mergeAndInsertChapters(repository, batch, sync, afterCommit)
                            batch.clear()
                        }
                    }
                }
                if (batch.isNotEmpty()) mergeAndInsertChapters(repository, batch, sync, afterCommit)
            }

            // Rows that point at a novel that isn't in this library would fail the whole restore.
            val known = HashMap<String, Boolean>()
            suspend fun ok(id: String) = known.getOrPut(id) { repository.getBook(id) != null }

            val validBookmarks = bookmarksList.filter { ok(it.bookId) }.map { bm ->
                if (sync != null) {
                    val delAt = sync.bookmarkDeletedAt(bm.id)
                    afterCommit += { sync.clearBookmarkRemoval(bm.id) }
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
                        afterCommit += { sync.recordGlossaryUpdate(g.bookId, g.originalText, maxOf(restoreNow, delAt + 1)) }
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
                    afterCommit += { sync.clearTextRuleRemoval(rule.bookId, rule.pattern, rule.replacement, rule.isRegex) }
                    if (delAt >= rule.createdAt && delAt > 0L) rule.copy(createdAt = maxOf(restoreNow, delAt + 1)) else rule
                } else rule
            }
            rulesToInsert.takeIf { it.isNotEmpty() }?.let { repository.insertReplacementRules(it) }
        }

          importedBooksCount
        }
        afterCommit.forEach { it() }

        // Restore exact reading positions, TTS presets, pronunciation rules, Up Next queue, settings, and custom plugins.
        if (context != null) {
            // If any restored active novel had a local Trash tombstone in CloudSync, clear it so
            // the next sync does not move the restored novel back into Trash.
            for (b in booksList) {
                if (!b.isDeleted) {
                    sync?.clearRemoval(b.id)
                }
            }
            BackupExtrasCodec.restoreExtrasFromJson(context, root)
        }

        return importedBooksCount
    }

    suspend fun createLocalAutoBackup(
        context: Context,
        repository: NovelRepository
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val backupsDir = File(context.filesDir, "backups").apply { if (!exists()) mkdirs() }
            val sdf = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            val tmp = File.createTempFile("snapshot", ".part", backupsDir)
            val backupFile = File(backupsDir, "backup_${sdf.format(java.util.Date())}_${tmp.nameWithoutExtension}.zip")
            try {
                tmp.outputStream().use { writeArchive(context, repository, it) }
                BackupArchive.verify(tmp)
                check(tmp.renameTo(backupFile)) { "Cannot publish snapshot" }
            } finally { tmp.delete() }
            Result.success(backupFile)
        } catch (e: Exception) {
            Log.e("BackupRestoreManager", "Local snapshot failed", e)
            Result.failure(e)
        }
    }

    // ---------------- Undo for the last restore ----------------

    private const val UNDO_DAYS = 7
    private fun undoDir(context: Context) = File(context.filesDir, "restore_undo")
    private fun undoRecord(context: Context) = File(undoDir(context), "added.json")

    /** When the last restore can still be undone: the time it ran. Older than [UNDO_DAYS] is cleaned up. */
    fun undoableRestoreAt(context: Context): Long? {
        val at = undoRecord(context).takeIf { it.exists() }?.lastModified() ?: return null
        if (System.currentTimeMillis() - at <= UNDO_DAYS * 24L * 60 * 60 * 1000) return at
        undoDir(context).deleteRecursively()
        return null
    }

    /** Runs [restore] and remembers the library as it was, so [undoLastRestore] can bring it back. */
    suspend fun <T> withUndo(
        context: Context, repository: NovelRepository, succeeded: (T) -> Boolean, restore: suspend () -> T
    ): T = withContext(Dispatchers.IO) {
        val staged = File(context.filesDir, "restore_undo.part").apply { deleteRecursively(); mkdirs() }
        try {
            val books = backupBooks(repository).map { it.id }.toSet()
            val chapters = repository.allChapterIds().toHashSet()
            // Without room for a copy the restore still runs; undo then only removes what it added.
            runCatching { File(staged, "before.zip").outputStream().use { writeArchive(context, repository, it) } }
                .onFailure { Log.w("BackupRestoreManager", "No copy for undo", it); File(staged, "before.zip").delete() }
            val result = restore()
            if (succeeded(result)) {
                val newBooks = backupBooks(repository).map { it.id }.filter { it !in books }
                File(staged, "added.json").writeText(
                    JSONObject().put("books", JSONArray(newBooks))
                        .put("chapters", JSONArray(repository.allChapterIds().filter { it !in chapters })).toString()
                )
                undoDir(context).deleteRecursively()
                staged.renameTo(undoDir(context))
            }
            result
        } finally { staged.deleteRecursively() }
    }

    /** Puts the library back as it was before the last restore. What the restore added goes to Trash. */
    suspend fun undoLastRestore(context: Context, repository: NovelRepository): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val record = JSONObject(undoRecord(context).readText())
            fun ids(key: String) = record.getJSONArray(key).let { a -> List(a.length()) { a.getString(it) } }
            val before = File(undoDir(context), "before.zip")
            if (before.exists()) restoreLocalBackup(context, repository, before).getOrThrow()
            val books = ids("books").filter { repository.getBook(it)?.isDeleted == false }
            books.forEach { repository.softDeleteBook(it) }
            val inNewBooks = ids("books").toSet()
            val chapters = ids("chapters").chunked(300).flatMap { repository.chaptersByIds(it) }
                .filter { !it.isDeleted && it.bookId !in inNewBooks }.map { it.id }
            repository.softDeleteChapters(chapters)
            undoDir(context).deleteRecursively()
            books.size
        }.onFailure { Log.e("BackupRestoreManager", "Undoing the restore failed", it) }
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

