package com.jayteealao.trails.screens.tagManagement

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jayteealao.trails.common.di.dispatchers.Dispatcher
import com.jayteealao.trails.common.di.dispatchers.TrailsDispatchers
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.TagChange
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.screens.components.ErrorMessage
import com.jayteealao.trails.screens.components.addedTagMessage
import com.jayteealao.trails.screens.components.dismissedTagMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import io.yumemi.tartlet.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * The tag sheet of one article. Its tags, the backend's suggestions and the proposed tags of the
 * library come from the phone's database, so a change shows as soon as it is written and a
 * suggestion that the sync brings shows without a refresh.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TagManagementViewModel @Inject constructor(
    private val articleRepository: ArticleRepository,
    private val articleDao: ArticleDao,
    @Dispatcher(TrailsDispatchers.IO) private val ioDispatcher: CoroutineDispatcher
) : ViewModel(), Store<TagManagementState, TagManagementEvent> {

    // Tartlet Store implementation - Event handling
    private val _event = MutableSharedFlow<TagManagementEvent>()
    override val event: SharedFlow<TagManagementEvent> = _event.asSharedFlow()

    // Internal mutable states
    private val _article = MutableStateFlow<ArticleItem?>(null)
    private val _articleId = MutableStateFlow<String?>(null)
    private val _loadFailed = MutableStateFlow(false)
    private var loadJob: Job? = null

    /** What the sheet says about the reader's last action: a duplicate name or a failed change. */
    private data class Feedback(val duplicate: String? = null, val failedSuggestion: String? = null)

    private val feedback = MutableStateFlow(Feedback())

    private val tagsFlow = articleRepository.allTags()
        .catch { error ->
            Timber.e(error, "Could not read the tags")
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val rowsFlow = _articleId.flatMapLatest { id ->
        if (id == null) {
            flowOf(emptyList())
        } else {
            articleRepository.observeTagRows(id)
                .onStart { emit(emptyList()) }
                .catch { error ->
                    Timber.e(error, "Could not read the tags of $id")
                    emit(emptyList())
                }
        }
    }

    private val vocabularyFlow = articleRepository.observeVocabulary()
        .onStart { emit(emptyList()) }
        .catch { error ->
            Timber.e(error, "Could not read the tag vocabulary")
            emit(emptyList())
        }

    // Tartlet Store implementation - Consolidated state
    private val _state = combine(
        combine(tagsFlow, _article, _loadFailed) { tags, article, loadFailed -> Triple(tags, article, loadFailed) },
        combine(rowsFlow, vocabularyFlow, feedback) { rows, vocabulary, said -> Triple(rows, vocabulary, said) },
    ) { (tags, article, loadFailed), (rows, vocabulary, said) ->
        TagManagementState(
            tags = tags,
            article = article,
            loadFailed = loadFailed,
            applied = rows.filter { it.state == TagRow.APPLIED }
                .map { AppliedTag(it.tag, auto = it.origin == TagRow.AUTO) }
                .sortedBy { it.name.lowercase() },
            suggested = rows.filter { it.state == TagRow.SUGGESTED }.map { it.tag }.sortedBy { it.lowercase() },
            pending = vocabulary.filter { it.state == TagRow.PENDING }.map { it.name }.toSet(),
            duplicate = said.duplicate,
            failedSuggestion = said.failedSuggestion,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = TagManagementState()
    )

    override val state: StateFlow<TagManagementState> = _state

    /**
     * Fetches an article by ID from the database.
     */
    fun getArticle(articleId: String) {
        // Reset to null so the composable re-enters loading state.
        _article.value = null
        _loadFailed.value = false
        _articleId.value = articleId
        loadJob?.cancel()
        loadJob = viewModelScope.launch(ioDispatcher) {
            try {
                val article = articleDao.getArticlesByIds(listOf(articleId)).firstOrNull()
                ensureActive()
                _article.value = article
                // An article that is gone has no tags to show either.
                _loadFailed.value = article == null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to fetch article: $articleId")
                ensureActive()
                _loadFailed.value = true
            }
        }
    }

    /**
     * Updates a tag for an article (add or remove).
     */
    fun updateTag(itemId: String, tag: String, enabled: Boolean) {
        viewModelScope.launch(ioDispatcher) {
            try {
                if (enabled) {
                    articleRepository.addTag(itemId, tag)
                } else {
                    articleRepository.removeTag(itemId, tag)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to change a tag of $itemId")
                _event.emit(
                    TagManagementEvent.ShowError(ErrorMessage.CHANGE_FAILED) { updateTag(itemId, tag, enabled) }
                )
            }
        }
    }

    /**
     * Adds the typed tag [name] to the article [itemId]. A name already on the article, in any
     * case, is not added again: the sheet says so under the field. A name the library or the
     * suggestions already hold, in another case, adds that tag rather than a second spelling.
     *
     * @return true when a tag was added, so the field can be cleared.
     */
    fun addNewTag(itemId: String, name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        val current = state.value
        val onArticle = current.applied.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
        if (onArticle != null) {
            feedback.update { it.copy(duplicate = onArticle.name) }
            return false
        }
        val known = (current.tags + current.suggested).firstOrNull { it.equals(trimmed, ignoreCase = true) }
        feedback.update { it.copy(duplicate = null) }
        updateTag(itemId, known ?: trimmed, true)
        return true
    }

    /** Clears the duplicate message, as the reader types again. */
    fun clearDuplicate() = feedback.update { it.copy(duplicate = null) }

    /** Applies the suggested [tag] to the article [itemId]; a snackbar offers Undo. */
    fun approveSuggestion(itemId: String, tag: String) = reviewSuggestion(itemId, tag, approve = true)

    /** Dismisses the suggested [tag] of the article [itemId] for good; a snackbar offers Undo. */
    fun dismissSuggestion(itemId: String, tag: String) = reviewSuggestion(itemId, tag, approve = false)

    /** Takes back an approve or a dismiss. */
    fun undoTagChange(change: TagChange) {
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) { articleRepository.undo(change) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Could not take back the tag change")
                _event.emit(TagManagementEvent.ShowError(ErrorMessage.CHANGE_FAILED) { undoTagChange(change) })
            }
        }
    }

    /** Clears the error of the suggestion menu, as the menu closes. */
    fun clearSuggestionError() = feedback.update { it.copy(failedSuggestion = null) }

    private fun reviewSuggestion(itemId: String, tag: String, approve: Boolean) {
        viewModelScope.launch {
            val change = try {
                withContext(ioDispatcher) {
                    if (approve) {
                        articleRepository.approveSuggestion(itemId, tag)
                    } else {
                        articleRepository.dismissSuggestion(itemId, tag)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Could not change the suggested tag")
                null
            }
            if (change == null) {
                feedback.update { it.copy(failedSuggestion = tag) }
                return@launch
            }
            feedback.update { it.copy(failedSuggestion = null) }
            val message = if (approve) addedTagMessage(tag) else dismissedTagMessage(tag)
            _event.emit(TagManagementEvent.TagChanged(message) { undoTagChange(change) })
        }
    }
}

/** A tag on the article; [auto] marks one that was added automatically. */
data class AppliedTag(val name: String, val auto: Boolean = false)

/**
 * State for TagManagementScreen
 */
data class TagManagementState(
    val tags: List<String> = emptyList(),
    val article: ArticleItem? = null,
    /** The article could not be read, so its tags cannot be shown. */
    val loadFailed: Boolean = false,
    /** The tags on the article. */
    val applied: List<AppliedTag> = emptyList(),
    /** The backend's suggestions for the article. */
    val suggested: List<String> = emptyList(),
    /** The proposed tags the library does not hold yet. */
    val pending: Set<String> = emptySet(),
    /** The tag already on the article that the reader typed again, or null. */
    val duplicate: String? = null,
    /** The suggested tag whose approve or dismiss failed, or null. */
    val failedSuggestion: String? = null,
)

/**
 * One-time events for TagManagementScreen
 */
sealed interface TagManagementEvent {
    /** A failure in fixed words; [retry] repeats what failed. */
    data class ShowError(val message: ErrorMessage, val retry: (() -> Unit)? = null) : TagManagementEvent

    /** A suggested tag was approved or dismissed, as [message] says; [undo] takes it back. */
    data class TagChanged(val message: String, val undo: () -> Unit) : TagManagementEvent
}
