package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoalaAutoReloadPlannerTest {

    private fun reportWith(
        items: List<SyncItemResult> = emptyList(),
        uploadItems: List<InstructionUploadItemResult> = emptyList(),
        fatalError: String? = null,
        uploadError: String? = null
    ): SyncReport = SyncReport(
        startedAtMs = 1_000L,
        finishedAtMs = 2_000L,
        driveFileCount = items.size,
        items = items,
        fatalError = fatalError,
        uploadItems = uploadItems,
        uploadError = uploadError
    )

    // ---- When to reload ----------------------------------------------------------------

    @Test
    fun triggersReloadWhenSongReplacedSettingOnAndKoalaForeground() {
        val report = reportWith(
            items = listOf(
                SyncItemResult(
                    name = "MarkVMHouse.koala",
                    outcome = SyncOutcome.REPLACED,
                    detail = "changed in Drive",
                    driveModifiedTime = "2026-12-22T23:10:00.000Z"
                )
            )
        )

        val decision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = true
        )

        assertTrue(decision is AutoReloadDecision.Reload)
        val plan = (decision as AutoReloadDecision.Reload).plan
        assertEquals("MarkVMHouse.koala", plan.targetSongName)
        assertEquals("MarkVMHouse", plan.targetDisplayName)
        assertTrue(plan.otherUpdatedSongs.isEmpty())
        assertFalse(plan.forced)
    }

    @Test
    fun triggersReloadWhenNewSongDownloadedAndKoalaForeground() {
        val report = reportWith(
            items = listOf(
                SyncItemResult("MarkVMHouse.koala", SyncOutcome.DOWNLOADED, "new")
            )
        )

        val decision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = true
        )

        assertTrue(decision is AutoReloadDecision.Reload)
        assertEquals("MarkVMHouse", (decision as AutoReloadDecision.Reload).plan.targetDisplayName)
    }

    @Test
    fun skipsReloadWhenKoalaIsNotForegroundEvenWithSettingOn() {
        val report = reportWith(
            items = listOf(SyncItemResult("MarkVMHouse.koala", SyncOutcome.REPLACED, "updated"))
        )

        val decision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = false,
            isAccessibilityConnected = true
        )

        assertTrue(decision is AutoReloadDecision.Skip)
        assertEquals(
            AutoReloadSkipReason.KOALA_NOT_FOREGROUND,
            (decision as AutoReloadDecision.Skip).reason
        )
    }

    @Test
    fun skipsReloadWhenSettingOffUnlessForcedByLongPress() {
        val report = reportWith(
            items = listOf(SyncItemResult("MarkVMHouse.koala", SyncOutcome.REPLACED, "updated"))
        )

        val normalDecision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = false,
            isKoalaForeground = true,
            isAccessibilityConnected = true,
            forceAttempt = false
        )
        assertEquals(
            AutoReloadSkipReason.SETTING_DISABLED,
            (normalDecision as AutoReloadDecision.Skip).reason
        )

        val forcedDecision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = false,
            isKoalaForeground = true,
            isAccessibilityConnected = true,
            forceAttempt = true
        )
        assertTrue(forcedDecision is AutoReloadDecision.Reload)
        assertTrue((forcedDecision as AutoReloadDecision.Reload).plan.forced)
    }

    @Test
    fun skipsReloadWhenNothingDownloadedOrReplacedUnlessForcedWithTrackedSong() {
        val report = reportWith(
            items = listOf(
                SyncItemResult("MarkVMHouse.koala", SyncOutcome.ALREADY_SYNCED, "already synced"),
                SyncItemResult("UserBeat.koala", SyncOutcome.SKIPPED, "exists")
            )
        )

        val normalDecision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = true,
            forceAttempt = false
        )
        assertEquals(
            AutoReloadSkipReason.NO_UPDATED_SONGS,
            (normalDecision as AutoReloadDecision.Skip).reason
        )

        val tracked = listOf(
            SyncedSongRecord(
                folderKey = "koala::songs",
                localName = "OldBeat.koala",
                documentId = "doc1",
                driveFileId = "f1",
                driveName = "OldBeat.koala",
                driveMd5 = "aaa",
                driveModifiedTime = "2026-12-22T20:00:00.000Z",
                driveSize = 100L,
                localSize = 100L,
                localLastModified = 1000L,
                syncedAtMs = 1000L
            ),
            SyncedSongRecord(
                folderKey = "koala::songs",
                localName = "MarkVMHouse.koala",
                documentId = "doc2",
                driveFileId = "f2",
                driveName = "MarkVMHouse.koala",
                driveMd5 = "bbb",
                driveModifiedTime = "2026-12-22T23:00:00.000Z",
                driveSize = 200L,
                localSize = 200L,
                localLastModified = 2000L,
                syncedAtMs = 2000L
            )
        )

        val forcedDecision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = false,
            isKoalaForeground = true,
            isAccessibilityConnected = true,
            forceAttempt = true,
            syncedRecords = tracked
        )
        assertTrue(forcedDecision is AutoReloadDecision.Reload)
        assertEquals("MarkVMHouse.koala", (forcedDecision as AutoReloadDecision.Reload).plan.targetSongName)
    }

    @Test
    fun forcedReloadStillRespectsForegroundAccessibilityAndConflictGuards() {
        val report = reportWith(
            items = listOf(SyncItemResult("MarkVMHouse.koala", SyncOutcome.REPLACED, "updated"))
        )

        val notForeground = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = false,
            isAccessibilityConnected = true,
            forceAttempt = true
        )
        assertEquals(
            AutoReloadSkipReason.KOALA_NOT_FOREGROUND,
            (notForeground as AutoReloadDecision.Skip).reason
        )

        val noA11y = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = false,
            forceAttempt = true
        )
        assertEquals(
            AutoReloadSkipReason.ACCESSIBILITY_NOT_CONNECTED,
            (noA11y as AutoReloadDecision.Skip).reason
        )

        val conflicting = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = true,
            forceAttempt = true,
            isConflictingAutomationActive = true
        )
        assertEquals(
            AutoReloadSkipReason.CONFLICTING_AUTOMATION_ACTIVE,
            (conflicting as AutoReloadDecision.Skip).reason
        )
    }

    @Test
    fun skipsReloadOnFatalSyncError() {
        val report = reportWith(fatalError = "Drive auth failed")
        val decision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = true,
            forceAttempt = true
        )
        assertEquals(AutoReloadSkipReason.SYNC_FAILED, (decision as AutoReloadDecision.Skip).reason)
    }

    // ---- Multiple songs updated: target selection --------------------------------------

    @Test
    fun selectsMostRecentlyModifiedSongAndListsOthers() {
        val report = reportWith(
            items = listOf(
                SyncItemResult(
                    name = "OlderTrack.koala",
                    outcome = SyncOutcome.REPLACED,
                    detail = "updated",
                    driveModifiedTime = "2026-12-22T21:00:00.000Z"
                ),
                SyncItemResult(
                    name = "MarkVMHouse.koala",
                    outcome = SyncOutcome.REPLACED,
                    detail = "updated",
                    driveModifiedTime = "2026-12-22T23:15:00.000Z"
                ),
                SyncItemResult(
                    name = "MidTrack.koala",
                    outcome = SyncOutcome.DOWNLOADED,
                    detail = "new",
                    driveModifiedTime = "2026-12-22T22:30:00.000Z"
                ),
                SyncItemResult(
                    name = "Unchanged.koala",
                    outcome = SyncOutcome.ALREADY_SYNCED,
                    detail = "same"
                )
            )
        )

        val decision = KoalaAutoReloadPlanner.decide(
            report = report,
            autoReloadEnabled = true,
            isKoalaForeground = true,
            isAccessibilityConnected = true
        ) as AutoReloadDecision.Reload

        assertEquals("MarkVMHouse.koala", decision.plan.targetSongName)
        assertEquals(listOf("MidTrack.koala", "OlderTrack.koala"), decision.plan.otherUpdatedSongs)
    }

    @Test
    fun prefersReplacedAndCanonicalNameWhenTimestampsTieOrMissing() {
        val tiedByTime = listOf(
            SyncItemResult("MarkVMHouse4.koala", SyncOutcome.DOWNLOADED, "new", "2026-12-22T23:00:00Z"),
            SyncItemResult("MarkVMHouse.koala", SyncOutcome.REPLACED, "updated", "2026-12-22T23:00:00Z")
        )
        val (chosenReplaced, othersReplaced) = KoalaAutoReloadPlanner.selectTargetSong(tiedByTime)!!
        assertEquals("MarkVMHouse.koala", chosenReplaced)
        assertEquals(listOf("MarkVMHouse4.koala"), othersReplaced)

        val bothDownloadedNoTime = listOf(
            SyncItemResult("MarkVMHouse4.koala", SyncOutcome.DOWNLOADED, "new"),
            SyncItemResult("MarkVMHouse.koala", SyncOutcome.DOWNLOADED, "new")
        )
        val (chosenCanonical, othersCanonical) = KoalaAutoReloadPlanner.selectTargetSong(bothDownloadedNoTime)!!
        assertEquals("MarkVMHouse.koala", chosenCanonical)
        assertEquals(listOf("MarkVMHouse4.koala"), othersCanonical)
    }

    // ---- Discard guard -----------------------------------------------------------------

    @Test
    fun allowsDiscardOnlyWhenSameSongAndInstructionsUploadSucceededInThisSync() {
        val report = reportWith(
            items = listOf(SyncItemResult("MarkVMHouse.koala", SyncOutcome.REPLACED, "updated")),
            uploadItems = listOf(
                InstructionUploadItemResult(
                    songName = "MarkVMHouse.koala",
                    outcome = InstructionUploadOutcome.UPLOADED,
                    detail = "pad 'INSTRUCTIONS', 80 KB"
                )
            )
        )

        val decision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "MarkVMHouse",
            report = report
        )
        assertEquals(DiscardGuardDecision.AllowDiscard, decision)

        // Case-insensitive & extension normalization also passes.
        val normalizedDecision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "  markvmhouse.koala ",
            report = report
        )
        assertEquals(DiscardGuardDecision.AllowDiscard, normalizedDecision)
    }

    @Test
    fun deniesDiscardWhenCurrentSongIsUnknown() {
        val report = reportWith(
            uploadItems = listOf(
                InstructionUploadItemResult("MarkVMHouse.koala", InstructionUploadOutcome.UPLOADED, "ok")
            )
        )

        val nullCurrent = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = null,
            report = report
        )
        assertTrue(nullCurrent is DiscardGuardDecision.StopAndAskUser)
        assertEquals(
            DiscardDenyReason.CURRENT_SONG_UNKNOWN,
            (nullCurrent as DiscardGuardDecision.StopAndAskUser).reason
        )

        val blankCurrent = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "   ",
            report = report
        )
        assertEquals(
            DiscardDenyReason.CURRENT_SONG_UNKNOWN,
            (blankCurrent as DiscardGuardDecision.StopAndAskUser).reason
        )
    }

    @Test
    fun deniesDiscardWhenDifferentSongIsOpenInKoala() {
        val report = reportWith(
            uploadItems = listOf(
                InstructionUploadItemResult("MarkVMHouse.koala", InstructionUploadOutcome.UPLOADED, "ok")
            )
        )

        val decision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "TylerOwnBeat",
            report = report
        )
        assertTrue(decision is DiscardGuardDecision.StopAndAskUser)
        assertEquals(
            DiscardDenyReason.DIFFERENT_SONG_OPEN,
            (decision as DiscardGuardDecision.StopAndAskUser).reason
        )
    }

    @Test
    fun deniesDiscardWhenInstructionsWereNotUploadedInThisSync() {
        val noUploads = reportWith(
            items = listOf(SyncItemResult("MarkVMHouse.koala", SyncOutcome.REPLACED, "updated")),
            uploadItems = emptyList()
        )
        val noUploadDecision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "MarkVMHouse",
            report = noUploads
        )
        assertEquals(
            DiscardDenyReason.INSTRUCTIONS_NOT_UPLOADED,
            (noUploadDecision as DiscardGuardDecision.StopAndAskUser).reason
        )

        // UNCHANGED means on-disk instructions were from an older sync; unsaved RAM edits are NOT uploaded.
        val unchangedUpload = reportWith(
            uploadItems = listOf(
                InstructionUploadItemResult("MarkVMHouse.koala", InstructionUploadOutcome.UNCHANGED, "same")
            )
        )
        val unchangedDecision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "MarkVMHouse",
            report = unchangedUpload
        )
        assertEquals(
            DiscardDenyReason.INSTRUCTIONS_NOT_UPLOADED,
            (unchangedDecision as DiscardGuardDecision.StopAndAskUser).reason
        )

        // Another song uploaded does not authorize discarding MarkVMHouse.
        val otherSongUploaded = reportWith(
            uploadItems = listOf(
                InstructionUploadItemResult("OtherSong.koala", InstructionUploadOutcome.UPLOADED, "ok")
            )
        )
        val otherDecision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "MarkVMHouse",
            report = otherSongUploaded
        )
        assertEquals(
            DiscardDenyReason.INSTRUCTIONS_NOT_UPLOADED,
            (otherDecision as DiscardGuardDecision.StopAndAskUser).reason
        )
    }

    @Test
    fun deniesDiscardWhenInstructionsUploadFailedOrErrored() {
        val failedItemReport = reportWith(
            uploadItems = listOf(
                InstructionUploadItemResult("MarkVMHouse.koala", InstructionUploadOutcome.FAILED, "timeout")
            )
        )
        val failedItemDecision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "MarkVMHouse",
            report = failedItemReport
        )
        assertEquals(
            DiscardDenyReason.INSTRUCTIONS_UPLOAD_FAILED,
            (failedItemDecision as DiscardGuardDecision.StopAndAskUser).reason
        )

        val globalUploadErrorReport = reportWith(
            uploadItems = listOf(
                InstructionUploadItemResult("MarkVMHouse.koala", InstructionUploadOutcome.UPLOADED, "ok")
            ),
            uploadError = "HTTP 403"
        )
        val globalErrorDecision = KoalaAutoReloadPlanner.evaluateDiscardGuard(
            targetSongName = "MarkVMHouse.koala",
            currentKoalaSongName = "MarkVMHouse",
            report = globalUploadErrorReport
        )
        assertEquals(
            DiscardDenyReason.INSTRUCTIONS_UPLOAD_FAILED,
            (globalErrorDecision as DiscardGuardDecision.StopAndAskUser).reason
        )
    }

    // ---- Formatting --------------------------------------------------------------------

    @Test
    fun formatsVerifiedUnverifiedOthersAndFailureMessages() {
        val plan = AutoReloadPlan(
            targetSongName = "MarkVMHouse.koala",
            targetDisplayName = "MarkVMHouse",
            otherUpdatedSongs = listOf("MarkVMLofi.koala", "DrumSketch.koala")
        )

        val verifiedMsg = KoalaAutoReloadPlanner.formatReloadOverlayMessage(
            syncOverlaySummary = "Synced: 0 downloaded, 3 replaced, 0 already synced, 0 skipped",
            result = KoalaReloadResult.Succeeded(plan, ReloadVerification.Verified("124 BPM"))
        )
        assertTrue(verifiedMsg.contains("Reloaded MarkVMHouse (124 BPM)"))
        assertTrue(verifiedMsg.contains("Also updated: MarkVMLofi, DrumSketch"))

        val unverifiedMsg = KoalaAutoReloadPlanner.formatReloadOverlayMessage(
            syncOverlaySummary = "Synced: 1 replaced",
            result = KoalaReloadResult.Succeeded(
                plan.copy(otherUpdatedSongs = emptyList()),
                ReloadVerification.Unverified
            )
        )
        assertTrue(unverifiedMsg.contains("Reloaded MarkVMHouse (unverified)"))

        val failedMsg = KoalaAutoReloadPlanner.formatReloadOverlayMessage(
            syncOverlaySummary = "Synced: 1 replaced",
            result = KoalaReloadResult.Failed(plan, "timeout")
        )
        assertTrue(failedMsg.startsWith(KoalaReloadConstants.RELOAD_FAILED_OVERLAY_MESSAGE))
        assertTrue(failedMsg.contains("Also updated: MarkVMLofi, DrumSketch"))
    }
}
