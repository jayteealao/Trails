package com.jayteealao.trails.screens.articleDetail

import com.jayteealao.trails.data.archive.ArchiveDownload
import com.jayteealao.trails.data.archive.ArchiveStatus
import com.jayteealao.trails.data.archive.ArchiveType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArticleDetailTabsTest {

    private fun labels(keys: Collection<String>) = detailTabsFor(keys).map { it.label }

    @Test
    fun `an article with every local archive shows the tabs in the fixed order by kind`() {
        val keys = listOf("rendered", "singlefile", "markdown", "pdf", "monolith", "ai_markdown", "readability")
        assertEquals(
            listOf("Reader", "Web", "Readability", "AI Markdown", "Markdown", "SingleFile", "Monolith", "Rendered"),
            labels(keys),
        )
    }

    @Test
    fun `an article with no archive yet shows Reader and Web`() {
        assertEquals(listOf("Reader", "Web"), labels(emptyList()))
    }

    @Test
    fun `an article with only the renderer Markdown shows its tab after Web`() {
        assertEquals(listOf("Reader", "Web", "Markdown"), labels(listOf("markdown")))
    }

    @Test
    fun `Readability takes its place before Markdown when it arrives later`() {
        assertEquals(listOf("Reader", "Web", "Readability", "Markdown"), labels(listOf("markdown", "readability")))
    }

    @Test
    fun `a new AI Markdown tab takes its fixed place before Markdown`() {
        assertEquals(listOf("Reader", "Web", "AI Markdown", "Markdown"), labels(listOf("markdown", "ai_markdown")))
    }

    @Test
    fun `Reader and Web carry no archive and every other tab carries its type`() {
        val tabs = detailTabsFor(listOf("markdown", "readability", "ai_markdown"))
        assertNull(tabs[READER_TAB_INDEX].archiveType)
        assertNull(tabs[WEB_TAB_INDEX].archiveType)
        assertEquals(
            listOf(ArchiveType.READABILITY, ArchiveType.AI_MARKDOWN, ArchiveType.MARKDOWN),
            tabs.drop(FIRST_ARCHIVE_TAB_INDEX).map { it.archiveType },
        )
        tabs.drop(FIRST_ARCHIVE_TAB_INDEX).forEach { tab ->
            assertEquals(tab.archiveType!!.displayName, tab.label)
            assertEquals(tab.archiveType!!.icon, tab.icon)
        }
    }

    @Test
    fun `an archive ready on the server has a tab before it lands, one still being made has none`() {
        val remote = mapOf(
            "readability" to ArchiveStatus("success", "gs://x/readability"),
            "markdown" to ArchiveStatus("success", "gs://x/markdown"),
            "monolith" to ArchiveStatus("processing", null),
            "singlefile" to ArchiveStatus("success", null),
        )
        val keys = tabArchiveKeys(localKeys = listOf("markdown"), remote = remote)
        assertEquals(listOf("markdown", "readability"), keys)
        assertEquals(listOf("Reader", "Web", "Readability", "Markdown"), labels(keys))
    }

    @Test
    fun `the AI Markdown tab has its own icon, not the Markdown one`() {
        val tabs = detailTabsFor(listOf("markdown", "ai_markdown")).associateBy { it.label }
        assertNotEquals(tabs.getValue("Markdown").icon, tabs.getValue("AI Markdown").icon)
    }

    // --- The state of each archive tab ---

    private val now = 1_800_000_000_000L
    private val justSaved = now - 60_000L
    private val savedTwoDaysAgo = now - 2 * 24 * 60 * 60 * 1000L
    private val ready = ArchiveStatus("success", "gs://b/x")
    private val notReady = ArchiveStatus("failed", null)
    private val allKeys = ArchiveType.TAB_ORDER.map { it.archiveKey }

    private fun loads(
        local: Collection<String> = emptyList(),
        remote: Map<String, ArchiveStatus> = emptyMap(),
        downloads: Map<String, ArchiveDownload> = emptyMap(),
        status: String? = null,
        online: Boolean = true,
        savedAt: Long = justSaved,
        shown: Collection<String> = emptyList(),
    ) = archiveTabLoads(local, remote, downloads, status, online, savedAt, now, shown)

    @Test
    fun `a tab shown while the article is open stays, as failed, when the run did not make its kind`() {
        val tabs = loads(
            local = listOf("readability"),
            remote = mapOf("readability" to ready),
            status = "complete",
            shown = allKeys,
        )
        assertEquals(allKeys.toSet(), tabs.keys)
        assertEquals(ArchiveTabLoad.READY, tabs["readability"])
        assertEquals(allKeys.filterNot { it == "readability" }.toSet(), tabs.filterValues { it == ArchiveTabLoad.FAILED }.keys)
        // A kind still on its way keeps loading.
        assertEquals(ArchiveTabLoad.LOADING, loads(status = "processing", shown = listOf("monolith"))["monolith"])
    }

    @Test
    fun `a new save shows every archive tab as loading from the moment it is saved`() {
        assertEquals(allKeys.associateWith { ArchiveTabLoad.LOADING }, loads())
        assertEquals(allKeys.associateWith { ArchiveTabLoad.LOADING }, loads(status = "processing", savedAt = savedTwoDaysAgo))
    }

    @Test
    fun `an archive on the phone is ready, one still on its way loads or waits offline`() {
        val tabs = loads(local = listOf("readability"), status = "pending", online = false)
        assertEquals(ArchiveTabLoad.READY, tabs.getValue("readability"))
        assertEquals(ArchiveTabLoad.WAITING, tabs.getValue("markdown"))
    }

    @Test
    fun `a failed download is failed even while the run goes on`() {
        val tabs = loads(remote = mapOf("monolith" to ready), downloads = mapOf("monolith" to ArchiveDownload.FAILED), status = "processing")
        assertEquals(ArchiveTabLoad.DOWNLOAD_FAILED, tabs.getValue("monolith"))
        assertEquals(ArchiveTabLoad.LOADING, tabs.getValue("markdown"))
    }

    @Test
    fun `a run that ended partial fails the kinds it did not make, a ready one still downloads`() {
        val tabs = loads(local = listOf("readability"), remote = mapOf("readability" to ready, "monolith" to ready), status = "partial")
        assertEquals(allKeys.toSet(), tabs.keys)
        assertEquals(ArchiveTabLoad.READY, tabs.getValue("readability"))
        assertEquals(ArchiveTabLoad.LOADING, tabs.getValue("monolith"))
        assertEquals(ArchiveTabLoad.FAILED, tabs.getValue("rendered"))
    }

    @Test
    fun `a failed run of an old article shows only the kinds with an entry`() {
        val tabs = loads(remote = mapOf("markdown" to notReady), status = "failed", savedAt = savedTwoDaysAgo)
        assertEquals(mapOf("markdown" to ArchiveTabLoad.FAILED), tabs)
    }

    @Test
    fun `a complete run keeps the kinds it made, and an old article with no status expects nothing`() {
        assertEquals(
            listOf("readability", "monolith"),
            loads(local = listOf("readability"), remote = mapOf("readability" to ready, "monolith" to ready), status = "complete").keys.toList(),
        )
        assertEquals(emptyMap<String, ArchiveTabLoad>(), loads(savedAt = savedTwoDaysAgo))
        assertEquals(mapOf("markdown" to ArchiveTabLoad.READY), loads(local = listOf("markdown"), savedAt = savedTwoDaysAgo))
    }

    // --- The saved copy the Web tab offers ---

    @Test
    fun `the saved copy is SingleFile, then Monolith, then Rendered, then the text`() {
        val keys = listOf("readability", "singlefile", "monolith", "rendered")
        val tabs = detailTabsFor(keys)
        fun indexOf(label: String) = tabs.indexOfFirst { it.label == label }
        val allReady = keys.associateWith { ArchiveTabLoad.READY }

        assertEquals(indexOf("SingleFile"), savedCopyTabIndex(tabs, allReady, hasText = true))
        assertEquals(
            indexOf("Monolith"),
            savedCopyTabIndex(tabs, allReady + ("singlefile" to ArchiveTabLoad.LOADING), hasText = true),
        )
        assertEquals(
            indexOf("Rendered"),
            savedCopyTabIndex(tabs, mapOf("rendered" to ArchiveTabLoad.READY, "monolith" to ArchiveTabLoad.FAILED), hasText = true),
        )
        assertEquals(READER_TAB_INDEX, savedCopyTabIndex(tabs, mapOf("readability" to ArchiveTabLoad.READY), hasText = true))
        assertNull(savedCopyTabIndex(tabs, emptyMap(), hasText = false))
    }

    @Test
    fun `a tab that is not ready says so in its accessible name`() {
        assertEquals("Markdown", tabAccessibleName("Markdown", ArchiveTabLoad.READY))
        assertEquals("Markdown, loading", tabAccessibleName("Markdown", ArchiveTabLoad.LOADING))
        assertEquals("Markdown, waiting for connection", tabAccessibleName("Markdown", ArchiveTabLoad.WAITING))
        assertEquals("Markdown, failed", tabAccessibleName("Markdown", ArchiveTabLoad.FAILED))
    }
}
