package com.jayteealao.trails.screens.articleDetail

import androidx.compose.ui.unit.dp
import com.jayteealao.trails.data.archive.RetryFailure
import com.jayteealao.trails.screens.articleDetail.ReaderBody.Loading
import com.jayteealao.trails.screens.articleDetail.ReaderBody.Notice
import com.jayteealao.trails.screens.articleDetail.ReaderBody.Text
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeKind.EMPTY
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeKind.FAILED
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeKind.NO_TEXT
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeKind.OFFLINE
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeKind.UNREADABLE
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeKind.WAITING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What the Reader shows before or instead of text: the quiet notices, the skeleton, and the
 * words of each notice.
 */
class ReaderNoticesTest {

    /** An opened article with no text, online, with nothing pending. */
    private val base = ReaderSignals(hasText = false, loaded = true, online = true)

    private fun body(signals: ReaderSignals) = readerBodyFor(signals)

    // --- The Reader body ---

    @Test
    fun `a text archive downloading shows the waiting notice alone`() {
        assertEquals(Notice(WAITING), body(base.copy(textDownloading = true)))
    }

    @Test
    fun `a text archive downloading while offline shows the offline notice`() {
        assertEquals(Notice(OFFLINE), body(base.copy(textDownloading = true, online = false)))
    }

    @Test
    fun `offline with nothing known shows the offline notice`() {
        assertEquals(Notice(OFFLINE), body(base.copy(online = false)))
    }

    @Test
    fun `a failed or abandoned archive shows the failed notice, also offline`() {
        for (status in listOf("failed", "abandoned")) {
            assertEquals(Notice(FAILED), body(base.copy(articleStatus = status)))
            assertEquals(Notice(FAILED), body(base.copy(articleStatus = status, online = false)))
        }
    }

    @Test
    fun `a local text archive with blank text shows the no-text notice`() {
        assertEquals(Notice(NO_TEXT), body(base.copy(localTextArchive = true, localTextBlank = true)))
    }

    @Test
    fun `a complete or partial archive with no text pending shows the no-text notice, also offline`() {
        for (status in listOf("complete", "partial")) {
            assertEquals(Notice(NO_TEXT), body(base.copy(articleStatus = status)))
            assertEquals(Notice(NO_TEXT), body(base.copy(articleStatus = status, online = false)))
        }
    }

    @Test
    fun `a text archive on the server not yet on the phone shows the waiting notice alone, or offline`() {
        assertEquals(Notice(WAITING), body(base.copy(remoteTextPending = true)))
        assertEquals(Notice(OFFLINE), body(base.copy(remoteTextPending = true, online = false)))
    }

    @Test
    fun `local text archives none of which open show the could-not-open notice`() {
        assertEquals(Notice(UNREADABLE), body(base.copy(localTextArchive = true, localTextUnreadable = true)))
    }

    @Test
    fun `a failed text download shows the could-not-open notice, or offline`() {
        assertEquals(Notice(UNREADABLE), body(base.copy(textDownloadFailed = true)))
        assertEquals(Notice(OFFLINE), body(base.copy(textDownloadFailed = true, online = false)))
    }

    @Test
    fun `a failed text download whose key the server still lists shows the could-not-open notice`() {
        val failed = base.copy(textDownloadFailed = true, remoteTextPending = true)
        assertEquals(Notice(UNREADABLE), body(failed))
        assertEquals(Notice(OFFLINE), body(failed.copy(online = false)))
    }

    @Test
    fun `the notice sits 96 dp down a tall area and closer to the top of a short one`() {
        assertEquals(96.dp, noticeTopOffset(900.dp))
        assertEquals(30f, noticeTopOffset(200.dp).value, 0.01f)
    }

    @Test
    fun `an article saved a day ago with no status and nothing pending shows the no-text notice`() {
        assertEquals(Notice(NO_TEXT), body(base.copy(savedLongAgo = true)))
        assertEquals(Notice(WAITING), body(base.copy(savedLongAgo = true, articleStatus = "processing")))
        assertEquals(Notice(WAITING), body(base.copy(savedLongAgo = true, remoteTextPending = true)))
    }

    @Test
    fun `saved long ago reads milliseconds and old second stamps, and an unknown time is recent`() {
        val now = 1_800_000_000_000L
        assertTrue(savedLongAgo(now - WAITING_CAP_MILLIS - 1, now))
        assertFalse(savedLongAgo(now - 1000, now))
        assertTrue(savedLongAgo(1_697_452_800L, now))
        assertFalse(savedLongAgo(0L, now))
    }

    @Test
    fun `the first read of an open shows the skeleton`() {
        assertEquals(Loading, body(base.copy(loaded = false)))
    }

