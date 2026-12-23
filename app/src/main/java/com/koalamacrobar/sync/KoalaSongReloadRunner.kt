package com.koalamacrobar.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.Locale

data class KoalaReloadTimeouts(
    val pollIntervalMs: Long = KoalaReloadConstants.DEFAULT_POLL_INTERVAL_MS,
    val menuTimeoutMs: Long = KoalaReloadConstants.DEFAULT_MENU_TIMEOUT_MS,
    val loadListTimeoutMs: Long = KoalaReloadConstants.DEFAULT_LOAD_LIST_TIMEOUT_MS,
    val postSelectSettleMs: Long = KoalaReloadConstants.DEFAULT_POST_SELECT_SETTLE_MS,
    val dialogAndLoadTimeoutMs: Long = KoalaReloadConstants.DEFAULT_DIALOG_AND_LOAD_TIMEOUT_MS,
    val verifyTimeoutMs: Long = KoalaReloadConstants.DEFAULT_VERIFY_TIMEOUT_MS,
    val scrollSettleMs: Long = KoalaReloadConstants.DEFAULT_SCROLL_SETTLE_MS,
    val maxScrollAttempts: Int = KoalaReloadConstants.DEFAULT_MAX_SCROLL_ATTEMPTS
)

data class SaveDiscardDialogNodes(
    val discardNode: UiNodeSnapshot,
    val saveNode: UiNodeSnapshot?,
    val cancelNode: UiNodeSnapshot?
)

/**
 * Executes the Koala UI auto-reload flow after sync:
 * hamburger menu -> LOAD -> target song in LOAD SONG list -> SAVE/DISCARD guard -> verification.
 *
 * Prioritizes accessibility node text/bounds over blind coordinates, never blind-taps an unknown
 * song row in LOAD SONG, never discards unsaved work unless [KoalaAutoReloadPlanner.evaluateDiscardGuard]
 * explicitly approves, and leaves Koala in a sane state on timeout or error.
 */
