@file:OptIn(ExperimentalMaterial3Api::class)

package com.jayteealao.trails.screens.articleDetail

import android.annotation.SuppressLint
import android.webkit.WebSettings
import android.content.ActivityNotFoundException
import android.content.res.Configuration
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.constraintlayout.compose.ConstraintLayout
import androidx.constraintlayout.compose.Dimension
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.accompanist.web.AccompanistWebViewClient
import com.google.accompanist.web.WebContent
import com.google.accompanist.web.WebView
import com.google.accompanist.web.rememberWebViewState
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.screens.components.ErrorMessage
import com.jayteealao.trails.screens.components.openInBrowser
import com.jayteealao.trails.screens.components.showError
import com.jayteealao.trails.screens.preview.PreviewFixtures
import com.jayteealao.trails.screens.theme.TrailsTheme
import com.mikepenz.markdown.coil3.Coil3ImageTransformerImpl
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.m3.markdownColor
import io.yumemi.tartlet.ViewStore
import io.yumemi.tartlet.rememberViewStore
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * The article of [articleId] and its messages. The messages show with or without a loaded article,
 * so an article that does not open says so and offers Try again.
 */
@Composable
fun ArticleDetailPane(
    articleId: String,
    viewModel: ArticleDetailViewModel = hiltViewModel(),
    modifier: Modifier = Modifier,
) {
    val viewStore = rememberViewStore { viewModel }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    viewStore.handle<ArticleDetailEvent.ShowError> { event ->
        scope.launch { snackbarHostState.showError(event.message, event.retry) }
    }

    viewStore.handle<ArticleDetailEvent.ShowToast> { event ->
        scope.launch { snackbarHostState.showSnackbar(event.message) }
    }

    LaunchedEffect(articleId) {
        // A message of the article before this one has nothing left to retry here.
        snackbarHostState.currentSnackbarData?.dismiss()
        viewModel.getArticle(articleId)
    }

    Box(modifier.fillMaxSize()) {
        // The view model can still hold the article of a pane that closed; it shows only once
        // the article of this pane has loaded, so it is never marked as read in its place.
        val article = viewStore.state.article?.takeIf { it.itemId == articleId }
        if (article == null) {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars),
            )
        } else {
            ArticleDetailScreen(
                article = article,
                viewStore = viewStore,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                onOpenInBrowser = { url ->
                    try {
                        context.openInBrowser(url)
                    } catch (e: ActivityNotFoundException) {
                        Timber.w(e, "No browser on this device")
                        scope.launch { snackbarHostState.showError(ErrorMessage.NO_BROWSER, retry = null) }
                    }
                },
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ArticleDetailScreen(
    article: Article,
    viewStore: ViewStore<ArticleDetailState, ArticleDetailEvent, ArticleDetailViewModel> = rememberViewStore { hiltViewModel() },
    snackbarHost: @Composable () -> Unit = {},
    onOpenInBrowser: (String) -> Unit = {},
) {
    // Mark as read when screen opens (article loading handled by ArticleDetailPane)
    LaunchedEffect(article.itemId) {
        viewStore.action {
            markAsRead(article.itemId)
        }
    }

    val currentArticle = viewStore.state.article ?: article
    ArticleDetailContent(
        state = viewStore.state,
        article = currentArticle,
        onTabSelected = { viewStore.action { setSelectedTab(it) } },
        onRetry = { viewStore.action { retryArchive(currentArticle.itemId) } },
        snackbarHost = snackbarHost,
        onOpenInBrowser = onOpenInBrowser,
    )
}

/**
 * The article screen without its view model: the selected tab's body, then the archive status row
 * when there is one, then the tab row. The row is a sibling of the body, so it never covers text.
 * The messages of [snackbarHost] lie over the body, above the row and the tabs.
 */
@Composable
fun ArticleDetailContent(
    state: ArticleDetailState,
    article: Article,
    onTabSelected: (Int) -> Unit,
    onRetry: () -> Unit,
    snackbarHost: @Composable () -> Unit = {},
    onOpenInBrowser: (String) -> Unit = {},
) {
    val tabs = detailTabsFor(state.tabArchiveKeys)

    ConstraintLayout(
        modifier = Modifier.fillMaxSize()
    ) {
        val (bottomRows, detailView, messages) = createRefs()

        ArticleDetails(
            modifier = Modifier.constrainAs(detailView) {
                top.linkTo(parent.top)
                bottom.linkTo(bottomRows.top)
                start.linkTo(parent.start)
                end.linkTo(parent.end)
                height = Dimension.fillToConstraints
            },
            selectedTabIndex = state.selectedTabIndex,
            article = article,
            tabs = tabs,
            selectedArchiveContent = state.selectedArchiveContent,
            readerBody = state.readerBody,
            selectedArchiveLoadFailed = state.selectedArchiveLoadFailed,
            pendingArchiveKeys = state.pendingArchiveKeys,
            failedArchiveKeys = state.failedArchiveKeys,
            archiveTabLoads = state.archiveTabLoads,
            archiveRetry = state.archiveRetry,
            online = state.online,
            onRetry = onRetry,
            onReadText = { onTabSelected(READER_TAB_INDEX) },
            onTabSelected = onTabSelected,
            onOpenInBrowser = onOpenInBrowser,
        )

        Column(
            modifier = Modifier.constrainAs(bottomRows) {
                bottom.linkTo(parent.bottom)
                start.linkTo(parent.start)
                end.linkTo(parent.end)
            },
        ) {
            state.archiveRow?.let { ArchiveStatusRow(row = it, onRetry = onRetry) }
            ArticleDetailTabRow(
                selectedTabIndex = state.selectedTabIndex,
                tabs = tabs,
                loads = state.archiveTabLoads,
                onTabSelected = onTabSelected,
            )
        }

        Box(
            modifier = Modifier.constrainAs(messages) {
                bottom.linkTo(bottomRows.top)
                start.linkTo(parent.start)
                end.linkTo(parent.end)
            },
        ) {
            snackbarHost()
        }
    }
}

@Preview(name = "Article Detail • archive failed • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ArticleDetailArchiveFailedLightPreview() {
    ArticleDetailRowPreview("failed")
}

@Preview(
    name = "Article Detail • archive failed • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 900,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ArticleDetailArchiveFailedDarkPreview() {
    ArticleDetailRowPreview("failed", darkTheme = true)
}

@Preview(name = "Article Detail • archiving • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ArticleDetailArchivingPreview() {
    ArticleDetailRowPreview("processing")
}

@Composable
private fun ArticleDetailRowPreview(status: String, darkTheme: Boolean = false) {
    TrailsTheme(darkTheme = darkTheme) {
        Surface(color = MaterialTheme.colorScheme.background) {
            ArticleDetailContent(
                state = ArticleDetailState(
                    selectedTabIndex = READER_TAB_INDEX,
                    readerBody = ReaderBody.Text,
                    archiveRow = archiveRowFor(hasText = true, status = status, retry = ArchiveRetryState.Idle),
                ),
                article = PreviewFixtures.article.copy(text = PREVIEW_READER_MARKDOWN),
                onTabSelected = {},
                onRetry = {},
            )
        }
    }
}

@Preview(name = "Article Detail • Reader", showBackground = true)
@Composable
private fun ArticleDetailScreenReaderPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleDetailScreen(
            article = PreviewFixtures.article,
            viewStore = ViewStore {
                ArticleDetailState(
                    article = PreviewFixtures.article,
                    selectedTabIndex = 1
                )
            }
        )
    }
}