    @Test
    fun `text always shows, whatever else is set`() {
        val everything = ReaderSignals(
            hasText = true,
            loaded = false,
            online = false,
            textDownloading = true,
            textDownloadFailed = true,
            remoteTextPending = true,
            localTextArchive = true,
            localTextBlank = true,
            localTextUnreadable = true,
            articleStatus = "failed",
        )
        assertEquals(Text, body(everything))
    }

    @Test
    fun `a pending, processing or unknown status with nothing pending shows the waiting notice alone`() {
        for (status in listOf("pending", "processing", null)) {
            assertEquals(Notice(WAITING), body(base.copy(articleStatus = status)))
        }
    }

    // --- A retry of a failed archive ---

    @Test
    fun `a failed archive shows the waiting notice while a retry runs, also offline`() {
        val running = listOf(
            ArchiveRetryState.Sending(), ArchiveRetryState.Sending(true),
            ArchiveRetryState.Waiting(false), ArchiveRetryState.Waiting(true),
        )
        for (status in listOf("failed", "abandoned")) {
            for (retry in running) {
                val signals = base.copy(articleStatus = status, retry = retry)
                assertEquals(Notice(WAITING), body(signals))
                assertEquals(Notice(WAITING), body(signals.copy(online = false)))
            }
        }
    }

    @Test
    fun `the failed notice carries a retry that did not start, and an archive that turned out complete has no text`() {
        val stopped = RetryFailure.entries.map { ArchiveRetryState.NotSent(it) } + ArchiveRetryState.NotRetryable
        for (retry in stopped) {
            assertEquals(Notice(FAILED, retry), body(base.copy(articleStatus = "failed", retry = retry)))
        }
        assertEquals(Notice(NO_TEXT), body(base.copy(articleStatus = "failed", retry = ArchiveRetryState.Complete)))
    }

    @Test
    fun `a partial archive with no text keeps the no-text notice, whatever the retry`() {
        assertEquals(Notice(NO_TEXT), body(base.copy(articleStatus = "partial", retry = ArchiveRetryState.Sending())))
    }

    @Test
    fun `the line of the failed notice says why a retry did not start`() {
        val lines = mapOf(
            RetryFailure.OFFLINE to
                "The retry was not sent because you’re offline. Try again when you’re back online.",
            RetryFailure.SIGNED_OUT to
                "The retry was not sent because you’re signed out. Sign in and try again.",
            RetryFailure.REFUSED to
                "The archive service did not take the retry. Try again, or read it on the Web tab.",
            RetryFailure.NO_ANSWER to
                "The retry got no answer. Try again, or read it on the Web tab.",
        )
        assertEquals(RetryFailure.entries.toSet(), lines.keys)
        for ((failure, line) in lines) assertEquals(line, failedNoticeLine(ArchiveRetryState.NotSent(failure)))
        assertEquals(
            "This page can’t be archived again. Read it on the Web tab.",
            failedNoticeLine(ArchiveRetryState.NotRetryable),
        )
        assertEquals(FAILED.line, failedNoticeLine(ArchiveRetryState.Idle))
    }

    // --- A text archive tab ---

    @Test
    fun `a text archive tab shows the skeleton, the could-not-open notice, the empty notice or the text`() {
        assertEquals(Loading, archiveTabBodyFor(null, loadFailed = false))
        assertEquals(Notice(UNREADABLE), archiveTabBodyFor(null, loadFailed = true))
        assertEquals(Notice(EMPTY), archiveTabBodyFor("  ", loadFailed = false))
        assertEquals(Text, archiveTabBodyFor("# A", loadFailed = false))
    }

    // --- The words ---

    @Test
    fun `each notice has its approved words`() {
        val words = mapOf(
            WAITING to ("The text is on its way" to
                "It arrives soon after you save an article. The Web tab works now."),
            OFFLINE to ("You’re offline" to
                "The text downloads when you’re back online. Articles you opened before still read offline."),
            NO_TEXT to ("No reader text for this article" to
                "The archive kept no text for this page. Read it on the Web tab."),
            FAILED to ("The archive failed" to
                "There is no reader text for this article. Try again, or read it on the Web tab."),
            EMPTY to ("This text is empty" to
                "The archive saved no words for this page. Read it on the Web tab."),
            UNREADABLE to ("The text could not be opened" to
                "The saved file did not open. Read the article on the Web tab."),
        )
        assertEquals(ReaderNoticeKind.entries.toSet(), words.keys)
        for ((kind, copy) in words) {
            assertEquals("title of $kind", copy.first, kind.title)
            assertEquals("line of $kind", copy.second, kind.line)
        }
    }

    @Test
    fun `every notice but offline names the Web tab`() {
        for (kind in ReaderNoticeKind.entries) {
            assertEquals("$kind names the Web tab", kind != OFFLINE, "Web tab" in kind.line)
        }
    }

    @Test
    fun `only the failed and could-not-open notices are in the error colour`() {
        for (kind in ReaderNoticeKind.entries) {
            assertEquals("$kind error colour", kind == FAILED || kind == UNREADABLE, kind.isError)
        }
    }

