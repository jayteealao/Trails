package com.jayteealao.trails.data.archive

import android.app.Application
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GetTokenResult
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.data.local.LocalFolders
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.network.ArchiveUrlService
import com.jayteealao.trails.network.dto.ArchiveLinkEntry
import com.jayteealao.trails.network.dto.ArchiveLinksResponse
import com.jayteealao.trails.network.dto.SignedUrlResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Each archive of an article downloads and is stored on its own: a heavy download
 * that never ends or fails does not hold back the text archive, and a failed one is
 * marked and tried again at the next sync.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveServiceSyncTest {

    @get:Rule val tmp = TemporaryFolder()

    private val dao = FakeLocalArchiveDao()
    private val text = "# A title\n\nA paragraph.".toByteArray(Charsets.UTF_8)

    private fun ready(vararg keys: String): Map<String, ArchiveStatus> =
        keys.associateWithTo(linkedMapOf()) { ArchiveStatus("success", "gs://bucket/item1/$it") }

    private fun file(key: String) = File(tmp.root, "${LocalFolders.ARCHIVES_DIR}/item1/$key.gz")

    /** Stand-in application scopes; cancelled after each test, so a download that never ends stops. */
    private val appScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        appScopes.forEach { it.cancel() }
    }

    // Not runTest's backgroundScope: advanceUntilIdle() does not run background work.
    private fun TestScope.appScope() =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).also { appScopes += it }

    /**
     * The service with no signed-in user (so its link call answers nothing) and a relaxed link
     * service; the tests stub [ArchiveService.downloadArchive]. [links] and [signedIn] give a
     * real link path: object GETs are answered with [text], with no socket.
     */
    private fun TestScope.service(
        appScope: CoroutineScope = appScope(),
        links: ArchiveUrlService = mockk(relaxed = true),
        signedIn: Boolean = false,
    ): ArchiveService {
        val application = mockk<Application>(relaxed = true)
        every { application.filesDir } returns tmp.root
        val auth = mockk<FirebaseAuth>()
        if (signedIn) {
            val user = mockk<FirebaseUser>()
            val tokenResult = mockk<GetTokenResult>()
            every { tokenResult.token } returns "idtoken"
            every { user.getIdToken(false) } returns Tasks.forResult(tokenResult)
            every { auth.currentUser } returns user
        } else {
            every { auth.currentUser } returns null
        }
        val objects = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(text.toResponseBody("text/markdown".toMediaType()))
                    .build()
            }
            .build()
        return spyk(
            ArchiveService(
                firestore = mockk<FirebaseFirestore>(relaxed = true),
                auth = auth,
                okHttpClient = objects,
                archiveUrlService = links,
                remoteConfig = mockk<FirebaseRemoteConfig>(relaxed = true),
                localArchiveDao = dao,
                articleDao = mockk<ArticleDao>(relaxed = true),
                application = application,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                appScope = appScope,
            ),
        )
    }

    private fun ArchiveService.neverEnds(vararg keys: String) {
        keys.forEach { coEvery { downloadArchive("item1", it, any()) } coAnswers { awaitCancellation() } }
    }

    private fun ArchiveService.returnsText(vararg keys: String) {
        keys.forEach { coEvery { downloadArchive("item1", it, any()) } returns text }
    }

    @Test
    fun `the text archive is stored while every heavy download is still running`() = runTest {
        val service = service()
        service.neverEnds("singlefile", "monolith", "rendered")
        service.returnsText("readability")

        service.syncArchives("item1", ready("singlefile", "monolith", "rendered", "readability"))
        advanceUntilIdle()

        assertNotNull(dao.getArchive("item1", "readability"))
        assertTrue(file("readability").exists())
        assertEquals(
            mapOf(
                "singlefile" to ArchiveDownload.DOWNLOADING,
                "monolith" to ArchiveDownload.DOWNLOADING,
                "rendered" to ArchiveDownload.DOWNLOADING,
            ),
            service.observeDownloads("item1").first(),
        )
    }

    @Test
    fun `a later sync stores the text while a heavy download from an earlier sync runs`() = runTest {
        val service = service()
        service.neverEnds("monolith")
        service.returnsText("readability")

        service.syncArchives("item1", ready("monolith"))
        advanceUntilIdle()
        service.syncArchives("item1", ready("monolith", "readability"))
        advanceUntilIdle()

        assertNotNull(dao.getArchive("item1", "readability"))
        coVerify(exactly = 1) { service.downloadArchive("item1", "monolith", any()) }
    }

    @Test
    fun `a heavy download that returns nothing is marked failed and the text stays`() = runTest {
        val service = service()
        coEvery { service.downloadArchive("item1", "monolith", any()) } returns null
        service.returnsText("readability")

        service.syncArchives("item1", ready("monolith", "readability"))
        advanceUntilIdle()

        assertNotNull(dao.getArchive("item1", "readability"))
        assertTrue(file("readability").exists())
        assertNull(dao.getArchive("item1", "monolith"))
        assertEquals(mapOf("monolith" to ArchiveDownload.FAILED), service.observeDownloads("item1").first())
    }

    @Test
    fun `a heavy download that throws is marked failed and the text stays`() = runTest {
        val service = service()
        coEvery { service.downloadArchive("item1", "monolith", any()) } throws IOException("connection reset")
        service.returnsText("readability")

        service.syncArchives("item1", ready("monolith", "readability"))
        advanceUntilIdle()

        assertNotNull(dao.getArchive("item1", "readability"))
        assertTrue(file("readability").exists())
        assertNull(dao.getArchive("item1", "monolith"))
        assertEquals(mapOf("monolith" to ArchiveDownload.FAILED), service.observeDownloads("item1").first())
    }

    @Test
    fun `a failed archive is tried again at the next sync`() = runTest {
        val service = service()
        coEvery { service.downloadArchive("item1", "monolith", any()) } returnsMany listOf(null, "<html></html>".toByteArray())
        service.returnsText("readability")

        service.syncArchives("item1", ready("monolith", "readability"))
        advanceUntilIdle()
        service.syncArchives("item1", ready("monolith", "readability"))
        advanceUntilIdle()

        assertNotNull(dao.getArchive("item1", "monolith"))
        assertEquals(emptyMap<String, ArchiveDownload>(), service.observeDownloads("item1").first())
        coVerify(exactly = 2) { service.downloadArchive("item1", "monolith", any()) }
    }

    @Test
    fun `two text archives that arrive together are both stored`() = runTest {
        val service = service()
        service.returnsText("readability", "markdown")

        service.syncArchives("item1", ready("readability", "markdown"))
        advanceUntilIdle()

        assertNotNull(dao.getArchive("item1", "readability"))
        assertNotNull(dao.getArchive("item1", "markdown"))
        assertEquals(2, dao.getArchivesForArticle("item1").size)
    }

    @Test
    fun `every text archive of an article downloads at once`() = runTest {
        val service = service()
        val gate = CompletableDeferred<Unit>()
        listOf("readability", "ai_markdown", "markdown").forEach { key ->
            coEvery { service.downloadArchive("item1", key, any()) } coAnswers { gate.await(); text }
        }

        service.syncArchives("item1", ready("readability", "ai_markdown", "markdown"))
        advanceUntilIdle()

        // All three are fetching together; none waits for a permit behind another.
        listOf("readability", "ai_markdown", "markdown").forEach { key ->
            coVerify(exactly = 1) { service.downloadArchive("item1", key, any()) }
        }
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(3, dao.getArchivesForArticle("item1").size)
    }

    @Test
    fun `a heavy archive starts once the text downloads of its article have ended`() = runTest {
        val service = service()
        val gate = CompletableDeferred<Unit>()
        coEvery { service.downloadArchive("item1", "readability", any()) } coAnswers { gate.await(); text }
        coEvery { service.downloadArchive("item1", "singlefile", any()) } returns "<html></html>".toByteArray()

        service.syncArchives("item1", ready("singlefile", "readability"))
        advanceUntilIdle()

        // The heavy archive waits, shown as downloading, while the text has the connection.
        coVerify(exactly = 0) { service.downloadArchive("item1", "singlefile", any()) }
        assertEquals(ArchiveDownload.DOWNLOADING, service.observeDownloads("item1").first()["singlefile"])

        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { service.downloadArchive("item1", "singlefile", any()) }
        assertNotNull(dao.getArchive("item1", "readability"))
        assertNotNull(dao.getArchive("item1", "singlefile"))
    }

    @Test
    fun `an archive already on disk is not downloaded again`() = runTest {
        val service = service()
        file("readability").apply { parentFile!!.mkdirs(); writeBytes(text) }
        dao.upsert(LocalArchive("item1", "readability", "archives/item1/readability.gz", 1, 1, 1))

        service.syncArchives("item1", ready("readability"))
        advanceUntilIdle()

        coVerify(exactly = 0) { service.downloadArchive(any(), any(), any()) }
    }

    @Test
    fun `stopping the app during a download marks nothing failed`() = runTest {
        val appScope = appScope()
        val service = service(appScope)
        service.neverEnds("monolith")

        service.syncArchives("item1", ready("monolith"))
        advanceUntilIdle()
        assertEquals(mapOf("monolith" to ArchiveDownload.DOWNLOADING), service.observeDownloads("item1").first())

        appScope.cancel()
        advanceUntilIdle()

        assertEquals(emptyMap<String, ArchiveDownload>(), service.observeDownloads("item1").first())
    }

    // ── One link call per sync ──────────────────────────────────────────

    /**
     * Counts the link calls and records the keys of each. [answer] gives the response for the
     * keys of a call; by default a link for each key.
     */
    private class CountingArchiveUrlService(
        private val answer: suspend (List<String>) -> ArchiveLinksResponse = { keys -> linksFor(keys) },
    ) : ArchiveUrlService {
        val calls = mutableListOf<List<String>>()

        override suspend fun getSignedUrl(url: String, bearer: String, itemId: String, archiveKey: String): SignedUrlResponse =
            error("the per-archive link endpoint is not used")

        override suspend fun getArchiveLinks(url: String, bearer: String, itemId: String, archiveKeys: String): ArchiveLinksResponse {
            val keys = archiveKeys.split(",")
            calls += keys
            return answer(keys)
        }

        companion object {
            fun linksFor(keys: List<String>, refused: Set<String> = emptySet()) = ArchiveLinksResponse(
                itemId = "item1",
                results = keys.associateWith { key ->
                    if (key in refused) {
                        ArchiveLinkEntry(status = 404, error = "Archive '$key' not available")
                    } else {
                        ArchiveLinkEntry(url = "https://archive.example/$key", archiveKey = key)
                    }
                },
            )
        }
    }

    @Test
    fun `four missing archives make one link call for all four`() = runTest {
        val links = CountingArchiveUrlService()
        val service = service(links = links, signedIn = true)

        service.syncArchives("item1", ready("readability", "markdown", "singlefile", "monolith"))
        advanceUntilIdle()

        assertEquals(1, links.calls.size)
        assertEquals(setOf("readability", "markdown", "singlefile", "monolith"), links.calls[0].toSet())
        assertEquals(4, dao.getArchivesForArticle("item1").size)
    }

    @Test
    fun `an archive that becomes ready later gets a call of its own`() = runTest {
        val links = CountingArchiveUrlService()
        val service = service(links = links, signedIn = true)

        service.syncArchives("item1", ready("readability"))
        advanceUntilIdle()
        service.syncArchives("item1", ready("readability", "ai_markdown"))
        advanceUntilIdle()

        assertEquals(listOf(listOf("readability"), listOf("ai_markdown")), links.calls)
        assertNotNull(dao.getArchive("item1", "ai_markdown"))
    }

    @Test
    fun `a sync whose archives are all downloading makes no call`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val links = CountingArchiveUrlService { keys -> gate.await(); CountingArchiveUrlService.linksFor(keys) }
        val service = service(links = links, signedIn = true)

        service.syncArchives("item1", ready("readability", "monolith"))
        advanceUntilIdle()
        service.syncArchives("item1", ready("readability", "monolith"))
        advanceUntilIdle()

        assertEquals(1, links.calls.size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, dao.getArchivesForArticle("item1").size)
    }

    @Test
    fun `a key the call refused is the only one marked failed`() = runTest {
        val links = CountingArchiveUrlService { keys -> CountingArchiveUrlService.linksFor(keys, refused = setOf("monolith")) }
        val service = service(links = links, signedIn = true)

        service.syncArchives("item1", ready("readability", "markdown", "singlefile", "monolith"))
        advanceUntilIdle()

        assertEquals(1, links.calls.size)
        assertEquals(mapOf("monolith" to ArchiveDownload.FAILED), service.observeDownloads("item1").first())
        listOf("readability", "markdown", "singlefile").forEach { key ->
            assertTrue(key, file(key).exists())
            assertNotNull(key, dao.getArchive("item1", key))
        }
        assertNull(dao.getArchive("item1", "monolith"))
    }

    @Test
    fun `a link call that throws fails every started key and leaves none waiting`() = runTest {
        val links = CountingArchiveUrlService { throw IOException("connection reset") }
        val service = service(links = links, signedIn = true)

        service.syncArchives("item1", ready("readability", "monolith"))
        advanceUntilIdle()

        assertEquals(1, links.calls.size)
        assertEquals(
            mapOf("readability" to ArchiveDownload.FAILED, "monolith" to ArchiveDownload.FAILED),
            service.observeDownloads("item1").first(),
        )
    }
}