@Preview(name = "Article Detail • Markdown", showBackground = true)
@Composable
private fun ArticleDetailMarkdownPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleDetails(
            selectedTabIndex = 0,
            article = PreviewFixtures.article,
        )
    }
}

@Preview(
    name = "Article Detail • Archive Tabs",
    showBackground = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ArticleDetailArchivePreview() {
    TrailsTheme(darkTheme = true) {
        ArticleDetails(
            selectedTabIndex = 2,
            article = PreviewFixtures.article,
            tabs = detailTabsFor(listOf("singlefile", "readability")),
            selectedArchiveContent = "<h1>Archived Content</h1><p>This is archived HTML.</p>",
        )
    }
}

/** The reading column on a phone: the reading heading scale, a 16 dp gutter, a broken image. */
@Preview(name = "Reader text • phone • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ArticleMarkdownPhoneLightPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleMarkdown(PREVIEW_READER_MARKDOWN)
    }
}

@Preview(
    name = "Reader text • phone • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 900,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ArticleMarkdownPhoneDarkPreview() {
    TrailsTheme(darkTheme = true) {
        ArticleMarkdown(PREVIEW_READER_MARKDOWN)
    }
}

/** On a tablet the column stops at 680 dp and is centred. */
@Preview(name = "Reader text • tablet • light", showBackground = true, widthDp = 900, heightDp = 900)
@Composable
private fun ArticleMarkdownTabletPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleMarkdown(PREVIEW_READER_MARKDOWN)
    }
}

