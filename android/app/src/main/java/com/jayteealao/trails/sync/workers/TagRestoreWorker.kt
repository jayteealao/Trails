package com.jayteealao.trails.sync.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import com.jayteealao.trails.services.firestore.syncConstraints
import com.jayteealao.trails.sync.initializers.syncForegroundInfo
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Brings every tag and suggestion the backend wrote down to the phone, with the whole tag
 * list, through [FirestoreSyncManager.restoreAllTags]. It reads only the tag subcollections,
 * runs in the foreground so closing the app does not stop it, and retries a run that stopped
 * on a failed read; each retry starts again from the first page, which merges to the same
 * result.
 */
@HiltWorker
class TagRestoreWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    @Inject
    lateinit var firestoreSyncManager: FirestoreSyncManager

    override suspend fun getForegroundInfo(): ForegroundInfo =
        appContext.syncForegroundInfo()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            setForeground(getForegroundInfo())
            val result = firestoreSyncManager.restoreAllTags { done, total ->
                setProgress(workDataOf(PROGRESS to if (total == 0) 100 else done * 100 / total))
            }
            Timber.d(
                "Tag restore finished: completed=%b articles=%d pulled=%d taken=%d",
                result.completed, result.articles, result.pulled, result.taken,
            )
            if (result.completed) Result.success() else Result.retry().giveUpAfter(runAttemptCount, MAX_ATTEMPTS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Tag restore failed: ${e.message}")
            Result.retry().giveUpAfter(runAttemptCount, MAX_ATTEMPTS)
        }
    }

    companion object {
        private const val PROGRESS = "PROGRESS"

        /**
         * Runs of one request before it gives up. With no user or no owner the restore
         * returns not completed too, so the request must not retry forever; the next
         * worker run starts a new one while the restore has never completed.
         */
        internal const val MAX_ATTEMPTS = 5

        fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<TagRestoreWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(syncConstraints())
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()
    }
}
