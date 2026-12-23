package com.jayteealao.trails.screens.articleDetail

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.google.accompanist.web.AccompanistWebViewClient
import com.google.accompanist.web.LoadingState
import com.google.accompanist.web.WebView
import com.google.accompanist.web.rememberWebViewState
import com.jayteealao.trails.screens.components.Notice
import com.jayteealao.trails.screens.components.NoticeAction
import com.jayteealao.trails.screens.components.NoticeActionStyle
import com.jayteealao.trails.screens.components.TRY_AGAIN
import com.jayteealao.trails.screens.theme.TrailsTheme
import timber.log.Timber

/** Tells [tab] why the page of [attempt] did not load; a failing part of a page is ignored. */
private class WebTabClient(
    private val tab: WebTabState,
    private val attempt: Int,
    private var pageUrl: String,
) : AccompanistWebViewClient() {
    private var pageStarted = false
    private var followedLink = false

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (request.isForMainFrame) {
            pageUrl = request.url.toString()
            // Redirects come here too, also those of the page itself; only a tap has a gesture.
            if (request.hasGesture()) {
                followedLink = true
                tab.followLink(attempt)
            }
        }
        return false
    }

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        pageStarted = true
        if (url != null) pageUrl = url
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest?, error: WebResourceError?) {
        // The platform reads the request without a check.
        if (request == null || error == null) return
        super.onReceivedError(view, request, error)
        if (request.isForMainFrame) report(webFailureKindFor(error.errorCode), request.url.toString())
    }

    /** Never goes on with a bad certificate. The callback does not say if it is the page's own. */
    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) {
        handler.cancel()
        val url = error?.url ?: pageUrl
        if (!pageStarted || isSamePage(url, pageUrl)) report(WebFailureKind.CERTIFICATE, url)
    }

    private fun report(kind: WebFailureKind, url: String) {
        Timber.w("web_tab failure: kind=%s site=%s attempt=%d", kind, siteOf(url), attempt)
        tab.report(attempt, WebFailure(kind, url), followedLink)
    }
}

/**
 * The web page at [url]. When it does not load, a notice that says why takes its place. A page
 * still loading after [SLOW_PAGE_MS] keeps loading under a quiet notice that says it is slow and,
 * when a saved copy is ready, offers it.
 *
 * @param online the phone can reach the internet.
 * @param onOpenInBrowser opens the address that did not load in a browser.
 * @param onOpenSavedCopy opens the saved copy of the page; null when none is ready.
 * @param copyIsText the saved copy is the Reader text, not a copy of the page.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ArticleWebView(
    url: String,
    modifier: Modifier = Modifier,
    online: Boolean = true,
    onOpenInBrowser: (String) -> Unit = {},
    onOpenSavedCopy: (() -> Unit)? = null,
    copyIsText: Boolean = false,
) {
    val tab = remember(url) { WebTabState(url, online) }
    LaunchedEffect(tab, online) { tab.onOnlineChanged(online) }

    val failure = tab.failure
    if (failure != null) {
        BackHandler(enabled = tab.followedLink) { tab.backToArticle() }
        WebTabNotice(
            failure = failure,
            isArticlePage = !tab.followedLink,
            onRetry = tab::retry,
            onOpenInBrowser = { onOpenInBrowser(failure.url) },
            onBack = tab::backToArticle,
            onOpenSavedCopy = onOpenSavedCopy.takeIf { !tab.followedLink },
            copyIsText = copyIsText,
            modifier = modifier.fillMaxSize(),
        )
    } else {
        // Each attempt has its own view and client, so a late report of an old one says nothing.
        key(tab, tab.attempt) {
            val webViewState = rememberWebViewState(url = tab.url)
            val client = remember { WebTabClient(tab, tab.attempt, tab.url) }
            val loadingState = webViewState.loadingState
            val loading = loadingState !is LoadingState.Finished
            // Only reads the loading state: the timer never reloads the page.
            LaunchedEffect(tab, tab.attempt, loading) { tab.watchLoad(tab.attempt, loading) }
            val covered = tab.slow && loading
            var webView by remember { mutableStateOf<WebView?>(null) }
            // The page under the slow notice is hidden from screen readers too, so they read only
            // the notice; it comes back when the notice goes.
            SideEffect {
                webView?.importantForAccessibility = if (covered) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                }
            }
            Column(modifier = modifier) {
                if (loadingState is LoadingState.Loading) WebTabProgress(loadingState.progress)
                Box(Modifier.fillMaxSize()) {
                    WebView(
                        state = webViewState,
                        modifier = Modifier.fillMaxSize(),
                        onCreated = {
                            it.settings.javaScriptEnabled = true
                            it.settings.domStorageEnabled = true
                            webView = it
                        },
                        onDispose = {
                            it.stopLoading()
                            it.destroy()
                        },
                        client = client,
                    )
                    if (covered) {
                        WebTabSlowNotice(
                            onOpenSavedCopy = onOpenSavedCopy,
                            copyIsText = copyIsText,
                            followedLink = tab.followedLink,
                            onBack = tab::backToArticle,
                            onKeepWaiting = tab::keepWaiting,
                            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                        )
                    }
                }
            }
        }
    }
}

/** How much of the page is loaded, from 0 to 1. */
@Composable
fun WebTabProgress(progress: Float, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress = { progress },
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .semantics { contentDescription = "Loading the page" },
    )
}

