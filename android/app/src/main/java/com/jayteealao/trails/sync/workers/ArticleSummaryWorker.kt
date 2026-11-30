package com.jayteealao.trails.sync.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.services.firestore.syncConstraints
import com.jayteealao.trails.services.gemini.GeminiClient
import com.jayteealao.trails.services.gemini.GeminiClient.ArticleSummaryRequest
import com.jayteealao.trails.services.gemini.GeminiClient.ArticleSummaryResult
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Query parameters that carry a credential or a signature; a link with one stays on the phone. */
private val SECRET_QUERY_PARAMS = setOf(
    "token", "access_token", "auth", "key", "api_key", "apikey", "sig", "signature", "password",
    "x-amz-signature", "x-goog-signature", "x-amz-credential", "x-goog-credential",
)

/**
 * Whether [url] may be sent to the summary model, whose URL tool fetches the page: only a public
 * http(s) address, with no user name or password, no credential or signature in its query, and
 * not a local or private host. Anything else is never summarized in the background.
 */
internal fun isSummarizableUrl(url: String): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    if (parsed.queryParameterNames.any { it.lowercase() in SECRET_QUERY_PARAMS }) return false
    val host = parsed.host.lowercase()
    if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") || !host.contains('.')) return false
    val octets = host.split('.').mapNotNull { it.toIntOrNull() }
    if (octets.size == 4) {
        val (a, b) = octets
        if (a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)) return false
    }
    return !host.contains(':') // An IPv6 literal is never a public article address here.
}

/**
 * Writes the on-device summary of one saved article that has no excerpt, in the background after
 * the save, so the excerpt appears under the article with no action of the reader.
 *
 * The job skips an article that is gone, deleted, has no address or already has an excerpt, and
 * one whose address must not leave the phone (see [isSummarizableUrl]). A
 * failed or empty answer retries with backoff, while a network is connected, and gives up after
 * [MAX_SUMMARY_ATTEMPTS] runs; the article then stays as it is, and nothing is shown to the reader.
 * Each outcome logs one `summary_job` line with the article id only.
 */
@HiltWorker
class ArticleSummaryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    @Inject
    lateinit var geminiClient: GeminiClient

    @Inject
    lateinit var articleRepository: ArticleRepository

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val itemId = inputData.getString(KEY_ITEM_ID) ?: return@withContext Result.failure()
        try {
            val article = articleRepository.getArticleById(itemId)
            val url = article?.let { it.url?.takeIf(String::isNotBlank) ?: it.givenUrl }
            if (article == null || article.deletedAt != null || url.isNullOrBlank() || !article.excerpt.isNullOrBlank() ||
                !isSummarizableUrl(url)
            ) {
                Timber.d("summary_job skipped %s", itemId)
                return@withContext Result.success()
            }
            val request = ArticleSummaryRequest(itemId, article.title.ifBlank { article.givenTitle }, url)
            when (val result = geminiClient.fetchArticleSummary(request)) {
                is ArticleSummaryResult.Success -> {
                    val summary = result.summary.trim()
                    if (summary.isEmpty()) {
                        retry(itemId, "empty")
                    } else {
                        val stored = articleRepository.storeSummary(itemId, summary)
                        Timber.d("summary_job %s %s", if (stored) "stored" else "skipped", itemId)
                        Result.success()
                    }
                }
                is ArticleSummaryResult.Error ->
                    retry(itemId, result.cause?.javaClass?.simpleName ?: "error", result.cause)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            retry(itemId, e.javaClass.simpleName, e)
        }
    }

    /** Retries the job, or gives up after the last attempt; [cause] is logged with its message and stack. */
    private fun retry(itemId: String, reason: String, cause: Throwable? = null): Result {
        val result = Result.retry().giveUpAfter(runAttemptCount, MAX_SUMMARY_ATTEMPTS)
        Timber.w(cause, "summary_job %s %s %s", if (result == Result.retry()) "retry" else "gave_up", itemId, reason)
        return result
    }

    companion object {
        const val KEY_ITEM_ID = "itemId"

        /** Runs of one summary request before it gives up: at most this many calls per article. */
        internal const val MAX_SUMMARY_ATTEMPTS = 5

        /** The unique work name of the summary job of [itemId], so one article has one job. */
        fun uniqueWorkName(itemId: String) = "article-summary-$itemId"

        /** The summary job of [itemId]: waits for a network, and retries with exponential backoff. */
        fun summaryWork(itemId: String): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<ArticleSummaryWorker>()
                .setInputData(workDataOf(KEY_ITEM_ID to itemId))
                .setConstraints(syncConstraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(ArticleSummaryWorker::class.java.name)
                .build()
    }
}
