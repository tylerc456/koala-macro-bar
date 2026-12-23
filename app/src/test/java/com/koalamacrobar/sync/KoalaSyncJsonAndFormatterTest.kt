package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class KoalaSyncJsonAndFormatterTest {

    @Test
    fun syncRecordsRoundTripThroughJsonIncludingNonInstructionHash() {
        val original = listOf(
            SyncedSongRecord(
                folderKey = "com.koala.docs::songs",
                localName = "MarkVMLofi.koala",
                documentId = "songs/MarkVMLofi.koala",
                driveFileId = "1abc",
                driveName = "MarkVMLofi.koala",
                driveMd5 = "0123456789abcdef",
                driveModifiedTime = "2026-12-22T18:00:00.000Z",
                driveSize = 48_120L,
                localSize = 48_120L,
                localLastModified = 1_766_426_400_000L,
                syncedAtMs = 1_766_426_410_000L,
                nonInstructionContentHash = "deadbeef0123456789"
            ),
            SyncedSongRecord(
                folderKey = "com.koala.docs::songs",
                localName = "NullFields.koala",
                documentId = "songs/NullFields.koala",
                driveFileId = "2def",
                driveName = "NullFields.koala",
                driveMd5 = null,
                driveModifiedTime = null,
                driveSize = 100L,
                localSize = 100L,
                localLastModified = null,
                syncedAtMs = 1_766_426_420_000L,
                nonInstructionContentHash = null
            )
        )

        val encoded = KoalaSyncJson.encodeRecords(original)
        val decoded = KoalaSyncJson.decodeRecords(encoded)
        assertEquals(original, decoded)

        // Legacy JSON without nonInstructionContentHash still decodes cleanly.
        val legacyJson = """[{"folderKey":"k","localName":"Old.koala","documentId":"d1","driveFileId":"f1","driveSize":50,"localSize":50}]"""
        val legacyDecoded = KoalaSyncJson.decodeRecords(legacyJson).single()
        assertEquals("Old.koala", legacyDecoded.localName)
        assertNull(legacyDecoded.nonInstructionContentHash)
    }

    @Test
    fun pendingPartialsAndLogLinesRoundTripThroughJson() {
        val pending = setOf("k1" to "A.koala.partial", "k2" to "B.koala.partial")
        assertEquals(pending, KoalaSyncJson.decodePending(KoalaSyncJson.encodePending(pending)))

        val lines = listOf("line 1", "line 2")
        assertEquals(lines, KoalaSyncJson.decodeLines(KoalaSyncJson.encodeLines(lines)))
    }

    @Test
    fun reportFormatterIncludesNamesReasonsBackupsErrorsAndTimestamp() {
        val report = SyncReport(
            startedAtMs = 1_766_426_400_000L,
            finishedAtMs = 1_766_426_405_000L,
            driveFileCount = 5,
            items = listOf(
                SyncItemResult("NewBeat.koala", SyncOutcome.DOWNLOADED, "new, 12.0 KB"),
                SyncItemResult(
                    name = "MarkVMHouse.koala",
                    outcome = SyncOutcome.REPLACED,
                    detail = "replaced modified canonical (backup: MarkVMHouse-backup-20261223-0615.koala), 48.0 KB",
                    backupFileName = "MarkVMHouse-backup-20261223-0615.koala"
                ),
                SyncItemResult("SameBeat.koala", SyncOutcome.ALREADY_SYNCED, "already synced"),
                SyncItemResult("UserBeat.koala", SyncOutcome.SKIPPED, "skipped, already exists (foreign song, not created by Macro Bar)"),
                SyncItemResult("Broken.koala", SyncOutcome.FAILED, "download failed: IOException: timeout")
            )
        )

        val text = KoalaSyncFormatter.formatReport(report, timeZone = TimeZone.getTimeZone("UTC"))
        assertTrue(text.contains("Last sync: 2025-12-22 18:00:05"))
        assertTrue(text.contains("1 downloaded, 1 replaced (1 backup), 1 already synced, 1 skipped, 1 failed"))
        assertTrue(text.contains("NewBeat.koala"))
        assertTrue(text.contains("MarkVMHouse.koala"))
        assertTrue(text.contains("Backups kept in Koala/songs:"))
        assertTrue(text.contains("MarkVMHouse-backup-20261223-0615.koala"))
        assertTrue(text.contains("SameBeat.koala"))
        assertTrue(text.contains("UserBeat.koala — skipped, already exists"))
        assertTrue(text.contains("Broken.koala — download failed: IOException: timeout"))
    }

    @Test
    fun overlaySummaryStatesPerSongOutcomesReasonsAndBackupsWithNoSilentSkips() {
        val clean = SyncReport(
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
            driveFileCount = 4,
            items = listOf(
                SyncItemResult("A.koala", SyncOutcome.DOWNLOADED, "new"),
                SyncItemResult("B.koala", SyncOutcome.DOWNLOADED, "new"),
                SyncItemResult("C.koala", SyncOutcome.ALREADY_SYNCED, "already synced"),
                SyncItemResult("D.koala", SyncOutcome.SKIPPED, "foreign song, not created by Macro Bar")
            )
        )
        val cleanSummary = KoalaSyncFormatter.formatOverlaySummary(clean)
        assertTrue(cleanSummary.startsWith("Synced: 2 downloaded, 1 already synced, 1 skipped\n"))
        assertTrue(cleanSummary.contains("• skipped D.koala: foreign song, not created by Macro Bar"))
        assertTrue(cleanSummary.contains("• downloaded A.koala: new"))
        assertTrue(cleanSummary.contains("• downloaded B.koala: new"))

        val withReplacedBackupAndFailed = SyncReport(
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
            driveFileCount = 3,
            items = listOf(
                SyncItemResult("A.koala", SyncOutcome.DOWNLOADED, "new"),
                SyncItemResult(
                    name = "MarkVMHouse.koala",
                    outcome = SyncOutcome.REPLACED,
                    detail = "replaced modified canonical (backup: MarkVMHouse-backup-20261223-0615.koala), 20.0 KB",
                    backupFileName = "MarkVMHouse-backup-20261223-0615.koala"
                ),
                SyncItemResult("C.koala", SyncOutcome.FAILED, "timeout")
            )
        )
        val replacedSummary = KoalaSyncFormatter.formatOverlaySummary(withReplacedBackupAndFailed)
        assertTrue(replacedSummary.startsWith("Synced: 1 downloaded, 1 replaced (1 backup), 0 already synced, 0 skipped, 1 failed\n"))
        assertTrue(replacedSummary.contains("• failed C.koala: timeout"))
        assertTrue(replacedSummary.contains("• replaced MarkVMHouse.koala: replaced modified canonical (backup: MarkVMHouse-backup-20261223-0615.koala), 20.0 KB"))
        assertTrue(replacedSummary.contains("• downloaded A.koala: new"))

        val fatal = SyncReport(
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
            driveFileCount = 0,
            items = emptyList(),
            fatalError = "Drive auth failed: timeout"
        )
        assertEquals(
            "Sync failed: Drive auth failed: timeout",
            KoalaSyncFormatter.formatOverlaySummary(fatal)
        )
    }

    @Test
    fun instructionRecordsRoundTripThroughJson() {
        val original = listOf(
            InstructionSyncRecord(
                folderKey = "com.elf.koalasampler.documents::koala:songs",
                songName = "MarkVMHouse4.koala",
                documentId = "koala:songs/MarkVMHouse4.koala",
                localSize = 1_234_567L,
                localLastModified = 1_766_440_000_000L,
                songMd5 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                audioMd5 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                hasInstructions = true,
                uploadedAtMs = 1_766_440_100_000L,
                driveAudioFileId = "drv-audio-1",
                driveMetadataFileId = "drv-meta-1",
                driveAudioFileName = "instructions-MarkVMHouse4-20261222-214820.wav"
            ),
            InstructionSyncRecord(
                folderKey = "com.elf.koalasampler.documents::koala:songs",
                songName = "NoPad.koala",
                documentId = "koala:songs/NoPad.koala",
                localSize = 50_000L,
                localLastModified = null,
                songMd5 = "cccccccccccccccccccccccccccccccc",
                audioMd5 = null,
                hasInstructions = false,
                uploadedAtMs = 0L
            )
        )

        val encoded = KoalaSyncJson.encodeInstructionRecords(original)
        val decoded = KoalaSyncJson.decodeInstructionRecords(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun reportAndOverlayFormatterIncludeInstructionsUploadsAndErrors() {
        val uploadedReport = SyncReport(
            startedAtMs = 1_766_426_400_000L,
            finishedAtMs = 1_766_426_405_000L,
            driveFileCount = 1,
            items = listOf(SyncItemResult("MarkSong.koala", SyncOutcome.DOWNLOADED, "new, 10 KB")),
            uploadItems = listOf(
                InstructionUploadItemResult(
                    songName = "MarkVMHouse4.koala",
                    outcome = InstructionUploadOutcome.UPLOADED,
                    detail = "pad 'INSTRUCTIONS', 120.0 KB -> instructions-MarkVMHouse4-20261222-220000.wav",
                    uploadedFileName = "instructions-MarkVMHouse4-20261222-220000.wav"
                )
            )
        )
        val overlayUploaded = KoalaSyncFormatter.formatOverlaySummary(uploadedReport)
        assertTrue(overlayUploaded.startsWith("Synced: 1 downloaded, 1 instructions uploaded, 0 already synced, 0 skipped\n"))
        assertTrue(overlayUploaded.contains("• downloaded MarkSong.koala: new, 10 KB"))
        assertTrue(overlayUploaded.contains("• instructions uploaded MarkVMHouse4.koala:"))

        val fullText = KoalaSyncFormatter.formatReport(uploadedReport, timeZone = TimeZone.getTimeZone("UTC"))
        assertTrue(fullText.contains("1 instructions uploaded"))
        assertTrue(fullText.contains("Instructions uploaded:"))
        assertTrue(fullText.contains("MarkVMHouse4.koala"))

        val zeroDownloadsWithUploadError = SyncReport(
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
            driveFileCount = 0,
            items = emptyList(),
            uploadError = "Drive upload blocked (HTTP 403): drive.readonly alone cannot upload"
        )
        val overlayErr = KoalaSyncFormatter.formatOverlaySummary(zeroDownloadsWithUploadError)
        assertTrue(overlayErr.startsWith("Synced: 0 downloaded, 0 already synced, 0 skipped, upload error\n"))
        assertTrue(overlayErr.contains("• upload error: Drive upload blocked (HTTP 403)"))
        val errText = KoalaSyncFormatter.formatReport(zeroDownloadsWithUploadError, timeZone = TimeZone.getTimeZone("UTC"))
        assertTrue(errText.contains("Instructions upload error:"))
        assertTrue(errText.contains("HTTP 403"))
    }
}