// Synthetic sample text, written for the previews; not from a real site. The image link uses a
// reserved domain that never resolves, so the broken-image placeholder draws.
private val PREVIEW_READER_MARKDOWN = """
    # Counting the street trees of a small city

    *By Mara Ellison*

    The survey began with a question nobody at the council could answer: how many trees line our streets?

    ## How the count worked

    Forty volunteers split the city into 212 blocks. Each pair walked one block an evening.

    ![A map of the 212 survey blocks](https://images.example.invalid/street-trees/survey-blocks-map.png)

    - 212 blocks, two walkers each
    - Trunk girth at chest height
    - Species, bark state and verge width

    ### Planting from the survey

    The council now plants 300 trees a year, chosen from the survey. The spreadsheet is on the [council's open data page](https://data.example.org/street-trees).
""".trimIndent()

/** Every tab of an article with all six local archives, the AI Markdown tab selected. */
@Preview(name = "Tab row • all tabs • light", showBackground = true, widthDp = 375)
@Composable
private fun ArticleDetailTabRowLightPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleDetailTabRow(selectedTabIndex = 3, tabs = detailTabsFor(PREVIEW_ALL_ARCHIVE_KEYS))
    }
}

@Preview(
    name = "Tab row • all tabs • dark",
    showBackground = true,
    widthDp = 375,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ArticleDetailTabRowDarkPreview() {
    TrailsTheme(darkTheme = true) {
        ArticleDetailTabRow(selectedTabIndex = 3, tabs = detailTabsFor(PREVIEW_ALL_ARCHIVE_KEYS))
    }
}

private val PREVIEW_ALL_ARCHIVE_KEYS =
    listOf("singlefile", "monolith", "readability", "markdown", "rendered", "ai_markdown")

/** A new save: Readability is in, SingleFile failed, the rest are on their way. */
private val PREVIEW_MIXED_LOADS = mapOf(
    "readability" to ArchiveTabLoad.READY,
    "ai_markdown" to ArchiveTabLoad.LOADING,
    "markdown" to ArchiveTabLoad.LOADING,
    "singlefile" to ArchiveTabLoad.FAILED,
    "monolith" to ArchiveTabLoad.LOADING,
    "rendered" to ArchiveTabLoad.LOADING,
)

@Preview(name = "Tab row • marks • light", showBackground = true, widthDp = 375)
@Composable
private fun ArticleDetailTabRowMarksLightPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleDetailTabRow(selectedTabIndex = READER_TAB_INDEX, tabs = detailTabsFor(PREVIEW_ALL_ARCHIVE_KEYS), loads = PREVIEW_MIXED_LOADS)
    }
}

