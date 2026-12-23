package com.koalamacrobar.sync

import com.koalamacrobar.explore.GoogleDriveBridgeClient
import java.io.File

/**
 * [KoalaSongSource] backed by Macro Bar's existing [GoogleDriveBridgeClient] and OAuth session.
 * Lists `.koala` files directly inside the configured Agent Bridge folder.
 */
class DriveKoalaSongSource(
    private val driveClient: GoogleDriveBridgeClient,
    private val folderId: String = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID
) : KoalaSongSource {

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
}
