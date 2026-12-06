package com.jayteealao.trails.screens.settings

import androidx.lifecycle.ViewModel
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.SettingsPreferenceKeys
import com.jayteealao.trails.screens.components.ErrorMessage
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseUser
import com.jayteealao.trails.BuildConfig
import com.jayteealao.trails.common.di.dispatchers.Dispatcher
import com.jayteealao.trails.common.di.dispatchers.TrailsDispatchers
import com.jayteealao.trails.data.SharedPreferencesManager
import com.jayteealao.trails.data.ThemeChoice
import com.jayteealao.trails.data.ThemePreference
import com.jayteealao.trails.data.account.LocalDataOwner
import com.jayteealao.trails.data.account.PushThenWipe
import com.jayteealao.trails.data.account.PushThenWipeResult
import com.jayteealao.trails.data.account.UnsyncedChangesDialogState
import com.jayteealao.trails.data.account.WipeReason
import com.jayteealao.trails.services.firestore.FirestoreSyncManager
import com.jayteealao.trails.sync.workers.RestoreWorkScheduler
import com.jayteealao.trails.services.firestore.SyncFailures
import com.jayteealao.trails.services.firestore.SyncRunStatus
import com.jayteealao.trails.services.firestore.SyncStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import io.yumemi.tartlet.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

// Internal data classes for grouping flow state
private data class PreferencesState(
    val useFreedium: Boolean,
    val theme: ThemeChoice,
    val useCardLayout: Boolean
)

private data class SyncStateData(
    val isSyncing: Boolean,
    val lastSyncTime: Long,
    val syncStatus: SyncStatus,
    val lastError: String?
)

