package com.jayteealao.trails.screens.articleDetail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jayteealao.trails.screens.components.TRY_AGAIN
import com.jayteealao.trails.screens.theme.piazzollaFont

/**
 * A quiet notice that the Reader shows in place of text: a title and one line. Every notice but
 * [OFFLINE] names the Web tab as the way to read now; offline, the Web tab cannot load either.
 * [isError] notices draw their icon in the error colour, always beside their words.
 */
enum class ReaderNoticeKind(val title: String, val line: String, val isError: Boolean) {
    WAITING(
        "The text is on its way",
        "It arrives soon after you save an article. The Web tab works now.",
        false,
    ),
    OFFLINE(
        "You’re offline",
        "The text downloads when you’re back online. Articles you opened before still read offline.",
        false,
    ),
    NO_TEXT(
        "No reader text for this article",
        "The archive kept no text for this page. Read it on the Web tab.",
        false,
    ),
    FAILED(
        "The archive failed",
        "There is no reader text for this article. Try again, or read it on the Web tab.",
        true,
    ),
    EMPTY(
        "This text is empty",
        "The archive saved no words for this page. Read it on the Web tab.",
        false,
    ),
    UNREADABLE(
        "The text could not be opened",
        "The saved file did not open. Read the article on the Web tab.",
        true,
    ),
}

/**
 * A notice of an archive tab whose archive is not on the phone yet. Unlike a [ReaderNoticeKind],
 * it speaks of this view, not of the article text: the Reader and the Web tab still work.
 */
enum class ArchiveViewNotice(val title: String, val line: String, val isError: Boolean) {
    ARCHIVING(
        "Archiving this view",
        "It usually takes under 2 minutes. It opens here by itself when it is ready.",
        false,
    ),

    /** Archiving, and the article has its text: the notice offers the Reader tab. */
    ARCHIVING_TEXT_READY(
        "Archiving this view",
        "The Reader tab has the text already. This view opens here by itself when it is ready.",
        false,
    ),
    WAITING_FOR_CONNECTION(
        "Waiting for connection",
        "This view finishes archiving when the phone is back online. Nothing you saved is lost.",
        false,
    ),
    FAILED(
        "This view could not be archived",
        "The page did not save in this form. The other views are kept.",
        true,
    ),
}

/** The line of the failed archive-view notice when no other view of the article is kept either. */
internal const val NO_VIEW_KEPT_LINE = "None of the views could be archived. Try again, or read the page on the Web tab."

/** What a text body of the article screen shows: the text, the skeleton, or a notice. */
sealed interface ReaderBody {
    data object Text : ReaderBody
    data object Loading : ReaderBody

    /**
     * The notice of an archive tab whose archive is not on the phone yet. [retry] is where a
     * retry of the archive stands, and [othersKept] whether another view of the article is on the
     * phone, for [ArchiveViewNotice.FAILED] only.
     */
    data class ArchivePending(
        val notice: ArchiveViewNotice,
        val retry: ArchiveRetryState = ArchiveRetryState.Idle,
        val othersKept: Boolean = true,
    ) : ReaderBody

    /**
     * A notice alone; the skeleton is [Loading], the first read of an open. [retry] is where a
     * retry of the archive stands, for [ReaderNoticeKind.FAILED] only.
     */
    data class Notice(
        val kind: ReaderNoticeKind,
        val retry: ArchiveRetryState = ArchiveRetryState.Idle,
    ) : ReaderBody
}

/**
 * What the app knows about the text of the open article.
 *
 * @property hasText the stored text is not blank.
 * @property loaded the first read of this open has finished.
 * @property online the default network can reach the internet.
 * @property textDownloading a text archive is downloading to the phone.
 * @property textDownloadFailed a text archive download failed, and none is running.
 * @property remoteTextPending a text archive is on the server and not on the phone yet.
 * @property localTextArchive a text archive is stored on the phone.
 * @property localTextBlank the best stored text archive opened and holds no words.
 * @property localTextUnreadable no stored text archive could be opened.
 * @property articleStatus the status of the shared article on the server, or null.
 * @property savedLongAgo the article was saved more than [WAITING_CAP_MILLIS] ago.
 * @property retry where a retry of the archive stands.
 */