    @Test
    fun `no notice says No content`() {
        for (kind in ReaderNoticeKind.entries) {
            assertFalse(kind.title == "No content" || kind.line == "No content")
        }
    }

    // --- Source guards ---

    private val mainSource: File = listOf(File("src/main/java"), File("app/src/main/java"))
        .first { it.isDirectory }

    private fun source(relative: String): String =
        File(mainSource, "com/jayteealao/trails/screens/articleDetail/$relative").readText()

    @Test
    fun `the old placeholder words are gone from the app`() {
        val offenders = mainSource.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readText().let { "\"No content\"" in it || "\"Loading...\"" in it } }
            .map { it.relativeTo(mainSource).invariantSeparatorsPath }
            .toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `the notices draw no progress indicator`() {
        assertFalse("ProgressIndicator(" in source("ReaderNotices.kt"))
    }

    @Test
    fun `a tab whose archive is not on the phone says it is archiving, waiting or failed`() {
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING),
            pendingArchiveBodyFor(ArchiveTabLoad.LOADING, downloadFailed = false, hasText = false),
        )
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING_TEXT_READY),
            pendingArchiveBodyFor(ArchiveTabLoad.LOADING, downloadFailed = false, hasText = true),
        )
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.WAITING_FOR_CONNECTION),
            pendingArchiveBodyFor(ArchiveTabLoad.WAITING, downloadFailed = false, hasText = true),
        )
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.FAILED),
            pendingArchiveBodyFor(ArchiveTabLoad.FAILED, downloadFailed = false, hasText = false),
        )
        // A download that failed keeps the could-not-open notice.
        assertEquals(
            ReaderBody.Notice(ReaderNoticeKind.UNREADABLE),
            pendingArchiveBodyFor(ArchiveTabLoad.FAILED, downloadFailed = true, hasText = false),
        )
    }

    @Test
    fun `a failed view carries where its retry stands, and a running retry shows it archiving again`() {
        val notSent = ArchiveRetryState.NotSent(RetryFailure.OFFLINE)
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.FAILED, notSent),
            pendingArchiveBodyFor(ArchiveTabLoad.FAILED, downloadFailed = false, hasText = false, retry = notSent),
        )
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING),
            pendingArchiveBodyFor(
                ArchiveTabLoad.FAILED,
                downloadFailed = false,
                hasText = false,
                retry = ArchiveRetryState.Sending(),
            ),
        )
    }

    @Test
    fun `the failed view line says why a retry did not go and when the page cannot be archived again`() {
        assertEquals(ArchiveViewNotice.FAILED.line, archiveViewFailedLine(ArchiveRetryState.Idle))
        assertEquals(
            failedNoticeLine(ArchiveRetryState.NotSent(RetryFailure.OFFLINE)),
            archiveViewFailedLine(ArchiveRetryState.NotSent(RetryFailure.OFFLINE)),
        )
        assertTrue("can’t be archived again" in archiveViewFailedLine(ArchiveRetryState.NotRetryable))
    }

    @Test
    fun `a failed view says no view is kept when nothing else of the article is on the phone`() {
        assertEquals(
            ReaderBody.ArchivePending(ArchiveViewNotice.FAILED, othersKept = false),
            pendingArchiveBodyFor(ArchiveTabLoad.FAILED, downloadFailed = false, hasText = false, othersKept = false),
        )
        assertEquals(NO_VIEW_KEPT_LINE, archiveViewFailedLine(ArchiveRetryState.Idle, othersKept = false))
        assertFalse("other views are kept" in NO_VIEW_KEPT_LINE)
    }

    @Test
    fun `each archive-view notice has its approved words`() {
        assertEquals("Archiving this view", ArchiveViewNotice.ARCHIVING.title)
        assertEquals(
            "It usually takes under 2 minutes. It opens here by itself when it is ready.",
            ArchiveViewNotice.ARCHIVING.line,
        )
        assertEquals("Archiving this view", ArchiveViewNotice.ARCHIVING_TEXT_READY.title)
        assertEquals("Waiting for connection", ArchiveViewNotice.WAITING_FOR_CONNECTION.title)
        assertEquals("This view could not be archived", ArchiveViewNotice.FAILED.title)
        assertTrue(ArchiveViewNotice.FAILED.isError)
        assertFalse(ArchiveViewNotice.ARCHIVING.isError)
    }

    @Test
    fun `the article body draws no progress indicator`() {
        val screen = source("ArticleDetailScreen.kt")
        val details = screen.substringAfter("fun ArticleDetails(", missingDelimiterValue = "")
            .substringBefore("\n@")
        assertTrue("ArticleDetails is in ArticleDetailScreen.kt", details.isNotEmpty())
        assertFalse("ProgressIndicator(" in details)
        assertFalse("\"Loading...\"" in details)
    }
}
