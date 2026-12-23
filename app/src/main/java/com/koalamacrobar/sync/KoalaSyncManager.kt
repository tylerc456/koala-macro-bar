package com.koalamacrobar.sync

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.os.Build
import com.koalamacrobar.BuildConfig
import com.koalamacrobar.explore.DriveAuthException
import com.koalamacrobar.explore.DriveAuthManager
import com.koalamacrobar.explore.DriveRetryPolicy
import com.koalamacrobar.explore.EmailWakePingPayload
import com.koalamacrobar.explore.ExplorePreferences
import com.koalamacrobar.explore.GoogleDriveBridgeClient
import com.koalamacrobar.explore.GoogleGmailWakePingClient
import com.koalamacrobar.explore.WakePingOutcome
import com.koalamacrobar.update.UpdateReleaseParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Process-wide shared entry point for Koala Sync operations (SAF grant inspection, write probe,
 * and Drive-to-Koala song sync).
 *
 * Used by both [com.koalamacrobar.MainActivity] and [com.koalamacrobar.overlay.FloatingOverlayService]
 * so the floating pill runs the exact same preflight gates, single-flight lock, sync engine,
 * persistence, and safety rules as the full-screen Koala Sync card.
 */
object KoalaSyncManager {

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val coordinator = KoalaSyncCoordinator(
        extractAuthRecoveryIntent = { cause ->
            (cause as? DriveAuthException)?.recoveryIntent
        }
    )

    val uiState: StateFlow<KoalaSyncUiState> = coordinator.uiState
    val outcomeEvents: SharedFlow<KoalaSyncOutcomeEvent> = coordinator.outcomeEvents

    val isBusy: Boolean
        get() = coordinator.isBusy

    val busyLabel: String?
        get() = coordinator.busyLabel

    fun readSnapshot(context: Context): KoalaSyncReadinessSnapshot {
        val appContext = context.applicationContext
        val syncPrefs = KoalaSyncPreferences(appContext)
        val explorePrefs = ExplorePreferences(appContext)
        val driveAuthManager = DriveAuthManager(appContext, explorePrefs)
        val grant = syncPrefs.loadGrant()
        val persisted = grant?.let { findPersistedPermission(appContext, Uri.parse(it.treeUri)) }
        val driveSignedIn = driveAuthManager.isSignedInWithRequiredScopes()
        val hasReadOnlyScope = explorePrefs.includeReadOnlyScope && driveAuthManager.hasReadOnlyScope()
        return KoalaSyncReadinessSnapshot(
            grant = grant,
            hasPersistedPermission = persisted != null,
            probeFolderKey = syncPrefs.probeFolderKey(),
            probeVerdict = syncPrefs.probeVerdict(),
            driveSignedIn = driveSignedIn,
            hasReadOnlyScope = hasReadOnlyScope
        )
    }

    fun evaluatePreflight(context: Context): KoalaSyncPreflightResult =
        KoalaSyncPreflight.evaluate(readSnapshot(context))

