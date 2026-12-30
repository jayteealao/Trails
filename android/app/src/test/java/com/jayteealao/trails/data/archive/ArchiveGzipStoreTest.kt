package com.jayteealao.trails.data.archive

import android.app.Application
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.data.local.LocalFolders
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.network.ArchiveUrlService
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * How an archive is stored and read back, through the app's real OkHttp client and a local
 * server that answers like the archive store:
 * - a gzip body, served with `Content-Encoding: gzip`, is stored byte for byte and unzipped only
 *   to read, with or without a `Content-Length`;
 * - a plain body is stored compressed;
 * - files that older builds wrote still read;
 * - a gzip body whose page is over the size cap is not stored, and a stored file that cannot be
 *   unzipped is deleted on read.
 * The links are given as a completed result, so no link call runs.
 */
class ArchiveGzipStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val server = GcsLikeServer()
    private val dao = FakeLocalArchiveDao()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val service: ArchiveService by lazy {
        val user = mockk<FirebaseUser>(relaxed = true)
        val auth = mockk<FirebaseAuth>()
        every { auth.currentUser } returns user
        val application = mockk<Application>(relaxed = true)
        every { application.filesDir } returns tmp.root
        ArchiveService(
            firestore = mockk<FirebaseFirestore>(relaxed = true),
            auth = auth,
            okHttpClient = OkHttpClient(),
            archiveUrlService = mockk<ArchiveUrlService>(relaxed = true),
            remoteConfig = mockk<FirebaseRemoteConfig>(relaxed = true),
            localArchiveDao = dao,
            articleDao = mockk<ArticleDao>(relaxed = true),
            application = application,
            ioDispatcher = Dispatchers.Unconfined,
            appScope = appScope,
        )
    }

    @After
    fun tearDown() {
        appScope.cancel()
        server.close()
    }

    private val html = "<!DOCTYPE html><html><body>" + "<p>A saved page, kept as the store sent it.</p>\n".repeat(400) +
        "</body></html>"
    private val markdown = "# A title\n\n" + "A paragraph of the readable text.\n\n".repeat(300)

    private fun linkTo(key: String) = CompletableDeferred(mapOf(key to ArchiveLink("${server.baseUrl}/obj/$key", null)))

    private fun archiveFile(type: ArchiveType) = File(tmp.root, "${LocalFolders.ARCHIVES_DIR}/item1/${type.localFilename}")

    private fun objectRequests(key: String) = server.requests.filter { it.path == "/obj/$key" }

    private suspend fun store(type: ArchiveType) =
        service.downloadAndStoreArchive("item1", type, linkTo(type.archiveKey))

    @Test
    fun `a gzip response is stored byte for byte and reads as the same html`() = runTest {
        val gz = gzip(html.toByteArray())
        server.putGzip("singlefile", gz)

        assertNotNull(store(ArchiveType.SINGLEFILE))

        assertStoredAsSent(gz)
    }

    @Test
    fun `a gzip response with no content length is stored the same`() = runTest {
        server.sendContentLength = false
        val gz = gzip(html.toByteArray())
        server.putGzip("singlefile", gz)

        assertNotNull(store(ArchiveType.SINGLEFILE))

        assertStoredAsSent(gz)
    }

    private suspend fun assertStoredAsSent(gz: ByteArray) {
        assertArrayEquals(gz, archiveFile(ArchiveType.SINGLEFILE).readBytes())
        val request = objectRequests("singlefile").single()
        assertEquals("gzip", request.headers["accept-encoding"])
        assertNull(request.headers["range"])
        assertEquals(html, service.readArchiveText("item1", ArchiveType.SINGLEFILE))
        val row = dao.getArchive("item1", "singlefile")!!
        assertEquals(gz.size.toLong(), row.compressedSizeBytes)
        assertEquals(html.toByteArray().size.toLong(), row.originalSizeBytes)
    }

    @Test
    fun `a plain response is stored compressed and reads back`() = runTest {
        server.putPlain("readability", markdown.toByteArray())

        assertNotNull(store(ArchiveType.READABILITY))

        val stored = archiveFile(ArchiveType.READABILITY).readBytes()
        assertTrue(stored.size >= 2 && stored[0] == 0x1f.toByte() && stored[1] == 0x8b.toByte())
        assertFalse(stored.contentEquals(markdown.toByteArray()))
        assertEquals(markdown, service.readArchiveText("item1", ArchiveType.READABILITY))
    }

    @Test
    fun `files written by older builds still read`() = runTest {
        // The plain-body path of older builds compressed the page with GZIPOutputStream.
        archiveFile(ArchiveType.READABILITY).apply { parentFile!!.mkdirs() }.writeBytes(gzip(markdown.toByteArray()))
        // The gzip-body path stored the store's own gzip encoding as it came.
        archiveFile(ArchiveType.SINGLEFILE).writeBytes(gzip(html.toByteArray(), Deflater.BEST_COMPRESSION))

        assertEquals(markdown, service.readArchiveText("item1", ArchiveType.READABILITY))
        assertEquals(html, service.readArchiveText("item1", ArchiveType.SINGLEFILE))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `a gzip body over the size cap is not stored`() = runTest {
        val sixtyMb = 60L * 1024 * 1024
        val body = ByteArray(20).also {
            it[0] = 0x1f
            it[1] = 0x8b.toByte()
            for (i in 0 until 4) it[16 + i] = (sixtyMb shr (8 * i)).toByte()
        }
        server.putGzip("singlefile", body)

        assertNull(store(ArchiveType.SINGLEFILE))

        assertFalse(archiveFile(ArchiveType.SINGLEFILE).exists())
        assertNull(dao.getArchive("item1", "singlefile"))
    }

    @Test
    fun `a stored file that cannot be inflated is deleted with its row and reads as null`() = runTest {
        val file = archiveFile(ArchiveType.SINGLEFILE).apply { parentFile!!.mkdirs() }
        file.writeBytes(byteArrayOf(0x1f, 0x8b.toByte()) + "not a gzip stream at all".toByteArray())
        dao.upsert(
            LocalArchive(
                itemId = "item1",
                archiveKey = "singlefile",
                localPath = file.absolutePath,
                compressedSizeBytes = file.length(),
                originalSizeBytes = 0L,
                downloadedAt = 0L,
            ),
        )
        dao.upsert(
            LocalArchive(
                itemId = "item1",
                archiveKey = "readability",
                localPath = "/kept",
                compressedSizeBytes = 1L,
                originalSizeBytes = 1L,
                downloadedAt = 0L,
            ),
        )

        assertNull(service.readArchiveText("item1", ArchiveType.SINGLEFILE))

        assertFalse(file.exists())
        assertNull(dao.getArchive("item1", "singlefile"))
        assertNotNull(dao.getArchive("item1", "readability"))
    }

    @Test
    fun `after a corrupt read a fresh download stores the archive again`() = runTest {
        val file = archiveFile(ArchiveType.SINGLEFILE).apply { parentFile!!.mkdirs() }
        file.writeBytes(byteArrayOf(0x1f, 0x8b.toByte()) + "not a gzip stream at all".toByteArray())
        assertNull(service.readArchiveText("item1", ArchiveType.SINGLEFILE))
        assertNull(dao.getArchive("item1", "singlefile"))

        server.putGzip("singlefile", gzip(html.toByteArray()))
        assertNotNull(store(ArchiveType.SINGLEFILE))

        assertNotNull(dao.getArchive("item1", "singlefile"))
        assertEquals(html, service.readArchiveText("item1", ArchiveType.SINGLEFILE))
    }

    // ── Properties, over 50 seeded inputs from 0 bytes to 256 KB, text and random bytes ──

    private fun inputs(): List<ByteArray> {
        val random = Random(7)
        return List(50) { n ->
            val size = if (n == 0) 0 else random.nextInt(0, 256 * 1024 + 1)
            if (n % 2 == 0) {
                ByteArray(size) { ('a'.code + random.nextInt(27)).let { c -> if (c > 'z'.code) ' '.code else c }.toByte() }
            } else {
                random.nextBytes(size)
            }
        }
    }

    @Test
    fun `property - a gzip body is stored as sent, reads back, and its trailer gives the page size`() = runTest {
        inputs().forEachIndexed { n, p ->
            val gz = gzip(p)
            server.putGzip("singlefile", gz)

            assertNotNull("input $n", store(ArchiveType.SINGLEFILE))

            assertArrayEquals("input $n", gz, archiveFile(ArchiveType.SINGLEFILE).readBytes())
            assertEquals("input $n", String(p, Charsets.UTF_8), service.readArchiveText("item1", ArchiveType.SINGLEFILE))
            assertEquals("input $n", p.size.toLong(), dao.getArchive("item1", "singlefile")!!.originalSizeBytes)
        }
    }

    @Test
    fun `property - a plain body is stored compressed and unzips to itself`() = runTest {
        inputs().forEachIndexed { n, input ->
            // A plain body that began with the gzip magic would be taken for gzip.
            val p = input.copyOf().also { if (it.size >= 2 && it[0] == 0x1f.toByte() && it[1] == 0x8b.toByte()) it[0] = 0 }
            server.putPlain("readability", p)

            assertNotNull("input $n", store(ArchiveType.READABILITY))

            val unzipped = GZIPInputStream(ByteArrayInputStream(archiveFile(ArchiveType.READABILITY).readBytes()))
                .use { it.readBytes() }
            assertArrayEquals("input $n", p, unzipped)
        }
    }

    private companion object {
        fun gzip(bytes: ByteArray, level: Int = Deflater.DEFAULT_COMPRESSION): ByteArray =
            ByteArrayOutputStream().also { out ->
                object : GZIPOutputStream(out) {
                    init {
                        def.setLevel(level)
                    }
                }.use { it.write(bytes) }
            }.toByteArray()
    }
}
