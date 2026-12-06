package com.jayteealao.trails.data.local.database

import androidx.paging.PagingSource
import androidx.room3.Dao
import androidx.room3.DaoReturnTypeConverters
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.RewriteQueriesToDropUnusedColumns
import androidx.room3.RoomWarnings
import androidx.room3.Transaction
import androidx.room3.Upsert
import androidx.room3.paging.PagingSourceDaoReturnTypeConverter
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.network.ArticleAuthors
import com.jayteealao.trails.network.ArticleData
import com.jayteealao.trails.network.ArticleImages
import com.jayteealao.trails.network.ArticleTags
import com.jayteealao.trails.network.ArticleVideos
import com.jayteealao.trails.network.DomainMetadata
import kotlinx.coroutines.flow.Flow

/** Failed push runs after which the sync skips an article until the person retries it. */
const val MAX_SYNC_FAILURES = 3

/**
 * Where a saved link is stored, and whether it was in the library before. A deleted article is not
 * in the library; an archived one is.
 */
data class SavedArticle(val itemId: String, val alreadySaved: Boolean)

/** A live article's id and save time, as a full tag restore pages them. */
data class LiveArticleKey(val itemId: String, val timeAdded: Long)

@Dao
@DaoReturnTypeConverters(PagingSourceDaoReturnTypeConverter::class)
interface ArticleDao {

    @Query("SELECT COUNT(*) FROM article WHERE deleted_at IS NULL")
    suspend fun countAllArticles(): Int

    /** How many live articles are on this phone, archived ones included; Settings shows it. */
    @Query("SELECT COUNT(*) FROM article WHERE deleted_at IS NULL")
    fun observeArticleCount(): Flow<Int>

    /**
     * Every article row, deleted ones included: the restore stores a soft-deleted backend
     * article as a row too, so this compares with the backend's document count.
     */
    @Query("SELECT COUNT(*) FROM article")
    suspend fun countAllArticleRows(): Int

    /** Whether a live article is on this phone, archived ones included. */
    @Query("SELECT EXISTS(SELECT 1 FROM article WHERE deleted_at IS NULL)")
    fun observeHasArticles(): Flow<Boolean>

    /**
     * Keyset page of the rows a push run sends, changed up to [until]: up to [limit] rows
     * after ([afterTimeUpdated], [afterItemId]) in (timeUpdated, itemId) order. A [since] of
     * 0 or more selects only rows not backed up at their current version; a negative one
     * selects every row. Includes deleted rows (a deletion is pushed as `deletedAt`); skips
     * rows at MAX_SYNC_FAILURES.
     */
    @Query(ArticleSql.CHANGED_SINCE_KEYSET)
    suspend fun getArticlesModifiedSinceKeyset(
        since: Long,
        until: Long,
        afterTimeUpdated: Long,
        afterItemId: String,
        limit: Int,
    ): List<Article>

    /** Rows [getArticlesModifiedSinceKeyset] selects, deleted rows included, skipped rows left out. */
    @Query(ArticleSql.COUNT_CHANGED_SINCE)
    suspend fun countArticlesModifiedSince(since: Long, until: Long): Int

    /** Rows changed in the window (since, until], sent or not, skipped rows left out. */
    @Query(ArticleSql.COUNT_CHANGED_IN_WINDOW)
    suspend fun countArticlesChangedInWindow(since: Long, until: Long): Int

    @SuppressWarnings(RoomWarnings.QUERY_MISMATCH)
    @Query(ArticleSql.MAIN_LIST)
    fun getArticlesWithTags(): PagingSource<Int, ArticleItem>

    @SuppressWarnings(RoomWarnings.QUERY_MISMATCH)
    @Query(ArticleSql.FAVORITE_LIST)
    fun getFavoriteArticlesWithTags(): PagingSource<Int, ArticleItem>

    @SuppressWarnings(RoomWarnings.QUERY_MISMATCH)
    @Query(ArticleSql.ARCHIVE_LIST)
    fun getArchivedArticlesWithTags(): PagingSource<Int, ArticleItem>