    fun startSongSync(context: Context): KoalaSyncStartResult {
        val appContext = context.applicationContext
        val syncPrefs = KoalaSyncPreferences(appContext)
        val explorePrefs = ExplorePreferences(appContext)
        val driveAuthManager = DriveAuthManager(appContext, explorePrefs)
        val driveClient = buildSyncDriveClient(driveAuthManager)

        return coordinator.startSongSync(
            scope = managerScope,
            snapshotProvider = { readSnapshot(appContext) },
            onLog = { line ->
                syncPrefs.appendLog(line)
            },
            onBlocked = { blocked ->
                when (blocked.reason) {
                    SyncBlockReason.PERMISSION_LOST,
                    SyncBlockReason.NOT_SIGNED_IN,
                    SyncBlockReason.MISSING_READONLY_SCOPE -> {
                        recordSyncFailure(syncPrefs, blocked.message)
                    }
                    else -> {
                        syncPrefs.appendLog("Sync blocked: ${blocked.message}")
                    }
                }
            },
            onSuccess = { report, formattedSummary ->
                syncPrefs.lastSyncAtMs = report.finishedAtMs
                syncPrefs.lastSyncSummary = formattedSummary
                val uploadedItems = report.uploadNamed(InstructionUploadOutcome.UPLOADED)
                if (uploadedItems.isNotEmpty() && explorePrefs.emailWakePingEnabled) {
                    val wakePingClient = GoogleGmailWakePingClient(
                        tokenProvider = driveAuthManager,
                        isEnabled = { explorePrefs.emailWakePingEnabled },
                        getRecipientEmail = { explorePrefs.wakePingRecipientEmail }
                    )
                    managerScope.launch(Dispatchers.IO) {
                        for (item in uploadedItems) {
                            val fileId = item.uploadedFileId ?: continue
                            val fileName = item.uploadedFileName ?: item.songName
                            val timestamp = item.uploadedAtIso
                                ?: KoalaInstructionsUploader.formatIsoUtc(report.finishedAtMs)
                            val outcome = wakePingClient.sendWakePing(
                                EmailWakePingPayload(
                                    driveFileId = fileId,
                                    driveFileName = fileName,
                                    timestampIso = timestamp,
                                    songName = item.songName
                                )
                            )
                            val logLine = when (outcome) {
                                is WakePingOutcome.Sent ->
                                    "Email wake ping sent to ${outcome.recipient} for ${item.songName}"
                                is WakePingOutcome.Skipped ->
                                    "Email wake ping skipped: ${outcome.reason}"
                                is WakePingOutcome.Failed ->
                                    "Email wake ping failed for ${item.songName} (upload still counts): ${outcome.message}"
                            }
                            explorePrefs.lastWakePingSummary = logLine
                            appendLog(appContext, logLine)
                        }
                    }
                }
            },
            onFailure = { errorMessage ->
                recordSyncFailure(syncPrefs, errorMessage)
            }
        ) { ready, progressLog ->
            val treeUri = Uri.parse(ready.grant.treeUri)
            val (report, fatalCause) = withContext(Dispatchers.IO) {
                val folder = SafKoalaSongsFolder(appContext, treeUri, ready.songsDocumentId)
                val source = DriveKoalaSongSource(
                    driveClient = driveClient,
                    folderId = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
                    tokenProvider = driveAuthManager
                )
                val instructionsTarget = DriveInstructionsUploadTarget(
                    driveClient = driveClient,
                    bridgeFolderId = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
                    inboxFolderName = KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME
                )
                val appVersion = UpdateReleaseParser.formatInstalledVersion(
                    versionName = BuildConfig.VERSION_NAME,
                    buildNumber = BuildConfig.BUILD_NUMBER,
                    commitSha = BuildConfig.COMMIT_SHA
                )
                val syncer = KoalaSongSyncer(
                    folder = folder,
                    source = source,
                    store = syncPrefs,
                    folderKey = ready.folderKey,
                    cacheDir = File(appContext.cacheDir, "koala_sync"),
                    instructionsTarget = instructionsTarget,
                    instructionStore = syncPrefs,
                    deviceName = buildDeviceLabel(),
                    appVersion = appVersion,
                    handoffStore = CurrentSongHandoffStore(File(appContext.cacheDir, "handoff")),
                    log = { line -> progressLog(line) }
                )
                syncer.run() to syncer.lastFatalCause
            }
            KoalaSongSyncRunOutput(
                report = report,
                fatalCause = fatalCause,
                readOnlyScopeEnabled = explorePrefs.includeReadOnlyScope && driveAuthManager.hasReadOnlyScope()
            )
        }
    }

