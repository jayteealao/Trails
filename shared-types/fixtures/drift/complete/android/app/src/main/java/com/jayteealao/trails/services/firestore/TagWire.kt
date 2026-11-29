package com.jayteealao.trails.services.firestore

// Fixture: the stored names of the tag documents, as the drift check reads them.
internal object TagWire {
    const val COLLECTION = "tags"
    const val ITEM_ID = "itemId"
    const val TAG = "tag"
    const val STATE = "state"
    const val ORIGIN = "origin"
    const val PROBABILITY = "probability"
    const val UPDATED_AT = "updatedAt"
    const val STATE_APPLIED = "applied"
    const val STATE_SUGGESTED = "suggested"
    const val STATE_REMOVED = "removed"
    const val ORIGIN_MANUAL = "manual"
    const val ORIGIN_AUTO = "auto"
    const val ORIGIN_GEMINI = "gemini"

    object Vocabulary {
        const val COLLECTION = "tagVocabulary"
        const val NAME = "name"
        const val DESCRIPTION = "description"
        const val CREATED_AT = "createdAt"
        const val STATE_APPROVED = "approved"
        const val STATE_PENDING = "pending"
    }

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
