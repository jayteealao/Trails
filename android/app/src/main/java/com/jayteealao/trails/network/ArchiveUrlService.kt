package com.jayteealao.trails.network

import com.jayteealao.trails.network.dto.ArchiveLinksResponse
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Query
import retrofit2.http.Url

/**
 * Retrofit client for the archive signed-link endpoint: [getArchiveLinks] calls `GET /links` on
 * the `archiveLinks` Cloud Function and gets the links of several archives of one article in one
 * call, with a result per archive key. (The older `/app/signed-url` route of the `dashboardApi`
 * Cloud Function stays on the server for older app builds; this app no longer calls it.)
 *
 * The absolute URL is supplied per call via [Url] so the Remote-Config-driven
 * base (see `RemoteConfigModule`) is applied without rebuilding Retrofit. The
 * caller passes a Firebase ID token as the `Authorization: Bearer` header; the
 * endpoint verifies it, confirms ownership, and returns short-lived signed
 * GCS read URLs.
 */
interface ArchiveUrlService {
    /** [archiveKeys] is a comma-separated list of archive keys of [itemId]. */
    @GET
    suspend fun getArchiveLinks(
        @Url url: String,
        @Header("Authorization") bearer: String,
        @Query("itemId") itemId: String,
        @Query("archiveKeys") archiveKeys: String,
    ): ArchiveLinksResponse
}
