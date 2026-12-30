package com.jayteealao.trails.data.archive

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.common.retryWithBackoff
import com.jayteealao.trails.BuildConfig
import com.jayteealao.trails.common.di.ApplicationScope
import com.jayteealao.trails.common.di.dispatchers.Dispatcher
import com.jayteealao.trails.common.di.dispatchers.TrailsDispatchers
import com.jayteealao.trails.data.local.LocalFolders
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.di.ARCHIVE_LINKS_BASE_KEY
import com.jayteealao.trails.di.DEFAULT_ARCHIVE_LINKS_URL
import com.jayteealao.trails.network.ArchiveUrlService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** One archive of the shared article on the server: its [status] and, once written, its [gcsPath]. */
data class ArchiveStatus(val status: String, val gcsPath: String?) {
    /** The archive is written on the server, so the app downloads it. */
    val isReady: Boolean get() = status == "success" && gcsPath != null
}

data class WargMetadata(
    val title: String?,
    val excerpt: String?,
    val byline: String?,
    val wordCount: Int?,
    /**
     * Page lead image (`metadata.lead_image`), http(s) only; null when Warg found
     * none or the doc predates the field.
     */
    val leadImage: String? = null,
)

/**
 * How long a run may stay processing before the server's status rule counts it as dead: the
 * stuck timeout of `deriveStatus` in the article-writer package (STUCK_TIMEOUT_MS).
 */
internal const val STALLED_RUN_MS = 45L * 60 * 1000
private const val PROCESSING_STATUS = "processing"
/** What a dead run reads as: a failure the server runs again. */
private const val STALLED_RUN_STATUS = "failed"

private const val MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024 // 50MB
private const val THUMBNAIL_SIZE = 160
private const val THUMBNAIL_QUALITY = 80

/** Server-written field on users/{uid}/articles/{itemId} naming the shared article id. */
private const val CANONICAL_ID_FIELD = "canonicalId"

/** Preferences file of the background metadata pass: per article, "checks:lastCheckAt". */
private const val WARG_METADATA_PREFS = "warg_metadata_checks"

/** Articles the background metadata pass checks per call (one or two reads each). */
private const val WARG_METADATA_PASS_LIMIT = 10

/** Candidates read per call; most are skipped while their next check is not due. */
private const val WARG_METADATA_CANDIDATES = 100