data class ReaderSignals(
    val hasText: Boolean,
    val loaded: Boolean,
    val online: Boolean,
    val textDownloading: Boolean = false,
    val textDownloadFailed: Boolean = false,
    val remoteTextPending: Boolean = false,
    val localTextArchive: Boolean = false,
    val localTextBlank: Boolean = false,
    val localTextUnreadable: Boolean = false,
    val articleStatus: String? = null,
    val savedLongAgo: Boolean = false,
    val retry: ArchiveRetryState = ArchiveRetryState.Idle,
)

/** How long the Reader says the text is on its way with no sign from the server: one day. */
const val WAITING_CAP_MILLIS: Long = 24L * 60 * 60 * 1000

/**
 * Whether an article saved at [timeAdded] (milliseconds, or seconds for old rows; 0 when not
 * known) is older than [WAITING_CAP_MILLIS] at [now].
 */
fun savedLongAgo(timeAdded: Long, now: Long): Boolean {
    if (timeAdded <= 0) return false
    val addedMillis = if (timeAdded < 100_000_000_000L) timeAdded * 1000 else timeAdded
    return now - addedMillis > WAITING_CAP_MILLIS
}

/**
 * The statuses of a shared article (`shared-types/WargMetadata.md`). The archive pipeline
 * derives `failed` and `abandoned` after a failure that left no usable archive, and `complete`
 * and `partial` once the archives are written, the text archives first.
 */
internal val FAILED_STATUSES = setOf("failed", "abandoned")
internal val DONE_STATUSES = setOf("complete", "partial")

/**
 * The Reader body for [s]: the text when there is any, else the skeleton on the first read,
 * else one quiet notice that says what is going on and how to read now. A final state (the
 * archive failed, or kept no text) outranks offline, because the text will not come once the
 * phone is back online.
 */
fun readerBodyFor(s: ReaderSignals): ReaderBody = when {
    s.hasText -> ReaderBody.Text
    !s.loaded -> ReaderBody.Loading
    // The notice alone, as drawn: the skeleton lines are the first read of an open, not a download.
    s.textDownloading -> if (s.online) ReaderBody.Notice(ReaderNoticeKind.WAITING) else offline()
    s.articleStatus in FAILED_STATUSES -> failedBody(s.retry)
    // A failed text download keeps its key in the server list, so it is told apart before the
    // pending check, which would otherwise say the text is on its way.
    s.textDownloadFailed -> if (s.online) ReaderBody.Notice(ReaderNoticeKind.UNREADABLE) else offline()
    s.remoteTextPending -> if (s.online) ReaderBody.Notice(ReaderNoticeKind.WAITING) else offline()
    s.localTextArchive && s.localTextBlank -> ReaderBody.Notice(ReaderNoticeKind.NO_TEXT)
    s.localTextArchive && s.localTextUnreadable -> ReaderBody.Notice(ReaderNoticeKind.UNREADABLE)
    s.articleStatus in DONE_STATUSES -> ReaderBody.Notice(ReaderNoticeKind.NO_TEXT)
    !s.online -> offline()
    // No status, nothing pending and saved a day ago: no archive is coming, so the Reader
    // stops promising one and points to the Web tab.
    s.articleStatus == null && s.savedLongAgo -> ReaderBody.Notice(ReaderNoticeKind.NO_TEXT)
    else -> ReaderBody.Notice(ReaderNoticeKind.WAITING)
}

/** The body of a failed archive: a running retry makes the text one that is on its way again. */
private fun failedBody(retry: ArchiveRetryState): ReaderBody = when {
    retry.isTrying -> ReaderBody.Notice(ReaderNoticeKind.WAITING)
    retry == ArchiveRetryState.Complete -> ReaderBody.Notice(ReaderNoticeKind.NO_TEXT)
    else -> ReaderBody.Notice(ReaderNoticeKind.FAILED, retry)
}

