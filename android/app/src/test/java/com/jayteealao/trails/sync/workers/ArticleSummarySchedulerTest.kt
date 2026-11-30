package com.jayteealao.trails.sync.workers

import android.app.Application
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The summary request waits for a connected network and backs off exponentially, a bounded
 * number of attempts; asking twice for one article leaves one job, and each article has its own.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class ArticleSummarySchedulerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
    }

    private fun jobsOf(itemId: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(ArticleSummaryWorker.uniqueWorkName(itemId)).get()

    @Test
    fun theRequest_needsANetwork_andBacksOffExponentially_aBoundedNumberOfTimes() {
        val spec = ArticleSummaryWorker.summaryWork("a").workSpec

        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, spec.backoffDelayDuration)
        assertEquals("a", spec.input.getString(ArticleSummaryWorker.KEY_ITEM_ID))
        assertEquals(5, ArticleSummaryWorker.MAX_SUMMARY_ATTEMPTS)
    }

    @Test
    fun askingTwiceForOneArticle_leavesOneJob() {
        val scheduler = WorkManagerArticleSummaryScheduler(context)

        scheduler.request("a")
        val first = jobsOf("a").single()
        scheduler.request("a")

        val jobs = jobsOf("a")
        assertEquals(1, jobs.size)
        assertEquals(first.id, jobs.single().id)
        // The test driver never meets the network constraint, so the job still waits.
        assertEquals(WorkInfo.State.ENQUEUED, jobs.single().state)
    }

    @Test
    fun eachArticle_hasItsOwnJob() {
        val scheduler = WorkManagerArticleSummaryScheduler(context)

        scheduler.request("a")
        scheduler.request("b")

        assertEquals(1, jobsOf("a").size)
        assertEquals(1, jobsOf("b").size)
        assertNotEquals(jobsOf("a").single().id, jobsOf("b").single().id)
    }
}
