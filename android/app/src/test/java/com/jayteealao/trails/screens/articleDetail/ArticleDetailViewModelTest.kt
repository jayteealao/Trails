package com.jayteealao.trails.screens.articleDetail

import com.jayteealao.trails.common.NetworkMonitor
import com.jayteealao.trails.common.UrlModifier
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.SharedPreferencesManager
import com.jayteealao.trails.data.archive.ArchiveDownload
import com.jayteealao.trails.data.archive.ArchiveRetryAnswer
import com.jayteealao.trails.data.archive.ArchiveRetryClient
import com.jayteealao.trails.data.archive.ArchiveService
import com.jayteealao.trails.data.archive.ArchiveStatus
import com.jayteealao.trails.data.archive.ArchiveType
import com.jayteealao.trails.data.archive.LocalArchive
import com.jayteealao.trails.data.archive.LocalArchiveDao
import com.jayteealao.trails.data.archive.RetryFailure
import com.jayteealao.trails.data.archive.TextSourceRank
import com.jayteealao.trails.data.local.database.Article
import com.jayteealao.trails.data.SettingsPreferenceKeys
import io.mockk.MockKAnnotations
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.just
import io.mockk.Runs
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

/**
 * Unit tests for ArticleDetailViewModel covering the four quality/reuse changes:
 *   - Nested combine() — no cast exceptions (B4 / quality-4)
 *   - Typed SettingsPreferenceKeys.USE_FREEDIUM filter (B4 / quality-6)
 *   - Injected UrlModifier singleton (B4 / reuse-5)
 *   - ArchiveType enum constants instead of magic strings (B4 / reuse-11)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArticleDetailViewModelTest {

    @MockK private lateinit var articleRepository: ArticleRepository
    @MockK private lateinit var sharedPreferencesManager: SharedPreferencesManager
    @MockK private lateinit var archiveService: ArchiveService
    @MockK private lateinit var localArchiveDao: LocalArchiveDao
    @MockK private lateinit var urlModifier: UrlModifier
    @MockK private lateinit var networkMonitor: NetworkMonitor

    /** Whether the phone is online, as the network monitor reports it. */
    private val online = MutableStateFlow(true)

    /** The status of the shared article on the server. */
    private val status = MutableStateFlow<String?>(null)

    /** Holds each retry request until the test answers it. */
    private class FakeArchiveRetryClient : ArchiveRetryClient {
        val requests = mutableListOf<Pair<String, CompletableDeferred<ArchiveRetryAnswer>>>()

        override suspend fun retry(itemId: String): ArchiveRetryAnswer {
            val answer = CompletableDeferred<ArchiveRetryAnswer>()
            requests += itemId to answer
            return answer.await()
        }
    }

    private val retryClient = FakeArchiveRetryClient()

    private val preferenceChangesFlow = MutableSharedFlow<String?>(extraBufferCapacity = 64)

    private val scheduler = TestCoroutineScheduler()
    private val testDispatcher = StandardTestDispatcher(scheduler)

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        Dispatchers.setMain(testDispatcher)

        // Default stubs — overridden per test as needed
        every { sharedPreferencesManager.preferenceChangesFlow() } returns preferenceChangesFlow
        every { sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM) } returns false
        every { sharedPreferencesManager.getBoolean(any(), any()) } returns false

        // Minimal stubs for archive operations (loadArchives path not exercised in most tests)
        coEvery { localArchiveDao.getArchivesForArticle(any()) } returns emptyList()
        every { localArchiveDao.observeArchives(any()) } returns emptyFlow()
        every { archiveService.observeRemoteArchives(any()) } returns emptyFlow()
        every { archiveService.observeDownloads(any()) } returns flowOf(emptyMap())
        every { archiveService.prioritizeDownload(any(), any()) } returns false
        coEvery { archiveService.applyWargMetadata(any()) } just Runs
        every { networkMonitor.isOnline } returns online
        every { archiveService.observeArticleStatus(any()) } returns status
        every { articleRepository.pullRecentTags() } just Runs
        coEvery { articleRepository.watchRemoteTags(any()) } just Runs
    }

    // ----- Tags of the open article -----

    @Test
    fun open_pullsTheNewTags_onOpenAndOnReopen() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("t1") } returns
            Article(itemId = "t1", url = "https://example.com/t1", givenUrl = "https://example.com/t1")
        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)

        viewModel.getArticle("t1")
        advanceUntilIdle()
        verify(exactly = 1) { articleRepository.pullRecentTags() }

        viewModel.getArticle("t1")
        advanceUntilIdle()
        verify(exactly = 2) { articleRepository.pullRecentTags() }
        collectJob.cancel()
    }

    @Test
    fun open_keepsTheTagsOfANewSaveLive_untilAnotherArticleOpens() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("new") } returns Article(
            itemId = "new", url = "https://example.com/new", givenUrl = "https://example.com/new",
            timeAdded = System.currentTimeMillis(),
        )
        coEvery { articleRepository.getArticleById("other") } returns
            Article(itemId = "other", url = "https://example.com/o", givenUrl = "https://example.com/o")
        val watching = CompletableDeferred<Unit>()
        var cancelled = false
        coEvery { articleRepository.watchRemoteTags("new") } coAnswers {
            watching.complete(Unit)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)

        viewModel.getArticle("new")
        advanceUntilIdle()
        assertTrue("the tags of the new save are watched", watching.isCompleted)
        assertFalse(cancelled)

        viewModel.getArticle("other")
        advanceUntilIdle()
        assertTrue("another article ends the watch", cancelled)
        coVerify(exactly = 0) { articleRepository.watchRemoteTags("other") }
        collectJob.cancel()
    }

    @Test
    fun open_doesNotWatchTheTagsOfAnArticleSavedLongAgo() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("old") } returns Article(
            itemId = "old", url = "https://example.com/old", givenUrl = "https://example.com/old",
            timeAdded = System.currentTimeMillis() - RECENT_SAVE_WINDOW_MS - 60_000,
        )
        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)

        viewModel.getArticle("old")
        advanceUntilIdle()

        coVerify(exactly = 0) { articleRepository.watchRemoteTags(any()) }
        collectJob.cancel()
    }

    @Test
    fun tabs_ofANewSaveWithNoStatus_turnFailedAtTheEndOfTheWindow_andKeepTheSelection() = runTest(scheduler) {
        val savedAt = 1_000_000_000_000L
        coEvery { articleRepository.getArticleById("new") } returns Article(
            itemId = "new", url = "https://example.com/new", givenUrl = "https://example.com/new",
            timeAdded = savedAt,
        )
        val viewModel = buildViewModel()
        // 14 minutes after the save, on the test's clock.
        val start = currentTime
        viewModel.clock = { savedAt + RECENT_SAVE_WINDOW_MS - 60_000 + (currentTime - start) }
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)

        viewModel.getArticle("new")
        runCurrent()
        val expected = viewModel.state.value.tabArchiveKeys
        assertTrue("every kind is expected while the window is open", expected.isNotEmpty())
        assertEquals(expected, viewModel.getAvailableArchiveTypes().map { it.archiveKey })
        viewModel.setSelectedTab(FIRST_ARCHIVE_TAB_INDEX)
        runCurrent()

        // The window closes with no status from the server: the tabs stay where they were, as
        // failed, the same for the screen and for the selection, which does not move.
        advanceTimeBy(60_000 + 2_000)
        runCurrent()
        assertEquals(expected, viewModel.state.value.tabArchiveKeys)
        assertEquals(expected, viewModel.getAvailableArchiveTypes().map { it.archiveKey })
        assertTrue(viewModel.state.value.archiveTabLoads.values.all { it == ArchiveTabLoad.FAILED })
        assertEquals(FIRST_ARCHIVE_TAB_INDEX, viewModel.state.value.selectedTabIndex)

        // Opening the article again is where they go.
        viewModel.getArticle("new")
        advanceTimeBy(1)
        runCurrent()
        assertEquals(emptyList<String>(), viewModel.state.value.tabArchiveKeys)
        collectJob.cancel()
    }

    /** The archive tabs whose archive is not on the phone. */
    private fun ArticleDetailState.notOnThePhone(): Set<String> =
        archiveTabLoads.filterValues { it != ArchiveTabLoad.READY }.keys

    @After
    fun tearDown() {
        clearAllMocks()
        Dispatchers.resetMain()
    }

    /**
     * Builds a fresh ViewModel with the shared testDispatcher so viewModelScope and
     * ioDispatcher share the same TestCoroutineScheduler — required for advanceUntilIdle()
     * to drain all coroutines.
     */
    private fun buildViewModel(): ArticleDetailViewModel = ArticleDetailViewModel(
        articleRepository = articleRepository,
        sharedPreferencesManager = sharedPreferencesManager,
        archiveService = archiveService,
        localArchiveDao = localArchiveDao,
        urlModifier = urlModifier,
        networkMonitor = networkMonitor,
        archiveRetryClient = retryClient,
        ioDispatcher = testDispatcher,
    )

    // ----- AC: state assembly — initial defaults -----

    @Test
    fun stateAssembly_initialState_hasDefaultValues() = runTest(scheduler) {
        val viewModel = buildViewModel()
        // Subscribe so WhileSubscribed activates the upstream combine chain
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        advanceUntilIdle()

        val s = viewModel.state.value
        assertNull(s.article)
        assertEquals(1, s.selectedTabIndex)
        assertFalse(s.useFreedium)
        assertFalse(s.isLoading)
        assertEquals(emptyMap<String, ArchiveStatus>(), s.remoteArchives)
        assertEquals(emptyList<LocalArchive>(), s.localArchives)
        assertFalse(s.textDownloading)
        assertEquals("", s.textSource)
        assertNull(s.selectedArchiveContent)

        collectJob.cancel()
    }

    // ----- AC: state assembly — getArticle populates article field -----

    @Test
    fun stateAssembly_getArticle_populatesArticleField() = runTest(scheduler) {
        val article = Article(
            itemId = "a1",
            url = "https://example.com",
            givenUrl = "https://example.com"
        )
        coEvery { articleRepository.getArticleById("a1") } returns article

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        advanceUntilIdle()

        viewModel.getArticle("a1")
        advanceUntilIdle()

        assertEquals("a1", viewModel.state.value.article?.itemId)
        collectJob.cancel()
    }

    @Test
    fun aSlowReadOfThePreviousArticle_doesNotReplaceTheOneOpenedAfterIt() = runTest(scheduler) {
        val slowA = CompletableDeferred<Article?>()
        coEvery { articleRepository.getArticleById("a1") } coAnswers { slowA.await() }
        coEvery { articleRepository.getArticleById("b2") } returns
            Article(itemId = "b2", url = "https://example.com/b2", givenUrl = "https://example.com/b2")

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        advanceUntilIdle()

        viewModel.getArticle("a1")
        advanceUntilIdle()
        viewModel.getArticle("b2")
        advanceUntilIdle()
        slowA.complete(Article(itemId = "a1", url = "https://example.com", givenUrl = "https://example.com"))
        advanceUntilIdle()

        assertEquals("b2", viewModel.state.value.article?.itemId)
        assertEquals(false, viewModel.state.value.isLoading)
        collectJob.cancel()
    }

    // ----- AC: state assembly — setSelectedTab updates tabIndex -----

    @Test
    fun stateAssembly_setSelectedTab_updatesTabIndex() = runTest(scheduler) {
        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        advanceUntilIdle()

        viewModel.setSelectedTab(2)
        advanceUntilIdle()

        assertEquals(2, viewModel.state.value.selectedTabIndex)
        collectJob.cancel()
    }

    // ----- AC: useFreediumFlow filter — unrelated key does not change state -----

    @Test
    fun useFreediumFlow_unrelatedKey_doesNotChangeUseFreedium() = runTest(scheduler) {
        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        advanceUntilIdle()

        preferenceChangesFlow.emit("DARK_MODE_ENABLED")
        advanceUntilIdle()

        assertFalse(viewModel.state.value.useFreedium)
        collectJob.cancel()
    }

    // ----- AC: useFreediumFlow filter — correct key toggles useFreedium -----

    @Test
    fun useFreediumFlow_correctKey_updatesUseFreedium() = runTest(scheduler) {
        every { sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM) } returns false
        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        advanceUntilIdle()

        // Simulate preference toggle
        every { sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM) } returns true
        preferenceChangesFlow.emit(SettingsPreferenceKeys.USE_FREEDIUM)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.useFreedium)
        collectJob.cancel()
    }

    // ----- AC: UrlModifier injection — injected instance used when useFreedium=true -----

    @Test
    fun getArticle_useFreediumTrue_callsInjectedUrlModifier() = runTest(scheduler) {
        every { sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM) } returns true
        val article = Article(
            itemId = "a2",
            url = "https://medium.com/test",
            givenUrl = "https://medium.com/test"
        )
        coEvery { articleRepository.getArticleById("a2") } returns article
        every { urlModifier.modifyUrl(any()) } returns "https://freedium.cfd/medium.com/test"

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a2")
        advanceUntilIdle()

        verify(atLeast = 1) { urlModifier.modifyUrl(any()) }
        collectJob.cancel()
    }

    @Test
    fun getArticle_useFreediumFalse_doesNotCallUrlModifier() = runTest(scheduler) {
        every { sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM) } returns false
        val article = Article(
            itemId = "a3",
            url = "https://medium.com/test",
            givenUrl = "https://medium.com/test"
        )
        coEvery { articleRepository.getArticleById("a3") } returns article

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a3")
        advanceUntilIdle()

        verify(exactly = 0) { urlModifier.modifyUrl(any()) }
        collectJob.cancel()
    }

    // ----- The stored text is ranked before the one read of an open -----

    /** The article row the fake repository holds; [ArticleRepository.offerArticleText] writes it by the rank. */
    private var stored: Article? = null

    private fun storeArticle(itemId: String, text: String?, source: String) {
        stored = Article(
            itemId = itemId,
            url = "https://example.com/$itemId",
            givenUrl = "https://example.com/$itemId",
            text = text,
            textSource = source,
        )
        coEvery { articleRepository.getArticleById(itemId) } answers { stored }
        coEvery { articleRepository.offerArticleText(itemId, any(), any()) } answers {
            val newText = secondArg<String>()
            val newSource = thirdArg<String>()
            val current = stored!!
            val replace = TextSourceRank.shouldReplace(current.text, current.textSource, newSource, newText)
            if (replace) stored = current.copy(text = newText, textSource = newSource)
            replace
        }
    }

    private fun localArchive(itemId: String, type: ArchiveType) = LocalArchive(
        itemId = itemId,
        archiveKey = type.archiveKey,
        localPath = "/path/${type.localFilename}",
        compressedSizeBytes = 100L,
        originalSizeBytes = 500L,
        downloadedAt = 0L,
    )

    @Test
    fun open_offersReadabilityBeforeTheOneRead() = runTest(scheduler) {
        storeArticle("a4", null, "")
        // Markdown first in the list, so the rank, not the list order, picks Readability.
        val archives = listOf(localArchive("a4", ArchiveType.MARKDOWN), localArchive("a4", ArchiveType.READABILITY))
        coEvery { localArchiveDao.getArchivesForArticle("a4") } returns archives
        every { localArchiveDao.observeArchives("a4") } returns flowOf(archives)
        coEvery { archiveService.readArchiveText("a4", ArchiveType.READABILITY) } returns "readability content"
        coEvery { archiveService.readArchiveText("a4", ArchiveType.MARKDOWN) } returns "markdown content"

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a4")
        advanceUntilIdle()

        // The stored article shows first; the read after the ranked write shows the best text.
        coVerifyOrder {
            articleRepository.getArticleById("a4")
            articleRepository.offerArticleText("a4", "readability content", "readability")
            articleRepository.getArticleById("a4")
        }
        coVerify(exactly = 2) { articleRepository.getArticleById("a4") }
        coVerify(exactly = 0) { archiveService.readArchiveText("a4", ArchiveType.MARKDOWN) }
        assertEquals("readability content", viewModel.state.value.article?.text)
        assertEquals("readability", viewModel.state.value.textSource)
        collectJob.cancel()
    }

    @Test
    fun open_markdownOnly_offersMarkdown() = runTest(scheduler) {
        storeArticle("a5", null, "")
        val archives = listOf(localArchive("a5", ArchiveType.MARKDOWN))
        coEvery { localArchiveDao.getArchivesForArticle("a5") } returns archives
        every { localArchiveDao.observeArchives("a5") } returns flowOf(archives)
        coEvery { archiveService.readArchiveText("a5", ArchiveType.MARKDOWN) } returns "markdown content"

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a5")
        advanceUntilIdle()

        coVerify(atLeast = 1) { articleRepository.offerArticleText("a5", "markdown content", "markdown") }
        assertEquals("markdown content", viewModel.state.value.article?.text)
        collectJob.cancel()
    }

    /** Opens a6 with stored Markdown text, then a Readability archive arrives while it is open. */
    private fun TestScope.openThenReadabilityArrives(): ArticleDetailViewModel {
        storeArticle("a6", "markdown text", "markdown")
        val markdown = localArchive("a6", ArchiveType.MARKDOWN)
        val readability = localArchive("a6", ArchiveType.READABILITY)
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        coEvery { localArchiveDao.getArchivesForArticle("a6") } returns listOf(markdown)
        every { localArchiveDao.observeArchives("a6") } returns localFlow
        coEvery { archiveService.readArchiveText("a6", ArchiveType.MARKDOWN) } returns "markdown text"
        coEvery { archiveService.readArchiveText("a6", ArchiveType.READABILITY) } returns "readability text"

        val viewModel = buildViewModel()
        viewModel.state.onEach { }.launchIn(backgroundScope)
        viewModel.getArticle("a6")
        advanceUntilIdle()

        coEvery { localArchiveDao.getArchivesForArticle("a6") } returns listOf(markdown, readability)
        localFlow.tryEmit(listOf(markdown, readability))
        advanceUntilIdle()
        return viewModel
    }

    @Test
    fun betterSourceArrives_textOnScreenStaysTheSame() = runTest(scheduler) {
        val viewModel = openThenReadabilityArrives()

        coVerify(exactly = 1) { articleRepository.offerArticleText("a6", "readability text", "readability") }
        assertEquals("markdown text", viewModel.state.value.article?.text)
        assertEquals("markdown", viewModel.state.value.textSource)
        assertEquals("readability", stored?.textSource)
    }

    @Test
    fun betterSourceArrived_nextOpenShowsTheBetterText() = runTest(scheduler) {
        val viewModel = openThenReadabilityArrives()

        viewModel.getArticle("a6")
        advanceUntilIdle()

        assertEquals("readability text", viewModel.state.value.article?.text)
        assertEquals("readability", viewModel.state.value.textSource)
    }

    @Test
    fun firstTextArrives_showsWhenNoTextWasOnScreen() = runTest(scheduler) {
        storeArticle("a7", null, "")
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        every { localArchiveDao.observeArchives("a7") } returns localFlow
        coEvery { archiveService.readArchiveText("a7", ArchiveType.MARKDOWN) } returns "markdown text"

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a7")
        advanceUntilIdle()
        assertNull(viewModel.state.value.article?.text)

        localFlow.tryEmit(listOf(localArchive("a7", ArchiveType.MARKDOWN)))
        advanceUntilIdle()

        assertEquals("markdown text", viewModel.state.value.article?.text)
        assertEquals("markdown", viewModel.state.value.textSource)
        collectJob.cancel()
    }

    @Test
    fun manualPick_offersThroughTheRank_andLeavesTheReaderText() = runTest(scheduler) {
        storeArticle("a8", "readability text", "readability")
        val archives = listOf(localArchive("a8", ArchiveType.READABILITY), localArchive("a8", ArchiveType.MARKDOWN))
        coEvery { localArchiveDao.getArchivesForArticle("a8") } returns archives
        every { localArchiveDao.observeArchives("a8") } returns flowOf(archives)
        coEvery { archiveService.readArchiveText("a8", ArchiveType.READABILITY) } returns "readability text"
        coEvery { archiveService.readArchiveText("a8", ArchiveType.MARKDOWN) } returns "markdown content"

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a8")
        advanceUntilIdle()

        val markdownTab = 2 + viewModel.getAvailableArchiveTypes().indexOf(ArchiveType.MARKDOWN)
        viewModel.setSelectedTab(markdownTab)
        advanceUntilIdle()

        coVerify(exactly = 1) { articleRepository.offerArticleText("a8", "markdown content", "markdown") }
        assertEquals("markdown content", viewModel.state.value.selectedArchiveContent)
        assertEquals("readability text", viewModel.state.value.article?.text)
        assertEquals("readability", stored?.textSource)
        collectJob.cancel()
    }

    // ----- Warg metadata is applied after the archives sync -----

    private fun archivedArticle(itemId: String) = Article(
        itemId = itemId,
        url = "https://example.com/$itemId",
        givenUrl = "https://example.com/$itemId",
        text = "already populated",
    )

    @Test
    fun remoteArchives_syncThenApplyWargMetadata() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("a9") } returns archivedArticle("a9")
        every { archiveService.observeRemoteArchives("a9") } returns
            flowOf(mapOf("readability" to ArchiveStatus("success", "gs://x")))
        coEvery { archiveService.syncArchives(any(), any()) } just Runs
        coEvery { archiveService.applyWargMetadata("a9") } just Runs

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a9")
        advanceUntilIdle()

        coVerifyOrder {
            archiveService.syncArchives("a9", any())
            archiveService.applyWargMetadata("a9")
        }
        collectJob.cancel()
    }

    @Test
    fun remoteArchives_applyWargMetadataFailure_doesNotCrashOrStaySyncing() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("a10") } returns archivedArticle("a10")
        every { archiveService.observeRemoteArchives("a10") } returns
            flowOf(mapOf("readability" to ArchiveStatus("success", "gs://x")))
        coEvery { archiveService.syncArchives(any(), any()) } just Runs
        coEvery { archiveService.applyWargMetadata("a10") } throws IllegalStateException("boom")

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a10")
        advanceUntilIdle()

        coVerify(exactly = 1) { archiveService.applyWargMetadata("a10") }
        assertFalse(viewModel.state.value.textDownloading)
        assertEquals("a10", viewModel.state.value.article?.itemId)
        collectJob.cancel()
    }

    @Test
    fun noRemoteArchives_doesNotApplyWargMetadata() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("a11") } returns archivedArticle("a11")

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a11")
        advanceUntilIdle()

        coVerify(exactly = 0) { archiveService.applyWargMetadata(any()) }
        collectJob.cancel()
    }

    // ----- The syncing flag follows the text downloads, not the heavy ones -----

    @Test
    fun textDownloadEnds_syncingEndsWhileAHeavyDownloadRuns() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("a12") } returns archivedArticle("a12")
        val downloads = MutableStateFlow(
            mapOf("readability" to ArchiveDownload.DOWNLOADING, "monolith" to ArchiveDownload.DOWNLOADING),
        )
        every { archiveService.observeDownloads("a12") } returns downloads

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a12")
        advanceUntilIdle()
        assertTrue(viewModel.state.value.textDownloading)

        downloads.value = mapOf("monolith" to ArchiveDownload.DOWNLOADING)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.textDownloading)
        collectJob.cancel()
    }

    @Test
    fun failedHeavyDownload_isNotSyncing() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("a13") } returns archivedArticle("a13")
        every { archiveService.observeDownloads("a13") } returns
            MutableStateFlow(mapOf("monolith" to ArchiveDownload.FAILED))

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a13")
        advanceUntilIdle()

        assertFalse(viewModel.state.value.textDownloading)
        collectJob.cancel()
    }

    @Test
    fun eachRemoteEmit_syncsAndAppliesMetadata_whileAHeavyDownloadRuns() = runTest(scheduler) {
        coEvery { articleRepository.getArticleById("a14") } returns archivedArticle("a14")
        every { archiveService.observeRemoteArchives("a14") } returns flowOf(
            mapOf("monolith" to ArchiveStatus("success", "gs://x/monolith")),
            mapOf(
                "monolith" to ArchiveStatus("success", "gs://x/monolith"),
                "readability" to ArchiveStatus("success", "gs://x/readability"),
            ),
        )
        every { archiveService.observeDownloads("a14") } returns
            MutableStateFlow(mapOf("monolith" to ArchiveDownload.DOWNLOADING))
        coEvery { archiveService.syncArchives(any(), any()) } just Runs

        val viewModel = buildViewModel()
        val collectJob: Job = viewModel.state.onEach { }.launchIn(this)
        viewModel.getArticle("a14")
        advanceUntilIdle()

        coVerify(exactly = 2) { archiveService.syncArchives("a14", any()) }
        coVerify(exactly = 2) { archiveService.applyWargMetadata("a14") }
        assertFalse(viewModel.state.value.textDownloading)
        collectJob.cancel()
    }

    // ----- The archive tabs keep the fixed order by kind; the selection follows its archive -----

    /**
     * Opens [itemId] with Readability text stored and [initial] local archives, in that (database)
     * order. Each archive reads as "<key> text". Returns the view model and the local archive flow.
     */
    private fun TestScope.openWithArchives(
        itemId: String,
        initial: List<ArchiveType>,
    ): Pair<ArticleDetailViewModel, MutableSharedFlow<List<LocalArchive>>> {
        storeArticle(itemId, "readability text", "readability")
        ArchiveType.entries.forEach { type ->
            coEvery { archiveService.readArchiveText(itemId, type) } returns "${type.archiveKey} text"
        }
        val archives = initial.map { localArchive(itemId, it) }
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        localFlow.tryEmit(archives)
        coEvery { localArchiveDao.getArchivesForArticle(itemId) } returns archives
        every { localArchiveDao.observeArchives(itemId) } returns localFlow

        val viewModel = buildViewModel()
        viewModel.state.onEach { }.launchIn(backgroundScope)
        viewModel.getArticle(itemId)
        advanceUntilIdle()
        return viewModel to localFlow
    }

    private fun MutableSharedFlow<List<LocalArchive>>.arrive(itemId: String, vararg types: ArchiveType) {
        val archives = types.map { localArchive(itemId, it) }
        coEvery { localArchiveDao.getArchivesForArticle(itemId) } returns archives
        tryEmit(archives)
    }

    @Test
    fun archiveTabs_followTheFixedOrder_andTheAiMarkdownTabShowsItsText() = runTest(scheduler) {
        val (viewModel, _) = openWithArchives(
            "a15", listOf(ArchiveType.MARKDOWN, ArchiveType.READABILITY, ArchiveType.AI_MARKDOWN),
        )

        assertEquals(
            listOf(ArchiveType.READABILITY, ArchiveType.AI_MARKDOWN, ArchiveType.MARKDOWN),
            viewModel.getAvailableArchiveTypes(),
        )

        viewModel.setSelectedTab(3)
        advanceUntilIdle()

        coVerify(exactly = 1) { archiveService.readArchiveText("a15", ArchiveType.AI_MARKDOWN) }
        assertEquals("ai_markdown text", viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun aSlowTabRead_thatEndsAfterAnotherTabIsPicked_showsNothing() = runTest(scheduler) {
        val (viewModel, _) = openWithArchives(
            "a15", listOf(ArchiveType.MARKDOWN, ArchiveType.READABILITY, ArchiveType.AI_MARKDOWN),
        )
        val slow = CompletableDeferred<String?>()
        coEvery { archiveService.readArchiveText("a15", ArchiveType.AI_MARKDOWN) } coAnswers { slow.await() }

        viewModel.setSelectedTab(3)
        advanceUntilIdle()
        viewModel.setSelectedTab(4)
        advanceUntilIdle()
        slow.complete("ai_markdown text")
        advanceUntilIdle()

        assertEquals("markdown text", viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun newArchiveBeforeTheSelectedOne_theSelectionStaysOnItsArchive() = runTest(scheduler) {
        val (viewModel, localFlow) = openWithArchives("a16", listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN))
        viewModel.setSelectedTab(3)
        advanceUntilIdle()
        assertEquals("markdown text", viewModel.state.value.selectedArchiveContent)

        localFlow.arrive("a16", ArchiveType.READABILITY, ArchiveType.MARKDOWN, ArchiveType.AI_MARKDOWN)
        advanceUntilIdle()

        assertEquals(4, viewModel.state.value.selectedTabIndex)
        assertEquals("markdown text", viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun newArchiveArrives_theReaderAndWebTabsDoNotMove() = runTest(scheduler) {
        listOf(READER_TAB_INDEX, WEB_TAB_INDEX).forEachIndexed { i, tab ->
            val itemId = "a17-$i"
            val (viewModel, localFlow) = openWithArchives(itemId, listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN))
            viewModel.setSelectedTab(tab)
            advanceUntilIdle()

            localFlow.arrive(itemId, ArchiveType.READABILITY, ArchiveType.MARKDOWN, ArchiveType.AI_MARKDOWN)
            advanceUntilIdle()

            assertEquals(tab, viewModel.state.value.selectedTabIndex)
        }
    }

    @Test
    fun selectedArchiveLeavesTheList_theSelectionMovesToReader() = runTest(scheduler) {
        val (viewModel, localFlow) = openWithArchives("a18", listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN))
        viewModel.setSelectedTab(3)
        advanceUntilIdle()

        localFlow.arrive("a18", ArchiveType.READABILITY)
        advanceUntilIdle()

        assertEquals(READER_TAB_INDEX, viewModel.state.value.selectedTabIndex)
        assertNull(viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun aiMarkdownAndMarkdown_aiMarkdownIsOfferedFirst() = runTest(scheduler) {
        storeArticle("a19", null, "")
        val archives = listOf(localArchive("a19", ArchiveType.MARKDOWN), localArchive("a19", ArchiveType.AI_MARKDOWN))
        coEvery { localArchiveDao.getArchivesForArticle("a19") } returns archives
        every { localArchiveDao.observeArchives("a19") } returns flowOf(archives)
        coEvery { archiveService.readArchiveText("a19", ArchiveType.AI_MARKDOWN) } returns "ai markdown text"
        coEvery { archiveService.readArchiveText("a19", ArchiveType.MARKDOWN) } returns "markdown text"

        val viewModel = buildViewModel()
        viewModel.state.onEach { }.launchIn(backgroundScope)
        viewModel.getArticle("a19")
        advanceUntilIdle()

        coVerify(exactly = 0) { articleRepository.offerArticleText("a19", any(), "markdown") }
        coVerify(atLeast = 1) { articleRepository.offerArticleText("a19", "ai markdown text", "ai_markdown") }
        assertEquals("ai markdown text", viewModel.state.value.article?.text)
        assertEquals("ai_markdown", viewModel.state.value.textSource)
    }

    // ----- The Reader body: a quiet notice or the skeleton when there is no text -----

    /**
     * Opens a1, which has no text, with [archives] stored on the phone; each archive reads as
     * [readText] gives it. Returns the view model, collecting its state.
     */
    private fun TestScope.openWithoutText(
        archives: List<ArchiveType> = emptyList(),
        localFlow: MutableSharedFlow<List<LocalArchive>>? = null,
        readText: (ArchiveType) -> String? = { null },
    ): ArticleDetailViewModel {
        storeArticle("a1", null, "")
        val local = archives.map { localArchive("a1", it) }
        coEvery { localArchiveDao.getArchivesForArticle("a1") } returns local
        every { localArchiveDao.observeArchives("a1") } returns (localFlow ?: flowOf(local))
        ArchiveType.entries.forEach { type ->
            coEvery { archiveService.readArchiveText("a1", type) } answers { readText(type) }
        }
        coEvery { archiveService.syncArchives(any(), any()) } just Runs

        val viewModel = buildViewModel()
        viewModel.state.onEach { }.launchIn(backgroundScope)
        viewModel.getArticle("a1")
        advanceUntilIdle()
        return viewModel
    }

    @Test
    fun readerBody_textArchiveDownloading_showsTheWaitingNoticeAlone() = runTest(scheduler) {
        every { archiveService.observeDownloads("a1") } returns
            MutableStateFlow(mapOf("readability" to ArchiveDownload.DOWNLOADING))

        val viewModel = openWithoutText()

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.WAITING), viewModel.state.value.readerBody)
    }

    @Test
    fun readerBody_offlineWithNothingPending_showsTheOfflineNotice() = runTest(scheduler) {
        online.value = false

        val viewModel = openWithoutText()

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.OFFLINE), viewModel.state.value.readerBody)
        assertFalse(viewModel.state.value.online)
    }

    @Test
    fun readerBody_archiveFailed_showsTheFailedNotice() = runTest(scheduler) {
        status.value = "failed"

        val viewModel = openWithoutText()

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.FAILED), viewModel.state.value.readerBody)
        assertEquals("failed", viewModel.state.value.articleStatus)
    }

    @Test
    fun readerBody_failedTextDownloadStillListedOnTheServer_showsTheCouldNotOpenNotice() = runTest(scheduler) {
        every { archiveService.observeRemoteArchives("a1") } returns
            flowOf(mapOf("readability" to ArchiveStatus("success", "gs://x/readability")))
        every { archiveService.observeDownloads("a1") } returns
            MutableStateFlow(mapOf("readability" to ArchiveDownload.FAILED))

        val viewModel = openWithoutText()

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.UNREADABLE), viewModel.state.value.readerBody)
    }

    @Test
    fun readerBody_blankTextArchive_showsTheNoTextNotice() = runTest(scheduler) {
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY)) { "" }

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.NO_TEXT), viewModel.state.value.readerBody)
    }

    @Test
    fun blankReadabilityArchive_givesWayToTheMarkdownArchiveBelowIt() = runTest(scheduler) {
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN)) { type ->
            if (type == ArchiveType.READABILITY) "  " else "markdown text"
        }

        assertEquals(ReaderBody.Text, viewModel.state.value.readerBody)
        assertEquals("markdown text", viewModel.state.value.article?.text)
        assertEquals("markdown", viewModel.state.value.textSource)
    }

    @Test
    fun runTogetherReadabilityArchive_givesWayToTheMarkdownArchiveWithParagraphs() = runTest(scheduler) {
        val runTogether = "Every paragraph ran into the next.".repeat(100)
        val paragraphs = List(20) { "A paragraph of its own." }.joinToString("\n\n")
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN)) { type ->
            if (type == ArchiveType.READABILITY) runTogether else paragraphs
        }

        assertEquals(ReaderBody.Text, viewModel.state.value.readerBody)
        assertEquals(paragraphs, viewModel.state.value.article?.text)
        assertEquals("markdown", viewModel.state.value.textSource)
    }

    @Test
    fun runTogetherReadabilityArchive_isTheTextWhenItIsTheOnlyOne() = runTest(scheduler) {
        val runTogether = "Every paragraph ran into the next.".repeat(100)
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY)) { runTogether }

        assertEquals(ReaderBody.Text, viewModel.state.value.readerBody)
        assertEquals(runTogether, viewModel.state.value.article?.text)
        assertEquals("readability", viewModel.state.value.textSource)
    }

    @Test
    fun aHeavyArchiveRowLanding_doesNotReadTheTextArchiveAgain() = runTest(scheduler) {
        val readability = listOf(localArchive("a1", ArchiveType.READABILITY))
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        localFlow.tryEmit(readability)
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY), localFlow) { "readability text" }

        localFlow.tryEmit(readability + localArchive("a1", ArchiveType.MONOLITH))
        advanceUntilIdle()

        coVerify(exactly = 1) { archiveService.readArchiveText("a1", ArchiveType.READABILITY) }
        assertEquals("readability text", viewModel.state.value.article?.text)
    }

    @Test
    fun readerBody_textArchiveThatDoesNotOpen_showsTheCouldNotOpenNotice() = runTest(scheduler) {
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY)) { null }

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.UNREADABLE), viewModel.state.value.readerBody)
    }

    @Test
    fun readerBody_firstTextArrivesWhileWaiting_replacesTheNoticeWithNoEvent() = runTest(scheduler) {
        val events = mutableListOf<ArticleDetailEvent>()
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        localFlow.tryEmit(emptyList())
        val viewModel = openWithoutText(localFlow = localFlow) { type ->
            if (type == ArchiveType.READABILITY) "first text" else null
        }
        viewModel.event.onEach { events += it }.launchIn(backgroundScope)
        advanceUntilIdle()
        assertEquals(ReaderBody.Notice(ReaderNoticeKind.WAITING), viewModel.state.value.readerBody)

        val readability = listOf(localArchive("a1", ArchiveType.READABILITY))
        coEvery { localArchiveDao.getArchivesForArticle("a1") } returns readability
        localFlow.tryEmit(readability)
        advanceUntilIdle()

        assertEquals(ReaderBody.Text, viewModel.state.value.readerBody)
        assertEquals("first text", viewModel.state.value.article?.text)
        assertEquals(emptyList<ArticleDetailEvent>(), events)
    }

    @Test
    fun selectedArchiveLoadFailed_setByAFailedRead_andClearedByAnotherTab() = runTest(scheduler) {
        val viewModel = openWithoutText(listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN)) { type ->
            if (type == ArchiveType.READABILITY) "readability text" else null
        }

        viewModel.setSelectedTab(FIRST_ARCHIVE_TAB_INDEX + viewModel.getAvailableArchiveTypes().indexOf(ArchiveType.MARKDOWN))
        advanceUntilIdle()
        assertTrue(viewModel.state.value.selectedArchiveLoadFailed)

        viewModel.setSelectedTab(WEB_TAB_INDEX)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.selectedArchiveLoadFailed)
    }

    @Test
    fun backOnline_syncsTheRemoteArchivesOnceMore() = runTest(scheduler) {
        val remote = mapOf("readability" to ArchiveStatus("success", "gs://x/readability"))
        every { archiveService.observeRemoteArchives("a1") } returns flowOf(remote)
        online.value = false
        openWithoutText()
        coVerify(exactly = 1) { archiveService.syncArchives("a1", remote) }

        online.value = true
        advanceUntilIdle()

        coVerify(exactly = 2) { archiveService.syncArchives("a1", remote) }
    }

    @Test
    fun readerBody_textArchiveUploadingOnTheServer_showsTheWaitingNoticeAlone() = runTest(scheduler) {
        every { archiveService.observeRemoteArchives("a1") } returns
            flowOf(mapOf("readability" to ArchiveStatus("uploading", null)))

        val viewModel = openWithoutText()

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.WAITING), viewModel.state.value.readerBody)
    }

    // ----- A tab shows for an archive that is ready on the server and still on its way -----

    @Test
    fun readyRemoteArchives_haveTabsBeforeTheyLand_andAPickedOneLoadsWhenItLands() = runTest(scheduler) {
        every { archiveService.observeRemoteArchives("a1") } returns flowOf(
            mapOf(
                "readability" to ArchiveStatus("success", "gs://x/readability"),
                "singlefile" to ArchiveStatus("success", "gs://x/singlefile"),
                "monolith" to ArchiveStatus("processing", null),
            ),
        )
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        localFlow.tryEmit(emptyList())
        val viewModel = openWithoutText(localFlow = localFlow) { "${it.archiveKey} text" }

        // Readability and SingleFile are ready on the server: their tabs show now, in the fixed
        // order; Monolith is still being made and has no tab yet.
        assertEquals(listOf(ArchiveType.READABILITY, ArchiveType.SINGLEFILE), viewModel.getAvailableArchiveTypes())
        assertEquals(setOf("readability", "singlefile"), viewModel.state.value.notOnThePhone())
        assertEquals(
            listOf("Reader", "Web", "Readability", "SingleFile"),
            detailTabsFor(viewModel.state.value.tabArchiveKeys).map { it.label },
        )

        // Picking a tab whose archive is on its way reads nothing yet.
        viewModel.setSelectedTab(FIRST_ARCHIVE_TAB_INDEX)
        advanceUntilIdle()
        coVerify(exactly = 0) { archiveService.readArchiveText("a1", ArchiveType.READABILITY) }
        assertNull(viewModel.state.value.selectedArchiveContent)

        // The download lands: the tab stays selected and shows its archive.
        localFlow.tryEmit(listOf(localArchive("a1", ArchiveType.READABILITY)))
        advanceUntilIdle()
        assertEquals(FIRST_ARCHIVE_TAB_INDEX, viewModel.state.value.selectedTabIndex)
        assertEquals("readability text", viewModel.state.value.selectedArchiveContent)
        assertEquals(setOf("singlefile"), viewModel.state.value.notOnThePhone())
    }

    @Test
    fun aCorruptArchiveDroppedFromThePhone_reloadsTheSelectedTabWhenAFreshCopyLands() = runTest(scheduler) {
        every { archiveService.observeRemoteArchives("a1") } returns flowOf(
            mapOf("readability" to ArchiveStatus("success", "gs://x/readability")),
        )
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        localFlow.tryEmit(listOf(localArchive("a1", ArchiveType.READABILITY)))
        var corrupt = true
        val viewModel = openWithoutText(localFlow = localFlow) { if (corrupt) null else "fresh text" }

        // The stored file cannot be unzipped: the read fails, and the service drops its row.
        viewModel.setSelectedTab(FIRST_ARCHIVE_TAB_INDEX)
        advanceUntilIdle()
        assertNull(viewModel.state.value.selectedArchiveContent)
        localFlow.tryEmit(emptyList())
        advanceUntilIdle()
        assertEquals(FIRST_ARCHIVE_TAB_INDEX, viewModel.state.value.selectedTabIndex)

        // The next sync downloads a fresh copy: the selected tab reads it without a tab switch.
        corrupt = false
        localFlow.tryEmit(listOf(localArchive("a1", ArchiveType.READABILITY)))
        advanceUntilIdle()
        assertEquals(FIRST_ARCHIVE_TAB_INDEX, viewModel.state.value.selectedTabIndex)
        assertEquals("fresh text", viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun aPendingArchiveWhoseDownloadFailed_isMarkedFailed() = runTest(scheduler) {
        every { archiveService.observeRemoteArchives("a1") } returns
            flowOf(mapOf("singlefile" to ArchiveStatus("success", "gs://x/singlefile")))
        every { archiveService.observeDownloads("a1") } returns
            flowOf(mapOf("singlefile" to ArchiveDownload.FAILED))

        val viewModel = openWithoutText()

        assertEquals(ArchiveTabLoad.DOWNLOAD_FAILED, viewModel.state.value.archiveTabLoads["singlefile"])
    }

    // ----- Try again on a failed archive -----

    private val tryingRow = ArchiveRow("Trying the archive again", isError = false, canRetry = false)
    private val failedRow = ArchiveRow("The archive failed. This text is kept.", isError = true, canRetry = true)
    private val offlineRow = ArchiveRow(
        "The retry was not sent because you’re offline. This text is kept.", isError = true, canRetry = true,
    )

    /** Opens a1, which has text and whose archive has the status [initial]. */
    private fun TestScope.openWithStatus(initial: String?): ArticleDetailViewModel {
        status.value = initial
        storeArticle("a1", "stored text", "readability")
        coEvery { archiveService.syncArchives(any(), any()) } just Runs
        val viewModel = buildViewModel()
        viewModel.state.onEach { }.launchIn(backgroundScope)
        viewModel.getArticle("a1")
        advanceUntilIdle()
        return viewModel
    }

    private fun TestScope.answer(request: Int, answer: ArchiveRetryAnswer) {
        retryClient.requests[request].second.complete(answer)
        advanceUntilIdle()
    }

    private fun TestScope.tap(viewModel: ArticleDetailViewModel, itemId: String = "a1") {
        viewModel.retryArchive(itemId)
        advanceUntilIdle()
    }

    @Test
    fun archiveRow_followsTheStatus() = runTest(scheduler) {
        val viewModel = openWithStatus("processing")
        assertEquals("Still archiving this page", viewModel.state.value.archiveRow?.words)

        for (failed in listOf("failed", "abandoned", "partial")) {
            status.value = failed
            advanceUntilIdle()
            assertEquals(failed, failedRow, viewModel.state.value.archiveRow)
        }
        for (silent in listOf("complete", "pending", "someday", null)) {
            status.value = silent
            advanceUntilIdle()
            assertNull(silent, viewModel.state.value.archiveRow)
        }
    }

    @Test
    fun tenTaps_sendOneRequest_andThePendingStateStays() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")

        repeat(10) { viewModel.retryArchive("a1") }
        advanceUntilIdle()
        repeat(10) { tap(viewModel) }

        assertEquals(listOf("a1"), retryClient.requests.map { it.first })
        assertEquals(tryingRow, viewModel.state.value.archiveRow)
    }

    @Test
    fun aStatusThatCannotBeRetried_sendsNothing() = runTest(scheduler) {
        for (other in listOf("complete", "processing", "pending", null)) {
            val viewModel = openWithStatus(other)
            tap(viewModel)
        }
        assertTrue(retryClient.requests.isEmpty())
    }

    @Test
    fun offline_sendsNothing_saysWhy_andKeepsTryAgain() = runTest(scheduler) {
        online.value = false
        val viewModel = openWithStatus("failed")

        tap(viewModel)
        assertTrue(retryClient.requests.isEmpty())
        assertEquals(offlineRow, viewModel.state.value.archiveRow)

        tap(viewModel)
        assertEquals(offlineRow, viewModel.state.value.archiveRow)
    }

    @Test
    fun backOnline_clearsTheOfflineMessage_andATapSends() = runTest(scheduler) {
        online.value = false
        val viewModel = openWithStatus("failed")
        tap(viewModel)

        online.value = true
        advanceUntilIdle()
        assertEquals(failedRow, viewModel.state.value.archiveRow)

        tap(viewModel)
        assertEquals(1, retryClient.requests.size)
        assertEquals(tryingRow, viewModel.state.value.archiveRow)
    }

    @Test
    fun offlineWithNoText_theNoticeSaysWhyAndKeepsTryAgain() = runTest(scheduler) {
        status.value = "failed"
        online.value = false
        val viewModel = openWithoutText()

        tap(viewModel)

        assertEquals(
            ReaderBody.Notice(ReaderNoticeKind.FAILED, ArchiveRetryState.NotSent(RetryFailure.OFFLINE)),
            viewModel.state.value.readerBody,
        )
    }

    @Test
    fun withNoText_aRetryShowsTheWaitingNotice() = runTest(scheduler) {
        status.value = "failed"
        val viewModel = openWithoutText()

        tap(viewModel)

        assertEquals(ReaderBody.Notice(ReaderNoticeKind.WAITING), viewModel.state.value.readerBody)
        assertNull(viewModel.state.value.archiveRow)
    }

    @Test
    fun acceptedRetry_runsThroughProcessingToComplete() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")
        tap(viewModel)

        status.value = "processing"
        advanceUntilIdle()
        assertEquals(tryingRow, viewModel.state.value.archiveRow)
        answer(0, ArchiveRetryAnswer.Accepted)
        assertEquals(tryingRow, viewModel.state.value.archiveRow)

        status.value = "complete"
        advanceUntilIdle()
        assertNull(viewModel.state.value.archiveRow)
    }

    @Test
    fun acceptedRetryThatFailsAgain_offersTryAgain() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")
        tap(viewModel)
        status.value = "processing"
        advanceUntilIdle()
        answer(0, ArchiveRetryAnswer.Accepted)

        status.value = "failed"
        advanceUntilIdle()
        assertEquals(failedRow, viewModel.state.value.archiveRow)

        tap(viewModel)
        assertEquals(2, retryClient.requests.size)
    }

    @Test
    fun runThatFailsBeforeTheAcceptedAnswer_offersTryAgain() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")
        tap(viewModel)
        status.value = "processing"
        advanceUntilIdle()
        status.value = "failed"
        advanceUntilIdle()
        assertEquals(tryingRow, viewModel.state.value.archiveRow)

        answer(0, ArchiveRetryAnswer.Accepted)
        assertEquals(failedRow, viewModel.state.value.archiveRow)
    }

    @Test
    fun theOtherAnswers_showTheirRow() = runTest(scheduler) {
        val rows = mapOf(
            ArchiveRetryAnswer.Complete to null,
            ArchiveRetryAnswer.NotRetryable to ArchiveRow(
                "This page can’t be archived again. This text is kept.", isError = true, canRetry = false,
            ),
            ArchiveRetryAnswer.NotSent(RetryFailure.OFFLINE) to offlineRow,
            ArchiveRetryAnswer.NotSent(RetryFailure.SIGNED_OUT) to ArchiveRow(
                "The retry was not sent because you’re signed out. Sign in and try again.", isError = true, canRetry = true,
            ),
            ArchiveRetryAnswer.NotSent(RetryFailure.REFUSED) to ArchiveRow(
                "The archive service did not take the retry. This text is kept.", isError = true, canRetry = true,
            ),
            ArchiveRetryAnswer.NotSent(RetryFailure.NO_ANSWER) to ArchiveRow(
                "The retry got no answer. This text is kept.", isError = true, canRetry = true,
            ),
        )
        for ((answer, row) in rows) {
            val viewModel = openWithStatus("failed")
            tap(viewModel)
            answer(retryClient.requests.lastIndex, answer)
            assertEquals("$answer", row, viewModel.state.value.archiveRow)
        }
    }

    @Test
    fun switchToAnotherArticleAndBack_keepsThePendingRequest() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")
        tap(viewModel)
        coEvery { articleRepository.getArticleById("b2") } returns
            Article(itemId = "b2", url = "https://example.com/b2", givenUrl = "https://example.com/b2", text = "b2 text")

        viewModel.getArticle("b2")
        advanceUntilIdle()
        assertEquals(failedRow, viewModel.state.value.archiveRow)

        viewModel.getArticle("a1")
        advanceUntilIdle()
        assertEquals(tryingRow, viewModel.state.value.archiveRow)
        tap(viewModel)
        assertEquals(1, retryClient.requests.size)
    }

    @Test
    fun aLateAnswer_changesOnlyItsOwnArticle() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")
        tap(viewModel)
        coEvery { articleRepository.getArticleById("b2") } returns
            Article(itemId = "b2", url = "https://example.com/b2", givenUrl = "https://example.com/b2", text = "b2 text")
        viewModel.getArticle("b2")
        advanceUntilIdle()

        answer(0, ArchiveRetryAnswer.NotRetryable)
        assertEquals(failedRow, viewModel.state.value.archiveRow)

        viewModel.getArticle("a1")
        advanceUntilIdle()
        assertEquals(false, viewModel.state.value.archiveRow?.canRetry)
    }

    @Test
    fun aReopen_endsAWaitWhoseStatusNeverMoved() = runTest(scheduler) {
        val viewModel = openWithStatus("failed")
        tap(viewModel)
        answer(0, ArchiveRetryAnswer.Accepted)
        assertEquals(tryingRow, viewModel.state.value.archiveRow)

        viewModel.getArticle("a1")
        advanceUntilIdle()
        assertEquals(failedRow, viewModel.state.value.archiveRow)
    }

    // ----- A tap on an archive tab is logged; one on its way moves its download to the front -----

    @Test
    fun tapOnAnArchiveTabOnItsWay_logsItNotReady_andAsksForPriority() = runTest(scheduler) {
        every { archiveService.observeRemoteArchives("a1") } returns
            flowOf(mapOf("singlefile" to ArchiveStatus("success", "gs://x/singlefile")))
        every { archiveService.prioritizeDownload("a1", ArchiveType.SINGLEFILE) } returns true
        val localFlow = MutableSharedFlow<List<LocalArchive>>(replay = 1)
        localFlow.tryEmit(emptyList())
        val viewModel = openWithoutText(localFlow = localFlow)

        val log = recordingTimber {
            viewModel.setSelectedTab(FIRST_ARCHIVE_TAB_INDEX)
            advanceUntilIdle()
        }

        assertTrue(log.contains("archive tab tapped key=singlefile ready=false"))
        verify(exactly = 1) { archiveService.prioritizeDownload("a1", ArchiveType.SINGLEFILE) }
        assertNull(viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun tapOnAnArchiveTabOnThePhone_logsItReady_andAsksNothing() = runTest(scheduler) {
        val (viewModel, _) = openWithArchives("a30", listOf(ArchiveType.READABILITY, ArchiveType.MARKDOWN))

        val log = recordingTimber {
            viewModel.setSelectedTab(FIRST_ARCHIVE_TAB_INDEX + 1)
            advanceUntilIdle()
        }

        assertTrue(log.contains("archive tab tapped key=markdown ready=true"))
        verify(exactly = 0) { archiveService.prioritizeDownload(any(), any()) }
        assertEquals("markdown text", viewModel.state.value.selectedArchiveContent)
    }

    @Test
    fun tapOnReaderOrWeb_logsNoTap_andAsksNothing() = runTest(scheduler) {
        val (viewModel, _) = openWithArchives("a31", listOf(ArchiveType.READABILITY))

        val log = recordingTimber {
            viewModel.setSelectedTab(READER_TAB_INDEX)
            advanceUntilIdle()
            viewModel.setSelectedTab(WEB_TAB_INDEX)
            advanceUntilIdle()
        }

        assertTrue(log.none { it.startsWith("archive tab tapped") })
        verify(exactly = 0) { archiveService.prioritizeDownload(any(), any()) }
    }

    /** Runs [block] with a Timber tree planted and returns the lines it logged. */
    private inline fun recordingTimber(block: () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                lines += message
            }
        }
        Timber.plant(tree)
        try {
            block()
        } finally {
            Timber.uproot(tree)
        }
        return lines
    }
}