@Preview(
    name = "Tab row • marks • dark",
    showBackground = true,
    widthDp = 375,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ArticleDetailTabRowMarksDarkPreview() {
    TrailsTheme(darkTheme = true) {
        ArticleDetailTabRow(selectedTabIndex = 5, tabs = detailTabsFor(PREVIEW_ALL_ARCHIVE_KEYS), loads = PREVIEW_MIXED_LOADS)
    }
}

/** Worst case: every tab at a large font, offline, one failed and the rest waiting. */
@Preview(name = "Tab row • marks • worst", showBackground = true, widthDp = 360, fontScale = 2f)
@Composable
private fun ArticleDetailTabRowMarksWorstPreview() {
    TrailsTheme(darkTheme = false) {
        ArticleDetailTabRow(
            selectedTabIndex = WEB_TAB_INDEX,
            tabs = detailTabsFor(PREVIEW_ALL_ARCHIVE_KEYS),
            loads = PREVIEW_ALL_ARCHIVE_KEYS.associateWith {
                if (it == "singlefile") ArchiveTabLoad.FAILED else ArchiveTabLoad.WAITING
            },
        )
    }
}

/** A Reader body on the theme's background, as the article screen draws it. */
@Composable
private fun ReaderBodyPreview(body: ReaderBody, darkTheme: Boolean = false) {
    TrailsTheme(darkTheme = darkTheme) {
        Surface(color = MaterialTheme.colorScheme.background) {
            ReaderBodyView(body = body, text = "", onRetry = {}, onReadText = {})
        }
    }
}

@Preview(name = "Reader notice • waiting • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderWaitingLightPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.WAITING))
}

@Preview(
    name = "Reader notice • waiting • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 900,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ReaderWaitingDarkPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.WAITING), darkTheme = true)
}

@Preview(name = "Reader notice • offline • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderOfflinePreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.OFFLINE))
}

@Preview(name = "Reader notice • failed • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderFailedLightPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.FAILED))
}

@Preview(
    name = "Reader notice • failed • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 900,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ReaderFailedDarkPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.FAILED), darkTheme = true)
}

@Preview(name = "Reader notice • no text • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderNoTextPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.NO_TEXT))
}

@Preview(name = "Text tab notice • empty • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderEmptyPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.EMPTY))
}

@Preview(name = "Text tab notice • could not be opened • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderUnreadablePreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.UNREADABLE))
}

@Preview(name = "Reader skeleton • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ReaderSkeletonLightPreview() {
    ReaderBodyPreview(ReaderBody.Loading)
}

@Preview(
    name = "Reader skeleton • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 900,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ReaderSkeletonDarkPreview() {
    ReaderBodyPreview(ReaderBody.Loading, darkTheme = true)
}

@Preview(name = "Archive tab • archiving • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ArchivePendingLightPreview() {
    ReaderBodyPreview(ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING))
}

@Preview(
    name = "Archive tab • text ready • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 900,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ArchivePendingTextReadyDarkPreview() {
    ReaderBodyPreview(ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING_TEXT_READY), darkTheme = true)
}

@Preview(name = "Archive tab • failed • light", showBackground = true, widthDp = 411, heightDp = 900)
@Composable
private fun ArchivePendingFailedPreview() {
    ReaderBodyPreview(ReaderBody.ArchivePending(ArchiveViewNotice.FAILED))
}

@Preview(name = "Archive tab • waiting • large font", showBackground = true, widthDp = 411, heightDp = 600, fontScale = 2f)
@Composable
private fun ArchivePendingWaitingLargeFontPreview() {
    ReaderBodyPreview(ReaderBody.ArchivePending(ArchiveViewNotice.WAITING_FOR_CONNECTION))
}

/** At twice the font size the notice scrolls rather than hiding its line. */
@Preview(name = "Reader notice • failed • large font", showBackground = true, widthDp = 411, heightDp = 600, fontScale = 2f)
@Composable
private fun ReaderFailedLargeFontPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.FAILED))
}

/** On a tablet the notice stays centred in the 680 dp reading column. */
@Preview(name = "Reader notice • waiting • tablet", showBackground = true, widthDp = 900, heightDp = 900)
@Composable
private fun ReaderWaitingTabletPreview() {
    ReaderBodyPreview(ReaderBody.Notice(ReaderNoticeKind.WAITING))
}

