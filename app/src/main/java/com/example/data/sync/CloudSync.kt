package com.example.data.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.background.AutoBackupWorker
import com.example.data.repository.NovelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps multiple devices in sync via either the encrypted cloud relay ([CloudStore]) or a shared
 * backup folder.
 *
 * State tracking lives in [CloudSyncStateStore], JSON wire serialization in [CloudSyncSerializer],
 * metadata merging in [CloudSyncMerger], and chapter-text copying in [ChapterTextSync].
 */
class CloudSync(private val context: Context, private val repository: NovelRepository) {

    data class Summary(
        val booksAdded: Int,
        val positionsUpdated: Int,
        val chaptersMarkedRead: Int,
        val removed: Int,
        /** Chapters whose text came from another device. */
        val chaptersFilled: Int = 0
    )

    data class HandoffOffer(
        val bookId: String,
        val bookTitle: String,
        val chapterId: String,
        val chapterNumber: Int,
        val paragraphIndex: Int,
        val syncedAt: Long
    )

    data class TextStatus(val running: Boolean, val message: String, val error: String?)

    private val mutex = Mutex()
    private val textMutex = Mutex()
    @Volatile private var cancelTextSync = false

    private val state = CloudSyncStateStore(context)
    private val serializer = CloudSyncSerializer(context, repository, state)
    private val syncPrefs get() = state.syncPrefs

    private val devices = SyncDevices(context, syncPrefs)
    private val log = SyncHistory(syncPrefs)

    /** Every device on this account as of the last sync, this one first. */
    fun devices(): List<SyncDevice> = devices.known()
    internal fun history(): List<SyncHistory.Entry> = log.all()

    /** How full the cloud space is; null when it can't be told (offline, or an older server). */
    suspend fun storageUsed(): CloudStore.Usage? = withContext(Dispatchers.IO) {
        runCatching { cloudCrypto()?.let { CloudStore(serviceUrl(), it).usage() } }.getOrNull()
    }

