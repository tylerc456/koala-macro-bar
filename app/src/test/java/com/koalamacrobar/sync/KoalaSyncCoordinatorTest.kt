package com.koalamacrobar.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KoalaSyncCoordinatorTest {

    private fun readySnapshot(): KoalaSyncReadinessSnapshot {
        val grant = KoalaGrant(
            treeUri = "content://com.elf.koala.documents/tree/root",
            treeName = "Koala",
            authority = "com.elf.koala.documents",
            songsDocumentId = "koala/songs",
            songsName = "songs",
            songsFlags = "0x8",
            detail = null
        )
        return KoalaSyncReadinessSnapshot(
            grant = grant,
            hasPersistedPermission = true,
            probeFolderKey = grant.folderKey,
            probeVerdict = ProbeVerdict.PASSED,
            driveSignedIn = true,
            hasReadOnlyScope = true
        )
    }

    @Test
    fun blockedPreflightEmitsBlockedEventAndNeverRunsEngine() = runTest {
        val coordinator = KoalaSyncCoordinator()
        val events = mutableListOf<KoalaSyncOutcomeEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            coordinator.outcomeEvents.collect { events += it }
        }
        var runnerInvoked = false
        var blockedCallbackCalled = false

        val result = coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot().copy(driveSignedIn = false) },
            onLog = {},
            onBlocked = { blockedCallbackCalled = true }
        ) { _, _ ->
            runnerInvoked = true
            error("Should not run")
        }

        assertTrue(result is KoalaSyncStartResult.Blocked)
        assertEquals(
            SyncBlockReason.NOT_SIGNED_IN,
            (result as KoalaSyncStartResult.Blocked).blocked.reason
        )
        assertTrue(blockedCallbackCalled)
        assertFalse(runnerInvoked)
        assertFalse(coordinator.isBusy)
        assertEquals(1, events.size)
        assertTrue(events.single() is KoalaSyncOutcomeEvent.Blocked)
        collectJob.cancel()
    }

    @Test
    fun preventsDoubleTapConcurrentSyncsAndReenablesAfterCompletion() = runTest {
        val coordinator = KoalaSyncCoordinator()
        val events = mutableListOf<KoalaSyncOutcomeEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            coordinator.outcomeEvents.collect { events += it }
        }
        var runs = 0

        val first = coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {}
        ) { _, log ->
            runs++
            log("Drive: listing .koala files…")
            delay(100)
            KoalaSongSyncRunOutput(
                report = SyncReport(
                    startedAtMs = 1_000L,
                    finishedAtMs = 2_000L,
                    driveFileCount = 2,
                    items = listOf(
                        SyncItemResult("New.koala", SyncOutcome.DOWNLOADED, "new, 10 KB"),
                        SyncItemResult("Old.koala", SyncOutcome.ALREADY_SYNCED, "already synced")
                    )
                )
            )
        }

        assertEquals(KoalaSyncStartResult.Started, first)
        assertTrue(coordinator.uiState.value.isBusy)
        assertTrue(coordinator.uiState.value.isSyncing)

        // Rapid second tap while first is running must be rejected.
        val second = coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {}
        ) { _, _ ->
            runs++
            error("Concurrent run must never execute")
        }
        assertEquals(KoalaSyncStartResult.AlreadyRunning, second)

        advanceUntilIdle()

        assertEquals(1, runs)
        assertFalse(coordinator.uiState.value.isBusy)
        assertFalse(coordinator.uiState.value.isSyncing)
        assertNull(coordinator.uiState.value.progressDetail)
        assertEquals(1, events.size)
        val completed = events.single() as KoalaSyncOutcomeEvent.Completed
        assertTrue(completed.overlaySummary.startsWith("Synced: 1 downloaded, 1 already synced, 0 skipped\n"))
        assertTrue(completed.overlaySummary.contains("• downloaded New.koala: new, 10 KB"))
        assertFalse(completed.hasItemFailures)

        // Next sync after completion is allowed again.
        val third = coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {}
        ) { _, _ ->
            runs++
            KoalaSongSyncRunOutput(SyncReport(3_000L, 4_000L, 0, emptyList()))
        }
        assertEquals(KoalaSyncStartResult.Started, third)
        advanceUntilIdle()
        assertEquals(2, runs)
        assertFalse(coordinator.isBusy)
        collectJob.cancel()
    }

    @Test
    fun rejectsSyncWhileWriteProbeOperationIsBusy() = runTest {
        val coordinator = KoalaSyncCoordinator()

        val probeStarted = coordinator.launchOperation(
            scope = this,
            kind = KoalaSyncOperationKind.WRITE_PROBE,
            label = "Running write probe…",
            onError = {}
        ) {
            delay(100)
        }
        assertTrue(probeStarted)
        assertTrue(coordinator.uiState.value.isBusy)
        assertFalse(coordinator.uiState.value.isSyncing)

        val syncResult = coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {}
        ) { _, _ ->
            error("Should not start while probe is busy")
        }
        assertEquals(KoalaSyncStartResult.AlreadyRunning, syncResult)

        advanceUntilIdle()
        assertFalse(coordinator.uiState.value.isBusy)
    }

    @Test
    fun fatalReportEmitsErrorWithRecoveryIntentAndRecordsSummary() = runTest {
        val fakeRecovery = "recovery-token"
        val coordinator = KoalaSyncCoordinator(
            extractAuthRecoveryIntent = { cause -> if (cause != null) fakeRecovery else null }
        )
        val events = mutableListOf<KoalaSyncOutcomeEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            coordinator.outcomeEvents.collect { events += it }
        }
        var recordedSummary: String? = null

        coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {},
            onSuccess = { _, summary -> recordedSummary = summary }
        ) { _, _ ->
            KoalaSongSyncRunOutput(
                report = SyncReport(
                    startedAtMs = 1_000L,
                    finishedAtMs = 1_500L,
                    driveFileCount = 0,
                    items = emptyList(),
                    fatalError = "Drive auth failed: consent required"
                ),
                fatalCause = IllegalStateException("consent required")
            )
        }

        advanceUntilIdle()

        assertFalse(coordinator.isBusy)
        assertTrue(recordedSummary!!.contains("Drive auth failed: consent required"))
        val err = events.single() as KoalaSyncOutcomeEvent.Error
        assertEquals("Drive auth failed: consent required", err.message)
        assertEquals(fakeRecovery, err.authRecoveryIntent)
        collectJob.cancel()
    }

    @Test
    fun uncaughtTimeoutSurfacesErrorAndClearsBusyState() = runTest {
        val coordinator = KoalaSyncCoordinator()
        val events = mutableListOf<KoalaSyncOutcomeEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            coordinator.outcomeEvents.collect { events += it }
        }
        var failureRecorded: String? = null

        coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {},
            onFailure = { failureRecorded = it }
        ) { _, _ ->
            withTimeout(50) {
                delay(5_000)
            }
            KoalaSongSyncRunOutput(SyncReport(0L, 0L, 0, emptyList()))
        }

        advanceUntilIdle()

        assertFalse(coordinator.isBusy)
        assertTrue(failureRecorded!!.contains("TimeoutCancellationException"))
        val err = events.single() as KoalaSyncOutcomeEvent.Error
        assertTrue(err.message.contains("TimeoutCancellationException"))
        collectJob.cancel()
    }

    @Test
    fun partialItemFailureFlagsCompletedEventWithErrors() = runTest {
        val coordinator = KoalaSyncCoordinator()
        val events = mutableListOf<KoalaSyncOutcomeEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            coordinator.outcomeEvents.collect { events += it }
        }

        coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {}
        ) { _, _ ->
            KoalaSongSyncRunOutput(
                report = SyncReport(
                    startedAtMs = 1_000L,
                    finishedAtMs = 2_000L,
                    driveFileCount = 3,
                    items = listOf(
                        SyncItemResult("A.koala", SyncOutcome.DOWNLOADED, "new"),
                        SyncItemResult("B.koala", SyncOutcome.SKIPPED, "exists"),
                        SyncItemResult("C.koala", SyncOutcome.FAILED, "timeout")
                    )
                )
            )
        }

        advanceUntilIdle()

        val completed = events.single() as KoalaSyncOutcomeEvent.Completed
        assertTrue(completed.hasItemFailures)
        assertTrue(
            completed.overlaySummary.startsWith("Synced: 1 downloaded, 0 already synced, 1 skipped, 1 failed\n")
        )
        assertTrue(completed.overlaySummary.contains("• failed C.koala: timeout"))
        assertTrue(completed.overlaySummary.contains("• skipped B.koala: exists"))
        assertTrue(completed.overlaySummary.contains("• downloaded A.koala: new"))
        collectJob.cancel()
    }

    @Test
    fun uploadErrorFlagsCompletedEventWithErrorsWithoutBlockingDownloads() = runTest {
        val coordinator = KoalaSyncCoordinator()
        val events = mutableListOf<KoalaSyncOutcomeEvent>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            coordinator.outcomeEvents.collect { events += it }
        }

        coordinator.startSongSync(
            scope = this,
            snapshotProvider = { readySnapshot() },
            onLog = {}
        ) { _, _ ->
            KoalaSongSyncRunOutput(
                report = SyncReport(
                    startedAtMs = 1_000L,
                    finishedAtMs = 2_000L,
                    driveFileCount = 1,
                    items = listOf(SyncItemResult("A.koala", SyncOutcome.DOWNLOADED, "new")),
                    uploadError = "Drive upload blocked (HTTP 403)"
                )
            )
        }

        advanceUntilIdle()

        val completed = events.single() as KoalaSyncOutcomeEvent.Completed
        assertTrue(completed.hasItemFailures)
        assertTrue(
            completed.overlaySummary.startsWith("Synced: 1 downloaded, 0 already synced, 0 skipped, upload error\n")
        )
        assertTrue(completed.overlaySummary.contains("• downloaded A.koala: new"))
        assertTrue(completed.overlaySummary.contains("• upload error: Drive upload blocked (HTTP 403)"))
        collectJob.cancel()
    }
}
