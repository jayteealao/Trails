package com.jayteealao.trails.services.firestore

import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.network.ArticleTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Which tag row the phone keeps when a pull or a restore reads a remote row: a remote row
 * the phone lacks is taken, an unsent local change and a local removal against a backend
 * write are kept, a manual change from another device is taken when newer, and a tie keeps
 * the local row.
 */
class TagMergeTest {

    private fun row(
        state: String = TagRow.APPLIED,
        origin: String = TagRow.MANUAL,
        updatedAt: Long,
        pendingPush: Boolean = false,
        probability: Double? = null,
    ) = ArticleTags("a1", "garden", state, origin, probability, updatedAt, pendingPush)

    @Test
    fun noLocalRow_takesTheRemoteRow_notPendingAPush() {
        val remote = row(origin = TagRow.AUTO, updatedAt = 1_000, probability = 0.8, pendingPush = true)

        val taken = mergeRemoteTag(null, remote)

        assertEquals(remote.copy(pendingPush = false), taken)
        assertFalse(taken!!.pendingPush)
    }

    @Test
    fun pendingLocalChange_winsOverANewerRemoteRow() {
        val local = row(updatedAt = 1_000, pendingPush = true)
        val remote = row(state = TagRow.REMOVED, updatedAt = 5_000)

        assertNull(mergeRemoteTag(local, remote))
    }

    @Test
    fun localRemovalNewerThanABackendWrite_isKept() {
        val local = row(state = TagRow.REMOVED, origin = TagRow.AUTO, updatedAt = 2_000)
        val remote = row(origin = TagRow.AUTO, updatedAt = 1_000)

        assertNull(mergeRemoteTag(local, remote))
    }

    @Test
    fun localRemoval_isKeptAgainstANewerBackendWrite() {
        val local = row(state = TagRow.REMOVED, origin = TagRow.AUTO, updatedAt = 1_000)
        val remote = row(origin = TagRow.AUTO, updatedAt = 2_000)

        assertNull(mergeRemoteTag(local, remote))
        // A newer backend suggestion is kept out the same way.
        assertNull(mergeRemoteTag(local, remote.copy(state = TagRow.SUGGESTED, origin = TagRow.GEMINI)))
    }

    @Test
    fun localRemoval_givesWayToANewerManualReAddFromAnotherDevice() {
        val local = row(state = TagRow.REMOVED, updatedAt = 1_000)
        val remote = row(updatedAt = 2_000)

        assertEquals(remote, mergeRemoteTag(local, remote))
    }

    @Test
    fun localAppliedRow_takesANewerRemoteRemoval() {
        val local = row(updatedAt = 1_000)
        val remote = row(state = TagRow.REMOVED, updatedAt = 2_000)

        assertEquals(remote, mergeRemoteTag(local, remote))
    }

    @Test
    fun equalUpdatedAt_keepsTheLocalRow() {
        val local = row(updatedAt = 1_000)
        val remote = row(state = TagRow.REMOVED, updatedAt = 1_000)

        assertNull(mergeRemoteTag(local, remote))
    }

    @Test
    fun olderRemoteRow_keepsTheLocalRow() {
        assertNull(mergeRemoteTag(row(updatedAt = 2_000), row(state = TagRow.REMOVED, updatedAt = 1_000)))
    }

    @Test
    fun vocabulary_unsentLocalChangeWins_elseTheNewerEntry_localOnATie() {
        fun entry(state: String, updatedAt: Long, pendingPush: Boolean = false) =
            TagVocabularyEntry("garden", state, TagRow.GEMINI, 0, updatedAt, pendingPush)
        val remote = entry(TagRow.PENDING, 2_000)

        assertEquals(remote, mergeRemoteVocabulary(null, remote.copy(pendingPush = true)))
        assertNull(mergeRemoteVocabulary(entry(TagRow.APPROVED, 1_000, pendingPush = true), remote))
        assertEquals(remote, mergeRemoteVocabulary(entry(TagRow.APPROVED, 1_000), remote))
        assertNull(mergeRemoteVocabulary(entry(TagRow.APPROVED, 2_000), remote))
    }
}
