package com.jayteealao.trails.data.archive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays the opening of an article in virtual time, with the delays recorded on the phone, and
 * reports how long a web copy that the person taps right away takes to be ready.
 *
 * The model: a cold link call takes [COLD_START_MS] + [LINK_MS] and a warm one [LINK_MS]; each
 * download then transfers at a fixed [BYTES_PER_MS], a web copy being [WEB_BYTES] and a text
 * archive [TEXT_BYTES]. Every download of an article waits for the same link call.
 */
class TappedTabReplayTest {

    /** What a tap on the Web tab does to the queue: it moves the web copy to the front. */
    private val tap: (ArchiveDownloadScheduler, String) -> Unit = { scheduler, itemId ->
        scheduler.prioritize(itemId, ArchiveType.SINGLEFILE)
    }

    /** The numbers of the tapped tab, in virtual ms. */
    private data class Ready(val readyMs: Long, val webStartMs: Long, val lastTextEndMs: Long)

    /** Start and end times of each download, by `itemId/archiveKey`. */
    private class Log {
        val starts = mutableMapOf<String, Long>()
        val ends = mutableMapOf<String, Long>()
    }

    @Test
    fun singleArticle_tappedWebTab_timeToReady() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val log = Log()
        val link = CompletableDeferred<Unit>()
        backgroundScope.launch {
            delay(COLD_START_MS + LINK_MS)
            link.complete(Unit)
        }

        startArticle(scheduler, "b1", link, log)
        advanceTimeBy(TAP_AT_MS)
        tap(scheduler, "b1")
        runAll()

        val ready = report("single", "b1", log)
        assertTrue(ready.readyMs > 0)
        // The tapped download took a slot at once, before the text downloads ended.
        assertEquals(TAP_AT_MS, ready.webStartMs)
        assertTrue(ready.webStartMs < ready.lastTextEndMs)
        assertEquals(8_400L, ready.readyMs)
    }

    @Test
    fun afterSwitchingArticles_tappedWebTab_timeToReady() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val log = Log()
        val done = CompletableDeferred(Unit)
        // The article left before: its three web copies still download and hold the heavy slots.
        HEAVY_ORDER.forEach { startDownload(scheduler, "a0", it, done, log) }

        advanceTimeBy(SWITCH_AT_MS)
        val link = CompletableDeferred<Unit>()
        backgroundScope.launch {
            delay(LINK_MS)
            link.complete(Unit)
        }
        startArticle(scheduler, "b1", link, log)
        advanceTimeBy(SWITCH_TAP_AT_MS - SWITCH_AT_MS)
        tap(scheduler, "b1")
        runAll()

        val ready = report("switch", "b1", log)
        assertTrue(ready.readyMs > 0)
        // The tapped download did not wait for the web copies of the other article.
        assertEquals(SWITCH_TAP_AT_MS, ready.webStartMs)
        assertEquals(6_100L, ready.readyMs)
    }

    /**
     * Runs every download to its end. The downloads run in the background scope, which
     * `advanceUntilIdle` does not wait for, so virtual time is moved past the longest one.
     */
    private fun TestScope.runAll() {
        advanceTimeBy(HORIZON_MS)
        runCurrent()
    }

    /** Starts every archive of [itemId] in the text-first order of the archive sync. */
    private fun TestScope.startArticle(
        scheduler: ArchiveDownloadScheduler,
        itemId: String,
        link: Deferred<Unit>,
        log: Log,
    ) {
        (TEXT_ORDER + HEAVY_ORDER).forEach { startDownload(scheduler, itemId, it, link, log) }
    }

    private fun TestScope.startDownload(
        scheduler: ArchiveDownloadScheduler,
        itemId: String,
        type: ArchiveType,
        link: Deferred<Unit>,
        log: Log,
    ) {
        val id = "$itemId/${type.archiveKey}"
        val bytes = if (type.providesText) TEXT_BYTES else WEB_BYTES
        scheduler.start(itemId, type) {
            log.starts[id] = currentTime
            link.await()
            delay(bytes / BYTES_PER_MS)
            log.ends[id] = currentTime
            Unit
        }
    }

    /** Prints the numbers of the tapped tab and returns them. */
    private fun report(case: String, itemId: String, log: Log): Ready {
        val web = "$itemId/${ArchiveType.SINGLEFILE.archiveKey}"
        val readyMs = log.ends.getValue(web)
        val webStartMs = log.starts.getValue(web)
        val lastTextEndMs = TEXT_ORDER.maxOf { log.ends.getValue("$itemId/${it.archiveKey}") }
        println("tapped tab ready: case=$case readyMs=$readyMs webStartMs=$webStartMs lastTextEndMs=$lastTextEndMs")
        return Ready(readyMs, webStartMs, lastTextEndMs)
    }

    private companion object {
        const val LINK_MS = 600L
        const val COLD_START_MS = 2_800L
        const val BYTES_PER_MS = 1_000L
        const val WEB_BYTES = 5_000_000L
        const val TEXT_BYTES = 300_000L
        const val TAP_AT_MS = 100L

        /** In the second case, the article opens at this time and the tab is tapped at the next. */
        const val SWITCH_AT_MS = 500L
        const val SWITCH_TAP_AT_MS = 600L

        /** Later than any download of the model ends. */
        const val HORIZON_MS = 60_000L

        val TEXT_ORDER = listOf(ArchiveType.READABILITY, ArchiveType.AI_MARKDOWN, ArchiveType.MARKDOWN)
        val HEAVY_ORDER = listOf(ArchiveType.SINGLEFILE, ArchiveType.MONOLITH, ArchiveType.RENDERED)
    }
}
