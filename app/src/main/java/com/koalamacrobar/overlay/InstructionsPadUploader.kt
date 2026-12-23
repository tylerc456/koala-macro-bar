package com.koalamacrobar.overlay

import com.koalamacrobar.explore.DriveAuthException
import com.koalamacrobar.explore.VoiceAskConstants
import com.koalamacrobar.explore.VoiceAskRecording
import com.koalamacrobar.explore.VoiceAskUploadOutcome
import com.koalamacrobar.explore.DriveFolder
import com.koalamacrobar.explore.VoiceAskUploader
import com.koalamacrobar.relay.RelayBundleUploader
import com.koalamacrobar.relay.RelayClient
import com.koalamacrobar.sync.HandoffCapture
import com.koalamacrobar.sync.InstructionsUploadTarget
import com.koalamacrobar.sync.KoalaInstructionsUploader
import com.koalamacrobar.sync.KoalaSongSyncer
import com.koalamacrobar.sync.KoalaSyncConstants
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File

/** Abstraction over uploading a floating-pad voice recording to Drive (unit-testable). */
interface InstructionsPadAudioUploader {
    suspend fun upload(
        recording: VoiceAskRecording,
        bridgeFolderId: String?,
        initialState: InstructionsPadUploadState = InstructionsPadUploadState(),
        onBeforeScreenshot: (suspend () -> Unit)? = null,
        onAfterScreenshot: (suspend () -> Unit)? = null,
        onPhase: (String) -> Unit = {}
    ): InstructionsPadUploadOutcome

    suspend fun uploadLayoutCleanup(
        initialState: InstructionsPadUploadState = InstructionsPadUploadState(),
        onPhase: (String) -> Unit = {}
    ): LayoutCleanupUploadOutcome = LayoutCleanupUploadOutcome.Failure(
        message = "Layout cleanup upload is not supported by this uploader.",
        retryState = initialState
    )

    suspend fun uploadTextInstruction(
        text: String,
        initialState: InstructionsPadUploadState = InstructionsPadUploadState(),
        onPhase: (String) -> Unit = {}
    ): LayoutCleanupUploadOutcome = LayoutCleanupUploadOutcome.Failure(
        message = "Text instruction upload is not supported by this uploader.",
        retryState = initialState
    )
}

/**
 * Uploads a recording captured on the floating INSTRUCTIONS pad to BOTH:
 * 1. `Agent Bridge/explore/<yyyy-MM-dd-HHmm>/` via existing [VoiceAskUploader]
 *    (`prompt.m4a`, `ask.json`, and best-effort `step-001.jpg` / `step-001.json`), AND
 * 2. `Agent Bridge/instructions-inbox/` via [InstructionsUploadTarget]
 *    (`instructions-pad-<yyyyMMdd-HHmmss>.m4a` + matching `.json` metadata) so Mark sees the
 *    instruction whether polling Explore sessions or watching `instructions-inbox`.
 *
 * Guarantees:
 * - Never deletes [VoiceAskRecording.audioFile] until BOTH destinations confirm.
 * - Preserves partial progress in [InstructionsPadUploadState] so retries never duplicate
 *   Explore sessions or already-uploaded inbox files.
 */
