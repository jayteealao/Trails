package com.jayteealao.trails.services.firestore

import android.app.Application
import androidx.paging.PagingSource
import com.jayteealao.trails.data.ArticleRepositoryImpl
import com.jayteealao.trails.data.local.database.AppDatabase
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.network.ArticleTags
import com.jayteealao.trails.testing.JvmRoomDatabase
import com.jayteealao.trails.testing.MapBackedFirestore
import com.jayteealao.trails.testing.TestLocalDataOwner
import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.spyk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Tags written by the backend reach the phone by the incremental pull, and a tag the reader
 * removed or a suggestion the reader dismissed stays removed through a pull, a push and a
 * full-sync restore. Real database, real backup service and sync manager, Firestore faked
 * by a map of docs; only the user-meta reads of a push are stubbed.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class TagSyncRoundTripTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ArticleDao
    private lateinit var fake: MapBackedFirestore
    private lateinit var service: FirestoreBackupService
    private lateinit var manager: FirestoreSyncManager
    private lateinit var repository: ArticleRepositoryImpl

    private val now = System.currentTimeMillis()
    private val article = Article(
        itemId = "a1",
        title = "Article a1",
        url = "https://example.com/a1",
        timeAdded = now - 60 * 60 * 1000,
        timeUpdated = now - 60 * 60 * 1000,
    )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = JvmRoomDatabase.create(context)
        dao = db.articleDao()
        fake = MapBackedFirestore()
        service = spyk(FirestoreBackupService(fake.firestore, fake.auth))
        coEvery { service.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 1L))
        coEvery { service.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        manager = FirestoreSyncManager(
            context = context,
            firestore = fake.firestore,
            auth = fake.auth,
            articleDao = dao,
            firestoreBackupService = service,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            localDataOwner = TestLocalDataOwner.ownsEveryUid(),
        )
        repository = ArticleRepositoryImpl(
            context = context,
            articleDao = dao,
            firestoreSyncManager = manager,
            coroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            summaryScheduler = mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun tagPath(tag: String) = "users/u1/articles/a1/tags/${TagWire.docId("a1", tag)}"

    private fun backendWrites(tag: String, state: String, origin: String, probability: Double?, updatedAt: Long) {
        fake.docs[tagPath(tag)] = mapOf(
            "itemId" to "a1", "tag" to tag, "state" to state, "origin" to origin,
            "probability" to probability, "updatedAt" to updatedAt,
        )
    }

    /** a1 stored and backed up, with an auto tag and a suggestion written by the backend. */
    private suspend fun seedBackedUpArticleWithBackendTags() {
        dao.upsertArticles(listOf(article))
        dao.recordPushResults(mapOf("a1" to article.timeUpdated), emptyList())
        backendWrites("garden", TagRow.APPLIED, TagRow.AUTO, 0.82, now - 2_000)
        backendWrites("ferns", TagRow.SUGGESTED, TagRow.GEMINI, 0.6, now - 1_000)
    }

    private suspend fun listItem(): ArticleItem {
        val page = dao.getArticlesWithTags().load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 10, placeholdersEnabled = false)
        ) as PagingSource.LoadResult.Page
        return page.data.single { it.itemId == "a1" }
    }

    @Test
    fun pull_storesBackendTagsAndSuggestions_withoutAFullSyncOrAPush() = runTest {
        seedBackedUpArticleWithBackendTags()

        val first = manager.pullTagChanges()

        assertTrue(first.completed)
        assertEquals(2, first.pulled)
        assertEquals(1, first.applied)
        assertEquals(1, first.suggested)
        assertEquals(
            ArticleTags("a1", "garden", TagRow.APPLIED, TagRow.AUTO, 0.82, now - 2_000),
            dao.getTagRow("a1", "garden"),
        )
        assertEquals(
            ArticleTags("a1", "ferns", TagRow.SUGGESTED, TagRow.GEMINI, 0.6, now - 1_000),
            dao.getTagRow("a1", "ferns"),
        )
        coVerify(exactly = 0) { service.getUserMetaSnapshot() }
        coVerify(exactly = 0) { service.restoreAllArticlesPaginated(any(), any()) }
        assertEquals(article.timeUpdated, dao.getArticleById("a1")!!.timeUpdated)
        assertEquals(article.timeUpdated, dao.getSyncState("a1")!!.backedUpAt)
        assertEquals(now - 1_000, dao.getCursor(FirestoreSyncManager.CURSOR_TAGS))
        assertEquals(listOf("garden"), listItem().tags)
        assertEquals(listOf("ferns"), listItem().suggestedTags)

        val second = manager.pullTagChanges()

        assertTrue(second.completed)
        assertEquals(0, second.applied + second.suggested + second.tombstones)
        assertEquals(now - 1_000, second.cursorMs)
    }

    @Test
    fun removedTagAndDismissedSuggestion_stayRemovedThroughPullPushAndRestore() = runTest {
        seedBackedUpArticleWithBackendTags()
        manager.pullTagChanges()

        repository.removeTag("a1", "garden")
        repository.dismissSuggestion("a1", "ferns")
        assertEquals(SyncRunStatus.SUCCESS, manager.pushLocalChanges().status)

        // The tombstones reached Firestore; the backend's origin and score stay on the doc.
        for ((tag, origin, probability) in listOf(Triple("garden", "auto", 0.82), Triple("ferns", "gemini", 0.6))) {
            val doc = fake.docs.getValue(tagPath(tag))
            assertEquals(tag, TagRow.REMOVED, doc["state"])
            assertEquals(tag, origin, doc["origin"])
            assertEquals(tag, probability, doc["probability"])
        }
        assertFalse(dao.getTagRow("a1", "garden")!!.pendingPush)

        manager.pullTagChanges()
        manager.pushLocalChanges()
        // The full-sync restore of the article reads its tag docs and merges them.
        assertEquals(0, manager.applyRemoteArticles(listOf(dao.getArticleById("a1")!!)))

        assertEquals(TagRow.REMOVED, dao.getTagRow("a1", "garden")!!.state)
        assertEquals(TagRow.REMOVED, dao.getTagRow("a1", "ferns")!!.state)
        assertEquals(emptyList<String>(), listItem().tags)
        assertEquals(emptyList<String>(), listItem().suggestedTags)
    }

    @Test
    fun tombstone_holdsAgainstASurvivingAppliedDocFromBeforeTheRemoval() = runTest {
        // A removal that only deleted the local row would bring this doc back on the next
        // pull or restore; the tombstone keeps it out.
        dao.upsertArticles(listOf(article))
        dao.recordPushResults(mapOf("a1" to article.timeUpdated), emptyList())
        backendWrites("moss", TagRow.APPLIED, TagRow.AUTO, 0.7, now - 5_000)
        dao.upsertTagRows(listOf(ArticleTags("a1", "moss", TagRow.REMOVED, TagRow.AUTO, 0.7, now - 1_000)))

        manager.pullTagChanges()
        manager.applyRemoteArticles(listOf(article))

        assertEquals(TagRow.REMOVED, dao.getTagRow("a1", "moss")!!.state)
        assertEquals(emptyList<String>(), listItem().tags)
    }

    @Test
    fun unsentLocalRemoval_winsOverANewerBackendWrite_andTheNextPushSendsIt() = runTest {
        seedBackedUpArticleWithBackendTags()
        manager.pullTagChanges()
        repository.removeTag("a1", "garden")
        // The backend writes the tag again after the removal, before the phone pushed it.
        backendWrites("garden", TagRow.APPLIED, TagRow.AUTO, 0.9, now + 60_000)

        val pull = manager.pullTagChanges()

        assertEquals(1, pull.keptLocalRemoval)
        assertEquals(TagRow.REMOVED, dao.getTagRow("a1", "garden")!!.state)

        manager.pushLocalChanges()

        assertEquals(TagRow.REMOVED, fake.docs.getValue(tagPath("garden"))["state"])
    }

    @Test
    fun failedTagRead_storesNothing_andKeepsTheCursor() = runTest {
        seedBackedUpArticleWithBackendTags()
        fake.failingReads += "users/u1/articles/a1/tags"

        val pull = manager.pullTagChanges()

        assertFalse(pull.completed)
        assertNull(dao.getTagRow("a1", "garden"))
        assertNull(dao.getTagRow("a1", "ferns"))
        assertNull(dao.getCursor(FirestoreSyncManager.CURSOR_TAGS))
    }

    @Test
    fun failedVocabularyRead_stillStoresTheTags_andKeepsOnlyTheVocabularyCursor() = runTest {
        // Rules from before the vocabulary existed deny its read; the tags must still arrive.
        seedBackedUpArticleWithBackendTags()
        fake.failingReads += "users/u1/tagVocabulary"

        val pull = manager.pullTagChanges()

        assertTrue(pull.completed)
        assertEquals(2, pull.pulled)
        assertEquals(TagRow.APPLIED, dao.getTagRow("a1", "garden")?.state)
        assertEquals(TagRow.SUGGESTED, dao.getTagRow("a1", "ferns")?.state)
        assertEquals(now - 1_000, dao.getCursor(FirestoreSyncManager.CURSOR_TAGS))
        assertNull(dao.getCursor(FirestoreSyncManager.CURSOR_VOCABULARY))
    }
}
