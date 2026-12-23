package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoalaSyncPreflightTest {

    private fun validGrant(
        songsDocId: String? = "koala/songs"
    ) = KoalaGrant(
        treeUri = "content://com.elf.koala.documents/tree/root",
        treeName = "Koala",
        authority = "com.elf.koala.documents",
        songsDocumentId = songsDocId,
        songsName = if (songsDocId != null) "songs" else null,
        songsFlags = "0x8",
        detail = null
    )

    private fun readySnapshot() = KoalaSyncReadinessSnapshot(
        grant = validGrant(),
        hasPersistedPermission = true,
        probeFolderKey = validGrant().folderKey,
        probeVerdict = ProbeVerdict.PASSED,
        driveSignedIn = true,
        hasReadOnlyScope = true
    )

    @Test
    fun returnsReadyWhenAllPrerequisitesPass() {
        val result = KoalaSyncPreflight.evaluate(readySnapshot())
        assertTrue(result is KoalaSyncPreflightResult.Ready)
        val ready = result as KoalaSyncPreflightResult.Ready
        assertEquals("koala/songs", ready.songsDocumentId)
        assertEquals("com.elf.koala.documents::koala/songs", ready.folderKey)
    }

    @Test
    fun blocksWithSpecificReasonWhenGrantMissing() {
        val result = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(grant = null, hasPersistedPermission = false)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.GRANT_MISSING, result.reason)
        assertFalse(result.reason.focusDriveAuth)
        assertTrue(result.message.contains("Grant", ignoreCase = true))
    }

    @Test
    fun blocksWhenPersistedPermissionLost() {
        val result = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(hasPersistedPermission = false)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.PERMISSION_LOST, result.reason)
        assertTrue(result.reason.isSevere)
        assertTrue(result.message.contains("permission", ignoreCase = true))
    }

    @Test
    fun blocksWhenSongsFolderNotFound() {
        val result = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(grant = validGrant(songsDocId = null))
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.SONGS_FOLDER_MISSING, result.reason)
        assertTrue(result.reason.isSevere)
        assertTrue(result.message.contains("songs", ignoreCase = true))
    }

    @Test
    fun blocksWhenProbeNotRunOrForDifferentFolder() {
        val notRun = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(probeVerdict = null, probeFolderKey = null)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.PROBE_NOT_RUN, notRun.reason)
        assertTrue(notRun.message.contains("Test write", ignoreCase = true))

        val staleProbe = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(probeFolderKey = "other.provider::other_songs")
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.PROBE_NOT_RUN, staleProbe.reason)
    }

    @Test
    fun blocksWhenProbeReadOnlyOrFailed() {
        val readOnly = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(probeVerdict = ProbeVerdict.READ_ONLY)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.PROBE_READ_ONLY, readOnly.reason)
        assertTrue(readOnly.reason.isSevere)

        val failed = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(probeVerdict = ProbeVerdict.FAILED)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.PROBE_FAILED, failed.reason)
        assertTrue(failed.reason.isSevere)
    }

    @Test
    fun blocksWhenNotSignedInAndTargetsDriveAuthSection() {
        val result = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(driveSignedIn = false)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.NOT_SIGNED_IN, result.reason)
        assertTrue(result.reason.focusDriveAuth)
        assertTrue(result.message.contains("Google Drive", ignoreCase = true))
    }

    @Test
    fun blocksWhenReadOnlyScopeMissingAndTargetsDriveAuthSection() {
        val result = KoalaSyncPreflight.evaluate(
            readySnapshot().copy(hasReadOnlyScope = false)
        ) as KoalaSyncPreflightResult.Blocked
        assertEquals(SyncBlockReason.MISSING_READONLY_SCOPE, result.reason)
        assertTrue(result.reason.focusDriveAuth)
        assertTrue(result.message.contains("drive.readonly", ignoreCase = true))
    }
}
