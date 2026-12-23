package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KoalaSyncPlannerTest {

    private fun entry(
        id: String,
        name: String,
        size: Long? = 100L,
        mod: Long? = 5000L,
        isDir: Boolean = false
    ) = FolderEntry(id, name, if (isDir) "vnd.android.document/directory" else "application/octet-stream", size, mod, 0, isDir)

    private fun drive(
        id: String,
        name: String,
        size: Long? = 100L,
        md5: String? = "abc",
        mod: String? = "2026-12-22T12:00:00Z"
    ) = DriveSongFile(id, name, size, md5, mod)

    private fun record(
        name: String,
        docId: String = "doc-1",
        driveId: String = "drv-1",
        size: Long = 100L,
        md5: String? = "abc",
        driveMod: String? = "2026-12-22T12:00:00Z",
        localMod: Long? = 5000L
    ) = SyncedSongRecord(
        folderKey = "koala::songs",
        localName = name,
        documentId = docId,
        driveFileId = driveId,
        driveName = name,
        driveMd5 = md5,
        driveModifiedTime = driveMod,
        driveSize = size,
        localSize = size,
        localLastModified = localMod,
        syncedAtMs = 1000L
    )

    @Test
    fun newDriveSongPlansDownload() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-1", "MarkBeat.koala")),
            localEntries = emptyList(),
            records = emptyList()
        )
        assertEquals(1, plan.size)
        val item = plan.first() as PlannedItem.Download
        assertEquals("MarkBeat.koala", item.name)
        assertEquals(false, item.restoring)
    }

    @Test
    fun existingUserSongIsNeverOverwritten() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-1", "MyBeat.koala")),
            localEntries = listOf(entry("doc-user", "MyBeat.koala")),
            records = emptyList()
        )
        val item = plan.first() as PlannedItem.NoAction
        assertEquals(SyncOutcome.SKIPPED, item.outcome)
        assertTrue(item.detail.contains("skipped, already exists"))
        assertTrue(item.detail.contains("not created by Macro Bar"))
    }

    @Test
    fun existingUserSongWithDifferentCaseIsSkipped() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-1", "MyBeat.koala")),
            localEntries = listOf(entry("doc-user", "mybeat.koala")),
            records = emptyList()
        )
        val item = plan.first() as PlannedItem.NoAction
        assertEquals(SyncOutcome.SKIPPED, item.outcome)
        assertTrue(item.detail.contains("mybeat.koala"))
    }

    @Test
    fun unchangedSyncedSongReportsAlreadySynced() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-1", "MarkBeat.koala", size = 200L, md5 = "deadbeef")),
            localEntries = listOf(entry("doc-1", "MarkBeat.koala", size = 200L, mod = 5000L)),
            records = listOf(record("MarkBeat.koala", docId = "doc-1", driveId = "drv-1", size = 200L, md5 = "deadbeef", localMod = 5000L))
        )
        val item = plan.first() as PlannedItem.NoAction
        assertEquals(SyncOutcome.ALREADY_SYNCED, item.outcome)
    }

    @Test
    fun changedDriveSongReplacesUnmodifiedCanonicalCopy() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-1", "MarkBeat.koala", size = 250L, md5 = "newmd5")),
            localEntries = listOf(entry("doc-1", "MarkBeat.koala", size = 200L, mod = 5000L)),
            records = listOf(record("MarkBeat.koala", docId = "doc-1", driveId = "drv-1", size = 200L, md5 = "oldmd5", localMod = 5000L))
        )
        val replace = plan.first() as PlannedItem.Replace
        assertNull(replace.localModificationReason)
    }

    @Test
    fun locallyModifiedCanonicalSongPlansReplaceWhenDriveUpdated() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-2", "MarkVMHouse.koala", size = 250L, md5 = "newmd5", mod = "2026-12-23T06:00:00Z")),
            localEntries = listOf(entry("doc-2", "MarkVMHouse.koala", size = 220L, mod = 9999L)),
            records = listOf(record("MarkVMHouse.koala", docId = "doc-1", driveId = "drv-1", size = 200L, md5 = "oldmd5", localMod = 5000L))
        )
        val replace = plan.first() as PlannedItem.Replace
        assertEquals("MarkVMHouse.koala", replace.name)
        assertEquals("drv-2", replace.drive.id)
        assertEquals("doc-2", replace.existing.documentId)
        assertNotNull("Must flag local modification so syncer can inspect/backup", replace.localModificationReason)
    }

    @Test
    fun locallyModifiedCanonicalSongKeepsLocalEditsWhenDriveIsUnchanged() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(drive("drv-1", "MarkVMHouse.koala", size = 200L, md5 = "same-md5")),
            localEntries = listOf(entry("doc-1", "MarkVMHouse.koala", size = 230L, mod = 9999L)),
            records = listOf(record("MarkVMHouse.koala", docId = "doc-1", driveId = "drv-1", size = 200L, md5 = "same-md5", localMod = 5000L))
        )
        val item = plan.first() as PlannedItem.NoAction
        assertEquals(SyncOutcome.ALREADY_SYNCED, item.outcome)
        assertTrue(item.detail.contains("Drive unchanged"))
    }

    @Test
    fun duplicateNamesInDriveUseNewestModifiedTimeAndSkipOlder() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(
                drive("drv-old", "Dup.koala", mod = "2026-12-20T00:00:00Z"),
                drive("drv-mid", "Dup.koala", mod = "2026-12-22T06:00:00Z"),
                // Fractional seconds + timezone offset: 00:00:00.500-06:00 == 06:00:00.500Z (newest!)
                drive("drv-new", "dup.koala", mod = "2026-12-22T00:00:00.500-06:00")
            ),
            localEntries = emptyList(),
            records = emptyList()
        )
        assertEquals(3, plan.size)
        val skipped = plan.filterIsInstance<PlannedItem.NoAction>()
        val download = plan.filterIsInstance<PlannedItem.Download>().single()
        assertEquals(2, skipped.size)
        assertTrue(skipped.all { it.outcome == SyncOutcome.SKIPPED && it.detail.contains("duplicate") })
        assertEquals("drv-new", download.drive.id)
    }

    @Test
    fun invalidNamesAndUnknownSizesAreSkipped() {
        val plan = KoalaSyncPlanner.plan(
            driveFiles = listOf(
                drive("1", ".hidden.koala"),
                drive("2", "bad/name.koala"),
                drive("3", "notes.txt"),
                drive("4", "NoSize.koala", size = null)
            ),
            localEntries = emptyList(),
            records = emptyList()
        )
        assertEquals(4, plan.size)
        assertTrue(plan.all { it is PlannedItem.NoAction && it.outcome == SyncOutcome.SKIPPED })
    }
}
