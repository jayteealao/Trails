package com.jayteealao.trails.di

import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Remote Config key for the archive signed-URL endpoint base URL. */
const val ARCHIVE_SIGNED_URL_BASE_KEY = "archive_signed_url_base"

/**
 * Default base URL for the `dashboardApi` Cloud Function. Baked in so the very
 * first launch — before Remote Config finishes fetching/activating — still
 * resolves a working endpoint. A Remote Config override applies on the next
 * read without an app rebuild.
 */
const val DEFAULT_DASHBOARD_API_URL =
    "https://us-central1-trails-e428e.cloudfunctions.net/dashboardApi"

/** Remote Config key for the archive links endpoint base URL. */
const val ARCHIVE_LINKS_BASE_KEY = "archive_links_base"

/**
 * Default base URL for the `archiveLinks` Cloud Function, which signs the links of
 * an article's archives in one call. Baked in so the very first launch — before
 * Remote Config finishes fetching/activating — still resolves a working endpoint.
 * A Remote Config override applies on the next read without an app rebuild.
 */
const val DEFAULT_ARCHIVE_LINKS_URL =
    "https://us-central1-trails-e428e.cloudfunctions.net/archiveLinks"

/** Remote Config key for the Gemini model that writes on-device article summaries. */
const val GEMINI_MODEL_NAME_KEY = "model_name"

/**
 * Default Gemini model for on-device article summaries. Baked in so the very
 * first launch — before Remote Config finishes fetching/activating — and a
 * blank published value still resolve a working model. A Remote Config
 * override applies on the next summary request without an app rebuild.
 */
const val DEFAULT_GEMINI_MODEL_NAME = "gemini-3.5-flash-lite"

@Module
@InstallIn(SingletonComponent::class)
object RemoteConfigModule {

    @Provides
    @Singleton
    fun provideFirebaseRemoteConfig(): FirebaseRemoteConfig {
        return FirebaseRemoteConfig.getInstance().apply {
            setDefaultsAsync(
                mapOf(
                    ARCHIVE_SIGNED_URL_BASE_KEY to DEFAULT_DASHBOARD_API_URL,
                    ARCHIVE_LINKS_BASE_KEY to DEFAULT_ARCHIVE_LINKS_URL,
                    GEMINI_MODEL_NAME_KEY to DEFAULT_GEMINI_MODEL_NAME,
                )
            )
            // Kick off a fetch+activate at provide time; the baked default covers
            // the window before it completes.
            fetchAndActivate()
        }
    }
}
