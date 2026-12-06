package com.jayteealao.trails.screens.settings

import com.jayteealao.trails.data.ThemeChoice
import com.jayteealao.trails.data.account.UnsyncedChangesDialogState
import com.jayteealao.trails.services.firestore.SyncStatus

/**
 * Consolidated UI state for SettingsScreen
 */
data class SettingsState(
    val useFreedium: Boolean = false,
    val theme: ThemeChoice = ThemeChoice.SYSTEM,
    val useCardLayout: Boolean = false,
    val versionName: String = "",
    val versionCode: Int = 0,
    val isSyncing: Boolean = false,
    val lastSyncTime: Long = 0L,
    val syncStatus: SyncStatus = SyncStatus.Idle,
    val lastError: String? = null,
    val userEmail: String? = null,
    val isAnonymous: Boolean = false,
    /** Live articles on this phone, archived ones included. */
    val articleCount: Int = 0,
    /** Articles skipped after 3 failed sync runs; the failure row shows when above 0. */
    val syncFailureCount: Int = 0,
    val isRetryingFailures: Boolean = false,
    /** The last Retry did not finish cleanly; the row stays with its failed line. */
    val retryFailed: Boolean = false,
    val unsyncedChangesDialog: UnsyncedChangesDialogState = UnsyncedChangesDialogState.Hidden,
)

/**
 * One-time events for SettingsScreen
 */
sealed interface SettingsEvent {
    data class ShowToast(val message: String) : SettingsEvent
    data object SemanticCacheCleared : SettingsEvent
    data object SyncCompleted : SettingsEvent
    data object LoggedOut : SettingsEvent
    /** A Retry on the failure row finished cleanly. */
    data object RetrySucceeded : SettingsEvent
}