    /** Chapter text is large, so it can be kept to Wi-Fi; the novel list and reading places always sync. */
    val textOnWifiOnly: Boolean get() = syncPrefs.getBoolean(KEY_TEXT_WIFI_ONLY, false)
    fun setTextOnWifiOnly(on: Boolean) {
        syncPrefs.edit().putBoolean(KEY_TEXT_WIFI_ONLY, on).apply()
        runCatching {
            com.example.background.TextSyncWorker.cancelNow(context)
            if (isEnabled) com.example.background.TextSyncWorker.runNow(context, textOnWifiOnly)
        }
    }
    internal var isMeteredNetwork: () -> Boolean = {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)?.isActiveNetworkMetered ?: false
    }
    private fun textWaitsForWifi() = textOnWifiOnly && isMeteredNetwork()

    /** Replaced in tests so they don't have to wait out [ChapterTextSync.SETTLE_DELAY_MS]. */
    internal var textSyncClock: () -> Long = System::currentTimeMillis

    init {
        repository.syncTracker = state.buildChangeTracker()
    }

    val handoffOffer: kotlinx.coroutines.flow.StateFlow<HandoffOffer?> get() = state.handoffOffer
    fun dismissHandoff() = state.dismissHandoff()

    /** On when signed in (cloud), or when folder sync is switched on. */
    val isEnabled: Boolean get() = isCloud || (syncPrefs.getBoolean(KEY_ENABLED, false) && folder() != null)
    fun setEnabled(on: Boolean) = syncPrefs.edit().putBoolean(KEY_ENABLED, on).apply()

    /** True when a prior [syncNow] saw a mismatched book stamp that should be rechecked after [ChapterTextSync.SETTLE_DELAY_MS]. */
    val isMetaRecheckPending: Boolean get() = syncPrefs.getBoolean(KEY_META_RECHECK, false)

    // ---------------- Cloud Sync Account ----------------

    private fun cloudCrypto(): SyncCrypto? = SyncCrypto.import(syncPrefs.getString(KEY_CLOUD, null))
    val isCloud: Boolean get() = cloudCrypto() != null && serviceUrl().isNotBlank()
    fun hasPassword(): Boolean = cloudCrypto() != null
    /** Null when signed out, or when signed in with an old password without a username. */
    fun username(): String? = syncPrefs.getString(KEY_USERNAME, null)?.takeIf { hasPassword() }
    /** 32-hex cloud space ID of this account (used for ALLOWED_SPACES on private servers). */
    fun spaceId(): String? = cloudCrypto()?.space

    fun serviceUrl(): String = syncPrefs.getString(KEY_SERVICE_URL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVICE_URL
    fun setServiceUrl(url: String) = syncPrefs.edit().putString(KEY_SERVICE_URL, url.trim()).apply()

    fun lastSync(): Long = syncPrefs.getLong(KEY_LAST, 0L)
    fun lastError(): String? = syncPrefs.getString(KEY_ERROR, null)

    /**
     * Connects this phone to an account, creating it first with [create], and syncs right away. Until the
     * server has accepted the username and password nothing changes, so an earlier sign-in keeps working.
     */
    suspend fun signIn(username: String, password: String, create: Boolean): Result<Summary> {
        val crypto = try {
            SyncCrypto.usernameProblem(username)?.let { throw IllegalArgumentException(it) }
            if (create) SyncCrypto.passwordProblem(password)?.let { throw IllegalArgumentException(it) }
            withContext(Dispatchers.Default) { SyncCrypto.fromAccount(username, password) }
                .also { withContext(Dispatchers.IO) { CloudStore(serviceUrl(), it).signIn(create) } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        // A chapter copy still running for the previous account must not write its notes into this one.
        cancelTextSync = true
        try {
            mutex.withLock {
                textMutex.withLock {
                    syncPrefs.edit().apply {
                        state.clearCloudSyncCache(this)
                        putString(KEY_CLOUD, crypto.export())
                        putString(KEY_USERNAME, SyncCrypto.cleanUsername(username))
                    }.apply()
                }
            }
        } finally {
            cancelTextSync = false
        }
        // The server can take up to a minute to know a brand-new account everywhere.
        var result = syncNow()
        for (seconds in ACCOUNT_RETRY_SECONDS) {
            if (result.exceptionOrNull() !is CloudStore.SpaceLockedException) break
            kotlinx.coroutines.delay(seconds * 1000L)
            result = syncNow()
        }
        return result
    }

    /** For phones set up before usernames. Turns on cloud sync with [password] (the same on every phone) and syncs right away. */
    suspend fun setPassword(password: String): Result<Summary> {
        cancelTextSync = false
        val crypto = withContext(Dispatchers.Default) { SyncCrypto.fromPassword(password) }
        syncPrefs.edit().apply {
            state.clearCloudSyncCache(this)
            putString(KEY_CLOUD, crypto.export())
            remove(KEY_USERNAME)
        }.apply()
        return syncNow()
    }

    fun signOut() {
        runCatching { com.example.background.TextSyncWorker.cancelNow(context) }
        runCatching { CloudStore.forgetSavedCopies(context.cacheDir) }
        syncPrefs.edit().apply {
            remove(KEY_CLOUD)
            remove(KEY_USERNAME)
            state.clearCloudSyncCache(this)
        }.apply()
    }

    /**
     * Stops any in-flight chapter-text upload first, then deletes all encrypted blobs stored on
     * the cloud sync server for this password and signs out so nothing can be re-uploaded after delete.
     */
    suspend fun deleteCloudData(): Result<Unit> = withContext(Dispatchers.IO) {
        cancelTextSync = true
        runCatching { com.example.background.TextSyncWorker.cancelNow(context) }
        try {
            mutex.withLock {
                textMutex.withLock {
                    runCatching {
                        val crypto = cloudCrypto() ?: throw IllegalStateException("Cloud sync is not signed in")
                        val url = serviceUrl().takeIf { it.isNotBlank() } ?: throw IllegalStateException("Sync service URL is empty")
                        CloudStore(url, crypto).deleteSpace()
                        signOut()
                    }
                }
            }
        } finally {
            cancelTextSync = false
        }
    }

    // ---------------- State Recording Delegation (Preserves Public API) ----------------

    fun recordRemoval(bookId: String) = state.recordRemoval(bookId)
    fun clearRemoval(bookId: String) = state.clearRemoval(bookId)
    fun recordBookmarkRemoval(bookmarkId: String) = state.recordBookmarkRemoval(bookmarkId)
    fun bookmarkDeletedAt(bookmarkId: String): Long = state.bookmarkDeletedAt(bookmarkId)
    fun clearBookmarkRemoval(bookmarkId: String) = state.clearBookmarkRemoval(bookmarkId)
    fun recordTextRuleRemoval(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) =
        state.recordTextRuleRemoval(bookId, pattern, replacement, isRegex)
    fun textRuleDeletedAt(bookId: String?, pattern: String, replacement: String, isRegex: Boolean): Long =
        state.textRuleDeletedAt(bookId, pattern, replacement, isRegex)
    fun clearTextRuleRemoval(bookId: String?, pattern: String, replacement: String, isRegex: Boolean) =
        state.clearTextRuleRemoval(bookId, pattern, replacement, isRegex)
    fun recordGlossaryUpdate(bookId: String, originalText: String, timestamp: Long = System.currentTimeMillis()) {
        if (bookId.isNotBlank() && originalText.isNotBlank()) state.recordGlossariesUpdate(listOf(bookId to originalText), timestamp)
    }
    fun recordGlossariesUpdate(entries: Collection<Pair<String, String>>, timestamp: Long = System.currentTimeMillis()) =
        state.recordGlossariesUpdate(entries, timestamp)
    fun recordGlossaryRemoval(bookId: String, originalText: String) {
        if (bookId.isNotBlank() && originalText.isNotBlank()) state.recordGlossariesRemoval(listOf(bookId to originalText))
    }
    fun recordGlossariesRemoval(entries: Collection<Pair<String, String>>) = state.recordGlossariesRemoval(entries)
    fun glossaryDeletedAt(bookId: String, originalText: String): Long = state.glossaryDeletedAt(bookId, originalText)
    fun glossaryUpdatedAt(bookId: String, originalText: String): Long = state.glossaryUpdatedAt(bookId, originalText)
    fun recordChapterUnread(chapterId: String) { if (chapterId.isNotBlank()) state.recordChaptersUnread(listOf(chapterId)) }
    fun recordChaptersUnread(chapterIds: Collection<String>) = state.recordChaptersUnread(chapterIds)
    fun chapterUnreadAt(chapterId: String): Long = state.chapterUnreadAt(chapterId)
    fun maxChapterUnreadTimestamp(chapterIds: Collection<String>): Long = state.maxChapterUnreadTimestamp(chapterIds)
    fun clearChapterUnread(chapterId: String) { if (chapterId.isNotBlank()) state.clearChaptersUnread(listOf(chapterId)) }
    fun clearChaptersUnread(chapterIds: Collection<String>) = state.clearChaptersUnread(chapterIds)
    fun recordChaptersArchived(chapterIds: Collection<String>, isArchived: Boolean) = state.recordChaptersArchived(chapterIds, isArchived)
    fun recordLocalAutoArchived(chapterIds: Collection<String>) = state.recordLocalAutoArchived(chapterIds)
    fun chapterArchiveVisibleIds(): Set<String> = state.chapterArchiveVisibleIds()
    fun recordChapterTitleChange(chapterId: String) = state.recordChapterTitleChange(chapterId)
    fun recordLocalSpaceSaved(chapterIds: Collection<String>) = state.recordLocalSpaceSaved(chapterIds)
    fun clearLocalSpaceSaved(chapterIds: Collection<String>) = state.clearLocalSpaceSaved(chapterIds)
    fun recordChapterContentEdited(chapterId: String, editedAt: Long = System.currentTimeMillis()) =
        state.recordChapterContentEdited(chapterId, editedAt)
    fun recordChaptersDeleted(chapterIds: Collection<String>) = state.recordChaptersDeleted(chapterIds)
    fun recordChaptersRestored(chapterIds: Collection<String>, onlyIfDeleted: Boolean = false) =
        state.recordChaptersRestored(chapterIds, onlyIfDeleted)
    fun recordBookFieldsUpdate(bookId: String, fields: Collection<String>) {
        if (bookId.isNotBlank() && fields.isNotEmpty()) state.recordBooksFieldsUpdate(listOf(bookId), fields)
    }
    fun recordBooksFieldsUpdate(bookIds: Collection<String>, fields: Collection<String>) =
        state.recordBooksFieldsUpdate(bookIds, fields)
    fun recordBookMetaUpdate(bookId: String) = recordBookFieldsUpdate(bookId, BOOK_META_FIELDS)
    fun bookFieldAt(bookId: String, field: String): Long = state.bookFieldAt(bookId, field)
    fun bookMetaAt(bookId: String): Long = state.bookMetaAt(bookId)

    // ---------------- Metadata Sync ----------------

    /** Automatic syncs (app opened/closed) respect [minGapMs]; "Sync now" always runs. */
    suspend fun syncIfDue(minGapMs: Long = 2 * 60 * 1000L) {
        if (!isEnabled) return
        if (System.currentTimeMillis() - lastSync() < minGapMs) return
        syncNow()
    }

    /** Pull the other devices' changes, merge them in, then publish what changed here. */
    suspend fun syncNow(): Result<Summary> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val dir = openStore()
                val pulledKey = if (dir.id == "cloud") KEY_PULLED + "_cloud" else KEY_PULLED
                val localStampsKey = if (dir.id == "cloud") KEY_LOCAL_STAMPS + "_cloud" else KEY_LOCAL_STAMPS
                if (!syncPrefs.getBoolean(KEY_TEXT_V2, false) || !syncPrefs.getBoolean(KEY_RULES_V1, false)) {
                    syncPrefs.edit()
                        .remove(KEY_PULLED)
                        .remove(KEY_PULLED + "_cloud")
                        .putBoolean(KEY_TEXT_V2, true)
                        .putBoolean(KEY_RULES_V1, true)
                        .apply()
                }
                var total = Summary(0, 0, 0, 0)
                val novelsBefore = repository.getAllBooks().mapTo(HashSet()) { it.id }

                if (dir.id == "folder" && !syncPrefs.getBoolean(KEY_LEGACY_DONE, false)) {
                    dir.legacy()?.let { total += merge(it) }
                    syncPrefs.edit().putBoolean(KEY_LEGACY_DONE, true).apply()
                }

                // Pull: only novels whose fingerprint differs from what was last seen here.
                val waits = stamps(KEY_BOOK_WAITS)
                val manifest = readOrRepairManifest(dir, waits)
                val stampsAtStart = manifest.optJSONObject("books") ?: JSONObject()
                val remoteStamps = JSONObject(stampsAtStart.toString())
                val pulled = stamps(pulledKey)
                val lastLocalStamps = stamps(localStampsKey)
                val changed = JSONArray()
                val changedStamps = HashMap<String, String>()
                var metaRecheckNeeded = false

                for (id in stampsAtStart.keys()) {
                    val stamp = stampsAtStart.getString(id)
                    if (pulled.optString(id) == stamp) {
                        waits.remove(id)
                        continue
                    }
                    val raw = dir.readRaw(bookFileName(id))
                    val actual = raw?.let { com.example.util.ContentHash.of(it) }.orEmpty()
                    if (actual != stamp) {
                        // Cloud store can briefly lag; if the mismatch lasts SETTLE_DELAY_MS, trust the file.
                        if (!mismatchSettled(waits, id, "$stamp|$actual")) {
                            metaRecheckNeeded = true
                            continue
                        }
                        if (raw == null) {
                            remoteStamps.remove(id)
                            continue
                        }
                    } else {
                        waits.remove(id)
                    }
                    val book = parseBook(raw, id)
                    if (book == null) {
                        // Half-written file: drop it from the list, so a phone that has the novel uploads it again.
                        remoteStamps.remove(id)
                        pulled.remove(id)
                        continue
                    }
                    remoteStamps.put(id, actual)
                    changed.put(book)
                    changedStamps[id] = actual
                }

                val needsPush = HashSet<String>()
                total += merge(serializer.mergePayloadFromManifest(manifest, changed), needsPush)
                for (i in 0 until changed.length()) {
                    val id = changed.getJSONObject(i).getString("id")
                    pulled.put(id, changedStamps.getValue(id))
                }

                // Push changed books.
                val newStamps = JSONObject()
                val written = HashSet<String>()
                for (b in repository.getAllBooks()) {
                    var json = serializer.bookJson(b).toString()
                    var localStamp = com.example.util.ContentHash.of(json)
                    val remoteStamp = remoteStamps.optString(b.id)
                    val prevLocalStamp = lastLocalStamps.optString(b.id)
                    if (remoteStamp.isEmpty() || (localStamp != remoteStamp && (localStamp != prevLocalStamp || b.id in needsPush))) {
                        // A novel new to the cloud can't have been changed there: skip the extra request on a first sync.
                        if (dir.id == "folder" || remoteStamp.isNotEmpty()) {
                            // The other phone's file can be newer than the list: take its changes in before replacing it.
                            val before = dir.readRaw(bookFileName(b.id))
                            val stamp = before?.let { com.example.util.ContentHash.of(it) }.orEmpty()
                            val newer = if (stamp == remoteStamp || stamp == localStamp) null else parseBook(before, b.id)
                            if (newer != null) {
                                total += merge(serializer.mergePayloadFromManifest(JSONObject(), JSONArray().put(newer)), needsPush)
                                json = serializer.bookJson(repository.getBook(b.id) ?: b).toString()
                                localStamp = com.example.util.ContentHash.of(json)
                            }
                        }
                        dir.write(bookFileName(b.id), json)
                        written += b.id
                        newStamps.put(b.id, localStamp)
                        pulled.put(b.id, localStamp)
                    } else {
                        newStamps.put(b.id, remoteStamp)
                    }
                    lastLocalStamps.put(b.id, localStamp)
                }

                // Preserve any remote novel not yet present locally (e.g. during brief KV lag on book_*.json),
                // unless this device explicitly removed it (with no newer restore).
                val localRemovals = state.readMap(KEY_REMOVED)
                val localRestores = state.readMap(KEY_RESTORED)
                for (id in remoteStamps.keys()) {
                    if (!newStamps.has(id)) {
                        val isRemovedLocally = localRemovals.optLong(id, 0L) > localRestores.optLong(id, 0L)
                        if (!isRemovedLocally) {
                            newStamps.put(id, remoteStamps.getString(id))
                        }
                    }
                }

                // Write manifest only if changed, re-reading & merging ALL fields (books, bookmarks, rules,
                // deletions, audio queue) first so concurrent syncNow() calls never wipe each other!
                var newManifest = serializer.buildManifest(newStamps)
                val oldComparable = comparableManifest(manifest)
                if (comparableManifest(newManifest) != oldComparable) {
                    val latest = parseManifest(dir.readRaw(MANIFEST))
                    if (latest != null && comparableManifest(latest) != oldComparable) {
                        // Merge concurrent non-book manifest changes (bookmarks, rules, tombstones, queue) locally.
                        total += merge(serializer.mergePayloadFromManifest(latest), needsPush)
                        val refreshedRemovals = state.readMap(KEY_REMOVED)
                        val refreshedRestores = state.readMap(KEY_RESTORED)
                        latest.optJSONObject("books")?.let { latestBooks ->
                            for (id in latestBooks.keys()) {
                                val st = latestBooks.getString(id)
                                val isRemoved = refreshedRemovals.optLong(id, 0L) > refreshedRestores.optLong(id, 0L)
                                if (id !in written && !isRemoved && (!newStamps.has(id) || st != stampsAtStart.optString(id))) {
                                    newStamps.put(id, st)
                                }
                            }
                        }
                        newManifest = serializer.buildManifest(newStamps)
                    }
                    dir.write(MANIFEST, JSONObject(newManifest.toString()).put("savedAt", System.currentTimeMillis()).toString())
                }
                val novelsNow = repository.getAllBooks()
                val got = novelsNow.filter { it.id !in novelsBefore }.map { it.title }
                SyncHistory.describe(got, novelsNow.filter { it.id in written }.map { it.title }, total)?.let { log.add(it) }
                if (dir.id == "cloud") {
                    // Only informs: a problem with it must not make the sync fail.
                    runCatching {
                        devices.update({ dir.readRaw(SyncDevices.FILE) }, { dir.write(SyncDevices.FILE, it) }, novelsNow.map { it.id })
                    }
                }
                syncPrefs.edit()
                    .putString(pulledKey, pulled.toString())
                    .putString(localStampsKey, lastLocalStamps.toString())
                    .putString(KEY_BOOK_WAITS, waits.toString())
                    .putBoolean(KEY_META_RECHECK, metaRecheckNeeded)
                    .putLong(KEY_LAST, System.currentTimeMillis()).remove(KEY_ERROR).apply()
                runCatching { com.example.background.TextSyncWorker.runNow(context, textOnWifiOnly) }
                if (textWaitsForWifi()) setTextStatus(false, TEXT_WAITS_MESSAGE)
                if (metaRecheckNeeded) runCatching { com.example.background.TextSyncWorker.runAgainSoon(context) }
                total
            }.onFailure { e ->
                android.util.Log.e("CloudSync", "Sync failed", e)
                // A mistake in the app itself says more by its kind: its message can be just a class name.
                val reason = if (e is Error) "app error ${e::class.simpleName} (${e.message})" else e.message ?: e::class.simpleName
                syncPrefs.edit().putString(KEY_ERROR, reason).apply()
                log.add("Sync failed: $reason", failed = true)
            }
        }
    }

    // ---------------- Chapter Text Sync ----------------

    fun textStatus() = TextStatus(
        syncPrefs.getBoolean(KEY_TEXT_RUNNING, false),
        syncPrefs.getString(KEY_TEXT_MSG, null).orEmpty(),
        syncPrefs.getString(KEY_TEXT_ERROR, null)
    )

    private fun setTextStatus(running: Boolean, message: String) =
        syncPrefs.edit().putBoolean(KEY_TEXT_RUNNING, running).putString(KEY_TEXT_MSG, message).apply()

    /**
     * Copies chapter text both ways via [ChapterTextSync], one bundle at a time.
     * Safe to stop at any point; the next run continues. Returns chapters filled in here.
     */
    suspend fun syncText(): Result<Int> = withContext(Dispatchers.IO) {
        if (!isEnabled || cancelTextSync) return@withContext Result.success(0)
        if (textWaitsForWifi()) {
            setTextStatus(false, TEXT_WAITS_MESSAGE)
            return@withContext Result.success(0)
        }
        textMutex.withLock {
            if (!isEnabled || cancelTextSync) return@withLock Result.success(0)
            runCatching {
                val dir = openStore()
                val textStore = object : ChapterTextSync.TextStore {
                    override val id: String = dir.id
                    override val supportsDelete: Boolean = dir.supportsDelete
                    override fun read(name: String): JSONObject? = dir.read(name)
                    override fun write(name: String, text: String) = dir.write(name, text)
                    override fun delete(name: String): Boolean = dir.deleteFile(name)
                    override fun deleteLegacyTextFiles(): Int = dir.deleteLegacyTextFiles()
                }
                val spaceSavedMap = state.readSpaceSavedMap()
                val editedMap = state.readEditedChaptersMap()
                val engine = ChapterTextSync(
                    repository = repository,
                    syncPrefs = syncPrefs,
                    spaceSavedTimestamp = { cid -> spaceSavedMap.optLong(cid, 0L) },
                    clearSpaceSaved = { ids -> state.clearLocalSpaceSaved(ids) },
                    editedTimestamp = { cid -> editedMap.optLong(cid, 0L) },
                    recordEdited = { cid, at ->
                        editedMap.put(cid, maxOf(editedMap.optLong(cid, 0L), at))
                        state.recordChapterContentEdited(cid, at)
                    },
                    setStatus = { running, msg -> setTextStatus(running, msg) },
                    isCancelled = { cancelTextSync || !isEnabled || textWaitsForWifi() },
                    now = textSyncClock
                )
                val filled = engine.syncAll(textStore, repository.getAllBooks())
                if (engine.recheckNeeded) runCatching { com.example.background.TextSyncWorker.runAgainSoon(context) }
                setTextStatus(
                    false,
                    if (textWaitsForWifi()) TEXT_WAITS_MESSAGE
                    else "All chapters copied" + if (filled > 0) " (received $filled)" else ""
                )
                if (filled > 0) log.add("Got the text of $filled chapter${if (filled == 1) "" else "s"} from another device")
                syncPrefs.edit().remove(KEY_TEXT_ERROR).putLong(KEY_TEXT_LAST, System.currentTimeMillis()).apply()
                filled
            }.onFailure { e ->
                if (e !is CloudStore.RateLimitException) {
                    setTextStatus(false, "Copying chapters paused")
                }
                syncPrefs.edit().putString(KEY_TEXT_ERROR, e.message ?: e::class.simpleName).apply()
            }
        }
    }

    // ---------------- Snapshot & Merge Delegation ----------------

    internal suspend fun snapshot(): JSONObject = serializer.snapshot()

    private val merger by lazy {
        CloudSyncMerger(
            context = context,
            repository = repository,
            progressPrefs = state.progressPrefs,
            syncPrefs = syncPrefs,
            prefsLock = state.prefsLock,
            readMap = state::readMap,
            mergeMapAtomic = state::mergeMapAtomic,
            bookFieldAt = state::bookFieldAt,
            readLocalAutoArchivedLocked = state::readLocalAutoArchivedLocked,
            currentHandoff = { state.handoffOffer.value },
            saveHandoff = state::saveHandoff
        )
    }

    internal suspend fun merge(
        remote: JSONObject,
        needsPush: MutableSet<String> = mutableSetOf()
    ): Summary = merger.merge(remote, needsPush)

    // ---------------- Internal Helpers & Transport ----------------

    /** Same contents give the same text, whatever order the entries were listed in. */
    private fun comparableManifest(obj: JSONObject): String = sorted(obj, skip = "savedAt").toString()

    private fun sorted(obj: JSONObject, skip: String? = null): JSONObject = JSONObject().also { out ->
        for (key in obj.keys().asSequence().filter { it != skip }.sorted()) {
            out.put(key, obj.get(key).let { if (it is JSONObject) sorted(it) else it })
        }
    }

    private fun parse(text: String?): JSONObject? = text?.let { runCatching { JSONObject(it) }.getOrNull() }
    private fun parseBook(text: String?, id: String): JSONObject? = parse(text)?.takeIf { it.optString("id") == id }
    private fun parseManifest(text: String?): JSONObject? = parse(text)?.takeIf { it.optJSONObject("books") != null }

    /**
     * The shared list. A damaged or missing list may still be uploading, so it is left alone until it has
     * stayed that way for [ChapterTextSync.SETTLE_DELAY_MS]; then it is rebuilt from the novel files.
     */
    private fun readOrRepairManifest(dir: Store, waits: JSONObject): JSONObject {
        val raw = dir.readRaw(MANIFEST)
        val bookFiles = dir.bookFiles()
        parseManifest(raw)?.let { waits.remove(MANIFEST_WAIT); return it }
        if (raw == null && bookFiles.isEmpty()) return JSONObject()
        if (!mismatchSettled(waits, MANIFEST_WAIT, raw?.let { com.example.util.ContentHash.of(it) } ?: "missing")) {
            syncPrefs.edit().putString(KEY_BOOK_WAITS, waits.toString()).putBoolean(KEY_META_RECHECK, true).apply()
            runCatching { com.example.background.TextSyncWorker.runAgainSoon(context) }
            throw java.io.IOException("The shared list is damaged or still uploading. It will be repaired automatically in a few minutes.")
        }
        waits.remove(MANIFEST_WAIT)
        val rebuilt = parseManifest(dir.readRaw(PREVIOUS_MANIFEST)) ?: JSONObject()
        val books = JSONObject()
        for (name in bookFiles) {
            val text = dir.readRaw(name) ?: continue
            val id = parse(text)?.optString("id").orEmpty()
            if (id.isNotEmpty() && bookFileName(id) == name) books.put(id, com.example.util.ContentHash.of(text))
        }
        return rebuilt.put("books", books)
    }

    private operator fun Summary.plus(o: Summary) = Summary(
        booksAdded + o.booksAdded, positionsUpdated + o.positionsUpdated,
        chaptersMarkedRead + o.chaptersMarkedRead, removed + o.removed, chaptersFilled + o.chaptersFilled
    )

    private fun mismatchSettled(waits: JSONObject, id: String, signature: String): Boolean {
        val t = textSyncClock()
        val seen = waits.optJSONObject(id)
        val since = seen?.optLong("t", t) ?: t
        if (seen?.optString("s") == signature && since <= t) return t - since >= ChapterTextSync.SETTLE_DELAY_MS
        waits.put(id, JSONObject().put("s", signature).put("t", t))
        return false
    }

    private fun stamps(key: String): JSONObject =
        runCatching { JSONObject(syncPrefs.getString(key, "{}")!!) }.getOrDefault(JSONObject())

    private fun folder(): Uri? =
        AutoBackupWorker.prefs(context).getString(AutoBackupWorker.KEY_TREE, null)?.let(Uri::parse)

    private interface Store {
        val id: String
        val supportsDelete: Boolean get() = false
        fun readRaw(name: String): String?
        /** Names of the novel files, where the store can list them (used to repair a damaged list). */
        fun bookFiles(): List<String> = emptyList()
        /** Null when the file is missing or damaged; a store that can't be reached throws instead. */
        fun read(name: String): JSONObject? = readRaw(name)?.let { runCatching { JSONObject(it) }.getOrNull() }
        fun write(name: String, text: String)
        fun deleteFile(name: String): Boolean = false
        fun deleteLegacyTextFiles(): Int = -1
        fun legacy(): JSONObject? = null
    }

    private fun openStore(): Store {
        cloudCrypto()?.takeIf { serviceUrl().isNotBlank() }?.let { crypto ->
            val cloud = CloudStore(serviceUrl(), crypto, context.cacheDir)
            return object : Store {
                override val id = "cloud"
                override val supportsDelete = true
                override fun readRaw(name: String) = cloud.read(name)
                override fun write(name: String, text: String) = cloud.write(name, text)
                override fun deleteFile(name: String) = cloud.deleteFile(name)
                override fun deleteLegacyTextFiles() = cloud.deleteLegacyTextFiles()
            }
        }
        val tree = folder() ?: throw IllegalStateException("Sign in to sync (or choose a backup folder) first")
        val dir = SyncFolder(tree)
        return object : Store {
            override val id = "folder"
            override fun readRaw(name: String) = dir.readChecked(name)
            override fun write(name: String, text: String) = dir.write(name, text)
            override fun bookFiles() = dir.bookFiles()
            override fun legacy() = dir.legacyFile()?.let { parse(readText(it)) }
        }
    }

    private inner class SyncFolder(private val tree: Uri) {
        private val resolver = context.contentResolver
        private val rootId = DocumentsContract.getTreeDocumentId(tree)
        private val dirUri: Uri = childOf(rootId, SUBFOLDER)
            ?: DocumentsContract.createDocument(
                resolver, DocumentsContract.buildDocumentUriUsingTree(tree, rootId),
                DocumentsContract.Document.MIME_TYPE_DIR, SUBFOLDER
            ) ?: throw java.io.IOException("Could not create the $SUBFOLDER folder")
        private val folderId = DocumentsContract.getDocumentId(dirUri)
        private val files = list(folderId)
        private val seen = mutableMapOf<String, String?>()

        fun bookFiles(): List<String> = files.keys.filter { it.startsWith("book_") }.sorted()

        fun readChecked(name: String): String? {
            val doc = if (name == MANIFEST) list(folderId)[name] else files[name]
            val text = doc?.let { readText(it) }
            seen[name] = text?.let { com.example.util.ContentHash.of(it) }
            return text
        }

        private fun list(parentId: String): MutableMap<String, Uri> {
            val out = HashMap<String, Uri>()
            resolver.query(
                DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId),
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null, null, null
            )?.use { c ->
                check(!c.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "Folder still loading" }
                check(c.extras.getString(DocumentsContract.EXTRA_ERROR) == null) { "Folder unavailable" }
                // Drive allows two files with one name: the newest is the live one.
                val changedAt = HashMap<String, Long>()
                while (c.moveToNext()) {
                    val key = c.getString(1) ?: continue
                    val at = if (c.isNull(2)) 0L else c.getLong(2)
                    if (at < (changedAt[key] ?: Long.MIN_VALUE)) continue
                    changedAt[key] = at
                    out[key] = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            } ?: error("Could not read shared folder")
            return out
        }

        private fun childOf(parentId: String, name: String): Uri? = list(parentId)[name]
        fun legacyFile(): Uri? = childOf(rootId, LEGACY_FILE_NAME)

        fun write(name: String, text: String) {
            // Only the list is written by every phone, so only it is worth looking up again.
            val current = if (name == MANIFEST) list(folderId)[name] else files[name]
            val previous = current?.takeIf { name in seen }?.let { readText(it) }
            if (name in seen) {
                check(seen[name] == previous?.let { com.example.util.ContentHash.of(it) }) {
                    "Shared file changed during sync. Retry."
                }
            }
            if (previous != null && name == MANIFEST && parseManifest(previous) != null) {
                val backup = files[PREVIOUS_MANIFEST] ?: DocumentsContract.createDocument(
                    resolver, dirUri, "application/json", PREVIOUS_MANIFEST
                )?.also { files[PREVIOUS_MANIFEST] = it } ?: error("Cannot retain previous manifest")
                checkNotNull(resolver.openOutputStream(backup, "wt")).use { it.write(previous.toByteArray()) }
                check(readText(backup) == previous && readText(current) == previous)
            }
            val doc = current ?: DocumentsContract.createDocument(resolver, dirUri, "application/json", name)
                ?.also { files[name] = it }
                ?: throw java.io.IOException("Could not create $name")
            resolver.openOutputStream(doc, "wt")?.use { it.write(text.toByteArray()) }
                ?: throw java.io.IOException("Could not write $name")
            check(readText(doc) == text) { "Incomplete folder write: $name" }
            seen[name] = com.example.util.ContentHash.of(text)
        }
    }

    private fun readText(doc: Uri): String =
        checkNotNull(context.contentResolver.openInputStream(doc)) { "Cannot read shared file" }
            .bufferedReader().use { it.readText() }

    companion object {
        const val LEGACY_FILE_NAME = "NovelHoarder-sync.json"
        const val SUBFOLDER = "Inkvault-sync"
        private const val PREVIOUS_MANIFEST = "previous-manifest.json"
        private const val MANIFEST_WAIT = "#manifest"
        internal const val KEY_TEXT_RUNNING = "text_running"
        internal const val KEY_TEXT_MSG = "text_message"
        internal const val KEY_TEXT_ERROR = "text_error"
        internal const val KEY_TEXT_LAST = "text_last"
        private const val KEY_TEXT_V2 = "text_v2_reset"
        private const val KEY_RULES_V1 = "rules_sync_v1_reset"
        internal const val KEY_CTEXT_CLEANUP_V1 = "ctext_cleanup_v1"
        private const val MANIFEST = "manifest.json"
        internal const val KEY_PULLED = "pulled_stamps"
        internal const val KEY_BOOK_WAITS = "book_stamp_waits"
        internal const val KEY_META_RECHECK = "meta_recheck_pending"
        internal const val KEY_LOCAL_STAMPS = "local_book_stamps"
        private const val KEY_LEGACY_DONE = "legacy_imported"
        private const val KEY_CLOUD = "cloud_crypto"
        private const val KEY_USERNAME = "cloud_username"
        private val ACCOUNT_RETRY_SECONDS = listOf(3, 7, 15, 20, 20)
        private const val KEY_SERVICE_URL = "service_url"
        internal const val KEY_HANDOFF = "handoff_offer"
        /** The Inkvault sync service (sync-server/ in the repo), on the owner's Cloudflare account. */
        const val DEFAULT_SERVICE_URL = "https://inkvault-sync.ahmeddahirgutale.workers.dev"

        val BOOK_META_FIELDS = listOf("title", "author", "synopsis", "coverUrl", "category", "chapterOrder")

        /** Book ids can hold any character, so files are named by a fingerprint of the id. */
        fun bookFileName(id: String) = "book_" + com.example.util.ContentHash.of(id) + ".json"
        fun textRuleKey(bookId: String?, pattern: String, replacement: String, isRegex: Boolean): String =
            "${bookId.orEmpty()}|$pattern|$replacement|$isRegex"
        fun glossaryKey(bookId: String, originalText: String): String =
            "$bookId|${originalText.trim().lowercase()}"
        fun bookFieldKey(bookId: String, field: String): String = "$bookId|$field"

        private const val KEY_TEXT_WIFI_ONLY = "text_wifi_only"
        private const val TEXT_WAITS_MESSAGE = "Chapter text is waiting for Wi-Fi"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_LAST = "last_sync"
        private const val KEY_ERROR = "last_error"
        internal const val KEY_REMOVED = "removed"
        internal const val KEY_RESTORED = "restored"
        internal const val KEY_DELETED_BOOKMARKS = "deleted_bookmarks"
        internal const val KEY_DELETED_TEXT_RULES = "deleted_text_rules"
        internal const val KEY_GLOSSARY_UPDATED = "glossary_updated"
        internal const val KEY_GLOSSARY_DELETED = "glossary_deleted"
        internal const val KEY_UNREAD_MARKS = "chapter_unread_at"
        internal const val KEY_READ_MARKS = "chapter_read_at"
        internal const val KEY_ARCHIVE_HIDDEN_AT = "chapter_archive_hidden_at"
        internal const val KEY_ARCHIVE_VISIBLE_AT = "chapter_archive_visible_at"
        internal const val KEY_LOCAL_AUTO_ARCHIVED = "local_auto_archived_ids"
        internal const val KEY_DELETED_CHAPTERS = "deleted_chapters"
        internal const val KEY_RESTORED_CHAPTERS = "restored_chapters"
        internal const val KEY_CHAPTER_TITLE_AT = "chapter_title_at"
        internal const val KEY_LOCAL_SPACE_SAVED = "local_space_saved_at"
        internal const val KEY_CHAPTER_EDITED_AT = "chapter_content_edited_at"
        internal const val KEY_CLOUD_TEXT_PREFIX = "ctext_"
        internal const val KEY_BOOK_META_AT = "book_meta_at"
        internal const val KEY_BOOK_FIELD_AT = "book_field_at"
    }
}
