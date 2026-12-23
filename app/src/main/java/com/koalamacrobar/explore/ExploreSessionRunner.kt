package com.koalamacrobar.explore

import com.koalamacrobar.service.CapturedScreenshot
import com.koalamacrobar.service.MacroExecutionBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min

interface ExploreDeviceController {
    suspend fun captureScreenshot(outputFile: File): Result<CapturedScreenshot>
    suspend fun performTap(xPx: Float, yPx: Float): Result<Unit>
    suspend fun performLongPress(xPx: Float, yPx: Float): Result<Unit>
    suspend fun performSwipe(
        x1Px: Float,
        y1Px: Float,
        x2Px: Float,
        y2Px: Float,
        durationMs: Long
    ): Result<Unit>
    suspend fun performBack(): Result<Unit>
    suspend fun performGlobalAction(action: ExploreGlobalAction): Result<Unit>
}

object AccessibilityExploreDeviceController : ExploreDeviceController {
    override suspend fun captureScreenshot(outputFile: File): Result<CapturedScreenshot> =
        MacroExecutionBridge.captureScreenshot(outputFile)

    override suspend fun performTap(xPx: Float, yPx: Float): Result<Unit> =
        MacroExecutionBridge.dispatchTap(xPx, yPx, ExploreConstants.TAP_DURATION_MS)

    override suspend fun performLongPress(xPx: Float, yPx: Float): Result<Unit> =
        MacroExecutionBridge.dispatchLongPress(xPx, yPx, ExploreConstants.LONG_PRESS_DURATION_MS)

    override suspend fun performSwipe(
        x1Px: Float,
        y1Px: Float,
        x2Px: Float,
        y2Px: Float,
        durationMs: Long
    ): Result<Unit> =
        MacroExecutionBridge.dispatchSwipe(x1Px, y1Px, x2Px, y2Px, durationMs)

    override suspend fun performBack(): Result<Unit> =
        MacroExecutionBridge.performBack()

    override suspend fun performGlobalAction(action: ExploreGlobalAction): Result<Unit> =
        MacroExecutionBridge.performGlobalAction(action)
}

/**
 * Optional pre-created Explore session folder (used by Voice ASK after uploading `prompt.m4a`,
 * `ask.json`, and optionally `step-001.jpg`/`step-001.json`) so [ExploreSessionRunner] polls
 * that exact session folder without creating a second folder or overwriting step 1.
 */
data class PreparedExploreSession(
    val sessionFolder: DriveFolder,
    val initialStepAlreadyUploaded: Boolean = false,
    val initialScreenWidth: Int? = null,
    val initialScreenHeight: Int? = null,
    val initialLastAction: String = VoiceAskConstants.ASK_TYPE_VOICE
)

data class ExploreRunConfig(
    val bridgeFolderId: String,
    val maxSteps: Int = ExploreConstants.MAX_STEPS,
    val maxTotalActions: Int = ExploreConstants.MAX_TOTAL_ACTIONS,
    val maxDurationMs: Long = ExploreConstants.MAX_DURATION_MS,
    val pollIntervalMs: Long = ExploreConstants.POLL_INTERVAL_MS,
    val pollTimeoutMs: Long = ExploreConstants.POLL_TIMEOUT_MS,
    val maxUploadRetryWindowMs: Long = 10L * 60L * 1000L,
    val preparedSession: PreparedExploreSession? = null
)

data class ExploreSessionResult(
    val sessionId: String?,
    val totalSteps: Int,
    val endReason: String,
    val isError: Boolean,
    val logUploaded: Boolean,
    val totalExecutedActions: Int = 0
)

/**
 * Pure coordinator for an autonomous Explore Mode session.
 * Makes NO decisions about where to tap — only captures screenshots, uploads them to Drive,
 * polls for external agent instructions (`step-NNN-action.json`), executes gestures, and
 * records an auditable local + Drive `explore-log.json`.
 */
