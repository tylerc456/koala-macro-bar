package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class KoalaSyncJsonAndFormatterTest {

    @Test
    fun syncRecordsRoundTripThroughJson() {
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
                syncedAtMs = 1_766_426_410_000L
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
                syncedAtMs = 1_766_426_420_000L
            )
        )

        val encoded = KoalaSyncJson.encodeRecords(original)
        val decoded = KoalaSyncJson.decodeRecords(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun pendingPartialsAndLogLinesRoundTripThroughJson() {
        val pending = setOf("k1" to "A.koala.partial", "k2" to "B.koala.partial")
        assertEquals(pending, KoalaSyncJson.decodePending(KoalaSyncJson.encodePending(pending)))

        val lines = listOf("line 1", "line 2")
        assertEquals(lines, KoalaSyncJson.decodeLines(KoalaSyncJson.encodeLines(lines)))
    }

    @Test
    fun reportFormatterIncludesNamesReasonsErrorsAndTimestamp() {
        val report = SyncReport(
            startedAtMs = 1_766_426_400_000L,
            finishedAtMs = 1_766_426_405_000L,
            driveFileCount = 4,
            items = listOf(
                SyncItemResult("NewBeat.koala", SyncOutcome.DOWNLOADED, "new, 12.0 KB"),
                SyncItemResult("SameBeat.koala", SyncOutcome.ALREADY_SYNCED, "already synced"),
                SyncItemResult("UserBeat.koala", SyncOutcome.SKIPPED, "skipped, already exists (not created by Macro Bar)"),
                SyncItemResult("Broken.koala", SyncOutcome.FAILED, "download failed: IOException: timeout")
            )
        )

        val text = KoalaSyncFormatter.formatReport(report, timeZone = TimeZone.getTimeZone("UTC"))
        assertTrue(text.contains("Last sync: 2025-12-22 18:00:05"))
        assertTrue(text.contains("1 downloaded, 0 replaced, 1 already synced, 1 skipped, 1 failed"))
        assertTrue(text.contains("NewBeat.koala"))
        assertTrue(text.contains("SameBeat.koala"))
        assertTrue(text.contains("UserBeat.koala — skipped, already exists"))
        assertTrue(text.contains("Broken.koala — download failed: IOException: timeout"))
    }

    @Test
    fun overlaySummaryFormatsCompactCountsAndErrors() {
        val clean = SyncReport(
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
            driveFileCount = 4,
            items = listOf(
                SyncItemResult("A.koala", SyncOutcome.DOWNLOADED, "new"),
                SyncItemResult("B.koala", SyncOutcome.DOWNLOADED, "new"),
                SyncItemResult("C.koala", SyncOutcome.ALREADY_SYNCED, "already synced"),
                SyncItemResult("D.koala", SyncOutcome.SKIPPED, "exists")
            )
        )
        assertEquals(
            "Synced: 2 downloaded, 1 already synced, 1 skipped",
            KoalaSyncFormatter.formatOverlaySummary(clean)
        )

        val withReplacedAndFailed = SyncReport(
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
            driveFileCount = 3,
            items = listOf(
                SyncItemResult("A.koala", SyncOutcome.DOWNLOADED, "new"),
                SyncItemResult("B.koala", SyncOutcome.REPLACED, "updated"),
                SyncItemResult("C.koala", SyncOutcome.FAILED, "timeout")
            )
        )
        assertEquals(
            "Synced: 1 downloaded, 1 replaced, 0 already synced, 0 skipped, 1 failed",
            KoalaSyncFormatter.formatOverlaySummary(withReplacedAndFailed)
        )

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
        assertEquals(
            "Synced: 1 downloaded, 1 instructions uploaded, 0 already synced, 0 skipped",
            KoalaSyncFormatter.formatOverlaySummary(uploadedReport)
        )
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
        assertEquals(
            "Synced: 0 downloaded, 0 already synced, 0 skipped, upload error",
            KoalaSyncFormatter.formatOverlaySummary(zeroDownloadsWithUploadError)
        )
        val errText = KoalaSyncFormatter.formatReport(zeroDownloadsWithUploadError, timeZone = TimeZone.getTimeZone("UTC"))
        assertTrue(errText.contains("Instructions upload error:"))
        assertTrue(errText.contains("HTTP 403"))
    }
}
