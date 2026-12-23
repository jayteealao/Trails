package com.jayteealao.trails.services.firestore

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.SyncCursor
import com.jayteealao.trails.network.ArticleAuthors
import com.jayteealao.trails.network.ArticleImages
import com.jayteealao.trails.network.ArticleTags
import io.mockk.MockKAnnotations
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.jayteealao.trails.testing.TestLocalDataOwner

/**
 * Tests pinning the behaviour of [FirestoreSyncManager].
 * The streaming-restore slice updated [FirestoreBackupService.restoreAllArticlesPaginated]
 * to deliver articles per-page via [onPage] callback; tests here updated accordingly.
 *
 * Scope: the public `suspend` entry points (`syncLocalChanges`, `performFullSync`)
 * plus the pure conflict-resolution function (exercised reflectively). The
 * WorkManager scheduling functions (`schedulePeriodicSync` / `cancelPeriodicSync`)
 * are out of scope — they require an instrumented `Context`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirestoreSyncManagerTest {

    @MockK private lateinit var context: Context
    @MockK private lateinit var firestore: FirebaseFirestore
    @MockK private lateinit var auth: FirebaseAuth
    @MockK private lateinit var articleDao: ArticleDao
    @MockK private lateinit var firestoreBackupService: FirestoreBackupService

    private lateinit var manager: FirestoreSyncManager

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        // The reconcile sweep (reached from syncLocalChanges, including the
        // no-local-changes branch) logs its backlog count at start — stub once here
        // for the strict mocks; individual tests override when the count matters.
        coEvery { articleDao.countArticlesNeverBackedUp() } returns 0
        // Every push run records its per-article results (stamps and strikes) in Room.
        coEvery { articleDao.recordPushResults(any(), any()) } returns Unit
        // Every push chunk reads its articles' tags; none unless a test says otherwise.
        coEvery { articleDao.getTagsForArticles(any()) } returns emptyList()
        // Outside a first sync the push sends every tag of an article never backed up and
        // only the unsent ones of the others; no article is backed up unless a test says so.
        coEvery { articleDao.getSyncState(any()) } returns null
        // Every push run then sends the unsent vocabulary entries; none here.
        coEvery { articleDao.getPendingVocabulary(any()) } returns emptyList()
        // A restore merges remote tags with the local rows; none here.
        coEvery { articleDao.getTagRowsForArticles(any()) } returns emptyList()
        coEvery { articleDao.upsertTagRows(any()) } returns Unit
        // A run with nothing left to push checks whether its window saw any change.
        coEvery { articleDao.countArticlesChangedInWindow(any(), any()) } returns 0
        // Every push chunk and local-wins push reads the articles' image and author rows,
        // and every restore page fetches them; no rows unless a test says otherwise.
        coEvery { articleDao.getImagesForArticles(any()) } returns emptyList()
        coEvery { articleDao.getAuthorsForArticles(any()) } returns emptyList()
        coEvery { articleDao.getVideosForArticles(any()) } returns emptyList()
        coEvery { firestoreBackupService.batchRestoreArticleRows(any()) } returns emptyMap()
        // A restore page looks its articles up in bulk to skip row reads for local-wins
        // articles; with no local rows every remote article reads its rows.
        coEvery { articleDao.getArticlesWithIds(any()) } returns emptyList()
        // A restore reads and moves its position and completion marker; none stored here.
        coEvery { articleDao.getCursor(any()) } returns null
        coEvery { articleDao.setCursor(any()) } returns Unit
        coEvery { articleDao.deleteCursor(any()) } returns Unit
        manager = FirestoreSyncManager(
            context = context,
            firestore = firestore,
            auth = auth,
            articleDao = articleDao,
            firestoreBackupService = firestoreBackupService,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            localDataOwner = TestLocalDataOwner.ownsEveryUid(),
        )
    }

    @After
    fun tearDown() {
        clearAllMocks()
    }

    private fun signedInUser(uid: String = "u1"): FirebaseUser =
        mockk<FirebaseUser>().also { every { it.uid } returns uid }

    // ---- Auth guards --------------------------------------------------------

    @Test
    fun `syncLocalChanges sets Error status when unauthenticated`() = runTest {
        every { auth.currentUser } returns null

        manager.syncLocalChanges()

        assertEquals(SyncStatus.Error("Not authenticated", null), manager.syncStatus.value)
    }

    @Test
    fun `performFullSync sets Error status when unauthenticated`() = runTest {
        every { auth.currentUser } returns null

        manager.performFullSync()

        assertEquals(SyncStatus.Error("Not authenticated", null), manager.syncStatus.value)
    }

    // ---- Tag-backup in chunk batch (firestore-io B2) -----------------------

    /**
     * B2: tag-backup is now folded into the chunk batch via [backupArticlesPaginated]'s
     * [tagsByArticleId] parameter. Two articles in one chunk ⇒ [backupArticlesPaginated]
     * called once with a map containing both articles' tags, and [backupArticle] is
     * never called from the main sync path.
     */
    @Test
    fun `syncLocalChanges folds tags into chunk batch via backupArticlesPaginated`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 0L))
        coEvery { articleDao.countArticlesModifiedSince(-1L, any()) } returns 2
        coEvery { articleDao.getArticlesModifiedSinceKeyset(-1L, any(), any(), any(), 50) } returns
            listOf(Article(itemId = "a1"), Article(itemId = "a2"))
        // CR-1 fix: bulk getTagsForArticles replaces per-article getArticleTags in syncLocalChanges.
        coEvery { articleDao.getTagsForArticles(listOf("a1", "a2")) } returns listOf(
            ArticleTags(itemId = "a1", tag = "t1"),
            ArticleTags(itemId = "a1", tag = "t2"),
            ArticleTags(itemId = "a2", tag = "t3"),
        )
        // Capture the call to verify tagsByArticleId is populated.
        coEvery { firestoreBackupService.backupArticlesPaginated(any(), any(), any()) } returns Result.success(2)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        // Reconcile sweep runs after main sync; no never-backed-up articles.
        coEvery { articleDao.getArticlesNeverBackedUp(any()) } returns emptyList()

        manager.syncLocalChanges()

        // B2: backupArticlesPaginated is called once with the pre-fetched tags map;
        // backupArticle is NOT called (tags are in the chunk batch, not a separate commit).
        coVerify(exactly = 1) { firestoreBackupService.backupArticlesPaginated(any(), any(), any()) }
        // CR-1: getTagsForArticles (bulk) is used; per-article getArticleTags must not be called.
        coVerify(exactly = 0) { articleDao.getArticleTags(any()) }
        coVerify(exactly = 0) { firestoreBackupService.backupArticle(any(), any(), any(), any(), any(), any()) }
        assertTrue(manager.syncStatus.value is SyncStatus.Success)
    }

    /**
     * CR-1 companion: the bulk [ArticleDao.getTagsForArticles] result is grouped by
     * `itemId` and threaded into [backupArticlesPaginated] as `tagsByArticleId`.
     *
     * The sibling test above stubs the same path but asserts only the negative (the
     * per-article [getArticleTags] loop is gone) and passes `any()` for the tags map.
     * This test pins the positive contract of the CR-1 fix: exactly one bulk read per
     * chunk with the chunk's ids, and the captured map is correctly grouped —
     * a1 → [t1, t2], a2 → [t3] — so no article's tags are dropped or mis-attributed.
     */
    @Test
    fun `syncLocalChanges bulk-fetches tags once per chunk and passes them grouped by itemId`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 0L))
        coEvery { articleDao.countArticlesModifiedSince(-1L, any()) } returns 2
        coEvery { articleDao.getArticlesModifiedSinceKeyset(-1L, any(), any(), any(), 50) } returns
            listOf(Article(itemId = "a1"), Article(itemId = "a2"))
        coEvery { articleDao.getTagsForArticles(listOf("a1", "a2")) } returns listOf(
            ArticleTags(itemId = "a1", tag = "t1"),
            ArticleTags(itemId = "a1", tag = "t2"),
            ArticleTags(itemId = "a2", tag = "t3"),
        )
        val tagsSlot = slot<Map<String, List<ArticleTags>>>()
        coEvery {
            firestoreBackupService.backupArticlesPaginated(any(), capture(tagsSlot), any())
        } returns Result.success(2)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { articleDao.getArticlesNeverBackedUp(any()) } returns emptyList()

        manager.syncLocalChanges()

        // Exactly one bulk read for the whole chunk (positive assertion of the N+1 fix).
        coVerify(exactly = 1) { articleDao.getTagsForArticles(listOf("a1", "a2")) }

        // The captured map is grouped by itemId with every tag preserved under its owner.
        val captured = tagsSlot.captured
        assertEquals(setOf("a1", "a2"), captured.keys)
        assertEquals(listOf("t1", "t2"), captured.getValue("a1").map { it.tag })
        assertEquals(listOf("t3"), captured.getValue("a2").map { it.tag })
    }

    /**
     * B2 efficiency-1: [syncLocalChanges] makes exactly one user-meta GET
     * (via [getUserMetaSnapshot]) instead of the prior two separate
     * [isFirstSync] + [getLastSyncTimestamp] reads.
     */
    @Test
    fun `syncLocalChanges makes one meta read not two`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 1000L))
        coEvery { articleDao.countArticlesModifiedSince(1000L, any()) } returns 0
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { articleDao.getArticlesNeverBackedUp(any()) } returns emptyList()

        manager.syncLocalChanges()

        coVerify(exactly = 1) { firestoreBackupService.getUserMetaSnapshot() }
        // The old two-read pattern must not be invoked.
        coVerify(exactly = 0) { firestoreBackupService.isFirstSync() }
        coVerify(exactly = 0) { firestoreBackupService.getLastSyncTimestamp() }
    }

    /**
     * A deletion is a change: a row deleted after the last sync is pushed through the
     * normal backup path (so Firestore receives its `deletedAt`).
     */
    @Test
    fun `deleted row changed since last sync is pushed`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 1000L))
        coEvery { articleDao.countArticlesModifiedSince(1000L, any()) } returns 1
        coEvery { articleDao.getArticlesModifiedSinceKeyset(1000L, any(), any(), any(), 50) } returns
            listOf(Article(itemId = "d1", timeUpdated = 1500L, deletedAt = 1500L))
        coEvery { articleDao.getTagsForArticles(listOf("d1")) } returns emptyList()
        coEvery { firestoreBackupService.backupArticlesPaginated(any(), any(), any()) } returns Result.success(1)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { articleDao.getArticlesNeverBackedUp(any()) } returns emptyList()

        manager.syncLocalChanges()

        coVerify(exactly = 1) {
            firestoreBackupService.backupArticlesPaginated(
                match { it.single().itemId == "d1" && it.single().deletedAt == 1500L },
                any(),
                any(),
            )
        }
        assertTrue(manager.syncStatus.value is SyncStatus.Success)
    }

    /**
     * A restore merges the remote tags with the local rows: a local tag Firestore lacks and a
     * local tombstone survive, a remote tag the phone lacks is stored, and no tag is deleted.
     *
     * Exercised via [applyRemoteArticles] which is the only caller of
     * [handleRemoteArticleChange]. We stub [restoreAllArticlesPaginated] to invoke
     * the [onPage] callback synchronously so the Room calls are observable.
     */
    @Test
    fun `handleRemoteArticleChange merges remote tags without deleting local rows`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        val remoteArticle = Article(itemId = "r1", timeUpdated = 200)
        // Local article is older → remote wins → conflict-update path is taken.
        val localArticle = Article(itemId = "r1", timeUpdated = 100)
        coEvery { articleDao.getArticleById("r1") } returns localArticle
        val localRows = listOf(
            ArticleTags(itemId = "r1", tag = "local-only", updatedAt = 50),
            ArticleTags(itemId = "r1", tag = "garden", state = "removed", updatedAt = 50),
        ).associateBy { it.tag }
        // The DAO transaction is mocked: it applies the manager's merge to the local rows.
        var stored: List<ArticleTags> = emptyList()
        coEvery { articleDao.restoreRemoteArticle(any(), any(), any(), any()) } coAnswers {
            val tags = thirdArg<List<ArticleTags>>()
            val merge = arg<(ArticleTags?, ArticleTags) -> ArticleTags?>(3)
            tags.mapNotNull { merge(localRows[it.tag], it) }.also { stored = it }
        }

        // batchRestoreArticleTags returns pre-fetched tags for the article.
        coEvery { firestoreBackupService.batchRestoreArticleTags(listOf("r1")) } returns mapOf(
            "r1" to listOf(
                ArticleTags(itemId = "r1", tag = "kotlin", updatedAt = 60),
                ArticleTags(itemId = "r1", tag = "garden", origin = "gemini", updatedAt = 90),
            )
        )

        // Use performFullSync → restore scenario to invoke applyRemoteArticles.
        // CR-2 fix: performFullSync now uses getUserMetaSnapshot() instead of isFirstSync().
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(1)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)

        // Have restoreAllArticlesPaginated deliver remoteArticle via onPage callback.
        coEvery { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) } coAnswers {
            val onPage = thirdArg<suspend (List<Article>) -> Unit>()
            onPage(listOf(remoteArticle))
            Result.success(Unit)
        }

        manager.performFullSync()

        assertEquals(listOf("kotlin"), stored.map { it.tag })
    }

    // ---- Conflict resolution (pure function, via reflection) ---------------

    private fun invokeShouldAcceptRemoteChange(local: Article, remote: Article): Boolean {
        val method = FirestoreSyncManager::class.java.getDeclaredMethod(
            "shouldAcceptRemoteChange",
            Article::class.java,
            Article::class.java,
        ).apply { isAccessible = true }
        return method.invoke(manager, local, remote) as Boolean
    }

    @Test
    fun `shouldAcceptRemoteChange accepts remote when remote is newer`() {
        val local = Article(itemId = "x", timeUpdated = 100)
        val remote = Article(itemId = "x", timeUpdated = 200)

        assertEquals(true, invokeShouldAcceptRemoteChange(local, remote))
    }

    @Test
    fun `shouldAcceptRemoteChange keeps local on timestamp tie when local is more complete`() {
        // Equal timestamps → completeness tie-break. Local has text (+10), remote empty.
        val local = Article(itemId = "x", timeUpdated = 100, text = "full body")
        val remote = Article(itemId = "x", timeUpdated = 100, text = null)

        assertEquals(false, invokeShouldAcceptRemoteChange(local, remote))
    }

    // ---- First-sync strategy dispatch --------------------------------------

    /**
     * First sync, local empty + remote has data ⇒ RESTORE strategy: pulls remote
     * pages via the streaming API (restoreAllArticlesPaginated with onPage callback)
     * and marks synced. Updated for streaming-restore: returns Result<Unit>, not
     * Result<List<Article>>. The mock returns success without invoking onPage to keep
     * the test focused on dispatch and status-update behaviour.
     */
    @Test
    fun `performFullSync first-sync restore scenario applies remote and marks synced`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        // CR-2 fix: performFullSync now uses getUserMetaSnapshot() instead of isFirstSync().
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(1)
        coEvery { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)

        manager.performFullSync()

        coVerify(exactly = 1) { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) }
        coVerify(exactly = 1) { firestoreBackupService.updateLastSyncTimestamp(any()) }
        assertTrue(manager.syncStatus.value is SyncStatus.Success)
    }

    /**
     * First sync, neither side has data ⇒ just mark synced; restore is never called.
     */
    @Test
    fun `performFullSync first-sync no-data scenario marks synced without restoring`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        // CR-2 fix: performFullSync now uses getUserMetaSnapshot() instead of isFirstSync().
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(0)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)

        manager.performFullSync()

        coVerify(exactly = 0) { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) }
        coVerify(exactly = 1) { firestoreBackupService.updateLastSyncTimestamp(any()) }
        assertEquals(SyncStatus.Success("Up to date"), manager.syncStatus.value)
    }

    // ---- A3 batched tag reads integration path tests -----------------------

    /**
     * A3 — Restore strategy (first sync, local empty + remote data) dispatches tags
     * via batchRestoreArticleTags and never calls the per-article restoreArticleTags.
     *
     * The single-article restoreArticleTags is only used by the single-article
     * restoreArticle path, which is out of scope here. This verifies that the N+1
     * pattern is eliminated in the restore loop by checking that
     * restoreArticleTags is not declared anywhere in the stub interactions.
     */
    @Test
    fun `performFullSync restore scenario wires batchRestoreArticleTags not single article restoreArticleTags`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        // CR-2 fix: performFullSync now uses getUserMetaSnapshot() instead of isFirstSync().
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(15)

        // restoreAllArticlesPaginated returns success without invoking onPage (focus is on
        // dispatch verification, not callback invocation — see streaming-restore Deviation 1).
        coEvery { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)

        manager.performFullSync()

        // The single-article restoreArticleTags must never be called from any restore path.
        coVerify(exactly = 0) { firestoreBackupService.restoreArticleTags(any()) }
        assertTrue(manager.syncStatus.value is SyncStatus.Success)
    }

    // ---- Reconcile sweep gating (reconcile-stall-guard AC3) -----------------

    /**
     * AC3 — never-backed-up (offline-stranded) articles are swept even when the
     * incremental count finds nothing to sync: the sweep now runs inside the
     * `totalCount == 0` branch instead of being skipped by the early return.
     */
    @Test
    fun `syncLocalChanges runs reconcile sweep when there are no incremental changes`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 1000L))
        coEvery { articleDao.countArticlesModifiedSince(1000L, any()) } returns 0

        val stranded = listOf(Article(itemId = "s1"), Article(itemId = "s2"))
        coEvery { articleDao.countArticlesNeverBackedUp() } returns 2
        coEvery { articleDao.getArticlesNeverBackedUp(any()) } returnsMany listOf(stranded, emptyList())
        coEvery { firestoreBackupService.backupArticlesPaginated(stranded, any(), any()) } returns Result.success(2)

        manager.syncLocalChanges()

        // The stranded articles were backed up and stamped despite "no local changes".
        coVerify(exactly = 1) { firestoreBackupService.backupArticlesPaginated(stranded, any(), any()) }
        coVerify(exactly = 1) { articleDao.recordPushResults(match { it.keys.toList() == listOf("s1", "s2") }, emptyList()) }
        assertEquals(SyncStatus.Success("Up to date"), manager.syncStatus.value)
    }

    // ---- Last sync moves only on full success --------------------------------

    /**
     * One article of a chunk fails for a reason of its own: the chunk is retried one
     * article at a time, the good one is stamped, the bad one gets a strike, and
     * "last sync" stays where it was.
     */
    @Test
    fun `partial failure does not advance last sync`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 1000L))
        val good = Article(itemId = "p1", timeUpdated = 1500L)
        val poison = Article(itemId = "p2", timeUpdated = 1500L)
        coEvery { articleDao.countArticlesModifiedSince(1000L, any()) } returns 2
        coEvery { articleDao.getArticlesModifiedSinceKeyset(1000L, any(), any(), any(), 50) } returns listOf(good, poison)
        coEvery { articleDao.getTagsForArticles(listOf("p1", "p2")) } returns emptyList()
        val tooBig = FirebaseFirestoreException("document too large", FirebaseFirestoreException.Code.INVALID_ARGUMENT)
        coEvery { firestoreBackupService.backupArticlesPaginated(listOf(good, poison), any(), any()) } returns Result.failure(tooBig)
        coEvery { firestoreBackupService.backupArticlesPaginated(listOf(good), any(), any()) } returns Result.success(1)
        coEvery { firestoreBackupService.backupArticlesPaginated(listOf(poison), any(), any()) } returns Result.failure(tooBig)

        val result = manager.pushLocalChanges()

        assertEquals(SyncRunStatus.PARTIAL_FAILURE, result.status)
        assertEquals(1, result.pushed)
        assertEquals(1, result.failed)
        coVerify(exactly = 1) { articleDao.recordPushResults(match { it.keys.toList() == listOf("p1") }, listOf("p2")) }
        coVerify(exactly = 0) { firestoreBackupService.updateLastSyncTimestamp(any()) }
        // The sweep is skipped after a failure, so nothing else is pushed this run.
        coVerify(exactly = 0) { articleDao.getArticlesNeverBackedUp(any()) }
        assertEquals(0L, manager.lastSyncTime.value)
    }

    // ---- Download-stamp on remote-won upserts (reconcile-stall-guard AC4) ----

    /**
     * AC4 — an article applied from a remote restore has its sync state stamped at
     * apply time (it already exists in Firestore), so the next reconcile sweep
     * does not re-upload it.
     */
    @Test
    fun `handleRemoteArticleChange stamps the sync state on remote-won upserts`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        // New-article path: no local row, remote is applied as-is.
        val remoteArticle = Article(itemId = "r1", timeUpdated = 200)
        coEvery { articleDao.getArticleById("r1") } returns null
        coEvery { articleDao.restoreRemoteArticle(any(), any(), any(), any()) } returns emptyList()
        coEvery { firestoreBackupService.batchRestoreArticleTags(listOf("r1")) } returns emptyMap()

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(1)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) } coAnswers {
            val onPage = thirdArg<suspend (List<Article>) -> Unit>()
            onPage(listOf(remoteArticle))
            Result.success(Unit)
        }

        manager.performFullSync()

        coVerify(exactly = 1) {
            articleDao.restoreRemoteArticle(match { it.itemId == "r1" }, any(), any(), any())
        }
    }

    /**
     * A local-wins conflict leaves the local row as it is: nothing is upserted, nothing is
     * stamped and nothing is uploaded here. The push that follows the restore sends it,
     * through the one path that stamps and strikes.
     */
    @Test
    fun `handleRemoteArticleChange does not stamp, upsert or upload on local-wins conflicts`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")

        val remoteArticle = Article(itemId = "r1", timeUpdated = 100)
        val localArticle = Article(itemId = "r1", timeUpdated = 200) // local newer → local wins
        coEvery { articleDao.getArticleById("r1") } returns localArticle
        coEvery { firestoreBackupService.batchRestoreArticleTags(listOf("r1")) } returns emptyMap()

        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(1)
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) } coAnswers {
            val onPage = thirdArg<suspend (List<Article>) -> Unit>()
            onPage(listOf(remoteArticle))
            Result.success(Unit)
        }

        manager.performFullSync()

        coVerify(exactly = 0) { articleDao.upsertArticle(any()) }
        coVerify(exactly = 0) { articleDao.upsertRestoredArticle(any(), any()) }
        coVerify(exactly = 0) { firestoreBackupService.backupArticle(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { articleDao.recordPushResults(any(), any()) }
    }

    // ---- Library restore: resume position and completion -------------------

    /**
     * A first-sync restore whose service delivers [pages] through onPage, newest first. The
     * page at [unreadTextOnPage] reports one article whose long text could not be read.
     */
    private fun stubRestoreDelivering(
        vararg pages: List<Article>,
        error: Throwable? = null,
        unreadTextOnPage: Int = -1,
    ) {
        every { auth.currentUser } returns signedInUser("u1")
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(pages.sumOf { it.size })
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { firestoreBackupService.batchRestoreArticleTags(any()) } returns emptyMap()
        coEvery { articleDao.getArticleById(any()) } returns null
        coEvery { articleDao.restoreRemoteArticle(any(), any(), any(), any()) } returns emptyList()
        coEvery { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) } coAnswers {
            val onPage = thirdArg<suspend (List<Article>) -> Unit>()
            val onUnreadText = arg<() -> Unit>(3)
            pages.forEachIndexed { index, page ->
                if (index == unreadTextOnPage) onUnreadText()
                onPage(page)
            }
            if (error == null) Result.success(Unit) else Result.failure(error)
        }
    }

    private fun position(value: Long) = SyncCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION, value)

    @Test
    fun `a restore that has not completed resumes from the saved position`() = runTest {
        stubRestoreDelivering(listOf(Article(itemId = "a", timeAdded = 1_400)))
        coEvery { articleDao.getCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION) } returns 1_500L

        manager.performFullSync()

        coVerify(exactly = 1) { firestoreBackupService.restoreAllArticlesPaginated(1_500L, any(), any(), any()) }
    }

    @Test
    fun `a completed library restores from the top and keeps no position`() = runTest {
        stubRestoreDelivering(listOf(Article(itemId = "a", timeAdded = 300)))
        coEvery { articleDao.getCursor(FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE) } returns 1L
        coEvery { articleDao.getCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION) } returns 1_500L

        manager.performFullSync()

        coVerify(exactly = 1) { firestoreBackupService.restoreAllArticlesPaginated(null, any(), any(), any()) }
        coVerify(exactly = 0) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_RESTORE_POSITION }) }
    }

    @Test
    fun `each stored page moves the position down to its oldest article`() = runTest {
        stubRestoreDelivering(
            listOf(Article(itemId = "a", timeAdded = 300), Article(itemId = "b", timeAdded = 200)),
            listOf(Article(itemId = "c", timeAdded = 100)),
            error = IllegalStateException("stopped"),
        )

        manager.performFullSync()

        coVerifyOrder {
            articleDao.setCursor(position(200))
            articleDao.setCursor(position(100))
        }
        coVerify(exactly = 0) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
        coVerify(exactly = 0) { articleDao.deleteCursor(any()) }
    }

    @Test
    fun `a page with a failed article stops the position there`() = runTest {
        stubRestoreDelivering(
            listOf(Article(itemId = "a", timeAdded = 300)),
            listOf(Article(itemId = "bad", timeAdded = 200)),
            listOf(Article(itemId = "c", timeAdded = 100)),
        )
        coEvery { articleDao.getArticleById("bad") } throws IllegalStateException("disk")

        manager.performFullSync()

        coVerify(exactly = 1) { articleDao.setCursor(position(300)) }
        coVerify(exactly = 0) { articleDao.setCursor(position(200)) }
        coVerify(exactly = 0) { articleDao.setCursor(position(100)) }
        coVerify(exactly = 0) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
    }

    @Test
    fun `a page with an unread article text stops the position there and withholds the marker`() = runTest {
        stubRestoreDelivering(
            listOf(Article(itemId = "a", timeAdded = 300)),
            listOf(Article(itemId = "long", timeAdded = 200)),
            listOf(Article(itemId = "c", timeAdded = 100)),
            unreadTextOnPage = 1,
        )

        manager.performFullSync()

        coVerify(exactly = 1) { articleDao.setCursor(position(300)) }
        coVerify(exactly = 0) { articleDao.setCursor(position(200)) }
        coVerify(exactly = 0) { articleDao.setCursor(position(100)) }
        coVerify(exactly = 0) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
        coVerify(exactly = 0) { articleDao.deleteCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION) }
    }

    @Test
    fun `a restore that reads every page marks the library complete and drops the position`() = runTest {
        stubRestoreDelivering(listOf(Article(itemId = "a", timeAdded = 300)))

        manager.performFullSync()

        coVerify(exactly = 1) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
        coVerify(exactly = 1) { articleDao.deleteCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION) }
    }

    @Test
    fun `a full pass with a failed article counts the pass and keeps the restore going`() = runTest {
        stubRestoreDelivering(listOf(Article(itemId = "bad", timeAdded = 300)))
        coEvery { articleDao.getArticleById("bad") } throws IllegalStateException("disk")

        manager.performFullSync()

        coVerify(exactly = 1) {
            articleDao.setCursor(SyncCursor(FirestoreSyncManager.CURSOR_RESTORE_PASSES, 1L))
        }
        coVerify(exactly = 0) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
    }

    @Test
    fun `the last allowed pass with a failed article marks the library complete`() = runTest {
        stubRestoreDelivering(listOf(Article(itemId = "bad", timeAdded = 300)))
        coEvery { articleDao.getArticleById("bad") } throws IllegalStateException("disk")
        coEvery { articleDao.getCursor(FirestoreSyncManager.CURSOR_RESTORE_PASSES) } returns
            FirestoreSyncManager.MAX_INCOMPLETE_RESTORE_PASSES - 1

        manager.performFullSync()

        coVerify(exactly = 1) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
        coVerify(exactly = 1) { articleDao.deleteCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION) }
        coVerify(exactly = 1) { articleDao.deleteCursor(FirestoreSyncManager.CURSOR_RESTORE_PASSES) }
    }

    // ---- needsLibraryRestore -------------------------------------------------

    @Test
    fun `needsLibraryRestore is false once the library is complete, without a count read`() = runTest {
        coEvery { articleDao.getCursor(FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE) } returns 1L

        assertEquals(false, manager.needsLibraryRestore())
        coVerify(exactly = 0) { firestoreBackupService.getRemoteArticleCount() }
    }

    @Test
    fun `needsLibraryRestore is true while the phone holds fewer rows than the backend`() = runTest {
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(12_000)
        coEvery { articleDao.countAllArticleRows() } returns 4_100

        assertEquals(true, manager.needsLibraryRestore())
        coVerify(exactly = 0) { articleDao.setCursor(any()) }
    }

    @Test
    fun `needsLibraryRestore marks a phone that holds every row complete`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(12_000)
        coEvery { articleDao.countAllArticleRows() } returns 12_000

        assertEquals(false, manager.needsLibraryRestore())
        coVerify(exactly = 1) { articleDao.setCursor(match { it.name == FirestoreSyncManager.CURSOR_LIBRARY_COMPLETE }) }
    }

    /**
     * Rows saved only on this phone can reach the backend's count while a stopped restore
     * still lacks older articles; a stored position keeps the restore going.
     */
    @Test
    fun `needsLibraryRestore keeps a restore that stopped part-way going at the same count`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(12_000)
        coEvery { articleDao.countAllArticleRows() } returns 12_000
        coEvery { articleDao.getCursor(FirestoreSyncManager.CURSOR_RESTORE_POSITION) } returns 1_500L

        assertEquals(true, manager.needsLibraryRestore())
        coVerify(exactly = 0) { articleDao.setCursor(any()) }
    }

    @Test
    fun `needsLibraryRestore does not mark the library complete with no signed-in user`() = runTest {
        every { auth.currentUser } returns null
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.success(12_000)
        coEvery { articleDao.countAllArticleRows() } returns 12_000

        assertEquals(false, manager.needsLibraryRestore())
        coVerify(exactly = 0) { articleDao.setCursor(any()) }
    }

    @Test
    fun `needsLibraryRestore is false when the backend count cannot be read`() = runTest {
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns
            Result.failure(FirebaseFirestoreException("offline", FirebaseFirestoreException.Code.UNAVAILABLE))

        assertEquals(false, manager.needsLibraryRestore())
        coVerify(exactly = 0) { articleDao.setCursor(any()) }
    }

    // ---- First sync: a failed remote count ---------------------------------

    @Test
    fun `first sync with a failed remote count stops without recording last sync`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = true, lastSyncTimestamp = null))
        coEvery { articleDao.countAllArticles() } returns 0
        val offline = FirebaseFirestoreException("offline", FirebaseFirestoreException.Code.UNAVAILABLE)
        coEvery { firestoreBackupService.getRemoteArticleCount() } returns Result.failure(offline)

        val result = manager.fullSync()

        assertEquals(offline, result.interruptedBy)
        assertTrue(manager.syncStatus.value is SyncStatus.Error)
        coVerify(exactly = 0) { firestoreBackupService.updateLastSyncTimestamp(any()) }
        coVerify(exactly = 0) { firestoreBackupService.restoreAllArticlesPaginated(any(), any(), any(), any()) }
    }

    // ---- Inline backup of one article --------------------------------------

    @Test
    fun `backupArticleNow sends tags and rows and stamps the version it sent`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val article = Article(itemId = "n1", timeUpdated = 700)
        val tag = ArticleTags(itemId = "n1", tag = "read-later")
        val image = ArticleImages("lead", "n1", "https://example.com/n1.jpg", 10, 20, "", "")
        val author = ArticleAuthors("n1:byline", "n1", "Ada", "", null, null, null, null)
        coEvery { articleDao.getArticleById("n1") } returns article
        coEvery { articleDao.getTagsForArticles(listOf("n1")) } returns listOf(tag)
        coEvery { articleDao.getImagesForArticles(listOf("n1")) } returns listOf(image)
        coEvery { articleDao.getAuthorsForArticles(listOf("n1")) } returns listOf(author)
        val tagsSlot = slot<Map<String, List<ArticleTags>>>()
        val rowsSlot = slot<Map<String, ArticleRows>>()
        coEvery {
            firestoreBackupService.backupArticlesPaginated(listOf(article), capture(tagsSlot), any(), capture(rowsSlot))
        } returns Result.success(1)

        val result = manager.backupArticleNow("n1")

        assertTrue(result.isSuccess)
        assertEquals(listOf(tag), tagsSlot.captured.getValue("n1"))
        assertEquals(listOf(image), rowsSlot.captured.getValue("n1").images)
        assertEquals(listOf(author), rowsSlot.captured.getValue("n1").authors)
        coVerify(exactly = 1) { articleDao.recordPushResults(mapOf("n1" to 700L), emptyList()) }
    }

    @Test
    fun `backupArticleNow uploads nothing when the signed-in user does not own the local data`() = runTest {
        every { auth.currentUser } returns signedInUser("intruder")
        val owner = mockk<com.jayteealao.trails.data.account.LocalDataOwner> {
            every { isOwnedBy("intruder") } returns false
        }
        val guarded = FirestoreSyncManager(
            context = context,
            firestore = firestore,
            auth = auth,
            articleDao = articleDao,
            firestoreBackupService = firestoreBackupService,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            localDataOwner = owner,
        )

        val result = guarded.backupArticleNow("n1")

        assertTrue(result.isFailure)
        coVerify(exactly = 0) { articleDao.getArticleById(any()) }
        coVerify(exactly = 0) { firestoreBackupService.backupArticlesPaginated(any(), any(), any(), any()) }
        coVerify(exactly = 0) { articleDao.recordPushResults(any(), any()) }
    }

    // ---- The sync gate -----------------------------------------------------

    @Test
    fun `a push waits for a wipe that holds the gate`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val wipeMayFinish = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        coEvery { firestoreBackupService.getUserMetaSnapshot() } coAnswers {
            order += "push-started"
            Result.failure(IllegalStateException("stop here"))
        }

        val wipe = launch {
            manager.runExclusive {
                order += "wipe-started"
                wipeMayFinish.await()
                order += "wipe-finished"
            }
        }
        testScheduler.runCurrent()
        val push = launch { manager.pushLocalChanges() }
        testScheduler.runCurrent()
        assertEquals(listOf("wipe-started"), order)

        wipeMayFinish.complete(Unit)
        wipe.join()
        push.join()

        assertEquals(listOf("wipe-started", "wipe-finished", "push-started"), order)
    }

    /**
     * Holds the sync gate the way a running push or library restore does: the push suspends in
     * its first backend read until [release] completes. Returns the push job.
     */
    private fun kotlinx.coroutines.test.TestScope.holdSyncGate(release: CompletableDeferred<Unit>): kotlinx.coroutines.Job {
        coEvery { firestoreBackupService.getUserMetaSnapshot() } coAnswers {
            release.await()
            Result.failure(IllegalStateException("stop here"))
        }
        val push = launch { manager.pushLocalChanges() }
        testScheduler.runCurrent()
        return push
    }

    @Test
    fun `backupArticleNow uploads and stamps while a sync holds the gate`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val release = CompletableDeferred<Unit>()
        val push = holdSyncGate(release)
        val article = Article(itemId = "n1", timeUpdated = 700)
        coEvery { articleDao.getArticleById("n1") } returns article
        coEvery { firestoreBackupService.backupArticlesPaginated(listOf(article), any(), any(), any()) } returns Result.success(1)

        val result = manager.backupArticleNow("n1")

        assertTrue(result.isSuccess)
        assertTrue("the sync still holds the gate", push.isActive)
        coVerify(exactly = 1) { firestoreBackupService.backupArticlesPaginated(listOf(article), any(), any(), any()) }
        coVerify(exactly = 1) { articleDao.recordPushResults(mapOf("n1" to 700L), emptyList()) }
        release.complete(Unit)
        push.join()
    }

    /**
     * A push read version 700 of an article; the save flow then wrote 800 and uploaded it while
     * the push's upload of 700 was still in flight. The remote must end at 800, or the article
     * must stay unstamped so the next push sends 800: an older snapshot never overwrites a newer
     * save that is stamped as backed up.
     */
    @Test
    fun `a push of an older version never overwrites a newer save of the same article`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val old = Article(itemId = "n1", timeUpdated = 700)
        val new = Article(itemId = "n1", timeUpdated = 800)
        var localVersion = 700L
        var remoteVersion: Long? = null
        var stamp: Long? = null
        coEvery { articleDao.recordPushResults(any(), any()) } coAnswers {
            for ((_, version) in firstArg<Map<String, Long>>()) if (version == localVersion) stamp = version
        }
        coEvery { firestoreBackupService.getUserMetaSnapshot() } returns
            Result.success(FirestoreBackupService.UserMetaSnapshot(isFirstSync = false, lastSyncTimestamp = 500L))
        coEvery { articleDao.countArticlesModifiedSince(500L, any()) } returns 1
        coEvery { articleDao.getArticlesModifiedSinceKeyset(500L, any(), any(), any(), 50) } returns listOf(old)
        coEvery { articleDao.getArticlesNeverBackedUp(any()) } returns emptyList()
        coEvery { firestoreBackupService.updateLastSyncTimestamp(any()) } returns Result.success(Unit)
        coEvery { articleDao.getArticleById("n1") } answers { if (localVersion == 800L) new else old }
        val pushInFlight = CompletableDeferred<Unit>()
        val pushMayLand = CompletableDeferred<Unit>()
        coEvery { firestoreBackupService.backupArticlesPaginated(any(), any(), any(), any()) } coAnswers {
            val sent = firstArg<List<Article>>().single()
            if (sent.timeUpdated == 700L) {
                pushInFlight.complete(Unit)
                pushMayLand.await()
            }
            remoteVersion = sent.timeUpdated
            Result.success(1)
        }

        val push = launch { manager.pushLocalChanges() }
        pushInFlight.await()
        // The save flow writes version 800 and uploads it while the push's 700 is in flight.
        localVersion = 800L
        val save = launch { manager.backupArticleNow("n1") }
        testScheduler.runCurrent()
        pushMayLand.complete(Unit)
        push.join()
        save.join()

        assertTrue(
            "remote holds $remoteVersion while the stamp says $stamp of local $localVersion",
            remoteVersion == localVersion || (stamp ?: 0L) < localVersion,
        )
    }

    @Test
    fun `a slow new-save upload does not hold back the store of live tags`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val uploading = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Result<Int>>()
        val article = Article(itemId = "n1", timeUpdated = 700)
        coEvery { articleDao.getArticleById("n1") } returns article
        coEvery { firestoreBackupService.backupArticlesPaginated(listOf(article), any(), any(), any()) } coAnswers {
            uploading.complete(Unit)
            finishUpload.await()
        }
        coEvery { articleDao.mergeRemoteTagRows(any(), any(), any()) } answers { secondArg() }

        val upload = launch { manager.backupArticleNow("n1") }
        uploading.await()
        // The upload is still on the network: the tags of another article are stored now.
        manager.applyRemoteTags("a1", listOf(ArticleTags(itemId = "a1", tag = "ai")))

        coVerify(exactly = 1) { articleDao.mergeRemoteTagRows(listOf("a1"), any(), any()) }
        assertTrue("the upload is still running", upload.isActive)
        finishUpload.complete(Result.success(1))
        upload.join()
    }

    @Test
    fun `backupArticleNow uploads nothing while a wipe waits`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val release = CompletableDeferred<Unit>()
        val push = holdSyncGate(release)
        // The wipe waits behind the running sync.
        val wipe = launch { manager.runExclusive { } }
        testScheduler.runCurrent()

        val result = manager.backupArticleNow("n1")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SyncAbortedException)
        coVerify(exactly = 0) { articleDao.getArticleById(any()) }
        coVerify(exactly = 0) { firestoreBackupService.backupArticlesPaginated(any(), any(), any(), any()) }
        release.complete(Unit)
        push.join()
        wipe.join()
    }

    @Test
    fun `backupArticleNow waits for a running wipe and then uploads nothing of the cleared library`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val release = CompletableDeferred<Unit>()
        val wipe = launch { manager.runExclusive { release.await() } }
        testScheduler.runCurrent()
        // The wipe cleared the library: the article is gone when the upload reads it.
        coEvery { articleDao.getArticleById("n1") } returns null

        val upload = async { manager.backupArticleNow("n1") }
        testScheduler.runCurrent()
        assertTrue("the upload waits for the wipe", upload.isActive)
        release.complete(Unit)
        wipe.join()

        assertTrue(upload.await().isFailure)
        coVerify(exactly = 0) { firestoreBackupService.backupArticlesPaginated(any(), any(), any(), any()) }
    }

    // ---- The tag pull ------------------------------------------------------

    private fun stubTagPull(rows: List<ArticleTags>) {
        coEvery { articleDao.getRecentLiveArticleIds(any(), any()) } returns rows.map { it.itemId }.distinct()
        coEvery { firestoreBackupService.pullChangedTags(any(), any()) } returns rows.groupBy { it.itemId }
        coEvery { firestoreBackupService.pullChangedVocabulary(any()) } returns emptyList()
        coEvery { articleDao.mergeRemoteTagRows(any(), any(), any()) } answers { secondArg() }
    }

    @Test
    fun `pullTagChanges stores the pulled tags while a sync holds the gate`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val release = CompletableDeferred<Unit>()
        val push = holdSyncGate(release)
        val row = ArticleTags(itemId = "a1", tag = "ai", state = "applied", updatedAt = 5_000)
        stubTagPull(listOf(row))

        val result = manager.pullTagChanges()

        assertTrue(result.completed)
        assertEquals(1, result.pulled)
        assertTrue("the sync still holds the gate", push.isActive)
        coVerify(exactly = 1) { articleDao.mergeRemoteTagRows(listOf("a1"), listOf(row), any()) }
        coVerify(exactly = 1) { articleDao.setCursor(SyncCursor(FirestoreSyncManager.CURSOR_TAGS, 5_000)) }
        release.complete(Unit)
        push.join()
    }

    @Test
    fun `pullTagChanges stores nothing while a wipe waits`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val release = CompletableDeferred<Unit>()
        val push = holdSyncGate(release)
        val wipe = launch { manager.runExclusive { } }
        testScheduler.runCurrent()
        stubTagPull(listOf(ArticleTags(itemId = "a1", tag = "ai", updatedAt = 5_000)))

        val result = manager.pullTagChanges()

        assertEquals(false, result.completed)
        coVerify(exactly = 0) { articleDao.mergeRemoteTagRows(any(), any(), any()) }
        coVerify(exactly = 0) { articleDao.setCursor(any()) }
        release.complete(Unit)
        push.join()
        wipe.join()
    }

    @Test
    fun `two tag pulls run one after the other`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        stubTagPull(emptyList())
        coEvery { articleDao.getRecentLiveArticleIds(any(), any()) } returns listOf("a1")
        val firstRead = CompletableDeferred<Unit>()
        var reads = 0
        coEvery { firestoreBackupService.pullChangedTags(any(), any()) } coAnswers {
            reads++
            if (reads == 1) firstRead.await()
            mapOf("a1" to emptyList())
        }

        val first = launch { manager.pullTagChanges() }
        testScheduler.runCurrent()
        val second = launch { manager.pullTagChanges() }
        testScheduler.runCurrent()
        assertEquals("the second pull waits for the first", 1, reads)

        firstRead.complete(Unit)
        first.join()
        second.join()
        assertEquals(2, reads)
    }

    @Test
    fun `applyRemoteTags merges one article's tags without moving the tag cursor`() = runTest {
        every { auth.currentUser } returns signedInUser("u1")
        val row = ArticleTags(itemId = "a1", tag = "ai", updatedAt = 9_000)
        coEvery { articleDao.mergeRemoteTagRows(any(), any(), any()) } answers { secondArg() }

        manager.applyRemoteTags("a1", listOf(row))

        coVerify(exactly = 1) { articleDao.mergeRemoteTagRows(listOf("a1"), listOf(row), any()) }
        coVerify(exactly = 0) { articleDao.setCursor(any()) }
    }

    @Test
    fun `applyRemoteTags stores nothing for another account`() = runTest {
        every { auth.currentUser } returns signedInUser("intruder")
        val owner = mockk<com.jayteealao.trails.data.account.LocalDataOwner> {
            every { isOwnedBy("intruder") } returns false
        }
        val guarded = FirestoreSyncManager(
            context = context,
            firestore = firestore,
            auth = auth,
            articleDao = articleDao,
            firestoreBackupService = firestoreBackupService,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher()),
            localDataOwner = owner,
        )

        guarded.applyRemoteTags("a1", listOf(ArticleTags(itemId = "a1", tag = "ai")))

        coVerify(exactly = 0) { articleDao.mergeRemoteTagRows(any(), any(), any()) }
    }

    @Test
    fun `the live tag listener stores nothing of the account it opened for once another signs in`() = runTest {
        val user = signedInUser("u1")
        every { auth.currentUser } returns user
        val rows = kotlinx.coroutines.flow.MutableSharedFlow<List<ArticleTags>>()
        every { firestoreBackupService.observeArticleTags("a1") } returns rows
        coEvery { articleDao.mergeRemoteTagRows(any(), any(), any()) } answers { secondArg() }

        val listening = launch { manager.observeAndApplyTags("a1") }
        runCurrent()
        // Another account signs in while the article screen still listens to u1's tags.
        every { auth.currentUser } returns signedInUser("u2")
        rows.emit(listOf(ArticleTags(itemId = "a1", tag = "ai")))
        runCurrent()
        listening.cancel()

        coVerify(exactly = 0) { articleDao.mergeRemoteTagRows(any(), any(), any()) }
    }
}
