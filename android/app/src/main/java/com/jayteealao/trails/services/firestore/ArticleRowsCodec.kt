package com.jayteealao.trails.services.firestore

import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.network.ArticleAuthors
import com.jayteealao.trails.network.ArticleImages
import com.jayteealao.trails.network.ArticleTags
import com.jayteealao.trails.network.ArticleVideos
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The image, author and video rows of one article, as the backup writes them and the
 * restore reads them back.
 */
data class ArticleRows(
    val images: List<ArticleImages> = emptyList(),
    val authors: List<ArticleAuthors> = emptyList(),
    val videos: List<ArticleVideos> = emptyList(),
) {
    /** One Firestore doc per row. */
    val writeCount: Int get() = images.size + authors.size + videos.size

    fun isEmpty(): Boolean = writeCount == 0
}

/**
 * The Firestore doc id for a row id. URL-encoding keeps a `/` from nesting the path.
 * Firestore also refuses the ids `.`, `..` and `__…__`, which URL-encoding leaves
 * as they are, so those characters are escaped too. [URLDecoder] reverses every case.
 */
internal fun rowDocId(id: String): String {
    val encoded = URLEncoder.encode(id, "UTF-8")
    return when {
        encoded == "." || encoded == ".." -> encoded.replace(".", "%2E")
        encoded.length >= 4 && encoded.startsWith("__") && encoded.endsWith("__") ->
            encoded.replace("_", "%5F")
        else -> encoded
    }
}

private fun idFromDocId(docId: String): String = URLDecoder.decode(docId, "UTF-8")

internal fun ArticleImages.toFirestoreFields(): Map<String, Any?> = mapOf(
    "imageId" to imageId,
    "itemId" to itemId,
    "src" to src,
    "width" to width,
    "height" to height,
    "credit" to credit,
    "caption" to caption,
)

internal fun ArticleAuthors.toFirestoreFields(): Map<String, Any?> = mapOf(
    "authorId" to authorId,
    "itemId" to itemId,
    "name" to name,
    "url" to url,
    "domain" to domain,
    "image" to image,
    "bio" to bio,
    "twitter" to twitter,
)

internal fun ArticleVideos.toFirestoreFields(): Map<String, Any?> = mapOf(
    "videoId" to videoId,
    "itemId" to itemId,
    "src" to src,
    "width" to width,
    "height" to height,
    "type" to type,
    "vid" to vid,
    "duration" to duration,
    "image" to image,
)

/**
 * Read an image row from a stored doc. The parent article id [itemId] wins over a
 * stored one. Returns null when the doc has no usable `src`.
 */
internal fun imageFromFirestore(docId: String, data: Map<String, Any?>, itemId: String): ArticleImages? {
    val src = (data["src"] as? String)?.takeIf { it.isNotBlank() } ?: return null
    return ArticleImages(
        imageId = data["imageId"] as? String ?: idFromDocId(docId),
        itemId = itemId,
        src = src,
        width = (data["width"] as? Number)?.toInt() ?: 0,
        height = (data["height"] as? Number)?.toInt() ?: 0,
        credit = data["credit"] as? String ?: "",
        caption = data["caption"] as? String ?: "",
    )
}

/**
 * Read an author row from a stored doc. The parent article id [itemId] wins over a
 * stored one. Returns null when the doc has no usable `name`.
 */
internal fun authorFromFirestore(docId: String, data: Map<String, Any?>, itemId: String): ArticleAuthors? {
    val name = (data["name"] as? String)?.takeIf { it.isNotBlank() } ?: return null
    return ArticleAuthors(
        authorId = data["authorId"] as? String ?: idFromDocId(docId),
        itemId = itemId,
        name = name,
        url = data["url"] as? String ?: "",
        domain = data["domain"] as? String,
        image = data["image"] as? String,
        bio = data["bio"] as? String,
        twitter = data["twitter"] as? String,
    )
}

/**
 * Read a video row from a stored doc, as [imageFromFirestore] reads images. Returns null
 * when the doc has no usable `src`.
 */
internal fun videoFromFirestore(docId: String, data: Map<String, Any?>, itemId: String): ArticleVideos? {
    val src = (data["src"] as? String)?.takeIf { it.isNotBlank() } ?: return null
    return ArticleVideos(
        videoId = data["videoId"] as? String ?: idFromDocId(docId),
        itemId = itemId,
        src = src,
        width = (data["width"] as? Number)?.toInt() ?: 0,
        height = (data["height"] as? Number)?.toInt() ?: 0,
        type = data["type"] as? String ?: "",
        vid = data["vid"] as? String ?: "",
        duration = (data["duration"] as? Number)?.toInt(),
        image = data["image"] as? String,
    )
}