private data class LocalDataStateData(
    val syncFailureCount: Int,
    val isRetryingFailures: Boolean,
    val retryFailed: Boolean,
    val unsyncedChangesDialog: UnsyncedChangesDialogState,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val syncFailures: SyncFailures,
    private val sharedPreferencesManager: SharedPreferencesManager,
    private val themePreference: ThemePreference,
    private val firestoreSyncManager: FirestoreSyncManager,
    private val authRepository: com.jayteealao.trails.data.AuthRepository,
    @Dispatcher(TrailsDispatchers.IO) private val ioDispatcher: CoroutineDispatcher,
    private val pushThenWipe: PushThenWipe,
    private val localDataOwner: LocalDataOwner,
    private val articleRepository: ArticleRepository,
    private val restoreWorkScheduler: RestoreWorkScheduler,
): ViewModel(), Store<SettingsState, SettingsEvent> {

    // Tartlet Store implementation - Event handling
    private val _event = MutableSharedFlow<SettingsEvent>()
    override val event: SharedFlow<SettingsEvent> = _event.asSharedFlow()

    // Tartlet Store implementation - Consolidated state
    // Combine preferences flows
    private val preferencesFlow = combine(
        sharedPreferencesManager.booleanFlow(SettingsPreferenceKeys.USE_FREEDIUM),
        themePreference.choices,
        sharedPreferencesManager.booleanFlow(SettingsPreferenceKeys.USE_CARD_LAYOUT, defaultValue = false),
    ) { useFreedium, theme, useCardLayout ->
        PreferencesState(useFreedium, theme, useCardLayout)
    }

    // Combine sync state flows
    private val syncStateFlow = combine(
        firestoreSyncManager.isSyncing,
        firestoreSyncManager.lastSyncTime,
        firestoreSyncManager.syncStatus,
        firestoreSyncManager.lastError
    ) { isSyncing, lastSyncTime, syncStatus, lastError ->
        SyncStateData(isSyncing, lastSyncTime, syncStatus, lastError)
    }

    /** The failure count when Retry was tapped, while that retry runs; null otherwise. */
    private val retryingFailureCount = MutableStateFlow<Int?>(null)
    private val unsyncedChangesDialog =
        MutableStateFlow<UnsyncedChangesDialogState>(UnsyncedChangesDialogState.Hidden)

    /**
     * The failure count when a Retry did not finish cleanly; null otherwise. The row keeps
     * it with its failed line until a new Retry, a new skip count or the next clean sync.
     */
    private val retryFailedCount = MutableStateFlow<Int?>(null)

    /** Waits for the next clean sync after a failed Retry, then clears the failed line. */
    private var retryFailedClearJob: Job? = null

    // The retry resets the counters first, so the row keeps the tapped count while it runs,
    // and after a failed retry, until the articles fail again or a later sync succeeds.
    private val localDataStateFlow = combine(
        syncFailures.observeCount(),
        retryingFailureCount,
        retryFailedCount,
        unsyncedChangesDialog,
    ) { failureCount, retryingCount, failedCount, dialog ->
        LocalDataStateData(
            syncFailureCount = retryingCount ?: failureCount.takeIf { it > 0 } ?: failedCount ?: 0,
            isRetryingFailures = retryingCount != null,
            retryFailed = retryingCount == null && failureCount == 0 && failedCount != null,
            unsyncedChangesDialog = dialog,
        )
    }

    /** The "Clear data" run, so Cancel can stop it while pending changes are pushed. */
    private var clearDataJob: Job? = null

    /** The "Logout only" run, so a second tap while it pushes is ignored. */
    private var logoutJob: Job? = null

    /** The manual "Sync now" run; "Clear data" cancels it before it pushes and wipes. */
    private var manualSyncJob: Job? = null

    /** The person's answer to the push-failed dialog: true clears the device. */
    private var clearAnswer: CompletableDeferred<Boolean>? = null

    /** Raised when the account changed outside Settings, so the account row reads it again. */
    private val accountVersion = MutableStateFlow(0)

    // Combine all groups into final state
    private val _state = combine(
        preferencesFlow,
        syncStateFlow,
        localDataStateFlow,
        accountVersion,
        articleRepository.observeArticleCount(),
    ) { prefs, sync, local, _, articleCount ->
        val currentUser = authRepository.getCurrentUser()
        SettingsState(
            useFreedium = prefs.useFreedium,
            theme = prefs.theme,
            useCardLayout = prefs.useCardLayout,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            isSyncing = sync.isSyncing,
            lastSyncTime = sync.lastSyncTime,
            syncStatus = sync.syncStatus,
            lastError = sync.lastError,
            userEmail = accountNameOf(currentUser),
            isAnonymous = currentUser?.isAnonymous ?: false,
            articleCount = articleCount,
            syncFailureCount = local.syncFailureCount,
            isRetryingFailures = local.isRetryingFailures,
            retryFailed = local.retryFailed,
            unsyncedChangesDialog = local.unsyncedChangesDialog,
        )
    }.stateIn(
        scope = viewModelScope,
        started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsState(
            useFreedium = sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_FREEDIUM),
            theme = themePreference.current(),
            useCardLayout = sharedPreferencesManager.getBoolean(SettingsPreferenceKeys.USE_CARD_LAYOUT, false),
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            userEmail = authRepository.getCurrentUser()?.email,
            isAnonymous = authRepository.getCurrentUser()?.isAnonymous ?: false
        )
    )

    override val state: StateFlow<SettingsState> = _state

    /** The account changed elsewhere, for example by an upgrade: show it. */
    fun accountChanged() {
        accountVersion.value++
    }

    /**
     * The address of a signed-in account; Firebase may give a linked guest none, so the name
     * the library was handed over under stands in when this account owns it.
     */
    private fun accountNameOf(user: FirebaseUser?): String? {
        if (user == null || user.isAnonymous) return null
        return user.email ?: localDataOwner.label().takeIf { localDataOwner.uid() == user.uid }
    }

    // Actions
    fun resetSemanticCache() {
        viewModelScope.launch(ioDispatcher) {
//            articleDao.clearModalTable()
            _event.emit(SettingsEvent.SemanticCacheCleared)
        }
    }

    fun updatePreference(value: Boolean) {
        viewModelScope.launch(ioDispatcher) {
            sharedPreferencesManager.saveBoolean(SettingsPreferenceKeys.USE_FREEDIUM, value)
        }
    }

    /** Saved at once: the write does not wait for the disk, and two quick taps keep their order. */
    fun updateTheme(choice: ThemeChoice) {
        themePreference.set(choice)
    }

    fun updateCardLayout(enabled: Boolean) {
        viewModelScope.launch(ioDispatcher) {
            sharedPreferencesManager.saveBoolean(SettingsPreferenceKeys.USE_CARD_LAYOUT, enabled)
        }
    }

    fun performManualSync() {
        // No sync while the local data is being cleared.
        if (unsyncedChangesDialog.value != UnsyncedChangesDialogState.Hidden) return
        // The tags come down in their own foreground worker, beside the full sync: it reads
        // only the tag docs, so they arrive in minutes, and closing the app does not stop it.
        restoreWorkScheduler.enqueueTagRestore()
        manualSyncJob = viewModelScope.launch(ioDispatcher) {
            try {
                firestoreSyncManager.performFullSync()
                _event.emit(SettingsEvent.SyncCompleted)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Manual sync failed")
                _event.emit(SettingsEvent.ShowToast(ErrorMessage.SYNC_FAILED.text))
            }
        }
    }

    /**
     * "Logout only" ([clearData] false) sends pending changes first (at most 15 seconds),
     * then signs out; it keeps every table, the archive folder and the owner.
     * "Clear data" pushes pending changes first (at most 15 seconds), then clears every
     * table and the archive folder; when changes stay unsent the person decides, and
     * keeping the data leaves them signed in with nothing changed.
     */
    fun logout(clearData: Boolean = false) {
        if (clearDataJob?.isActive == true || logoutJob?.isActive == true) return
        manualSyncJob?.cancel()
        if (!clearData) {
            logoutJob = viewModelScope.launch(ioDispatcher) {
                try {
                    val user = authRepository.getCurrentUser()
                    val left = pushThenWipe.pushBeforeSignOut(
                        canPush = user != null && localDataOwner.isOwnedBy(user.uid),
                    )
                    if (left > 0) Timber.i("Logout only: %d changes stay on this device", left)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The data stays on the device; the owner's next sign-in sends it.
                    Timber.w(e, "Logout only: push before sign-out failed")
                }
                authRepository.signOut()
                _event.emit(SettingsEvent.LoggedOut)
            }
            return
        }
        clearDataJob = viewModelScope.launch(ioDispatcher) {
            try {
                clearData()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed wipe, preferences clear or sign-out must not end the app; the
                // person is told and can try again.
                unsyncedChangesDialog.value = UnsyncedChangesDialogState.Hidden
                Timber.w(e, "Clear data failed")
                _event.emit(SettingsEvent.ShowToast(ErrorMessage.CLEAR_DATA_FAILED.text))
            }
        }
    }

    private suspend fun clearData() {
        val user = authRepository.getCurrentUser()
        val result = pushThenWipe.run(
            reason = WipeReason.CLEAR_DATA,
            ownerLabel = localDataOwner.label(),
            canPush = user != null && localDataOwner.isOwnedBy(user.uid),
            onState = { unsyncedChangesDialog.value = it },
            confirm = {
                val answer = CompletableDeferred<Boolean>()
                clearAnswer = answer
                try {
                    answer.await()
                } finally {
                    clearAnswer = null
                }
            },
        )
        if (result == PushThenWipeResult.WIPED) {
            // Also clears the owner, so the next sign-in takes the empty device.
            sharedPreferencesManager.clear()
            authRepository.signOut()
            _event.emit(SettingsEvent.LoggedOut)
        }
    }

    /** Cancel while pending changes are pushed: nothing is cleared. */
    fun cancelUnsyncedPush() {
        if (unsyncedChangesDialog.value is UnsyncedChangesDialogState.Pushing) clearDataJob?.cancel()
    }

    fun keepLocalData() {
        clearAnswer?.complete(false)
    }

    fun clearAnyway() {
        clearAnswer?.complete(true)
    }

    /** Retry on the failure row: reset the 3-strike counters, then push once. */
    fun retrySyncFailures() {
        if (retryingFailureCount.value != null) return
        val tapped = state.value.syncFailureCount
        retryingFailureCount.value = tapped
        retryFailedClearJob?.cancel()
        retryFailedCount.value = null
        viewModelScope.launch(ioDispatcher) {
            try {
                if (syncFailures.retry().status == SyncRunStatus.SUCCESS) {
                    _event.emit(SettingsEvent.RetrySucceeded)
                } else {
                    recordRetryFailed(tapped)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Retry of skipped articles failed")
                recordRetryFailed(tapped)
            } finally {
                retryingFailureCount.value = null
            }
        }
    }

    /**
     * Keep the row with its failed line. The wait skips the status the retry's own run left
     * (the current value of the state flow), so only a later clean sync clears the line: a
     * run that finished with failed articles is not clean.
     */
    private fun recordRetryFailed(count: Int) {
        retryFailedCount.value = count
        retryFailedClearJob = viewModelScope.launch {
            firestoreSyncManager.syncStatus.drop(1).first { it is SyncStatus.Success && it.failed == 0 }
            retryFailedCount.value = null
        }
    }
}