    @SuppressWarnings(RoomWarnings.QUERY_MISMATCH)
    @Query(ArticleSql.TAG_LIST_BY_TAG)
    fun getArticlesWithTag(tag: String): PagingSource<Int, ArticleItem>

    /**
     * The reader's tags: the approved vocabulary and the applied tags with at least one
     * non-deleted article, matched by itemId or resolvedId as [getArticlesWithTag] matches them.
     * Reading `article` also makes the Flow re-emit on deletes.
     */
    @Query(ArticleSql.ALL_TAGS)
    fun getAllTags(): Flow<List<String>>

    @Query("SELECT * FROM article WHERE itemId = :itemId")
    suspend fun getArticleById(itemId: String): Article?

    /**
     * Live articles added after [since] that have neither the Warg lead-image row nor the
     * byline row yet, newest first, at most [limit]. The background metadata pass reads them.
     */
    @Query(
        """
        SELECT itemId FROM article AS a
        WHERE a.deleted_at IS NULL AND a.timeAdded > :since
          AND NOT EXISTS (SELECT 1 FROM article_images AS i WHERE i.itemId = a.itemId AND i.imageId = 'lead')
          AND NOT EXISTS (SELECT 1 FROM article_authors AS au WHERE au.authorId = a.itemId || ':byline')
        ORDER BY a.timeAdded DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentArticlesWithoutWargRows(since: Long, limit: Int): List<String>

    /** Every local row of [itemIds], deleted rows included, in one IN-query. */
    @Query("SELECT * FROM article WHERE itemId IN (:itemIds)")
    suspend fun getArticlesWithIds(itemIds: List<String>): List<Article>

    /** Look up an article whose resolvedId matches [resolvedId] (used by self-heal). */
    @Query(ArticleSql.BY_RESOLVED_ID)
    suspend fun getArticleByResolvedId(resolvedId: String): Article?

    /** Articles with the given ids and their applied tags; excludes deleted articles. */
    @SuppressWarnings(RoomWarnings.QUERY_MISMATCH)
    @RewriteQueriesToDropUnusedColumns
    @Query(
        """
        SELECT art.itemId, art.title, COALESCE(art.url, art.givenUrl) AS url, art.image,
        CASE WHEN art.favorite = '1' OR art.timeFavorited > 0 THEN 1 ELSE 0 END AS favorite,
        CASE WHEN art.timeRead IS NOT NULL AND art.timeRead > 0 THEN 1 ELSE 0 END AS isRead,
        art.excerpt AS snippet,
        GROUP_CONCAT(tag.tag) AS tagsString
        FROM article AS art
        LEFT JOIN article_tags AS tag ON art.itemId = tag.itemId AND tag.state = '${TagRow.APPLIED}'
        WHERE art.itemId IN (:ids) AND art.deleted_at IS NULL
        GROUP BY art.itemId
        """
    )
    suspend fun getArticlesByIds(ids: List<String>): List<ArticleItem>

    @Query("SELECT * FROM article WHERE url = :url OR givenUrl = :url")
    suspend fun getArticleByUrl(url: String): Article?

    @Query(ArticleSql.BY_NORMALIZED_URL)
    suspend fun getArticleByNormalizedUrl(normalizedUrl: String): Article?

    @Query(
        """
        UPDATE article
        SET archived_at = :timeArchived,
            timeUpdated = :timeArchived
        WHERE itemId = :itemId
        """
    )
    suspend fun updateArchived(itemId: String, timeArchived: Long)

    @Query(
        """
        UPDATE article
        SET deleted_at = :timeDeleted,
            timeUpdated = :timeDeleted
        WHERE itemId = :itemId
        """
    )
    suspend fun updateDeleted(itemId: String, timeDeleted: Long)

    /**
     * Takes a deletion back. The new time is always later than the time of the deletion, because
     * the sync pushes only a newer version, and a remote copy of the deletion must be the older one.
     */
    @Query(
        """
        UPDATE article
        SET deleted_at = NULL,
            timeUpdated = MAX(:now, timeUpdated + 1)
        WHERE itemId = :itemId
        """
    )
    suspend fun clearDeleted(itemId: String, now: Long)

    @Query("""
            UPDATE article
            SET title = :title, url = :url, image = :image, hasImage = :hasImage, excerpt = :excerpt,
                normalized_url = :normalizedUrl
            WHERE itemId = :itemId
            """)
    suspend fun updateUnfurledDetails(itemId: String, title: String, url: String, image: String?, hasImage: Boolean, excerpt: String, normalizedUrl: String)

    /**
     * Stores a generated excerpt and raises the article version, as [bringBack] does, so the next
     * push sends the excerpt. The new time is always later than the stored one.
     */
    @Query("UPDATE article SET excerpt = :excerpt, timeUpdated = MAX(:now, timeUpdated + 1) WHERE itemId = :itemId")
    suspend fun updateExcerpt(itemId: String, excerpt: String, now: Long)

    /**
     * Stores a generated summary as the excerpt only while the article has none, checking and
     * writing in one statement so an excerpt that arrived meanwhile is never replaced. Raises the
     * article version as [updateExcerpt] does, so the next push sends it. Returns the rows changed.
     */
    @Query(
        """
        UPDATE article
        SET excerpt = :excerpt, timeUpdated = MAX(:now, timeUpdated + 1)
        WHERE itemId = :itemId AND (excerpt IS NULL OR TRIM(excerpt) = '')
        """
    )
    suspend fun updateExcerptIfBlank(itemId: String, excerpt: String, now: Long): Int

    @Query("UPDATE article SET text = :text, text_source = :source, resolved = 2 WHERE itemId = :itemId")
    suspend fun updateTextWithSource(itemId: String, text: String?, source: String)

    @Query("UPDATE article SET image = :image, hasImage = 1 WHERE itemId = :itemId")
    suspend fun updateImage(itemId: String, image: String)

    @Upsert
    suspend fun upsertArticle(item: Article)

    @Upsert
    suspend fun upsertArticles(items: List<Article>)

    @Upsert
    suspend fun insertArticleImages(items: List<ArticleImages>)

    @Upsert
    suspend fun insertArticleVideos(item: List<ArticleVideos>)

    @Upsert
    suspend fun insertArticleTags(items: List<ArticleTags>)

    @Query(
        """
        UPDATE article
        SET favorite = CASE WHEN :isFavorite THEN '1' ELSE '0' END,
            timeFavorited = CASE WHEN :isFavorite THEN :timeFavorited ELSE 0 END,
            timeUpdated = :now
        WHERE itemId = :itemId
        """
    )
    suspend fun updateFavorite(itemId: String, isFavorite: Boolean, timeFavorited: Long, now: Long)

    @Query(
        """
        UPDATE article
        SET timeRead = CASE WHEN :isRead THEN :readTimestamp ELSE NULL END,
            timeUpdated = :currentTime
        WHERE itemId = :itemId
        """
    )
    suspend fun updateReadStatus(itemId: String, isRead: Boolean, readTimestamp: Long?, currentTime: Long)

    @Query(
        """
        UPDATE article
        SET timeUpdated = :timestamp
        WHERE itemId = :itemId
        """
    )
    suspend fun updateTimeUpdated(itemId: String, timestamp: Long = System.currentTimeMillis())

    /** The applied tags of [itemId]: no suggestion and no tombstone. */
    @Query("SELECT tag FROM article_tags WHERE itemId = :itemId AND state = '${TagRow.APPLIED}'")
    suspend fun getArticleTags(itemId: String): List<String>

    /**
     * Bulk-fetch tags for a list of article IDs in a single SQL statement.
     *
     * Replaces the per-article [getArticleTags] loop in [syncLocalChanges]:
     * N serial DAO reads → 1 IN-query per chunk (efficiency fix, review CR-1).
     *
     * Usage:
     * ```kotlin
     * val allTags = articleDao.getTagsForArticles(chunk.map { it.itemId })
     * val chunkTagsMap = allTags.groupBy { it.itemId }
     * ```
     */
    @Query("SELECT * FROM article_tags WHERE itemId IN (:itemIds)")
    suspend fun getTagsForArticles(itemIds: List<String>): List<ArticleTags>

    /** The tag row of [tag] on [itemId] in any state; null when the article never had it. */
    @Query("SELECT * FROM article_tags WHERE itemId = :itemId AND tag = :tag")
    suspend fun getTagRow(itemId: String, tag: String): ArticleTags?

    /** Every tag row of [itemId], applied, suggested and removed, by tag. */
    @Query("SELECT * FROM article_tags WHERE itemId = :itemId ORDER BY LOWER(tag)")
    fun observeTagRows(itemId: String): Flow<List<ArticleTags>>

    /** Every tag row of [itemIds] in any state, for merging pulled rows with the local ones. */
    @Query("SELECT * FROM article_tags WHERE itemId IN (:itemIds)")
    suspend fun getTagRowsForArticles(itemIds: List<String>): List<ArticleTags>

    @Upsert
    suspend fun upsertTagRows(rows: List<ArticleTags>)

    /** How many tag rows of [itemId] were changed on this phone and not sent yet. */
    @Query("SELECT COUNT(*) FROM article_tags WHERE itemId = :itemId AND pendingPush = 1")
    suspend fun countPendingTagRows(itemId: String): Int

    /**
     * Merge [pulled] tag rows of [itemIds] with the local rows and store the rows [merge] takes,
     * in one transaction, so a local tag change ([applyLocalTagChange]) cannot land between the
     * read of the local row and the write of the merged one and be overwritten. Returns the
     * rows taken.
     */
    @Transaction
    suspend fun mergeRemoteTagRows(
        itemIds: List<String>,
        pulled: List<ArticleTags>,
        merge: (local: ArticleTags?, remote: ArticleTags) -> ArticleTags?,
    ): List<ArticleTags> {
        if (pulled.isEmpty()) return emptyList()
        val local = getTagRowsForArticles(itemIds).associateBy { it.itemId to it.tag }
        val taken = pulled.mapNotNull { merge(local[it.itemId to it.tag], it) }
        if (taken.isNotEmpty()) upsertTagRows(taken)
        return taken
    }

    /**
     * Store a restored article whose remote version won, stamped as backed up at [stampedAt],
     * and merge its [tags] with the local rows, in one transaction. A tag change made on this
     * phone and not sent yet survives the merge, and the article version is then raised above
     * the stamp, so the next push still selects the article and sends the change. Returns the
     * tag rows taken.
     */
    @Transaction
    suspend fun restoreRemoteArticle(
        article: Article,
        stampedAt: Long,
        tags: List<ArticleTags>,
        merge: (local: ArticleTags?, remote: ArticleTags) -> ArticleTags?,
    ): List<ArticleTags> {
        upsertRestoredArticle(article, stampedAt)
        val taken = mergeRemoteTagRows(listOf(article.itemId), tags, merge)
        if (countPendingTagRows(article.itemId) > 0) bumpArticleVersion(article.itemId, stampedAt + 1)
        return taken
    }

    /**
     * Raise the article version for a local change: always later than the stored one, so the
     * push selects the article and a stamp of the old version no longer matches.
     */
    @Query("UPDATE article SET timeUpdated = MAX(:now, timeUpdated + 1) WHERE itemId = :itemId")
    suspend fun bumpArticleVersion(itemId: String, now: Long)

    /**
     * Store one tag change made on this phone, with the vocabulary entry it changes, and raise
     * the article version, in one transaction. Every local tag change goes through here, so
     * the push stamp cannot clear the push mark of a change it did not send
     * ([markBackedUpIfUnchanged]).
     */
    @Transaction
    suspend fun applyLocalTagChange(row: ArticleTags, vocabulary: TagVocabularyEntry?, now: Long) {
        upsertTagRows(listOf(row))
        if (vocabulary != null) upsertVocabulary(listOf(vocabulary))
        bumpArticleVersion(row.itemId, now)
    }

    @Query("SELECT * FROM tag_vocabulary WHERE name = :name")
    suspend fun getVocabularyEntry(name: String): TagVocabularyEntry?

    /** The local vocabulary, approved and pending, by name. */
    @Query("SELECT * FROM tag_vocabulary ORDER BY LOWER(name)")
    fun observeVocabulary(): Flow<List<TagVocabularyEntry>>

    /** Vocabulary entries changed on this phone and not sent yet, at most [limit]. */
    @Query("SELECT * FROM tag_vocabulary WHERE pendingPush = 1 ORDER BY name LIMIT :limit")
    suspend fun getPendingVocabulary(limit: Int): List<TagVocabularyEntry>

    @Upsert
    suspend fun upsertVocabulary(entries: List<TagVocabularyEntry>)

    /**
     * Merge [pulled] vocabulary entries with the local ones and store the entries [merge]
     * takes, in one transaction, so a local vocabulary change cannot land between the read and
     * the write and be overwritten. Returns the entries taken.
     */
    @Transaction
    suspend fun mergeRemoteVocabularyEntries(
        pulled: List<TagVocabularyEntry>,
        merge: (local: TagVocabularyEntry?, remote: TagVocabularyEntry) -> TagVocabularyEntry?,
    ): List<TagVocabularyEntry> {
        val taken = pulled.mapNotNull { merge(getVocabularyEntry(it.name), it) }
        if (taken.isNotEmpty()) upsertVocabulary(taken)
        return taken
    }

    /** Clear the push mark of [name] only while it still has the sent version [updatedAt]. */
    @Query("UPDATE tag_vocabulary SET pendingPush = 0 WHERE name = :name AND updatedAt = :updatedAt")
    suspend fun clearVocabularyPendingIfUnchanged(name: String, updatedAt: Long)

    /**
     * How many vocabulary entries still wait for a push with a change time at or before [at]:
     * the seeded entries of the upgrade that are not sent yet, when [at] is the seed time.
     */
    @Query("SELECT COUNT(*) FROM tag_vocabulary WHERE pendingPush = 1 AND updatedAt <= :at")
    suspend fun countPendingVocabularyAtOrBefore(at: Long): Int

    /**
     * Take the server's entry [remote] for [name] in place of the local one, not pending a push,
     * only while the local entry is still pending with the sent version [updatedAt]. With no
     * readable server entry it only clears the push mark. A change made on this phone since the
     * send is kept as it is.
     */
    @Transaction
    suspend fun takeRemoteVocabularyIfUnchanged(name: String, updatedAt: Long, remote: TagVocabularyEntry?) {
        val local = getVocabularyEntry(name) ?: return
        if (!local.pendingPush || local.updatedAt != updatedAt) return
        if (remote != null) {
            upsertVocabulary(listOf(remote.copy(name = name, pendingPush = false)))
        } else {
            clearVocabularyPendingIfUnchanged(name, updatedAt)
        }
    }

    /** The stored position of the pull [name]; null before its first pull. */
    @Query("SELECT value FROM sync_cursor WHERE name = :name")
    suspend fun getCursor(name: String): Long?

    @Upsert
    suspend fun setCursor(cursor: SyncCursor)

    /** Forget the stored position [name]. */
    @Query("DELETE FROM sync_cursor WHERE name = :name")
    suspend fun deleteCursor(name: String)

    /** Live articles added after [since], newest first, at most [limit]: the articles the tag pull reads. */
    @Query("SELECT itemId FROM article WHERE deleted_at IS NULL AND timeAdded > :since ORDER BY timeAdded DESC LIMIT :limit")
    suspend fun getRecentLiveArticleIds(since: Long, limit: Int): List<String>

    /**
     * The live articles saved at or before [atOrBefore], newest first: the articles a full tag
     * restore reads, from where it stopped.
     */
    @Query("SELECT itemId, timeAdded FROM article WHERE deleted_at IS NULL AND timeAdded <= :atOrBefore ORDER BY timeAdded DESC")
    suspend fun getLiveArticleKeys(atOrBefore: Long): List<LiveArticleKey>

    /**
     * Rows whose current version Firestore has not confirmed: unsent edits, unsent
     * deletes and rows skipped after MAX_SYNC_FAILURES. Restore and push stamp the
     * article's sync_state row, so their rows are not counted. A deleted row that was never
     * backed up counts until the never-backed-up sweep sends its deletion.
     */
    @Query(ArticleSql.COUNT_UNSYNCED)
    suspend fun countUnsyncedChanges(): Int

    @Query("DELETE FROM article_tags")
    suspend fun wipeArticleTags()

    @Query("DELETE FROM article_images")
    suspend fun wipeArticleImages()

    @Query("DELETE FROM article_videos")
    suspend fun wipeArticleVideos()

    @Query("DELETE FROM article_authors")
    suspend fun wipeArticleAuthors()

    @Query("DELETE FROM DomainMetadata")
    suspend fun wipeDomainMetadata()

    @Query("DELETE FROM local_archive")
    suspend fun wipeLocalArchives()

    @Query("DELETE FROM article")
    suspend fun wipeArticles()

    @Query("DELETE FROM sync_state")
    suspend fun wipeSyncState()

    @Query("DELETE FROM tag_vocabulary")
    suspend fun wipeTagVocabulary()

    @Query("DELETE FROM sync_cursor")
    suspend fun wipeSyncCursors()

    /**
     * Delete every table in one transaction. article_fts empties through Room's
     * content triggers on article. A new table gets its delete here.
     */
    @Transaction
    suspend fun wipeAllLocalData() {
        wipeSyncState()
        wipeSyncCursors()
        wipeTagVocabulary()
        wipeArticleTags()
        wipeArticleImages()
        wipeArticleVideos()
        wipeArticleAuthors()
        wipeDomainMetadata()
        wipeLocalArchives()
        wipeArticles()
    }

    @Upsert
    suspend fun insertArticleAuthors(items: List<ArticleAuthors>)

    /** Image rows of [itemIds] in one IN-query, as [getTagsForArticles] does for tags. */
    @Query(ArticleSql.IMAGES_FOR_ARTICLES)
    suspend fun getImagesForArticles(itemIds: List<String>): List<ArticleImages>

    /** Author rows of [itemIds] in one IN-query. */
    @Query(ArticleSql.AUTHORS_FOR_ARTICLES)
    suspend fun getAuthorsForArticles(itemIds: List<String>): List<ArticleAuthors>

    /** Video rows of [itemIds] in one IN-query. */
    @Query(ArticleSql.VIDEOS_FOR_ARTICLES)
    suspend fun getVideosForArticles(itemIds: List<String>): List<ArticleVideos>

    /**
     * Upsert image, author and video rows in one transaction. The restore path uses it:
     * it does not touch the article, so a restore never causes a push back.
     */
    @Transaction
    suspend fun insertArticleRows(
        images: List<ArticleImages>,
        authors: List<ArticleAuthors>,
        videos: List<ArticleVideos> = emptyList(),
    ) {
        if (images.isNotEmpty()) insertArticleImages(images)
        if (authors.isNotEmpty()) insertArticleAuthors(authors)
        if (videos.isNotEmpty()) insertArticleVideos(videos)
    }

    /** Raise the article's `timeUpdated` to [now] (never lower it). */
    @Query("UPDATE article SET timeUpdated = MAX(timeUpdated, :now) WHERE itemId = :itemId")
    suspend fun touchArticle(itemId: String, now: Long)

    /**
     * Store image and author rows made on this device and raise the article's
     * `timeUpdated` to [now] in one transaction, so the next push sends the article
     * with its rows. Row ids must be unique per article: `article_authors` keys rows
     * by `authorId` alone.
     */
    @Transaction
    suspend fun addLocalArticleRows(
        itemId: String,
        images: List<ArticleImages>,
        authors: List<ArticleAuthors>,
        now: Long,
    ) {
        insertArticleRows(images, authors)
        touchArticle(itemId, now)
    }

    @Upsert
    suspend fun insertDomainMetadata(item: DomainMetadata)

    /**
     * Full-text search. [match] is an FTS5 match string from `FtsMatchQuery`; results come best
     * first by bm25, deleted articles are excluded, and at most [limit] rows return.
     */
    @SuppressWarnings(RoomWarnings.QUERY_MISMATCH)
    @Query(ArticleSql.SEARCH_RANKED)
    suspend fun searchArticlesRanked(match: String, limit: Int): List<ArticleItem>

    /**
     * Return articles that have never been successfully backed up to Firestore (no
     * [SyncState.backedUpAt], or no sync_state row), deleted ones included so their deletion
     * reaches Firestore, in (timeUpdated, itemId) order. Returns the first [limit] rows
     * only: the sweep stamps what it pushes, so the next call returns the next batch.
     * Skips rows that failed MAX_SYNC_FAILURES runs.
     */
    @Query(ArticleSql.NEVER_BACKED_UP)
    suspend fun getArticlesNeverBackedUp(limit: Int): List<Article>

    /**
     * Count of articles matching the [getArticlesNeverBackedUp] predicate — the
     * backlog the reconciliation sweep is about to drain. Skips rows that failed MAX_SYNC_FAILURES runs.
     */
    @Query(ArticleSql.COUNT_NEVER_BACKED_UP)
    suspend fun countArticlesNeverBackedUp(): Int

    /** The sync bookkeeping of [itemId]; null when the article was never stamped or struck. */
    @Query("SELECT * FROM sync_state WHERE itemId = :itemId")
    suspend fun getSyncState(itemId: String): SyncState?

    @Upsert
    suspend fun upsertSyncState(state: SyncState)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSyncStatesIfAbsent(states: List<SyncState>)

    @Query("SELECT timeUpdated FROM article WHERE itemId = :itemId")
    suspend fun getTimeUpdated(itemId: String): Long?

    /**
     * Stamp a successful push of the version [pushedTimeUpdated]: it becomes the article's
     * backed-up stamp in sync_state, and the failed-push counter goes back to 0, only while
     * the row still has that version. An edit committed after the push read the row changed
     * `timeUpdated`, so the row stays unsynced and the next push sends the edit. Returns the
     * number of rows stamped (0 or 1). Writes only sync_state and the tag rows' push mark, so
     * the search index is untouched.
     *
     * The stamp also clears the push mark of the article's tag rows: every local tag change
     * raises the article version ([applyLocalTagChange]), so a tag change made after the push
     * read the article fails the version check here and stays marked.
     */
    @Transaction
    suspend fun markBackedUpIfUnchanged(itemId: String, pushedTimeUpdated: Long): Int {
        if (getTimeUpdated(itemId) != pushedTimeUpdated) return 0
        upsertSyncState(SyncState(itemId, pushedTimeUpdated, 0))
        clearTagPushMarks(itemId)
        return 1
    }

    @Query("UPDATE article_tags SET pendingPush = 0 WHERE itemId = :itemId AND pendingPush = 1")
    suspend fun clearTagPushMarks(itemId: String)

    @Query("UPDATE sync_state SET sync_failures = sync_failures + 1 WHERE itemId IN (:itemIds)")
    suspend fun bumpSyncFailures(itemIds: List<String>)

    /** Count one more failed push run for each of [itemIds]; writes only sync_state. */
    @Transaction
    suspend fun incrementSyncFailures(itemIds: List<String>) {
        insertSyncStatesIfAbsent(itemIds.map { SyncState(it) })
        bumpSyncFailures(itemIds)
    }

    /**
     * Record the outcome of one push in one transaction: stamp each [succeeded] row with the
     * version that was sent (itemId to the `timeUpdated` it was pushed with, see
     * [markBackedUpIfUnchanged]) and add a strike to the [failed] rows. The only place a
     * push stamps the backed-up time.
     */
    @Transaction
    suspend fun recordPushResults(succeeded: Map<String, Long>, failed: List<String>) {
        for ((itemId, pushedTimeUpdated) in succeeded) markBackedUpIfUnchanged(itemId, pushedTimeUpdated)
        if (failed.isNotEmpty()) incrementSyncFailures(failed)
    }

    /**
     * Articles the sync skips after MAX_SYNC_FAILURES failed runs, deleted rows included
     * (an unsent delete is an unsynced change).
     */
    @Query(ArticleSql.SYNC_FAILURE_COUNT)
    fun observeSyncFailureCount(): Flow<Int>

    @Query("UPDATE article SET timeUpdated = MAX(timeUpdated, :now) WHERE itemId IN (SELECT itemId FROM sync_state WHERE sync_failures >= $MAX_SYNC_FAILURES)")
    suspend fun touchSkippedArticles(now: Long)

    @Query("UPDATE sync_state SET sync_failures = 0 WHERE sync_failures >= $MAX_SYNC_FAILURES AND itemId IN (SELECT itemId FROM article)")
    suspend fun clearSkippedCounters(): Int

    /**
     * Clear the counter on every skipped article and raise its `timeUpdated` to [now],
     * so the next push sends it even though last sync has moved past it.
     * Returns the number of rows reset.
     */
    @Transaction
    suspend fun resetSyncFailures(now: Long): Int {
        touchSkippedArticles(now)
        return clearSkippedCounters()
    }

    /**
     * Store an article that came from Firestore and stamp it backed up at [stampedAt] with 0
     * strikes, in one transaction.
     */
    @Transaction
    suspend fun upsertRestoredArticle(article: Article, stampedAt: Long) {
        upsertArticle(article)
        upsertSyncState(SyncState(article.itemId, stampedAt, 0))
    }

    /**
     * Atomically upserts a batch of articles together with all their associated data
     * (images, videos, tags, authors, domain metadata) in a single database transaction.
     *
     * [articles] must be the already-transformed list (normalized URL, cleared
     * deletedAt/archivedAt, updated timeUpdated) that corresponds positionally to
     * [dataList]. The caller owns the Article transformation; this method owns the
     * atomicity guarantee.
     *
     * Mirrors the [@Transaction] pattern used by [upsertNewArticle].
     */
    @Transaction
    suspend fun upsertArticlesWithAssociatedData(
        articles: List<Article>,
        dataList: List<ArticleData>,
    ) {
        upsertArticles(articles)
        dataList.forEach { datum ->
            insertArticleImages(datum.images)
            insertArticleVideos(datum.videos)
            insertArticleTags(datum.tags)
            insertArticleAuthors(datum.authors)
            datum.domainMetadata?.let { insertDomainMetadata(it) }
        }
    }

    /**
     * Puts an article that was deleted or archived back in the library, with everything it had. The
     * new time is always later than the stored one, as in [clearDeleted], so the sync sends it.
     */
    @Query(
        """
        UPDATE article
        SET deleted_at = NULL,
            archived_at = NULL,
            timeUpdated = MAX(:now, timeUpdated + 1)
        WHERE itemId = :itemId
        """
    )
    suspend fun bringBack(itemId: String, now: Long)

    /**
     * Stores [newArticle], or brings back the stored article with the same address as it is: its
     * title, text, details and sync bookkeeping stay. The stored article is found by the normalized
     * address, else by the address or the given address as they were typed.
     */
    @Transaction
    suspend fun upsertNewArticle(newArticle: Article): SavedArticle {
        val addresses = with(newArticle) { listOfNotNull(normalizedUrl, url, givenUrl) }.distinct()
        val stored = addresses.firstOrNull()?.let { getArticleByNormalizedUrl(it) }
            ?: addresses.firstNotNullOfOrNull { getArticleByUrl(it) }
        if (stored == null) {
            upsertArticle(newArticle)
            return SavedArticle(newArticle.itemId, alreadySaved = false)
        }
        bringBack(stored.itemId, newArticle.timeAdded)
        return SavedArticle(stored.itemId, alreadySaved = stored.deletedAt == null)
    }
}
