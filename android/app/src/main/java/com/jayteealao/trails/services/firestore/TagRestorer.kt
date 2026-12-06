package com.jayteealao.trails.services.firestore

import com.google.firebase.auth.FirebaseAuth
import com.jayteealao.trails.data.account.LocalDataOwner
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.SyncCursor
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What one full tag restore did: the live articles it read ([articles]), the remote tag rows
 * read ([pulled]) and the rows stored ([taken]). [completed] is true only when every page was
 * read and stored; then the restore is not run again until the local data is cleared.
 */
data class TagRestoreResult(
    val articles: Int = 0,
    val pulled: Int = 0,
    val taken: Int = 0,
    val completed: Boolean = false,
)

/**
 * The full tag restore: every tag doc of every live article, and the whole vocabulary, read
 * down to the phone. The incremental tag pull and the library restore stay in
 * [FirestoreSyncManager]; this class stores its pages through the manager's restore-state gate,
 * so a wipe excludes it.
 */
@Singleton
class TagRestorer @Inject constructor(
    private val auth: FirebaseAuth,
    private val articleDao: ArticleDao,
    private val firestoreBackupService: FirestoreBackupService,
    private val localDataOwner: LocalDataOwner,
    private val syncManager: FirestoreSyncManager,
) {
    companion object {
        /**
         * Set when a full tag restore completed, to the time it started. While it is missing
         * (a new install, an upgrade from a version without it, cleared data) the worker
         * starts one.
         */
        internal const val CURSOR_TAGS_FULL = "tags_full"

        /**
         * The `timeAdded` of the oldest article of the last page a full tag restore stored,
         * while that restore has not completed. A restore that stopped resumes there.
         */
        internal const val CURSOR_TAGS_RESTORE_POSITION = "tags_restore_position"

        /** Articles per page of a full tag restore: one merge transaction each. */
        internal const val TAG_RESTORE_PAGE_SIZE = 200

        /** Upper bound for the tag reads of one page of a full tag restore. */
        internal const val TAG_RESTORE_PAGE_TIMEOUT_MS = 120_000L
    }

    /** Whether no full tag restore has completed on this phone since its data was last cleared. */
    suspend fun needsFullTagRestore(): Boolean = articleDao.getCursor(CURSOR_TAGS_FULL) == null

    /**
     * Read every tag doc of every live local article, and the whole vocabulary, and merge
     * them in, so the tags the backend wrote before the incremental pull's window (a backfill,
     * an upgrade, a reinstall) reach the phone. It reads only the tag subcollections, never
     * the article text.
     *
     * It reads [TAG_RESTORE_PAGE_SIZE] articles at a time. Each page is merged by
     * [mergeRemoteTag] in one transaction ([ArticleDao.mergeRemoteTagRows]), so a removal or an
     * unsent change made on this phone wins, nothing is deleted, and no row is marked for a
     * push. It runs beside a push or a full sync, not behind it: only the restore-state gate is
     * held ([FirestoreSyncManager.withRestoreStateGate]), while a page is stored, so a wipe
     * waits at most one page, and the owner and a waiting wipe are checked before each page is
     * stored. A cursor moved by a pull meanwhile can
     * step back to a value the restore read, which only makes the next pull read a little
     * more. [onProgress]
     * gets (articles read, articles in all) after each page.
     *
     * When every page is stored it moves the tag and vocabulary cursors forward to the newest
     * `updatedAt` read and sets [CURSOR_TAGS_FULL]. A failed or timed-out read stops it with
     * the pages before it kept and the marker unset. After each stored page it moves
     * [CURSOR_TAGS_RESTORE_POSITION] down to the page's oldest article, so the next run starts
     * there, inclusive (merging a row twice gives the same result); completion drops it.
     */
    suspend fun restoreAllTags(onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> }): TagRestoreResult {
        val user = auth.currentUser ?: return TagRestoreResult()
        if (!localDataOwner.isOwnedBy(user.uid)) {
            Timber.w("tag_restore skipped: signed-in user does not own the local data")
            return TagRestoreResult()
        }
        val startedAt = System.currentTimeMillis()
        val resumeFrom = articleDao.getCursor(CURSOR_TAGS_RESTORE_POSITION)
        if (resumeFrom != null) Timber.d("tag_restore resume from=%d", resumeFrom)
        val articles = articleDao.getLiveArticleKeys(resumeFrom ?: Long.MAX_VALUE)
        var read = 0
        var pulled = 0
        var taken = 0
        var newestTag = 0L
        try {
            for (page in articles.chunked(TAG_RESTORE_PAGE_SIZE)) {
                val remoteTags = withTimeoutOrNull(TAG_RESTORE_PAGE_TIMEOUT_MS) {
                    firestoreBackupService.pullChangedTags(page.map { it.itemId }, since = null)
                }
                if (remoteTags == null) {
                    Timber.w("tag_restore stopped: a read failed or timed out after %d of %d articles", read, articles.size)
                    return TagRestoreResult(read, pulled, taken)
                }
                val rows = remoteTags.values.flatten()
                syncManager.withRestoreStateGate(user.uid) {
                    taken += articleDao.mergeRemoteTagRows(remoteTags.keys.toList(), rows, ::mergeRemoteTag).size
                    articleDao.setCursor(SyncCursor(CURSOR_TAGS_RESTORE_POSITION, page.minOf { it.timeAdded }))
                }
                read += page.size
                pulled += rows.size
                newestTag = maxOf(newestTag, rows.maxOfOrNull { it.updatedAt } ?: 0L)
                onProgress(read, articles.size)
            }

            val vocabulary = withTimeoutOrNull(FirestoreSyncManager.TAG_PULL_TIMEOUT_MS) {
                firestoreBackupService.pullChangedVocabulary(since = null)
            }
            if (vocabulary == null) {
                Timber.w("tag_restore stopped: the vocabulary read failed or timed out")
                return TagRestoreResult(read, pulled, taken)
            }
            syncManager.withRestoreStateGate(user.uid) {
                if (vocabulary.isNotEmpty()) {
                    articleDao.mergeRemoteVocabularyEntries(vocabulary, ::mergeRemoteVocabulary)
                }
                val tagCursor = articleDao.getCursor(FirestoreSyncManager.CURSOR_TAGS) ?: 0L
                if (newestTag > tagCursor) articleDao.setCursor(SyncCursor(FirestoreSyncManager.CURSOR_TAGS, newestTag))
                val vocabularyCursor = articleDao.getCursor(FirestoreSyncManager.CURSOR_VOCABULARY) ?: 0L
                val newestEntry = vocabulary.maxOfOrNull { it.updatedAt } ?: 0L
                if (newestEntry > vocabularyCursor) articleDao.setCursor(SyncCursor(FirestoreSyncManager.CURSOR_VOCABULARY, newestEntry))
                articleDao.setCursor(SyncCursor(CURSOR_TAGS_FULL, startedAt))
                articleDao.deleteCursor(CURSOR_TAGS_RESTORE_POSITION)
            }
            Timber.d("tag_restore articles=%d pulled=%d taken=%d", read, pulled, taken)
            return TagRestoreResult(read, pulled, taken, completed = true)
        } catch (e: SyncAbortedException) {
            Timber.w(e, "tag_restore stopped")
            return TagRestoreResult(read, pulled, taken)
        }
    }
}
