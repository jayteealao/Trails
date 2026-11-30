package com.jayteealao.trails.data

import android.app.Application
import com.jayteealao.trails.data.local.database.AppDatabase
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.sync.workers.ArticleSummaryScheduler
import com.jayteealao.trails.testing.JvmRoomDatabase
import io.mockk.mockk
import io.mockk.verify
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
 * A summary is asked for only for a live article with an address and no excerpt, and a stored
 * summary never replaces an excerpt. Runs over a real in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class SummaryRequestTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ArticleDao
    private lateinit var repository: ArticleRepository
    private val scheduler = mockk<ArticleSummaryScheduler>(relaxed = true)

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = JvmRoomDatabase.create(context)
        dao = db.articleDao()
        repository = ArticleRepositoryImpl(
            context = context,
            articleDao = dao,
            firestoreSyncManager = mockk(relaxed = true),
            coroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            summaryScheduler = scheduler,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun store(excerpt: String? = "", url: String? = "https://example.com/", deletedAt: Long? = null) =
        dao.upsertArticles(
            listOf(
                Article(
                    itemId = "a",
                    title = "Example Domain",
                    url = url,
                    givenUrl = url,
                    timeAdded = 500,
                    timeUpdated = 1_000,
                    excerpt = excerpt,
                    deletedAt = deletedAt,
                ),
            ),
        )

    @Test
    fun anArticleWithAnExcerpt_asksForNoSummary() = runTest {
        store(excerpt = "The page's description")

        assertFalse(repository.requestSummaryIfMissing("a"))
        verify(exactly = 0) { scheduler.request(any()) }
    }

    @Test
    fun anArticleWithABlankExcerptAndAnAddress_asksOnce() = runTest {
        store(excerpt = "   ")

        assertTrue(repository.requestSummaryIfMissing("a"))
        verify(exactly = 1) { scheduler.request("a") }
    }

    @Test
    fun anArticleWithNoAddress_aDeletedArticle_andAnUnknownId_askForNoSummary() = runTest {
        store(url = null)
        assertFalse("no address", repository.requestSummaryIfMissing("a"))

        store(deletedAt = 2_000)
        assertFalse("deleted", repository.requestSummaryIfMissing("a"))

        assertFalse("unknown id", repository.requestSummaryIfMissing("unknown"))
        verify(exactly = 0) { scheduler.request(any()) }
    }

    @Test
    fun aSummaryOverAnEmptyExcerpt_isStored_andRaisesTheVersion() = runTest {
        store(excerpt = "")

        assertTrue(repository.storeSummary("a", "A summary."))
        assertEquals("A summary.", dao.getArticleById("a")!!.excerpt)
        assertTrue(dao.getTimeUpdated("a")!! > 1_000)
    }

    @Test
    fun aSummaryOverAnExcerpt_isNotStored_andTheVersionStays() = runTest {
        store(excerpt = "The page's description")

        assertFalse(repository.storeSummary("a", "A summary."))
        assertEquals("The page's description", dao.getArticleById("a")!!.excerpt)
        assertEquals(1_000L, dao.getTimeUpdated("a"))
    }

    @Test
    fun theConditionalWrite_fillsANullExcerpt() = runTest {
        store(excerpt = null)

        assertEquals(1, dao.updateExcerptIfBlank("a", "A summary.", now = 500))
        assertEquals("A summary.", dao.getArticleById("a")!!.excerpt)
        assertEquals(1_001L, dao.getTimeUpdated("a"))
    }
}
