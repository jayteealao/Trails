package com.jayteealao.trails.data.models

import androidx.compose.runtime.Stable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Stable
data class ArticleItem(
    val itemId: String,
    val title: String,
    val url: String,
    val image: String? = null,
    val favorite: Boolean = false,
    val isRead: Boolean = false,
    /** The applied tags, comma-joined. */
    val tagsString: String? = "",
    val snippet: String? = null,
    val deletedAt: Long? = null,
    val archivedAt: Long? = null,
    /** The backend's suggestions for the article, comma-joined; null when there is none. */
    val suggestedTagsString: String? = null,
) {
    val domain: String by lazy {
        try {
            url.toHttpUrlOrNull()?.topPrivateDomain() ?: ""
        } catch (e: IllegalStateException) {
            // Fallback for preview mode where PublicSuffixDatabase is not available
            url.toHttpUrlOrNull()?.host ?: ""
        }
    }

    val tags: List<String> by lazy {
        // An empty string (the default) holds no tag, so no blank chip is drawn for it.
        tagsString?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
    }

    /** The suggested tags, after the applied ones on the list; empty when there is none. */
    val suggestedTags: List<String> by lazy {
        suggestedTagsString?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
    }
}
