package com.jayteealao.trails.sync.workers

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.ArticleRepositoryImpl
import com.jayteealao.trails.data.local.database.AppDatabase
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.services.gemini.GeminiClient
import com.jayteealao.trails.services.gemini.GeminiClient.ArticleSummaryRequest
import com.jayteealao.trails.services.gemini.GeminiClient.ArticleSummaryResult
import com.jayteealao.trails.testing.JvmRoomDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The background summary job of one article: it calls the summary once and stores the answer
 * as the excerpt with a raised version; a failed or empty answer retries, and the last attempt
 * gives up with the article unchanged; an article that needs no summary costs no call; and an
 * excerpt that arrives during the call is kept. Runs over a real in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class ArticleSummaryWorkerTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var dao: ArticleDao
    private lateinit var repository: ArticleRepository
    private val gemini = mockk<GeminiClient>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        db = JvmRoomDatabase.create(context)
        dao = db.articleDao()
        repository = ArticleRepositoryImpl(
            context = context,
            articleDao = dao,
            firestoreSyncManager = mockk(relaxed = true),
            coroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            summaryScheduler = mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun store(article: Article) = dao.upsertArticles(listOf(article))

    private fun article(
        excerpt: String? = "",
        url: String? = URL,
        deletedAt: Long? = null,
    ) = Article(
        itemId = ID,
        title = TITLE,
        url = url,
        givenUrl = url,
        timeAdded = 500,
        timeUpdated = 1_000,
        excerpt = excerpt,
        deletedAt = deletedAt,
    )

    private suspend fun run(attempt: Int = 0, itemId: String? = ID): ListenableWorker.Result {
        val builder = TestListenableWorkerBuilder<ArticleSummaryWorker>(context).setRunAttemptCount(attempt)
        if (itemId != null) builder.setInputData(workDataOf(ArticleSummaryWorker.KEY_ITEM_ID to itemId))
        val worker = builder.build()
        worker.geminiClient = gemini
        worker.articleRepository = repository
        return worker.doWork()
    }

    @Test
    fun anArticleWithNoExcerpt_getsOneCall_andTheSummaryIsStoredWithARaisedVersion() = runTest {
        store(article())
        coEvery { gemini.fetchArticleSummary(any()) } returns ArticleSummaryResult.Success("  A summary. ")

        assertEquals(ListenableWorker.Result.success(), run())

        coVerify(exactly = 1) { gemini.fetchArticleSummary(ArticleSummaryRequest(ID, TITLE, URL)) }
        assertEquals("A summary.", dao.getArticleById(ID)!!.excerpt)
        assertTrue(dao.getTimeUpdated(ID)!! > 1_000)
    }

    @Test
    fun aFailedCall_retriesUntilTheLastAttempt_thenGivesUp_andTheArticleIsUnchanged() = runTest {
        store(article())
        coEvery { gemini.fetchArticleSummary(any()) } returns ArticleSummaryResult.Error("credits depleted")
        val last = ArticleSummaryWorker.MAX_SUMMARY_ATTEMPTS - 1

        for (attempt in 0 until last) {
            assertEquals("attempt $attempt", ListenableWorker.Result.retry(), run(attempt))
        }
        assertEquals(ListenableWorker.Result.failure(), run(last))

        coVerify(exactly = ArticleSummaryWorker.MAX_SUMMARY_ATTEMPTS) { gemini.fetchArticleSummary(any()) }
        assertEquals("", dao.getArticleById(ID)!!.excerpt)
        assertEquals(1_000L, dao.getTimeUpdated(ID))
    }

    @Test
    fun aBlankAnswer_retries() = runTest {
        store(article())
        coEvery { gemini.fetchArticleSummary(any()) } returns ArticleSummaryResult.Success("   ")

        assertEquals(ListenableWorker.Result.retry(), run())
        assertEquals("", dao.getArticleById(ID)!!.excerpt)
    }

    @Test
    fun aRepositoryThatThrows_retries() = runTest {
        val broken = mockk<ArticleRepository>()
        coEvery { broken.getArticleById(any()) } throws IllegalStateException("database closed")
        repository = broken

        assertEquals(ListenableWorker.Result.retry(), run())
        coVerify(exactly = 0) { gemini.fetchArticleSummary(any()) }
    }

    @Test
    fun anArticleThatNeedsNoSummary_endsWithNoCall() = runTest {
        val cases = mapOf(
            "has an excerpt" to article(excerpt = "The page's description"),
            "deleted" to article(deletedAt = 2_000),
            "no address" to article(url = null),
            "a signed link" to article(url = "https://example.com/doc?token=abc"),
            "a private host" to article(url = "http://192.168.1.4/notes"),
            "not http" to article(url = "file:///sdcard/a.html"),
        )
        for ((name, case) in cases) {
            store(case)
            assertEquals(name, ListenableWorker.Result.success(), run())
        }
        assertEquals("unknown id", ListenableWorker.Result.success(), run(itemId = "unknown"))

        coVerify(exactly = 0) { gemini.fetchArticleSummary(any()) }
    }

    @Test
    fun onlyPublicHttpAddressesWithNoCredential_areSummarizable() {
        assertTrue(isSummarizableUrl("https://example.com/post?id=4"))
        assertTrue(isSummarizableUrl("http://news.example.org/a"))
        listOf(
            "https://user:pw@example.com/a",
            "https://example.com/a?Signature=x",
            "https://example.com/a?X-Amz-Signature=x",
            "http://localhost:8080/a",
            "http://intranet/a",
            "http://10.0.0.2/a",
            "http://printer.local/a",
            "ftp://example.com/a",
        ).forEach { assertFalse(it, isSummarizableUrl(it)) }
    }

    @Test
    fun aMissingArticleId_fails() = runTest {
        assertEquals(ListenableWorker.Result.failure(), run(itemId = null))
        coVerify(exactly = 0) { gemini.fetchArticleSummary(any()) }
    }

    @Test
    fun anExcerptThatArrivesDuringTheCall_isKept() = runTest {
        store(article())
        coEvery { gemini.fetchArticleSummary(any()) } coAnswers {
            dao.updateExcerpt(ID, "The page's description", 2_000)
            ArticleSummaryResult.Success("A summary.")
        }

        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals("The page's description", dao.getArticleById(ID)!!.excerpt)
        assertEquals(2_000L, dao.getTimeUpdated(ID))
    }

    private companion object {
        const val ID = "a"
        const val TITLE = "Example Domain"
        const val URL = "https://example.com/"
    }
}
