package com.jayteealao.trails.data.account

import android.app.Application
import android.content.Context
import androidx.room3.executeSQL
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import coil3.SingletonImageLoader
import com.jayteealao.trails.data.archive.ArchiveDownloads
import com.jayteealao.trails.data.local.database.AppDatabase
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.MAX_SYNC_FAILURES
import com.jayteealao.trails.data.local.database.SyncState
import com.jayteealao.trails.services.firestore.FirestoreCacheReset
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import com.jayteealao.trails.services.firestore.SyncRunResult
import com.jayteealao.trails.services.firestore.SyncTimeoutException
import com.jayteealao.trails.sync.workers.FirestoreRestoreWorker
import com.jayteealao.trails.sync.workers.FirestoreSyncWorker
import com.jayteealao.trails.sync.workers.TagRestoreWorker
import com.jayteealao.trails.testing.JvmRoomDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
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
import java.io.File

/**
 * The device side of "Clear data" on a real in-memory database: the wipe empties every
 * table and the search index, deletes the archive folder and cancels the sync and restore
 * work; the unsynced count counts exactly the rows Firestore has not confirmed; a push
 * counts as done only on SUCCESS.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class LocalDataResetTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var dao: ArticleDao
    private lateinit var syncManager: FirestoreSyncManager
    private lateinit var reset: LocalDataReset
    private val downloads = mockk<ArchiveDownloads>(relaxed = true)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        db = JvmRoomDatabase.create(context)
        dao = db.articleDao()
        syncManager = mockk()
        // The wipe holds the sync gate; the stub runs the block as the gate does.
        coEvery { syncManager.runExclusive<Unit>(any()) } coAnswers { firstArg<suspend () -> Unit>().invoke() }
        reset = LocalDataReset(context, dao, syncManager, downloads)
        File(context.filesDir, LocalDataReset.ARCHIVES_DIR).deleteRecursively()
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, LocalDataReset.ARCHIVES_DIR).deleteRecursively()
    }

    /** An article and its sync bookkeeping, which [insert] writes to `sync_state`. */
    private data class Seed(val article: Article, val backedUpAt: Long?, val syncFailures: Int)

    private fun article(
        itemId: String,
        title: String = "Article $itemId",
        timeUpdated: Long = 2_000,
        backedUpAt: Long? = null,
        deletedAt: Long? = null,
        syncFailures: Int = 0,
    ) = Seed(
        Article(
            itemId = itemId,
            title = title,
            url = "https://example.com/$itemId",
            timeAdded = 1_000,
            timeUpdated = timeUpdated,
            deletedAt = deletedAt,
        ),
        backedUpAt,
        syncFailures,
    )

    /** Stores the articles, then a sync_state row for each one with a stamp or a strike. */
    private suspend fun insert(seeds: List<Seed>) {
        dao.upsertArticles(seeds.map { it.article })
        seeds.filter { it.backedUpAt != null || it.syncFailures != 0 }
            .forEach { dao.upsertSyncState(SyncState(it.article.itemId, it.backedUpAt, it.syncFailures)) }
    }

    private suspend fun count(sql: String): Long = db.useReaderConnection { connection ->
        connection.usePrepared(sql) { stmt ->
            stmt.step()
            stmt.getLong(0)
        }
    }

    @Test
    fun wipe_stopsTheArchiveDownloadsBeforeItDeletesTheArchives() = runTest {
        val archives = File(context.filesDir, LocalDataReset.ARCHIVES_DIR).apply { mkdirs() }
        coEvery { downloads.cancelAll() } coAnswers { assertTrue(archives.exists()) }

        reset.wipeLocalData()

        coVerify(exactly = 1) { downloads.cancelAll() }
        assertFalse(archives.exists())
    }

    @Test
    fun wipe_emptiesEveryTableAndSearchIndex() = runTest {
        insert(
            listOf(
                article("a1", title = "The river bank", backedUpAt = 1_500),
                article("a2", title = "Down the river"),
                article("a3", title = "River stones"),
            )
        )
        db.useWriterConnection { connection ->
            connection.executeSQL("INSERT INTO article_tags (itemId, tag) VALUES ('a1', 'water')")
            connection.executeSQL(
                "INSERT INTO article_images (imageId, itemId, src, width, height, credit, caption) " +
                    "VALUES ('i1', 'a1', 'https://example.com/i.png', 1, 1, '', '')"
            )
            connection.executeSQL(
                "INSERT INTO article_videos (videoId, itemId, src, width, height, type, vid) " +
                    "VALUES ('v1', 'a1', 'https://example.com/v.mp4', 1, 1, 'mp4', 'v1')"
            )
            connection.executeSQL(
                "INSERT INTO article_authors (authorId, itemId, name, url) VALUES ('au1', 'a1', 'Ann', 'https://example.com/ann')"
            )
            connection.executeSQL("INSERT INTO DomainMetadata (name, logo, domain) VALUES ('Example', NULL, 'example.com')")
            connection.executeSQL(
                "INSERT INTO local_archive (itemId, archiveKey, localPath, compressedSizeBytes, originalSizeBytes, downloadedAt, status) " +
                    "VALUES ('a1', 'readability', 'archives/a1/readability.gz', 10, 20, 1000, 'complete')"
            )
        }
        val archives = File(context.filesDir, LocalDataReset.ARCHIVES_DIR)
        File(archives, "a1").mkdirs()
        File(archives, "a1/readability.gz").writeText("archived page")
        val workManager = WorkManager.getInstance(context)
        val syncRequest = FirestoreSyncWorker.startUpSyncWork()
        workManager.enqueueUniqueWork("FirestoreBackupWork", ExistingWorkPolicy.KEEP, syncRequest).result.get()
        val restoreRequest = FirestoreRestoreWorker.startUpRestoreWork()
        workManager.enqueue(restoreRequest).result.get()
        val tagRestoreRequest = TagRestoreWorker.request()
        workManager.enqueue(tagRestoreRequest).result.get()
        assertEquals(3L, count("SELECT COUNT(*) FROM article_fts WHERE article_fts MATCH 'river'"))

        reset.wipeLocalData()

        for (table in TABLES) assertEquals("rows in $table", 0L, count("SELECT COUNT(*) FROM $table"))
        assertTrue(dao.searchArticlesRanked("\"river\"", 100).isEmpty())
        assertEquals(0L, count("SELECT COUNT(*) FROM article_fts WHERE article_fts MATCH 'river'"))
        assertFalse(archives.exists())
        assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(syncRequest.id).get()!!.state)
        assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(restoreRequest.id).get()!!.state)
        assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(tagRestoreRequest.id).get()!!.state)
    }

    @Test
    fun wipe_withoutArchiveFolder_stillEmptiesTables() = runTest {
        insert(listOf(article("a1")))

        reset.wipeLocalData()

        assertEquals(0L, count("SELECT COUNT(*) FROM article"))
    }

    @Test
    fun wipe_runsInsideTheSyncGate_andAsksForTheFirestoreCacheToBeCleared() = runTest {
        insert(listOf(article("a1")))
        assertFalse(FirestoreCacheReset.isRequested(context))

        reset.wipeLocalData()

        coVerify(exactly = 1) { syncManager.runExclusive<Unit>(any()) }
        assertEquals(0L, count("SELECT COUNT(*) FROM article"))
        // The previous account's cached Firestore documents are cleared at the next start.
        assertTrue(FirestoreCacheReset.isRequested(context))
    }

    @Test
    fun wipe_emptiesTheImageDiskCache() = runTest {
        val diskCache = SingletonImageLoader.get(context).diskCache!!
        diskCache.openEditor("thumbnail")!!.let { editor ->
            diskCache.fileSystem.write(editor.data) { writeUtf8("cached image") }
            editor.commit()
        }
        diskCache.openSnapshot("thumbnail")!!.close()

        reset.wipeLocalData()

        assertNull(diskCache.openSnapshot("thumbnail"))
    }

    @Test
    fun unsyncedCount_neverBackedUp() = runTest {
        insert(listOf(article("a", backedUpAt = null)))
        assertEquals(1, reset.pendingChangeCount())
    }

    @Test
    fun unsyncedCount_editedAfterBackup() = runTest {
        insert(listOf(article("a", timeUpdated = 3_000, backedUpAt = 2_000)))
        assertEquals(1, reset.pendingChangeCount())
    }

    @Test
    fun unsyncedCount_deletedAndNotPushed() = runTest {
        insert(listOf(article("a", timeUpdated = 3_000, backedUpAt = 2_000, deletedAt = 3_000)))
        assertEquals(1, reset.pendingChangeCount())
    }

    @Test
    fun deletedAndNeverBackedUp_countsUntilTheSweepSendsIt() = runTest {
        // A row deleted before backups were stamped: the never-backed-up sweep picks it
        // up, so a push stamps it and the count does not stay above zero forever.
        insert(listOf(article("old", timeUpdated = 3_000, backedUpAt = null, deletedAt = 3_000)))
        assertEquals(1, reset.pendingChangeCount())
        assertEquals(listOf("old"), dao.getArticlesNeverBackedUp(50).map { it.itemId })

        dao.recordPushResults(mapOf("old" to 3_000L), emptyList())

        assertEquals(0, reset.pendingChangeCount())
    }

    @Test
    fun unsyncedCount_skippedAfterThreeFailures() = runTest {
        insert(
            listOf(article("a", timeUpdated = 3_000, backedUpAt = 2_000, syncFailures = MAX_SYNC_FAILURES))
        )
        assertEquals(1, reset.pendingChangeCount())
    }

    @Test
    fun unsyncedCount_stampedAtOrAfterEdit_isZero() = runTest {
        insert(
            listOf(
                article("same", timeUpdated = 2_000, backedUpAt = 2_000),
                article("later", timeUpdated = 2_000, backedUpAt = 5_000),
            )
        )
        assertEquals(0, reset.pendingChangeCount())
    }

    @Test
    fun unsyncedCount_afterPushStamp_isZero() = runTest {
        insert(listOf(article("a"), article("b", timeUpdated = 3_000, backedUpAt = 1_000)))
        assertEquals(2, reset.pendingChangeCount())

        dao.recordPushResults(mapOf("a" to 2_000L, "b" to 3_000L), emptyList())

        assertEquals(0, reset.pendingChangeCount())
    }

    @Test
    fun push_successOnlyCountsAsDone() = runTest {
        coEvery { syncManager.pushLocalChanges() } returns SyncRunResult(2, 0)
        assertTrue(reset.pushPendingChanges())

        coEvery { syncManager.pushLocalChanges() } returns SyncRunResult(1, 1)
        assertFalse(reset.pushPendingChanges())

        coEvery { syncManager.pushLocalChanges() } returns SyncRunResult(0, 0, interruptedBy = SyncTimeoutException(120_000))
        assertFalse(reset.pushPendingChanges())

        coEvery { syncManager.pushLocalChanges() } returns SyncRunResult(0, 0, noUser = true)
        assertFalse(reset.pushPendingChanges())

        coEvery { syncManager.pushLocalChanges() } throws IllegalStateException("offline")
        assertFalse(reset.pushPendingChanges())
    }

    private companion object {
        val TABLES = listOf(
            "article", "article_tags", "article_images", "article_videos",
            "article_authors", "DomainMetadata", "local_archive", "sync_state",
        )
    }
}
