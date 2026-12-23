package com.koalamacrobar.explore

import com.koalamacrobar.service.CapturedScreenshot
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Coordinates creating an Explore-style Drive session folder (`yyyy-MM-dd-HHmm`),
 * optionally capturing an unobstructed initial screenshot (`step-001.jpg`) without
 * foregrounding any activity, and uploading `prompt.m4a`, `ask.json`, and `step-001.{jpg,json}`.
 *
 * Guarantees:
 * - Never deletes [VoiceAskRecording.audioFile] until Drive upload confirms.
 * - Preserves partial progress in [VoiceAskUploadState] so retries never create duplicate
 *   folders or re-upload already confirmed files.
 * - Treats screenshot capture as best-effort so a missing Accessibility connection never
 *   drops a recorded voice prompt.
 */
class VoiceAskUploader(
    private val drive: ExploreDriveGateway,
    private val screenshotCapture: (suspend (File) -> Result<CapturedScreenshot>)?,
    private val tempDir: File,
    private val appVersion: String,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val nowIso: () -> String = { Instant.ofEpochMilli(nowMs()).toString() },
    private val sessionFolderNameFormatter: (Long) -> String = { epochMs ->
        DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm", Locale.US)
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(epochMs))
    }
) {

    suspend fun upload(
        recording: VoiceAskRecording,
        bridgeFolderId: String?,
        initialState: VoiceAskUploadState = VoiceAskUploadState(),
        onBeforeScreenshot: (suspend () -> Unit)? = null,
        onAfterScreenshot: (suspend () -> Unit)? = null,
        onPhase: (String) -> Unit = {}
    ): VoiceAskUploadOutcome {
        if (!recording.audioFile.exists() || recording.audioFile.length() <= 0L) {
            return VoiceAskUploadOutcome.Failure(
                message = "Recorded audio file is missing or empty.",
                retryState = initialState
            )
        }

        var state = initialState
        tempDir.mkdirs()

        // Capture initial screenshot first (right when user hits Send) so Mark sees the exact
        // Koala state the user was looking at while speaking. Best-effort: never fails voice ask.
        if (!state.screenshotAttempted && screenshotCapture != null) {
            onPhase("Capturing current screen...")
            val localShot = File(tempDir, ExploreJsonCodec.stepScreenshotFileName(1))
            val captureResult = try {
                onBeforeScreenshot?.invoke()
                screenshotCapture.invoke(localShot)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                onAfterScreenshot?.invoke()
            }

            val captured = captureResult.getOrNull()
            state = if (captured != null && captured.file.exists() && captured.file.length() > 0L) {
                state.copy(
                    capturedScreen = VoiceAskCapturedScreen(
                        file = captured.file,
                        width = captured.width,
                        height = captured.height
                    ),
                    screenshotAttempted = true
                )
            } else {
                runCatching { localShot.delete() }
                state.copy(screenshotAttempted = true)
            }
        }

        try {
            // 1. Resolve explore folder & create unique yyyy-MM-dd-HHmm session folder once.
            val sessionFolder = state.sessionFolder ?: run {
                onPhase("Creating Drive session folder...")
                val exploreFolderId = if (!bridgeFolderId.isNullOrBlank()) {
                    drive.findOrCreateFolder(
                        name = ExploreConstants.EXPLORE_SUBFOLDER_NAME,
                        parentId = bridgeFolderId
                    ).id
                } else {
                    VoiceAskConstants.DEFAULT_EXPLORE_FOLDER_ID
                }
                val baseName = sessionFolderNameFormatter(nowMs())
                val created = drive.createUniqueSessionFolder(
                    exploreFolderId = exploreFolderId,
                    baseName = baseName
                )
                state = state.copy(sessionFolder = created)
                created
            }

            // 2. Upload prompt.m4a first so audio is always present before ask.json / step-001.json.
            if (!state.audioUploaded) {
                onPhase("Uploading ${VoiceAskConstants.PROMPT_AUDIO_FILE_NAME}...")
                val uploadedAudioId = drive.uploadFile(
                    parentId = sessionFolder.id,
                    fileName = VoiceAskConstants.PROMPT_AUDIO_FILE_NAME,
                    mimeType = VoiceAskConstants.PROMPT_AUDIO_MIME_TYPE,
                    file = recording.audioFile
                )
                state = state.copy(audioUploaded = true, audioFileId = uploadedAudioId)
            }

            // 3. Upload ask.json metadata.
            if (!state.askJsonUploaded) {
                onPhase("Uploading ${VoiceAskConstants.ASK_METADATA_FILE_NAME}...")
                val askJson = VoiceAskJsonCodec.serializeAskMetadata(
                    VoiceAskMetadata(
                        type = VoiceAskConstants.ASK_TYPE_VOICE,
                        createdAt = recording.createdAtIso,
                        durationMs = recording.durationMs,
                        appVersion = appVersion
                    )
                )
                drive.uploadText(
                    parentId = sessionFolder.id,
                    fileName = VoiceAskConstants.ASK_METADATA_FILE_NAME,
                    mimeType = "application/json",
                    content = askJson
                )
                state = state.copy(askJsonUploaded = true)
            }

            // 4. Upload initial step-001.jpg + step-001.json if screenshot was captured.
            val capturedScreen = state.capturedScreen
            val hasValidScreen = capturedScreen != null &&
                capturedScreen.file.exists() &&
                capturedScreen.file.length() > 0L

            if (hasValidScreen && capturedScreen != null) {
                if (!state.screenshotUploaded) {
                    val shotName = ExploreJsonCodec.stepScreenshotFileName(1)
                    onPhase("Uploading $shotName...")
                    drive.uploadFile(
                        parentId = sessionFolder.id,
                        fileName = shotName,
                        mimeType = "image/jpeg",
                        file = capturedScreen.file
                    )
                    state = state.copy(screenshotUploaded = true)
                }

                if (!state.stepMetaUploaded) {
                    val metaName = ExploreJsonCodec.stepMetadataFileName(1)
                    onPhase("Uploading $metaName...")
                    val stepMeta = ExploreStepMetadata(
                        step = 1,
                        screenW = capturedScreen.width,
                        screenH = capturedScreen.height,
                        lastAction = VoiceAskConstants.ASK_TYPE_VOICE,
                        timestamp = nowIso()
                    )
                    drive.uploadText(
                        parentId = sessionFolder.id,
                        fileName = metaName,
                        mimeType = "application/json",
                        content = ExploreJsonCodec.serializeStepMetadata(stepMeta)
                    )
                    state = state.copy(stepMetaUploaded = true)
                }
            }

            // Confirmed uploaded — clean up local audio and temporary screenshot.
            runCatching { recording.audioFile.delete() }
            state.capturedScreen?.file?.let { shotFile ->
                runCatching { shotFile.delete() }
            }

            return VoiceAskUploadOutcome.Success(
                VoiceAskUploadResult(
                    sessionFolder = sessionFolder,
                    screenshotUploaded = state.screenshotUploaded && state.stepMetaUploaded,
                    screenWidth = if (state.screenshotUploaded && state.stepMetaUploaded) {
                        capturedScreen?.width
                    } else {
                        null
                    },
                    screenHeight = if (state.screenshotUploaded && state.stepMetaUploaded) {
                        capturedScreen?.height
                    } else {
                        null
                    },
                    audioFileId = state.audioFileId
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveAuthException) {
            return VoiceAskUploadOutcome.Failure(
                message = e.message ?: "Google Drive sign-in expired. Re-authenticate in dashboard and retry.",
                retryState = state,
                isAuthError = true
            )
        } catch (e: Exception) {
            return VoiceAskUploadOutcome.Failure(
                message = e.message ?: "Upload failed (${e.javaClass.simpleName}). Audio kept locally.",
                retryState = state,
                isAuthError = false
            )
        }
    }
}