/** The words of the slow-page notice. */
internal const val SLOW_PAGE_TITLE = "The page is slow to load"
internal const val SLOW_PAGE_LINE_COPY = "It keeps loading here. The saved copy is ready to read now."
internal const val SLOW_PAGE_LINE_NO_COPY =
    "It keeps loading here. No saved copy is ready yet; the archive tabs show what is on its way."
internal const val SLOW_PAGE_LINE_LINK = "It keeps loading here. Go back to the article page, or wait for this one."
internal const val SLOW_PAGE_LINE_TEXT = "It keeps loading here. The text is ready to read now."
internal const val OPEN_SAVED_COPY = "Open the saved copy"
internal const val READ_THE_TEXT = "Read the text"

/** The label of the way to the saved copy: it names the Reader text when that is the copy. */
internal fun savedCopyLabel(copyIsText: Boolean): String = if (copyIsText) READ_THE_TEXT else OPEN_SAVED_COPY
internal const val BACK_TO_PAGE = "Back to the page"
internal const val KEEP_WAITING = "Keep waiting"

/**
 * The line of the slow-page notice: on a page a link led to, it makes no claim about saved copies,
 * since the copies are of the article page; else it says whether a saved copy is ready ([hasCopy]).
 */
internal fun slowPageLine(hasCopy: Boolean, followedLink: Boolean, copyIsText: Boolean = false): String = when {
    followedLink -> SLOW_PAGE_LINE_LINK
    hasCopy -> if (copyIsText) SLOW_PAGE_LINE_TEXT else SLOW_PAGE_LINE_COPY
    else -> SLOW_PAGE_LINE_NO_COPY
}

/** The space between the top of the Web tab and the slow-page notice (`space-6`). */
private val SLOW_NOTICE_TOP = 32.dp

/**
 * The quiet notice over a page that is slow to load: it offers the saved copy when
 * [onOpenSavedCopy] is given, else points to the archive tabs. On a page that a link led to
 * ([followedLink]) it offers the way back to the article page ([onBack]) instead. The page keeps
 * loading under it; "Keep waiting" ([onKeepWaiting]) puts the notice away and shows the page as
 * far as it has loaded.
 */
@Composable
fun WebTabSlowNotice(
    onOpenSavedCopy: (() -> Unit)?,
    modifier: Modifier = Modifier,
    copyIsText: Boolean = false,
    followedLink: Boolean = false,
    onBack: () -> Unit = {},
    onKeepWaiting: (() -> Unit)? = null,
) {
    val copy = onOpenSavedCopy.takeIf { !followedLink }
    Notice(
        icon = ReaderNoticeIcons.Waiting,
        title = SLOW_PAGE_TITLE,
        text = slowPageLine(hasCopy = copy != null, followedLink = followedLink, copyIsText = copyIsText),
        modifier = modifier,
        isError = false,
        topOffset = SLOW_NOTICE_TOP,
        actions = listOfNotNull(
            copy?.let { NoticeAction(savedCopyLabel(copyIsText), NoticeActionStyle.FILLED, it) },
            if (followedLink) NoticeAction(BACK_TO_PAGE, NoticeActionStyle.TEXT, onBack) else null,
            onKeepWaiting?.let { NoticeAction(KEEP_WAITING, NoticeActionStyle.TEXT, it) },
        ),
    )
}

/**
 * Why a page did not load, with the ways out. A page with a bad certificate has no Try again.
 * When a saved copy is ready ([onOpenSavedCopy]), it is the first way out and Try again follows it.
 *
 * @param isArticlePage it is the page of the article, not one that a link in it leads to.
 */
