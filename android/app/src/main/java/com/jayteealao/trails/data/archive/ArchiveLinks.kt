package com.jayteealao.trails.data.archive

import com.jayteealao.trails.network.dto.ArchiveLinksResponse
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale

/** A signed read link of one archive, and when it stops working (null when unknown). */
internal data class ArchiveLink(val url: String, val expiresAtMs: Long?)

/** A link that expires sooner than this before its download starts is asked for again. */
internal const val LINK_REFRESH_MARGIN_MS = 60_000L

/**
 * Epoch milliseconds of an ISO-8601 instant as the server writes it
 * (`2026-12-29T20:15:00.000Z`), or null when [value] is null or does not parse.
 * `java.time` needs API 26, so this uses [SimpleDateFormat], one instance per call
 * because the class is not thread-safe.
 */
internal fun parseExpiresAt(value: String?): Long? {
    if (value == null) return null
    val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX", Locale.US).apply { isLenient = false }
    return try {
        format.parse(value)?.time
    } catch (e: ParseException) {
        null
    }
}

/** The link has expired, or expires within [LINK_REFRESH_MARGIN_MS] of [nowMs]. */
internal fun ArchiveLink.needsRefresh(nowMs: Long): Boolean =
    expiresAtMs != null && expiresAtMs - nowMs < LINK_REFRESH_MARGIN_MS

/** The links of the response by archive key; a refused key or a blank link is absent. */
internal fun ArchiveLinksResponse.toArchiveLinks(): Map<String, ArchiveLink> =
    results.orEmpty().mapNotNull { (key, entry) ->
        entry.url?.takeIf { it.isNotBlank() }?.let { key to ArchiveLink(it, parseExpiresAt(entry.expiresAt)) }
    }.toMap()

/**
 * The keys of the response that have no link, with the status the server gave each, as
 * `pdf=502 readability=404` ordered by key (`?` for a refusal with no status), or an empty
 * string when every key has a link. Holds no link and no error text, so it is safe to log.
 */
internal fun ArchiveLinksResponse.refusedSummary(): String =
    results.orEmpty()
        .filterValues { it.url.isNullOrBlank() }
        .toSortedMap()
        .entries
        .joinToString(" ") { (key, entry) -> "$key=${entry.status ?: "?"}" }
