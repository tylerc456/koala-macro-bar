package com.koalamacrobar.explore

import android.content.Context
import android.content.SharedPreferences

class ExplorePreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var bridgeFolderId: String?
        get() = prefs.getString(KEY_BRIDGE_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_BRIDGE_FOLDER_ID, value?.trim()).apply()
        }

    var bridgeFolderName: String
        get() = prefs.getString(KEY_BRIDGE_FOLDER_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME
        set(value) {
            prefs.edit().putString(KEY_BRIDGE_FOLDER_NAME, value.trim()).apply()
        }

    /**
     * When true, requests `drive.readonly` alongside `drive.file` so the app can pick an
     * existing "Agent Bridge" folder and read `step-NNN-action.json` files written by external
     * agents (such as Mark) without requesting broad Drive write/delete access.
     * When false, requests strictly `drive.file` only.
     */
    var includeReadOnlyScope: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_READONLY_SCOPE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_INCLUDE_READONLY_SCOPE, value).apply()
        }

    var lastSessionSummary: String?
        get() = prefs.getString(KEY_LAST_SESSION_SUMMARY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LAST_SESSION_SUMMARY, value).apply()
        }

    /**
     * Fallback toggle for the old ASK behavior (foregrounding Muse and tapping its composer mic).
     * Defaults to false so ASK records voice directly in the overlay without switching apps.
     */
    var legacyAskOpensMuse: Boolean
        get() = prefs.getBoolean(KEY_LEGACY_ASK_OPENS_MUSE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LEGACY_ASK_OPENS_MUSE, value).apply()
        }

    var lastVoiceAskSummary: String?
        get() = prefs.getString(KEY_LAST_VOICE_ASK_SUMMARY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LAST_VOICE_ASK_SUMMARY, value).apply()
        }

    /** Chat-approved Explore start: poll Drive for explore-approval.json. Default on. */
    var approvalPollingEnabled: Boolean
        get() = prefs.getBoolean(KEY_APPROVAL_POLLING_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_APPROVAL_POLLING_ENABLED, value).apply()
        }

    var lastApprovalNonce: String?
        get() = prefs.getString(KEY_LAST_APPROVAL_NONCE, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LAST_APPROVAL_NONCE, value).apply()
        }

    var lastApprovalStatus: String?
        get() = prefs.getString(KEY_LAST_APPROVAL_STATUS, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LAST_APPROVAL_STATUS, value).apply()
        }

    /**
     * When false (default), hides the floating "Exploring - step N - tap STOP to end" banner
     * during sessions originated from the floating INSTRUCTIONS pad (STOP remains in the pad
     * long-press menu). Explicit Explore and ASK sessions always display the banner.
     */
    var showExploreBannerForPadSessions: Boolean
        get() = prefs.getBoolean(
            KEY_SHOW_EXPLORE_BANNER_FOR_PAD,
            ExploreBannerPolicy.DEFAULT_SHOW_BANNER_FOR_PAD_SESSIONS
        )
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_EXPLORE_BANNER_FOR_PAD, value).apply()
        }

    /**
     * When true (default), sends a fire-and-forget Gmail wake ping to [wakePingRecipientEmail]
     * after INSTRUCTIONS pad uploads succeed so Mark wakes immediately.
     */
    var emailWakePingEnabled: Boolean
        get() = prefs.getBoolean(KEY_EMAIL_WAKE_PING_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_EMAIL_WAKE_PING_ENABLED, value).apply()
        }

    /** Mark's Muse Mail address to receive INSTRUCTIONS pad upload wake pings. */
    var wakePingRecipientEmail: String
        get() = prefs.getString(KEY_WAKE_PING_RECIPIENT_EMAIL, null)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL
        set(value) {
            val cleaned = value.trim().ifBlank { GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL }
            prefs.edit().putString(KEY_WAKE_PING_RECIPIENT_EMAIL, cleaned).apply()
        }

    /**
     * Email address for which a Gmail `gmail.send` OAuth token was successfully obtained
     * (covers incremental consent completed via `UserRecoverableAuthException`).
     */
    var gmailConsentVerifiedEmail: String?
        get() = prefs.getString(KEY_GMAIL_CONSENT_VERIFIED_EMAIL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_GMAIL_CONSENT_VERIFIED_EMAIL).apply()
            } else {
                prefs.edit().putString(KEY_GMAIL_CONSENT_VERIFIED_EMAIL, value.trim()).apply()
            }
        }

    var lastWakePingSummary: String?
        get() = prefs.getString(KEY_LAST_WAKE_PING_SUMMARY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_LAST_WAKE_PING_SUMMARY, value).apply()
        }

    fun saveBridgeFolder(folder: DriveFolder) {
        prefs.edit()
            .putString(KEY_BRIDGE_FOLDER_ID, folder.id.trim())
            .putString(KEY_BRIDGE_FOLDER_NAME, folder.name.trim())
            .apply()
    }

    fun clearBridgeFolder() {
        prefs.edit()
            .remove(KEY_BRIDGE_FOLDER_ID)
            .remove(KEY_BRIDGE_FOLDER_NAME)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "koala_explore_prefs"
        private const val KEY_BRIDGE_FOLDER_ID = "bridge_folder_id"
        private const val KEY_BRIDGE_FOLDER_NAME = "bridge_folder_name"
        private const val KEY_INCLUDE_READONLY_SCOPE = "include_readonly_scope"
        private const val KEY_LAST_SESSION_SUMMARY = "last_session_summary"
        private const val KEY_LEGACY_ASK_OPENS_MUSE = "legacy_ask_opens_muse"
        private const val KEY_LAST_VOICE_ASK_SUMMARY = "last_voice_ask_summary"
        private const val KEY_APPROVAL_POLLING_ENABLED = "approval_polling_enabled"
        private const val KEY_LAST_APPROVAL_NONCE = "last_approval_nonce"
        private const val KEY_LAST_APPROVAL_STATUS = "last_approval_status"
        private const val KEY_SHOW_EXPLORE_BANNER_FOR_PAD = "show_explore_banner_for_pad"
        private const val KEY_EMAIL_WAKE_PING_ENABLED = "email_wake_ping_enabled"
        private const val KEY_WAKE_PING_RECIPIENT_EMAIL = "wake_ping_recipient_email"
        private const val KEY_GMAIL_CONSENT_VERIFIED_EMAIL = "gmail_consent_verified_email"
        private const val KEY_LAST_WAKE_PING_SUMMARY = "last_wake_ping_summary"
    }
}
