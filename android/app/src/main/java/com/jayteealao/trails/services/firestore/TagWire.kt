package com.jayteealao.trails.services.firestore

/**
 * The stored names of the tag documents the app shares with the backend: the article
 * tag doc (`users/{uid}/articles/{itemId}/tags/{itemId}_{tag}`), the tag vocabulary
 * (`users/{uid}/tagVocabulary/{name}`) and the tagging status
 * (`users/{uid}/articles/{itemId}/tagging/status`). The contract is
 * `shared-types/TagSchema.md`; the shared-types drift check reads this file and fails
 * when one of its names is missing here. App versions in users' hands and the backend
 * read these names, so they never change with the local database.
 *
 * A doc with no [STATE] reads as [STATE_APPLIED], and one with no [ORIGIN] as
 * [ORIGIN_MANUAL]. The app writes only [ORIGIN_MANUAL]; [PROBABILITY], the vocabulary
 * description and the tagging status are written only by the backend.
 */
internal object TagWire {
    const val COLLECTION = "tags"

    const val ITEM_ID = "itemId"
    const val TAG = "tag"
    const val STATE = "state"
    const val ORIGIN = "origin"
    const val PROBABILITY = "probability"
    const val UPDATED_AT = "updatedAt"

    /** Legacy fields today's backup still writes (always null); no reader uses them. */
    const val SORT_ID = "sortId"
    const val TYPE = "type"

    const val STATE_APPLIED = "applied"
    const val STATE_SUGGESTED = "suggested"

    /** The tombstone: the reader removed the tag or dismissed the suggestion. */
    const val STATE_REMOVED = "removed"

    const val ORIGIN_MANUAL = "manual"
    const val ORIGIN_AUTO = "auto"
    const val ORIGIN_GEMINI = "gemini"

    /** The doc id of [tag] on the article [itemId]. */
    fun docId(itemId: String, tag: String) = "${itemId}_$tag"

    /** `users/{uid}/tagVocabulary/{name}`; the doc id is the tag name. */
    object Vocabulary {
        const val COLLECTION = "tagVocabulary"

        const val NAME = "name"
        const val STATE = "state"
        const val DESCRIPTION = "description"
        const val ORIGIN = "origin"
        const val CREATED_AT = "createdAt"
        const val UPDATED_AT = "updatedAt"

        const val STATE_APPROVED = "approved"
        const val STATE_PENDING = "pending"
        const val STATE_EXCLUDED = "excluded"
    }

    /** `users/{uid}/articles/{itemId}/tagging/status`; read-only for the app. */
    object TaggingStatus {
        const val COLLECTION = "tagging"
        const val DOC = "status"

        const val STATUS = "status"
        const val REASON = "reason"
        const val AT = "at"

        const val TAGGED = "tagged"
        const val FAILED = "failed"
        const val SKIPPED = "skipped"
    }
}