private fun offline() = ReaderBody.Notice(ReaderNoticeKind.OFFLINE)

// The measures of a Reader notice, as the approved reader-waiting board draws them; the reading
// column itself is READER_GUTTER and READER_MAX_WIDTH, the heading scale ReaderTypeScale.

/** The offset of a notice from the top of a tall reading area. */
internal val NOTICE_TOP_OFFSET: Dp = 96.dp

/** The widest a notice's words run. */
internal val NOTICE_MAX_WIDTH: Dp = 320.dp

/** The size of a notice icon. */
internal val NOTICE_ICON_SIZE: Dp = 40.dp

/** The notice offset for a reading area [height] tall: 96 dp, or 15 % of a short area. */
internal fun noticeTopOffset(height: Dp): Dp = minOf(NOTICE_TOP_OFFSET, height * 0.15f)

/**
 * The body of a text archive tab: the skeleton while its file is read, the could-not-open
 * notice when the read failed, the empty notice for a file with no words (front matter alone
 * has none), else the text.
 */
fun archiveTabBodyFor(content: String?, loadFailed: Boolean): ReaderBody = when {
    content == null -> if (loadFailed) ReaderBody.Notice(ReaderNoticeKind.UNREADABLE) else ReaderBody.Loading
    withoutFrontMatter(content).isBlank() -> ReaderBody.Notice(ReaderNoticeKind.EMPTY)
    else -> ReaderBody.Text
}

/**
 * The body of an archive tab whose archive is not on the phone yet, by its [load]: the
 * could-not-open notice when its download failed; "This view could not be archived" when the
 * run ended without it; "Waiting for connection" while offline; else "Archiving this view",
 * offering the Reader tab when the article [hasText]. The tab shows its archive once it lands.
 * A retry that is on its way ([retry]) makes a failed view one that is being archived again.
 * [othersKept]: another view of the article is on the phone, so the failed notice can say so.
 */
fun pendingArchiveBodyFor(
    load: ArchiveTabLoad,
    downloadFailed: Boolean,
    hasText: Boolean,
    retry: ArchiveRetryState = ArchiveRetryState.Idle,
    othersKept: Boolean = true,
): ReaderBody = when {
    downloadFailed -> ReaderBody.Notice(ReaderNoticeKind.UNREADABLE)
    load == ArchiveTabLoad.FAILED && !retry.isTrying ->
        ReaderBody.ArchivePending(ArchiveViewNotice.FAILED, retry, othersKept)
    load == ArchiveTabLoad.WAITING -> ReaderBody.ArchivePending(ArchiveViewNotice.WAITING_FOR_CONNECTION)
    hasText -> ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING_TEXT_READY)
    else -> ReaderBody.ArchivePending(ArchiveViewNotice.ARCHIVING)
}

/**
 * The line of the failed archive-view notice for [retry]: why a retry was not sent, or that the
 * page cannot be archived again, else the notice's own line, or [NO_VIEW_KEPT_LINE] when no other
 * view is kept ([othersKept] false).
 */
internal fun archiveViewFailedLine(retry: ArchiveRetryState, othersKept: Boolean = true): String = when (retry) {
    is ArchiveRetryState.NotSent -> failedNoticeLine(retry)
    ArchiveRetryState.NotRetryable -> "This page can’t be archived again. Read it on the Reader or Web tab."
    else -> if (othersKept) ArchiveViewNotice.FAILED.line else NO_VIEW_KEPT_LINE
}

/** The 24-unit outline icons of the notices, in the stroke of the tab icons. */
object ReaderNoticeIcons {
    /** An hourglass: the text is on its way. */
    val Waiting: ImageVector by lazy {
        ArchiveTabIcons.outlineIcon("Waiting", "M7 3h10M7 21h10M8 3c0 5 8 5 8 9s-8 4-8 9M16 3c0 5-8 5-8 9")
    }

