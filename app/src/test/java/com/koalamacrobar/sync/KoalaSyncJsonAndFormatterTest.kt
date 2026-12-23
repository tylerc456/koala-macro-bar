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
}
