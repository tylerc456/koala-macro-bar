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
    }
}
