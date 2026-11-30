package com.jayteealao.trails.screens.articleList

import android.app.Application
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.compose.collectAsLazyPagingItems
import com.jayteealao.trails.common.NetworkMonitor
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.FakeLibraryStatus
import com.jayteealao.trails.data.LibraryState
import com.jayteealao.trails.data.TagChange
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.screens.components.addedTagMessage
import com.jayteealao.trails.screens.components.showTagChange
import com.jayteealao.trails.screens.theme.TrailsTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.yumemi.tartlet.ViewStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Approve, dismiss and Undo of a suggested tag on the list, from the ViewModel to the screen. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], qualifiers = "w412dp-h915dp", application = Application::class)
class SuggestionActionsTest {

    @get:Rule
    val rule = createComposeRule()

    private inner class Source : PagingSource<Int, ArticleItem>() {
        override fun getRefreshKey(state: PagingState<Int, ArticleItem>): Int? = null

        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ArticleItem> =
            LoadResult.Page(listOf(ROW), prevKey = null, nextKey = null)
    }

    private val vocabulary = MutableStateFlow<List<TagVocabularyEntry>>(emptyList())
    private val online = MutableStateFlow(true)
    private val repository = mockk<ArticleRepository>(relaxed = true) {
        every { isSyncing } returns flowOf(false)
        every { allTags() } returns flowOf(listOf("algorithms", "database"))
        every { observeVocabulary() } returns vocabulary
        every { pockets() } answers { Source() }
        every { favoritePockets() } answers { Source() }
        every { archivedPockets() } answers { Source() }
        every { pocketsByTag(any()) } answers { Source() }
    }

    private fun viewModel(io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined) = ArticleListViewModel(
        articleRepository = repository,
        libraryStatus = FakeLibraryStatus(LibraryState(hasArticles = true, signedIn = true)),
        unfurlers = { mockk() },
        ioDispatcher = io,
        networkMonitor = mockk<NetworkMonitor> { every { isOnline } returns online },
    )

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // The ViewModel

    @Test
    fun approve_saysAddedTag_andItsUndoTakesItBack() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        coEvery { repository.approveSuggestion("a", "zig") } returns ZIG_APPROVED
        val vm = viewModel(dispatcher)
        val events = mutableListOf<ArticleListEvent>()
        backgroundScope.launch(dispatcher) { vm.state.collect {} }
        backgroundScope.launch(dispatcher) { vm.event.collect { events += it } }

        vm.approveSuggestion("a", "zig")
        advanceUntilIdle()

