package com.jayteealao.trails.services.firestore

import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.network.ArticleTags

/**
 * Which tag row the phone keeps when a pull or a full-sync restore reads [remote] for a tag
 * it may already hold as [local]. Returns the row to store, or null to keep the local row.
 *
 * - No local row: take the remote one.
 * - The local row has a change this phone has not sent: keep it; the next push sends it.
 * - The local row is a tombstone (the reader removed the tag or dismissed the suggestion) and
 *   the remote row is a live tag the backend wrote (origin not manual): keep the tombstone,
 *   whatever the clocks say. A removal is remembered and the backend never re-adds the tag on
 *   that article. A local removal newer than a backend write therefore always wins.
 * - Otherwise the newer `updatedAt` wins; on a tie the local row stays. A manual re-add on
 *   another device, or a tombstone from another device, is newer and is taken.
 *
 * A taken row is stored as not pending a push, so a pull never causes a push.
 */
internal fun mergeRemoteTag(local: ArticleTags?, remote: ArticleTags): ArticleTags? {
    val taken = remote.copy(pendingPush = false)
    if (local == null) return taken
    if (local.pendingPush) return null
    if (local.state == TagRow.REMOVED && remote.state != TagRow.REMOVED && remote.origin != TagRow.MANUAL) return null
    return if (remote.updatedAt > local.updatedAt) taken else null
}

/**
 * Which vocabulary entry the phone keeps when a pull reads [remote] for a tag it may hold as
 * [local]: an unsent local change wins (the reader approved a proposed tag), else the newer
 * `updatedAt` wins, the local entry on a tie. Returns the entry to store, or null to keep the
 * local one. A taken entry is not pending a push.
 */
internal fun mergeRemoteVocabulary(local: TagVocabularyEntry?, remote: TagVocabularyEntry): TagVocabularyEntry? {
    val taken = remote.copy(pendingPush = false)
    if (local == null) return taken
    if (local.pendingPush) return null
    return if (remote.updatedAt > local.updatedAt) taken else null
}
