package com.publabs.bigspender.sync

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/*
 * Contracts for sign-in and sync, plus the local-only implementations wired by default.
 * The Firebase implementations replace them in AppContainer when BuildConfig has Firebase values.
 *
 * The engine works against `AppContainer.syncStores` (one `SyncStore` per synced table):
 * push `getDirty()` rows, `markClean()` them, and feed remote documents to `applyRemote()`.
 */

data class User(
    val uid: String,
    val displayName: String? = null,
    val email: String? = null,
    val photoUrl: String? = null,
)

sealed interface SyncState {
    /** No Firebase configuration, or nobody signed in: the app is local-only. */
    data object Disabled : SyncState

    data class Idle(val lastSyncAt: Long? = null) : SyncState

    data object Syncing : SyncState

    data class Error(val message: String, val lastSyncAt: Long? = null) : SyncState
}

interface SyncEngine {
    val state: StateFlow<SyncState>

    /** Begins continuous sync (listeners + push of dirty rows). Safe to call repeatedly. */
    fun start()

    fun stop()

    /** One full push + pull, suspending until it finishes. No-op when sync is disabled. */
    suspend fun syncNow()
}

interface AuthRepository {
    /** False when the build has no Firebase configuration; sign-in is then unavailable. */
    val isConfigured: Boolean

    val currentUser: StateFlow<User?>

    /**
     * Google sign-in through Credential Manager.
     * @param activityContext an Activity context (Credential Manager shows UI).
     */
    suspend fun signIn(activityContext: Context): Result<User>

    suspend fun signOut()
}

/** Sync that does nothing: the default when Firebase is not configured. */
class NoOpSyncEngine : SyncEngine {
    private val _state = MutableStateFlow<SyncState>(SyncState.Disabled)
    override val state: StateFlow<SyncState> = _state

    override fun start() = Unit
    override fun stop() = Unit
    override suspend fun syncNow() = Unit
}

/** Auth for local-only use: never signed in. */
class LocalAuthRepository : AuthRepository {
    private val _currentUser = MutableStateFlow<User?>(null)
    override val isConfigured: Boolean = false
    override val currentUser: StateFlow<User?> = _currentUser

    override suspend fun signIn(activityContext: Context): Result<User> =
        Result.failure(IllegalStateException("Sync is not configured in this build."))

    override suspend fun signOut() = Unit
}