class KoalaSongReloadRunner(
    private val driver: KoalaUiDriver,
    private val timeouts: KoalaReloadTimeouts = KoalaReloadTimeouts(),
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val log: (String) -> Unit = {}
) {

    suspend fun reload(
        plan: AutoReloadPlan,
        report: SyncReport,
        onProgress: (String) -> Unit = {}
    ): KoalaReloadResult {
        val first = reloadAttempt(plan, report, onProgress)
        if (first !is KoalaReloadResult.Failed) return first
        if (!driver.isConnected() || !driver.isKoalaForeground()) return first
        // One full retry: transient screen state (editor/mixer/dialog) is the common cause.
        log("Auto-reload retrying once after failure: ${first.reason}")
        delayFn(timeouts.scrollSettleMs)
        val second = reloadAttempt(plan, report, onProgress)
        return if (second is KoalaReloadResult.Failed) {
            second.copy(reason = "${second.reason} (after 1 retry; first: ${first.reason})")
        } else second
    }

    private suspend fun reloadAttempt(
        plan: AutoReloadPlan,
        report: SyncReport,
        onProgress: (String) -> Unit = {}
    ): KoalaReloadResult {
        if (!driver.isConnected()) {
            return fail(plan, "step=foreground: accessibility service disconnected before reload")
        }
        if (!driver.isKoalaForeground()) {
            return fail(plan, "step=foreground: Koala left foreground before reload started")
        }

        val displayName = plan.targetDisplayName
        var currentKoalaSong: String? = null
        var confirmedMenuOpen = false
        var confirmedLoadSongOpen = false

        try {
            onProgress("Reloading $displayName in Koala…")
            log("Auto-reload started for '${plan.targetSongName}' (forced=${plan.forced})")
            if (plan.otherUpdatedSongs.isNotEmpty()) {
                log("Auto-reload: also updated in this sync: ${plan.otherUpdatedSongs.joinToString(", ")}")
            }

            var initialSnapshot = driver.captureUiSnapshot()
            if (initialSnapshot != null) {
                currentKoalaSong = extractCurrentSongName(initialSnapshot) ?: currentKoalaSong
            }

            // Step 0: normalize screen. From SAMPLE/PERFORM editors the hamburger may be
            // covered/absent; SEQUENCE tab is the known layout with hamburger top-right.
            val preNormalize = initialSnapshot
            if (preNormalize != null && !isLoadSongModalVisible(preNormalize) &&
                findLoadMenuNode(preNormalize) == null && findHamburgerNode(preNormalize) == null
            ) {
                findTabNode(preNormalize, "sequence")?.let { tab ->
                    log("Auto-reload: normalizing to SEQUENCE tab before hamburger")
                    if (tapNode(tab)) {
                        delayFn(timeouts.scrollSettleMs)
                        if (!driver.isKoalaForeground()) {
                            return fail(plan, "step=normalize: Koala left foreground")
                        }
                        driver.captureUiSnapshot()?.let { refreshed ->
                            initialSnapshot = refreshed
                            currentKoalaSong = extractCurrentSongName(refreshed) ?: currentKoalaSong
                        }
                    }
                }
            }

            // Step 1 & 2: Ensure LOAD SONG modal is open.
            if (initialSnapshot == null || !isLoadSongModalVisible(initialSnapshot)) {
                val alreadyLoadNode = initialSnapshot?.let { findLoadMenuNode(it) }
                if (alreadyLoadNode != null) {
                    confirmedMenuOpen = true
                    log("Auto-reload: hamburger menu already open; tapping LOAD node")
                    if (!tapNode(alreadyLoadNode)) {
                        return failWithCleanup(plan, "step=hamburger-menu: failed to tap LOAD menu node", confirmedMenuOpen, confirmedLoadSongOpen)
                    }
                } else {
                    // Open hamburger menu (accessibility node if exposed, else calibrated top-right icon).
                    val hamburgerNode = initialSnapshot?.let { findHamburgerNode(it) }
                    val tappedHamburger = if (hamburgerNode != null) {
                        log("Auto-reload: tapping hamburger node at (${hamburgerNode.bounds.centerX}, ${hamburgerNode.bounds.centerY})")
                        tapNode(hamburgerNode)
                    } else if (initialSnapshot != null && initialSnapshot.screenWidth > 0 && initialSnapshot.screenHeight > 0) {
                        val hx = initialSnapshot.screenWidth * KoalaReloadConstants.HAMBURGER_FALLBACK_X
                        val hy = initialSnapshot.screenHeight * KoalaReloadConstants.HAMBURGER_FALLBACK_Y
                        log("Auto-reload: tapping hamburger fallback coordinate ($hx, $hy)")
                        driver.tap(hx, hy)
                    } else {
                        return fail(plan, "step=hamburger-menu: screen bounds unavailable for hamburger tap")
                    }
                    if (!tappedHamburger) {
                        return fail(plan, "step=hamburger-menu: tap gesture was cancelled")
                    }

                    // Wait for LOAD menu item by accessibility node text.
                    val menuPoll = pollUntil(timeouts.menuTimeoutMs) { snap ->
                        if (!driver.isKoalaForeground()) return@pollUntil PollOutcome.Abort("Koala left foreground")
                        extractCurrentSongName(snap)?.let { currentKoalaSong = it }
                        if (isLoadSongModalVisible(snap)) {
                            return@pollUntil PollOutcome.Found(MenuState.LoadSongAlreadyOpen(snap))
                        }
                        val loadNode = findLoadMenuNode(snap)
                        if (loadNode != null) {
                            return@pollUntil PollOutcome.Found(MenuState.LoadMenuVisible(loadNode, snap))
                        }
                        PollOutcome.KeepWaiting
                    }

                    when (menuPoll) {
                        is PollResult.Aborted -> return fail(plan, "step=hamburger-menu: ${menuPoll.reason}")
                        is PollResult.Found -> when (val state = menuPoll.value) {
                            is MenuState.LoadSongAlreadyOpen -> {
                                confirmedLoadSongOpen = true
                            }
                            is MenuState.LoadMenuVisible -> {
                                confirmedMenuOpen = true
                                log(
                                    "Auto-reload: found LOAD node" +
                                        (currentKoalaSong?.let { " (current song: '$it')" } ?: "")
                                )
                                if (!tapNode(state.loadNode)) {
                                    return failWithCleanup(plan, "step=hamburger-menu: LOAD tap gesture was cancelled", confirmedMenuOpen, confirmedLoadSongOpen)
                                }
                            }
                        }
                        is PollResult.TimedOut -> {
                            val lastSnap = menuPoll.lastSnapshot
                            if (lastSnap != null && !lastSnap.hasTextNodes &&
                                lastSnap.screenWidth > 0 && lastSnap.screenHeight > 0
                            ) {
                                // Canvas-only Koala window: try calibrated LOAD fallback once in case
                                // the LOAD SONG dialog exposes accessible views; never blind-tap a song row.
                                val lx = lastSnap.screenWidth * KoalaReloadConstants.LOAD_MENU_FALLBACK_X
                                val ly = lastSnap.screenHeight * KoalaReloadConstants.LOAD_MENU_FALLBACK_Y
                                log("Auto-reload: no accessibility text nodes in hamburger menu; trying LOAD coordinate ($lx, $ly)")
                                if (!driver.tap(lx, ly)) {
                                    return fail(plan, "step=hamburger-menu: fallback LOAD tap gesture was cancelled")
                                }
                            } else {
                                val menuItemsVisible = lastSnap != null && hasHamburgerMenuItems(lastSnap)
                                return failWithCleanup(
                                    plan = plan,
                                    reason = "step=hamburger-menu: timed out waiting for LOAD menu item",
                                    dismissMenu = menuItemsVisible,
                                    dismissLoadSong = false
                                )
                            }
                        }
                    }
                }
            } else {
                confirmedLoadSongOpen = true
            }

            // Step 3: Wait for LOAD SONG list and locate target song node by text (with scroll).
            onProgress("Finding $displayName in LOAD SONG…")
            var scrollAttempts = 0
            var selectedSongNode: UiNodeSnapshot? = null
            var lastListSnapshot: UiTreeSnapshot? = null
            var elapsedListMs = 0L

            while (elapsedListMs <= timeouts.loadListTimeoutMs) {
                if (!driver.isKoalaForeground()) {
                    return fail(plan, "step=load-list: Koala left foreground while searching LOAD SONG list")
                }

                val snap = driver.captureUiSnapshot()
                lastListSnapshot = snap
                if (snap != null) {
                    if (isLoadSongModalVisible(snap)) {
                        confirmedLoadSongOpen = true
                    }
                    val existingDialog = findSaveDiscardDialog(snap)
                    if (existingDialog != null) {
                        log(
                            "Auto-reload: SAVE/DISCARD dialog already open before target song was selected; " +
                                "stopping to ask Tyler"
                        )
                        return KoalaReloadResult.NeedsUserConfirmation(
                            plan = plan,
                            currentKoalaSongName = currentKoalaSong,
                            denyReason = DiscardDenyReason.CURRENT_SONG_UNKNOWN,
                            detail = "SAVE/DISCARD dialog is already open in Koala. " +
                                "Choose SAVE or DISCARD in Koala, then load $displayName manually."
                        )
                    }
                    val songNode = if (confirmedLoadSongOpen && !hasHamburgerMenuItems(snap)) {
                        findSongRowNode(snap, plan.targetSongName)
                    } else {
                        null
                    }
                    if (songNode != null) {
                        selectedSongNode = songNode
                        break
                    }
                    if (confirmedLoadSongOpen && scrollAttempts < timeouts.maxScrollAttempts) {
                        val scrollable = findScrollableListNode(snap)
                        val scrolled = (scrollable != null && driver.scrollForward(scrollable)) ||
                            (snap.screenWidth > 0 && snap.screenHeight > 0 &&
                                driver.swipeUpInList(snap.screenWidth, snap.screenHeight))
                        if (scrolled) {
                            scrollAttempts++
                            log("Auto-reload: scrolled LOAD SONG list ($scrollAttempts/${timeouts.maxScrollAttempts}) looking for '$displayName'")
                            delayFn(timeouts.scrollSettleMs)
                            elapsedListMs += timeouts.scrollSettleMs
                            continue
                        }
                    }
                }

                delayFn(timeouts.pollIntervalMs)
                elapsedListMs += timeouts.pollIntervalMs
            }

            if (selectedSongNode == null) {
                val reason = if (lastListSnapshot?.hasTextNodes == false) {
                    "Koala LOAD SONG list does not expose accessibility text nodes; refusing blind row tap"
                } else {
                    "timed out waiting for song '$displayName' in LOAD SONG list"
                }
                return failWithCleanup(
                    plan = plan,
                    reason = "step=load-list: $reason",
                    dismissMenu = false,
                    dismissLoadSong = confirmedLoadSongOpen,
                    snapshotForDismiss = lastListSnapshot
                )
            }

            // Tap the left/title portion of the song row (never near the right-edge X delete button).
            val tapPoint = safeSongTapPoint(
                node = selectedSongNode,
                screenWidth = lastListSnapshot?.screenWidth ?: 0
            )
            log("Auto-reload: tapping '$displayName' row at (${tapPoint.first}, ${tapPoint.second})")
            if (!driver.tap(tapPoint.first, tapPoint.second)) {
                return failWithCleanup(
                    plan = plan,
                    reason = "step=select-song: song row tap gesture was cancelled",
                    dismissMenu = false,
                    dismissLoadSong = confirmedLoadSongOpen,
                    snapshotForDismiss = lastListSnapshot
                )
            }

            // Step 4: Handle SAVE/DISCARD dialog (if present) and verify reload.
            return handleSaveDiscardAndVerify(
                plan = plan,
                report = report,
                currentKoalaSong = currentKoalaSong,
                initialDialog = null
            )
        } catch (e: CancellationException) {
            log("Auto-reload cancelled for '${plan.targetSongName}'")
            return KoalaReloadResult.Cancelled(plan)
        } catch (t: Throwable) {
            return failWithCleanup(
                plan = plan,
                reason = "step=unexpected: reload error: ${describeThrowable(t)}",
                dismissMenu = confirmedMenuOpen && !confirmedLoadSongOpen,
                dismissLoadSong = confirmedLoadSongOpen
            )
        }
    }

    private suspend fun handleSaveDiscardAndVerify(
        plan: AutoReloadPlan,
        report: SyncReport,
        currentKoalaSong: String?,
        initialDialog: SaveDiscardDialogNodes?
    ): KoalaReloadResult {
        var autoDiscarded = false
        var elapsedMs = 0L
        var modalSeenGoneMs = -1L
        var lastSnap: UiTreeSnapshot? = null

        var dialogToHandle = initialDialog

        while (elapsedMs <= timeouts.dialogAndLoadTimeoutMs) {
            if (!driver.isKoalaForeground()) {
                return fail(plan, "step=verify: Koala left foreground during reload")
            }

            val snap = if (dialogToHandle != null) null else driver.captureUiSnapshot()
            if (snap != null) {
                lastSnap = snap
                dialogToHandle = findSaveDiscardDialog(snap)
            }

            if (dialogToHandle != null) {
                if (autoDiscarded) {
                    // Already tapped DISCARD once; wait for the dialog to close rather than double-tapping.
                    dialogToHandle = null
                    modalSeenGoneMs = -1L
                    delayFn(timeouts.pollIntervalMs)
                    elapsedMs += timeouts.pollIntervalMs
                    continue
                }
                val decision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
                    targetSongName = plan.targetSongName,
                    currentKoalaSongName = currentKoalaSong,
                    report = report
                )
                when (decision) {
                    is DiscardGuardDecision.StopAndAskUser -> {
                        log(
                            "Auto-reload: SAVE/DISCARD dialog blocked by discard guard " +
                                "(${decision.reason.name}, currentSong=${currentKoalaSong ?: "<unknown>"}); " +
                                "leaving dialog open for Tyler"
                        )
                        return KoalaReloadResult.NeedsUserConfirmation(
                            plan = plan,
                            currentKoalaSongName = currentKoalaSong,
                            denyReason = decision.reason,
                            detail = decision.detail
                        )
                    }
                    DiscardGuardDecision.AllowDiscard -> {
                        log(
                            "Auto-reload: discard guard approved for '${plan.targetDisplayName}' " +
                                "(same song + INSTRUCTIONS uploaded in this sync); tapping DISCARD"
                        )
                        if (!tapNode(dialogToHandle.discardNode)) {
                            return fail(plan, "step=save-discard: DISCARD tap gesture was cancelled")
                        }
                        autoDiscarded = true
                        dialogToHandle = null
                        modalSeenGoneMs = -1L
                        delayFn(timeouts.scrollSettleMs)
                        elapsedMs += timeouts.scrollSettleMs
                        continue
                    }
                }
            }

            if (snap == null) {
                delayFn(timeouts.pollIntervalMs)
                elapsedMs += timeouts.pollIntervalMs
                continue
            }

            val modalStillOpen = isLoadSongModalVisible(snap)
            if (!modalStillOpen) {
                if (modalSeenGoneMs < 0L) {
                    modalSeenGoneMs = elapsedMs
                }
                val settledLongEnough = (elapsedMs - modalSeenGoneMs) >= timeouts.postSelectSettleMs
                val verification = findVerificationSignal(snap, plan.targetSongName)
                if (verification != null && settledLongEnough) {
                    log("Auto-reload succeeded & verified (${verification.detail}) for '${plan.targetDisplayName}'")
                    return KoalaReloadResult.Succeeded(
                        plan = plan,
                        verification = verification,
                        autoDiscardedDirtyState = autoDiscarded
                    )
                }
                if (settledLongEnough && (elapsedMs - modalSeenGoneMs) >= timeouts.verifyTimeoutMs) {
                    log("Auto-reload completed for '${plan.targetDisplayName}' (UI verification unavailable)")
                    return KoalaReloadResult.Succeeded(
                        plan = plan,
                        verification = ReloadVerification.Unverified,
                        autoDiscardedDirtyState = autoDiscarded
                    )
                }
            } else {
                modalSeenGoneMs = -1L
            }

            delayFn(timeouts.pollIntervalMs)
            elapsedMs += timeouts.pollIntervalMs
        }

        // If LOAD SONG already closed before timeout, consider load triggered (unverified);
        // if LOAD SONG is still stuck open, treat as failed and clean up.
        val stillOnLoadList = lastSnap != null && isLoadSongModalVisible(lastSnap)
        val stillOnDialog = lastSnap != null && findSaveDiscardDialog(lastSnap) != null
        if (!stillOnLoadList && !stillOnDialog && modalSeenGoneMs >= 0L) {
            val verification = lastSnap?.let { findVerificationSignal(it, plan.targetSongName) }
                ?: ReloadVerification.Unverified
            return KoalaReloadResult.Succeeded(
                plan = plan,
                verification = verification,
                autoDiscardedDirtyState = autoDiscarded
            )
        }

        return failWithCleanup(
            plan = plan,
            reason = "step=verify: timed out waiting for Koala to load '${plan.targetDisplayName}'",
            dismissMenu = false,
            dismissLoadSong = stillOnLoadList || stillOnDialog,
            snapshotForDismiss = lastSnap
        )
    }

    private suspend fun failWithCleanup(
        plan: AutoReloadPlan,
        reason: String,
        dismissMenu: Boolean,
        dismissLoadSong: Boolean,
        snapshotForDismiss: UiTreeSnapshot? = null
    ): KoalaReloadResult.Failed {
        if ((dismissMenu || dismissLoadSong) && driver.isKoalaForeground()) {
            val snap = snapshotForDismiss ?: runCatching { driver.captureUiSnapshot() }.getOrNull()
            val dismissNode = snap?.let { findDismissModalNode(it) }
            if (dismissNode != null) {
                log("Auto-reload cleanup: tapping dismiss node to leave Koala in sane state")
                runCatching { tapNode(dismissNode) }
            } else {
                log("Auto-reload cleanup: sending Back to close open Koala menu/modal")
                runCatching { driver.performBack() }
            }
        }
        return fail(plan, reason)
    }

    private fun fail(plan: AutoReloadPlan, reason: String): KoalaReloadResult.Failed {
        log("Auto-reload failed for '${plan.targetSongName}': $reason")
        return KoalaReloadResult.Failed(plan = plan, reason = reason)
    }

    private suspend fun tapNode(node: UiNodeSnapshot): Boolean {
        if (!node.bounds.isValid) return false
        return driver.tap(node.bounds.centerX, node.bounds.centerY)
    }

    private sealed interface MenuState {
        data class LoadSongAlreadyOpen(val snapshot: UiTreeSnapshot) : MenuState
        data class LoadMenuVisible(val loadNode: UiNodeSnapshot, val snapshot: UiTreeSnapshot) : MenuState
    }

    private sealed interface PollOutcome<out T> {
        data class Found<T>(val value: T) : PollOutcome<T>
        data object KeepWaiting : PollOutcome<Nothing>
        data class Abort(val reason: String) : PollOutcome<Nothing>
    }

    private sealed interface PollResult<out T> {
        data class Found<T>(val value: T) : PollResult<T>
        data class TimedOut(val lastSnapshot: UiTreeSnapshot?) : PollResult<Nothing>
        data class Aborted(val reason: String) : PollResult<Nothing>
    }

    private suspend fun <T> pollUntil(
        timeoutMs: Long,
        predicate: (UiTreeSnapshot) -> PollOutcome<T>
    ): PollResult<T> {
        var elapsed = 0L
        var lastSnapshot: UiTreeSnapshot? = null
        while (elapsed <= timeoutMs) {
            val snap = driver.captureUiSnapshot()
            lastSnapshot = snap
            if (snap != null) {
                when (val outcome = predicate(snap)) {
                    is PollOutcome.Found -> return PollResult.Found(outcome.value)
                    is PollOutcome.Abort -> return PollResult.Aborted(outcome.reason)
                    PollOutcome.KeepWaiting -> Unit
                }
            } else if (!driver.isKoalaForeground()) {
                return PollResult.Aborted("Koala left foreground")
            }
            delayFn(timeouts.pollIntervalMs)
            elapsed += timeouts.pollIntervalMs
        }
        return PollResult.TimedOut(lastSnapshot)
    }

    companion object {
        private val BPM_TRAILING_REGEX = Regex("""\b(\d{2,3}(?:\.\d{1,2})?)\s*BPM\b""", RegexOption.IGNORE_CASE)
        private val BPM_LEADING_REGEX = Regex("""\bBPM\s*:?\s*(\d{2,3}(?:\.\d{1,2})?)\b""", RegexOption.IGNORE_CASE)
        private val SONG_PREFIX_REGEX = Regex("""^song\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val HAMBURGER_LABELS = setOf("menu", "hamburger", "more options", "open menu", "≡")
        private val DELETE_LABELS = setOf("x", "✕", "×", "delete", "remove", "delete song")
        private val DISMISS_LABELS = setOf("cancel", "close", "dismiss")

        internal fun findHamburgerNode(snapshot: UiTreeSnapshot): UiNodeSnapshot? {
            return snapshot.nodes.firstOrNull { node ->
                if (!node.bounds.isValid) return@firstOrNull false
                val inTopRight = snapshot.screenWidth <= 0 || snapshot.screenHeight <= 0 ||
                    (node.bounds.centerX >= snapshot.screenWidth * 0.70f &&
                        node.bounds.centerY <= snapshot.screenHeight * 0.14f)
                if (!inTopRight) return@firstOrNull false
                val label = (node.contentDescription ?: node.text)?.trim()?.lowercase(Locale.US)
                label != null && label in HAMBURGER_LABELS
            }
        }

        internal fun findTabNode(snapshot: UiTreeSnapshot, label: String): UiNodeSnapshot? =
            snapshot.nodes.firstOrNull { it.bounds.isValid && matchesExactLabel(it, label) }

        internal fun findLoadMenuNode(snapshot: UiTreeSnapshot): UiNodeSnapshot? {
            return snapshot.nodes.firstOrNull { node ->
                if (!node.bounds.isValid) return@firstOrNull false
                matchesExactLabel(node, "load")
            }
        }

        internal fun hasHamburgerMenuItems(snapshot: UiTreeSnapshot): Boolean {
            val menuHits = snapshot.nodes.count { node ->
                matchesExactLabel(node, "new") ||
                    matchesExactLabel(node, "save") ||
                    matchesExactLabel(node, "save as...") ||
                    matchesExactLabel(node, "export") ||
                    matchesExactLabel(node, "settings")
            }
            return menuHits >= 2
        }

        internal fun extractCurrentSongName(snapshot: UiTreeSnapshot): String? {
            for (node in snapshot.nodes) {
                val raw = node.text?.trim()?.takeIf { it.isNotEmpty() }
                    ?: node.contentDescription?.trim()?.takeIf { it.isNotEmpty() }
                    ?: continue
                for (line in raw.lines()) {
                    val match = SONG_PREFIX_REGEX.matchEntire(line.trim()) ?: continue
                    val name = match.groupValues[1].trim()
                    if (name.isNotEmpty()) return name
                }
            }
            return null
        }

        internal fun isLoadSongModalVisible(snapshot: UiTreeSnapshot): Boolean {
            return snapshot.nodes.any { node ->
                matchesExactLabel(node, "load song") ||
                    matchesExactLabel(node, "import song") ||
                    (node.text?.trim()?.startsWith("Sort:", ignoreCase = true) == true) ||
                    (node.contentDescription?.trim()?.startsWith("Sort:", ignoreCase = true) == true)
            }
        }

        internal fun findSongRowNode(snapshot: UiTreeSnapshot, targetSongName: String): UiNodeSnapshot? {
            val targetDisplay = KoalaReloadConstants.stripKoalaExtension(targetSongName)
            val targetNorm = KoalaReloadConstants.normalizeSongName(targetSongName)
            return snapshot.nodes.firstOrNull { node ->
                if (!node.bounds.isValid) return@firstOrNull false
                val text = node.text?.trim() ?: node.contentDescription?.trim() ?: return@firstOrNull false
                if (text.lowercase(Locale.US) in DELETE_LABELS) return@firstOrNull false
                if (text.startsWith("Song:", ignoreCase = true)) return@firstOrNull false
                val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
                KoalaReloadConstants.normalizeSongName(firstLine) == targetNorm ||
                    firstLine.equals(targetDisplay, ignoreCase = true) ||
                    firstLine.equals(targetSongName.trim(), ignoreCase = true)
            }
        }

        internal fun findScrollableListNode(snapshot: UiTreeSnapshot): UiNodeSnapshot? {
            return snapshot.nodes
                .filter { it.isScrollable && it.bounds.isValid }
                .maxByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
        }

        /**
         * Computes a safe tap point inside [node] for selecting a song in Koala's LOAD SONG list,
         * biasing toward the left/title side when [node] spans a full list row so the right-edge
         * `X` delete icon is never tapped.
         */
        internal fun safeSongTapPoint(node: UiNodeSnapshot, screenWidth: Int): Pair<Float, Float> {
            val b = node.bounds
            val y = b.centerY
            val isWideRow = screenWidth > 0 && b.width > screenWidth * 0.55f
            val x = if (isWideRow) {
                (b.left + b.width * 0.30f).coerceIn(b.left + 8f, b.right - 8f)
            } else {
                b.centerX
            }
            return x to y
        }

        internal fun findSaveDiscardDialog(snapshot: UiTreeSnapshot): SaveDiscardDialogNodes? {
            val discardNode = snapshot.nodes.firstOrNull { node ->
                node.bounds.isValid && (
                    matchesExactLabel(node, "discard changes") ||
                        matchesExactLabel(node, "discard")
                    )
            } ?: return null

            val saveNode = snapshot.nodes.firstOrNull { node ->
                node.bounds.isValid && (
                    matchesExactLabel(node, "save song") ||
                        matchesExactLabel(node, "save")
                    )
            }
            val cancelNode = snapshot.nodes.firstOrNull { node ->
                node.bounds.isValid && matchesExactLabel(node, "cancel")
            }

            // Require at least SAVE or CANCEL alongside DISCARD so we don't misidentify stray text.
            if (saveNode == null && cancelNode == null) return null
            return SaveDiscardDialogNodes(
                discardNode = discardNode,
                saveNode = saveNode,
                cancelNode = cancelNode
            )
        }

        internal fun findVerificationSignal(
            snapshot: UiTreeSnapshot,
            targetSongName: String
        ): ReloadVerification.Verified? {
            val targetNorm = KoalaReloadConstants.normalizeSongName(targetSongName)
            var foundSongName: String? = null
            var foundBpm: String? = null

            for (node in snapshot.nodes) {
                val raw = node.text?.trim() ?: node.contentDescription?.trim() ?: continue
                if (raw.isEmpty()) continue

                if (foundBpm == null) {
                    val bpmMatch = BPM_TRAILING_REGEX.find(raw) ?: BPM_LEADING_REGEX.find(raw)
                    bpmMatch?.let { match ->
                        foundBpm = "${match.groupValues[1]} BPM"
                    }
                }
                if (foundSongName == null) {
                    for (line in raw.lines()) {
                        val trimmedLine = line.trim()
                        val songHeader = SONG_PREFIX_REGEX.matchEntire(trimmedLine)?.groupValues?.get(1)?.trim()
                        if (songHeader != null && KoalaReloadConstants.normalizeSongName(songHeader) == targetNorm) {
                            foundSongName = songHeader
                            break
                        } else if (KoalaReloadConstants.normalizeSongName(trimmedLine) == targetNorm) {
                            foundSongName = KoalaReloadConstants.stripKoalaExtension(trimmedLine)
                            break
                        }
                    }
                }
            }

            return when {
                foundSongName != null && foundBpm != null ->
                    ReloadVerification.Verified("$foundSongName, $foundBpm")
                foundBpm != null ->
                    ReloadVerification.Verified(foundBpm!!)
                foundSongName != null ->
                    ReloadVerification.Verified("confirmed $foundSongName")
                else -> null
            }
        }

        internal fun findDismissModalNode(snapshot: UiTreeSnapshot): UiNodeSnapshot? {
            // Prefer CANCEL or Close button, or top-right modal X (only in upper modal header, never row delete X).
            snapshot.nodes.firstOrNull { node ->
                if (!node.bounds.isValid) return@firstOrNull false
                val label = (node.text ?: node.contentDescription)?.trim()?.lowercase(Locale.US)
                label != null && label in DISMISS_LABELS
            }?.let { return it }

            return snapshot.nodes.firstOrNull { node ->
                if (!node.bounds.isValid) return@firstOrNull false
                val inModalHeader = snapshot.screenHeight <= 0 ||
                    node.bounds.centerY <= snapshot.screenHeight * 0.18f
                if (!inModalHeader) return@firstOrNull false
                val label = (node.text ?: node.contentDescription)?.trim()?.lowercase(Locale.US)
                label == "x" || label == "✕" || label == "×"
            }
        }

        private fun matchesExactLabel(node: UiNodeSnapshot, expectedLower: String): Boolean {
            val t = node.text?.trim()?.lowercase(Locale.US)
            if (t == expectedLower) return true
            val cd = node.contentDescription?.trim()?.lowercase(Locale.US)
            return cd == expectedLower
        }
    }
}