class ExploreSessionRunner(
    private val device: ExploreDeviceController,
    private val drive: ExploreDriveGateway,
    private val logStore: ExploreLogStore,
    private val tempDir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val nowIso: () -> String = { Instant.ofEpochMilli(nowMs()).toString() },
    private val sessionFolderNameFormatter: (Long) -> String = { epochMs ->
        DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm", Locale.US)
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(epochMs))
    },
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) }
) {

    suspend fun run(
        config: ExploreRunConfig,
        beforeFirstStep: (suspend () -> Unit)? = null,
        onState: (ExploreState) -> Unit
    ): ExploreSessionResult {
        val sessionStartMs = nowMs()
        val deadlineMs = sessionStartMs + config.maxDurationMs
        val baseSessionName = sessionFolderNameFormatter(sessionStartMs)

        var sessionId: String? = null
        var sessionFolderId: String? = null
        var currentStep = 0
        var totalExecutedActions = 0
        var endReason = "Session ended"
        var isError = false
        var wasCancelled = false
        var logUploaded = false

        tempDir.mkdirs()

        try {
            val prepared = config.preparedSession
            val sessionFolder = if (prepared != null) {
                sessionFolderId = prepared.sessionFolder.id
                sessionId = prepared.sessionFolder.name
                logStore.startSession(
                    sessionId = prepared.sessionFolder.name,
                    startedAtIso = nowIso()
                )
                onState(
                    ExploreState.Running(
                        sessionId = prepared.sessionFolder.name,
                        step = 0,
                        phase = "Voice ASK sent — waiting for Mark",
                        lastAction = prepared.initialLastAction
                    )
                )
                beforeFirstStep?.invoke()
                prepared.sessionFolder
            } else {
                onState(
                    ExploreState.Running(
                        sessionId = baseSessionName,
                        step = 0,
                        phase = "Preparing Drive folders"
                    )
                )

                coroutineScope {
                    val preStepJob = if (beforeFirstStep != null) {
                        launch { beforeFirstStep() }
                    } else {
                        null
                    }

                    val exploreFolder = runWithTransientRetry(
                        deadlineMs = deadlineMs,
                        maxWindowMs = config.maxUploadRetryWindowMs,
                        onRetry = { msg ->
                            onState(
                                ExploreState.Running(
                                    sessionId = baseSessionName,
                                    step = 0,
                                    phase = "Preparing Drive folders",
                                    detail = msg
                                )
                            )
                        }
                    ) {
                        drive.findOrCreateFolder(
                            name = ExploreConstants.EXPLORE_SUBFOLDER_NAME,
                            parentId = config.bridgeFolderId
                        )
                    }

                    val createdSessionFolder = runWithTransientRetry(
                        deadlineMs = deadlineMs,
                        maxWindowMs = config.maxUploadRetryWindowMs,
                        onRetry = { msg ->
                            onState(
                                ExploreState.Running(
                                    sessionId = baseSessionName,
                                    step = 0,
                                    phase = "Creating session folder",
                                    detail = msg
                                )
                            )
                        }
                    ) {
                        drive.createUniqueSessionFolder(
                            exploreFolderId = exploreFolder.id,
                            baseName = baseSessionName
                        )
                    }

                    sessionFolderId = createdSessionFolder.id
                    sessionId = createdSessionFolder.name
                    logStore.startSession(
                        sessionId = createdSessionFolder.name,
                        startedAtIso = nowIso()
                    )

                    preStepJob?.join()
                    createdSessionFolder
                }
            }

            var lastAction = prepared?.initialLastAction ?: "start"

            for (step in 1..config.maxSteps) {
                currentCoroutineContext().ensureActive()
                if (nowMs() >= deadlineMs) {
                    endReason = "Maximum session duration (${formatDurationCap(config.maxDurationMs)}) reached"
                    logStore.recordStep(
                        ExploreLogEntry(
                            step = step,
                            action = "cap_duration",
                            reason = endReason,
                            timestamp = nowIso(),
                            status = "ended"
                        )
                    )
                    break
                }

                currentStep = step
                val screenshotFileName = ExploreJsonCodec.stepScreenshotFileName(step)
                val metaFileName = ExploreJsonCodec.stepMetadataFileName(step)
                val actionFileName = ExploreJsonCodec.stepActionFileName(step)

                val reusePreUploadedStep1 = step == 1 &&
                    prepared != null &&
                    prepared.initialStepAlreadyUploaded &&
                    prepared.initialScreenWidth != null &&
                    prepared.initialScreenHeight != null

                val stepScreenW: Int
                val stepScreenH: Int

                if (reusePreUploadedStep1) {
                    stepScreenW = prepared!!.initialScreenWidth!!
                    stepScreenH = prepared.initialScreenHeight!!
                } else {
                    onState(
                        ExploreState.Running(
                            sessionId = sessionFolder.name,
                            step = step,
                            phase = "Capturing screenshot",
                            lastAction = lastAction
                        )
                    )

                    val localPng = File(tempDir, screenshotFileName)

                    val captured = device.captureScreenshot(localPng).getOrElse { err ->
                        isError = true
                        endReason = "Screenshot capture failed at step $step: ${err.message}"
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = "capture_error",
                                reason = endReason,
                                timestamp = nowIso(),
                                status = "error"
                            )
                        )
                        return@run finishAndBuildResult(
                            sessionId = sessionId,
                            sessionFolderId = sessionFolderId,
                            totalSteps = currentStep,
                            totalExecutedActions = totalExecutedActions,
                            endReason = endReason,
                            isError = true,
                            wasCancelled = false,
                            onState = onState
                        )
                    }

                    stepScreenW = captured.width
                    stepScreenH = captured.height

                    try {
                        onState(
                            ExploreState.Running(
                                sessionId = sessionFolder.name,
                                step = step,
                                phase = "Uploading $screenshotFileName",
                                lastAction = lastAction
                            )
                        )

                        // Upload screenshot first so the agent always finds it ready when step-NNN.json appears.
                        runWithTransientRetry(
                            deadlineMs = deadlineMs,
                            maxWindowMs = config.maxUploadRetryWindowMs,
                            onRetry = { msg ->
                                onState(
                                    ExploreState.Running(
                                        sessionId = sessionFolder.name,
                                        step = step,
                                        phase = "Uploading $screenshotFileName",
                                        lastAction = lastAction,
                                        detail = msg
                                    )
                                )
                            }
                        ) {
                            drive.uploadFile(
                                parentId = sessionFolder.id,
                                fileName = screenshotFileName,
                                mimeType = "image/jpeg",
                                file = captured.file
                            )
                        }

                        val stepMeta = ExploreStepMetadata(
                            step = step,
                            screenW = stepScreenW,
                            screenH = stepScreenH,
                            lastAction = lastAction,
                            timestamp = nowIso()
                        )
                        val metaJson = ExploreJsonCodec.serializeStepMetadata(stepMeta)

                        onState(
                            ExploreState.Running(
                                sessionId = sessionFolder.name,
                                step = step,
                                phase = "Uploading $metaFileName",
                                lastAction = lastAction
                            )
                        )

                        runWithTransientRetry(
                            deadlineMs = deadlineMs,
                            maxWindowMs = config.maxUploadRetryWindowMs,
                            onRetry = { msg ->
                                onState(
                                    ExploreState.Running(
                                        sessionId = sessionFolder.name,
                                        step = step,
                                        phase = "Uploading $metaFileName",
                                        lastAction = lastAction,
                                        detail = msg
                                    )
                                )
                            }
                        ) {
                            drive.uploadText(
                                parentId = sessionFolder.id,
                                fileName = metaFileName,
                                mimeType = "application/json",
                                content = metaJson
                            )
                        }
                    } finally {
                        // Keep app cache clean over long overnight runs.
                        localPng.delete()
                    }
                }

                // Poll for step-NNN-action.json
                val pollOutcome = pollForAction(
                    sessionFolderId = sessionFolder.id,
                    sessionName = sessionFolder.name,
                    step = step,
                    actionFileName = actionFileName,
                    lastAction = lastAction,
                    deadlineMs = deadlineMs,
                    pollIntervalMs = config.pollIntervalMs,
                    pollTimeoutMs = config.pollTimeoutMs,
                    onState = onState
                )

                val action = when (pollOutcome) {
                    is PollOutcome.Received -> pollOutcome.action
                    is PollOutcome.TimedOut -> {
                        endReason = pollOutcome.reason
                        isError = false
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = "poll_timeout",
                                reason = endReason,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = "timeout"
                            )
                        )
                        break
                    }
                    is PollOutcome.DurationCapReached -> {
                        endReason = pollOutcome.reason
                        isError = false
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = "cap_duration",
                                reason = endReason,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = "ended"
                            )
                        )
                        break
                    }
                    is PollOutcome.FatalError -> {
                        endReason = pollOutcome.reason
                        isError = true
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = "poll_error",
                                reason = endReason,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = "error"
                            )
                        )
                        break
                    }
                }

                // Execute received instruction
                when (action.action) {
                    ExploreActionType.DONE -> {
                        endReason = action.reason?.let { "Completed by agent: $it" }
                            ?: "Completed by agent (done)"
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = action.action.wireValue,
                                element = action.element,
                                reason = action.reason,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = "done"
                            )
                        )
                        break
                    }

                    ExploreActionType.STOP -> {
                        endReason = action.reason?.let { "Stopped by agent: $it" }
                            ?: "Stopped by agent (stop)"
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = action.action.wireValue,
                                element = action.element,
                                reason = action.reason,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = "stopped"
                            )
                        )
                        break
                    }

                    ExploreActionType.TAP,
                    ExploreActionType.LONG_PRESS,
                    ExploreActionType.SWIPE,
                    ExploreActionType.BACK,
                    ExploreActionType.GLOBAL -> {
                        if (totalExecutedActions >= config.maxTotalActions) {
                            endReason =
                                "Reached maximum executed actions cap (${config.maxTotalActions} actions)"
                            break
                        }
                        val swipeDurationMs = if (action.action == ExploreActionType.SWIPE) {
                            (action.durationMs ?: ExploreConstants.DEFAULT_SWIPE_DURATION_MS)
                                .coerceIn(
                                    ExploreConstants.MIN_SWIPE_DURATION_MS,
                                    ExploreConstants.MAX_SWIPE_DURATION_MS
                                )
                        } else {
                            null
                        }
                        onState(
                            ExploreState.Running(
                                sessionId = sessionFolder.name,
                                step = step,
                                phase = "Executing ${action.formatLastAction()}",
                                lastAction = lastAction
                            )
                        )
                        val execResult = dispatchSingleAction(
                            action = action,
                            screenW = stepScreenW,
                            screenH = stepScreenH
                        )
                        totalExecutedActions++
                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = action.action.wireValue,
                                element = action.element,
                                reason = action.reason,
                                x = action.x,
                                y = action.y,
                                x1 = action.x1,
                                y1 = action.y1,
                                x2 = action.x2,
                                y2 = action.y2,
                                durationMs = swipeDurationMs,
                                globalAction = action.globalAction?.wireValue,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = if (execResult.isSuccess) "ok" else "gesture_failed"
                            )
                        )
                        if (execResult.isFailure) {
                            isError = true
                            endReason = formatSingleActionFailureReason(
                                action = action,
                                step = step,
                                errorMessage = execResult.exceptionOrNull()?.message
                            )
                            break
                        }
                        lastAction = action.formatLastAction()
                    }

                    ExploreActionType.BATCH -> {
                        val subActionLogs = mutableListOf<ExploreBatchSubActionLog>()
                        var interrupted = false
                        var interruptedAtIndex: Int? = null
                        var batchEndReason: String? = null
                        var batchIsError = false
                        var batchCancelled = false
                        var batchStatus = "ok"

                        for ((index, subAction) in action.steps.withIndex()) {
                            try {
                                currentCoroutineContext().ensureActive()
                            } catch (_: CancellationException) {
                                interrupted = true
                                interruptedAtIndex = index
                                batchCancelled = true
                                batchStatus = "interrupted"
                                batchEndReason = "Stopped by user"
                                break
                            }

                            if (nowMs() >= deadlineMs) {
                                interrupted = true
                                interruptedAtIndex = index
                                batchStatus = "interrupted"
                                batchEndReason =
                                    "Maximum session duration (${formatDurationCap(config.maxDurationMs)}) reached"
                                break
                            }

                            if (totalExecutedActions >= config.maxTotalActions) {
                                interrupted = true
                                interruptedAtIndex = index
                                batchStatus = "interrupted"
                                batchEndReason =
                                    "Reached maximum executed actions cap (${config.maxTotalActions} actions)"
                                break
                            }

                            onState(
                                ExploreState.Running(
                                    sessionId = sessionFolder.name,
                                    step = step,
                                    phase = "Executing ${action.formatLastAction()} (${index + 1}/${action.steps.size}: ${subAction.formatLastAction()})",
                                    lastAction = lastAction
                                )
                            )

                            val execResult = try {
                                dispatchSingleAction(
                                    action = subAction,
                                    screenW = stepScreenW,
                                    screenH = stepScreenH
                                )
                            } catch (_: CancellationException) {
                                interrupted = true
                                interruptedAtIndex = index
                                batchCancelled = true
                                batchStatus = "interrupted"
                                batchEndReason = "Stopped by user"
                                break
                            }

                            totalExecutedActions++
                            val subDurationMs = if (subAction.action == ExploreActionType.SWIPE) {
                                (subAction.durationMs ?: ExploreConstants.DEFAULT_SWIPE_DURATION_MS)
                                    .coerceIn(
                                        ExploreConstants.MIN_SWIPE_DURATION_MS,
                                        ExploreConstants.MAX_SWIPE_DURATION_MS
                                    )
                            } else {
                                null
                            }

                            subActionLogs.add(
                                ExploreBatchSubActionLog(
                                    index = index,
                                    action = subAction.action.wireValue,
                                    element = subAction.element,
                                    reason = subAction.reason,
                                    x = subAction.x,
                                    y = subAction.y,
                                    x1 = subAction.x1,
                                    y1 = subAction.y1,
                                    x2 = subAction.x2,
                                    y2 = subAction.y2,
                                    durationMs = subDurationMs,
                                    globalAction = subAction.globalAction?.wireValue,
                                    delayAfterMs = subAction.delayAfterMs,
                                    timestamp = nowIso(),
                                    status = if (execResult.isSuccess) "ok" else "gesture_failed"
                                )
                            )

                            if (execResult.isFailure) {
                                interrupted = true
                                interruptedAtIndex = index
                                batchIsError = true
                                batchStatus = "gesture_failed"
                                batchEndReason =
                                    "Batch sub-action #$index (${subAction.formatLastAction()}) failed at step $step: ${execResult.exceptionOrNull()?.message}"
                                break
                            }

                            if (subAction.delayAfterMs > 0L) {
                                val remainingCapMs = (deadlineMs - nowMs()).coerceAtLeast(0L)
                                if (remainingCapMs == 0L) {
                                    if (index < action.steps.lastIndex) {
                                        interrupted = true
                                        interruptedAtIndex = index + 1
                                        batchStatus = "interrupted"
                                    }
                                    batchEndReason =
                                        "Maximum session duration (${formatDurationCap(config.maxDurationMs)}) reached"
                                    break
                                }
                                try {
                                    sleepFn(min(subAction.delayAfterMs, remainingCapMs))
                                } catch (_: CancellationException) {
                                    if (index < action.steps.lastIndex) {
                                        interrupted = true
                                        interruptedAtIndex = index + 1
                                        batchStatus = "interrupted"
                                    }
                                    batchCancelled = true
                                    batchEndReason = "Stopped by user"
                                    break
                                }
                            }
                        }

                        logStore.recordStep(
                            ExploreLogEntry(
                                step = step,
                                action = action.action.wireValue,
                                element = action.element,
                                reason = action.reason,
                                subActions = subActionLogs.toList(),
                                interrupted = interrupted,
                                interruptedAtIndex = interruptedAtIndex,
                                screenW = stepScreenW,
                                screenH = stepScreenH,
                                timestamp = nowIso(),
                                status = batchStatus
                            )
                        )

                        lastAction = if (interrupted && interruptedAtIndex != null) {
                            "${action.formatLastAction()} (interrupted at $interruptedAtIndex)"
                        } else {
                            action.formatLastAction()
                        }

                        if (batchCancelled) {
                            wasCancelled = true
                            endReason = "Stopped by user"
                            uploadVerificationScreenshot(
                                sessionFolderId = sessionFolder.id,
                                sessionName = sessionFolder.name,
                                nextStep = step + 1,
                                lastAction = lastAction,
                                timeoutMs = CANCEL_UPLOAD_TIMEOUT_MS,
                                onState = onState
                            )
                            logStore.recordStep(
                                ExploreLogEntry(
                                    step = currentStep,
                                    action = "user_stop",
                                    reason = endReason,
                                    timestamp = nowIso(),
                                    status = "stopped"
                                )
                            )
                            break
                        }

                        if (batchEndReason != null) {
                            isError = batchIsError
                            endReason = batchEndReason
                            uploadVerificationScreenshot(
                                sessionFolderId = sessionFolder.id,
                                sessionName = sessionFolder.name,
                                nextStep = step + 1,
                                lastAction = lastAction,
                                timeoutMs = VERIFICATION_UPLOAD_TIMEOUT_MS,
                                onState = onState
                            )
                            break
                        }

                        if (totalExecutedActions >= config.maxTotalActions) {
                            endReason =
                                "Reached maximum executed actions cap (${config.maxTotalActions} actions)"
                            uploadVerificationScreenshot(
                                sessionFolderId = sessionFolder.id,
                                sessionName = sessionFolder.name,
                                nextStep = step + 1,
                                lastAction = lastAction,
                                timeoutMs = VERIFICATION_UPLOAD_TIMEOUT_MS,
                                onState = onState
                            )
                            break
                        }

                        if (step >= config.maxSteps) {
                            endReason = "Reached maximum step cap (${config.maxSteps} steps)"
                            uploadVerificationScreenshot(
                                sessionFolderId = sessionFolder.id,
                                sessionName = sessionFolder.name,
                                nextStep = step + 1,
                                lastAction = lastAction,
                                timeoutMs = VERIFICATION_UPLOAD_TIMEOUT_MS,
                                onState = onState
                            )
                            break
                        }
                    }
                }

                if (totalExecutedActions >= config.maxTotalActions) {
                    endReason =
                        "Reached maximum executed actions cap (${config.maxTotalActions} actions)"
                    break
                }

                if (step >= config.maxSteps) {
                    endReason = "Reached maximum step cap (${config.maxSteps} steps)"
                    break
                }

                if (action.delayAfterMs > 0L) {
                    val remainingCapMs = (deadlineMs - nowMs()).coerceAtLeast(0L)
                    if (remainingCapMs == 0L) {
                        endReason =
                            "Maximum session duration (${formatDurationCap(config.maxDurationMs)}) reached"
                        break
                    }
                    sleepFn(min(action.delayAfterMs, remainingCapMs))
                }
            }
        } catch (_: CancellationException) {
            wasCancelled = true
            endReason = "Stopped by user"
            if (sessionId != null) {
                logStore.recordStep(
                    ExploreLogEntry(
                        step = currentStep,
                        action = "user_stop",
                        reason = endReason,
                        timestamp = nowIso(),
                        status = "stopped"
                    )
                )
            }
        } catch (e: SessionDeadlineExceededException) {
            endReason = e.message ?: "Maximum session duration reached"
            isError = false
        } catch (e: DriveAuthException) {
            isError = true
            endReason = e.message ?: "Google Drive authentication failed"
            if (sessionId != null) {
                logStore.recordStep(
                    ExploreLogEntry(
                        step = currentStep,
                        action = "auth_error",
                        reason = endReason,
                        timestamp = nowIso(),
                        status = "error"
                    )
                )
            }
        } catch (e: Exception) {
            isError = true
            endReason = e.message ?: "Explore session failed unexpectedly"
            if (sessionId != null) {
                logStore.recordStep(
                    ExploreLogEntry(
                        step = currentStep,
                        action = "error",
                        reason = endReason,
                        timestamp = nowIso(),
                        status = "error"
                    )
                )
            }
        }

        return finishAndBuildResult(
            sessionId = sessionId,
            sessionFolderId = sessionFolderId,
            totalSteps = currentStep,
            totalExecutedActions = totalExecutedActions,
            endReason = endReason,
            isError = isError,
            wasCancelled = wasCancelled,
            onState = onState
        )
    }

    private suspend fun dispatchSingleAction(
        action: ExploreAction,
        screenW: Int,
        screenH: Int
    ): Result<Unit> = when (action.action) {
        ExploreActionType.TAP -> {
            val px = ExploreJsonCodec.normalizedToPixel(action.x!!, screenW)
            val py = ExploreJsonCodec.normalizedToPixel(action.y!!, screenH)
            device.performTap(px, py)
        }
        ExploreActionType.LONG_PRESS -> {
            val px = ExploreJsonCodec.normalizedToPixel(action.x!!, screenW)
            val py = ExploreJsonCodec.normalizedToPixel(action.y!!, screenH)
            device.performLongPress(px, py)
        }
        ExploreActionType.SWIPE -> {
            val px1 = ExploreJsonCodec.normalizedToPixel(action.x1!!, screenW)
            val py1 = ExploreJsonCodec.normalizedToPixel(action.y1!!, screenH)
            val px2 = ExploreJsonCodec.normalizedToPixel(action.x2!!, screenW)
            val py2 = ExploreJsonCodec.normalizedToPixel(action.y2!!, screenH)
            val durationMs = (action.durationMs ?: ExploreConstants.DEFAULT_SWIPE_DURATION_MS)
                .coerceIn(
                    ExploreConstants.MIN_SWIPE_DURATION_MS,
                    ExploreConstants.MAX_SWIPE_DURATION_MS
                )
            device.performSwipe(px1, py1, px2, py2, durationMs)
        }
        ExploreActionType.BACK -> device.performBack()
        ExploreActionType.GLOBAL -> device.performGlobalAction(action.globalAction!!)
        ExploreActionType.BATCH,
        ExploreActionType.DONE,
        ExploreActionType.STOP -> Result.failure(
            IllegalArgumentException("Cannot dispatch non-gesture action '${action.action.wireValue}'")
        )
    }

    private fun formatSingleActionFailureReason(
        action: ExploreAction,
        step: Int,
        errorMessage: String?
    ): String = when (action.action) {
        ExploreActionType.TAP -> "Tap failed at step $step: $errorMessage"
        ExploreActionType.LONG_PRESS -> "Long press failed at step $step: $errorMessage"
        ExploreActionType.SWIPE -> "Swipe failed at step $step: $errorMessage"
        ExploreActionType.BACK -> "Back action failed at step $step: $errorMessage"
        ExploreActionType.GLOBAL ->
            "Global action '${action.globalAction?.wireValue}' failed at step $step: $errorMessage"
        ExploreActionType.BATCH,
        ExploreActionType.DONE,
        ExploreActionType.STOP -> "Action '${action.action.wireValue}' failed at step $step: $errorMessage"
    }

    private suspend fun uploadVerificationScreenshot(
        sessionFolderId: String,
        sessionName: String,
        nextStep: Int,
        lastAction: String,
        timeoutMs: Long,
        onState: (ExploreState) -> Unit
    ) {
        withContext(NonCancellable) {
            withTimeoutOrNull(timeoutMs) {
                runCatching {
                    val screenshotFileName = ExploreJsonCodec.stepScreenshotFileName(nextStep)
                    val metaFileName = ExploreJsonCodec.stepMetadataFileName(nextStep)
                    val localPng = File(tempDir, screenshotFileName)
                    onState(
                        ExploreState.Running(
                            sessionId = sessionName,
                            step = nextStep,
                            phase = "Capturing verification screenshot",
                            lastAction = lastAction
                        )
                    )
                    val captured = device.captureScreenshot(localPng).getOrThrow()
                    try {
                        drive.uploadFile(
                            parentId = sessionFolderId,
                            fileName = screenshotFileName,
                            mimeType = "image/jpeg",
                            file = captured.file
                        )
                        val stepMeta = ExploreStepMetadata(
                            step = nextStep,
                            screenW = captured.width,
                            screenH = captured.height,
                            lastAction = lastAction,
                            timestamp = nowIso()
                        )
                        drive.uploadText(
                            parentId = sessionFolderId,
                            fileName = metaFileName,
                            mimeType = "application/json",
                            content = ExploreJsonCodec.serializeStepMetadata(stepMeta)
                        )
                    } finally {
                        localPng.delete()
                    }
                }
            }
        }
    }

    private suspend fun finishAndBuildResult(
        sessionId: String?,
        sessionFolderId: String?,
        totalSteps: Int,
        totalExecutedActions: Int,
        endReason: String,
        isError: Boolean,
        wasCancelled: Boolean,
        onState: (ExploreState) -> Unit
    ): ExploreSessionResult {
        var logUploaded = false
        withContext(NonCancellable) {
            if (sessionId != null) {
                logStore.finishSession(endedAtIso = nowIso(), reason = endReason)
                if (sessionFolderId != null) {
                    val uploadTimeoutMs = if (wasCancelled) CANCEL_UPLOAD_TIMEOUT_MS else 60_000L
                    logUploaded = withTimeoutOrNull(uploadTimeoutMs) {
                        runCatching {
                            drive.uploadText(
                                parentId = sessionFolderId,
                                fileName = ExploreConstants.EXPLORE_LOG_FILE_NAME,
                                mimeType = "application/json",
                                content = logStore.serializeCurrentLog()
                            )
                        }.isSuccess
                    } ?: false
                }
            }
            cleanupTempDir()
            onState(
                ExploreState.Ended(
                    sessionId = sessionId,
                    totalSteps = totalSteps,
                    reason = endReason,
                    isError = isError
                )
            )
        }
        return ExploreSessionResult(
            sessionId = sessionId,
            totalSteps = totalSteps,
            endReason = endReason,
            isError = isError,
            logUploaded = logUploaded,
            totalExecutedActions = totalExecutedActions
        )
    }

    private sealed interface PollOutcome {
        data class Received(val action: ExploreAction) : PollOutcome
        data class TimedOut(val reason: String) : PollOutcome
        data class DurationCapReached(val reason: String) : PollOutcome
        data class FatalError(val reason: String) : PollOutcome
    }

    private suspend fun pollForAction(
        sessionFolderId: String,
        sessionName: String,
        step: Int,
        actionFileName: String,
        lastAction: String,
        deadlineMs: Long,
        pollIntervalMs: Long,
        pollTimeoutMs: Long,
        onState: (ExploreState) -> Unit
    ): PollOutcome {
        val pollStartMs = nowMs()
        val pollDeadlineMs = pollStartMs + pollTimeoutMs
        var consecutiveErrors = 0
        var parseRetries = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val now = nowMs()
            if (now >= deadlineMs) {
                return PollOutcome.DurationCapReached(
                    "Maximum session duration reached while waiting for $actionFileName"
                )
            }
            if (now >= pollDeadlineMs) {
                val mins = (pollTimeoutMs / 60_000L).coerceAtLeast(1L)
                return PollOutcome.TimedOut(
                    "Poll timeout: no $actionFileName received within $mins minutes"
                )
            }

            onState(
                ExploreState.Running(
                    sessionId = sessionName,
                    step = step,
                    phase = "Waiting for $actionFileName",
                    lastAction = lastAction,
                    detail = if (consecutiveErrors > 0) "Drive error, retrying..." else null
                )
            )

            try {
                val actionFile = drive.findFileByName(sessionFolderId, actionFileName)
                if (actionFile != null) {
                    val rawJson = drive.downloadText(actionFile.id)
                    try {
                        val parsed = ExploreJsonCodec.parseAction(rawJson)
                        return PollOutcome.Received(parsed)
                    } catch (parseError: Exception) {
                        parseRetries++
                        if (parseRetries >= MAX_ACTION_PARSE_RETRIES) {
                            return PollOutcome.FatalError(
                                "Invalid $actionFileName: ${parseError.message}"
                            )
                        }
                        // File may still be syncing/flushing; wait briefly and re-read.
                        val waitMs = min(2_000L, (min(deadlineMs, pollDeadlineMs) - nowMs()).coerceAtLeast(0L))
                        if (waitMs > 0L) sleepFn(waitMs)
                        continue
                    }
                }
                consecutiveErrors = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveAuthException) {
                return PollOutcome.FatalError(e.message ?: "Google Drive auth error")
            } catch (e: DriveHttpException) {
                if (!e.isRetryable) {
                    return PollOutcome.FatalError(e.message ?: "Drive API HTTP ${e.statusCode}")
                }
                consecutiveErrors++
                val backoffMs = computeBackoffMs(pollIntervalMs, consecutiveErrors, e.retryAfterSeconds)
                onState(
                    ExploreState.Running(
                        sessionId = sessionName,
                        step = step,
                        phase = "Waiting for $actionFileName",
                        lastAction = lastAction,
                        detail = "Drive HTTP ${e.statusCode}, retrying in ${backoffMs / 1000}s"
                    )
                )
                val remaining = (min(deadlineMs, pollDeadlineMs) - nowMs()).coerceAtLeast(0L)
                if (remaining == 0L) continue
                sleepFn(min(backoffMs, remaining))
                continue
            } catch (e: IOException) {
                consecutiveErrors++
                val backoffMs = computeBackoffMs(pollIntervalMs, consecutiveErrors, null)
                onState(
                    ExploreState.Running(
                        sessionId = sessionName,
                        step = step,
                        phase = "Waiting for $actionFileName",
                        lastAction = lastAction,
                        detail = "Network error, retrying in ${backoffMs / 1000}s"
                    )
                )
                val remaining = (min(deadlineMs, pollDeadlineMs) - nowMs()).coerceAtLeast(0L)
                if (remaining == 0L) continue
                sleepFn(min(backoffMs, remaining))
                continue
            }

            val remaining = (min(deadlineMs, pollDeadlineMs) - nowMs()).coerceAtLeast(0L)
            if (remaining == 0L) continue
            sleepFn(min(pollIntervalMs, remaining))
        }
    }

    private suspend fun <T> runWithTransientRetry(
        deadlineMs: Long,
        maxWindowMs: Long,
        onRetry: (String) -> Unit,
        block: suspend () -> T
    ): T {
        val windowEndMs = min(deadlineMs, nowMs() + maxWindowMs)
        var attempt = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            if (nowMs() >= deadlineMs) {
                throw SessionDeadlineExceededException("Maximum session duration reached during Drive upload")
            }
            attempt++
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveAuthException) {
                throw e
            } catch (e: DriveHttpException) {
                if (!e.isRetryable || nowMs() >= windowEndMs) {
                    throw e
                }
                val waitMs = min(
                    computeBackoffMs(2_000L, attempt, e.retryAfterSeconds),
                    (windowEndMs - nowMs()).coerceAtLeast(0L)
                )
                if (waitMs <= 0L) throw e
                onRetry("Drive HTTP ${e.statusCode}, retrying in ${waitMs / 1000}s...")
                sleepFn(waitMs)
            } catch (e: IOException) {
                if (nowMs() >= windowEndMs) {
                    throw e
                }
                val waitMs = min(
                    computeBackoffMs(2_000L, attempt, null),
                    (windowEndMs - nowMs()).coerceAtLeast(0L)
                )
                if (waitMs <= 0L) throw e
                onRetry("Network error, retrying in ${waitMs / 1000}s...")
                sleepFn(waitMs)
            }
        }
    }

    private fun computeBackoffMs(baseMs: Long, attempt: Int, retryAfterSeconds: Long?): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return min(retryAfterSeconds * 1000L, MAX_TRANSIENT_BACKOFF_MS)
        }
        val shift = (attempt - 1).coerceIn(0, 6)
        return min(baseMs shl shift, MAX_TRANSIENT_BACKOFF_MS)
    }

    private fun formatDurationCap(ms: Long): String {
        val hours = ms / (60L * 60L * 1000L)
        return if (hours >= 1L) "${hours}h" else "${ms / 60_000L}m"
    }

    private fun cleanupTempDir() {
        runCatching {
            tempDir.listFiles()?.forEach { it.delete() }
        }
    }

    private class SessionDeadlineExceededException(message: String) : Exception(message)

    companion object {
        private const val MAX_TRANSIENT_BACKOFF_MS = 60_000L
        private const val MAX_ACTION_PARSE_RETRIES = 3
        private const val CANCEL_UPLOAD_TIMEOUT_MS = 15_000L
        private const val VERIFICATION_UPLOAD_TIMEOUT_MS = 30_000L
    }
}