    /** A crossed-out wifi signal: offline. */
    val Offline: ImageVector by lazy {
        ArchiveTabIcons.outlineIcon(
            "Offline",
            "M2 8.5a15 15 0 0 1 20 0M5.5 12.5a10 10 0 0 1 13 0M9 16.5a5 5 0 0 1 6 0M3 3l18 18",
        )
    }

    /** A page with one line: no text, or an empty text. */
    val NoText: ImageVector by lazy {
        ArchiveTabIcons.outlineIcon("No text", "M6 3h8l4 4v14H6z", "M9 13h6")
    }

    /** A circled exclamation mark: the archive failed, or its text did not open. */
    val Failed: ImageVector by lazy {
        ArchiveTabIcons.outlineIcon("Failed", "M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0", "M12 7v6M12 16.5v.5")
    }
}

/** The icon of an archive-view notice. */
val ArchiveViewNotice.icon: ImageVector
    get() = when (this) {
        ArchiveViewNotice.ARCHIVING, ArchiveViewNotice.ARCHIVING_TEXT_READY -> ReaderNoticeIcons.Waiting
        ArchiveViewNotice.WAITING_FOR_CONNECTION -> ReaderNoticeIcons.Offline
        ArchiveViewNotice.FAILED -> ReaderNoticeIcons.Failed
    }

/** The icon of a notice. */
val ReaderNoticeKind.icon: ImageVector
    get() = when (this) {
        ReaderNoticeKind.WAITING -> ReaderNoticeIcons.Waiting
        ReaderNoticeKind.OFFLINE -> ReaderNoticeIcons.Offline
        ReaderNoticeKind.NO_TEXT, ReaderNoticeKind.EMPTY -> ReaderNoticeIcons.NoText
        ReaderNoticeKind.FAILED, ReaderNoticeKind.UNREADABLE -> ReaderNoticeIcons.Failed
    }

private val NoticeTitleStyle = TextStyle(
    fontFamily = piazzollaFont,
    fontWeight = FontWeight.SemiBold,
    fontSize = 20.sp,
    lineHeight = 26.sp,
    lineBreak = LineBreak.Heading,
)

/** The widths of the skeleton lines, as fractions of the reading column. */
private val SkeletonLineWidths = listOf(0.92f, 1f, 0.84f, 1f, 0.96f, 0.70f, 1f, 0.88f, 1f, 0.60f)

/**
 * A quiet notice in the reading column: a [NOTICE_ICON_SIZE] outline icon, a title and one line, centred
 * [topOffset] from the top (96 dp, less on a short window). The words carry the state, so the icon is hidden from screen readers; the block
 * is a polite live region, so a notice that changes while the Reader is open is read out. The
 * failed notice offers Try again under its line when [onRetry] is given and the page can be
 * archived again; the button is outside the live region, so a screen reader reaches it on its own.
 */
@Composable
fun ReaderNotice(
    kind: ReaderNoticeKind,
    modifier: Modifier = Modifier,
    topOffset: Dp = NOTICE_TOP_OFFSET,
    retry: ArchiveRetryState = ArchiveRetryState.Idle,
    onRetry: (() -> Unit)? = null,
) {
    val action: (@Composable () -> Unit)? =
        if (kind == ReaderNoticeKind.FAILED && onRetry != null && retry != ArchiveRetryState.NotRetryable) {
            { Button(onClick = onRetry) { Text(TRY_AGAIN) } }
        } else {
            null
        }
    NoticeLayout(
        icon = kind.icon,
        isError = kind.isError,
        title = kind.title,
        line = if (kind == ReaderNoticeKind.FAILED) failedNoticeLine(retry) else kind.line,
        modifier = modifier,
        topOffset = topOffset,
        action = action,
    )
}

/**
 * The notice of an archive tab whose archive is not on the phone yet, laid out as a
 * [ReaderNotice]. "Archiving this view" with the text ready offers "Read the text" ([onReadText]);
 * the failed notice offers Try again ([onRetry]) when the page can be archived again, and its line
 * says where the last retry stands ([archiveViewFailedLine]).
 */
