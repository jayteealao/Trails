package com.jayteealao.trails.sync.workers

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** Asks for the background summary of one article. */
interface ArticleSummaryScheduler {
    /** Asks for the summary of [itemId]; a request while one waits or runs for it changes nothing. */
    fun request(itemId: String)
}

/**
 * Enqueues [ArticleSummaryWorker] as unique work per article with [ExistingWorkPolicy.KEEP], so
 * saving the same article twice leaves one summary job.
 */
class WorkManagerArticleSummaryScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) : ArticleSummaryScheduler {
    override fun request(itemId: String) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            ArticleSummaryWorker.uniqueWorkName(itemId),
            ExistingWorkPolicy.KEEP,
            ArticleSummaryWorker.summaryWork(itemId),
        )
    }
}
