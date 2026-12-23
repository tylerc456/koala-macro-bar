package com.koalamacrobar.sync

import java.util.Locale

object KoalaReloadConstants {
    const val KOALA_PACKAGE_NAME = "com.elf.koalasampler"
    const val RELOAD_FAILED_OVERLAY_MESSAGE = "Sync done, reload failed: tap LOAD manually"

    /**
     * Normalized fallback coordinates verified on phone Explore sessions when the hamburger
     * icon or menu canvas does not expose an accessibility node.
     */
    const val HAMBURGER_FALLBACK_X = 0.90f
    const val HAMBURGER_FALLBACK_Y = 0.04f
    const val LOAD_MENU_FALLBACK_X = 0.82f
    const val LOAD_MENU_FALLBACK_Y = 0.155f

    const val DEFAULT_POLL_INTERVAL_MS = 200L
    const val DEFAULT_MENU_TIMEOUT_MS = 3_000L
    const val DEFAULT_LOAD_LIST_TIMEOUT_MS = 4_500L
    const val DEFAULT_POST_SELECT_SETTLE_MS = 700L
    const val DEFAULT_DIALOG_AND_LOAD_TIMEOUT_MS = 4_000L
    const val DEFAULT_VERIFY_TIMEOUT_MS = 1_500L
    const val DEFAULT_SCROLL_SETTLE_MS = 450L
    const val DEFAULT_MAX_SCROLL_ATTEMPTS = 6

    fun isKoalaPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.US) ?: return false
        return pkg == KOALA_PACKAGE_NAME ||
            pkg.startsWith("$KOALA_PACKAGE_NAME.") ||
            pkg == "com.elf.koala"
    }

    /** Strips a trailing `.koala` extension (case-insensitive) and trims surrounding whitespace. */
    fun stripKoalaExtension(songName: String): String {
        val trimmed = songName.trim()
        return if (trimmed.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true) &&
            trimmed.length > KoalaSyncConstants.SONG_EXTENSION.length
        ) {
            trimmed.dropLast(KoalaSyncConstants.SONG_EXTENSION.length).trim()
        } else {
            trimmed
        }
    }

    /** Canonical comparison key for matching Koala song names across UI and Drive filenames. */
    fun normalizeSongName(songName: String): String =
        stripKoalaExtension(songName).lowercase(Locale.US)
}

/** Screen bounds of an accessibility node in physical screen pixels. */
data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int
        get() = (right - left).coerceAtLeast(0)

    val height: Int
        get() = (bottom - top).coerceAtLeast(0)

    val centerX: Float
        get() = (left + right) / 2f

    val centerY: Float
        get() = (top + bottom) / 2f

    val isValid: Boolean
        get() = right > left && bottom > top
}

/** Minimal immutable view of one AccessibilityNodeInfo, decoupled from Android for unit testing. */
data class UiNodeSnapshot(
    val text: String? = null,
    val contentDescription: String? = null,
    val className: String? = null,
    val viewIdResourceName: String? = null,
    val bounds: UiBounds = UiBounds(0, 0, 0, 0),
    val isClickable: Boolean = false,
    val isScrollable: Boolean = false
)

/** Snapshot of the active Koala window's accessibility tree and display dimensions. */
data class UiTreeSnapshot(
    val packageName: String?,
    val nodes: List<UiNodeSnapshot>,
    val screenWidth: Int,
    val screenHeight: Int
) {
    val hasTextNodes: Boolean
        get() = nodes.any { !it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank() }
}

/** Abstraction over AccessibilityService inspection and gesture dispatch for auto-reload. */
interface KoalaUiDriver {
    fun isConnected(): Boolean
    fun isKoalaForeground(): Boolean
    suspend fun captureUiSnapshot(): UiTreeSnapshot?
    suspend fun tap(x: Float, y: Float): Boolean
    suspend fun scrollForward(node: UiNodeSnapshot?): Boolean
    suspend fun swipeUpInList(screenWidth: Int, screenHeight: Int): Boolean
    suspend fun performBack(): Boolean
}

enum class AutoReloadSkipReason {
    SYNC_FAILED,
    NO_UPDATED_SONGS,
    SETTING_DISABLED,
    KOALA_NOT_FOREGROUND,
    ACCESSIBILITY_NOT_CONNECTED,
    CONFLICTING_AUTOMATION_ACTIVE
}

data class AutoReloadPlan(
    val targetSongName: String,
    val targetDisplayName: String,
    val otherUpdatedSongs: List<String> = emptyList(),
    val forced: Boolean = false
)

sealed interface AutoReloadDecision {
    data class Reload(val plan: AutoReloadPlan) : AutoReloadDecision
    data class Skip(val reason: AutoReloadSkipReason, val detail: String) : AutoReloadDecision
}

enum class DiscardDenyReason {
    CURRENT_SONG_UNKNOWN,
    DIFFERENT_SONG_OPEN,
    INSTRUCTIONS_NOT_UPLOADED,
    INSTRUCTIONS_UPLOAD_FAILED
}

sealed interface DiscardGuardDecision {
    data object AllowDiscard : DiscardGuardDecision
    data class StopAndAskUser(
        val reason: DiscardDenyReason,
        val detail: String
    ) : DiscardGuardDecision
}

sealed interface ReloadVerification {
    data class Verified(val detail: String) : ReloadVerification
    data object Unverified : ReloadVerification
}

sealed interface KoalaReloadResult {
    val plan: AutoReloadPlan

    data class Succeeded(
        override val plan: AutoReloadPlan,
        val verification: ReloadVerification,
        val autoDiscardedDirtyState: Boolean = false
    ) : KoalaReloadResult

    data class NeedsUserConfirmation(
        override val plan: AutoReloadPlan,
        val currentKoalaSongName: String?,
        val denyReason: DiscardDenyReason,
        val detail: String
    ) : KoalaReloadResult

    data class Failed(
        override val plan: AutoReloadPlan,
        val reason: String,
        val overlayMessage: String = KoalaReloadConstants.RELOAD_FAILED_OVERLAY_MESSAGE
    ) : KoalaReloadResult

    data class Cancelled(
        override val plan: AutoReloadPlan
    ) : KoalaReloadResult
}
