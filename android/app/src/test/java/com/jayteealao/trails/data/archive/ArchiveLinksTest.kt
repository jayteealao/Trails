package com.jayteealao.trails.data.archive

import com.jayteealao.trails.network.dto.ArchiveLinkEntry
import com.jayteealao.trails.network.dto.ArchiveLinksResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveLinksTest {

    @Test
    fun `parses the expiry the server writes`() {
        // 2026-12-29T20:15:00.000Z
        assertEquals(1_798_575_300_000L, parseExpiresAt("2026-12-29T20:15:00.000Z"))
    }

    @Test
    fun `an expiry that does not parse, or none, is no expiry`() {
        assertNull(parseExpiresAt("tomorrow"))
        assertNull(parseExpiresAt(""))
        assertNull(parseExpiresAt(null))
    }

    @Test
    fun `a link is asked for again when it expired or expires within a minute`() {
        val now = 1_000_000L
        assertTrue(ArchiveLink("u", now - 1).needsRefresh(now))
        assertTrue(ArchiveLink("u", now + 59_000).needsRefresh(now))
        assertFalse(ArchiveLink("u", now + 61_000).needsRefresh(now))
        assertFalse(ArchiveLink("u", null).needsRefresh(now))
    }

    @Test
    fun `keeps the keys with a link and drops refused keys and blank links`() {
        val response = ArchiveLinksResponse(
            itemId = "item1",
            results = mapOf(
                "readability" to ArchiveLinkEntry(url = "https://archive.example/r", expiresAt = "2026-12-29T20:15:00.000Z"),
                "markdown" to ArchiveLinkEntry(url = "https://archive.example/m"),
                "monolith" to ArchiveLinkEntry(status = 404, error = "Archive 'monolith' not available"),
                "singlefile" to ArchiveLinkEntry(url = " "),
            ),
        )

        assertEquals(
            mapOf(
                "readability" to ArchiveLink("https://archive.example/r", 1_798_575_300_000L),
                "markdown" to ArchiveLink("https://archive.example/m", null),
            ),
            response.toArchiveLinks(),
        )
    }

    @Test
    fun `a response with no results has no links`() {
        assertEquals(emptyMap<String, ArchiveLink>(), ArchiveLinksResponse().toArchiveLinks())
    }

    @Test
    fun `names each refused key with its status and no link`() {
        val response = ArchiveLinksResponse(
            results = mapOf(
                "readability" to ArchiveLinkEntry(status = 404, error = "Archive 'readability' not available"),
                "pdf" to ArchiveLinkEntry(status = 502, error = "storage fault"),
                "markdown" to ArchiveLinkEntry(url = "https://archive.example/m"),
                "singlefile" to ArchiveLinkEntry(),
            ),
        )

        val summary = response.refusedSummary()

        assertEquals("pdf=502 readability=404 singlefile=?", summary)
        assertFalse(summary.contains("archive.example"))
    }

    @Test
    fun `no refused key gives an empty summary`() {
        assertEquals("", ArchiveLinksResponse().refusedSummary())
        val allLinked = ArchiveLinksResponse(results = mapOf("markdown" to ArchiveLinkEntry(url = "https://archive.example/m")))
        assertEquals("", allLinked.refusedSummary())
    }
}
