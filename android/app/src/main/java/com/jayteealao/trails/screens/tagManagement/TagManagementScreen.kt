package com.jayteealao.trails.screens.tagManagement

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeIcons
import com.jayteealao.trails.screens.articleList.components.SuggestionMenu
import com.jayteealao.trails.screens.articleList.components.TagChip
import com.jayteealao.trails.screens.articleList.components.TagChipKind
import com.jayteealao.trails.screens.components.Notice
import com.jayteealao.trails.screens.components.NoticeAction
import com.jayteealao.trails.screens.components.NoticeActionStyle
import com.jayteealao.trails.screens.components.TRY_AGAIN
import com.jayteealao.trails.screens.components.showError
import com.jayteealao.trails.screens.components.showTagChange
import io.yumemi.tartlet.ViewStore
import io.yumemi.tartlet.rememberViewStore
import kotlinx.coroutines.launch

/** The name of the new-tag field, shown as its placeholder and kept as its spoken name. */
internal const val NEW_TAG_FIELD = "New tag"

/** The line under the field when the typed tag is already on the article. */
internal fun duplicateTagMessage(tag: String) = "“$tag” is already one of your tags."

/** The line under Selected tags when the article has none. */
internal const val NO_ARTICLE_TAGS = "No tags on this article yet. Add one above."

/** The line under Available tags when every tag of the library is already on the article. */
internal const val ALL_TAGS_ON_ARTICLE = "All your tags are on this article."

/** The line under Available tags when the library has none. */
internal const val NO_LIBRARY_TAGS = "You have no tags yet. Type one above, or approve a suggestion."

/**
 * Tag Management Screen - Content only (no ModalBottomSheet wrapper)
 * The BottomSheetSceneStrategy handles the sheet presentation
 */
@Composable
fun TagManagementScreen(
    articleId: String,
    tagManagementViewModel: TagManagementViewModel = hiltViewModel()
) {
    // Create ViewStore from ViewModel
    val viewStore = rememberViewStore { tagManagementViewModel }

    // Fetch the article
    LaunchedEffect(articleId) {
        tagManagementViewModel.getArticle(articleId)
    }

    val article = viewStore.state.article

    // Errors and tag changes show in the sheet's own snackbar
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    viewStore.handle<TagManagementEvent.ShowError> { event ->
        scope.launch {
            snackbarHostState.showError(event.message, event.retry)
        }
    }
    viewStore.handle<TagManagementEvent.TagChanged> { event ->
        scope.launch {
            snackbarHostState.showTagChange(event.message, event.undo)
        }
    }

    // Content only - BottomSheetSceneStrategy wraps this in ModalBottomSheet
    Box(modifier = Modifier.fillMaxWidth()) {
        when {
            article != null -> TagManagementContent(article, viewStore)
            viewStore.state.loadFailed -> Notice(
                icon = ReaderNoticeIcons.Failed,
                title = "The tags did not open",
                text = "The tags are still saved. Try again.",
                modifier = Modifier.fillMaxWidth(),
                isError = true,
                actions = listOf(
                    NoticeAction(TRY_AGAIN, NoticeActionStyle.FILLED) {
                        viewStore.action { getArticle(articleId) }
                    },
                ),
            )
            // Show loading indicator while article is being fetched
            else -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(modifier = Modifier.size(48.dp))
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

/**
 * The tags of [article], in one scrolling column: the field and Add, then the backend's
 * suggestions (only when there are some), then the tags on the article, then the other tags of
 * the library. A suggested chip opens its approve or dismiss menu; a selected chip takes its tag
 * off; an available chip puts its tag on. Long names end in an ellipsis and many tags wrap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagManagementContent(
    article: ArticleItem,
    viewStore: ViewStore<TagManagementState, TagManagementEvent, TagManagementViewModel>,
) {
    val state = viewStore.state
    // Derived once per change of the tags, not on every keystroke in the field below.
    val available = remember(state.tags, state.applied, state.suggested) {
        val taken = state.applied.mapTo(HashSet()) { it.name } + state.suggested
        state.tags
            .filter { it !in taken }
            .distinct()
            .sortedBy { it.lowercase() }
    }
    var newTagText by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Manage tags",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            val duplicate = state.duplicate
            OutlinedTextField(
                value = newTagText,
                onValueChange = {
                    newTagText = it
                    if (duplicate != null) viewStore.action { clearDuplicate() }
                },
                placeholder = { Text(text = NEW_TAG_FIELD) },
                isError = duplicate != null,
                // The error line is announced as soon as it shows, because focus stays on Add.
                supportingText = duplicate?.let {
                    {
                        Text(
                            text = duplicateTagMessage(it),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                },
                // The placeholder goes away while typing, so the field keeps its own name.
                modifier = Modifier
                    .weight(1f)
                    .semantics {
                        contentDescription = NEW_TAG_FIELD
                        if (duplicate != null) error(duplicateTagMessage(duplicate))
                    },
                singleLine = true
            )
            // A filled button, drawn 40 dp high with a 48 dp touch target; it adds nothing blank.
            Button(
                onClick = {
                    viewStore.action { if (addNewTag(article.itemId, newTagText)) newTagText = "" }
                },
                enabled = newTagText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(),
                modifier = Modifier.padding(top = 8.dp),
            ) {
                Text(text = "Add")
            }
        }

        if (state.suggested.isNotEmpty()) {
            SectionTitle("Suggested")
            TagFlow {
                state.suggested.forEach { tag ->
                    SheetSuggestion(
                        tag = tag,
                        pending = tag in state.pending,
                        failed = state.failedSuggestion == tag,
                        onApprove = { viewStore.action { approveSuggestion(article.itemId, tag) } },
                        onDismiss = { viewStore.action { dismissSuggestion(article.itemId, tag) } },
                        onClearError = { viewStore.action { clearSuggestionError() } },
                    )
                }
            }
        }

        SectionTitle("Selected tags")
        if (state.applied.isEmpty()) {
            Hint(NO_ARTICLE_TAGS)
        } else {
            TagFlow {
                state.applied.forEach { tag ->
                    TagChip(
                        name = tag.name,
                        kind = TagChipKind.Selected(auto = tag.auto),
                        onClick = { viewStore.action { updateTag(article.itemId, tag.name, false) } },
                    )
                }
            }
        }

        SectionTitle("Available tags")
        if (state.tags.isEmpty()) {
            Hint(NO_LIBRARY_TAGS)
        } else if (available.isEmpty()) {
            Hint(ALL_TAGS_ON_ARTICLE)
        } else {
            TagFlow {
                available.forEach { tag ->
                    TagChip(
                        name = tag,
                        kind = TagChipKind.Available,
                        onClick = { viewStore.action { updateTag(article.itemId, tag, true) } },
                    )
                }
            }
        }
    }
}

/** A suggested chip of the sheet with its own menu; closing the menu clears a failed change. */
@Composable
private fun SheetSuggestion(
    tag: String,
    pending: Boolean,
    failed: Boolean,
    onApprove: () -> Unit,
    onDismiss: () -> Unit,
    onClearError: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    SuggestionMenu(
        tag = tag,
        pending = pending,
        expanded = expanded,
        error = failed,
        onApprove = onApprove,
        onDismiss = onDismiss,
        onDismissRequest = {
            expanded = false
            if (failed) onClearError()
        },
    ) {
        TagChip(name = tag, kind = TagChipKind.Suggested, onClick = { expanded = true })
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(top = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Chips that wrap; each claims 40 dp of its 48 dp target, so rows sit 8 dp apart with no gap. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagFlow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        content()
    }
}
