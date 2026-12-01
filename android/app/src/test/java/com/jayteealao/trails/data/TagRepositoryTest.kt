package com.jayteealao.trails.data

import android.app.Application
import com.jayteealao.trails.data.local.database.AppDatabase
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.network.ArticleTags
import com.jayteealao.trails.services.firestore.FirestoreBackupService
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import com.jayteealao.trails.services.firestore.SyncRunStatus
import com.jayteealao.trails.services.firestore.TagWire
import com.jayteealao.trails.testing.JvmRoomDatabase
import com.jayteealao.trails.testing.MapBackedFirestore
import com.jayteealao.trails.testing.TestLocalDataOwner
import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The reader's tag actions: approving a suggestion applies it and approves its proposed
 * vocabulary tag, dismissing it writes a tombstone, undo puts back the state before, and adding
 * a tag over a tombstone applies it as the reader's own. Each change is pending a push, raises
 * the article version, and reaches Firestore with the next push. Real database, real sync
 * manager and backup service over a map-backed Firestore.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class TagRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ArticleDao
    private lateinit var fake: MapBackedFirestore
    private lateinit var manager: FirestoreSyncManager
    private lateinit var repository: ArticleRepositoryImpl

    private val article = Article(
        itemId = "a1",
        title = "Article a1",
        url = "https://example.com/a1",
        timeAdded = 2_000,
        timeUpdated = 2_000,
    )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = JvmRoomDatabase.create(context)
        dao = db.articleDao()
        fake = MapBackedFirestore()
        val service = spyk(FirestoreBackupService(fake.firestore, fake.auth))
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

    private fun tagDoc(tag: String) = fake.docs["users/u1/articles/a1/tags/${TagWire.docId("a1", tag)}"]
    private fun vocabularyDoc(name: String) = fake.docs["users/u1/tagVocabulary/$name"]

    /** a1 backed up, with the backend's suggestions ferns (a proposed tag) and moss. */
    private suspend fun seed() {
        dao.upsertArticles(listOf(article))
        dao.recordPushResults(mapOf("a1" to article.timeUpdated), emptyList())
        dao.upsertTagRows(
            listOf(
                ArticleTags("a1", "ferns", TagRow.SUGGESTED, TagRow.GEMINI, 0.6, 1_000),
                ArticleTags("a1", "moss", TagRow.SUGGESTED, TagRow.GEMINI, 0.5, 1_000),
            )
        )
        dao.upsertVocabulary(listOf(TagVocabularyEntry("ferns", TagRow.PENDING, TagRow.GEMINI, 500, 1_000)))
    }

    private suspend fun version() = dao.getArticleById("a1")!!.timeUpdated

    private suspend fun push() = assertEquals(SyncRunStatus.SUCCESS, manager.pushLocalChanges().status)

    @Test
    fun approveSuggestion_appliesIt_approvesTheProposedTag_andPushesBoth() = runTest {
        seed()
        val before = version()

        val change = repository.approveSuggestion("a1", "ferns")

        assertNotNull(change)
        val row = dao.getTagRow("a1", "ferns")!!
        assertEquals(TagRow.APPLIED, row.state)
        assertEquals(TagRow.GEMINI, row.origin)
        assertTrue(row.pendingPush)
        val entry = dao.getVocabularyEntry("ferns")!!
        assertEquals(TagRow.APPROVED, entry.state)
        assertTrue(entry.pendingPush)
        assertTrue(version() > before)

        push()

        assertEquals(TagRow.APPLIED, tagDoc("ferns")!!["state"])
        assertEquals(TagRow.APPROVED, vocabularyDoc("ferns")!!["state"])
        assertFalse("description" in vocabularyDoc("ferns")!!)
        assertFalse(dao.getTagRow("a1", "ferns")!!.pendingPush)
        assertFalse(dao.getVocabularyEntry("ferns")!!.pendingPush)
    }

    @Test
    fun undoOfAnApprove_putsTheSuggestionAndTheProposedTagBack() = runTest {
        seed()
        val change = repository.approveSuggestion("a1", "ferns")!!
        push()
        val before = version()

        repository.undo(change)

        assertEquals(TagRow.SUGGESTED, dao.getTagRow("a1", "ferns")!!.state)
        assertEquals(TagRow.PENDING, dao.getVocabularyEntry("ferns")!!.state)
        assertTrue(version() > before)

        push()

        assertEquals(TagRow.SUGGESTED, tagDoc("ferns")!!["state"])
        assertEquals(TagRow.PENDING, vocabularyDoc("ferns")!!["state"])
    }

    @Test
    fun dismissSuggestion_writesATombstone_andUndoPutsTheSuggestionBack() = runTest {
        seed()
        val before = version()

        val change = repository.dismissSuggestion("a1", "moss")!!

        assertEquals(TagRow.REMOVED, dao.getTagRow("a1", "moss")!!.state)
        assertTrue(version() > before)
        push()
        assertEquals(TagRow.REMOVED, tagDoc("moss")!!["state"])

        repository.undo(change)
        push()

        assertEquals(TagRow.SUGGESTED, dao.getTagRow("a1", "moss")!!.state)
        assertEquals(TagRow.SUGGESTED, tagDoc("moss")!!["state"])
    }

    @Test
    fun approveOrDismiss_ofATagThatIsNotASuggestion_changesNothing() = runTest {
        seed()

        assertNull(repository.approveSuggestion("a1", "nope"))
        assertNull(repository.dismissSuggestion("a1", "nope"))
        assertEquals(article.timeUpdated, version())
    }

    @Test
    fun addTag_ofAnExcludedTag_appliesIt_andLeavesTheTagExcluded() = runTest {
        seed()
        dao.upsertVocabulary(listOf(TagVocabularyEntry("later", TagRow.EXCLUDED, TagRow.MANUAL, 500, 1_000)))

        repository.addTag("a1", "later")

        assertEquals(TagRow.APPLIED, dao.getTagRow("a1", "later")!!.state)
        val entry = dao.getVocabularyEntry("later")!!
        assertEquals(TagRow.EXCLUDED, entry.state)
        assertFalse(entry.pendingPush)

        push()

        assertEquals(TagRow.APPLIED, tagDoc("later")!!["state"])
        assertNull(vocabularyDoc("later"))
    }

    @Test
    fun addTag_overATombstone_appliesItAsTheReadersOwn() = runTest {
        seed()
        repository.dismissSuggestion("a1", "moss")
        val before = version()

        repository.addTag("a1", "moss")

        val row = dao.getTagRow("a1", "moss")!!
        assertEquals(TagRow.APPLIED, row.state)
        assertEquals(TagRow.MANUAL, row.origin)
        assertTrue(row.pendingPush)
        assertTrue(version() > before)
        assertEquals(TagRow.APPROVED, dao.getVocabularyEntry("moss")!!.state)

        push()

        assertEquals(TagRow.APPLIED, tagDoc("moss")!!["state"])
        assertEquals(TagRow.MANUAL, tagDoc("moss")!!["origin"])
    }

    @Test
    fun removeTag_writesATombstone_keepingOriginAndScore() = runTest {
        seed()
        repository.approveSuggestion("a1", "ferns")

        repository.removeTag("a1", "ferns")

        val row = dao.getTagRow("a1", "ferns")!!
        assertEquals(TagRow.REMOVED, row.state)
        assertEquals(TagRow.GEMINI, row.origin)
        assertEquals(0.6, row.probability!!, 0.0)
        assertTrue(row.pendingPush)
    }
}
