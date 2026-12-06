package com.jayteealao.trails.screens.settings

import com.jayteealao.trails.services.firestore.SyncFailures
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.SettingsPreferenceKeys
import com.jayteealao.trails.screens.components.ErrorMessage
import com.google.firebase.auth.FirebaseUser
import com.jayteealao.trails.data.AuthRepository
import com.jayteealao.trails.data.SharedPreferencesManager
import com.jayteealao.trails.data.ThemeChoice
import com.jayteealao.trails.data.ThemePreference
import com.jayteealao.trails.data.account.LocalDataOwner
import com.jayteealao.trails.data.account.LocalDataReset
import com.jayteealao.trails.data.account.PushThenWipe
import com.jayteealao.trails.data.account.UnsyncedChangesDialogState
import com.jayteealao.trails.data.account.WipeReason
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import com.jayteealao.trails.sync.workers.RestoreWorkScheduler
import com.jayteealao.trails.services.firestore.SyncRunResult
import com.jayteealao.trails.services.firestore.SyncStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Settings logout, "Clear data" and the sync-failure Retry, over the real push-then-wipe
 * sequence with the device operations mocked: "Logout only" pushes pending changes (at most
 * 15 seconds), signs out and clears nothing; "Clear data"
 * asks when a push fails, keeps everything on "Keep data", and clears, forgets preferences
 * and signs out in that order on "Clear anyway". The theme choice is kept by a new view model.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var articleDao: ArticleDao
    private lateinit var articleRepository: ArticleRepository
    private lateinit var prefs: SharedPreferencesManager
    private lateinit var syncManager: FirestoreSyncManager
    private lateinit var scheduler: RestoreWorkScheduler
    private lateinit var authRepository: AuthRepository
    private lateinit var reset: LocalDataReset
    private lateinit var owner: LocalDataOwner
    /** The stored theme name; it outlives a view model, as the preferences file does. */
    private val storedTheme = MutableStateFlow<String?>(null)
    private val failureCount = MutableStateFlow(0)
    private val articleCount = MutableStateFlow(0)
    private val syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    private val user = mockk<FirebaseUser>().also {
        every { it.uid } returns "owner-a"
        every { it.email } returns "a@example.com"
        every { it.isAnonymous } returns false
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        articleDao = mockk()
        every { articleDao.observeSyncFailureCount() } returns failureCount
        articleRepository = mockk()
        every { articleRepository.observeArticleCount() } returns articleCount
        prefs = mockk(relaxed = true)
        every { prefs.booleanFlow(any(), any()) } returns flowOf(false)
        every { prefs.getBoolean(any(), any()) } returns false
        every { prefs.getString(SettingsPreferenceKeys.THEME_CHOICE) } answers { storedTheme.value }
        every { prefs.saveString(SettingsPreferenceKeys.THEME_CHOICE, any()) } answers { storedTheme.value = secondArg() }
        every { prefs.valueFlow<ThemeChoice>(*anyVararg(), read = any()) } answers {
            val read = lastArg<() -> ThemeChoice>()
            storedTheme.map { read() }
        }
        syncManager = mockk()
        every { syncManager.isSyncing } returns MutableStateFlow(false)
        every { syncManager.lastSyncTime } returns MutableStateFlow(0L)
        every { syncManager.syncStatus } returns syncStatus
        every { syncManager.lastError } returns MutableStateFlow<String?>(null)
        scheduler = mockk()
        every { scheduler.enqueueTagRestore() } returns Unit
        authRepository = mockk(relaxed = true)
        every { authRepository.getCurrentUser() } returns user
        reset = mockk()
        coEvery { reset.wipeLocalData() } returns Unit
        owner = mockk()
        every { owner.label() } returns "a@example.com"
        every { owner.isOwnedBy("owner-a") } returns true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = SettingsViewModel(
        syncFailures = SyncFailures(articleDao, syncManager),
        sharedPreferencesManager = prefs,
        themePreference = ThemePreference(prefs),
        firestoreSyncManager = syncManager,
        authRepository = authRepository,
        ioDispatcher = dispatcher,
        pushThenWipe = PushThenWipe(reset),
        localDataOwner = owner,
        articleRepository = articleRepository,
        restoreWorkScheduler = scheduler,
    )

    /** Subscribes to state and events for the rest of the test; returns the event list. */
    private fun TestScope.observe(vm: SettingsViewModel): MutableList<SettingsEvent> {
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.event.collect { events += it } }
        runCurrent()
        return events
    }

    private fun dialog(vm: SettingsViewModel) = vm.state.value.unsyncedChangesDialog

    @Test
    fun articleCount_followsTheLiveArticlesOnThePhone() = runTest(dispatcher) {
        articleCount.value = 1200
        val vm = viewModel()
        observe(vm)
        assertEquals(1200, vm.state.value.articleCount)

        articleCount.value = 8421
        runCurrent()
        assertEquals(8421, vm.state.value.articleCount)
    }

    @Test
    fun logoutOnly_pushesPendingChangesThenSignsOut_andClearsNothing() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returnsMany listOf(2, 0)
        coEvery { reset.pushPendingChanges() } returns true
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = false)
        advanceUntilIdle()

        coVerifyOrder {
            reset.pushPendingChanges()
            authRepository.signOut()
        }
        verify(exactly = 1) { authRepository.signOut() }
        assertEquals(listOf<SettingsEvent>(SettingsEvent.LoggedOut), events)
        coVerify(exactly = 0) { reset.wipeLocalData() }
        verify(exactly = 0) { prefs.clear() }
        verify(exactly = 0) { owner.clear() }
        verify(exactly = 0) { owner.adopt(any(), any()) }
        assertEquals(UnsyncedChangesDialogState.Hidden, dialog(vm))
    }

    @Test
    fun logoutOnly_offlinePushTimesOut_stillSignsOutAfter15Seconds_keepingData() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 1
        coEvery { reset.pushPendingChanges() } coAnswers {
            delay(20.seconds)
            true
        }
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = false)
        advanceUntilIdle()

        assertEquals(15_000L, currentTime)
        assertEquals(listOf<SettingsEvent>(SettingsEvent.LoggedOut), events)
        verify(exactly = 1) { authRepository.signOut() }
        coVerify(exactly = 0) { reset.wipeLocalData() }
        verify(exactly = 0) { prefs.clear() }
        verify(exactly = 0) { owner.clear() }
    }

    @Test
    fun logoutOnly_signedOutOrNonOwner_doesNotPush() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 1
        every { authRepository.getCurrentUser() } returns null
        val signedOut = viewModel()
        val signedOutEvents = observe(signedOut)

        signedOut.logout(clearData = false)
        advanceUntilIdle()

        every { authRepository.getCurrentUser() } returns user
        every { owner.isOwnedBy("owner-a") } returns false
        val nonOwner = viewModel()
        val nonOwnerEvents = observe(nonOwner)

        nonOwner.logout(clearData = false)
        advanceUntilIdle()

        coVerify(exactly = 0) { reset.pushPendingChanges() }
        coVerify(exactly = 0) { reset.wipeLocalData() }
        verify(exactly = 2) { authRepository.signOut() }
        assertEquals(listOf<SettingsEvent>(SettingsEvent.LoggedOut), signedOutEvents)
        assertEquals(listOf<SettingsEvent>(SettingsEvent.LoggedOut), nonOwnerEvents)
    }

    @Test
    fun logoutOnly_ignoresASecondTapWhileItRuns() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returnsMany listOf(2, 0)
        val gate = CompletableDeferred<Unit>()
        coEvery { reset.pushPendingChanges() } coAnswers {
            gate.await()
            true
        }
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = false)
        runCurrent()
        vm.logout(clearData = false)
        vm.logout(clearData = true)
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { reset.pushPendingChanges() }
        verify(exactly = 1) { authRepository.signOut() }
        coVerify(exactly = 0) { reset.wipeLocalData() }
        assertEquals(listOf<SettingsEvent>(SettingsEvent.LoggedOut), events)
    }

    @Test
    fun clearData_failedPush_asks_andKeepDataChangesNothing() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 2
        coEvery { reset.pushPendingChanges() } returns false
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = true)
        advanceUntilIdle()

        assertEquals(UnsyncedChangesDialogState.PushFailed(2, WipeReason.CLEAR_DATA, "a@example.com"), dialog(vm))
        coVerify(exactly = 0) { reset.wipeLocalData() }

        vm.keepLocalData()
        advanceUntilIdle()

        assertEquals(UnsyncedChangesDialogState.Hidden, dialog(vm))
        coVerify(exactly = 0) { reset.wipeLocalData() }
        verify(exactly = 0) { authRepository.signOut() }
        verify(exactly = 0) { prefs.clear() }
        assertTrue(events.none { it == SettingsEvent.LoggedOut })
    }

    @Test
    fun clearData_failedPush_clearAnyway_wipesThenForgetsThenSignsOut() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 2
        coEvery { reset.pushPendingChanges() } returns false
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = true)
        advanceUntilIdle()
        vm.clearAnyway()
        advanceUntilIdle()

        coVerifyOrder {
            reset.wipeLocalData()
            prefs.clear()
            authRepository.signOut()
        }
        assertEquals(listOf<SettingsEvent>(SettingsEvent.LoggedOut), events)
        assertEquals(UnsyncedChangesDialogState.Hidden, dialog(vm))
    }

    @Test
    fun clearData_pushOver15Seconds_asks() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 4
        coEvery { reset.pushPendingChanges() } coAnswers {
            delay(20.seconds)
            true
        }
        val vm = viewModel()
        observe(vm)

        vm.logout(clearData = true)
        advanceUntilIdle()

        assertEquals(15_000L, currentTime)
        assertEquals(UnsyncedChangesDialogState.PushFailed(4, WipeReason.CLEAR_DATA, "a@example.com"), dialog(vm))
        coVerify(exactly = 0) { reset.wipeLocalData() }
    }

    @Test
    fun clearData_cancelWhilePushing_hidesAndWipesNothing() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 4
        coEvery { reset.pushPendingChanges() } coAnswers {
            delay(10.seconds)
            true
        }
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = true)
        runCurrent()
        assertEquals(UnsyncedChangesDialogState.Pushing(4), dialog(vm))

        vm.cancelUnsyncedPush()
        advanceUntilIdle()

        assertEquals(UnsyncedChangesDialogState.Hidden, dialog(vm))
        coVerify(exactly = 0) { reset.wipeLocalData() }
        verify(exactly = 0) { authRepository.signOut() }
        assertTrue(events.isEmpty())
    }

    @Test
    fun clearData_signedOutUser_doesNotPush() = runTest(dispatcher) {
        every { authRepository.getCurrentUser() } returns null
        coEvery { reset.pendingChangeCount() } returns 1
        val vm = viewModel()
        observe(vm)

        vm.logout(clearData = true)
        advanceUntilIdle()

        assertEquals(UnsyncedChangesDialogState.PushFailed(1, WipeReason.CLEAR_DATA, "a@example.com"), dialog(vm))
        coVerify(exactly = 0) { reset.pushPendingChanges() }
    }

    @Test
    fun savedTheme_isTheInitialState() = runTest(dispatcher) {
        storedTheme.value = ThemeChoice.LIGHT.name

        assertEquals(ThemeChoice.LIGHT, viewModel().state.value.theme)
    }

    @Test
    fun updateTheme_savesTheChoice_andShowsIt() = runTest(dispatcher) {
        val vm = viewModel()
        observe(vm)
        assertEquals(ThemeChoice.SYSTEM, vm.state.value.theme)

        vm.updateTheme(ThemeChoice.DARK)
        advanceUntilIdle()

        assertEquals(ThemeChoice.DARK.name, storedTheme.value)
        assertEquals(ThemeChoice.DARK, vm.state.value.theme)
    }

    @Test
    fun chosenTheme_isKeptByANewViewModel() = runTest(dispatcher) {
        viewModel().updateTheme(ThemeChoice.DARK)

        val restarted = viewModel()
        assertEquals(ThemeChoice.DARK, restarted.state.value.theme)
        observe(restarted)
        assertEquals(ThemeChoice.DARK, restarted.state.value.theme)
    }

    @Test
    fun failureCount_reachesState() = runTest(dispatcher) {
        failureCount.value = 2
        val vm = viewModel()
        observe(vm)

        assertEquals(2, vm.state.value.syncFailureCount)
        assertFalse(vm.state.value.isRetryingFailures)
    }

    @Test
    fun retry_resetsThenPushes_showingProgressWhileItRuns() = runTest(dispatcher) {
        failureCount.value = 2
        coEvery { articleDao.resetSyncFailures(any()) } answers {
            failureCount.value = 0
            2
        }
        val gate = CompletableDeferred<Unit>()
        coEvery { syncManager.pushLocalChanges() } coAnswers {
            gate.await()
            SyncRunResult(2, 0)
        }
        val vm = viewModel()
        val events = observe(vm)

        vm.retrySyncFailures()
        runCurrent()

        assertTrue(vm.state.value.isRetryingFailures)
        assertEquals(2, vm.state.value.syncFailureCount)

        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.state.value.isRetryingFailures)
        assertEquals(0, vm.state.value.syncFailureCount)
        coVerifyOrder {
            articleDao.resetSyncFailures(any())
            syncManager.pushLocalChanges()
        }
        assertEquals(listOf<SettingsEvent>(SettingsEvent.RetrySucceeded), events)
    }

    /** Two skipped articles; the retry resets their counters and its push fails them again. */
    private fun failingRetry() {
        failureCount.value = 2
        coEvery { articleDao.resetSyncFailures(any()) } answers {
            failureCount.value = 0
            2
        }
        coEvery { syncManager.pushLocalChanges() } returns SyncRunResult(0, 2)
    }

    @Test
    fun retry_failedPush_keepsTheRowWithTheFailedLine_andNoToast() = runTest(dispatcher) {
        failingRetry()
        val vm = viewModel()
        val events = observe(vm)

        vm.retrySyncFailures()
        advanceUntilIdle()

        assertEquals(2, vm.state.value.syncFailureCount)
        assertTrue(vm.state.value.retryFailed)
        assertFalse(vm.state.value.isRetryingFailures)
        assertTrue(events.none { it is SettingsEvent.ShowToast })
        assertTrue(events.none { it == SettingsEvent.RetrySucceeded })
    }

    @Test
    fun retry_success_emitsRetrySucceeded_andHidesTheRow() = runTest(dispatcher) {
        failureCount.value = 2
        coEvery { articleDao.resetSyncFailures(any()) } answers {
            failureCount.value = 0
            2
        }
        coEvery { syncManager.pushLocalChanges() } returns SyncRunResult(2, 0)
        val vm = viewModel()
        val events = observe(vm)

        vm.retrySyncFailures()
        advanceUntilIdle()

        assertEquals(listOf<SettingsEvent>(SettingsEvent.RetrySucceeded), events)
        assertEquals(0, vm.state.value.syncFailureCount)
        assertFalse(vm.state.value.retryFailed)
    }

    @Test
    fun retryFailed_clearsOnTheNextCleanSync() = runTest(dispatcher) {
        failingRetry()
        // The status the retry's own run left must not clear the failed line.
        syncStatus.value = SyncStatus.Success("Synced 0 articles, 2 failed")
        val vm = viewModel()
        observe(vm)

        vm.retrySyncFailures()
        advanceUntilIdle()
        assertTrue(vm.state.value.retryFailed)

        syncStatus.value = SyncStatus.Syncing
        advanceUntilIdle()
        assertTrue(vm.state.value.retryFailed)

        syncStatus.value = SyncStatus.Success("Synced 2 articles")
        advanceUntilIdle()

        assertFalse(vm.state.value.retryFailed)
        assertEquals(0, vm.state.value.syncFailureCount)
    }

    @Test
    fun retryFailed_staysAfterASyncThatStillFailsArticles() = runTest(dispatcher) {
        failingRetry()
        val vm = viewModel()
        observe(vm)

        vm.retrySyncFailures()
        advanceUntilIdle()
        assertTrue(vm.state.value.retryFailed)

        syncStatus.value = SyncStatus.Syncing
        advanceUntilIdle()
        syncStatus.value = SyncStatus.Success("Synced 3 articles, 2 failed", failed = 2)
        advanceUntilIdle()

        assertTrue(vm.state.value.retryFailed)
        assertEquals(2, vm.state.value.syncFailureCount)

        syncStatus.value = SyncStatus.Success("Synced 2 articles")
        advanceUntilIdle()

        assertFalse(vm.state.value.retryFailed)
    }

    @Test
    fun retryFailed_givesWayToANewSkipCount() = runTest(dispatcher) {
        failingRetry()
        val vm = viewModel()
        observe(vm)

        vm.retrySyncFailures()
        advanceUntilIdle()
        assertTrue(vm.state.value.retryFailed)

        failureCount.value = 1
        advanceUntilIdle()

        assertEquals(1, vm.state.value.syncFailureCount)
        assertFalse(vm.state.value.retryFailed)
    }

    @Test
    fun manualSync_failure_saysFixedWords_withoutTheExceptionText() = runTest(dispatcher) {
        coEvery { syncManager.performFullSync() } throws IllegalStateException("PERMISSION_DENIED: secret detail")
        val vm = viewModel()
        val events = observe(vm)

        vm.performManualSync()
        advanceUntilIdle()

        assertEquals(listOf<SettingsEvent>(SettingsEvent.ShowToast(ErrorMessage.SYNC_FAILED.text)), events)
    }

    @Test
    fun clearData_failedWipe_saysFixedWords_withoutTheExceptionText() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 0
        coEvery { reset.wipeLocalData() } throws IllegalStateException("disk I/O error /data/user/0")
        val vm = viewModel()
        val events = observe(vm)

        vm.logout(clearData = true)
        advanceUntilIdle()

        assertEquals(listOf<SettingsEvent>(SettingsEvent.ShowToast(ErrorMessage.CLEAR_DATA_FAILED.text)), events)
        assertEquals(UnsyncedChangesDialogState.Hidden, dialog(vm))
    }

    @Test
    fun manualSync_isIgnoredWhileTheDialogShows() = runTest(dispatcher) {
        coEvery { reset.pendingChangeCount() } returns 2
        coEvery { reset.pushPendingChanges() } returns false
        coEvery { syncManager.performFullSync() } returns Unit
        val vm = viewModel()
        observe(vm)
        vm.logout(clearData = true)
        advanceUntilIdle()

        vm.performManualSync()
        advanceUntilIdle()

        coVerify(exactly = 0) { syncManager.performFullSync() }
    }

    @Test
    fun aGuest_hasNoAddress_andALinkedAccountWithNone_takesTheLibraryName() = runTest(dispatcher) {
        val guest = mockk<FirebaseUser>().also {
            every { it.uid } returns "owner-a"
            every { it.email } returns null
            every { it.isAnonymous } returns true
        }
        every { authRepository.getCurrentUser() } returns guest
        every { owner.uid() } returns "owner-a"
        val vm = viewModel()
        observe(vm)
        assertEquals(null, vm.state.value.userEmail)
        assertTrue(vm.state.value.isAnonymous)

        // The guest is upgraded: the same uid, now a full account Firebase gave no address.
        val linked = mockk<FirebaseUser>().also {
            every { it.uid } returns "owner-a"
            every { it.email } returns null
            every { it.isAnonymous } returns false
        }
        every { authRepository.getCurrentUser() } returns linked
        vm.accountChanged()
        advanceUntilIdle()

        assertEquals("a@example.com", vm.state.value.userEmail)
        assertFalse(vm.state.value.isAnonymous)
    }

    @Test
    fun anotherOwnersName_isNeverShown() = runTest(dispatcher) {
        every { authRepository.getCurrentUser() } returns mockk<FirebaseUser>().also {
            every { it.uid } returns "owner-b"
            every { it.email } returns null
            every { it.isAnonymous } returns false
        }
        every { owner.uid() } returns "owner-a"
        val vm = viewModel()
        observe(vm)

        assertEquals(null, vm.state.value.userEmail)
    }
}
