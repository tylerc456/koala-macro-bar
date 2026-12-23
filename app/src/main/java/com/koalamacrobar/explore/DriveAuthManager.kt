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
 * Manages Google Sign-In and OAuth2 bearer tokens for the Google Drive REST API and
 * narrow Gmail wake-ping sending (`gmail.send`), scoped as narrowly as possible
 * (`drive.file`, optional `drive.readonly`, and optional `gmail.send` for wake pings).
 */
@Suppress("DEPRECATION")
class DriveAuthManager(
    context: Context,
    private val prefs: ExplorePreferences = ExplorePreferences(context)
) : DriveTokenProvider, GmailTokenProvider {

    private val appContext = context.applicationContext

    /** Core Google Drive scopes required for Explore Mode and Koala Sync. */
    fun requestedScopes(): List<Scope> = buildList {
        add(Scope(ExploreConstants.DRIVE_FILE_SCOPE))
        if (prefs.includeReadOnlyScope) {
            add(Scope(ExploreConstants.DRIVE_READONLY_SCOPE))
        }
    }

    /** Scopes requested during interactive Google Sign-In (Drive + optional `gmail.send`). */
    fun signInScopes(includeGmailSend: Boolean = prefs.emailWakePingEnabled): List<Scope> = buildList {
        addAll(requestedScopes())
        if (includeGmailSend) {
            add(Scope(ExploreConstants.GMAIL_SEND_SCOPE))
        }
    }

    fun getSignInClient(includeGmailSend: Boolean = prefs.emailWakePingEnabled): GoogleSignInClient {
        val scopes = signInScopes(includeGmailSend = includeGmailSend)
        val builder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
        if (scopes.isNotEmpty()) {
            builder.requestScopes(scopes.first(), *scopes.drop(1).toTypedArray())
        }
        return GoogleSignIn.getClient(appContext, builder.build())
    }

    fun getSignInIntent(includeGmailSend: Boolean = prefs.emailWakePingEnabled): Intent =
        getSignInClient(includeGmailSend = includeGmailSend).signInIntent

    fun getGmailConsentSignInIntent(): Intent =
        getSignInClient(includeGmailSend = true).signInIntent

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

    override fun hasGmailSendScope(): Boolean {
        val account = getLastSignedInAccount() ?: return false
        if (GoogleSignIn.hasPermissions(account, Scope(ExploreConstants.GMAIL_SEND_SCOPE))) {
            return true
        }
        val verifiedEmail = prefs.gmailConsentVerifiedEmail
        val currentEmail = account.email
        return !verifiedEmail.isNullOrBlank() &&
            !currentEmail.isNullOrBlank() &&
            verifiedEmail.equals(currentEmail, ignoreCase = true)
    }

    override fun getSignedInEmail(): String? = getLastSignedInAccount()?.email

    /** Scope URIs Google Sign-In reports as granted for the signed-in account. */
    fun grantedScopeUris(): List<String> =
        getLastSignedInAccount()?.grantedScopes?.map { it.scopeUri }?.sorted().orEmpty()

    /**
     * Drops any cached Gmail token (possibly minted before gmail.send consent) and
     * mints a fresh one, so dashboard "Authorize" actually re-checks consent.
     */
    suspend fun forceRefreshGmailSendToken(): String {
        val existing = getGmailSendAccessToken()
        invalidateGmailToken(existing)
        return getGmailSendAccessToken()
    }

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
        prefs.gmailConsentVerifiedEmail = null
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

    override suspend fun getGmailSendAccessToken(): String = withContext(Dispatchers.IO) {
        val signInAccount = getLastSignedInAccount()
            ?: throw DriveAuthException("Not signed in to Google. Sign in from the dashboard first.")
        val androidAccount = signInAccount.account
            ?: throw DriveAuthException("Google account is missing Android Account credentials. Sign in again.")

        val scopeString = "oauth2:${ExploreConstants.GMAIL_SEND_SCOPE}"
        try {
            val token = GoogleAuthUtil.getToken(appContext, androidAccount, scopeString)
            signInAccount.email?.let { prefs.gmailConsentVerifiedEmail = it }
            token
        } catch (e: UserRecoverableAuthException) {
            prefs.gmailConsentVerifiedEmail = null
            throw DriveAuthException(
                "Gmail send authorization needed. Open Koala Macro Bar dashboard and tap Authorize Gmail Send.",
                recoveryIntent = e.intent,
                cause = e
            )
        } catch (e: Exception) {
            throw DriveAuthException(
                "Unable to obtain Gmail send access token: ${e.message}",
                cause = e
            )
        }
    }

    override suspend fun invalidateGmailToken(token: String) = withContext(Dispatchers.IO) {
        runCatching {
            GoogleAuthUtil.clearToken(appContext, token)
        }
        Unit
    }
}
