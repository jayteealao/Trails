package com.jayteealao.trails.screens.articleDetail

import androidx.compose.ui.graphics.vector.ImageVector
import com.jayteealao.trails.data.archive.ArchiveDownload
import com.jayteealao.trails.data.archive.ArchiveStatus
import com.jayteealao.trails.data.archive.ArchiveType

/** One tab of the article detail screen; [archiveType] is null for the Reader and Web tabs. */
data class DetailTab(val label: String, val icon: ImageVector, val archiveType: ArchiveType?)

const val READER_TAB_INDEX = 0
const val WEB_TAB_INDEX = 1
const val FIRST_ARCHIVE_TAB_INDEX = 2

/**
 * The tabs of the article detail screen in their fixed order: Reader, Web, then one tab per
 * archive of [archiveKeys] ([tabArchiveKeys]) in [ArchiveType.TAB_ORDER]. The tab row, the tab content and the view model all
 * read this one list, so a tab index always names the same archive in each of them.
 */
fun detailTabsFor(archiveKeys: Collection<String>): List<DetailTab> =
    listOf(
        DetailTab("Reader", ArchiveTabIcons.Reader, null),
        DetailTab("Web", ArchiveTabIcons.Web, null),
    ) + ArchiveType.inTabOrder(archiveKeys).map { DetailTab(it.displayName, it.icon, it) }

/**
 * The archive keys that have a tab: each archive on the phone, each archive that is ready on
 * the server and so is on its way to the phone, and each kind [expected] while its run is open
 * ([expectedArchiveKeys]). A tab whose archive is still on its way shows that it is loading, so
 * the person sees which tabs are coming.
 */
fun tabArchiveKeys(
    localKeys: Collection<String>,
    remote: Map<String, ArchiveStatus>,
    expected: Collection<String> = emptyList(),
): List<String> = (localKeys + remote.filterValues { it.isReady }.keys + expected).distinct()

/** The page copies the Web tab offers when the live page is slow or fails, best first. */
private val SAVED_COPY_ORDER = listOf(ArchiveType.SINGLEFILE, ArchiveType.MONOLITH, ArchiveType.RENDERED)

/**
 * The tab of the saved copy of the page: the first ready of SingleFile, Monolith and Rendered,
 * else the Reader tab when the article [hasText]; null when no copy is ready.
 */
fun savedCopyTabIndex(tabs: List<DetailTab>, loads: Map<String, ArchiveTabLoad>, hasText: Boolean): Int? {
    for (type in SAVED_COPY_ORDER) {
        if (loads[type.archiveKey] != ArchiveTabLoad.READY) continue
        val index = tabs.indexOfFirst { it.archiveType == type }
        if (index >= 0) return index
    }
    return if (hasText) READER_TAB_INDEX else null
}

/** Where the archive of one tab stands, as its tab mark shows it. */
enum class ArchiveTabLoad {
    /** On the phone: no mark. */
    READY,

    /** Being made on the server or downloading to the phone: the turning arc. */
    LOADING,

    /** On its way, but the phone is offline: the arc, read out as "waiting for connection". */
    WAITING,

    /** The run ended without it: the circled "!" and the failed notice. */
    FAILED,

    /** It is ready on the server but its download to the phone failed: the circled "!" and the could-not-open notice. */
    DOWNLOAD_FAILED;

    /** Either kind of failure: the tab shows the circled "!" and is read out as failed. */
    val failed: Boolean get() = this == FAILED || this == DOWNLOAD_FAILED
}

/** The statuses of a run that is still making archives. */
private val OPEN_RUN_STATUSES = setOf("pending", "processing")

/** The statuses of a run that ended with some archive missing. */
private val FAILED_RUN_STATUSES = setOf("partial", "failed", "abandoned")

/**
 * The archive kinds the article will get, besides the ones it has ([tabArchiveKeys]), so their tabs
 * show from the moment of saving and stay put while the archives arrive:
 * - every kind of [ArchiveType.TAB_ORDER] while the run is open: [status] `pending` or
 *   `processing`, or no status yet and the article saved within [RECENT_SAVE_WINDOW_MS];
 * - every kind with an entry on the server ([remote]), ready or not, once the run is `complete`:
 *   a kind the run did not make drops out;
 * - every kind of [ArchiveType.TAB_ORDER] once the run ended `partial`, `failed` or `abandoned`,
 *   for an article saved within [WAITING_CAP_MILLIS], so the tabs it showed stay as failed;
 *   an older article keeps only the kinds with an entry.
 * An old article with no status expects nothing, so the library never shows loading tabs.
 */
fun expectedArchiveKeys(
    remote: Map<String, ArchiveStatus>,
    status: String?,
    savedAtMs: Long,
    nowMs: Long,
): List<String> {
    val all = ArchiveType.TAB_ORDER.map { it.archiveKey }
    val withEntry = ArchiveType.inTabOrder(remote.keys).map { it.archiveKey }
    return when {
        status in OPEN_RUN_STATUSES -> all
        status == null -> if (savedRecently(savedAtMs, nowMs)) all else emptyList()
        status in FAILED_RUN_STATUSES -> if (savedLongAgo(savedAtMs, nowMs)) withEntry else all
        else -> withEntry
    }
}

/**
 * The state of each archive tab ([tabArchiveKeys] over [localKeys], [remote] and the expected kinds):
 * on the phone → [ArchiveTabLoad.READY]; its download failed → [ArchiveTabLoad.DOWNLOAD_FAILED]; not ready
 * on the server once the run ended `partial`, `failed` or `abandoned` → [ArchiveTabLoad.FAILED];
 * else on its way → [ArchiveTabLoad.LOADING], or [ArchiveTabLoad.WAITING] while not [online].
 * The [shown] kinds (the tabs the screen showed for this article since it opened) keep their
 * tab: one no longer expected and not ready, a kind the run did not make, is
 * [ArchiveTabLoad.FAILED], so no tab vanishes from under the person while the article is open.
 */
fun archiveTabLoads(
    localKeys: Collection<String>,
    remote: Map<String, ArchiveStatus>,
    downloads: Map<String, ArchiveDownload>,
    status: String?,
    online: Boolean,
    savedAtMs: Long,
    nowMs: Long,
    shown: Collection<String> = emptyList(),
): Map<String, ArchiveTabLoad> {
    val expected = expectedArchiveKeys(remote, status, savedAtMs, nowMs)
    return tabArchiveKeys(localKeys, remote, expected + shown).associateWith { key ->
        when {
            key in localKeys -> ArchiveTabLoad.READY
            downloads[key] == ArchiveDownload.FAILED -> ArchiveTabLoad.DOWNLOAD_FAILED
            status in FAILED_RUN_STATUSES && remote[key]?.isReady != true -> ArchiveTabLoad.FAILED
            key !in expected && remote[key]?.isReady != true -> ArchiveTabLoad.FAILED
            !online -> ArchiveTabLoad.WAITING
            else -> ArchiveTabLoad.LOADING
        }
    }
}