        val changed = events.filterIsInstance<ArticleListEvent.TagChanged>().single()
        assertEquals("Added tag “zig”", changed.message)
        assertTrue(vm.state.value.reviewed)
        changed.undo()
        advanceUntilIdle()
        coVerify(exactly = 1) { repository.undo(ZIG_APPROVED) }
    }

    @Test
    fun dismiss_saysDismissed() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val change = TagChange("a", "ethics", TagRow.SUGGESTED, null)
        coEvery { repository.dismissSuggestion("a", "ethics") } returns change
        val vm = viewModel(dispatcher)
        val events = mutableListOf<ArticleListEvent>()
        backgroundScope.launch(dispatcher) { vm.state.collect {} }
        backgroundScope.launch(dispatcher) { vm.event.collect { events += it } }

        vm.dismissSuggestion("a", "ethics")
        advanceUntilIdle()

        assertEquals("Dismissed “ethics”", events.filterIsInstance<ArticleListEvent.TagChanged>().single().message)
    }

    @Test
    fun aChangeThatIsNotWritten_marksTheSuggestionFailed() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        coEvery { repository.approveSuggestion("a", "zig") } returns null
        val vm = viewModel(dispatcher)
        val events = mutableListOf<ArticleListEvent>()
        backgroundScope.launch(dispatcher) { vm.state.collect {} }
        backgroundScope.launch(dispatcher) { vm.event.collect { events += it } }

        vm.approveSuggestion("a", "zig")
        advanceUntilIdle()

        assertEquals(SuggestionKey("a", "zig"), vm.state.value.failedSuggestion)
        assertTrue(events.none { it is ArticleListEvent.TagChanged })
        vm.clearSuggestionError()
        advanceUntilIdle()
        assertNull(vm.state.value.failedSuggestion)
    }

    @Test
    fun aChangeMadeOffline_isMarkedSoTheOfflineLineSaysItIsSaved() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        online.value = false
        coEvery { repository.approveSuggestion("a", "zig") } returns ZIG_APPROVED
        val vm = viewModel(dispatcher)
        backgroundScope.launch(dispatcher) { vm.state.collect {} }
        advanceUntilIdle()

        vm.approveSuggestion("a", "zig")
        advanceUntilIdle()

        assertTrue(vm.state.value.offline)
        assertTrue(vm.state.value.changedOffline)
    }

    @Test
    fun aPendingVocabularyTag_isInPendingTags() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = viewModel(dispatcher)
        backgroundScope.launch(dispatcher) { vm.state.collect {} }

        vocabulary.value = listOf(
            TagVocabularyEntry("zig", TagRow.PENDING, TagRow.AUTO, createdAt = 0, updatedAt = 0),
            TagVocabularyEntry("database", TagRow.APPROVED, TagRow.MANUAL, createdAt = 0, updatedAt = 0),
        )
        advanceUntilIdle()

        assertEquals(setOf("zig"), vm.state.value.pendingTags)
    }

    // The screen

    @Test
    fun theMenuApproves_andTheSnackbarsUndoTakesItBack() {
        coEvery { repository.approveSuggestion("a", "zig") } returns ZIG_APPROVED
        val vm = viewModel()
        rule.setContent {
            TrailsTheme(darkTheme = false) {
                ArticleListScreen(
                    articleListViewModel = vm,
                    onSelectArticle = {},
                    onOpenTagManagement = {},
                    onSignIn = {},
                    onOpenSettings = {},
                )
            }
        }
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText(ROW.title)).fetchSemanticsNodes().isNotEmpty()
        }

        rule.onNodeWithContentDescription(SUGGESTED_ZIG).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Approve tag").performClick()
        rule.waitForIdle()
        coVerify(exactly = 1) { repository.approveSuggestion("a", "zig") }

        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText("Added tag “zig”")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(hasText("Undo") and hasClickAction()).performClick()
        rule.waitForIdle()
        coVerify(exactly = 1) { repository.undo(ZIG_APPROVED) }
    }

    @Test
    fun theUndoOfATagChange_runsItsUndo() {
        var undos = 0
        rule.setContent {
            TrailsTheme(darkTheme = false) {
                val host = remember { SnackbarHostState() }
                LaunchedEffect(Unit) { host.showTagChange(addedTagMessage("zig")) { undos++ } }
                SnackbarHost(host)
            }
        }
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText("Undo") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }

        rule.onNode(hasText("Undo") and hasClickAction()).performClick()
        rule.waitForIdle()

        assertEquals(1, undos)
    }

    @Test
    fun once_reviewed_withNoSuggestionLeft_theListSaysSo() {
        val done = LoadState.NotLoading(endOfPaginationReached = true)
        val rows = listOf(ROW.copy(tagsString = "algorithms,database,zig", suggestedTagsString = null))
        val state = ArticleListState(
            library = LibraryState(hasArticles = true, signedIn = true),
            reviewed = true,
        )
        rule.setContent {
            TrailsTheme(darkTheme = false) {
                val paging = remember {
                    flowOf(PagingData.from(rows, LoadStates(refresh = done, prepend = done, append = done)))
                }
                ArticleListScreenContent(
                    lazyItems = paging.collectAsLazyPagingItems(),
                    viewStore = ViewStore(mockk<ArticleListViewModel>(relaxed = true)) { state },
                    onSelectArticle = {},
                    onOpenTagManagement = {},
                    useCardLayout = false,
                )
            }
        }
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText(ROW.title)).fetchSemanticsNodes().isNotEmpty()
        }

        rule.onNodeWithText("No suggestions left to review.").assertExists()
    }

    @Test
    fun aRowWithASuggestionLeft_hasNoNothingLeftLine() {
        val done = LoadState.NotLoading(endOfPaginationReached = true)
        val state = ArticleListState(
            library = LibraryState(hasArticles = true, signedIn = true),
            reviewed = true,
        )
        rule.setContent {
            TrailsTheme(darkTheme = false) {
                val paging = remember {
                    flowOf(PagingData.from(listOf(ROW), LoadStates(refresh = done, prepend = done, append = done)))
                }
                ArticleListScreenContent(
                    lazyItems = paging.collectAsLazyPagingItems(),
                    viewStore = ViewStore(mockk<ArticleListViewModel>(relaxed = true)) { state },
                    onSelectArticle = {},
                    onOpenTagManagement = {},
                    useCardLayout = false,
                )
            }
        }
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText(ROW.title)).fetchSemanticsNodes().isNotEmpty()
        }

        rule.onNodeWithText("No suggestions left to review.").assertDoesNotExist()
    }

    private companion object {
        const val WAIT_MILLIS = 5_000L
        const val SUGGESTED_ZIG = "Suggested tag: zig. Tap to approve or dismiss."
        val ROW = ArticleItem(
            itemId = "a",
            title = "Shlemiel the Painter Is Back",
            url = "https://dennisforbes.ca/a",
            tagsString = "algorithms,database",
            suggestedTagsString = "zig",
        )
        val ZIG_APPROVED = TagChange("a", "zig", TagRow.SUGGESTED, TagRow.PENDING)
    }
}
