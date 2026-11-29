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

package com.jayteealao.trails

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import com.google.firebase.Firebase
import com.google.firebase.appcheck.appCheck
import com.google.firebase.auth.FirebaseAuth
import com.jayteealao.trails.common.FirestoreLogTree
import com.jayteealao.trails.common.appCheckProviderFactory
import com.jayteealao.trails.data.local.LocalFolders
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.Dispatchers
import okio.Path.Companion.toOkioPath
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider

/**
 * Plants the debug log trees (logcat, then Firestore) in debug builds only; a release build
 * plants none, so it writes no Timber output.
 */
internal fun plantLogTrees(debug: Boolean, firestoreLogTree: () -> Timber.Tree) {
    if (debug) {
        Timber.plant(Timber.DebugTree())
        Timber.plant(firestoreLogTree())
    }
}

@HiltAndroidApp
class Trails @Inject constructor() : Application(), Configuration.Provider, SingletonImageLoader.Factory {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var firestoreSyncManager: FirestoreSyncManager
    @Inject lateinit var auth: FirebaseAuth
    @Inject lateinit var firestoreLogTreeProvider: Provider<FirestoreLogTree>

//    override val workManagerConfiguration: Configuration = Configuration.Builder()


    override fun onCreate() {
        // App Check goes in before any Firebase request: Firebase AI Logic refuses calls
        // that carry no App Check token.
        Firebase.appCheck.installAppCheckProviderFactory(appCheckProviderFactory())
        super.onCreate()
//        Sync.initialize(context = this)
        plantLogTrees(BuildConfig.DEBUG) { firestoreLogTreeProvider.get() }

        // Schedule periodic sync AFTER Hilt dependency injection completes
        // We use Handler.post to ensure this runs after onCreate() returns,
        // which guarantees workerFactory has been injected by Hilt
        // Only schedule if user is authenticated
        Handler(Looper.getMainLooper()).post {
            auth.currentUser?.let {
                Timber.d("User authenticated, scheduling periodic sync")
                firestoreSyncManager.schedulePeriodicSync()
            }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .setMinimumLoggingLevel(android.util.Log.INFO)
            .build()

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .diskCache {
                DiskCache.Builder()
                    .maxSizePercent(0.10) // Adjust as needed
                    .directory(context.cacheDir.resolve(LocalFolders.IMAGE_CACHE_DIR).toOkioPath())
                    .build()
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25) // Adjust as needed
                    .build()
            }
            .coroutineContext(Dispatchers.IO)
            .build()
    }
}
