package com.koalamacrobar.sync

import com.koalamacrobar.explore.DriveTokenProvider
import com.koalamacrobar.explore.GoogleDriveBridgeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [KoalaSongSource] backed by Macro Bar's existing [GoogleDriveBridgeClient] and OAuth session.
 * Lists `.koala` files directly inside the configured Agent Bridge folder.
 */
class DriveKoalaSongSource(
    private val driveClient: GoogleDriveBridgeClient,
    private val folderId: String = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
    private val tokenProvider: DriveTokenProvider? = null
) : KoalaSongSource {

    override suspend fun checkAuth() {
        val provider = tokenProvider ?: return
        // GoogleAuthUtil.getToken() is a blocking Play Services IPC call that does not check
        // coroutine cancellation. Running it on a daemon thread bridged through
        // suspendCancellableCoroutine guarantees withTimeout() returns immediately if IPC hangs.
        suspendCancellableCoroutine<Unit> { cont ->
            val future = AUTH_EXECUTOR.submit {
                try {
                    runBlocking(Dispatchers.IO) {
                        provider.getAccessToken()
                    }
                    if (cont.isActive) cont.resume(Unit)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }
            cont.invokeOnCancellation { future.cancel(true) }
        }
    }

    override suspend fun listSongs(): List<DriveSongFile> {
        return driveClient.listChildFiles(folderId)
            .filter { it.name.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true) }
            .map {
                DriveSongFile(
                    id = it.id,
                    name = it.name,
                    size = it.size,
                    md5Checksum = it.md5Checksum,
                    modifiedTime = it.modifiedTime
                )
            }
    }

    override suspend fun download(file: DriveSongFile, dest: File): Long =
        driveClient.downloadToFile(file.id, dest)

    companion object {
        private val AUTH_EXECUTOR = Executors.newCachedThreadPool { r ->
            Thread(r, "koala-sync-auth").apply { isDaemon = true }
        }
    }
}

/**
 * [InstructionsUploadTarget] backed by Macro Bar's existing [GoogleDriveBridgeClient].
 * Resolves/creates `instructions-inbox` under Agent Bridge and uploads audio + metadata JSON.
 */
class DriveInstructionsUploadTarget(
    private val driveClient: GoogleDriveBridgeClient,
    private val bridgeFolderId: String = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
    private val inboxFolderName: String = KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME
) : InstructionsUploadTarget {

    override suspend fun resolveInboxFolderId(): String =
        driveClient.findOrCreateFolder(name = inboxFolderName, parentId = bridgeFolderId).id

    override suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String =
        driveClient.uploadFile(parentId = parentId, fileName = fileName, mimeType = mimeType, file = file)

    override suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String =
        driveClient.uploadText(parentId = parentId, fileName = fileName, mimeType = mimeType, content = content)
}
