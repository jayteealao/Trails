package com.jayteealao.trails.sync.workers

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import timber.log.Timber
import javax.inject.Singleton

/** Starts the library restore and the full tag restore as unique work, one of each at a time. */
@Singleton
class RestoreWorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * Start a full tag restore ([TagRestoreWorker]) unless one is queued or running already.
     * The worker runs in the foreground, so it finishes when the app is closed.
     */
    fun enqueueTagRestore() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            TAG_RESTORE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            TagRestoreWorker.request(),
        )
        Timber.d("tag restore enqueued (kept if one is already queued)")
    }

    /**
     * Start a library restore ([FirestoreRestoreWorker]) unless one is queued or running
     * already. It resumes where the last restore stopped while the library is incomplete.
     */
    fun enqueueLibraryRestore() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            LIBRARY_RESTORE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            FirestoreRestoreWorker.startUpRestoreWork(),
        )
        Timber.d("library restore enqueued (kept if one is already queued)")
    }

    private companion object {
        const val TAG_RESTORE_WORK_NAME = "TagRestore"

        /** The unique work name of a library restore, shared with a manual restore. */
        const val LIBRARY_RESTORE_WORK_NAME = "FirestoreRestoreWork"
    }
}
