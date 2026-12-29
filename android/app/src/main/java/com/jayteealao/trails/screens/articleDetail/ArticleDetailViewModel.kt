package com.jayteealao.trails.screens.articleDetail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jayteealao.trails.common.NetworkMonitor
import com.jayteealao.trails.common.UrlModifier
import com.jayteealao.trails.common.di.dispatchers.Dispatcher
import com.jayteealao.trails.common.di.dispatchers.TrailsDispatchers
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.SharedPreferencesManager
import com.jayteealao.trails.data.archive.ArchiveDownload
import com.jayteealao.trails.data.archive.ArchiveRetryClient
import com.jayteealao.trails.data.archive.ArchiveService
import com.jayteealao.trails.data.archive.ArchiveStatus
import com.jayteealao.trails.data.archive.ArchiveType
import com.jayteealao.trails.data.archive.LocalArchive
import com.jayteealao.trails.data.archive.LocalArchiveDao
import com.jayteealao.trails.data.archive.TextSourceRank
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.screens.components.ErrorMessage
import com.jayteealao.trails.data.SettingsPreferenceKeys
import dagger.hilt.android.lifecycle.HiltViewModel
import io.yumemi.tartlet.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

// Internal data classes for grouping flow state
private data class ArticleGroup(
    val article: Article?,
    val selectedTabIndex: Int,
    val useFreedium: Boolean,
    val isLoading: Boolean,
)

private data class ArchiveGroup(
    val remoteArchives: Map<String, ArchiveStatus>,
    val localArchives: List<LocalArchive>,
    val textDownloading: Boolean,
    val textSource: String,
    val selectedArchiveContent: String?,
)

private data class NoticeGroup(
    val online: Boolean,
    val articleStatus: String?,
    val textDownloadFailed: Boolean,
    val localText: LocalText,
    val selectedArchiveLoadFailed: Boolean,
    val retries: Map<String, ArticleRetry>,
) {
    fun retryOf(itemId: String?): ArchiveRetryState = retries[itemId]?.retry ?: ArchiveRetryState.Idle
}

/**
 * How long after a save the article screen keeps the article's tags live, and expects every
 * archive kind while the server has written no status: 15 minutes.
 */
internal const val RECENT_SAVE_WINDOW_MS: Long = 15L * 60 * 1000

/**
 * Whether an article saved at [timeAdded] (milliseconds, or seconds for old rows; 0 when not
 * known) was saved within [RECENT_SAVE_WINDOW_MS] of [now].
 */
internal fun savedRecently(timeAdded: Long, now: Long): Boolean {
    if (timeAdded <= 0) return false
    return now - savedAtMillis(timeAdded) <= RECENT_SAVE_WINDOW_MS
}

/** How long after a time edge of the tabs they are worked out again. */
private const val EDGE_MARGIN_MS = 1_000L

/** [timeAdded] in milliseconds: old rows hold seconds. */
private fun savedAtMillis(timeAdded: Long): Long = if (timeAdded < 100_000_000_000L) timeAdded * 1000 else timeAdded

/**
 * The moments after [now] at which the tabs of an article saved at [timeAdded] change by time
 * alone: the end of [RECENT_SAVE_WINDOW_MS] and of [WAITING_CAP_MILLIS], in order.
 */
internal fun tabTimeEdges(timeAdded: Long, now: Long): List<Long> {
    if (timeAdded <= 0) return emptyList()
    val savedAt = savedAtMillis(timeAdded)
    // savedRecently holds through the window's last millisecond; savedLongAgo starts after the cap.
    return listOf(savedAt + RECENT_SAVE_WINDOW_MS + 1, savedAt + WAITING_CAP_MILLIS + 1).filter { it > now }
}

/** What the last read of the ranked local text archives found. */
private enum class LocalText { NONE, READABLE, BLANK, UNREADABLE }

