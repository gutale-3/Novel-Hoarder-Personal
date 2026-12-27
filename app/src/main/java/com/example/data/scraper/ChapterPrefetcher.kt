package com.example.data.scraper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.CoroutineContext

/**
 * Loads the next few chapters while the current one is being saved, for sites whose pages can be read
 * without a browser. Requests start one after another with a gap, and never more than [parallel] at once.
 * The first page that can't be read this way (a security check, "too many requests", an error) stops it:
 * the normal one-at-a-time way, with its longer pauses, takes over. After [RESUME_AFTER] chapters without
 * trouble it is tried again, but no more than [MAX_STOPS] times.
 */
class ChapterPrefetcher(
    context: CoroutineContext,
    private val parallel: Int = 3,
    private val gapMs: () -> Long = { 450L + kotlin.random.Random.nextLong(250L) },
    private val fetch: suspend (String) -> Pair<String, String>?
) {
    private val scope = CoroutineScope(context + SupervisorJob(context.job))
    private val loading = LinkedHashMap<String, Deferred<Pair<String, String>?>>()
    private val starting = Mutex()

    @Volatile var isWorking = true
        private set

    private var stops = 0
    private var savedSinceStop = 0

    /** Call for every chapter saved without help from here. */
    fun savedNormally() {
        if (isWorking || ++savedSinceStop < RESUME_AFTER || ++stops > MAX_STOPS) return
        savedSinceStop = 0
        isWorking = true
    }

    /** Starts loading [urls], as far as there is room. */
    fun prepare(urls: List<String>) {
        if (!isWorking) return
        for (url in urls) {
            if (loading.size >= parallel) return
            if (url in loading) continue
            loading[url] = scope.async {
                starting.withLock { delay(gapMs()) }
                if (!isWorking) return@async null
                val page = try { fetch(url) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                if (page == null) isWorking = false
                page
            }
        }
    }

    /** The chapter if it was prepared and could be read, else null. */
    suspend fun take(url: String): Pair<String, String>? = loading.remove(url)?.await()

    fun close() = scope.cancel()

    companion object {
        const val RESUME_AFTER = 10
        const val MAX_STOPS = 3
    }
}
