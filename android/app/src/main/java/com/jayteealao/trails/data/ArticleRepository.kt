/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(ExperimentalCoroutinesApi::class)

package com.jayteealao.trails.data

import android.content.Context
import androidx.paging.PagingSource
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.jayteealao.trails.common.di.ApplicationScope
import com.jayteealao.trails.data.local.database.computeNormalizedUrl
import com.jayteealao.trails.data.archive.TextSourceRank
import com.jayteealao.trails.data.archive.WargMetadata
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.SavedArticle
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.data.search.FtsMatchQuery
import com.jayteealao.trails.network.ArticleData
import com.jayteealao.trails.network.ArticleTags
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import com.jayteealao.trails.sync.workers.ArticleSummaryScheduler
import com.jayteealao.trails.sync.workers.FirestoreSyncWorker
import com.jayteealao.trails.sync.workers.RestoreWorkScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** Most rows one local search returns. */
const val SEARCH_RESULT_LIMIT = 100

interface ArticleRepository: Syncable {
    fun pockets(): PagingSource<Int, ArticleItem>

    fun favoritePockets(): PagingSource<Int, ArticleItem>

    fun archivedPockets(): PagingSource<Int, ArticleItem>

    fun pocketsByTag(tag: String): PagingSource<Int, ArticleItem>

    suspend fun add(articleData: List<ArticleData>)

    suspend fun setFavorite(itemId: String, isFavorite: Boolean)

    suspend fun setReadStatus(itemId: String, isRead: Boolean)

    /**
     * Applies [tag] to the article as a tag of the reader's own (manual), also over a removed
     * or suggested row, and makes it an approved vocabulary tag. Local first; the sync sends it.
     */
    suspend fun addTag(itemId: String, tag: String)

    /**
     * Removes [tag] from the article by writing a tombstone: the row stays as `removed`, and the
     * sync writes the same state on its Firestore doc, so neither a later pull, a push nor a full
     * sync brings the tag back, and the backend never re-adds it on that article.
     */
    suspend fun removeTag(itemId: String, tag: String)

    /**
     * Turns the backend's suggestion [tag] on the article into an applied tag, keeping its
     * origin, and approves a proposed (pending) vocabulary tag. Returns the change for [undo],
     * or null when the article has no suggestion [tag].
     */
    suspend fun approveSuggestion(itemId: String, tag: String): TagChange?

    /**
     * Dismisses the backend's suggestion [tag] on the article with a tombstone, as [removeTag]
     * does: the backend never suggests it again on that article. Returns the change for
     * [undo], or null when the article has no suggestion [tag].
     */
    suspend fun dismissSuggestion(itemId: String, tag: String): TagChange?

    /**
     * Takes back an approve or a dismiss: the tag row and, when the change approved a proposed
     * tag, its vocabulary entry go back to their previous state, as a new change that the sync
     * sends and that wins over the earlier one.
     */
    suspend fun undo(change: TagChange)

    /** Every tag row of the article: applied, suggested and removed, with origin and score. */
    fun observeTagRows(itemId: String): Flow<List<ArticleTags>>

    /** The reader's tag vocabulary on this phone, approved and pending. */
    fun observeVocabulary(): Flow<List<TagVocabularyEntry>>

    /** How many live articles this phone holds. */
    fun observeArticleCount(): Flow<Int>

    suspend fun archive(itemId: String)

    suspend fun delete(itemId: String)

    /** Takes back a [delete], on this phone and, by the sync, in the backup. */
    suspend fun restore(itemId: String)

    /** Stores a generated excerpt; it reaches the backup with the next sync. */
    suspend fun updateExcerpt(itemId: String, excerpt: String)

    /**
     * Stores a generated [summary] as the excerpt only when the article has no excerpt yet, and
     * returns whether it did. A stored summary reaches the backup with the next sync.
     */
    suspend fun storeSummary(itemId: String, summary: String): Boolean

    /**
     * Asks for a background summary of the article when it exists, is not deleted, has an address
     * and has no excerpt, and returns whether it asked. An article with an excerpt never asks.
     */
    suspend fun requestSummaryIfMissing(itemId: String): Boolean