class InstructionsPadUploader(
    private val voiceAskUploader: VoiceAskUploader,
    private val inboxTarget: InstructionsUploadTarget?,
    private val tempDir: File,
    private val deviceName: String = "Android",
    private val appVersion: String = "",
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Captures Tyler's current Koala song for handoff; null disables / no song found. */
    private val captureCurrentSong: (suspend () -> HandoffCapture?)? = null,
    /**
     * Relay-first transport. Provider returns a client only when the relay toggle is on
     * and URL/token are usable; null keeps the Drive flow unchanged. Any relay failure
     * falls back to the Drive upload below.
     */
    private val relayUploaderProvider: (() -> RelayBundleUploader?)? = null
) : InstructionsPadAudioUploader {

    override suspend fun upload(
        recording: VoiceAskRecording,
        bridgeFolderId: String?,
        initialState: InstructionsPadUploadState,
        onBeforeScreenshot: (suspend () -> Unit)?,
        onAfterScreenshot: (suspend () -> Unit)?,
        onPhase: (String) -> Unit
    ): InstructionsPadUploadOutcome {
        if (!recording.audioFile.exists() || recording.audioFile.length() <= 0L) {
            return InstructionsPadUploadOutcome.Failure(
                message = "Recorded audio file is missing or empty.",
                retryState = initialState
            )
        }

        var state = initialState
        tempDir.mkdirs()

        // Relay-first: when enabled, ship one zip bundle (audio + metadata + handoff
        // song) to the Cloudflare relay and skip Drive entirely. Failure falls through
        // to the Drive flow below with the local audio untouched.
        val relay = relayUploaderProvider?.invoke()
        if (relay != null && state.voiceAskResult == null) {
            val relayOutcome = runCatching {
                uploadViaRelay(relay, recording, state, onPhase)
            }
            relayOutcome.getOrNull()?.let { return it }
            relayOutcome.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
                onPhase("Relay failed (${err.message ?: err.javaClass.simpleName}); using Drive…")
            }
        }

        // 1. Upload Explore session bundle (`prompt.m4a`, `ask.json`, `step-001.{jpg,json}`) using
        //    a working copy so VoiceAskUploader's cleanup never deletes the original recording
        //    before the instructions-inbox copy is confirmed.
        val voiceResult = state.voiceAskResult ?: run {
            val workingAudioCopy = File(tempDir, "pad-voice-ask-copy-${nowMs()}.m4a")
            try {
                recording.audioFile.copyTo(workingAudioCopy, overwrite = true)
                val copyRecording = recording.copy(audioFile = workingAudioCopy)
                when (
                    val outcome = voiceAskUploader.upload(
                        recording = copyRecording,
                        bridgeFolderId = bridgeFolderId,
                        initialState = state.voiceAskRetryState,
                        onBeforeScreenshot = onBeforeScreenshot,
                        onAfterScreenshot = onAfterScreenshot,
                        onPhase = onPhase
                    )
                ) {
                    is VoiceAskUploadOutcome.Success -> {
                        state = state.copy(
                            voiceAskResult = outcome.result,
                            voiceAskRetryState = state.voiceAskRetryState.copy(
                                sessionFolder = outcome.result.sessionFolder,
                                audioUploaded = true,
                                askJsonUploaded = true
                            )
                        )
                        outcome.result
                    }
                    is VoiceAskUploadOutcome.Failure -> {
                        return InstructionsPadUploadOutcome.Failure(
                            message = outcome.message,
                            retryState = state.copy(voiceAskRetryState = outcome.retryState),
                            isAuthError = outcome.isAuthError
                        )
                    }
                }
            } finally {
                runCatching { workingAudioCopy.delete() }
            }
        }

        // 2. Upload copy + metadata JSON to `Agent Bridge/instructions-inbox/`.
        var uploadedAtIso = KoalaInstructionsUploader.formatIsoUtc(nowMs())
        val target = inboxTarget
        if (target != null) {
            try {
                val inboxFolderId = state.inboxFolderId ?: run {
                    onPhase("Resolving ${KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME}…")
                    target.resolveInboxFolderId().also { id ->
                        state = state.copy(inboxFolderId = id)
                    }
                }

                val uploadEpochMs = nowMs()
                uploadedAtIso = KoalaInstructionsUploader.formatIsoUtc(uploadEpochMs)
                val baseName = state.inboxBaseName ?: run {
                    val stamp = KoalaInstructionsUploader.formatFileTimestamp(uploadEpochMs)
                    "${InstructionsPadConstants.PAD_INBOX_FILE_PREFIX}$stamp".also { name ->
                        state = state.copy(inboxBaseName = name)
                    }
                }
                val audioFileName = state.inboxAudioFileName ?: "$baseName.m4a".also {
                    state = state.copy(inboxAudioFileName = it)
                }
                val metadataFileName = "$baseName.json"

                if (!state.inboxAudioUploaded) {
                    onPhase("Uploading $audioFileName…")
                    val audioFileId = target.uploadFile(
                        parentId = inboxFolderId,
                        fileName = audioFileName,
                        mimeType = VoiceAskConstants.PROMPT_AUDIO_MIME_TYPE,
                        file = recording.audioFile
                    )
                    state = state.copy(
                        inboxAudioUploaded = true,
                        inboxAudioFileId = audioFileId
                    )
                }

                // Current-song handoff: upload the song Tyler is working on so Mark edits
                // that exact song and publishes it back under the same name.
                var handoff: HandoffCapture? = null
                if (captureCurrentSong != null && !state.handoffSongUploaded) {
                    onPhase("Capturing current song…")
                    handoff = runCatching { captureCurrentSong!!.invoke() }.getOrNull()
                    if (handoff != null) {
                        val songFileName = "handoff-$baseName-${handoff.record.songName}"
                        onPhase("Uploading ${handoff.record.songName}…")
                        target.uploadFile(
                            parentId = inboxFolderId,
                            fileName = songFileName,
                            mimeType = "application/octet-stream",
                            file = handoff.baseFile
                        )
                        state = state.copy(
                            handoffSongName = handoff.record.songName,
                            handoffSongFileName = songFileName,
                            handoffSongUploaded = true
                        )
                    }
                }

                if (!state.inboxMetadataUploaded) {
                    onPhase("Uploading $metadataFileName…")
                    val audioSize = recording.audioFile.length()
                    val audioMd5 = KoalaSongSyncer.md5Hex(recording.audioFile)
                    val metadataJson = serializeInboxMetadata(
                        audioFileName = audioFileName,
                        audioSize = audioSize,
                        audioMd5 = audioMd5,
                        durationMs = recording.durationMs,
                        createdAtIso = recording.createdAtIso,
                        uploadedAtIso = uploadedAtIso,
                        exploreSessionId = voiceResult.sessionFolder.name,
                        device = deviceName,
                        appVersion = appVersion,
                        handoffSongName = state.handoffSongName,
                        handoffSongFile = state.handoffSongFileName
                    )
                    target.uploadText(
                        parentId = inboxFolderId,
                        fileName = metadataFileName,
                        mimeType = KoalaSyncConstants.JSON_MIME_TYPE,
                        content = metadataJson
                    )
                    state = state.copy(inboxMetadataUploaded = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveAuthException) {
                return InstructionsPadUploadOutcome.Failure(
                    message = e.message
                        ?: "Google Drive sign-in expired while uploading to instructions-inbox. Re-authenticate and retry.",
                    retryState = state,
                    isAuthError = true
                )
            } catch (t: Throwable) {
                val diagnosed = KoalaInstructionsUploader.diagnoseUploadError(t)
                return InstructionsPadUploadOutcome.Failure(
                    message = "Instructions inbox upload failed: $diagnosed (Audio saved locally)",
                    retryState = state,
                    isAuthError = false
                )
            }
        }

        // All uploads confirmed — safe to delete local audio file now.
        runCatching { recording.audioFile.delete() }

        return InstructionsPadUploadOutcome.Success(
            InstructionsPadUploadResult(
                voiceAskResult = voiceResult,
                inboxAudioFileName = state.inboxAudioFileName,
                inboxAudioFileId = state.inboxAudioFileId,
                uploadedAtIso = uploadedAtIso
            )
        )
    }

    private suspend fun uploadViaRelay(
        relay: RelayBundleUploader,
        recording: VoiceAskRecording,
        initialState: InstructionsPadUploadState,
        onPhase: (String) -> Unit
    ): InstructionsPadUploadOutcome {
        var state = initialState
        val uploadEpochMs = nowMs()
        val uploadedAtIso = KoalaInstructionsUploader.formatIsoUtc(uploadEpochMs)
        val baseName = state.inboxBaseName
            ?: "${InstructionsPadConstants.PAD_INBOX_FILE_PREFIX}" +
                KoalaInstructionsUploader.formatFileTimestamp(uploadEpochMs)
        val audioFileName = state.inboxAudioFileName ?: "$baseName.m4a"
        state = state.copy(inboxBaseName = baseName, inboxAudioFileName = audioFileName)

        var handoff: HandoffCapture? = null
        if (captureCurrentSong != null && !state.handoffSongUploaded) {
            onPhase("Capturing current song…")
            handoff = runCatching { captureCurrentSong!!.invoke() }.getOrNull()
            if (handoff != null) {
                state = state.copy(
                    handoffSongName = handoff.record.songName,
                    handoffSongFileName = "handoff-$baseName-${handoff.record.songName}",
                    handoffSongUploaded = true
                )
            }
        }

        val metadataJson = serializeInboxMetadata(
            audioFileName = audioFileName,
            audioSize = recording.audioFile.length(),
            audioMd5 = KoalaSongSyncer.md5Hex(recording.audioFile),
            durationMs = recording.durationMs,
            createdAtIso = recording.createdAtIso,
            uploadedAtIso = uploadedAtIso,
            exploreSessionId = "relay",
            device = deviceName,
            appVersion = appVersion,
            handoffSongName = state.handoffSongName,
            handoffSongFile = state.handoffSongFileName
        )
        val bundleFile = File(tempDir, "$baseName-relay.zip")
        try {
            onPhase("Uploading via relay…")
            RelayClient.buildBundleZip(
                outFile = bundleFile,
                audioFile = recording.audioFile,
                audioEntryName = audioFileName,
                metadataJson = metadataJson,
                handoffSongFile = handoff?.baseFile,
                handoffEntryName = state.handoffSongFileName
            )
            val uploaded = relay.uploadBundle(bundleFile, metadataJson)
            state = state.copy(relayBundleId = uploaded.bundleId)
            runCatching { recording.audioFile.delete() }
            return InstructionsPadUploadOutcome.Success(
                InstructionsPadUploadResult(
                    voiceAskResult = com.koalamacrobar.explore.VoiceAskUploadResult(
                        sessionFolder = DriveFolder(uploaded.bundleId, "relay-${uploaded.bundleId.take(8)}"),
                        screenshotUploaded = false,
                        screenWidth = null,
                        screenHeight = null,
                        audioFileId = null
                    ),
                    inboxAudioFileName = audioFileName,
                    inboxAudioFileId = null,
                    uploadedAtIso = uploadedAtIso,
                    relayBundleId = uploaded.bundleId
                )
            )
        } finally {
            runCatching { bundleFile.delete() }
        }
    }

    /**
     * Metadata-only handoff (layout cleanup / text instruction): capture current
     * song, ship it plus metadata JSON relay-first with Drive instructions-inbox
     * fallback. No audio, no Explore session, no microphone.
     */
    override suspend fun uploadLayoutCleanup(
        initialState: InstructionsPadUploadState,
        onPhase: (String) -> Unit
    ): LayoutCleanupUploadOutcome = uploadMetadataInstruction(
        instructionType = INSTRUCTION_TYPE_LAYOUT_CLEANUP,
        instructionText = null,
        basePrefix = "layout-cleanup-",
        label = "Layout cleanup",
        initialState = initialState,
        onPhase = onPhase
    )

    override suspend fun uploadTextInstruction(
        text: String,
        initialState: InstructionsPadUploadState,
        onPhase: (String) -> Unit
    ): LayoutCleanupUploadOutcome {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return LayoutCleanupUploadOutcome.Failure(
                message = "Text instruction is empty.",
                retryState = initialState
            )
        }
        return uploadMetadataInstruction(
            instructionType = INSTRUCTION_TYPE_TEXT,
            instructionText = trimmed,
            basePrefix = "text-instruction-",
            label = "Text instruction",
            initialState = initialState,
            onPhase = onPhase
        )
    }

    private suspend fun uploadMetadataInstruction(
        instructionType: String,
        instructionText: String?,
        basePrefix: String,
        label: String,
        initialState: InstructionsPadUploadState,
        onPhase: (String) -> Unit
    ): LayoutCleanupUploadOutcome {
        var state = initialState
        val uploadEpochMs = nowMs()
        val uploadedAtIso = KoalaInstructionsUploader.formatIsoUtc(uploadEpochMs)
        val baseName = state.inboxBaseName ?: run {
            val stamp = KoalaInstructionsUploader.formatFileTimestamp(uploadEpochMs)
            "$basePrefix$stamp".also { state = state.copy(inboxBaseName = it) }
        }
        val metadataFileName = "$baseName.json"

        // Capture once; reused for relay bundle and (on relay failure) Drive upload.
        var handoff: HandoffCapture? = null
        if (!state.handoffSongUploaded) {
            onPhase("Capturing current song…")
            val captureFn = captureCurrentSong ?: return LayoutCleanupUploadOutcome.Failure(
                message = "$label failed at capture: current-song capture is unavailable. Save the song in Koala and retry.",
                retryState = state
            )
            handoff = runCatching { captureFn.invoke() }.getOrNull()
                ?: return LayoutCleanupUploadOutcome.Failure(
                    message = "$label failed at capture: no current Koala song found. Save the song in Koala and retry.",
                    retryState = state
                )
            state = state.copy(
                handoffSongName = handoff.record.songName,
                handoffSongFileName = "handoff-$baseName-${handoff.record.songName}"
            )
        }
        val metadataJson = serializeMetadataInstruction(
            instructionType = instructionType,
            instructionText = instructionText,
            createdAtIso = uploadedAtIso,
            uploadedAtIso = uploadedAtIso,
            device = deviceName,
            appVersion = appVersion,
            handoffSongName = state.handoffSongName.orEmpty(),
            handoffSongFile = state.handoffSongFileName.orEmpty()
        )

        // Relay-first when enabled; any failure falls through to Drive.
        val relay = relayUploaderProvider?.invoke()
        if (relay != null && state.relayBundleId == null && !state.inboxMetadataUploaded) {
            val relayOutcome = runCatching {
                val bundleFile = File(tempDir.apply { mkdirs() }, "$baseName-relay.zip")
                try {
                    onPhase("Uploading via relay…")
                    RelayClient.buildBundleZip(
                        outFile = bundleFile,
                        metadataJson = metadataJson,
                        handoffSongFile = handoff?.baseFile,
                        handoffEntryName = state.handoffSongFileName
                    )
                    relay.uploadBundle(bundleFile, metadataJson)
                } finally {
                    runCatching { bundleFile.delete() }
                }
            }
            relayOutcome.getOrNull()?.let { uploaded ->
                return LayoutCleanupUploadOutcome.Success(
                    LayoutCleanupUploadResult(
                        metadataFileName = metadataFileName,
                        metadataFileId = "",
                        handoffSongName = state.handoffSongName.orEmpty(),
                        handoffSongFileName = state.handoffSongFileName.orEmpty(),
                        uploadedAtIso = uploadedAtIso,
                        relayBundleId = uploaded.bundleId
                    )
                )
            }
            relayOutcome.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
                onPhase("Relay failed (${err.message ?: err.javaClass.simpleName}); using Drive…")
            }
        }

        val target = inboxTarget ?: return LayoutCleanupUploadOutcome.Failure(
            message = "$label failed at upload setup: instructions-inbox is not configured.",
            retryState = state
        )
        return try {
            val inboxFolderId = state.inboxFolderId ?: run {
                onPhase("Resolving ${KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME}…")
                target.resolveInboxFolderId().also { state = state.copy(inboxFolderId = it) }
            }
            if (!state.handoffSongUploaded) {
                val song = handoff ?: return LayoutCleanupUploadOutcome.Failure(
                    message = "$label failed at capture: no current Koala song found. Save the song in Koala and retry.",
                    retryState = state
                )
                onPhase("Uploading ${song.record.songName}…")
                target.uploadFile(
                    parentId = inboxFolderId,
                    fileName = state.handoffSongFileName.orEmpty(),
                    mimeType = "application/octet-stream",
                    file = song.baseFile
                )
                state = state.copy(handoffSongUploaded = true)
            }
            var metadataFileId = state.inboxAudioFileId
            if (!state.inboxMetadataUploaded) {
                onPhase("Uploading $metadataFileName…")
                metadataFileId = target.uploadText(
                    parentId = inboxFolderId,
                    fileName = metadataFileName,
                    mimeType = KoalaSyncConstants.JSON_MIME_TYPE,
                    content = metadataJson
                )
                state = state.copy(inboxMetadataUploaded = true, inboxAudioFileId = metadataFileId)
            }
            LayoutCleanupUploadOutcome.Success(
                LayoutCleanupUploadResult(
                    metadataFileName = metadataFileName,
                    metadataFileId = metadataFileId.orEmpty(),
                    handoffSongName = state.handoffSongName.orEmpty(),
                    handoffSongFileName = state.handoffSongFileName.orEmpty(),
                    uploadedAtIso = uploadedAtIso
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveAuthException) {
            LayoutCleanupUploadOutcome.Failure(
                message = "$label failed at upload: " +
                    (e.message ?: "Google Drive sign-in expired. Re-authenticate and retry."),
                retryState = state,
                isAuthError = true
            )
        } catch (t: Throwable) {
            LayoutCleanupUploadOutcome.Failure(
                message = "$label failed at upload: ${KoalaInstructionsUploader.diagnoseUploadError(t)}",
                retryState = state
            )
        }
    }

    companion object {
        const val INSTRUCTION_TYPE_LAYOUT_CLEANUP = "layout_cleanup"
        const val INSTRUCTION_TYPE_TEXT = "text"

        fun serializeLayoutCleanupMetadata(
            createdAtIso: String,
            uploadedAtIso: String,
            device: String,
            appVersion: String,
            handoffSongName: String,
            handoffSongFile: String
        ): String = serializeMetadataInstruction(
            instructionType = INSTRUCTION_TYPE_LAYOUT_CLEANUP,
            instructionText = null,
            createdAtIso = createdAtIso,
            uploadedAtIso = uploadedAtIso,
            device = device,
            appVersion = appVersion,
            handoffSongName = handoffSongName,
            handoffSongFile = handoffSongFile
        )

        fun serializeTextInstructionMetadata(
            instructionText: String,
            createdAtIso: String,
            uploadedAtIso: String,
            device: String,
            appVersion: String,
            handoffSongName: String,
            handoffSongFile: String
        ): String = serializeMetadataInstruction(
            instructionType = INSTRUCTION_TYPE_TEXT,
            instructionText = instructionText,
            createdAtIso = createdAtIso,
            uploadedAtIso = uploadedAtIso,
            device = device,
            appVersion = appVersion,
            handoffSongName = handoffSongName,
            handoffSongFile = handoffSongFile
        )

        fun serializeMetadataInstruction(
            instructionType: String,
            instructionText: String?,
            createdAtIso: String,
            uploadedAtIso: String,
            device: String,
            appVersion: String,
            handoffSongName: String,
            handoffSongFile: String
        ): String = JSONObject().apply {
            put("source", "instructions_pad")
            put("instruction_type", instructionType)
            if (!instructionText.isNullOrBlank()) put("instruction_text", instructionText)
            put("upload_kind", "metadata")
            put("pad_label", KoalaSyncConstants.INSTRUCTIONS_PAD_LABEL)
            put("pad_index", KoalaSyncConstants.INSTRUCTIONS_FALLBACK_PAD_INDEX)
            put("created_at", createdAtIso)
            put("uploaded_at", uploadedAtIso)
            put("device", device)
            if (appVersion.isNotBlank()) put("app_version", appVersion)
            put("handoff_song_name", handoffSongName)
            put("publish_back_as", handoffSongName)
            put("handoff_song_file", handoffSongFile)
        }.toString(2) + "\n"

        fun serializeInboxMetadata(
            audioFileName: String,
            audioSize: Long,
            audioMd5: String,
            durationMs: Long,
            createdAtIso: String,
            uploadedAtIso: String,
            exploreSessionId: String,
            device: String,
            appVersion: String,
            handoffSongName: String? = null,
            handoffSongFile: String? = null
        ): String = JSONObject().apply {
            put("source", "instructions_pad")
            put("instruction_type", "voice")
            put("upload_kind", "m4a")
            put("audio_file", audioFileName)
            put("pad_label", KoalaSyncConstants.INSTRUCTIONS_PAD_LABEL)
            put("pad_index", KoalaSyncConstants.INSTRUCTIONS_FALLBACK_PAD_INDEX)
            put("audio_size", audioSize)
            put("audio_md5", audioMd5)
            put("duration_ms", durationMs.coerceAtLeast(0L))
            put("created_at", createdAtIso)
            put("uploaded_at", uploadedAtIso)
            put("explore_session", exploreSessionId)
            put("device", device)
            if (appVersion.isNotBlank()) put("app_version", appVersion)
            if (!handoffSongName.isNullOrBlank()) {
                put("handoff_song_name", handoffSongName)
                put("publish_back_as", handoffSongName)
            }
            if (!handoffSongFile.isNullOrBlank()) put("handoff_song_file", handoffSongFile)
        }.toString(2) + "\n"
    }
}
