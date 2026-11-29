package com.jayteealao.trails.data

/**
 * One approve or dismiss of a suggested tag, as [ArticleRepository.undo] takes it back: the
 * state the tag row had before ([previousState]) and, when the change approved a proposed tag
 * in the vocabulary, the vocabulary state before ([previousVocabularyState]; null when the
 * change left the vocabulary as it was or added a new entry, which undo keeps).
 */
data class TagChange(
    val itemId: String,
    val tag: String,
    val previousState: String,
    val previousVocabularyState: String?,
)