@HiltViewModel
class ArticleDetailViewModel @Inject constructor(
    private val articleRepository: ArticleRepository,
    private val sharedPreferencesManager: SharedPreferencesManager,
    private val archiveService: ArchiveService,
    private val localArchiveDao: LocalArchiveDao,
    private val urlModifier: UrlModifier,
    private val networkMonitor: NetworkMonitor,
    private val archiveRetryClient: ArchiveRetryClient,
    @Dispatcher(TrailsDispatchers.IO) private val ioDispatcher: CoroutineDispatcher
): ViewModel(), Store<ArticleDetailState, ArticleDetailEvent> {

    /** The wall clock; tests set their own. */
    internal var clock: () -> Long = System::currentTimeMillis

    // The time the tabs and the Reader are worked out at. It moves when an article loads and at
    // each edge of tabTimeEdges, so the published tabs and the ones the ViewModel selects from
    // are always worked out at the same time.
    private val _nowMs = MutableStateFlow(clock())

    // The archive tabs the screen showed not ready for the open article since it opened, and that
    // article. Such a tab keeps its place until the article opens again, so a kind the run did not
    // make does not vanish under the person.
    @Volatile private var shownTabKeys: List<String> = emptyList()
    @Volatile private var shownTabsOf: String? = null

    // Tartlet Store implementation - Event handling
    private val _event = MutableSharedFlow<ArticleDetailEvent>()
    override val event: SharedFlow<ArticleDetailEvent> = _event.asSharedFlow()

    // Internal mutable states
    private val _article = MutableStateFlow<Article?>(null)
    private val _selectedTabIndex = MutableStateFlow(1)
    private val _isLoading = MutableStateFlow(false)
    private val _remoteArchives = MutableStateFlow<Map<String, ArchiveStatus>>(emptyMap())
    private val _localArchives = MutableStateFlow<List<LocalArchive>>(emptyList())
    private val _textDownloading = MutableStateFlow(false)
    private val _textSource = MutableStateFlow("")
    private val _selectedArchiveContent = MutableStateFlow<String?>(null)
    private val _articleStatus = MutableStateFlow<String?>(null)
    private val _textDownloadFailed = MutableStateFlow(false)
    private val _localText = MutableStateFlow(LocalText.NONE)
    private val _selectedArchiveLoadFailed = MutableStateFlow(false)
    private val _downloadStates = MutableStateFlow<Map<String, ArchiveDownload>>(emptyMap())

    private val retries = ArchiveRetries()

    private var archiveObserverJob: Job? = null

    /** The first read of the open article; a switch to another article cancels it. */
    private var openJob: Job? = null

    /** The text archives (key and download time) the last [offerBestText] read; null before one. */
    private var lastReadTextArchives: Set<Pair<String, Long>>? = null
    private var currentArticleId: String? = null

    private val useFreediumFlow = sharedPreferencesManager.preferenceChangesFlow()
        .filter { it == SettingsPreferenceKeys.USE_FREEDIUM }
        .map {
            Timber.d("Preference changed: $it")
            sharedPreferencesManager.getBoolean(it!!)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM)
        )

    // Intermediate flow groups for typed combine()
    private val articleGroupFlow = combine(
        _article, _selectedTabIndex, useFreediumFlow, _isLoading
    ) { article, tab, useFreedium, loading ->
        ArticleGroup(article, tab, useFreedium, loading)
    }

    private val archiveGroupFlow = combine(
        _remoteArchives, _localArchives, _textDownloading, _textSource, _selectedArchiveContent
    ) { remote, local, syncing, textSrc, selectedContent ->
        ArchiveGroup(remote, local, syncing, textSrc, selectedContent)
    }

    private val noticeGroupFlow = combine(
        networkMonitor.isOnline,
        combine(_articleStatus, retries.all, ::Pair),
        _textDownloadFailed,
        _localText,
        _selectedArchiveLoadFailed,
    ) { online, (status, retries), downloadFailed, localText, loadFailed ->
        NoticeGroup(online, status, downloadFailed, localText, loadFailed, retries)
    }

    // Tartlet Store implementation - Consolidated state
    private val _state = combine(articleGroupFlow, archiveGroupFlow, noticeGroupFlow, _downloadStates, _nowMs) { ag, arc, ng, downloads, nowMs ->
        val localKeys = arc.localArchives.map { it.archiveKey }.toSet()
        // Every archive the article will get has a tab from the save on, each with its state.
        val loads = archiveTabLoads(
            localKeys = localKeys,
            remote = arc.remoteArchives,
            downloads = downloads,
            status = ng.articleStatus,
            online = ng.online,
            savedAtMs = ag.article?.timeAdded ?: 0L,
            nowMs = nowMs,
            shown = shownTabsFor(ag.article?.itemId),
        )
        val tabKeys = loads.keys.toList()
        shownTabKeys = loads.filterValues { it != ArchiveTabLoad.READY }.keys.toList()
        ArticleDetailState(
            tabArchiveKeys = tabKeys,
            archiveTabLoads = loads,
            article = ag.article,
            selectedTabIndex = ag.selectedTabIndex,
            useFreedium = ag.useFreedium,
            isLoading = ag.isLoading,
            remoteArchives = arc.remoteArchives,
            localArchives = arc.localArchives,
            textDownloading = arc.textDownloading,
            textSource = arc.textSource,
            selectedArchiveContent = arc.selectedArchiveContent,
            online = ng.online,
            articleStatus = ng.articleStatus,
            selectedArchiveLoadFailed = ng.selectedArchiveLoadFailed,
            readerBody = readerBodyFor(readerSignals(ag, arc, ng, nowMs)),
            archiveRow = archiveRowFor(
                hasText = !ag.article?.text.isNullOrBlank(),
                status = ng.articleStatus,
                retry = ng.retryOf(ag.article?.itemId),
            ),
            archiveRetry = ng.retryOf(ag.article?.itemId),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ArticleDetailState(
            useFreedium = sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM)
        )
    )

    override val state: StateFlow<ArticleDetailState> = _state

    // Actions
    fun getArticle(itemId: String) {
        retries.onReopen(itemId)
        // Opening the article again is where tabs of kinds the run did not make go; the selection
        // moves off them first.
        val now = clock()
        keepSelectionOnItsArchive(tabKeysWith(nowMs = now, keepShown = false))
        shownTabsOf = null
        _nowMs.value = now
        // Tags the backend wrote since the last sync show now, not at the next sync run.
        articleRepository.pullRecentTags()

        // The same article opens again: read the stored text once more, so a better source
        // that arrived while it was open shows now. Keep a running observer.
        if (currentArticleId == itemId && _article.value?.itemId == itemId) {
            viewModelScope.launch(ioDispatcher) {
                try {
                    publishArticle(itemId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "getArticle($itemId) — reopen read failed")
                    tellOpenFailed(itemId)
                }
            }
            // Re-attach observer only if the previous one completed or was cancelled
            if (archiveObserverJob?.isActive != true) {
                loadArchives(itemId)
            }
            return
        }

        // Reset stale state when switching articles
        if (currentArticleId != null && currentArticleId != itemId) {
            _article.value = null
            _localArchives.value = emptyList()
            _remoteArchives.value = emptyMap()
            _selectedArchiveContent.value = null
            _selectedTabIndex.value = 1
            _textSource.value = ""
            _articleStatus.value = null
            _textDownloadFailed.value = false
            _localText.value = LocalText.NONE
            _selectedArchiveLoadFailed.value = false
            _downloadStates.value = emptyMap()
            archiveObserverJob?.cancel()
            openJob?.cancel()
        }
        currentArticleId = itemId

        openJob = viewModelScope.launch(ioDispatcher) {
            _isLoading.value = true
            try {
                // The stored article shows first; ranking the local text archives reads files.
                publishArticle(itemId)
                val archives = localArchiveDao.getArchivesForArticle(itemId)
                val localText = offerBestText(itemId, archives)
                // Another article opened while this one was read: nothing of this one shows.
                if (currentArticleId != itemId) return@launch
                _localText.value = localText
                lastReadTextArchives = textArchivesOf(archives)
                // A better-ranked text replaced the stored one: show it.
                if (archives.isNotEmpty()) publishArticle(itemId)

                // Start archive observation
                if (currentArticleId == itemId) loadArchives(itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "getArticle($itemId) — failed")
                tellOpenFailed(itemId)
            } finally {
                if (currentArticleId == itemId) _isLoading.value = false
            }
        }
    }

    /** Tells that [itemId] did not open, unless another article was opened since. */
    private suspend fun tellOpenFailed(itemId: String) {
        if (currentArticleId != itemId) return
        _event.emit(
            ArticleDetailEvent.ShowError(ErrorMessage.OPEN_FAILED) {
                if (currentArticleId == itemId) getArticle(itemId)
            }
        )
    }

    fun setSelectedTab(index: Int) {
        _selectedTabIndex.value = index
        _selectedArchiveContent.value = null
        _selectedArchiveLoadFailed.value = false

        // An archive tab loads its file; a tab whose archive is still on its way moves its
        // download to the front and loads it when the download lands (see the local archive
        // collector).
        val archiveType = getAvailableArchiveTypes().getOrNull(index - FIRST_ARCHIVE_TAB_INDEX) ?: return
        val ready = _localArchives.value.any { it.archiveKey == archiveType.archiveKey }
        Timber.d("archive tab tapped key=%s ready=%b", archiveType.archiveKey, ready)
        if (ready) {
            loadArchiveContent(archiveType)
        } else {
            currentArticleId?.let { archiveService.prioritizeDownload(it, archiveType) }
        }
    }

    fun markAsRead(itemId: String) {
        viewModelScope.launch(ioDispatcher) {
            try {
                articleRepository.setReadStatus(itemId, true)
                _event.emit(ArticleDetailEvent.ArticleMarkedAsRead(itemId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "markAsRead($itemId) — failed")
                _event.emit(ArticleDetailEvent.ShowError(ErrorMessage.MARK_READ_FAILED) { markAsRead(itemId) })
            }
        }
    }

    /**
     * Asks the server to run the failed archive of [itemId] again. A tap that is not allowed now
     * (a request is pending, or the status cannot be retried) does nothing.
     */
    fun retryArchive(itemId: String) {
        if (!retries.tap(itemId, state.value.online)) return
        viewModelScope.launch(ioDispatcher) {
            retries.onAnswer(itemId, archiveRetryClient.retry(itemId))
        }
    }

    private fun loadArchives(itemId: String) {
        Timber.d("loadArchives($itemId) — starting")
        archiveObserverJob?.cancel()
        archiveObserverJob = viewModelScope.launch(ioDispatcher) {
            val timeAdded = _article.value?.takeIf { it.itemId == itemId }?.timeAdded ?: 0L
            _nowMs.value = clock()
            // The expected tabs change by time alone at the edges of the save windows: work them
            // out again there, moving the selection first, as an arriving archive does.
            launch {
                for (edge in tabTimeEdges(timeAdded, _nowMs.value)) {
                    // A second past the edge, so a timer that wakes a little early still finds it passed.
                    delay((edge - clock()).coerceAtLeast(0L) + EDGE_MARGIN_MS)
                    val now = clock()
                    if (now < edge) continue
                    keepSelectionOnItsArchive(tabKeysWith(nowMs = now))
                    _nowMs.value = now
                }
            }

            // Show local archives immediately if any exist
            val existingArchives = localArchiveDao.getArchivesForArticle(itemId)
            if (existingArchives.isNotEmpty()) {
                Timber.d("loadArchives($itemId) — ${existingArchives.size} local archives, showing immediately")
                keepSelectionOnItsArchive(tabKeysWith(local = existingArchives.map { it.archiveKey }))
                _localArchives.value = existingArchives
            }

            // A new save gets its tags while it is open: keep them live from the backend until
            // the screen moves on (this job ends with the screen or another article).
            if (savedRecently(timeAdded, _nowMs.value)) {
                launch {
                    try {
                        articleRepository.watchRemoteTags(itemId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "loadArchives($itemId) — tag listener failed")
                    }
                }
            }

            // Syncing while a text archive downloads; a large archive never holds the Reader.
            launch {
                archiveService.observeDownloads(itemId).collect { states ->
                    _downloadStates.value = states
                    _textDownloading.value = states.any { (key, state) ->
                        state == ArchiveDownload.DOWNLOADING && ArchiveType.fromArchiveKey(key)?.providesText == true
                    }
                    val textStates = states.filterKeys { ArchiveType.fromArchiveKey(it)?.providesText == true }.values
                    _textDownloadFailed.value =
                        ArchiveDownload.FAILED in textStates && ArchiveDownload.DOWNLOADING !in textStates
                }
            }

            // The status of the shared article tells a failed archive from one still on its way.
            launch {
                archiveService.observeArticleStatus(itemId).collect { status ->
                    retries.onStatus(itemId, status)
                    // The status decides which kinds are still expected, so the tabs can change.
                    keepSelectionOnItsArchive(tabKeysWith(status = status))
                    _articleStatus.value = status
                }
            }

            // Back online: download what failed or waited while offline.
            launch {
                var wasOnline: Boolean? = null
                networkMonitor.isOnline.collect { online ->
                    val remote = _remoteArchives.value
                    if (online && wasOnline == false && remote.isNotEmpty()) {
                        try {
                            archiveService.syncArchives(itemId, remote)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "Failed to sync archives for $itemId after reconnecting")
                        }
                    }
                    if (online) retries.onOnline(itemId)
                    wasOnline = online
                }
            }

            // Always observe for new/updated archives (syncArchives skips an archive on disk or downloading)
            launch {
                localArchiveDao.observeArchives(itemId).collect { archives ->
                    Timber.d("loadArchives($itemId) — local emit: ${archives.size} archives [${archives.map { it.archiveKey }}]")
                    // A better source changes the stored text; the text on screen stays
                    // until the next open, unless there was none. The text is read before the
                    // new archives show, so the Reader never shows a notice for text it has.
                    // Only a change of the text archives is read again; a heavy archive row
                    // that lands leaves the text as it was.
                    val textArchives = textArchivesOf(archives)
                    if (textArchives != lastReadTextArchives) {
                        _localText.value = offerBestText(itemId, archives)
                        lastReadTextArchives = textArchives
                    }
                    if (_article.value?.text.isNullOrBlank()) {
                        publishArticle(itemId)
                    }
                    val selected = selectedArchiveType()
                    val wasLocal = selected != null && _localArchives.value.any { it.archiveKey == selected.archiveKey }
                    keepSelectionOnItsArchive(tabKeysWith(local = archives.map { it.archiveKey }))
                    _localArchives.value = archives
                    // The selected tab was waiting for its archive, and the download landed.
                    if (selected != null && !wasLocal && selectedArchiveType() == selected &&
                        archives.any { it.archiveKey == selected.archiveKey }
                    ) {
                        loadArchiveContent(selected)
                    }
                }
            }

            launch {
                Timber.d("loadArchives($itemId) — remote observer started")
                archiveService.observeRemoteArchives(itemId).collect { remoteMap ->
                    Timber.d("loadArchives($itemId) — remote emit: ${remoteMap.size} archives")
                    keepSelectionOnItsArchive(tabKeysWith(remote = remoteMap))
                    _remoteArchives.value = remoteMap

                    if (remoteMap.isNotEmpty()) {
                        try {
                            archiveService.syncArchives(itemId, remoteMap)
                            Timber.d("loadArchives($itemId) — downloads started")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "Failed to sync archives for $itemId")
                        }
                        try {
                            archiveService.applyWargMetadata(itemId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "Failed to apply Warg metadata for $itemId")
                        }
                    }
                }
            }
        }
    }

    /** Reads the article from Room and puts it, with its text, on screen. */
    private suspend fun publishArticle(itemId: String) {
        var article = articleRepository.getArticleById(itemId)
        Timber.d("publishArticle($itemId) — found=${article != null}, textSource=${article?.textSource}")
        if (useFreediumFlow.value && article != null) {
            article = article.copy(url = urlModifier.modifyUrl(article.url ?: article.givenUrl!!))
        }
        // A read that ends after another article opened must not replace it.
        if (currentArticleId != itemId) return
        _article.value = article
        _textSource.value = article?.textSource ?: ""
    }

    /**
     * Offers the best-ranked text archive of [archives] that has words as the stored text, per
     * [TextSourceRank]. A blank or unreadable archive gives way to the next one down, and so
     * does a run-together one while a text with paragraphs is below it. Returns what the read
     * found; the caller puts it in the notice state.
     */
    private suspend fun offerBestText(itemId: String, archives: List<LocalArchive>): LocalText {
        val keys = archives.map { it.archiveKey }
        val ranked = TextSourceRank.ORDER.filter { it in keys }
        var sawBlank = false
        var runTogether: Pair<String, String>? = null
        for (key in ranked) {
            val type = ArchiveType.fromArchiveKey(key) ?: continue
            val text = archiveService.readArchiveText(itemId, type)
            if (text == null) {
                Timber.w("offerBestText($itemId) — readArchiveText returned null for $key")
                continue
            }
            if (text.isBlank()) {
                sawBlank = true
                continue
            }
            if (TextSourceRank.isRunTogether(text)) {
                if (runTogether == null) runTogether = key to text
                continue
            }
            articleRepository.offerArticleText(itemId, text, key)
            return LocalText.READABLE
        }
        runTogether?.let { (key, text) ->
            articleRepository.offerArticleText(itemId, text, key)
            return LocalText.READABLE
        }
        return when {
            ranked.isEmpty() -> LocalText.NONE
            sawBlank -> LocalText.BLANK
            else -> LocalText.UNREADABLE
        }
    }

    private fun textArchivesOf(archives: List<LocalArchive>): Set<Pair<String, Long>> =
        archives.filter { TextSourceRank.rankOf(it.archiveKey) != null }
            .map { it.archiveKey to it.downloadedAt }
            .toSet()

    /** What the Reader body is decided from; see [readerBodyFor]. */
    private fun readerSignals(ag: ArticleGroup, arc: ArchiveGroup, ng: NoticeGroup, nowMs: Long): ReaderSignals {
        val localKeys = arc.localArchives.map { it.archiveKey }.toSet()
        fun isText(key: String) = ArchiveType.fromArchiveKey(key)?.providesText == true
        return ReaderSignals(
            hasText = !ag.article?.text.isNullOrBlank(),
            loaded = !ag.isLoading && ag.article != null,
            online = ng.online,
            textDownloading = arc.textDownloading,
            textDownloadFailed = ng.textDownloadFailed,
            remoteTextPending = arc.remoteArchives.keys.any { isText(it) && it !in localKeys },
            localTextArchive = localKeys.any(::isText),
            localTextBlank = ng.localText == LocalText.BLANK,
            localTextUnreadable = ng.localText == LocalText.UNREADABLE,
            articleStatus = ng.articleStatus,
            savedLongAgo = savedLongAgo(ag.article?.timeAdded ?: 0L, nowMs),
            retry = ng.retryOf(ag.article?.itemId),
        )
    }

    private fun loadArchiveContent(type: ArchiveType) {
        val itemId = _article.value?.itemId ?: return
        Timber.d("loadArchiveContent($itemId, ${type.archiveKey}) — reading")
        viewModelScope.launch(ioDispatcher) {
            val content = archiveService.readArchiveText(itemId, type)
            Timber.d("loadArchiveContent($itemId, ${type.archiveKey}) — got ${content?.length ?: 0} chars")
            // A slow read that ends after the person picked another tab or article shows nothing.
            if (currentArticleId == itemId && selectedArchiveType() == type) {
                _selectedArchiveContent.value = content
                _selectedArchiveLoadFailed.value = content == null
            }

            // A picked text tab goes through the same rank; the Reader text stays unless it was empty.
            if (type.providesText && content != null) {
                articleRepository.offerArticleText(itemId, content, type.archiveKey)
                if (_article.value?.text.isNullOrBlank()) {
                    publishArticle(itemId)
                }
            }
        }
    }

    /** The archive types that have a tab, in tab order: on the phone, on their way, or expected. */
    fun getAvailableArchiveTypes(): List<ArchiveType> = archiveTypesOf(tabKeysWith())

    /**
     * The archive keys that have a tab, from the current local archives, server map and status,
     * with any of the three replaced by a value that is about to be published.
     */
    private fun tabKeysWith(
        local: List<String> = _localArchives.value.map { it.archiveKey },
        remote: Map<String, ArchiveStatus> = _remoteArchives.value,
        status: String? = _articleStatus.value,
        nowMs: Long = _nowMs.value,
        keepShown: Boolean = true,
    ): List<String> {
        val savedAt = _article.value?.timeAdded ?: 0L
        val shown = if (keepShown) shownTabsFor(_article.value?.itemId) else emptyList()
        return tabArchiveKeys(local, remote, expectedArchiveKeys(remote, status, savedAt, nowMs) + shown)
    }

    /** The tabs shown for [itemId] since it opened; none for another article. */
    private fun shownTabsFor(itemId: String?): List<String> {
        if (itemId != shownTabsOf) {
            shownTabsOf = itemId
            shownTabKeys = emptyList()
        }
        return shownTabKeys
    }

    private fun archiveTypesOf(tabKeys: List<String>): List<ArchiveType> =
        detailTabsFor(tabKeys).mapNotNull { it.archiveType }

    private fun selectedArchiveType(): ArchiveType? =
        getAvailableArchiveTypes().getOrNull(_selectedTabIndex.value - FIRST_ARCHIVE_TAB_INDEX)

    /**
     * Tabs follow a fixed order, so an archive that arrives can take a place before the selected
     * one. Moves the selected archive tab to its archive's new place, or to the Reader tab when
     * its archive is gone. The Reader and Web tabs never move.
     */
    private fun keepSelectionOnItsArchive(newTabKeys: List<String>) {
        val selected = selectedArchiveType() ?: return
        val newPlace = archiveTypesOf(newTabKeys).indexOf(selected)
        if (newPlace >= 0) {
            _selectedTabIndex.value = FIRST_ARCHIVE_TAB_INDEX + newPlace
        } else {
            _selectedTabIndex.value = READER_TAB_INDEX
            _selectedArchiveContent.value = null
        }
    }

    override fun onCleared() {
        super.onCleared()
        archiveObserverJob?.cancel()
    }
}
