package com.jayteealao.trails.data.local.database

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * The stored values of a tag row's state and origin and of a vocabulary entry's state. They
 * equal the values of the shared tag contract (`TagWire`), so a row reads and writes the
 * Firestore docs as it is.
 */
object TagRow {
    const val APPLIED = "applied"
    const val SUGGESTED = "suggested"

    /** The tombstone: the reader removed the tag or dismissed the suggestion. */
    const val REMOVED = "removed"

    const val MANUAL = "manual"
    const val AUTO = "auto"
    const val GEMINI = "gemini"

    /** A vocabulary tag the reader uses or approved. */
    const val APPROVED = "approved"

    /** A vocabulary tag the backend proposed; only ever suggested until the reader approves it. */
    const val PENDING = "pending"

    val STATES = setOf(APPLIED, SUGGESTED, REMOVED)
    val VOCABULARY_STATES = setOf(APPROVED, PENDING)
}

/**
 * The phone's copy of one entry of the reader's tag vocabulary
 * (`users/{uid}/tagVocabulary/{name}`). The hidden tag description stays on the backend.
 */
@Entity(tableName = "tag_vocabulary")
data class TagVocabularyEntry(
    @PrimaryKey val name: String,
    /** [TagRow.APPROVED] or [TagRow.PENDING]. */
    val state: String,
    /** Who added the entry: [TagRow.MANUAL], [TagRow.AUTO] or [TagRow.GEMINI]. */
    val origin: String,
    val createdAt: Long,
    /** Epoch millis of the last change of the entry, here or on the backend. */
    val updatedAt: Long,
    /** A change made on this phone that the sync has not sent yet. */
    @ColumnInfo(defaultValue = "0") val pendingPush: Boolean = false,
)

/** A named position of an incremental pull: the newest remote `updatedAt` stored so far. */
@Entity(tableName = "sync_cursor")
data class SyncCursor(
    @PrimaryKey val name: String,
    val value: Long,
) {
    companion object {
        /**
         * The time of the upgrade that seeded the vocabulary from the reader's tags. A
         * vocabulary entry still pending a push whose `updatedAt` is at or before it is a
         * seeded one: it is sent only where the server has no entry of that name. The row is
         * removed once no seeded entry is left to send.
         */
        const val VOCABULARY_SEED = "vocabulary_seed"
    }
}