@Composable
fun WebTabNotice(
    failure: WebFailure,
    isArticlePage: Boolean,
    onRetry: () -> Unit,
    onOpenInBrowser: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSavedCopy: (() -> Unit)? = null,
    copyIsText: Boolean = false,
) {
    val kind = failure.kind
    val offline = kind == WebFailureKind.OFFLINE
    val words = webFailureWords(failure)
    Notice(
        icon = if (offline) ReaderNoticeIcons.Offline else ReaderNoticeIcons.Failed,
        title = words.title,
        text = words.text,
        modifier = modifier,
        isError = !offline,
        actions = buildList {
            onOpenSavedCopy?.let { add(NoticeAction(savedCopyLabel(copyIsText), NoticeActionStyle.FILLED, it)) }
            if (kind.canRetry) {
                val style = if (onOpenSavedCopy != null) NoticeActionStyle.TEXT else NoticeActionStyle.FILLED
                add(NoticeAction(TRY_AGAIN, style, onRetry))
            }
            if (kind.offersBrowser && isWebAddress(failure.url)) {
                add(NoticeAction("Open in browser", NoticeActionStyle.TEXT, onOpenInBrowser))
            }
            if (!kind.canRetry && !kind.offersBrowser && !isArticlePage) {
                add(NoticeAction("Back to the page", NoticeActionStyle.TEXT, onBack))
            }
        },
    )
}

private const val WORST_URL = "https://reading-room.archive.the-longest-subdomain-in-the-list.example.org/a"

@Composable
private fun WebTabPreview(failure: WebFailure, darkTheme: Boolean = false) {
    TrailsTheme(darkTheme = darkTheme) {
        Surface(color = MaterialTheme.colorScheme.background) {
            WebTabNotice(
                failure = failure,
                isArticlePage = true,
                onRetry = {},
                onOpenInBrowser = {},
                onBack = {},
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Preview(name = "Web tab • no answer • light", showBackground = true, widthDp = 411, heightDp = 700)
@Composable
private fun WebTabNoAnswerLightPreview() {
    WebTabPreview(WebFailure(WebFailureKind.NO_ANSWER, "https://example.org/a"))
}

@Preview(
    name = "Web tab • no answer • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 700,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun WebTabNoAnswerDarkPreview() {
    WebTabPreview(WebFailure(WebFailureKind.NO_ANSWER, "https://example.org/a"), darkTheme = true)
}

@Preview(name = "Web tab • offline • light", showBackground = true, widthDp = 411, heightDp = 700)
@Composable
private fun WebTabOfflinePreview() {
    WebTabPreview(WebFailure(WebFailureKind.OFFLINE, "https://example.org/a"))
}

@Preview(name = "Web tab • worst • light", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun WebTabWorstPreview() {
    WebTabPreview(WebFailure(WebFailureKind.CERTIFICATE, WORST_URL))
}

@Preview(name = "Web tab • large font", showBackground = true, widthDp = 360, heightDp = 640, fontScale = 2f)
@Composable
private fun WebTabLargeFontPreview() {
    WebTabPreview(WebFailure(WebFailureKind.CERTIFICATE, WORST_URL))
}

@Preview(name = "Web tab • slow • light", showBackground = true, widthDp = 411, heightDp = 700)
@Composable
private fun WebTabSlowPreview() {
    TrailsTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                WebTabProgress(0.45f)
                WebTabSlowNotice(onOpenSavedCopy = {}, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Preview(
    name = "Web tab • slow, no copy • dark",
    showBackground = true,
    widthDp = 411,
    heightDp = 700,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun WebTabSlowNoCopyDarkPreview() {
    TrailsTheme(darkTheme = true) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                WebTabProgress(0.45f)
                WebTabSlowNotice(onOpenSavedCopy = null, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Preview(name = "Web tab • slow • large font", showBackground = true, widthDp = 360, heightDp = 640, fontScale = 2f)
@Composable
private fun WebTabSlowLargeFontPreview() {
    TrailsTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            WebTabSlowNotice(onOpenSavedCopy = {}, modifier = Modifier.fillMaxSize())
        }
    }
}

@Preview(name = "Web tab • loading • light", showBackground = true, widthDp = 411, heightDp = 700)
@Composable
private fun WebTabLoadingPreview() {
    TrailsTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize()) { WebTabProgress(0.45f) }
        }
    }
}