/**
 * The bottom row of the article detail screen: one labelled tab per entry of [tabs], on the
 * surface with a hairline above. It scrolls when the tabs do not fit; the selected tab is in
 * the accent with a 3 dp underline. An archive tab carries the mark of its entry in [loads]:
 * none when ready (or absent), the turning arc while loading or waiting, the circled "!" when failed.
 */
@Composable
fun ArticleDetailTabRow(
    modifier: Modifier = Modifier,
    selectedTabIndex: Int = WEB_TAB_INDEX,
    tabs: List<DetailTab> = detailTabsFor(emptyList()),
    loads: Map<String, ArchiveTabLoad> = emptyMap(),
    onTabSelected: (Int) -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    // A tab that turns failed is read out once, even when focus is elsewhere; ready tabs are not,
    // so a run that lands six archives does not chatter.
    val failedLabels = tabs.filter { tab -> tab.archiveType?.let { loads[it.archiveKey] } == ArchiveTabLoad.FAILED }
        .map { it.label }
    val failedNames = if (failedLabels.isEmpty()) "" else "Could not archive: ${failedLabels.joinToString()}"
    Column(modifier = modifier.windowInsetsPadding(WindowInsets.navigationBars)) {
        if (failedNames.isNotEmpty()) {
            Box(
                Modifier.size(0.dp).semantics {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = failedNames
                },
            )
        }
        HorizontalDivider(thickness = Dp.Hairline, color = colors.outlineVariant)
        SecondaryScrollableTabRow(
            selectedTabIndex = selectedTabIndex,
            containerColor = colors.surface,
            contentColor = colors.onSurfaceVariant,
            edgePadding = 16.dp,
            minTabWidth = TAB_MIN_WIDTH,
            indicator = {
                TabRowDefaults.SecondaryIndicator(
                    modifier = Modifier
                        .tabIndicatorOffset(selectedTabIndex, matchContentSize = false)
                        .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)),
                    height = 3.dp,
                    color = colors.primary,
                )
            },
            divider = {},
        ) {
            tabs.forEachIndexed { index, tab ->
                ArticleDetailTab(
                    tab = tab,
                    selected = selectedTabIndex == index,
                    load = tab.archiveType?.let { loads[it.archiveKey] } ?: ArchiveTabLoad.READY,
                    onClick = { onTabSelected(index) },
                )
            }
        }
    }
}

/** The accessible name of a tab: its label, then the state of its archive when it is not ready. */
internal fun tabAccessibleName(label: String, load: ArchiveTabLoad): String = when (load) {
    ArchiveTabLoad.READY -> label
    ArchiveTabLoad.LOADING -> "$label, loading"
    ArchiveTabLoad.WAITING -> "$label, waiting for connection"
    ArchiveTabLoad.FAILED -> "$label, failed"
}

/** The size of a tab mark (`size-icon-sm`) and its offset from the tab's top-end corner (`space-2`). */
private val TAB_MARK_SIZE = 18.dp

/** The narrowest a tab of the row is (`size-tab-min`). */
private val TAB_MIN_WIDTH = 90.dp
private val TAB_MARK_OFFSET = 8.dp

/** The time of one turn of the loading arc, and of the mark's fade when its archive lands. */
private const val TAB_MARK_TURN_MS = 1_000
private const val TAB_MARK_FADE_MS = 150

/**
 * One tab: a 24 dp outline icon over a one-line label. Its accessible name is the label and, for
 * an archive not ready, its state ([tabAccessibleName]). The mark of [load] lies over the
 * top-end corner and takes no width; a loading or waiting tab dims its icon to 60 %.
 */