@Singleton
class ArchiveService @Inject constructor(
    private val firestore: FirebaseFirestore,
    private val auth: FirebaseAuth,
    private val okHttpClient: OkHttpClient,
    private val archiveUrlService: ArchiveUrlService,
    private val remoteConfig: FirebaseRemoteConfig,
    private val localArchiveDao: LocalArchiveDao,
    private val articleDao: ArticleDao,
    private val application: Application,
    @Dispatcher(TrailsDispatchers.IO) private val ioDispatcher: CoroutineDispatcher,
    @ApplicationScope private val appScope: CoroutineScope,
) : ArchiveDownloads {
    private val archivesDir: File
        get() = File(application.filesDir, LocalFolders.ARCHIVES_DIR)

    /** The downloads of the archives, each on its own in the app scope. */
    private val downloads = ArchiveDownloadScheduler(appScope)

    override suspend fun cancelAll() = downloads.cancelAll()

    // ── Shared-article id resolver ──────────────────────────────────────
    //
    // The server records which shared article (articles/{id}) a user's article
    // links to in the `canonicalId` field of users/{uid}/articles/{itemId}. The
    // app only reads that field, live from Firestore; it is never stored locally
    // and never written by the app. Until the server has written it, the shared
    // id falls back to the user's own itemId.

    private fun userArticleRef(uid: String, itemId: String) =
        firestore.collection("users").document(uid)
            .collection("articles").document(itemId)

    /**
     * One-shot resolve of the shared article id for [itemId]: the server-written
     * `canonicalId` when present and non-blank, else [itemId]. A missing user,
     * a failed read or a missing field all fall back to [itemId].
     */
    internal suspend fun sharedArticleId(itemId: String): String {
        val uid = auth.currentUser?.uid ?: return itemId
        return try {
            val snapshot = userArticleRef(uid, itemId).get().await()
            (snapshot.get(CANONICAL_ID_FIELD) as? String)?.takeIf { it.isNotBlank() } ?: itemId
        } catch (e: FirebaseFirestoreException) {
            Timber.w(e, "sharedArticleId($itemId) — user doc read failed (${e.code}), using itemId")
            itemId
        }
    }

    /**
     * Live raw `canonicalId` of the user's article doc. Emits null when the
     * field is absent, when the listener errors, or when no user is signed in.
     */
    private fun observeCanonicalId(itemId: String): Flow<String?> {
        val uid = auth.currentUser?.uid ?: return flowOf(null)
        return callbackFlow {
            val registration = userArticleRef(uid, itemId).addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Timber.w(error, "observeCanonicalId($itemId) — listener error, falling back to itemId")
                    trySend(null)
                    return@addSnapshotListener
                }
                trySend(snapshot?.get(CANONICAL_ID_FIELD) as? String)
            }
            awaitClose { registration.remove() }
        }
    }

    // ── a) Firestore document listener ──────────────────────────────────

    /**
     * Live archive map for the user's article [itemId], read from the shared
     * article the server linked it to. Follows the user doc's `canonicalId`:
     * when the server writes or changes it while the view is open, the listener
     * moves to the new shared article with no restart. Until the field exists,
     * the shared id is [itemId].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeRemoteArchives(itemId: String): Flow<Map<String, ArchiveStatus>> =
        observeCanonicalId(itemId)
            .distinctUntilChanged()
            .flatMapLatest { raw ->
                observeSharedArchives(itemId, raw?.takeIf { it.isNotBlank() } ?: itemId)
            }

    /**
     * Snapshot listener on articles/{sharedId}. Any error, a denied read
     * included (the read is denied until the server links the user's article),
     * logs and emits an empty map, then listens again after [retryWithBackoff]
     * while the caller collects: a Firestore listener sends nothing after an
     * error. A missing doc also emits an empty map.
     */
    private fun observeSharedArchives(
        itemId: String,
        sharedId: String,
    ): Flow<Map<String, ArchiveStatus>> = callbackFlow {
        Timber.d("observeRemoteArchives($itemId) — attaching listener on shared id $sharedId")
        val registration = firestore.collection("articles").document(sharedId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Timber.e(error, "observeRemoteArchives($itemId) — shared id $sharedId listener error (${error.code}), emitting empty")
                    trySend(emptyMap())
                    close(error)
                    return@addSnapshotListener
                }
                if (snapshot == null || !snapshot.exists()) {
                    Timber.d("observeRemoteArchives($itemId) — shared id $sharedId doc missing or null, emitting empty")
                    trySend(emptyMap())
                    return@addSnapshotListener
                }

                val archives = mutableMapOf<String, ArchiveStatus>()
                @Suppress("UNCHECKED_CAST")
                val archivesMap = snapshot.get("archives") as? Map<String, Map<String, Any>> ?: emptyMap()
                for ((key, value) in archivesMap) {
                    val status = value["status"] as? String ?: continue
                    val gcsPath = value["gcs_path"] as? String
                    archives[key] = ArchiveStatus(status, gcsPath)
                }
                Timber.d("observeRemoteArchives($itemId) — shared id $sharedId — emitting ${archives.size} archives: ${archives.map { "${it.key}=${it.value.status}" }}")
                trySend(archives)
            }
        awaitClose {
            Timber.d("observeRemoteArchives($itemId) — listener on shared id $sharedId removed")
            registration.remove()
        }
    }.retryWithBackoff("observeRemoteArchives($itemId)")

    /**
     * Live status of the shared article that the user's article [itemId] is linked to, following
     * `canonicalId` as [observeRemoteArchives] does: `pending`, `processing`, `complete`,
     * `partial`, `failed` or `abandoned` (`shared-types/WargMetadata.md`). Null when the doc is
     * missing, has no status, or cannot be read.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeArticleStatus(itemId: String): Flow<String?> =
        observeCanonicalId(itemId)
            .distinctUntilChanged()
            .flatMapLatest { raw ->
                observeSharedStatus(itemId, raw?.takeIf { it.isNotBlank() } ?: itemId)
            }
            .distinctUntilChanged()

    /**
     * Snapshot listener on the `status` of articles/{sharedId}; any error logs and sends null,
     * then listens again after [retryWithBackoff] while the caller collects.
     * A run stored as `processing` that started more than [STALLED_RUN_MS] ago has died, as the
     * server's status rule says, so it reads as `failed` from then on, and can be retried.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeSharedStatus(itemId: String, sharedId: String): Flow<String?> = callbackFlow {
        val registration = firestore.collection("articles").document(sharedId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    Timber.e(error, "observeArticleStatus($itemId) — shared id $sharedId listener error (${error.code}), no status")
                    trySend(null)
                    close(error)
                    return@addSnapshotListener
                }
                trySend(snapshot?.takeIf { it.exists() }?.let(::storedStatusOf))
            }
        awaitClose { registration.remove() }
    }.retryWithBackoff("observeArticleStatus($itemId)").transformLatest { stored ->
        val startedAt = stored?.processingStartedAtMs
        if (stored?.status != PROCESSING_STATUS || startedAt == null) {
            emit(stored?.status)
            return@transformLatest
        }
        val left = startedAt + STALLED_RUN_MS - System.currentTimeMillis()
        if (left > 0) {
            emit(PROCESSING_STATUS)
            delay(left)
        }
        emit(STALLED_RUN_STATUS)
    }

    private fun storedStatusOf(snapshot: DocumentSnapshot) = StoredStatus(
        status = snapshot.getString("status"),
        // A start time of another type is no start time.
        processingStartedAtMs = runCatching { snapshot.getTimestamp("processing_started_at") }
            .getOrNull()?.toDate()?.time,
    )

    private data class StoredStatus(val status: String?, val processingStartedAtMs: Long?)

    // ── b) Download archive from GCS → store locally ────────────────────

    /**
     * Download and store [type] of [itemId]. [shared] is the result of the link call that a sync
     * made for all of its downloads; without it, the download asks for its own link.
     */
    internal suspend fun downloadAndStoreArchive(
        itemId: String,
        type: ArchiveType,
        shared: Deferred<Map<String, ArchiveLink>>? = null,
    ): LocalArchive? = withContext(ioDispatcher) {
        Timber.d("downloadAndStore($itemId, ${type.archiveKey}) — fetching via signed URL")

        val rawBytes = downloadArchive(itemId, type.archiveKey, shared)
        if (rawBytes == null) {
            Timber.w("downloadAndStore($itemId, ${type.archiveKey}) — download returned null, skipping")
            return@withContext null
        }
        val isAlreadyGzipped = isGzipped(rawBytes)
        Timber.d(
            "downloadAndStore($itemId, ${type.archiveKey}) — got ${rawBytes.size} bytes, " +
                if (isAlreadyGzipped) "stored as sent" else "compressed",
        )

        val compressedBytes: ByteArray
        val originalSize: Long

        if (isAlreadyGzipped) {
            // The gzip body is stored as it came; its trailer gives the page size, with no unzip.
            val size = gzipOriginalSize(rawBytes)
            if (size == null || size > MAX_DOWNLOAD_BYTES) {
                Timber.w("downloadAndStore($itemId, ${type.archiveKey}) — gzip body of ${rawBytes.size} bytes, page size $size, not stored")
                return@withContext null
            }
            compressedBytes = rawBytes
            originalSize = size
        } else {
            originalSize = rawBytes.size.toLong()
            compressedBytes = gzipCompress(rawBytes)
        }

        val localDir = File(archivesDir, itemId)
        localDir.mkdirs()
        val localFile = File(localDir, type.localFilename)
        localFile.writeBytes(compressedBytes)

        val relativePath = "archives/$itemId/${type.localFilename}"
        val archive = LocalArchive(
            itemId = itemId,
            archiveKey = type.archiveKey,
            localPath = relativePath,
            compressedSizeBytes = compressedBytes.size.toLong(),
            originalSizeBytes = originalSize,
            downloadedAt = System.currentTimeMillis(),
            status = "complete",
        )
        localArchiveDao.upsert(archive)
        Timber.d("Stored archive ${type.archiveKey} for $itemId (${compressedBytes.size} bytes)")
        archive
    }

    // ── c) Read local archive content ───────────────────────────────────

    /**
     * The page text of the stored archive [type] of [itemId], unzipped, or null when there is
     * none. A file that cannot be unzipped is deleted with its row, so the archive no longer
     * counts as on the phone and the next sync downloads it again.
     */
    suspend fun readArchiveText(itemId: String, type: ArchiveType): String? =
        withContext(ioDispatcher) {
            val localFile = getLocalArchiveFile(itemId, type) ?: return@withContext null
            val bytes = try {
                localFile.readBytes()
            } catch (e: java.io.IOException) {
                Timber.w(e, "readArchiveText($itemId, ${type.archiveKey}) — failed to read local file")
                return@withContext null
            }
            val decompressed = try {
                decompress(bytes)
            } catch (e: java.io.IOException) {
                Timber.w(e, "readArchiveText($itemId, ${type.archiveKey}) — stored file cannot be unzipped, deleting it")
                localFile.delete()
                localArchiveDao.delete(itemId, type.archiveKey)
                return@withContext null
            }
            if (decompressed == null) {
                Timber.d("readArchiveText($itemId, ${type.archiveKey}) — decompression failed")
                return@withContext null
            }
            String(decompressed, Charsets.UTF_8)
        }

    fun getLocalArchiveFile(itemId: String, type: ArchiveType): File? {
        val file = File(archivesDir, "$itemId/${type.localFilename}")
        return if (file.exists()) file else null
    }

    // ── d) Download all available archives for an article ───────────────

    /**
     * Start a download for each archive of [itemId] that is ready on the server and
     * not on disk. Each archive downloads and is stored on its own: every text archive
     * at once, then the heavy ones once the text downloads have ended; the call does
     * not wait for any download, so a large archive never holds back the text. A heavy
     * archive that the person taps skips the wait for the text (see [prioritizeDownload]).
     * Watch the running and failed downloads with [observeDownloads].
     *
     * One link call serves the downloads that this sync started: it asks for the links of
     * all of them at once, and each download takes its own link from the result, so a key
     * that the call refused fails alone. An archive already downloading is not asked for.
     */
    suspend fun syncArchives(
        itemId: String,
        remoteArchives: Map<String, ArchiveStatus>,
    ) {
        Timber.d("syncArchives($itemId) — evaluating ${remoteArchives.size} remote archives")
        val missing = remoteArchives.mapNotNull { (key, status) ->
            val type = ArchiveType.fromArchiveKey(key)
            if (type == null) {
                Timber.d("syncArchives($itemId) — skip $key (not in ArchiveType enum)")
                return@mapNotNull null
            }
            if (!status.isReady) {
                Timber.d("syncArchives($itemId) — skip ${type.archiveKey} (status=${status.status}, hasPath=${status.gcsPath != null})")
                return@mapNotNull null
            }

            // Check if already downloaded and file exists on disk
            val existing = localArchiveDao.getArchive(itemId, key)
            if (existing != null) {
                val file = File(archivesDir, "$itemId/${type.localFilename}")
                if (file.exists()) {
                    Timber.d("syncArchives($itemId) — skip ${type.archiveKey} (already on disk)")
                    return@mapNotNull null
                }
                Timber.d("syncArchives($itemId) — ${type.archiveKey} in Room but file missing, re-downloading")
            }

            type
        }.sortedByDescending { it.providesText }
        val links = CompletableDeferred<Map<String, ArchiveLink>>()
        val started = missing.filter { type ->
            downloads.start(itemId, type) {
                val start = System.nanoTime()
                downloadAndStoreArchive(itemId, type, links).also {
                    Timber.d("syncArchives($itemId) — ${type.archiveKey} ${if (it != null) "stored" else "failed"} after ${(System.nanoTime() - start) / 1_000_000} ms")
                }
            }
        }
        if (started.isEmpty()) {
            links.complete(emptyMap())
            return
        }
        val keys = started.map { it.archiveKey }
        appScope.launch {
            links.complete(
                try {
                    fetchArchiveLinks(itemId, keys)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "syncArchives($itemId) — archive links call failed")
                    emptyMap()
                },
            )
        }.invokeOnCompletion {
            // A cancelled or failed call still releases every download waiting for it, as failed.
            links.complete(emptyMap())
        }
    }

    /** Downloads of [itemId] that are running or failed, by archive key. A stored archive is absent. */
    fun observeDownloads(itemId: String): Flow<Map<String, ArchiveDownload>> = downloads.observe(itemId)

    /**
     * Moves the download of the heavy archive [type] of [itemId] to the front, when the person
     * taps its tab. It never starts a download; returns true when one was waiting.
     */
    fun prioritizeDownload(itemId: String, type: ArchiveType): Boolean = downloads.prioritize(itemId, type)

    // ── One-shot shared article read ────────────────────────────────────

    /**
     * Read the shared article doc for the user's article [itemId], resolved
     * through [sharedArticleId]. Returns null on a failed read (a denied read
     * included) with no write and no retry; callers surface a graceful
     * unavailable state and never crash.
     */
    private suspend fun getSharedArticleDoc(itemId: String): DocumentSnapshot? {
        val sharedId = sharedArticleId(itemId)
        return try {
            firestore.collection("articles").document(sharedId).get().await()
        } catch (e: FirebaseFirestoreException) {
            Timber.w(e, "getSharedArticleDoc($itemId) — shared id $sharedId read failed (${e.code}), surfacing unavailable")
            null
        }
    }

    // ── e) Screenshot → image fallback ──────────────────────────────────

    suspend fun applyScreenshotAsImage(itemId: String) = withContext(ioDispatcher) {
        // Check if article already has an image
        val article = articleDao.getArticleById(itemId)
        if (article != null && !article.image.isNullOrBlank()) return@withContext

        // Fetch remote archive status to get screenshot gcs_path
        val doc = getSharedArticleDoc(itemId) ?: return@withContext
        if (!doc.exists()) return@withContext

        @Suppress("UNCHECKED_CAST")
        val screenshotEntry = (doc.get("archives") as? Map<String, Map<String, Any>>)
            ?.get("screenshot") ?: return@withContext

        val status = screenshotEntry["status"] as? String
        val gcsPath = screenshotEntry["gcs_path"] as? String
        // gcs_path presence is the readiness signal; the object is fetched via
        // the scoped signed-URL path, not the gs:// path directly.
        if (status != "success" || gcsPath == null) return@withContext

        // Download screenshot PNG transiently
        val rawBytes = downloadArchive(itemId, "screenshot")
        if (rawBytes == null) {
            Timber.d("applyScreenshotAsImage($itemId) — screenshot download returned null")
            return@withContext
        }

        // Detect and decompress if gzipped
        val pngBytes = if (isGzipped(rawBytes)) {
            val decompressed = decompress(rawBytes)
            if (decompressed == null) {
                Timber.d("applyScreenshotAsImage($itemId) — screenshot decompression failed")
                return@withContext
            }
            decompressed
        } else {
            rawBytes
        }

        // Downscale to thumbnail
        val original = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
            ?: return@withContext
        val scaled = Bitmap.createScaledBitmap(original, THUMBNAIL_SIZE, THUMBNAIL_SIZE, true)
        original.recycle()

        val jpegStream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_QUALITY, jpegStream)
        scaled.recycle()

        val base64 = Base64.encodeToString(jpegStream.toByteArray(), Base64.NO_WRAP)
        val dataUri = "data:image/jpeg;base64,$base64"

        articleDao.updateImage(itemId, dataUri)
        Timber.d("Applied screenshot as image for $itemId (${jpegStream.size()} bytes thumbnail)")
    }

    // ── f) Metadata fetch ───────────────────────────────────────────────

    suspend fun fetchWargMetadata(itemId: String): WargMetadata? = withContext(ioDispatcher) {
        val doc = getSharedArticleDoc(itemId) ?: return@withContext null
        if (!doc.exists()) return@withContext null

        @Suppress("UNCHECKED_CAST")
        val metadata = doc.get("metadata") as? Map<String, Any> ?: return@withContext null

        WargMetadata(
            title = metadata["title"] as? String,
            excerpt = metadata["excerpt"] as? String,
            byline = metadata["byline"] as? String,
            wordCount = (metadata["word_count"] as? Number)?.toInt(),
            leadImage = (metadata["lead_image"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    // ── g) Metadata → image and author rows ─────────────────────────────

    /**
     * Turn the Warg metadata of [itemId] into its lead-image row and byline row
     * and choose the article image (lead image first, archived screenshot when
     * there is none). Writes only missing or changed rows; the row write raises
     * `timeUpdated`, so the next push carries the rows. A repeat run with the same
     * metadata writes nothing. A missing or deleted article, or no metadata, is a
     * no-op.
     */
    suspend fun applyWargMetadata(itemId: String) {
        applyWargMetadataIfPresent(itemId)
    }

    /** [applyWargMetadata], returning true when Warg metadata for [itemId] was found. */
    private suspend fun applyWargMetadataIfPresent(itemId: String): Boolean = withContext(ioDispatcher) {
        val article = articleDao.getArticleById(itemId) ?: return@withContext false
        if (article.deletedAt != null) return@withContext false
        val metadata = fetchWargMetadata(itemId) ?: return@withContext false

        val plan = planWargRows(
            itemId = itemId,
            metadata = metadata,
            currentImage = article.image,
            existingImages = articleDao.getImagesForArticles(listOf(itemId)),
            existingAuthors = articleDao.getAuthorsForArticles(listOf(itemId)),
        )
        when (val choice = plan.image) {
            is ImageChoice.UseLeadImage -> articleDao.updateImage(itemId, choice.url)
            ImageChoice.UseScreenshot -> applyScreenshotAsImage(itemId)
            ImageChoice.Keep -> Unit
        }
        if (plan.images.isNotEmpty() || plan.authors.isNotEmpty()) {
            articleDao.addLocalArticleRows(itemId, plan.images, plan.authors, System.currentTimeMillis())
        }
        Timber.d(
            "applyWargMetadata($itemId) — lead=${if (usableLeadImage(metadata.leadImage) != null) "present" else "absent"} " +
                "byline=${if (metadata.byline.isNullOrBlank()) "absent" else "present"} " +
                "rows=${plan.images.size + plan.authors.size} image=${plan.image::class.simpleName}",
        )
        true
    }

    /**
     * Apply Warg metadata to recently saved articles that have no lead-image or byline row
     * yet, so an article gets its rows after Warg archives it even if it is never opened.
     * Checks at most [limit] articles per call; each article is checked a few times with
     * growing waits ([wargMetadataCheckDue]) and not again once its metadata was found.
     * Returns the number of articles whose metadata was found.
     */
    suspend fun applyMissingWargMetadata(
        now: Long = System.currentTimeMillis(),
        limit: Int = WARG_METADATA_PASS_LIMIT,
    ): Int = withContext(ioDispatcher) {
        if (auth.currentUser == null) return@withContext 0
        val prefs = application.getSharedPreferences(WARG_METADATA_PREFS, Context.MODE_PRIVATE)
        val since = now - WARG_METADATA_WINDOW_MS
        val candidates = articleDao.getRecentArticlesWithoutWargRows(since, WARG_METADATA_CANDIDATES)
        val editor = prefs.edit()
        // Forget articles that left the window or got their rows.
        prefs.all.keys.filter { it !in candidates }.forEach { editor.remove(it) }
        var checked = 0
        var found = 0
        for (itemId in candidates) {
            if (checked >= limit) break
            val (checks, lastAt) = parseChecks(prefs.getString(itemId, null))
            if (!wargMetadataCheckDue(checks, lastAt, now)) continue
            checked++
            val present = try {
                applyWargMetadataIfPresent(itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "applyMissingWargMetadata($itemId) failed")
                false
            }
            if (present) found++
            val nextChecks = if (present) WARG_METADATA_MAX_CHECKS else checks + 1
            editor.putString(itemId, "$nextChecks:$now")
        }
        editor.apply()
        if (checked > 0) Timber.d("applyMissingWargMetadata — checked=$checked found=$found")
        found
    }

    private fun parseChecks(value: String?): Pair<Int, Long> {
        val parts = value?.split(':') ?: return 0 to 0L
        val checks = parts.getOrNull(0)?.toIntOrNull() ?: return 0 to 0L
        return checks to (parts.getOrNull(1)?.toLongOrNull() ?: 0L)
    }

    // ── Scoped archive download via per-user signed links ───────────────

    /** The time now, in epoch milliseconds; tests replace it to move a link's expiry. */
    internal var clock: () -> Long = System::currentTimeMillis

    private fun archiveLinksEndpoint(): String {
        // Debug-only override (a Gradle property) points the signed-link request
        // at a local stub for emulator runs; release builds always use remote config.
        val base = BuildConfig.SIGNED_URL_BASE_OVERRIDE.takeIf { BuildConfig.DEBUG && it.isNotBlank() }
            ?: remoteConfig.getString(ARCHIVE_LINKS_BASE_KEY).ifBlank { DEFAULT_ARCHIVE_LINKS_URL }
        return "$base/links"
    }

    /**
     * Ask the `archiveLinks` function once for the signed links of [keys] of [itemId], with the
     * signed-in user's Firebase ID token. The function checks the token and the ownership of the
     * article, and answers per key: a link, or a refusal for that key alone. Returns the links by
     * key; a refused key is absent. Makes no request and returns an empty map when no user is
     * signed in or there is no token, and returns an empty map when the call fails, so every key
     * of the call fails. Never logs a link, the token or the uid.
     */
    internal suspend fun fetchArchiveLinks(itemId: String, keys: List<String>): Map<String, ArchiveLink> {
        val user = auth.currentUser
        if (user == null) {
            Timber.w("fetchArchiveLinks($itemId, $keys) — no signed-in user, skipping")
            return emptyMap()
        }

        val token = try {
            user.getIdToken(false).await().token
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "fetchArchiveLinks($itemId, $keys) — getIdToken failed, skipping")
            return emptyMap()
        }
        if (token == null) {
            Timber.w("fetchArchiveLinks($itemId, $keys) — null ID token, skipping")
            return emptyMap()
        }

        val start = System.nanoTime()
        val links = try {
            val response = archiveUrlService.getArchiveLinks(
                archiveLinksEndpoint(),
                "Bearer $token",
                itemId,
                keys.joinToString(","),
            )
            val refused = response.refusedSummary()
            if (refused.isNotEmpty()) Timber.d("archive links refused itemId=%s %s", itemId, refused)
            response.toArchiveLinks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "fetchArchiveLinks($itemId, $keys) — archive links request failed")
            emptyMap()
        }
        Timber.d(
            "archive links batch itemId=%s keys=%d failed=%d ms=%d",
            itemId,
            keys.size,
            keys.count { it !in links },
            (System.nanoTime() - start) / 1_000_000,
        )
        return links
    }

    /**
     * The link of [key]: from [shared], the result of a link call made for several downloads
     * (absent when that call refused the key, with no second ask), or from a call for [key]
     * alone when there is no shared result. A link that [needsRefresh] is asked for again alone.
     */
    private suspend fun linkFor(
        itemId: String,
        key: String,
        shared: Deferred<Map<String, ArchiveLink>>?,
    ): ArchiveLink? {
        val link = (if (shared == null) fetchArchiveLinks(itemId, listOf(key)) else shared.await())[key]
            ?: return null
        if (!link.needsRefresh(clock())) return link
        Timber.d("downloadArchive($itemId, $key) — link expires within ${LINK_REFRESH_MARGIN_MS / 1000} s, asking again")
        // When the second ask gives nothing, the first link still works until it expires.
        return fetchArchiveLinks(itemId, listOf(key))[key]
            ?: link.takeIf { it.expiresAtMs == null || it.expiresAtMs > clock() }
    }

    /**
     * Fetch an archive object via the scoped, owner-checked signed-link path:
     * take the short-lived V4 signed GCS link of [archiveKey] from the `archiveLinks`
     * function ([fetchArchiveLinks]; from [shared] when a sync asked for the links of
     * its downloads in one call), then GET the object directly (the signed link
     * carries its own auth in the query string — no Authorization header).
     *
     * Returns null when the user is not signed in, the link call fails, the function
     * refused this key (the other keys of the call are not affected), or the object
     * fetch fails — callers degrade to a graceful unavailable state.
     */
    // internal (not private) so the signed-URL fetch path can be unit-tested
    // directly without exercising the file-I/O / bitmap decode of the public
    // callers (see ArchiveServiceFetchTest).
    internal suspend fun downloadArchive(
        itemId: String,
        archiveKey: String,
        shared: Deferred<Map<String, ArchiveLink>>? = null,
    ): ByteArray? {
        val linkStart = System.nanoTime()
        val link = linkFor(itemId, archiveKey, shared)
        if (link == null) {
            Timber.w("downloadArchive($itemId, $archiveKey) — no signed link, skipping")
            return null
        }
        val fetchStart = System.nanoTime()
        val bytes = withContext(ioDispatcher) { fetchObjectBytes(link.url) }
        // Where the time of one archive goes: the signed link, then the object itself.
        Timber.d(
            "downloadArchive($itemId, $archiveKey) — link ${(fetchStart - linkStart) / 1_000_000} ms, " +
                "fetch ${(System.nanoTime() - fetchStart) / 1_000_000} ms, ${bytes?.size ?: 0} bytes",
        )
        return bytes
    }

    /**
     * GET an object URL with a bounded read (no Authorization header — the
     * signed URL is self-authorizing). Enforces [MAX_DOWNLOAD_BYTES] whether or
     * not the server reports a Content-Length.
     *
     * The app asks for gzip itself, so OkHttp hands over the archive store's gzip body as it
     * came, and the app stores it without unzipping it. `Content-Length`, when sent, is the
     * compressed length and only an early bound. No range request is made: the store ignores
     * ranges on gzip objects, and OkHttp would not decode one.
     */
    private fun fetchObjectBytes(url: String): ByteArray? {
        val request = Request.Builder().url(url).header("Accept-Encoding", "gzip").build()
        return try {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Timber.w("Signed-URL object fetch failed: HTTP ${response.code}")
                    return@use null
                }

                // Pre-check: reject before downloading if Content-Length is known and too large
                val contentLength = response.header("Content-Length")?.toLongOrNull()
                if (contentLength != null && contentLength > MAX_DOWNLOAD_BYTES) {
                    Timber.w("Archive object too large: $contentLength bytes (limit: $MAX_DOWNLOAD_BYTES)")
                    return@use null
                }

                // Bounded read: enforce MAX_DOWNLOAD_BYTES even when Content-Length is absent
                val source = response.body?.source() ?: return@use null
                val buffer = okio.Buffer()
                var totalRead = 0L
                while (true) {
                    val bytesRead = source.read(buffer, 8192)
                    if (bytesRead == -1L) break
                    totalRead += bytesRead
                    if (totalRead > MAX_DOWNLOAD_BYTES) {
                        Timber.w("Archive download exceeded $MAX_DOWNLOAD_BYTES bytes, aborting")
                        return@use null
                    }
                }
                buffer.readByteArray()
            }
        } catch (e: java.io.IOException) {
            Timber.w(e, "fetchObjectBytes — network error")
            null
        }
    }

    // ── Compression utilities ───────────────────────────────────────────

    private fun isGzipped(bytes: ByteArray): Boolean {
        return bytes.size >= 2 &&
            bytes[0] == 0x1f.toByte() &&
            bytes[1] == 0x8b.toByte()
    }

    /**
     * The ISIZE field of the gzip trailer (RFC 1952): the last four bytes, little-endian, the
     * unzipped size mod 2^32, exact for anything under the [MAX_DOWNLOAD_BYTES] cap. Null when
     * [bytes] is shorter than a gzip header plus trailer (18 bytes).
     */
    private fun gzipOriginalSize(bytes: ByteArray): Long? {
        if (bytes.size < 18) return null
        val end = bytes.size
        return (bytes[end - 4].toLong() and 0xff) or
            ((bytes[end - 3].toLong() and 0xff) shl 8) or
            ((bytes[end - 2].toLong() and 0xff) shl 16) or
            ((bytes[end - 1].toLong() and 0xff) shl 24)
    }

    private fun decompress(gzippedBytes: ByteArray): ByteArray? {
        GZIPInputStream(ByteArrayInputStream(gzippedBytes)).use { gzipStream ->
            val buffer = ByteArray(8192)
            // Pre-allocate with estimated decompression ratio (~4x) to reduce array doubling
            val estimatedSize = (gzippedBytes.size.toLong() * 4).coerceAtMost(MAX_DOWNLOAD_BYTES).toInt()
            val output = ByteArrayOutputStream(estimatedSize)
            var totalRead = 0L
            while (true) {
                val bytesRead = gzipStream.read(buffer)
                if (bytesRead == -1) break
                totalRead += bytesRead
                if (totalRead > MAX_DOWNLOAD_BYTES) {
                    Timber.w("Decompressed data exceeds ${MAX_DOWNLOAD_BYTES} byte limit, aborting")
                    return null
                }
                output.write(buffer, 0, bytesRead)
            }
            return output.toByteArray()
        }
    }

    private fun gzipCompress(bytes: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(bytes) }
        return bos.toByteArray()
    }
}
