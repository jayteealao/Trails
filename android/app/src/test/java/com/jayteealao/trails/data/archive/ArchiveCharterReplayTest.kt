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
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * Replays the opening of one article with three archives against a local server that answers
 * like the archive links function and the archive store, through the app's real Retrofit, Gson
 * and OkHttp stack over real sockets: one link call for all the archives, each archive stored
 * as the gzip body the store sent, and each page read back unzipped.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveCharterReplayTest {

    @get:Rule val tmp = TemporaryFolder()

    private val server = GcsLikeServer()
    private val dao = FakeLocalArchiveDao()
    private val appScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        appScopes.forEach { it.cancel() }
        server.close()
    }

    private val markdown = "# A title\n\n" + "A paragraph of the readable text.\n\n".repeat(200)
    private val html = "<!DOCTYPE html><html><body>" + "<p>The saved page.</p>\n".repeat(500) + "</body></html>"

    private val pages = mapOf(
        "readability" to markdown,
        "markdown" to "$markdown\nThe markdown copy.",
        "singlefile" to html,
    )
    private val served: Map<String, ByteArray> = pages.mapValues { (_, page) -> gzip(page.toByteArray()) }

    private fun ready(vararg keys: String): Map<String, ArchiveStatus> =
        keys.associateWithTo(linkedMapOf()) { ArchiveStatus("success", "gs://bucket/item1/$it") }

    private fun TestScope.service(): ArchiveService {
        val user = mockk<FirebaseUser>()
        val tokenResult = mockk<GetTokenResult>()
        every { tokenResult.token } returns "idtoken"
        every { user.getIdToken(false) } returns Tasks.forResult(tokenResult)
        val auth = mockk<FirebaseAuth>()
        every { auth.currentUser } returns user

        val remoteConfig = mockk<FirebaseRemoteConfig>()
        every { remoteConfig.getString(any()) } returns server.baseUrl

        val application = mockk<Application>(relaxed = true)
        every { application.filesDir } returns tmp.root

        // Calls run on the calling thread, so a suspended link call resumes inside the test
        // scheduler and advanceUntilIdle() sees the whole sync through.
        val client = OkHttpClient.Builder()
            .dispatcher(Dispatcher(DirectExecutorService()))
            .build()
        val archiveUrlService = Retrofit.Builder()
            .client(client)
            .baseUrl("${server.baseUrl}/")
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

    private fun storedFile(key: String) = File(tmp.root, "${LocalFolders.ARCHIVES_DIR}/item1/$key.gz")

    @Test
    fun `opening an article stores each archive as sent and shows its page`() = runTest {
        served.forEach { (key, gz) -> server.putGzip(key, gz) }
        val service = service()

        service.syncArchives("item1", ready("readability", "markdown", "singlefile"))
        advanceUntilIdle()

        // Step 1: one link call for all three archives.
        val linkCalls = server.requests.filter { it.path.startsWith("/links?") }
        assertEquals(1, linkCalls.size)
        val askedKeys = URLDecoder.decode(linkCalls.single().path.substringAfter("archiveKeys="), "UTF-8")
            .substringBefore('&').split(',').toSet()
        assertEquals(setOf("readability", "markdown", "singlefile"), askedKeys)

        // Step 3: each object asked for gzip, and each file is the gzip body as sent.
        val objectRequests = server.requests.filter { it.path.startsWith("/obj/") }
        assertEquals(3, objectRequests.size)
        objectRequests.forEach { assertEquals(it.path, "gzip", it.headers["accept-encoding"]) }
        val storedAsSent = served.count { (key, gz) -> storedFile(key).readBytes().contentEquals(gz) }
        served.forEach { (key, gz) -> assertArrayEquals(key, gz, storedFile(key).readBytes()) }

        // Step 4: each page reads back unzipped, the HTML page for the web copy.
        assertEquals(markdown, service.readArchiveText("item1", ArchiveType.READABILITY))
        assertEquals(pages["markdown"], service.readArchiveText("item1", ArchiveType.MARKDOWN))
        assertEquals(html, service.readArchiveText("item1", ArchiveType.SINGLEFILE))
        assertEquals(emptyMap<String, ArchiveDownload>(), service.observeDownloads("item1").first())

        println("charter replay: linkCalls=${linkCalls.size} storedAsSent=$storedAsSent/3")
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

        fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
    }
}
