package com.jayteealao.trails.data.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/** The number of archive kinds that carry text. */
private val TEXT_KINDS = ArchiveType.entries.count { it.providesText }

/**
 * How many heavy archives download at once; the cap bounds peak memory from parallel
 * decompress. A heavy archive that the person tapped may run as one more.
 */
private const val HEAVY_LIMIT = 3

/** State of an archive download on this device; a stored archive has none. */
enum class ArchiveDownload { DOWNLOADING, FAILED }

/**
 * Runs the archive downloads of the app and keeps their state. Each archive downloads on its
 * own in [scope], so a text archive never waits for a heavy one: text archives and heavy
 * archives have their own permits, and a heavy archive of an article starts only once the text
 * downloads of that article have ended, so the text has the connection to itself. A heavy
 * archive that the person tapped ([prioritize]) skips that wait, and may take one slot past
 * [HEAVY_LIMIT], so it never queues behind the web copies of another article.
 */
class ArchiveDownloadScheduler(private val scope: CoroutineScope) {
    /**
     * Permits of the text archives, apart from the heavy ones: a text download never waits for a
     * heavy one, and every text kind of an article downloads at once.
     */
    private val textPermits = Semaphore(TEXT_KINDS)

    /** How many heavy downloads run now; never more than [HEAVY_LIMIT] + 1. */
    private val heavyRunning = MutableStateFlow(0)

    /**
     * Heavy archives that the person asked for, as `itemId to archiveKey`, each with the token of
     * the job it boosts, so the end of an older job never clears the boost of a later download.
     */
    private val prioritized = MutableStateFlow<Map<Pair<String, String>, Any>>(emptyMap())

    /**
     * Heavy archives whose job is launched and has not taken a slot yet, as `itemId to
     * archiveKey`, each with the token of its job, so the end of one job never clears the entry
     * of a later download of the same archive.
     */
    private val waiting = ConcurrentHashMap<Pair<String, String>, Any>()

    /** Per article, the archives whose download is running or failed, by archive key. */
    private val downloads = MutableStateFlow<Map<String, Map<String, ArchiveDownload>>>(emptyMap())

    /** The download jobs that have not ended yet. */
    private val running: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /**
     * Mark [type] of [itemId] as downloading and launch its download, unless it is already
     * downloading (so two syncs never fetch one archive twice). The job stores the archive and
     * clears its mark, marks it failed when the download gives nothing or throws, and clears the
     * mark when it is cancelled. [download] fetches and stores the archive and returns null when
     * it got nothing. Returns true when it launched the download, false when it was running.
     */
    fun start(itemId: String, type: ArchiveType, download: suspend () -> Any?): Boolean {
        val key = type.archiveKey
        var start = false
        downloads.update { all ->
            val current = all[itemId].orEmpty()
            start = current[key] != ArchiveDownload.DOWNLOADING
            if (start) all + (itemId to current + (key to ArchiveDownload.DOWNLOADING)) else all
        }
        if (!start) {
            Timber.d("syncArchives($itemId) — skip $key (already downloading)")
            return false
        }
        Timber.d("syncArchives($itemId) — starting download for $key")
        val id = itemId to key
        val token = Any()
        if (!type.providesText) waiting[id] = token
        val job = scope.launch {
            val stored = try {
                if (type.providesText) {
                    textPermits.withPermit { download() }
                } else {
                    admitHeavy(itemId, id, token)
                    try {
                        download()
                    } finally {
                        heavyRunning.update { it - 1 }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to download $key for $itemId")
                null
            }
            set(itemId, key, if (stored == null) ArchiveDownload.FAILED else null)
        }
        running += job
        job.invokeOnCompletion { cause ->
            running -= job
            waiting.remove(id, token)
            prioritized.update { if (it[id] === token) it - id else it }
            if (cause != null) set(itemId, key, null)
        }
        return true
    }

    /**
     * Cancels every download and waits until each has stopped, so none writes a file after the
     * local data is cleared.
     */
    suspend fun cancelAll() {
        val jobs = running.toList()
        jobs.forEach { it.cancel() }
        jobs.joinAll()
    }

    /**
     * Moves the heavy archive [type] of [itemId] to the front, when the person taps its tab: its
     * download skips the wait for the text of the article, and takes a slot even when
     * [HEAVY_LIMIT] heavy downloads run. It never starts or re-queues a download. Returns true
     * when the download was launched and waits for a slot; false for a text kind, a download that
     * runs already, or an archive that is not downloading.
     */
    fun prioritize(itemId: String, type: ArchiveType): Boolean {
        if (type.providesText) return false
        val id = itemId to type.archiveKey
        val token = waiting[id] ?: return false
        prioritized.update { it + (id to token) }
        Timber.d("syncArchives($itemId) — ${type.archiveKey} moves to the front (tapped)")
        return true
    }

    /**
     * Suspends until the heavy download [id] of [itemId] may run, then takes its slot: when it is
     * prioritized and fewer than [HEAVY_LIMIT] + 1 heavy downloads run, or when no text archive of
     * [itemId] is downloading and fewer than [HEAVY_LIMIT] run. The caller gives the slot back.
     */
    private suspend fun admitHeavy(itemId: String, id: Pair<String, String>, token: Any) {
        while (true) {
            combine(downloads, prioritized, heavyRunning) { all, boosted, n ->
                canRun(itemId, id, token, all, boosted, n)
            }.first { it }
            val n = heavyRunning.value
            if (canRun(itemId, id, token, downloads.value, prioritized.value, n) &&
                heavyRunning.compareAndSet(n, n + 1)
            ) {
                waiting.remove(id, token)
                return
            }
        }
    }

    private fun canRun(
        itemId: String,
        id: Pair<String, String>,
        token: Any,
        all: Map<String, Map<String, ArchiveDownload>>,
        boosted: Map<Pair<String, String>, Any>,
        n: Int,
    ): Boolean {
        // Only a boost given to this job counts: a boost left by an older job of the same archive does not.
        if (boosted[id] === token) return n < HEAVY_LIMIT + 1
        val textRunning = all[itemId].orEmpty().any { (key, state) ->
            state == ArchiveDownload.DOWNLOADING && ArchiveType.fromArchiveKey(key)?.providesText == true
        }
        return !textRunning && n < HEAVY_LIMIT
    }

    private fun set(itemId: String, key: String, state: ArchiveDownload?) {
        downloads.update { all ->
            val current = all[itemId].orEmpty()
            val next = if (state == null) current - key else current + (key to state)
            if (next.isEmpty()) all - itemId else all + (itemId to next)
        }
    }

    /** Downloads of [itemId] that are running or failed, by archive key. A stored archive is absent. */
    fun observe(itemId: String): Flow<Map<String, ArchiveDownload>> =
        downloads.map { it[itemId].orEmpty() }.distinctUntilChanged()
}
