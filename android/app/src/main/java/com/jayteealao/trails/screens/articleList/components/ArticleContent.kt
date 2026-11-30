package com.jayteealao.trails.screens.articleList.components

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.screens.articleList.ArticleListEvent
import com.jayteealao.trails.screens.articleList.ArticleListState
import com.jayteealao.trails.screens.articleList.ArticleListViewModel
import com.jayteealao.trails.screens.articleList.actions.ArticleAction
import com.jayteealao.trails.screens.articleList.actions.articleActions
import io.yumemi.tartlet.Store
import io.yumemi.tartlet.ViewStore

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <S : Any, E : Any, VM : Store<S, E>> ArticleContent(
    article: ArticleItem,
    viewStore: ViewStore<S, E, VM>,
    parsedSnippet: AnnotatedString?,
    tagStates: Map<String, Boolean>,
    onClick: () -> Unit,
    filledStar: Painter,
    outlinedStar: Painter,
    showAddTagDialog: () -> Unit,
    modifier: Modifier = Modifier,
    onAction: (ArticleAction, ArticleItem) -> Unit = { _, _ -> },
    onLongPress: (ArticleItem) -> Unit = {},
    suggestedTags: List<String> = emptyList(),
    pendingTags: Set<String> = emptySet(),
    failedSuggestion: String? = null,
    onApprove: (String) -> Unit = {},
    onDismiss: (String) -> Unit = {},
    onClearSuggestionError: () -> Unit = {},
) {
    val isRead = article.isRead
    val isFavorite = article.favorite
    val currentOnAction by rememberUpdatedState(onAction)
    // Built once per article, not on each recomposition of the row.
    val customActions = remember(article) {
        articleActions(article).filter { it.enabled }.map { item ->
            CustomAccessibilityAction(item.label) {
                currentOnAction(item.action, article)
                true
            }
        }
    }
    val colorScheme = MaterialTheme.colorScheme
    val titleColor = if (isRead) {
        colorScheme.onSurface.copy(alpha = 0.5f)  // Stronger dimming: 50% opacity
    } else {
        colorScheme.onSurface
    }
    val domainColor = if (isRead) {
        colorScheme.onSurfaceVariant.copy(alpha = 0.5f)  // Stronger dimming: 50% opacity
    } else {
        colorScheme.onSurfaceVariant
    }
    val snippetColor = if (isRead) {
        colorScheme.onSurfaceVariant.copy(alpha = 0.5f)  // Stronger dimming: 50% opacity
    } else {
        colorScheme.onSurfaceVariant
    }
    val thumbnailAlpha = if (isRead) 0.3f else 1f  // Much more faded: 30% opacity
    Column(
        modifier = modifier
            .combinedClickable(
                role = Role.Button,
                onClickLabel = "Open article",
                onLongClickLabel = "Show actions",
                onLongClick = { onLongPress(article) },
                onClick = onClick,
            )
            .semantics { this.customActions = customActions }
    ) {
        Row(
            modifier = Modifier
                .wrapContentHeight(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            ArticleThumbnail(
                article = article,
                modifier = Modifier.align(Alignment.CenterVertically)
                    .graphicsLayer { alpha = thumbnailAlpha }
            )

            Spacer(modifier = Modifier.width(16.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .align(Alignment.CenterVertically)
            ) {
                Text(
                    modifier = Modifier
                        .wrapContentHeight()
                        .padding(end = 8.dp),
                    text = article.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 16.sp,
                    color = titleColor
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        modifier = Modifier.align(Alignment.CenterVertically),
                        text = article.domain,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        color = domainColor,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 10.sp
                    )
                    IconToggleButton(
                        modifier = Modifier.size(24.dp),
                        checked = isFavorite,
                        onCheckedChange = { onAction(ArticleAction.FAVOURITE, article) }
                    ) {
                        Icon(
                            painter = if (isFavorite) filledStar else outlinedStar,
                            contentDescription = if (isFavorite) {
                                "Remove from favourites"
                            } else {
                                "Add to favourites"
                            },
                            tint = if (isFavorite) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        if (!parsedSnippet.isNullOrBlank()) {
            Text(
                text = parsedSnippet,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                color = snippetColor
            )
        }
        TagSection(
            applied = remember(tagStates) { tagStates.filterValues { it }.keys.sorted() },
            suggested = suggestedTags,
            onOpenSheet = showAddTagDialog,
            pending = pendingTags,
            onApprove = onApprove,
            onDismiss = onDismiss,
            failed = failedSuggestion,
            onClearError = onClearSuggestionError,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
        )
        HorizontalDivider(
            modifier = Modifier
                .background(colorScheme.surface)
                .padding(horizontal = 16.dp)
                .fillMaxWidth(),
            thickness = 1.dp,
            color = colorScheme.outlineVariant
        )
    }
}