    override fun synchronize()

    suspend fun getArticleById(itemId: String): Article?

    val isSyncing: Flow<Boolean>

    /** The applied tags of the article. */
    suspend fun getTags(itemId: String): List<String>

    fun allTags(): Flow<List<String>>

//    suspend fun search(query: String): List<ArticleItem>
    suspend fun searchLocal(query: String): List<ArticleItem>

    fun syncToFirestore()

    fun restoreFromFirestore()

    /**
     * Stores [text] from the archive [source] as the article text only when it ranks above
     * the stored text, per [TextSourceRank.shouldReplace]. Returns whether it stored it.
     */
    suspend fun offerArticleText(itemId: String, text: String, source: String): Boolean

    suspend fun backfillMetadata(itemId: String, metadata: WargMetadata)

    /**
     * Back up a single article to Firestore and write its existence marker now.
     * Satisfies the read-gate for a freshly-saved article before anyone opens the
     * detail screen. On success, stamps the article's sync_state row so the reconciliation
     * sweep can skip already-backed-up articles.
     *
     * Failures are surfaced as [Result.failure] — callers fall back to the periodic
     * background sync without crashing.
     */
    suspend fun backupArticleNow(itemId: String): Result<Unit>

    /**
     * Pulls the tags the backend wrote for recent articles now, in the background, without
     * waiting on a running sync. A call within [RECENT_TAG_PULL_GAP_MS] of the last pull it
     * started does nothing: the live listener of an open article covers that article meanwhile.
     * A failure is logged; the sync worker pulls again later.
     */
    fun pullRecentTags()

    /**
     * Keeps the tags of [itemId] live from the backend while the caller collects, so tags
     * written while the article is open show at once. Returns when the caller is cancelled.
     */
    suspend fun watchRemoteTags(itemId: String)

    /** Stores [article]; an article with the same address that is stored already comes back as it is. */
    suspend fun saveNewArticle(article: Article): SavedArticle
    suspend fun upsertArticle(article: Article)
    suspend fun updateUnfurledDetails(
        itemId: String, title: String, url: String,
        image: String?, hasImage: Boolean, excerpt: String, normalizedUrl: String
    )
}

interface Syncable {
    fun synchronize()
}

/**
 * Default implementation of [ArticleRepository]
 * @param articleDao ArticleDao
 *    data access object
 * @param coroutineScope CoroutineScope
 *    application-lifetime supervised scope for background work
 */
class ArticleRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val articleDao: ArticleDao,
    private val firestoreSyncManager: FirestoreSyncManager,
    @ApplicationScope private val coroutineScope: CoroutineScope,
    private val summaryScheduler: ArticleSummaryScheduler,
    private val restoreWorkScheduler: RestoreWorkScheduler = RestoreWorkScheduler(context),
) : ArticleRepository {

    /** The wall clock of the tag pull throttle; tests set their own. */
    internal var nowMs: () -> Long = System::currentTimeMillis

    // When the last tag pull on open started: opening articles one after another starts one
    // pull, not one each (each reads up to the recent articles' tags).
    private val lastTagPullAtMs = AtomicLong(Long.MIN_VALUE)

//    override fun pockets(): PagingSource<Int, ArticleItem> = pocketDao.getArticles()
    override fun pockets(): PagingSource<Int, ArticleItem> = articleDao.getArticlesWithTags()

    override fun favoritePockets(): PagingSource<Int, ArticleItem> = articleDao.getFavoriteArticlesWithTags()

    override fun archivedPockets(): PagingSource<Int, ArticleItem> = articleDao.getArchivedArticlesWithTags()

    override fun pocketsByTag(tag: String): PagingSource<Int, ArticleItem> = articleDao.getArticlesWithTag(tag)

    /**
     * Get article by id
     * @param itemId String
     * @return Article
     *     an Article
     */
    override suspend fun getArticleById(itemId: String): Article? {
         return articleDao.getArticleById(itemId)
    }

    override suspend fun getTags(itemId: String): List<String> = articleDao.getArticleTags(itemId)

    override fun allTags(): Flow<List<String>> = articleDao.getAllTags()

    /**
     * Saves ArticleData to local database
     * @param articleData ArticleData
     *     data to be saved
     */
    override suspend fun add(articleData: List<ArticleData>) {
        // Transform articles (normalized URL, undelete, bump timeUpdated) before the
        // transactional insert so the DAO method stays free of business logic.
        val articlesToAdd = articleData.map { datum ->
            datum.article.copy(
                normalizedUrl = datum.article.computeNormalizedUrl(),
                deletedAt = null,
                archivedAt = null,
                timeUpdated = System.currentTimeMillis() // Update timestamp for sync
            )
        }

        // Single @Transaction DAO call: articles + all associated data are written
        // atomically, so a crash mid-insert cannot leave articles without their tags/images.
        articleDao.upsertArticlesWithAssociatedData(articlesToAdd, articleData)

        // Trigger immediate sync for new articles
        coroutineScope.launch {
            try {
                firestoreSyncManager.syncLocalChanges()
            } catch (e: Exception) {
                Timber.e(e, "Failed to sync newly added articles")
            }
        }
    }

    override suspend fun setFavorite(itemId: String, isFavorite: Boolean) {
        // A removed favourite is a change too: it needs its own time, or the sync does not send it.
        val now = System.currentTimeMillis()
        articleDao.updateFavorite(itemId, isFavorite, if (isFavorite) now else 0L, now)
    }

    override suspend fun setReadStatus(itemId: String, isRead: Boolean) {
        val now = System.currentTimeMillis()
        val readTimestamp = if (isRead) now else null
        articleDao.updateReadStatus(itemId, isRead, readTimestamp, now)
    }

    override suspend fun addTag(itemId: String, tag: String) {
        if (tag.isBlank()) return
        val now = System.currentTimeMillis()
        val existing = articleDao.getTagRow(itemId, tag)
        if (existing?.state == TagRow.APPLIED) return
        val row = ArticleTags(
            itemId = itemId,
            tag = tag,
            state = TagRow.APPLIED,
            origin = TagRow.MANUAL,
            probability = existing?.probability,
            updatedAt = changeTime(now, existing?.updatedAt),
            pendingPush = true,
        )
        articleDao.applyLocalTagChange(row, approvedVocabulary(tag, now), now)
    }

    override suspend fun removeTag(itemId: String, tag: String) {
        if (tag.isBlank()) return
        val existing = articleDao.getTagRow(itemId, tag) ?: return
        if (existing.state == TagRow.REMOVED) return
        val now = System.currentTimeMillis()
        articleDao.applyLocalTagChange(existing.tombstone(now), null, now)
    }

    override suspend fun approveSuggestion(itemId: String, tag: String): TagChange? {
        val existing = articleDao.getTagRow(itemId, tag)?.takeIf { it.state == TagRow.SUGGESTED } ?: return null
        val now = System.currentTimeMillis()
        val vocabularyBefore = articleDao.getVocabularyEntry(tag)
        val row = existing.copy(state = TagRow.APPLIED, updatedAt = changeTime(now, existing.updatedAt), pendingPush = true)
        articleDao.applyLocalTagChange(row, approvedVocabulary(tag, now), now)
        return TagChange(
            itemId = itemId,
            tag = tag,
            previousState = existing.state,
            previousVocabularyState = vocabularyBefore?.state?.takeIf { it != TagRow.APPROVED },
        )
    }

    override suspend fun dismissSuggestion(itemId: String, tag: String): TagChange? {
        val existing = articleDao.getTagRow(itemId, tag)?.takeIf { it.state == TagRow.SUGGESTED } ?: return null
        val now = System.currentTimeMillis()
        articleDao.applyLocalTagChange(existing.tombstone(now), null, now)
        return TagChange(itemId, tag, previousState = existing.state, previousVocabularyState = null)
    }

    override suspend fun undo(change: TagChange) {
        val existing = articleDao.getTagRow(change.itemId, change.tag) ?: return
        val now = System.currentTimeMillis()
        val row = existing.copy(
            state = change.previousState,
            updatedAt = changeTime(now, existing.updatedAt),
            pendingPush = true,
        )
        val vocabulary = change.previousVocabularyState?.let { previous ->
            articleDao.getVocabularyEntry(change.tag)
                ?.takeIf { it.state != previous }
                ?.let { it.copy(state = previous, updatedAt = changeTime(now, it.updatedAt), pendingPush = true) }
        }
        articleDao.applyLocalTagChange(row, vocabulary, now)
    }

    override fun observeTagRows(itemId: String): Flow<List<ArticleTags>> = articleDao.observeTagRows(itemId)

    override fun observeVocabulary(): Flow<List<TagVocabularyEntry>> = articleDao.observeVocabulary()

    override fun observeArticleCount(): Flow<Int> = articleDao.observeArticleCount()

    /**
     * The vocabulary change that applying [tag] makes: a new approved entry of the reader's,
     * or a proposed (pending) entry approved; null when [tag] is approved already, or excluded
     * (the reader still uses an excluded tag by hand, and it stays out of automatic tagging).
     */
    private suspend fun approvedVocabulary(tag: String, now: Long): TagVocabularyEntry? {
        val entry = articleDao.getVocabularyEntry(tag)
        return when {
            entry == null -> TagVocabularyEntry(tag, TagRow.APPROVED, TagRow.MANUAL, now, now, pendingPush = true)
            entry.state == TagRow.APPROVED || entry.state == TagRow.EXCLUDED -> null
            else -> entry.copy(state = TagRow.APPROVED, updatedAt = changeTime(now, entry.updatedAt), pendingPush = true)
        }
    }

    /** The tombstone of this row: removed, keeping its origin and score, pending a push. */
    private fun ArticleTags.tombstone(now: Long): ArticleTags =
        copy(state = TagRow.REMOVED, updatedAt = changeTime(now, updatedAt), pendingPush = true)

    /** A change time later than the stored one, so the change wins over what it replaces. */
    private fun changeTime(now: Long, stored: Long?): Long = if (stored == null) now else maxOf(now, stored + 1)

    override suspend fun archive(itemId: String) {
        articleDao.updateArchived(itemId, System.currentTimeMillis())
    }

    override suspend fun delete(itemId: String) {
        // Soft-delete locally; the deletion is an ordinary change that the sync
        // pushes through the one serializer (as deletedAt).
        articleDao.updateDeleted(itemId, System.currentTimeMillis())
        syncChangeOf(itemId, "deletion")
    }

    override suspend fun restore(itemId: String) {
        articleDao.clearDeleted(itemId, System.currentTimeMillis())
        syncChangeOf(itemId, "restore")
    }

    private fun syncChangeOf(itemId: String, change: String) {
        coroutineScope.launch {
            try {
                firestoreSyncManager.syncLocalChanges()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to sync $change of $itemId")
            }
        }
    }

    override suspend fun updateExcerpt(itemId: String, excerpt: String) {
        articleDao.updateExcerpt(itemId, excerpt, System.currentTimeMillis())
    }

    override suspend fun storeSummary(itemId: String, summary: String): Boolean =
        articleDao.updateExcerptIfBlank(itemId, summary, System.currentTimeMillis()) > 0

    override suspend fun requestSummaryIfMissing(itemId: String): Boolean {
        val article = articleDao.getArticleById(itemId) ?: return false
        val hasUrl = !article.url.isNullOrBlank() || !article.givenUrl.isNullOrBlank()
        if (article.deletedAt != null || !hasUrl || !article.excerpt.isNullOrBlank()) return false
        summaryScheduler.request(itemId)
        return true
    }

    /**
     * Searches the local library: every typed word or quoted phrase matches (any of them),
     * best first by bm25, live articles only, at most [SEARCH_RESULT_LIMIT] rows.
     * Blank input runs no query.
     */
    override suspend fun searchLocal(query: String): List<ArticleItem> =
        FtsMatchQuery.build(query)?.let { articleDao.searchArticlesRanked(it, SEARCH_RESULT_LIMIT) }
            ?: emptyList()

    /**
     * Show the Firestore sync state
     */
    override val isSyncing: Flow<Boolean>
        get() = firestoreSyncManager.isSyncing

    /**
     * Synchronize articles - uses bidirectional Firestore sync
     * This replaces the old Pocket API sync that is no longer available
     */
    override fun synchronize() {
        coroutineScope.launch {
            firestoreSyncManager.syncLocalChanges()
        }
    }

    /**
     * Backup articles to Firestore for the current user
     * Uses WorkManager for background sync
     */
    override fun syncToFirestore() {
        WorkManager.getInstance(context)
            .beginUniqueWork(
                "FirestoreBackupWork",
                ExistingWorkPolicy.KEEP,
                FirestoreSyncWorker.startUpSyncWork()
            )
            .enqueue()
    }

    /**
     * Restore articles from Firestore for the current user
     * Useful when user signs in on a new device
     */
    override fun restoreFromFirestore() {
        restoreWorkScheduler.enqueueLibraryRestore()
    }

    /** Serialises the read and the write of [offerArticleText], so two offers cannot interleave. */
    private val textWriteLock = Mutex()

    override suspend fun offerArticleText(itemId: String, text: String, source: String): Boolean =
        textWriteLock.withLock {
            val article = articleDao.getArticleById(itemId) ?: return@withLock false
            val replace = TextSourceRank.shouldReplace(article.text, article.textSource, source, text)
            Timber.d("offerArticleText($itemId) — $source over '${article.textSource}': ${if (replace) "stored" else "kept"}")
            if (replace) articleDao.updateTextWithSource(itemId, text, source)
            replace
        }

    override suspend fun backfillMetadata(itemId: String, metadata: WargMetadata) {
        val article = articleDao.getArticleById(itemId) ?: return

        val newTitle = if (article.title.isBlank() && !metadata.title.isNullOrBlank()) {
            metadata.title
        } else {
            article.title
        }
        val newExcerpt = if (article.excerpt.isNullOrBlank() && !metadata.excerpt.isNullOrBlank()) {
            metadata.excerpt
        } else {
            article.excerpt
        }
        val newWordCount = if (article.wordCount == 0 && metadata.wordCount != null) {
            metadata.wordCount
        } else {
            article.wordCount
        }

        if (newTitle != article.title || newExcerpt != article.excerpt || newWordCount != article.wordCount) {
            articleDao.upsertArticle(
                article.copy(
                    title = newTitle,
                    excerpt = newExcerpt,
                    wordCount = newWordCount,
                )
            )
        }
    }

    /**
     * Backs up [itemId] to Firestore immediately, with its tags and image, author and
     * video rows, and stamps the sent version as backed up, through the sync manager:
     * its owner check and stamp are the ones every push uses.
     *
     * Fires synchronously on the caller's coroutine — a save calls this
     * after it read the page, before handing off to the periodic
     * background sync. A failure here is not fatal: the periodic sync will retry.
     */
    override suspend fun backupArticleNow(itemId: String): Result<Unit> =
        firestoreSyncManager.backupArticleNow(itemId)

    override fun pullRecentTags() {
        val now = nowMs()
        val last = lastTagPullAtMs.get()
        if (last != Long.MIN_VALUE && now - last < RECENT_TAG_PULL_GAP_MS) return
        if (!lastTagPullAtMs.compareAndSet(last, now)) return
        coroutineScope.launch {
            try {
                firestoreSyncManager.pullTagChanges()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "tag_pull on open failed")
            }
        }
    }

    override suspend fun watchRemoteTags(itemId: String) = firestoreSyncManager.observeAndApplyTags(itemId)

    override suspend fun saveNewArticle(article: Article): SavedArticle =
        articleDao.upsertNewArticle(article)

    override suspend fun upsertArticle(article: Article) =
        articleDao.upsertArticle(article)

    override suspend fun updateUnfurledDetails(
        itemId: String, title: String, url: String,
        image: String?, hasImage: Boolean, excerpt: String, normalizedUrl: String
    ) = articleDao.updateUnfurledDetails(itemId, title, url, image, hasImage, excerpt, normalizedUrl)
}

/** The least time between two tag pulls started on open: 30 s. */
internal const val RECENT_TAG_PULL_GAP_MS = 30_000L
