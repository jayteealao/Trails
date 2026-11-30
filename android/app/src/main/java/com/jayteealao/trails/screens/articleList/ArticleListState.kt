package com.jayteealao.trails.screens.articleList

import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.painterResource
import com.jayteealao.trails.R
import com.jayteealao.trails.data.LibraryState
import com.jayteealao.trails.screens.articleList.actions.ArticleSheet
import com.jayteealao.trails.screens.components.ErrorMessage

/**
 * Consolidated UI state for ArticleListScreen
 * Note: Paging flows (articles, favoriteArticles, etc.) remain separate
 * as they are reactive data streams that don't fit into consolidated state
 */
data class ArticleListState(
    val selectedTag: String? = null,
    val sortOption: ArticleSortOption = ArticleSortOption.Newest,
    val tags: List<String> = emptyList(),
    /** The open actions sheet, or null. */
    val actionSheet: ArticleSheet? = null,
    val databaseSync: Boolean = false,
    val selectedTab: ArticleListTab = ArticleListTab.HOME,
    /** Why the library on this phone is empty, or that it is not. */
    val library: LibraryState = LibraryState(),
    /** Where reading [tags] stands. */
    val tagsLoad: TagsLoad = TagsLoad.LOADING,
    /** The proposed tags the library does not hold yet; approving one adds it to the library. */
    val pendingTags: Set<String> = emptySet(),
    /** The phone is offline: the list says that tags and suggestions update when it is back. */
    val offline: Boolean = false,
    /** A tag was changed while offline: the offline line says the change syncs later. */
    val changedOffline: Boolean = false,
    /** The suggestion whose approve or dismiss failed; its menu shows the error. */
    val failedSuggestion: SuggestionKey? = null,
    /** The reader approved or dismissed a suggestion in this session. */
    val reviewed: Boolean = false,
)

/** One suggested [tag] of the article [itemId]. */
data class SuggestionKey(val itemId: String, val tag: String)

/**
 * One-time events for ArticleListScreen
 */
sealed interface ArticleListEvent {
    data class NavigateToArticle(val itemId: String) : ArticleListEvent
    data class ShowSnackbar(val message: String) : ArticleListEvent
    data class ShowToast(val message: String) : ArticleListEvent

    /** A failure in fixed words; [retry] repeats what failed, when it can be repeated. */
    data class ShowError(val message: ErrorMessage, val retry: (() -> Unit)? = null) : ArticleListEvent
    data class ShareArticle(val title: String, val url: String) : ArticleListEvent
    data class CopyLink(val url: String, val label: String = "Article URL") : ArticleListEvent
    data class OpenInBrowser(val url: String) : ArticleListEvent

    /** An article was deleted; [undo] takes it back. */
    data class ArticleDeleted(val undo: () -> Unit) : ArticleListEvent

    /** A suggested tag was approved or dismissed, as [message] says; [undo] takes it back. */
    data class TagChanged(val message: String, val undo: () -> Unit) : ArticleListEvent
}

enum class ArticleListTab(val label: String, val icon: @Composable () -> Unit) {
    HOME("Home", { Icon(painter = painterResource(id = R.drawable.home_24px), contentDescription = "Home")}),
    FAVOURITES("Favourites", { Icon(painter = painterResource(id = R.drawable.favorite_24px), contentDescription = "Favourites")}),
    ARCHIVE("Archive", { Icon(painter = painterResource(id = R.drawable.archive_icon_24), contentDescription = "Archive")}),
    TAGS("Tags", { Icon(painter = painterResource(id = R.drawable.tag_24px), contentDescription = "Tags")})
}

enum class ArticleSortOption(val label: String) {
    Newest("Newest"),
    Popular("Popular"),
}