    fun startGrantResolve(context: Context, treeUri: Uri, intentFlags: Int): Boolean {
        if (coordinator.isBusy) return false
        val appContext = context.applicationContext
        val syncPrefs = KoalaSyncPreferences(appContext)

        val previousGrant = syncPrefs.loadGrant()
        if (previousGrant != null && previousGrant.treeUri != treeUri.toString()) {
            releasePersistedPermission(appContext, Uri.parse(previousGrant.treeUri))
        }

        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        var permissionNote: String? = null
        try {
            appContext.contentResolver.takePersistableUriPermission(treeUri, rwFlags)
        } catch (rwError: SecurityException) {
            val offeredFlags = intentFlags and rwFlags
            val fallbackTaken = if (offeredFlags != 0) {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(treeUri, offeredFlags)
                }.isSuccess
            } else {
                false
            }
            permissionNote = if (fallbackTaken) {
                "Persistable read+write refused (${rwError.message ?: rwError::class.java.simpleName}); " +
                    "took offered flags only (0x${Integer.toHexString(offeredFlags)})."
            } else {
                "takePersistableUriPermission failed: ${describeThrowable(rwError)}"
            }
        } catch (t: Throwable) {
            permissionNote = "takePersistableUriPermission failed: ${describeThrowable(t)}"
        }

