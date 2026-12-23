package com.koalamacrobar.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class KoalaSyncOperationKind {
    GRANT_RESOLVE,
    WRITE_PROBE,
    SONG_SYNC
}

/** Shared reactive UI state observed by both MainActivity and FloatingOverlayService. */
data class KoalaSyncUiState(
    val activeOperation: KoalaSyncOperationKind? = null,
    val busyLabel: String? = null,
    val progressDetail: String? = null,
    val logVersion: Long = 0L
) {
    val isBusy: Boolean
        get() = activeOperation != null

    val isSyncing: Boolean
        get() = activeOperation == KoalaSyncOperationKind.SONG_SYNC
}

/** Immediate synchronous result of attempting to start a song sync. */
sealed interface KoalaSyncStartResult {
    data object Started : KoalaSyncStartResult
    data object AlreadyRunning : KoalaSyncStartResult
    data class Blocked(val blocked: KoalaSyncPreflightResult.Blocked) : KoalaSyncStartResult
}

/** Terminal event emitted when a sync attempt is blocked, completes, or errors. */
sealed interface KoalaSyncOutcomeEvent {
    val id: Long

    data class Blocked(
        override val id: Long,
        val blocked: KoalaSyncPreflightResult.Blocked
    ) : KoalaSyncOutcomeEvent

    data class Completed(
        override val id: Long,
        val report: SyncReport,
        val overlaySummary: String,
        val hasItemFailures: Boolean
    ) : KoalaSyncOutcomeEvent

    data class Error(
        override val id: Long,
        val message: String,
        val authRecoveryIntent: Any? = null
    ) : KoalaSyncOutcomeEvent
}

data class KoalaSongSyncRunOutput(
    val report: SyncReport,
    val fatalCause: Throwable? = null,
    val readOnlyScopeEnabled: Boolean = true
)

/**
 * Pure, unit-testable coordinator for single-flight Koala Sync operations.
 *
 * Guarantees:
 * - Only one Koala Sync operation (grant inspect, write probe, or song sync) can run at a time
 *   across both the MainActivity card and the floating pill.
 * - Preflight checks run through [KoalaSyncPreflight.evaluate] before any network/SAF work.
 * - Live phase progress, completion summaries, blocked reasons, and thrown errors are always
 *   surfaced via [uiState] and [outcomeEvents].
 */
class KoalaSyncCoordinator(
    private val controller: KoalaSyncOperationController = KoalaSyncOperationController(),
    private val extractAuthRecoveryIntent: (Throwable?) -> Any? = { null }
) {

    private val eventIds = AtomicLong(0L)
    private val _uiState = MutableStateFlow(KoalaSyncUiState())
    val uiState: StateFlow<KoalaSyncUiState> = _uiState.asStateFlow()

    private val _outcomeEvents = MutableSharedFlow<KoalaSyncOutcomeEvent>(extraBufferCapacity = 8)
    val outcomeEvents: SharedFlow<KoalaSyncOutcomeEvent> = _outcomeEvents.asSharedFlow()

    val isBusy: Boolean
        get() = controller.isBusy

    val busyLabel: String?
        get() = controller.busyLabel

    fun bumpLogVersion() {
        _uiState.update { it.copy(logVersion = it.logVersion + 1L) }
    }

    fun launchOperation(
        scope: CoroutineScope,
        kind: KoalaSyncOperationKind,
        label: String,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
        block: suspend () -> Unit
    ): Boolean {
        return controller.launch(
            scope = scope,
            label = label,
            onStateChanged = {
                if (controller.isBusy) {
                    _uiState.update {
                        it.copy(
                            activeOperation = kind,
                            busyLabel = controller.busyLabel,
                            progressDetail = null
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            activeOperation = null,
                            busyLabel = null,
                            progressDetail = null,
                            logVersion = it.logVersion + 1L
                        )
                    }
                }
            },
            onError = onError,
            onFinally = onFinally,
            block = block
        )
    }

    fun startSongSync(
        scope: CoroutineScope,
        snapshotProvider: () -> KoalaSyncReadinessSnapshot,
        onLog: (String) -> Unit,
        onBlocked: (KoalaSyncPreflightResult.Blocked) -> Unit = {},
        onSuccess: (SyncReport, String) -> Unit = { _, _ -> },
        onFailure: (String) -> Unit = {},
        syncRunner: suspend (KoalaSyncPreflightResult.Ready, (String) -> Unit) -> KoalaSongSyncRunOutput
    ): KoalaSyncStartResult {
        if (controller.isBusy) {
            return KoalaSyncStartResult.AlreadyRunning
        }

        val preflight = KoalaSyncPreflight.evaluate(snapshotProvider())
        if (preflight is KoalaSyncPreflightResult.Blocked) {
            onBlocked(preflight)
            bumpLogVersion()
            _outcomeEvents.tryEmit(
                KoalaSyncOutcomeEvent.Blocked(
                    id = eventIds.incrementAndGet(),
                    blocked = preflight
                )
            )
            return KoalaSyncStartResult.Blocked(preflight)
        }

        val ready = preflight as KoalaSyncPreflightResult.Ready
        onLog("Sync started (Drive folder ${KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID})")
        bumpLogVersion()

        val launched = launchOperation(
            scope = scope,
            kind = KoalaSyncOperationKind.SONG_SYNC,
            label = "Syncing songs from Drive…",
            onError = { error ->
                val msg = describeThrowable(error)
                onFailure(msg)
                _outcomeEvents.tryEmit(
                    KoalaSyncOutcomeEvent.Error(
                        id = eventIds.incrementAndGet(),
                        message = msg,
                        authRecoveryIntent = extractAuthRecoveryIntent(error)
                    )
                )
            }
        ) {
            val output = syncRunner(ready) { line ->
                onLog(line)
                _uiState.update {
                    if (it.isSyncing) {
                        it.copy(progressDetail = line, logVersion = it.logVersion + 1L)
                    } else {
                        it.copy(logVersion = it.logVersion + 1L)
                    }
                }
            }

            val fullSummary = KoalaSyncFormatter.formatReport(
                report = output.report,
                readOnlyScopeEnabled = output.readOnlyScopeEnabled
            )
            onSuccess(output.report, fullSummary)

            val fatal = output.report.fatalError
            if (fatal != null) {
                _outcomeEvents.tryEmit(
                    KoalaSyncOutcomeEvent.Error(
                        id = eventIds.incrementAndGet(),
                        message = fatal,
                        authRecoveryIntent = extractAuthRecoveryIntent(output.fatalCause)
                    )
                )
            } else {
                val overlaySummary = KoalaSyncFormatter.formatOverlaySummary(output.report)
                val hasItemFailures = output.report.named(SyncOutcome.FAILED).isNotEmpty()
                _outcomeEvents.tryEmit(
                    KoalaSyncOutcomeEvent.Completed(
                        id = eventIds.incrementAndGet(),
                        report = output.report,
                        overlaySummary = overlaySummary,
                        hasItemFailures = hasItemFailures
                    )
                )
            }
        }

        return if (launched) KoalaSyncStartResult.Started else KoalaSyncStartResult.AlreadyRunning
    }
}
