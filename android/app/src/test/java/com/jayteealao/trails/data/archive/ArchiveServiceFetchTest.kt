package com.jayteealao.trails.data.archive

import android.app.Application
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GetTokenResult
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.di.ARCHIVE_LINKS_BASE_KEY
import com.jayteealao.trails.network.ArchiveUrlService
import io.mockk.MockKAnnotations
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Collections

/**
 * Verifies the scoped signed-link fetch path:
 *   (a) the link request hits the `/links` route of the archive links function
 *       (never the public GCS JSON API at storage.googleapis.com),
 *   (b) it carries `Authorization: Bearer <Firebase ID token>`,
 *   (c) the subsequent object GET (the signed link) carries NO Authorization
 *       header (the signed link is self-authorizing),
 *   (d) the object bytes flow back through, and
 *   (e) a key that the function refuses, leaves out or fails gives no download, and a link
 *       about to expire is asked for again alone.
 *   (f) the object GET asks for gzip itself and sends no Range, so OkHttp hands over the
 *       stored gzip body as it came.
 *
 * A short-circuiting OkHttp interceptor records every request and returns
 * canned responses, so the test is fully deterministic with no real sockets.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveServiceFetchTest {

    @MockK private lateinit var firestore: FirebaseFirestore
    @MockK private lateinit var auth: FirebaseAuth
    @MockK private lateinit var remoteConfig: FirebaseRemoteConfig
    @MockK(relaxed = true) private lateinit var localArchiveDao: LocalArchiveDao
    @MockK(relaxed = true) private lateinit var articleDao: ArticleDao
    @MockK(relaxed = true) private lateinit var application: Application

    private val recorded: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    private lateinit var service: ArchiveService

    /** The answer of the link route: its HTTP code and its body. */
    private var linksAnswer: (Request) -> Pair<Int, String> = { 200 to linksBody(readabilityLink) }

    private val readabilityLink =
        """"readability":{"url":"https://archive.example/object","expires_at":"2099-01-01T00:00:00.000Z",""" +
            """"archive_key":"readability","archive_source_key":"readability"}"""

    private fun linksBody(vararg results: String) =
        """{"item_id":"item1234","canonical_item_id":null,"results":{${results.joinToString(",")}}}"""

    private val linkRequests get() = recorded.filter { it.url.encodedPath.endsWith("/links") }

    @Before
    fun setUp() {
        MockKAnnotations.init(this)

        // Signed-in user → cached Firebase ID token.
        val user = mockk<FirebaseUser>()
        every { auth.currentUser } returns user
        val tokenResult = mockk<GetTokenResult>()
        every { tokenResult.token } returns "idtoken"
        every { user.getIdToken(false) } returns Tasks.forResult(tokenResult)

        every { remoteConfig.getString(ARCHIVE_LINKS_BASE_KEY) } returns "https://api.example/archiveLinks"

        // One client for both legs (the Retrofit link call and the object GET).
        // The interceptor records each request and answers it directly:
        //   .../links     → [linksAnswer],
        //   anything else → the archive bytes.
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                recorded += request
                val (code, bodyStr, contentType) = if (request.url.encodedPath.endsWith("/links")) {
                    val (code, body) = linksAnswer(request)
                    Triple(code, body, "application/json")
                } else {
                    Triple(200, "archive-bytes", "application/octet-stream")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Error")
                    .body(bodyStr.toResponseBody(contentType.toMediaType()))
                    .build()
            }
            .build()

        val archiveUrlService = Retrofit.Builder()
            .client(client)
            .baseUrl("https://api.example/") // nominal — @Url supplies the real per-call URL
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ArchiveUrlService::class.java)

        service = ArchiveService(
            firestore = firestore,
            auth = auth,
            okHttpClient = client,
            archiveUrlService = archiveUrlService,
            remoteConfig = remoteConfig,
            localArchiveDao = localArchiveDao,
            articleDao = articleDao,
            application = application,
            ioDispatcher = UnconfinedTestDispatcher(),
            appScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
        )
    }

    @After
    fun tearDown() {
        clearAllMocks()
        recorded.clear()
    }

    @Test
    fun `fetches via the archive links route with bearer then GETs the object with no auth header`() = runTest {
        val bytes = service.downloadArchive("item1234", "readability")

        // (d) bytes flow through
        assertNotNull(bytes)
        assertEquals("archive-bytes", String(bytes!!))
        assertEquals(2, recorded.size)

        // (a) + (b): the link request hits /archiveLinks/links with the bearer token
        val linkReq = recorded[0]
        assertEquals("/archiveLinks/links", linkReq.url.encodedPath)
        assertEquals("api.example", linkReq.url.host)
        assertEquals("Bearer idtoken", linkReq.header("Authorization"))
        // The app sends its own itemId; the server resolves the shared article id.
        assertEquals("item1234", linkReq.url.queryParameter("itemId"))
        assertEquals("readability", linkReq.url.queryParameter("archiveKeys"))

        // (c): the object GET (the signed link) carries no Authorization header
        val objectReq = recorded[1]
        assertEquals("https://archive.example/object", objectReq.url.toString())
        assertNull(objectReq.header("Authorization"))
        // (f): it asks for gzip itself and never for a range
        assertEquals("gzip", objectReq.header("Accept-Encoding"))
        assertNull(objectReq.header("Range"))
        // never the public GCS JSON API
        assertNotEquals("storage.googleapis.com", objectReq.url.host)
    }

    @Test
    fun `returns null and never calls the endpoint when not signed in`() = runTest {
        every { auth.currentUser } returns null

        val bytes = service.downloadArchive("item1234", "readability")

        assertNull(bytes)
        assertEquals(0, recorded.size)
    }

    @Test
    fun `returns null and never calls the endpoint when ID token is null`() = runTest {
        // User is non-null but getIdToken(false).await().token returns null.
        val user = mockk<FirebaseUser>()
        val tokenResult = mockk<GetTokenResult>()
        every { tokenResult.token } returns null
        every { user.getIdToken(false) } returns Tasks.forResult(tokenResult)
        every { auth.currentUser } returns user

        val bytes = service.downloadArchive("item1234", "readability")

        assertNull(bytes)
        // No HTTP requests should have been made — not to the link endpoint,
        // not to any object URL.
        assertEquals(0, recorded.size)
    }

    @Test
    fun `a key the function refuses gives null and no object GET`() = runTest {
        linksAnswer = { 200 to linksBody(""""readability":{"status":404,"error":"Archive 'readability' not available"}""") }

        assertNull(service.downloadArchive("item1234", "readability"))

        assertEquals(1, recorded.size)
        assertEquals(1, linkRequests.size)
    }

    @Test
    fun `a key missing from the results gives null`() = runTest {
        linksAnswer = { 200 to linksBody() }

        assertNull(service.downloadArchive("item1234", "readability"))

        assertEquals(1, recorded.size)
    }

    @Test
    fun `a failed link call gives null`() = runTest {
        linksAnswer = { 500 to """{"error":"internal"}""" }

        assertNull(service.downloadArchive("item1234", "readability"))

        assertEquals(1, recorded.size)
    }

    @Test
    fun `a shared link that expires within a minute is asked for again alone`() = runTest {
        val now = 1_798_574_400_000L
        service.clock = { now }
        val shared = CompletableDeferred(
            mapOf(
                "readability" to ArchiveLink("https://archive.example/old", now + 30_000),
                "markdown" to ArchiveLink("https://archive.example/markdown", now + 30_000),
            ),
        )

        val bytes = service.downloadArchive("item1234", "readability", shared)

        assertNotNull(bytes)
        assertEquals(1, linkRequests.size)
        assertEquals("readability", linkRequests[0].url.queryParameter("archiveKeys"))
        assertEquals(2, recorded.size)
        assertEquals("https://archive.example/object", recorded[1].url.toString())
    }

    @Test
    fun `a shared link that expires soon is still used when the second ask fails`() = runTest {
        val now = 1_798_574_400_000L
        service.clock = { now }
        linksAnswer = { 500 to "{}" }
        val shared = CompletableDeferred(
            mapOf("readability" to ArchiveLink("https://archive.example/old", now + 30_000)),
        )

        val bytes = service.downloadArchive("item1234", "readability", shared)

        assertNotNull(bytes)
        assertEquals(1, linkRequests.size)
        assertEquals("https://archive.example/old", recorded[1].url.toString())
    }

    @Test
    fun `a shared link that expired is not used when the second ask fails`() = runTest {
        val now = 1_798_574_400_000L
        service.clock = { now }
        linksAnswer = { 500 to "{}" }
        val shared = CompletableDeferred(
            mapOf("readability" to ArchiveLink("https://archive.example/old", now - 1_000)),
        )

        assertNull(service.downloadArchive("item1234", "readability", shared))

        assertEquals(1, recorded.size)
    }

    @Test
    fun `a shared link with time left is used with no second call`() = runTest {
        val now = 1_798_574_400_000L
        service.clock = { now }
        val shared = CompletableDeferred(
            mapOf("readability" to ArchiveLink("https://archive.example/shared", now + 10 * 60_000)),
        )

        val bytes = service.downloadArchive("item1234", "readability", shared)

        assertNotNull(bytes)
        assertEquals(0, linkRequests.size)
        assertEquals(listOf("https://archive.example/shared"), recorded.map { it.url.toString() })
    }

    @Test
    fun `a key the shared call refused is not asked for again`() = runTest {
        val shared = CompletableDeferred(mapOf("markdown" to ArchiveLink("https://archive.example/markdown", null)))

        assertNull(service.downloadArchive("item1234", "readability", shared))

        assertEquals(0, recorded.size)
    }
}