        appendLog(appContext, "Grant selected: inspecting $treeUri…")
        return coordinator.launchOperation(
            scope = managerScope,
            kind = KoalaSyncOperationKind.GRANT_RESOLVE,
            label = "Inspecting granted folder…",
            onError = { error ->
                appendLog(appContext, "Grant failed: ${describeThrowable(error)}")
            }
        ) {
            val resolved = withContext(Dispatchers.IO) {
                KoalaTreeResolver.resolve(appContext, treeUri)
            }
            val combinedDetail = listOfNotNull(
                permissionNote,
                resolved.detail?.takeIf { it.isNotBlank() }
            ).joinToString("\n").ifBlank { null }

            val grant = resolved.copy(detail = combinedDetail)
            syncPrefs.saveGrant(grant)

            val songsSummary = if (grant.songsDocumentId != null) {
                "songs found (id=${grant.songsDocumentId})"
            } else {
                "songs NOT found"
            }
            appendLog(
                appContext,
                "Granted '${grant.treeName ?: "<unnamed>"}' authority=${grant.authority ?: "<none>"}; $songsSummary"
            )
            if (permissionNote != null) {
                appendLog(appContext, "Grant note: $permissionNote")
            }
        }
    }

    fun startWriteProbe(context: Context): Boolean {
        if (coordinator.isBusy) return false
        val appContext = context.applicationContext
        val syncPrefs = KoalaSyncPreferences(appContext)
        val grant = syncPrefs.loadGrant()
        val songsId = grant?.songsDocumentId
        val folderKey = grant?.folderKey
        if (grant == null || songsId == null || folderKey == null) {
            coordinator.bumpLogVersion()
            return false
        }
        val treeUri = Uri.parse(grant.treeUri)
        if (findPersistedPermission(appContext, treeUri) == null) {
            appendLog(appContext, "Write probe skipped: persisted URI permission was lost.")
            return false
        }

        appendLog(
            appContext,
            "Write probe started in '${grant.songsName ?: KoalaSyncConstants.SONGS_FOLDER_NAME}' ($songsId)"
        )
        return coordinator.launchOperation(
            scope = managerScope,
            kind = KoalaSyncOperationKind.WRITE_PROBE,
            label = "Running write probe…",
            onError = { error ->
                appendLog(appContext, "Write probe failed: ${describeThrowable(error)}")
            }
        ) {
            val report = withContext(Dispatchers.IO) {
                val folder = SafKoalaSongsFolder(appContext, treeUri, songsId)
                KoalaWriteProbe(
                    folder = folder,
                    flagFormatter = SafKoalaSongsFolder::formatDocumentFlags
                ).run()
            }
            syncPrefs.saveProbe(folderKey, report, System.currentTimeMillis())
            appendLog(appContext, "Write probe verdict: ${report.verdict.name} — ${report.summary}")
            report.steps.filterNot { it.ok }.forEach { failed ->
                appendLog(appContext, "  FAIL ${failed.name}: ${failed.detail}")
            }
        }
    }

    fun writeHaloBackground(
        context: Context,
        onComplete: (HaloBgWriteResult) -> Unit = {}
    ): Boolean {
        if (coordinator.isBusy) return false
        val appContext = context.applicationContext
        val syncPrefs = KoalaSyncPreferences(appContext)
        val grant = syncPrefs.loadGrant()
        if (grant == null) {
            appendLog(appContext, "Halo bg skipped: grant the Koala folder first.")
            onComplete(HaloBgWriteResult.Failure("Grant the Koala folder first."))
            return false
        }
        val treeUri = Uri.parse(grant.treeUri)
        if (findPersistedPermission(appContext, treeUri) == null) {
            appendLog(appContext, "Halo bg skipped: persisted URI permission was lost.")
            onComplete(HaloBgWriteResult.Failure("Persisted Koala folder permission was lost. Re-grant first."))
            return false
        }

        return coordinator.launchOperation(
            scope = managerScope,
            kind = KoalaSyncOperationKind.HALO_BG_WRITE,
            label = "Writing Koala halo bg.png…",
            onError = { error ->
                val msg = describeThrowable(error)
                appendLog(appContext, "Halo bg failed: $msg")
                onComplete(HaloBgWriteResult.Failure(msg))
            }
        ) {
            val result = withContext(Dispatchers.IO) {
                val rootFolder = SafKoalaRootFolder(appContext, treeUri, grant.treeName)
                KoalaHaloBgWriter(
                    rootFolder = rootFolder,
                    pngBytesProvider = { KoalaHaloBgRenderer.renderPngBytes() },
                    log = { line -> syncPrefs.appendLog(line) }
                ).writeHaloBg()
            }
            onComplete(result)
        }
    }

    fun resetGrant(context: Context): Boolean {
        if (coordinator.isBusy) return false
        val appContext = context.applicationContext
        val syncPrefs = KoalaSyncPreferences(appContext)
        val existing = syncPrefs.loadGrant()
        if (existing != null) {
            releasePersistedPermission(appContext, Uri.parse(existing.treeUri))
        }
        syncPrefs.clearGrantAndState()
        appendLog(appContext, "Reset grant: released persisted URI permission and cleared stored state.")
        return true
    }

    fun clearLog(context: Context) {
        KoalaSyncPreferences(context.applicationContext).clearLog()
        coordinator.bumpLogVersion()
    }

    fun appendLog(context: Context, message: String) {
        KoalaSyncPreferences(context.applicationContext).appendLog(message)
        coordinator.bumpLogVersion()
    }

    fun findPersistedPermission(context: Context, uri: Uri): UriPermission? =
        context.applicationContext.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }

    private fun releasePersistedPermission(context: Context, uri: Uri) {
        val held = findPersistedPermission(context, uri)
        var flags = 0
        if (held != null) {
            if (held.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (held.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        if (flags == 0) {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        runCatching {
            context.applicationContext.contentResolver.releasePersistableUriPermission(uri, flags)
        }
    }

    private fun recordSyncFailure(syncPrefs: KoalaSyncPreferences, message: String) {
        val now = System.currentTimeMillis()
        syncPrefs.appendLog("Sync failed: $message")
        syncPrefs.lastSyncAtMs = now
        syncPrefs.lastSyncSummary =
            "Last sync: ${KoalaSyncFormatter.formatTimestamp(now)}\nSync failed: $message"
    }

    private fun buildDeviceLabel(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val release = Build.VERSION.RELEASE?.trim().orEmpty()
        val name = when {
            manufacturer.isNotEmpty() && model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isNotEmpty() && model.isNotEmpty() -> "$manufacturer $model"
            model.isNotEmpty() -> model
            else -> "Android"
        }
        return if (release.isNotEmpty()) "$name (Android $release)" else name
    }

    private fun buildSyncDriveClient(driveAuthManager: DriveAuthManager): GoogleDriveBridgeClient =
        GoogleDriveBridgeClient(
            tokenProvider = driveAuthManager,
            retryPolicy = DriveRetryPolicy(
                maxAttempts = 2,
                initialBackoffMs = 1_000L,
                maxBackoffMs = 2_000L,
                jitterRatio = 0.0
            ),
            httpClient = GoogleDriveBridgeClient.defaultHttpClient().newBuilder()
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        )
}