@Composable
fun ArchiveViewNoticeView(
    notice: ArchiveViewNotice,
    modifier: Modifier = Modifier,
    topOffset: Dp = NOTICE_TOP_OFFSET,
    retry: ArchiveRetryState = ArchiveRetryState.Idle,
    othersKept: Boolean = true,
    onRetry: (() -> Unit)? = null,
    onReadText: (() -> Unit)? = null,
) {
    val action: (@Composable () -> Unit)? = when {
        notice == ArchiveViewNotice.ARCHIVING_TEXT_READY && onReadText != null ->
            { { Button(onClick = onReadText) { Text("Read the text") } } }
        notice == ArchiveViewNotice.FAILED && onRetry != null && retry != ArchiveRetryState.NotRetryable ->
            { { Button(onClick = onRetry) { Text(TRY_AGAIN) } } }
        else -> null
    }
    NoticeLayout(
        icon = notice.icon,
        isError = notice.isError,
        title = notice.title,
        line = if (notice == ArchiveViewNotice.FAILED) archiveViewFailedLine(retry, othersKept) else notice.line,
        modifier = modifier,
        topOffset = topOffset,
        action = action,
    )
}

@Composable
private fun NoticeLayout(
    icon: ImageVector,
    isError: Boolean,
    title: String,
    line: String,
    modifier: Modifier,
    topOffset: Dp,
    action: (@Composable () -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = readerSidePadding(maxWidth))
                .padding(top = topOffset)
                .widthIn(max = NOTICE_MAX_WIDTH),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(NOTICE_ICON_SIZE),
                    tint = if (isError) colors.error else colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = title,
                    style = NoticeTitleStyle,
                    color = colors.onBackground,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (action != null) {
                // 40 dp to look at; the button itself adds the 48 dp touch target.
                Spacer(Modifier.height(12.dp))
                action()
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/**
 * Still skeleton lines in the reading column while the first read of an open runs: no spinner and
 * no shimmer, since nothing moves behind the text. Read out once as "Loading the text".
 */
@Composable
fun ReaderSkeleton(modifier: Modifier = Modifier) {
    val lineColor = MaterialTheme.colorScheme.surfaceVariant
    BoxWithConstraints(modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .padding(horizontal = readerSidePadding(maxWidth))
                .padding(top = 16.dp)
                .clearAndSetSemantics { contentDescription = "Loading the text" },
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SkeletonLineWidths.forEach { width ->
                Spacer(
                    Modifier
                        .fillMaxWidth(width)
                        .height(14.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(lineColor),
                )
            }
        }
    }
}

/** A text body of the article screen: [text] in the reading column, the skeleton, or a notice. */
@Composable
fun ReaderBodyView(
    body: ReaderBody,
    text: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    onReadText: (() -> Unit)? = null,
) {
    when (body) {
        ReaderBody.Text -> ArticleMarkdown(text, modifier)
        ReaderBody.Loading -> ReaderSkeleton(modifier.fillMaxSize())
        // The notice scrolls, so a large font or a short window never hides its words, and its
        // offset from the top shrinks on a short window (a phone in landscape).
        is ReaderBody.Notice -> BoxWithConstraints(modifier.fillMaxSize()) {
            val topOffset = noticeTopOffset(maxHeight)
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                ReaderNotice(body.kind, topOffset = topOffset, retry = body.retry, onRetry = onRetry)
            }
        }
        is ReaderBody.ArchivePending -> BoxWithConstraints(modifier.fillMaxSize()) {
            val topOffset = noticeTopOffset(maxHeight)
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                ArchiveViewNoticeView(
                    body.notice,
                    topOffset = topOffset,
                    retry = body.retry,
                    othersKept = body.othersKept,
                    onRetry = onRetry,
                    onReadText = onReadText,
                )
            }
        }
    }
}
