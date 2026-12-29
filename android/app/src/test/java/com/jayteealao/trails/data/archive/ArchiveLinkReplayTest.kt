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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * Replays the archive downloads of one article opening against a recorded network, with a
 * real Retrofit, Gson and OkHttp stack, and counts the link calls the app makes for it.
 *
 * The network answers by path: the per-archive link route, the batch link route (a link for
 * each requested key, or the refusal in [refused]), and every other request as a gzip
 * Markdown page, the way the archive store serves it. The service's clock is [NOW_MS].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveLinkReplayTest {

    @get:Rule val tmp = TemporaryFolder()

    private val dao = FakeLocalArchiveDao()
    private val recorded = mutableListOf<Request>()

    /** Keys the batch route refuses, with the per-key body it answers for each. */
    private val refused = mutableMapOf<String, String>()

    private val appScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        appScopes.forEach { it.cancel() }
    }

    private val linkCalls: Int
        get() = recorded.count { it.isLinkCall() }

    private fun Request.isLinkCall() =
        url.encodedPath.endsWith("/app/signed-url") || url.encodedPath.endsWith("/links")

    private fun ready(vararg keys: String): Map<String, ArchiveStatus> =
        keys.associateWithTo(linkedMapOf()) { ArchiveStatus("success", "gs://bucket/item1/$it") }

    private val page: ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write("# A title\n\nA paragraph.".toByteArray()) }
    }.toByteArray()

    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))

    private fun linksBody(itemId: String, keys: List<String>): String {
        val results = keys.joinToString(",") { key ->
            val entry = refused[key]
                ?: """{"url":"https://archive.example/$key","expires_at":"${iso(NOW_MS + LINK_LIFETIME_MS)}",""" +
                """"archive_key":"$key","archive_source_key":"$key"}"""
            "\"$key\":$entry"
        }
        return """{"item_id":"$itemId","canonical_item_id":null,"results":{$results}}"""
    }

    private fun respond(request: Request): Response {
        recorded += request
        val path = request.url.encodedPath
        val (body, type) = when {
            path.endsWith("/app/signed-url") -> {
                val key = request.url.queryParameter("archiveKey")
                """{"url":"https://archive.example/$key"}""".toByteArray() to "application/json"
            }
            path.endsWith("/links") -> {
                val keys = request.url.queryParameter("archiveKeys").orEmpty().split(",")
                linksBody(request.url.queryParameter("itemId").orEmpty(), keys).toByteArray() to "application/json"
            }
            else -> page to "application/octet-stream"
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody(type.toMediaType()))
            .build()
    }

    private fun TestScope.service(): ArchiveService {
        val user = mockk<FirebaseUser>()
        val tokenResult = mockk<GetTokenResult>()
        every { tokenResult.token } returns "idtoken"
        every { user.getIdToken(false) } returns Tasks.forResult(tokenResult)
        val auth = mockk<FirebaseAuth>()
        every { auth.currentUser } returns user

        val remoteConfig = mockk<FirebaseRemoteConfig>()
        every { remoteConfig.getString(any()) } returns "https://api.example"

        val application = mockk<Application>(relaxed = true)
        every { application.filesDir } returns tmp.root

        // Calls run on the calling thread, so a suspended link call resumes inside the test
        // scheduler and advanceUntilIdle() sees the whole sync through.
        val client = OkHttpClient.Builder()
            .dispatcher(Dispatcher(DirectExecutorService()))
            .addInterceptor { chain -> respond(chain.request()) }
            .build()
        val archiveUrlService = Retrofit.Builder()
            .client(client)
            .baseUrl("https://api.example/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ArchiveUrlService::class.java)

        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            .also { appScopes += it }
        return ArchiveService(
            firestore = mockk<FirebaseFirestore>(relaxed = true),
            auth = auth,
            okHttpClient = client,
            archiveUrlService = archiveUrlService,
            remoteConfig = remoteConfig,
            localArchiveDao = dao,
            articleDao = mockk<ArticleDao>(relaxed = true),
            application = application,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            appScope = appScope,
        ).also { it.clock = { NOW_MS } }
    }

    private val objectGets: Int
        get() = recorded.count { !it.isLinkCall() }

    private fun storedFiles(): List<String> =
        File(tmp.root, "${LocalFolders.ARCHIVES_DIR}/item1").list()?.sorted().orEmpty()

    @Test
    fun `link calls for an article with four missing archives`() = runTest {
        val service = service()

        service.syncArchives("item1", ready("readability", "markdown", "singlefile", "monolith"))
        advanceUntilIdle()

        val calls = linkCalls
        println("link calls per article: archives=4 calls=$calls")
        assertEquals(1, calls)
    }

    @Test
    fun `every signable key downloads and is stored`() = runTest {
        val service = service()

        service.syncArchives("item1", ready("readability", "markdown", "singlefile", "monolith"))
        advanceUntilIdle()

        assertEquals(1, linkCalls)
        assertEquals(4, objectGets)
        assertEquals(
            listOf("markdown.gz", "monolith.gz", "readability.gz", "singlefile.gz"),
            storedFiles(),
        )
        assertEquals(4, dao.getArchivesForArticle("item1").size)
        assertEquals(emptyMap<String, ArchiveDownload>(), service.observeDownloads("item1").first())
    }

    @Test
    fun `one refused key fails alone`() = runTest {
        refused["monolith"] = """{"status":404,"error":"Archive 'monolith' not available"}"""
        val service = service()

        service.syncArchives("item1", ready("readability", "markdown", "singlefile", "monolith"))
        advanceUntilIdle()

        assertEquals(1, linkCalls)
        assertEquals(3, objectGets)
        assertEquals(listOf("markdown.gz", "readability.gz", "singlefile.gz"), storedFiles())
        assertEquals(mapOf("monolith" to ArchiveDownload.FAILED), service.observeDownloads("item1").first())
    }

    /** Runs each task on the thread that submits it. */
    private class DirectExecutorService : AbstractExecutorService() {
        @Volatile private var shutdown = false
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() { shutdown = true }
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf<Runnable>().also { shutdown = true }
        override fun isShutdown() = shutdown
        override fun isTerminated() = shutdown
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private companion object {
        /** The test clock: 2026-12-29T20:00:00Z. */
        const val NOW_MS = 1_798_574_400_000L
        const val LINK_LIFETIME_MS = 15L * 60 * 1000
    }
}
