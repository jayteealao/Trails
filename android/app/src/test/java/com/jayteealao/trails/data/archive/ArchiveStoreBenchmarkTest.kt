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
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * CPU time of storing and reading back one 5 MB archive page, through a real OkHttp client and
 * a local server that answers like the archive store, which keeps the page gzip-compressed.
 *
 * Every coroutine runs on the test thread (unconfined), and OkHttp's `execute()` runs on the
 * caller, so the thread's CPU time holds the transfer read, any unzip and zip, the file write
 * and the read back; the server works on its own thread and is not counted. The link is given
 * as an already completed result, so no link call runs. Prints one line for the report:
 * `archive store+read cpu: bytes=.. gzipBytes=.. medianCpuMs=.. p95CpuMs=.. medianWallMs=.. runs=15`.
 */
class ArchiveStoreBenchmarkTest {

    @get:Rule val tmp = TemporaryFolder()

    private val server = GcsLikeServer()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        appScope.cancel()
        server.close()
    }

    @Test
    fun `store and read cpu of a 5 MB page`() {
        val page = syntheticPage()
        val gz = gzip(page.toByteArray(Charsets.UTF_8))
        server.putGzip("singlefile", gz)
        val service = service()
        val link = ArchiveLink("${server.baseUrl}/obj/singlefile", null)

        val cpuMs = mutableListOf<Double>()
        val wallMs = mutableListOf<Double>()
        repeat(WARM_UP_RUNS + MEASURED_RUNS) { run ->
            val shared = CompletableDeferred(mapOf("singlefile" to link))
            val text = runBlocking {
                val cpuStart = threadCpuNanos()
                val wallStart = System.nanoTime()
                service.downloadAndStoreArchive("item1", ArchiveType.SINGLEFILE, shared)
                val read = service.readArchiveText("item1", ArchiveType.SINGLEFILE)
                if (run >= WARM_UP_RUNS) {
                    cpuMs += (threadCpuNanos() - cpuStart) / 1e6
                    wallMs += (System.nanoTime() - wallStart) / 1e6
                }
                read
            }
            assertEquals(page, text)
        }

        // The numbers are of the stored-as-sent path: the file is the gzip body the server sent.
        assertArrayEquals(gz, File(tmp.root, "${LocalFolders.ARCHIVES_DIR}/item1/singlefile.gz").readBytes())

        val medianCpu = percentile(cpuMs, 0.5)
        println(
            "archive store+read cpu: bytes=${page.length} gzipBytes=${gz.size} " +
                "medianCpuMs=${"%.1f".format(medianCpu)} p95CpuMs=${"%.1f".format(percentile(cpuMs, 0.95))} " +
                "medianWallMs=${"%.1f".format(percentile(wallMs, 0.5))} runs=$MEASURED_RUNS",
        )
        assertTrue(medianCpu > 0)
    }

    private fun service(): ArchiveService {
        val user = mockk<FirebaseUser>(relaxed = true)
        val auth = mockk<FirebaseAuth>()
        every { auth.currentUser } returns user
        val application = mockk<Application>(relaxed = true)
        every { application.filesDir } returns tmp.root
        return ArchiveService(
            firestore = mockk<FirebaseFirestore>(relaxed = true),
            auth = auth,
            okHttpClient = OkHttpClient(),
            archiveUrlService = mockk<ArchiveUrlService>(relaxed = true),
            remoteConfig = mockk<FirebaseRemoteConfig>(relaxed = true),
            localArchiveDao = FakeLocalArchiveDao(),
            articleDao = mockk<ArticleDao>(relaxed = true),
            application = application,
            ioDispatcher = Dispatchers.Unconfined,
            appScope = appScope,
        )
    }

    private companion object {
        const val PAGE_BYTES = 5_000_000
        const val WARM_UP_RUNS = 3
        const val MEASURED_RUNS = 15

        /**
         * 5 000 000 bytes of ASCII HTML: seeded words of a fixed 2 000-word vocabulary in `<p>`
         * blocks, so gzip shrinks it about as much as a real page.
         */
        fun syntheticPage(): String {
            val random = Random(42)
            val vocabulary = List(2_000) {
                String(CharArray(random.nextInt(2, 11)) { 'a' + random.nextInt(26) })
            }
            val html = StringBuilder(PAGE_BYTES + 1_000)
            html.append("<!DOCTYPE html><html><head><title>Benchmark page</title></head><body>")
            while (html.length < PAGE_BYTES) {
                html.append("<p>")
                repeat(random.nextInt(20, 120)) { i ->
                    if (i > 0) html.append(' ')
                    html.append(vocabulary[random.nextInt(vocabulary.size)])
                }
                html.append(".</p>\n")
            }
            return html.setLength(PAGE_BYTES).let { html.toString() }
        }

        fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

        fun percentile(values: List<Double>, p: Double): Double {
            val sorted = values.sorted()
            return sorted[((sorted.size - 1) * p).toInt()]
        }

        /**
         * CPU time of the current thread, from the host JVM's thread bean. Read by reflection:
         * the unit-test compile sees the Android API, which has no `java.lang.management`.
         */
        fun threadCpuNanos(): Long {
            val bean = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getThreadMXBean").invoke(null)
            return Class.forName("java.lang.management.ThreadMXBean")
                .getMethod("getCurrentThreadCpuTime").invoke(bean) as Long
        }
    }
}
