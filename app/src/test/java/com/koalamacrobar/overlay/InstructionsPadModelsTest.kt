package com.koalamacrobar.overlay

import com.koalamacrobar.sync.DriveSongFile
import com.koalamacrobar.sync.SyncedSongRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstructionsPadModelsTest {

    @Test
    fun padGeometryDefaultsToBankATopLeftAndClampsSafely() {
        // S23 1080x2340 at density 3.0
        val rect = PadGeometry.defaultRect(screenWidth = 1080, screenHeight = 2340, density = 3.0f)
        assertTrue(rect.x in 0..100)
        assertTrue(rect.y in 1000..1350)
        assertTrue(rect.width in 216..336)
        assertTrue(rect.height in 204..324)
        assertTrue(rect.x + rect.width <= 1080)
        assertTrue(rect.y + rect.height <= 2340)

        // Clamping out-of-bounds drag coordinates
        assertEquals(0 to 0, PadGeometry.clampPosition(-50, -100, rect.width, rect.height, 1080, 2340))
        assertEquals(
            (1080 - rect.width) to (2340 - rect.height),
            PadGeometry.clampPosition(5000, 5000, rect.width, rect.height, 1080, 2340)
        )
    }

    @Test
    fun readyDetectorIgnoresSyncedAndBaselineUnchangedSongsAndFlagsNewOrModified() {
        val syncedA = SyncedSongRecord(
            folderKey = "koala::songs",
            localName = "SongA.koala",
            documentId = "doc_a",
            driveFileId = "id_a",
            driveName = "SongA.koala",
            driveSize = 1000L,
            driveMd5 = "md5_a1",
            driveModifiedTime = "2026-12-23T01:00:00Z",
            localSize = 1000L,
            localLastModified = 100L,
            syncedAtMs = 100L
        )
        val skippedPreExisting = DriveSongFile(
            id = "id_skip",
            name = "Skipped.koala",
            size = 2000L,
            md5Checksum = "md5_skip1",
            modifiedTime = "2026-12-22T12:00:00Z"
        )
        val driveA = DriveSongFile(
            id = "id_a",
            name = "SongA.koala",
            size = 1000L,
            md5Checksum = "md5_a1",
            modifiedTime = "2026-12-23T01:00:00Z"
        )

        val baseline = DriveReadyDetector.snapshot(listOf(driveA, skippedPreExisting))

        // Unchanged Drive state -> not ready (even though Skipped.koala isn't in syncedRecords)
        val unchanged = DriveReadyDetector.detect(
            driveFiles = listOf(driveA, skippedPreExisting),
            syncedRecords = listOf(syncedA),
            baselineSnapshot = baseline
        )
        assertFalse(unchanged.isReady)
        assertTrue(unchanged.changedSongs.isEmpty())

        // Mark modifies SongA.koala -> ready!
        val updatedA = driveA.copy(size = 1500L, md5Checksum = "md5_a2", modifiedTime = "2026-12-23T02:05:00Z")
        val modified = DriveReadyDetector.detect(
            driveFiles = listOf(updatedA, skippedPreExisting),
            syncedRecords = listOf(syncedA),
            baselineSnapshot = baseline
        )
        assertTrue(modified.isReady)
        assertEquals(listOf("SongA.koala"), modified.changedSongs)

        // Mark adds a brand-new song -> ready!
        val brandNew = DriveSongFile(
            id = "id_new",
            name = "NewBeat.koala",
            size = 3000L,
            md5Checksum = "md5_new",
            modifiedTime = "2026-12-23T02:06:00Z"
        )
        val added = DriveReadyDetector.detect(
            driveFiles = listOf(driveA, skippedPreExisting, brandNew),
            syncedRecords = listOf(syncedA),
            baselineSnapshot = baseline
        )
        assertTrue(added.isReady)
        assertEquals(listOf("NewBeat.koala"), added.changedSongs)
    }

    @Test
    fun readyDetectorDedupesDriveDuplicatesByNewestModifiedTime() {
        val synced = SyncedSongRecord(
            folderKey = "koala::songs",
            localName = "MarkVMHouse.koala",
            documentId = "doc_1",
            driveFileId = "drv_old",
            driveName = "MarkVMHouse.koala",
            driveSize = 1000L,
            driveMd5 = "md5_v1",
            driveModifiedTime = "2026-12-23T05:00:00Z",
            localSize = 1000L,
            localLastModified = 100L,
            syncedAtMs = 100L
        )
        val oldDup = DriveSongFile(
            id = "drv_old",
            name = "MarkVMHouse.koala",
            size = 1000L,
            md5Checksum = "md5_v1",
            modifiedTime = "2026-12-23T05:00:00Z"
        )
        val newDup = DriveSongFile(
            id = "drv_new",
            name = "MarkVMHouse.koala",
            size = 1200L,
            md5Checksum = "md5_v2",
            modifiedTime = "2026-12-23T05:00:00.500Z"
        )
        val baseline = DriveReadyDetector.snapshot(listOf(oldDup))

        val result = DriveReadyDetector.detect(
            driveFiles = listOf(oldDup, newDup),
            syncedRecords = listOf(synced),
            baselineSnapshot = baseline
        )
        assertTrue(result.isReady)
        assertEquals(listOf("MarkVMHouse.koala"), result.changedSongs)
    }
}