@Composable
private fun ArticleDetailTab(tab: DetailTab, selected: Boolean, load: ArchiveTabLoad, onClick: () -> Unit) {
    val iconAlpha = animateFloatAsState(
        targetValue = if (load == ArchiveTabLoad.LOADING || load == ArchiveTabLoad.WAITING) 0.6f else 1f,
        animationSpec = tween(TAB_MARK_FADE_MS),
        label = "tabIconAlpha",
    )
    Box {
        Tab(
            selected = selected,
            onClick = onClick,
            modifier = Modifier
                // The box does not pass the row's minimum tab width on, so the tab takes it
                // itself: it fills its slot, and its icon and label stay centred over the indicator.
                .widthIn(min = TAB_MIN_WIDTH)
                .height(64.dp)
                // A ready tab is named by its label; any other state is named with the label.
                .then(
                    if (load == ArchiveTabLoad.READY) Modifier
                    else Modifier.semantics { contentDescription = tabAccessibleName(tab.label, load) }
                ),
            selectedContentColor = MaterialTheme.colorScheme.primary,
            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Icon(tab.icon, contentDescription = null, modifier = Modifier.size(24.dp).graphicsLayer { alpha = iconAlpha.value })
            Spacer(Modifier.height(2.dp))
            Text(
                text = tab.label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        AnimatedVisibility(
            visible = load != ArchiveTabLoad.READY,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = TAB_MARK_OFFSET, end = TAB_MARK_OFFSET),
            enter = fadeIn(tween(TAB_MARK_FADE_MS)),
            exit = fadeOut(tween(TAB_MARK_FADE_MS)),
        ) {
            TabMark(failed = load == ArchiveTabLoad.FAILED, waiting = load == ArchiveTabLoad.WAITING)
        }
    }
}

/**
 * The mark of a tab: the circled "!" in the error colour when [failed], else the open arc in the
 * secondary text colour, turning once a second while the archive is on its way. The arc holds still
 * while [waiting] for a connection, so an offline phone shows no endless motion, and when the
 * system turns animations off.
 */
@Composable
private fun TabMark(failed: Boolean, waiting: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    if (failed) {
        Icon(ArchiveTabIcons.FailedMark, contentDescription = null, tint = colors.error, modifier = Modifier.size(TAB_MARK_SIZE))
        return
    }
    val turning = !waiting && !rememberAnimationsOff()
    // The angle is a State read only in the layer block, so each frame redraws the layer and
    // never recomposes the tab.
    val angle: State<Float>? = if (turning) {
        rememberInfiniteTransition(label = "tabMark").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(TAB_MARK_TURN_MS, easing = LinearEasing)),
            label = "tabMarkTurn",
        )
    } else {
        null
    }
    Icon(
        ArchiveTabIcons.LoadingMark,
        contentDescription = null,
        tint = colors.onSurfaceVariant,
        modifier = Modifier.size(TAB_MARK_SIZE).graphicsLayer { rotationZ = angle?.value ?: 0f },
    )
}

/**
 * Whether the system turned animations off (the animator duration scale is 0): reduced motion.
 * It is read again each time the screen resumes, so a change made in the system settings while
 * the article is open takes hold on return.
 */
@Composable
private fun rememberAnimationsOff(): Boolean {
    val context = LocalContext.current
    fun read() = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    var off by remember(context) { mutableStateOf(read()) }
    LifecycleResumeEffect(context) {
        off = read()
        onPauseOrDispose {}
    }
    return off
}