/**
 * Read a tag row from a stored tag doc, per the tag contract ([TagWire]). A doc with no
 * state is applied and one with no origin is manual (the docs older app versions wrote, with
 * only itemId, tag, sortId and type); a doc with no time reads as 0. The parent article id
 * [itemId] wins over a stored one. Returns null when the doc has no usable `tag`, or a state
 * the app does not know, so an unknown state never becomes an applied tag. The row read is
 * not pending a push.
 */
internal fun tagFromFirestore(data: Map<String, Any?>, itemId: String): ArticleTags? {
    val tag = (data[TagWire.TAG] as? String)?.takeIf { it.isNotBlank() } ?: return null
    val state = when (val stored = data[TagWire.STATE]) {
        null -> TagRow.APPLIED
        is String -> stored.takeIf { it in TagRow.STATES } ?: return null
        else -> return null
    }
    return ArticleTags(
        itemId = itemId,
        tag = tag,
        state = state,
        origin = (data[TagWire.ORIGIN] as? String)?.takeIf { it.isNotBlank() } ?: TagRow.MANUAL,
        probability = (data[TagWire.PROBABILITY] as? Number)?.toDouble(),
        updatedAt = (data[TagWire.UPDATED_AT] as? Number)?.toLong() ?: 0L,
    )
}

/**
 * The fields the app writes on a tag doc, merged into the stored doc: the id, the tag, the
 * state and the time. The app never writes the backend's probability, and writes the origin
 * only when it is manual, so a merge keeps the backend's origin and score (a tombstone of an
 * auto tag stays auto, with its score) and every write fits the tag rules. The push mark and
 * the legacy sortId and type are never written.
 */
internal fun ArticleTags.toFirestoreFields(): Map<String, Any?> = buildMap {
    put(TagWire.ITEM_ID, itemId)
    put(TagWire.TAG, tag)
    put(TagWire.STATE, state)
    put(TagWire.UPDATED_AT, updatedAt)
    if (origin == TagWire.ORIGIN_MANUAL) put(TagWire.ORIGIN, origin)
}

/**
 * Read a vocabulary entry from its doc (`users/{uid}/tagVocabulary/{name}`). The name
 * defaults to the doc id. Returns null for a state other than approved or pending. The hidden
 * description is not read. The entry read is not pending a push.
 */
internal fun vocabularyFromFirestore(docId: String, data: Map<String, Any?>): TagVocabularyEntry? {
    val state = (data[TagWire.Vocabulary.STATE] as? String)?.takeIf { it in TagRow.VOCABULARY_STATES } ?: return null
    val name = (data[TagWire.Vocabulary.NAME] as? String)?.takeIf { it.isNotBlank() } ?: docId
    return TagVocabularyEntry(
        name = name,
        state = state,
        origin = (data[TagWire.Vocabulary.ORIGIN] as? String)?.takeIf { it.isNotBlank() } ?: TagRow.MANUAL,
        createdAt = (data[TagWire.Vocabulary.CREATED_AT] as? Number)?.toLong() ?: 0L,
        updatedAt = (data[TagWire.Vocabulary.UPDATED_AT] as? Number)?.toLong() ?: 0L,
    )
}

/**
 * The fields the app writes on a vocabulary doc, merged into the stored doc: the name, the
 * state and the time, and the origin and creation time only for an entry the reader made
 * (manual), so the backend's origin of a proposed tag stays. Never the description.
 */
internal fun TagVocabularyEntry.toFirestoreFields(): Map<String, Any?> = buildMap {
    put(TagWire.Vocabulary.NAME, name)
    put(TagWire.Vocabulary.STATE, state)
    put(TagWire.Vocabulary.UPDATED_AT, updatedAt)
    if (origin == TagWire.ORIGIN_MANUAL) {
        put(TagWire.Vocabulary.ORIGIN, origin)
        put(TagWire.Vocabulary.CREATED_AT, createdAt)
    }
}

/**
 * Whether [id] can be a Firestore doc id as it is: not empty, no `/`, not `.` or `..`, not
 * `__…__`, and at most 1500 bytes. A vocabulary doc id is the tag name itself, so a name that
 * fails this is not pushed.
 */
internal fun isWritableDocId(id: String): Boolean =
    id.isNotEmpty() && '/' !in id && id != "." && id != ".." &&
        !(id.length >= 4 && id.startsWith("__") && id.endsWith("__")) &&
        id.toByteArray(Charsets.UTF_8).size <= 1500

/** Group rows by article id; articles without rows are absent. */
internal fun groupRows(
    images: List<ArticleImages>,
    authors: List<ArticleAuthors>,
    videos: List<ArticleVideos> = emptyList(),
): Map<String, ArticleRows> {
    val imagesById = images.groupBy { it.itemId }
    val authorsById = authors.groupBy { it.itemId }
    val videosById = videos.groupBy { it.itemId }
    return (imagesById.keys + authorsById.keys + videosById.keys).associateWith { id ->
        ArticleRows(imagesById[id].orEmpty(), authorsById[id].orEmpty(), videosById[id].orEmpty())
    }
}
