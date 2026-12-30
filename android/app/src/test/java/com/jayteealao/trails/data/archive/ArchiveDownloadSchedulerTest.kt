package com.jayteealao.trails.data.archive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveDownloadSchedulerTest {

    @Test
    fun cancelAll_stopsEveryRunningDownload_andClearsItsState() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val text = ArchiveType.entries.first { it.providesText }
        scheduler.start("a1", text) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        started.await()
        assertEquals(mapOf(text.archiveKey to ArchiveDownload.DOWNLOADING), scheduler.observe("a1").first())

        scheduler.cancelAll()

        assertTrue(stopped.isCompleted)
        assertEquals(emptyMap<String, ArchiveDownload>(), scheduler.observe("a1").first())
    }

    // The downloads run in the background scope: `runCurrent()` runs them up to the next wait.

    @Test
    fun prioritizedWebArchive_startsBeforeTheTextOfItsArticleEnds() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val textGate = CompletableDeferred<Unit>()
        TEXT.forEach { scheduler.start("a1", it) { textGate.await() } }
        var seenAtWebStart: Map<String, ArchiveDownload>? = null
        scheduler.start("a1", ArchiveType.SINGLEFILE) {
            seenAtWebStart = scheduler.observe("a1").first()
            Unit
        }
        runCurrent()
        assertEquals(null, seenAtWebStart)

        assertTrue(scheduler.prioritize("a1", ArchiveType.SINGLEFILE))
        runCurrent()

        val textDownloading = TEXT.associate { it.archiveKey to ArchiveDownload.DOWNLOADING }
        assertEquals(textDownloading + (ArchiveType.SINGLEFILE.archiveKey to ArchiveDownload.DOWNLOADING), seenAtWebStart)
        textGate.complete(Unit)
        runCurrent()
        assertEquals(emptyMap<String, ArchiveDownload>(), scheduler.observe("a1").first())
    }

    @Test
    fun prioritize_textKind_returnsFalse_andChangesNothing() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        scheduler.start("a1", ArchiveType.READABILITY) {
            runs++
            gate.await()
        }
        runCurrent()
        val before = scheduler.observe("a1").first()

        assertFalse(scheduler.prioritize("a1", ArchiveType.READABILITY))

        runCurrent()
        assertEquals(before, scheduler.observe("a1").first())
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, runs)
    }

    @Test
    fun prioritize_keyNotDownloading_returnsFalse_andStartsNothing() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)

        // No download was started for the key.
        assertFalse(scheduler.prioritize("a1", ArchiveType.SINGLEFILE))
        runCurrent()
        assertEquals(emptyMap<String, ArchiveDownload>(), scheduler.observe("a1").first())

        // The download ended as failed.
        var runs = 0
        scheduler.start("a2", ArchiveType.SINGLEFILE) {
            runs++
            null
        }
        runCurrent()
        val failed = mapOf(ArchiveType.SINGLEFILE.archiveKey to ArchiveDownload.FAILED)
        assertEquals(failed, scheduler.observe("a2").first())

        assertFalse(scheduler.prioritize("a2", ArchiveType.SINGLEFILE))
        runCurrent()
        assertEquals(1, runs)
        assertEquals(failed, scheduler.observe("a2").first())
    }

    @Test
    fun prioritize_runningKey_returnsFalse_andDoesNotRunItTwice() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        scheduler.start("a1", ArchiveType.SINGLEFILE) {
            runs++
            gate.await()
        }
        runCurrent()
        assertEquals(1, runs)

        assertFalse(scheduler.prioritize("a1", ArchiveType.SINGLEFILE))
        gate.complete(Unit)
        runCurrent()

        assertEquals(1, runs)
        assertEquals(emptyMap<String, ArchiveDownload>(), scheduler.observe("a1").first())
    }

    @Test
    fun heavyDownloads_neverPassTheCap_exceptOneTappedKey() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val counter = Counter()
        val gate = CompletableDeferred<Unit>()
        // Four ordinary heavy downloads over two articles with no text, then a fifth.
        val keys = HEAVY.map { "a1" to it } + ("a2" to ArchiveType.SINGLEFILE) + ("a2" to ArchiveType.MONOLITH)
        keys.forEach { (itemId, type) -> scheduler.start(itemId, type) { counter.during { gate.await() } } }
        runCurrent()
        assertEquals(3, counter.now)

        assertTrue(scheduler.prioritize("a2", ArchiveType.MONOLITH))
        runCurrent()
        assertEquals(4, counter.now)

        gate.complete(Unit)
        runCurrent()
        assertEquals(0, counter.now)
        assertEquals(4, counter.peak)
        assertEquals(keys.size, counter.runs)
    }

    @Test
    fun failedHeavyDownload_givesItsSlotBack() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        HEAVY.forEach { type -> scheduler.start("a1", type) { throw IllegalStateException("network") } }
        runCurrent()
        assertEquals(HEAVY.associate { it.archiveKey to ArchiveDownload.FAILED }, scheduler.observe("a1").first())

        val counter = Counter()
        val gate = CompletableDeferred<Unit>()
        HEAVY.forEach { type -> scheduler.start("a2", type) { counter.during { gate.await() } } }
        runCurrent()

        assertEquals(3, counter.now)
        gate.complete(Unit)
        runCurrent()
    }

    @Test
    fun cancelAll_givesBackTheSlots_ofWaitingAndRunningHeavyDownloads() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        // Three ordinary heavy downloads and one tapped one run; a second tapped one waits.
        HEAVY.forEach { type -> scheduler.start("a1", type) { awaitCancellation() } }
        scheduler.start("a2", ArchiveType.SINGLEFILE) { awaitCancellation() }
        scheduler.start("a2", ArchiveType.MONOLITH) { awaitCancellation() }
        runCurrent()
        assertTrue(scheduler.prioritize("a2", ArchiveType.SINGLEFILE))
        runCurrent()
        assertTrue(scheduler.prioritize("a2", ArchiveType.MONOLITH))
        runCurrent()

        scheduler.cancelAll()

        assertFalse(scheduler.prioritize("a2", ArchiveType.MONOLITH))
        val counter = Counter()
        val gate = CompletableDeferred<Unit>()
        HEAVY.forEach { type -> scheduler.start("a3", type) { counter.during { gate.await() } } }
        runCurrent()
        assertEquals(3, counter.now)
        gate.complete(Unit)
        runCurrent()
    }

    @Test
    fun endOfAnOldDownload_keepsTheTapBoostOfANewDownloadOfTheSameKey() = runTest {
        val scheduler = ArchiveDownloadScheduler(backgroundScope)
        val textGate = CompletableDeferred<Unit>()
        val oldGate = CompletableDeferred<Unit>()
        val key = ArchiveType.SINGLEFILE.archiveKey
        // The text of the article keeps an untapped heavy download waiting.
        scheduler.start("a1", ArchiveType.READABILITY) { textGate.await() }
        scheduler.start("a1", ArchiveType.SINGLEFILE) {
            oldGate.await()
            null
        }
        runCurrent()
        assertTrue(scheduler.prioritize("a1", ArchiveType.SINGLEFILE))
        runCurrent()

        // The moment the old download is marked failed, which is before its job completes, a new
        // download of the same key starts and the person taps it.
        var restarted = false
        var tapped = false
        var newRan = false
        backgroundScope.launch(Dispatchers.Unconfined) {
            scheduler.observe("a1").collect { state ->
                if (state[key] == ArchiveDownload.FAILED && !restarted) {
                    restarted = true
                    scheduler.start("a1", ArchiveType.SINGLEFILE) {
                        newRan = true
                    }
                    tapped = scheduler.prioritize("a1", ArchiveType.SINGLEFILE)
                }
            }
        }
        oldGate.complete(Unit)
        runCurrent()

        assertTrue(restarted)
        assertTrue(tapped)
        assertTrue("the tapped new download keeps its place at the front", newRan)
        textGate.complete(Unit)
        runCurrent()
    }

    /** Counts the downloads inside their transfer, and the most at once. */
    private class Counter {
        var now = 0
        var peak = 0
        var runs = 0

        suspend fun during(transfer: suspend () -> Unit): Unit {
            now++
            runs++
            peak = maxOf(peak, now)
            try {
                transfer()
            } finally {
                now--
            }
        }
    }

    private companion object {
        val TEXT = ArchiveType.entries.filter { it.providesText }
        val HEAVY = ArchiveType.entries.filterNot { it.providesText }
    }
}
