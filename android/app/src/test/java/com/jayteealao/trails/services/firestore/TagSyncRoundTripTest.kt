package com.jayteealao.trails.services.firestore

import android.app.Application
import androidx.paging.PagingSource
import com.jayteealao.trails.data.ArticleRepositoryImpl
import com.jayteealao.trails.data.local.database.AppDatabase
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.SyncCursor
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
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
 * full-sync restore. The first push after the upgrade creates the seeded tag list entries the
 * server lacks and keeps every entry it already holds. Real database, real backup service and
 * sync manager, Firestore faked by a map of docs; only the user-meta reads of a push are stubbed.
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
    private lateinit var tagRestorer: TagRestorer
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
        tagRestorer = TagRestorer(
            auth = fake.auth,
            articleDao = dao,
            firestoreBackupService = service,
            localDataOwner = TestLocalDataOwner.ownsEveryUid(),
            syncManager = manager,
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

    /** The time of the upgrade in the seeded-vocabulary cases. */
    private val seededAt = now - 60_000

    private fun vocabularyPath(name: String) = "users/u1/tagVocabulary/$name"

    /**
     * Room as the 11 to 12 upgrade leaves it: [names] approved and manual, stamped with
     * [seededAt] and pending a push, and the [SyncCursor.VOCABULARY_SEED] cursor at that time.
     */
    private suspend fun seedVocabularyAsTheUpgradeDoes(vararg names: String = arrayOf("rust", "kotlin", "zig")) {
        dao.upsertVocabulary(
            names.map { TagVocabularyEntry(it, TagRow.APPROVED, TagRow.MANUAL, seededAt, seededAt, pendingPush = true) }
        )
        dao.setCursor(SyncCursor(SyncCursor.VOCABULARY_SEED, seededAt))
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
        coVerify(exactly = 0) { service.restoreAllArticlesPaginated(any(), any(), any()) }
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
    fun firstPushAfterTheUpgrade_createsEverySeededEntry_asApprovedManual_withNoDescription() = runTest {
        seedVocabularyAsTheUpgradeDoes()

        assertEquals(SyncRunStatus.SUCCESS, manager.pushLocalChanges().status)

        for (name in listOf("rust", "kotlin", "zig")) {
            assertEquals(
                name,
                mapOf(
                    "name" to name, "state" to TagRow.APPROVED, "origin" to TagRow.MANUAL,
                    "createdAt" to seededAt, "updatedAt" to seededAt,
                ),
                fake.docs[vocabularyPath(name)],
            )
            assertFalse(name, fake.docs.getValue(vocabularyPath(name)).containsKey("description"))
            assertFalse(name, dao.getVocabularyEntry(name)!!.pendingPush)
        }
        assertEquals(0, dao.countPendingVocabularyAtOrBefore(seededAt))
        assertNull(dao.getCursor(SyncCursor.VOCABULARY_SEED))
    }

    @Test
    fun firstPushAfterTheUpgrade_keepsTheServersEntries_andThePhoneTakesThem() = runTest {
        seedVocabularyAsTheUpgradeDoes()
        val zig = mapOf(
            "name" to "zig", "state" to TagRow.PENDING, "origin" to TagRow.GEMINI,
            "description" to "Articles about the Zig language", "createdAt" to seededAt - 2_000, "updatedAt" to seededAt - 1_000,
        )
        val rust = mapOf(
            "name" to "rust", "state" to TagRow.APPROVED, "origin" to TagRow.MANUAL,
            "description" to "Articles about the Rust language", "createdAt" to seededAt - 9_000, "updatedAt" to seededAt - 9_000,
        )
        fake.docs[vocabularyPath("zig")] = zig
        fake.docs[vocabularyPath("rust")] = rust

        assertEquals(SyncRunStatus.SUCCESS, manager.pushLocalChanges().status)

        // The server's entries are unchanged, field for field; only the absent one was created.
        assertEquals(zig, fake.docs[vocabularyPath("zig")])
        assertEquals(rust, fake.docs[vocabularyPath("rust")])
        assertEquals(TagRow.APPROVED, fake.docs[vocabularyPath("kotlin")]?.get("state"))
        assertEquals(
            TagVocabularyEntry("zig", TagRow.PENDING, TagRow.GEMINI, seededAt - 2_000, seededAt - 1_000, pendingPush = false),
            dao.getVocabularyEntry("zig"),
        )
        assertEquals(
            TagVocabularyEntry("rust", TagRow.APPROVED, TagRow.MANUAL, seededAt - 9_000, seededAt - 9_000, pendingPush = false),
            dao.getVocabularyEntry("rust"),
        )
        assertFalse(dao.getVocabularyEntry("kotlin")!!.pendingPush)
        assertNull(dao.getCursor(SyncCursor.VOCABULARY_SEED))

        manager.pullTagChanges()

        assertEquals(TagRow.PENDING, dao.getVocabularyEntry("zig")!!.state)
        assertEquals(zig, fake.docs[vocabularyPath("zig")])
    }

    @Test
    fun anEntryChangedAfterTheUpgrade_stillMergesOverAPendingServerEntry() = runTest {
        // Approving a pending tag after the upgrade gives it a later time than the seed, so it
        // is a change of the reader, not a seeded copy: it still makes the server entry approved.
        seedVocabularyAsTheUpgradeDoes("rust")
        dao.upsertVocabulary(
            listOf(TagVocabularyEntry("zig", TagRow.APPROVED, TagRow.MANUAL, seededAt + 5_000, seededAt + 5_000, pendingPush = true))
        )
        fake.docs[vocabularyPath("zig")] = mapOf(
            "name" to "zig", "state" to TagRow.PENDING, "origin" to TagRow.GEMINI,
            "description" to "Articles about the Zig language", "createdAt" to seededAt - 2_000, "updatedAt" to seededAt - 1_000,
        )

        assertEquals(SyncRunStatus.SUCCESS, manager.pushLocalChanges().status)

        val doc = fake.docs.getValue(vocabularyPath("zig"))
        assertEquals(TagRow.APPROVED, doc["state"])
        assertEquals(seededAt + 5_000, doc["updatedAt"])
        assertEquals("Articles about the Zig language", doc["description"])
        assertFalse(dao.getVocabularyEntry("zig")!!.pendingPush)
        assertFalse(dao.getVocabularyEntry("rust")!!.pendingPush)
    }

    @Test
    fun failedSeededPush_leavesTheSeededEntriesPending_andStillSendsAChangedEntry() = runTest {
        seedVocabularyAsTheUpgradeDoes()
        dao.upsertVocabulary(
            listOf(TagVocabularyEntry("moss", TagRow.APPROVED, TagRow.MANUAL, seededAt + 5_000, seededAt + 5_000, pendingPush = true))
        )
        fake.failingTransactions = true

        assertEquals(SyncRunStatus.SUCCESS, manager.pushLocalChanges().status)

        for (name in listOf("rust", "kotlin", "zig")) {
            assertTrue(name, dao.getVocabularyEntry(name)!!.pendingPush)
            assertNull(name, fake.docs[vocabularyPath(name)])
        }
        assertEquals(seededAt, dao.getCursor(SyncCursor.VOCABULARY_SEED))
        assertEquals(TagRow.APPROVED, fake.docs[vocabularyPath("moss")]?.get("state"))
        assertFalse(dao.getVocabularyEntry("moss")!!.pendingPush)

        // The next run sends the seeded entries once the server answers again.
        fake.failingTransactions = false
        manager.pushLocalChanges()

        assertEquals(0, dao.countPendingVocabularyAtOrBefore(seededAt))
        assertNull(dao.getCursor(SyncCursor.VOCABULARY_SEED))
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

    @Test
    fun `a restore of a newer remote article keeps an unsent tag change eligible for the push`() = runTest {
        dao.upsertArticles(listOf(article))
        dao.recordPushResults(mapOf("a1" to article.timeUpdated), emptyList())
        // The reader dismissed a suggestion offline: the row waits for a push.
        dao.applyLocalTagChange(
            ArticleTags(itemId = "a1", tag = "ferns", state = TagRow.REMOVED, updatedAt = now - 500, pendingPush = true),
            vocabulary = null,
            now = now - 500,
        )
        val stampedAt = now
        val remote = article.copy(timeUpdated = now - 100, title = "Edited elsewhere")

        dao.restoreRemoteArticle(
            remote,
            stampedAt,
            listOf(ArticleTags(itemId = "a1", tag = "ferns", state = TagRow.SUGGESTED, origin = TagRow.GEMINI, updatedAt = now - 1_000)),
            ::mergeRemoteTag,
        )

        val row = dao.getTagRow("a1", "ferns")
        assertEquals(TagRow.REMOVED, row?.state)
        assertTrue(row?.pendingPush == true)
        val version = dao.getTimeUpdated("a1") ?: 0L
        val stamp = dao.getSyncState("a1")?.backedUpAt ?: Long.MAX_VALUE
        assertTrue("the article version $version must stay above its stamp $stamp", version > stamp)
    }

    @Test
    fun `a restore with no unsent tag change leaves the article stamped at its version`() = runTest {
        dao.upsertArticles(listOf(article))
        val remote = article.copy(timeUpdated = now - 100)

        dao.restoreRemoteArticle(remote, now, emptyList(), ::mergeRemoteTag)

        assertEquals(now - 100, dao.getTimeUpdated("a1"))
        assertEquals(now, dao.getSyncState("a1")?.backedUpAt)
    }

    @Test
    fun `a pulled row merged in one transaction keeps a local dismissal that is not sent yet`() = runTest {
        dao.upsertArticles(listOf(article))
        dao.applyLocalTagChange(
            ArticleTags(itemId = "a1", tag = "ferns", state = TagRow.REMOVED, updatedAt = now - 500, pendingPush = true),
            vocabulary = null,
            now = now - 500,
        )

        val taken = dao.mergeRemoteTagRows(
            listOf("a1"),
            listOf(ArticleTags(itemId = "a1", tag = "ferns", state = TagRow.SUGGESTED, origin = TagRow.GEMINI, updatedAt = now - 1_000)),
            ::mergeRemoteTag,
        )

        assertTrue(taken.isEmpty())
        assertEquals(TagRow.REMOVED, dao.getTagRow("a1", "ferns")?.state)
    }

    // ---- Full tag restore ----------------------------------------------------

    private val oldArticle = Article(
        itemId = "old",
        title = "Article old",
        url = "https://example.com/old",
        timeAdded = now - 90L * 24 * 60 * 60 * 1000,
        timeUpdated = now - 90L * 24 * 60 * 60 * 1000,
    )

    private fun oldTagPath(tag: String) = "users/u1/articles/old/tags/${TagWire.docId("old", tag)}"

    /** An article saved 90 days ago, backed up, whose tags the backfill wrote yesterday. */
    private suspend fun seedOldArticleWithBackfilledTags() {
        dao.upsertArticles(listOf(oldArticle))
        dao.recordPushResults(mapOf("old" to oldArticle.timeUpdated), emptyList())
        fake.docs[oldTagPath("garden")] = mapOf(
            "itemId" to "old", "tag" to "garden", "state" to TagRow.APPLIED, "origin" to TagRow.AUTO,
            "probability" to 0.8, "updatedAt" to now - 3_000,
        )
        fake.docs[oldTagPath("ferns")] = mapOf(
            "itemId" to "old", "tag" to "ferns", "state" to TagRow.SUGGESTED, "origin" to TagRow.AUTO,
            "probability" to 0.55, "updatedAt" to now - 2_000,
        )
        // A tag saved before tag docs carried a state, an origin or a time.
        fake.docs[oldTagPath("reading")] = mapOf("itemId" to "old", "tag" to "reading")
        fake.docs[vocabularyPath("garden")] = mapOf(
            "name" to "garden", "state" to TagRow.APPROVED, "origin" to TagRow.AUTO,
            "createdAt" to now - 9_000, "updatedAt" to now - 4_000,
        )
    }

    @Test
    fun fullTagRestore_bringsTheTagsOfOldArticles_thatTheIncrementalPullNeverReads() = runTest {
        seedOldArticleWithBackfilledTags()
        assertTrue(tagRestorer.needsFullTagRestore())

        // The article is outside the pull's 7-day window, so the pull leaves its tags behind.
        manager.pullTagChanges()
        assertNull(dao.getTagRow("old", "garden"))

        val restore = tagRestorer.restoreAllTags()

        assertTrue(restore.completed)
        assertEquals(1, restore.articles)
        assertEquals(3, restore.pulled)
        assertEquals(3, restore.taken)
        assertEquals(
            ArticleTags("old", "garden", TagRow.APPLIED, TagRow.AUTO, 0.8, now - 3_000),
            dao.getTagRow("old", "garden"),
        )
        assertEquals(TagRow.SUGGESTED, dao.getTagRow("old", "ferns")!!.state)
        // The legacy doc, which a range query on updatedAt leaves out, is read as applied and manual.
        assertEquals(ArticleTags("old", "reading", TagRow.APPLIED, TagRow.MANUAL, null, 0L), dao.getTagRow("old", "reading"))
        assertEquals(TagRow.APPROVED, dao.getVocabularyEntry("garden")!!.state)
        // Nothing is marked for a push, and the article is not touched.
        assertFalse(dao.getTagRow("old", "garden")!!.pendingPush)
        assertEquals(oldArticle.timeUpdated, dao.getArticleById("old")!!.timeUpdated)
        assertEquals(now - 2_000, dao.getCursor(FirestoreSyncManager.CURSOR_TAGS))
        assertEquals(now - 4_000, dao.getCursor(FirestoreSyncManager.CURSOR_VOCABULARY))
        assertFalse(tagRestorer.needsFullTagRestore())
    }

    @Test
    fun fullTagRestore_keepsALocalDismissalAndAnUnsentChange() = runTest {
        seedOldArticleWithBackfilledTags()
        dao.upsertTagRows(
            listOf(
                // Dismissed on this phone and sent.
                ArticleTags("old", "ferns", TagRow.REMOVED, TagRow.AUTO, 0.55, now - 2_500),
                // Removed on this phone, not sent yet.
                ArticleTags("old", "garden", TagRow.REMOVED, TagRow.AUTO, 0.8, now - 3_500, pendingPush = true),
            )
        )

        assertTrue(tagRestorer.restoreAllTags().completed)

        assertEquals(TagRow.REMOVED, dao.getTagRow("old", "ferns")!!.state)
        assertEquals(TagRow.REMOVED, dao.getTagRow("old", "garden")!!.state)
        assertTrue(dao.getTagRow("old", "garden")!!.pendingPush)
        assertEquals(TagRow.APPLIED, dao.getTagRow("old", "reading")!!.state)
    }

    @Test
    fun fullTagRestore_thatFailsARead_staysNeeded_andTheNextRunFinishes() = runTest {
        seedOldArticleWithBackfilledTags()
        fake.failingReads += "users/u1/articles/old/tags"

        val failed = tagRestorer.restoreAllTags()

        assertFalse(failed.completed)
        assertNull(dao.getTagRow("old", "garden"))
        assertTrue(tagRestorer.needsFullTagRestore())

        fake.failingReads.clear()
        assertTrue(tagRestorer.restoreAllTags().completed)
        assertEquals(TagRow.APPLIED, dao.getTagRow("old", "garden")!!.state)
        assertFalse(tagRestorer.needsFullTagRestore())
    }

    @Test
    fun fullTagRestore_thatStopsPartWay_resumesAfterThePagesItStored() = runTest {
        seedOldArticleWithBackfilledTags()
        // A full page of articles newer than "old", saved one minute apart.
        val newer = (0 until TagRestorer.TAG_RESTORE_PAGE_SIZE).map { i ->
            Article(
                itemId = "n$i",
                title = "Article n$i",
                url = "https://example.com/n$i",
                timeAdded = now - i * 60_000L,
                timeUpdated = now - i * 60_000L,
            )
        }
        dao.upsertArticles(newer)
        fake.failingReads += "users/u1/articles/old/tags"

        val stopped = tagRestorer.restoreAllTags()

        // The first page (the newer articles) is stored; the page with "old" failed.
        assertFalse(stopped.completed)
        assertEquals(TagRestorer.TAG_RESTORE_PAGE_SIZE, stopped.articles)
        assertEquals(newer.last().timeAdded, dao.getCursor(TagRestorer.CURSOR_TAGS_RESTORE_POSITION))

        // The next run starts at the stored position: a newest article's tags are not read
        // again, so a read that would now fail for it does not stop the run.
        fake.failingReads.clear()
        fake.failingReads += "users/u1/articles/n0/tags"
        val resumed = tagRestorer.restoreAllTags()

        assertTrue(resumed.completed)
        assertEquals(TagRow.APPLIED, dao.getTagRow("old", "garden")!!.state)
        assertNull(dao.getCursor(TagRestorer.CURSOR_TAGS_RESTORE_POSITION))
        assertFalse(tagRestorer.needsFullTagRestore())
    }
}
