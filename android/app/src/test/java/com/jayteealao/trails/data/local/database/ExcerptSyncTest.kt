package com.jayteealao.trails.data.local.database

import android.app.Application
import com.jayteealao.trails.testing.JvmRoomDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A generated excerpt reaches the backup: storing it raises the article version, never
 * backwards, so the stamp of the version pushed before no longer matches and the next push
 * sends the article with its excerpt. Runs on a real in-memory database on the bundled
 * SQLite engine.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class ExcerptSyncTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ArticleDao

    @Before
    fun setUp() {
        db = JvmRoomDatabase.create(RuntimeEnvironment.getApplication())
        dao = db.articleDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun article(itemId: String, timeUpdated: Long) = Article(
        itemId = itemId,
        title = "Article $itemId",
        url = "https://example.com/$itemId",
        timeAdded = 500,
        timeUpdated = timeUpdated,
        excerpt = "",
    )

    @Test
    fun updateExcerpt_storesTheExcerptAndRaisesTheVersion() = runTest {
        dao.upsertArticles(listOf(article("a", timeUpdated = 1_000)))
        assertEquals(1, dao.markBackedUpIfUnchanged("a", 1_000))

        dao.updateExcerpt("a", "A summary", now = 500)

        assertEquals("A summary", dao.getArticleById("a")!!.excerpt)
        // A clock behind the stored version still moves it forward.
        assertEquals(1_001L, dao.getTimeUpdated("a"))
        // The version pushed before no longer stamps, so the next push sends the excerpt.
        assertEquals(0, dao.markBackedUpIfUnchanged("a", 1_000))
    }

    @Test
    fun updateExcerpt_takesTheCurrentTimeWhenItIsLater() = runTest {
        dao.upsertArticles(listOf(article("a", timeUpdated = 1_000)))

        dao.updateExcerpt("a", "B", now = 5_000)

        assertEquals("B", dao.getArticleById("a")!!.excerpt)
        assertEquals(5_000L, dao.getTimeUpdated("a"))
    }

    @Test
    fun updateExcerpt_ofAnUnknownArticle_changesNothing() = runTest {
        dao.upsertArticles(listOf(article("a", timeUpdated = 1_000)))

        dao.updateExcerpt("missing", "C", now = 5_000)

        assertNull(dao.getArticleById("missing"))
        assertEquals("", dao.getArticleById("a")!!.excerpt)
        assertEquals(1_000L, dao.getTimeUpdated("a"))
    }
}
