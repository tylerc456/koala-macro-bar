package com.koalamacrobar.explore

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

interface DriveTokenProvider {
    suspend fun getAccessToken(): String
    suspend fun invalidateToken(token: String)
}

class DriveAuthException(
    message: String,
    val recoveryIntent: Intent? = null,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Manages Google Sign-In and OAuth2 bearer tokens for the Google Drive REST API,
 * scoped as narrowly as possible (`drive.file`, plus optional `drive.readonly`
 * when reading external agent action files and pre-existing folders).
 */
@Suppress("DEPRECATION")
class DriveAuthManager(
    context: Context,
    private val prefs: ExplorePreferences = ExplorePreferences(context)
) : DriveTokenProvider {

    private val appContext = context.applicationContext

    fun requestedScopes(): List<Scope> = buildList {
        add(Scope(ExploreConstants.DRIVE_FILE_SCOPE))
        if (prefs.includeReadOnlyScope) {
            add(Scope(ExploreConstants.DRIVE_READONLY_SCOPE))
        }
    }

    fun getSignInClient(): GoogleSignInClient {
        val scopes = requestedScopes()
        val builder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
        if (scopes.isNotEmpty()) {
            builder.requestScopes(scopes.first(), *scopes.drop(1).toTypedArray())
        }
        return GoogleSignIn.getClient(appContext, builder.build())
    }

    fun getSignInIntent(): Intent = getSignInClient().signInIntent

    fun getLastSignedInAccount(): GoogleSignInAccount? =
        GoogleSignIn.getLastSignedInAccount(appContext)

    fun isSignedInWithRequiredScopes(): Boolean {
        val account = getLastSignedInAccount() ?: return false
        val scopes = requestedScopes().toTypedArray()
        return GoogleSignIn.hasPermissions(account, *scopes)
    }

    fun hasReadOnlyScope(): Boolean {
        val account = getLastSignedInAccount() ?: return false
        return GoogleSignIn.hasPermissions(account, Scope(ExploreConstants.DRIVE_READONLY_SCOPE))
    }

    fun getSignedInEmail(): String? = getLastSignedInAccount()?.email

    fun parseSignInResult(data: Intent?): Result<GoogleSignInAccount> {
        return try {
            val task = GoogleSignIn.getSignedInAccountFromIntent(data)
            val account = task.getResult(ApiException::class.java)
            if (account != null) {
                Result.success(account)
            } else {
                Result.failure(DriveAuthException("Google Sign-In returned no account."))
            }
        } catch (e: ApiException) {
            Result.failure(
                DriveAuthException(
                    "Google Sign-In failed (code ${e.statusCode}): ${e.localizedMessage ?: "check OAuth client SHA-1 setup"}",
                    cause = e
                )
            )
        } catch (e: Exception) {
            Result.failure(DriveAuthException("Google Sign-In failed: ${e.message}", cause = e))
        }
    }

    suspend fun signOut(): Result<Unit> = suspendCancellableCoroutine { cont ->
        getSignInClient().signOut().addOnCompleteListener { task ->
            if (!cont.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                cont.resume(Result.success(Unit))
            } else {
                cont.resume(
                    Result.failure(
                        task.exception ?: IllegalStateException("Google Sign-Out failed")
                    )
                )
            }
        }
    }

    override suspend fun getAccessToken(): String = withContext(Dispatchers.IO) {
        val signInAccount = getLastSignedInAccount()
            ?: throw DriveAuthException("Not signed in to Google. Sign in from the dashboard first.")
        val androidAccount = signInAccount.account
            ?: throw DriveAuthException("Google account is missing Android Account credentials. Sign in again.")

        val scopeString = "oauth2:${requestedScopes().joinToString(" ") { it.scopeUri }}"
        try {
            GoogleAuthUtil.getToken(appContext, androidAccount, scopeString)
        } catch (e: UserRecoverableAuthException) {
            throw DriveAuthException(
                "Google Drive authorization needs user confirmation. Open Koala Macro Bar and sign in again.",
                recoveryIntent = e.intent,
                cause = e
            )
        } catch (e: Exception) {
            throw DriveAuthException(
                "Unable to obtain Google Drive access token: ${e.message}",
                cause = e
            )
        }
    }

    override suspend fun invalidateToken(token: String) = withContext(Dispatchers.IO) {
        runCatching {
            GoogleAuthUtil.clearToken(appContext, token)
        }
        Unit
    }
}