@Composable
fun ArticleDetails(
    modifier: Modifier = Modifier,
    selectedTabIndex: Int = 1,
    article: Article,
    tabs: List<DetailTab> = detailTabsFor(emptyList()),
    selectedArchiveContent: String? = null,
    readerBody: ReaderBody = ReaderBody.Loading,
    selectedArchiveLoadFailed: Boolean = false,
    pendingArchiveKeys: Set<String> = emptySet(),
    failedArchiveKeys: Set<String> = emptySet(),
    archiveTabLoads: Map<String, ArchiveTabLoad> = emptyMap(),
    archiveRetry: ArchiveRetryState = ArchiveRetryState.Idle,
    online: Boolean = true,
    onRetry: (() -> Unit)? = null,
    onReadText: (() -> Unit)? = null,
    onTabSelected: ((Int) -> Unit)? = null,
    onOpenInBrowser: (String) -> Unit = {},
) {
    AnimatedContent(
        targetState = selectedTabIndex,
        modifier = modifier
    ) { targetIndex ->
        when {
            targetIndex == 0 -> ReaderBodyView(
                body = if (!article.text.isNullOrBlank()) ReaderBody.Text else readerBody,
                text = article.text.orEmpty(),
                onRetry = onRetry,
            )
            targetIndex == 1 -> {
                val copyIndex = savedCopyTabIndex(tabs, archiveTabLoads, hasText = !article.text.isNullOrBlank())
                ArticleWebView(
                    url = article.url ?: article.givenUrl ?: "https://www.google.com/",
                    online = online,
                    onOpenInBrowser = onOpenInBrowser,
                    onOpenSavedCopy = copyIndex?.let { index -> onTabSelected?.let { select -> { select(index) } } },
                    copyIsText = copyIndex == READER_TAB_INDEX,
                )
            }
            else -> {
                val archiveType = tabs.getOrNull(targetIndex)?.archiveType
                if (archiveType != null) {
                    if (archiveType.archiveKey in pendingArchiveKeys) {
                        // The archive is not on the phone yet: on its way, waiting or failed.
                        val load = archiveTabLoads[archiveType.archiveKey]
                            ?: if (online) ArchiveTabLoad.LOADING else ArchiveTabLoad.WAITING
                        ReaderBodyView(
                            body = pendingArchiveBodyFor(
                                load = load,
                                downloadFailed = archiveType.archiveKey in failedArchiveKeys,
                                hasText = !article.text.isNullOrBlank(),
                                retry = archiveRetry,
                                // The Reader text or another archive is on the phone.
                                othersKept = !article.text.isNullOrBlank() ||
                                    archiveTabLoads.any { (key, tabLoad) ->
                                        key != archiveType.archiveKey && tabLoad == ArchiveTabLoad.READY
                                    },
                            ),
                            text = "",
                            onRetry = onRetry,
                            onReadText = onReadText,
                        )
                    } else if (archiveType.providesText) {
                        ReaderBodyView(
                            body = archiveTabBodyFor(selectedArchiveContent, selectedArchiveLoadFailed),
                            text = selectedArchiveContent.orEmpty(),
                        )
                    } else {
                        ArticleArchiveWebView(selectedArchiveContent ?: "")
                    }
                }
            }
        }
    }
}

@Composable
fun ArticleArchiveWebView(
    htmlContent: String,
    modifier: Modifier = Modifier,
) {
    val webViewState = rememberWebViewState(url = "about:blank")

    // Reactively update WebView content when htmlContent changes
    LaunchedEffect(htmlContent) {
        if (htmlContent.isNotEmpty()) {
            webViewState.content = WebContent.Data(
                data = htmlContent,
                mimeType = "text/html",
                encoding = "UTF-8",
            )
        }
    }

    Column(modifier = modifier) {
        WebView(
            state = webViewState,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(),
            onCreated = { webView -> webView.settings.applyArchiveSettings() },
            client = remember { AccompanistWebViewClient() }
        )
    }
}

/**
 * A saved archive is a still copy of a third-party page: it is shown without running its
 * scripts, and it cannot read the phone's files or content providers.
 */
internal fun WebSettings.applyArchiveSettings() {
    javaScriptEnabled = false
    domStorageEnabled = false
    allowFileAccess = false
    allowContentAccess = false
}

/**
 * The reader text: Markdown in the reading column, with the reading heading scale, a 16 dp
 * gutter, a 680 dp centred width and the broken-image placeholder. A leading front matter
 * block is not drawn ([withoutFrontMatter]).
 */
@Composable
fun ArticleMarkdown(
    content: String,
    modifier: Modifier = Modifier
) {
    val body = remember(content) { withoutFrontMatter(content) }
    Markdown(
        content = body,
        modifier = modifier.fillMaxSize(),
        colors = markdownColor(),
        typography = readerMarkdownTypography(),
        padding = readerMarkdownPadding(),
        imageTransformer = Coil3ImageTransformerImpl,
        components = readerMarkdownComponents(),
        success = { state, components, columnModifier -> ReaderColumn(state, components, columnModifier) },
    )
}
