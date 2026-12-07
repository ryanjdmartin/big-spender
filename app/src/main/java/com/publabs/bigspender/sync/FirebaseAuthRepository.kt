package com.publabs.bigspender.sync

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await

/**
 * Google sign-in through Credential Manager, exchanged for a Firebase session.
 *
 * [webClientId] is the OAuth *web* client id of the Firebase project (`google.webClientId` in
 * local.properties): Google issues the ID token for that audience and Firebase Auth verifies it.
 * The Android OAuth client (package name + SHA-1 registered in the console) is what allows this
 * APK to ask for the token at all.
 */
class FirebaseAuthRepository(
    private val firebaseAuth: FirebaseAuth,
    private val webClientId: String,
    private val appContext: Context,
) : AuthRepository {

    override val isConfigured: Boolean = webClientId.isNotBlank()

    private val _currentUser = MutableStateFlow(firebaseAuth.currentUser?.toUser())
    override val currentUser: StateFlow<User?> = _currentUser

    init {
        firebaseAuth.addAuthStateListener { _currentUser.value = it.currentUser?.toUser() }
    }

    override suspend fun signIn(activityContext: Context): Result<User> {
        if (!isConfigured) {
            return Result.failure(IllegalStateException("google.webClientId is missing from local.properties."))
        }
        return try {
            val manager = CredentialManager.create(activityContext)
            val idToken = try {
                // The bottom-sheet account picker.
                requestIdToken(
                    manager,
                    activityContext,
                    GetGoogleIdOption.Builder()
                        .setServerClientId(webClientId)
                        .setFilterByAuthorizedAccounts(false)
                        .setAutoSelectEnabled(false)
                        .build(),
                )
            } catch (e: NoCredentialException) {
                // No Google account the sheet can offer (or it was dismissed too often and is in
                // its cool-down): fall back to the full "Sign in with Google" dialog.
                requestIdToken(manager, activityContext, GetSignInWithGoogleOption.Builder(webClientId).build())
            }
            val result = firebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
            val user = (result.user ?: firebaseAuth.currentUser)?.toUser()
                ?: return Result.failure(IllegalStateException("Sign-in returned no user."))
            _currentUser.value = user
            Result.success(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GetCredentialCancellationException) {
            Result.failure(SignInCancelledException())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun requestIdToken(
        manager: CredentialManager,
        activityContext: Context,
        option: androidx.credentials.CredentialOption,
    ): String {
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = manager.getCredential(activityContext, request).credential
        val isGoogleToken = credential is CustomCredential && (
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL ||
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL
            )
        check(isGoogleToken) { "Unexpected credential type: ${credential.type}" }
        return GoogleIdTokenCredential.createFrom(credential.data).idToken
    }

    /** Ends the Firebase session. Local data is untouched; the sync engine stops by itself. */
    override suspend fun signOut() {
        firebaseAuth.signOut()
        _currentUser.value = null
        try {
            CredentialManager.create(appContext).clearCredentialState(ClearCredentialStateRequest())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only affects whether the account is pre-selected next time.
        }
    }

    private fun FirebaseUser.toUser() = User(
        uid = uid,
        displayName = displayName,
        email = email,
        photoUrl = photoUrl?.toString(),
    )
}

/** The user closed the Google account picker; not worth an error message. */
class SignInCancelledException : Exception("Sign-in cancelled")
