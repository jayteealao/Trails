package com.jayteealao.trails.network.dto

import com.google.gson.annotations.SerializedName

/**
 * Response from the `GET /links` route of the `archiveLinks` Cloud Function: one result per
 * requested archive key, in [results].
 */
data class ArchiveLinksResponse(
    @SerializedName("item_id") val itemId: String? = null,
    @SerializedName("canonical_item_id") val canonicalItemId: String? = null,
    @SerializedName("results") val results: Map<String, ArchiveLinkEntry>? = null,
)

/**
 * The result for one archive key: either a link ([url], [expiresAt], [archiveKey],
 * [archiveSourceKey]) or a refusal for that key alone ([status], [error]). Every field is
 * optional, because one type carries both shapes.
 */
data class ArchiveLinkEntry(
    @SerializedName("url") val url: String? = null,
    @SerializedName("expires_at") val expiresAt: String? = null,
    @SerializedName("archive_key") val archiveKey: String? = null,
    @SerializedName("archive_source_key") val archiveSourceKey: String? = null,
    @SerializedName("status") val status: Int? = null,
    @SerializedName("error") val error: String? = null,
)
