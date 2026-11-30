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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.screens.articleDetail.ReaderNoticeIcons
import com.jayteealao.trails.screens.components.Notice
import com.jayteealao.trails.screens.components.NoticeAction
import com.jayteealao.trails.screens.components.NoticeActionStyle
import com.jayteealao.trails.screens.components.TRY_AGAIN
import com.jayteealao.trails.screens.components.showError
import io.yumemi.tartlet.ViewStore
import io.yumemi.tartlet.rememberViewStore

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

    // Collect error events and display via snackbar
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    viewStore.handle<TagManagementEvent.ShowError> { event ->
        scope.launch {
            snackbarHostState.showError(event.message, event.retry)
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

/** The tags of [article]: add a new one, take a suggestion, switch one on or off. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun TagManagementContent(
    article: ArticleItem,
    viewStore: ViewStore<TagManagementState, TagManagementEvent, TagManagementViewModel>,
) {
    val state = viewStore.state
    val appliedNames = state.applied.map { it.name }
    var newTagText by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Manage tags",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        // Input field at the top
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = newTagText,
                onValueChange = { newTagText = it },
                label = { Text(text = "New tag") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            // A filled button, drawn 40 dp high with a 48 dp touch target; it adds nothing blank.
            Button(
                onClick = {
                    viewStore.action { if (addNewTag(article.itemId, newTagText)) newTagText = "" }
                },
                enabled = newTagText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(),
            ) {
                Text(text = "Add")
            }
        }

        // Selected tags section
        val selectedTags = appliedNames
        if (selectedTags.isNotEmpty()) {
            Text(
                text = "Selected tags",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                selectedTags.forEach { tag ->
                    FilterChip(
                        selected = true,
                        onClick = {
                            viewStore.action { updateTag(article.itemId, tag, false) }
                        },
                        label = {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelMedium
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    )
                }
            }
        }

        // Available tags section (scrollable)
        Text(
            text = "Available tags",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val availableUnselectedTags = state.tags
                .filter { it !in appliedNames && it !in state.suggested }
                .distinct()
                .sorted()
            availableUnselectedTags.forEach { tag ->
                FilterChip(
                    selected = false,
                    onClick = {
                        viewStore.action { updateTag(article.itemId, tag, true) }
                    },
                    label = {
                        Text(
                            text = tag,
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
        }
    }
}
