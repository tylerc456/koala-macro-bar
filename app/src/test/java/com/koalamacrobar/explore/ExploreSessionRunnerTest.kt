package com.koalamacrobar.explore

import com.koalamacrobar.service.CapturedScreenshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ExploreSessionRunnerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun protocolConstantsMatchHardSafetyCaps() {
        assertEquals(200, ExploreConstants.MAX_STEPS)
        assertEquals(4L * 60L * 60L * 1000L, ExploreConstants.MAX_DURATION_MS)
        assertEquals(10_000L, ExploreConstants.POLL_INTERVAL_MS)
        assertEquals(30L * 60L * 1000L, ExploreConstants.POLL_TIMEOUT_MS)
    }

    @Test
    fun runsFullMultiStepSessionAndUploadsAuditLog() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(width = 1000, height = 2000)
        val fakeDrive = FakeExploreDrive(
            scriptedActions = mapOf(
                "step-001-action.json" to """{"action":"tap","x":0.5,"y":0.25,"element":"edit_btn","reason":"open edit","delay_after_ms":500}""",
                "step-002-action.json" to """{"action":"long_press","x":0.1,"y":0.9,"element":"pad_1","reason":"context menu","delay_after_ms":600}""",
                "step-003-action.json" to """{"action":"back","reason":"return","delay_after_ms":400}""",
                "step-004-action.json" to """{"action":"done","reason":"mapped all screens"}"""
            )
        )
        val logDir = tempFolder.newFolder("logs")
        val cacheDir = tempFolder.newFolder("cache")
        val logStore = ExploreLogStore(logDir)

        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = cacheDir,
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0100" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val states = mutableListOf<ExploreState>()
        val result = runner.run(
            config = ExploreRunConfig(bridgeFolderId = "bridge_root"),
            onState = { states.add(it) }
        )

        assertFalse(result.isError)
        assertTrue(result.logUploaded)
        assertEquals("2026-12-22-0100", result.sessionId)
        assertEquals(4, result.totalSteps)
        assertTrue(result.endReason.contains("mapped all screens"))

        // Verify upload ordering: screenshot uploaded before metadata JSON for step 1.
        val step1PngIdx = fakeDrive.uploadOrder.indexOf("step-001.png")
        val step1JsonIdx = fakeDrive.uploadOrder.indexOf("step-001.json")
        assertTrue(step1PngIdx >= 0 && step1JsonIdx > step1PngIdx)

        // Verify last_action progression in step metadata JSONs.
        assertEquals("start", JSONObject(fakeDrive.uploadedTexts["step-001.json"]!!).getString("last_action"))
        assertEquals("tap edit_btn", JSONObject(fakeDrive.uploadedTexts["step-002.json"]!!).getString("last_action"))
        assertEquals("long_press pad_1", JSONObject(fakeDrive.uploadedTexts["step-003.json"]!!).getString("last_action"))
        assertEquals("back", JSONObject(fakeDrive.uploadedTexts["step-004.json"]!!).getString("last_action"))

        // Verify device gesture execution and normalized-to-pixel conversion.
        assertEquals(listOf("tap(499.5,499.75)", "long_press(99.9,1799.1)", "back"), fakeDevice.executedActions)

        // Verify explore-log.json written locally and uploaded to session folder.
        assertTrue(logStore.logFile.exists())
        val uploadedLog = JSONObject(fakeDrive.uploadedTexts["explore-log.json"]!!)
        assertEquals("2026-12-22-0100", uploadedLog.getString("session_id"))
        assertEquals(4, uploadedLog.getInt("total_steps"))
    }

    @Test
    fun enforcesMaxStepCapCleanly() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(1080, 2400)
        val fakeDrive = FakeExploreDrive(
            scriptedActions = mapOf(
                "step-001-action.json" to """{"action":"back","delay_after_ms":100}""",
                "step-002-action.json" to """{"action":"back","delay_after_ms":100}""",
                "step-003-action.json" to """{"action":"back","delay_after_ms":100}"""
            )
        )
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_cap"))
        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_cap"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0200" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val result = runner.run(
            config = ExploreRunConfig(bridgeFolderId = "bridge_root", maxSteps = 2),
            onState = {}
        )

        assertFalse(result.isError)
        assertEquals(2, result.totalSteps)
        assertTrue(result.endReason.contains("maximum step cap (2 steps)"))
        assertTrue(result.logUploaded)
    }

    @Test
    fun pollTimeoutEndsSessionAndLogsReason() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(1080, 2400)
        val fakeDrive = FakeExploreDrive(scriptedActions = emptyMap())
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_timeout"))
        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_timeout"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0300" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val result = runner.run(
            config = ExploreRunConfig(
                bridgeFolderId = "bridge_root",
                pollIntervalMs = 10_000L,
                pollTimeoutMs = 30L * 60L * 1000L
            ),
            onState = {}
        )

        assertFalse(result.isError)
        assertTrue(result.endReason.contains("Poll timeout"))
        assertTrue(result.endReason.contains("30 minutes"))
        assertTrue(result.logUploaded)
        val logJson = JSONObject(logStore.logFile.readText())
        assertTrue(logJson.getString("end_reason").contains("Poll timeout"))
    }

    @Test
    fun enforcesFourHourDurationCapDuringPolling() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(1080, 2400)
        val fakeDrive = FakeExploreDrive(scriptedActions = emptyMap())
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_duration"))
        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_duration"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0400" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val result = runner.run(
            config = ExploreRunConfig(
                bridgeFolderId = "bridge_root",
                maxDurationMs = 20_000L,
                pollIntervalMs = 10_000L,
                pollTimeoutMs = 30L * 60L * 1000L
            ),
            onState = {}
        )

        assertFalse(result.isError)
        assertTrue(result.endReason.contains("Maximum session duration"))
        assertTrue(result.logUploaded)
    }

    @Test
    fun recoversFromTransientDriveErrorsDuringUploadAndPolling() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(1080, 2400)
        val fakeDrive = FakeExploreDrive(
            scriptedActions = mapOf(
                "step-001-action.json" to """{"action":"done","reason":"recovered ok"}"""
            ),
            transientUploadFailuresRemaining = 2,
            transientPollFailuresRemaining = 3
        )
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_retry"))
        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_retry"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0500" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val result = runner.run(
            config = ExploreRunConfig(bridgeFolderId = "bridge_root"),
            onState = {}
        )

        assertFalse(result.isError)
        assertEquals(1, result.totalSteps)
        assertTrue(result.endReason.contains("recovered ok"))
        assertTrue(result.logUploaded)
    }

    @Test
    fun userStopCancellationEndsImmediatelyAndStillUploadsAuditLog() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(1080, 2400)
        val fakeDrive = FakeExploreDrive(scriptedActions = emptyMap())
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_cancel"))
        var cancelHook: (() -> Unit)? = null

        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_cancel"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0600" },
            sleepFn = { ms ->
                fakeClockMs += ms
                cancelHook?.invoke()
                throw CancellationException("User tapped STOP")
            }
        )

        var capturedResult: ExploreSessionResult? = null
        val job = launch {
            capturedResult = runner.run(
                config = ExploreRunConfig(bridgeFolderId = "bridge_root"),
                onState = {}
            )
        }
        cancelHook = { job.cancel() }
        job.join()

        assertTrue(logStore.logFile.exists())
        val logJson = JSONObject(logStore.logFile.readText())
        assertEquals("Stopped by user", logJson.getString("end_reason"))
        assertTrue(fakeDrive.uploadedTexts.containsKey("explore-log.json"))
        assertEquals("Stopped by user", capturedResult?.endReason)
    }

    @Test
    fun dispatchesSwipeAndGlobalActionsAndRecordsAuditLog() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(width = 1000, height = 2000)
        val fakeDrive = FakeExploreDrive(
            scriptedActions = mapOf(
                "step-001-action.json" to """{"action":"swipe","x1":0.5,"y1":0.95,"x2":0.5,"y2":0.25,"duration_ms":450,"element":"home_gesture","reason":"swipe up","delay_after_ms":500}""",
                "step-002-action.json" to """{"action":"swipe","x1":0.2,"y1":0.8,"x2":0.2,"y2":0.2,"reason":"scroll list","delay_after_ms":300}""",
                "step-003-action.json" to """{"action":"global","global_action":"recents","reason":"open switcher","delay_after_ms":400}""",
                "step-004-action.json" to """{"action":"global","global_action":"home","reason":"go home","delay_after_ms":400}""",
                "step-005-action.json" to """{"action":"done","reason":"switched apps"}"""
            )
        )
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_switch"))
        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_switch"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0700" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val result = runner.run(
            config = ExploreRunConfig(bridgeFolderId = "bridge_root"),
            onState = {}
        )

        assertFalse(result.isError)
        assertTrue(result.logUploaded)
        assertEquals(5, result.totalSteps)
        assertTrue(result.endReason.contains("switched apps"))

        assertEquals(
            listOf(
                "swipe(499.5,1899.05->499.5,499.75,450ms)",
                "swipe(199.8,1599.2->199.8,399.8,300ms)",
                "global(recents)",
                "global(home)"
            ),
            fakeDevice.executedActions
        )

        assertEquals("start", JSONObject(fakeDrive.uploadedTexts["step-001.json"]!!).getString("last_action"))
        assertEquals("swipe home_gesture", JSONObject(fakeDrive.uploadedTexts["step-002.json"]!!).getString("last_action"))
        assertEquals("swipe", JSONObject(fakeDrive.uploadedTexts["step-003.json"]!!).getString("last_action"))
        assertEquals("global recents", JSONObject(fakeDrive.uploadedTexts["step-004.json"]!!).getString("last_action"))
        assertEquals("global home", JSONObject(fakeDrive.uploadedTexts["step-005.json"]!!).getString("last_action"))

        val uploadedLog = JSONObject(fakeDrive.uploadedTexts["explore-log.json"]!!)
        val steps = uploadedLog.getJSONArray("steps")
        assertEquals(5, steps.length())
        assertEquals(450L, steps.getJSONObject(0).getLong("duration_ms"))
        assertEquals(0.95, steps.getJSONObject(0).getDouble("y1"), 1e-6)
        assertEquals(300L, steps.getJSONObject(1).getLong("duration_ms"))
        assertEquals("recents", steps.getJSONObject(2).getString("global_action"))
        assertEquals("home", steps.getJSONObject(3).getString("global_action"))
    }

    @Test
    fun failsCleanlyWhenGlobalActionFails() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val fakeDevice = FakeExploreDevice(
            width = 1080,
            height = 2400,
            failGlobalAction = true
        )
        val fakeDrive = FakeExploreDrive(
            scriptedActions = mapOf(
                "step-001-action.json" to """{"action":"global","global_action":"quick_settings"}"""
            )
        )
        val logStore = ExploreLogStore(tempFolder.newFolder("logs_global_fail"))
        val runner = ExploreSessionRunner(
            device = fakeDevice,
            drive = fakeDrive,
            logStore = logStore,
            tempDir = tempFolder.newFolder("cache_global_fail"),
            nowMs = { fakeClockMs },
            sessionFolderNameFormatter = { "2026-12-22-0800" },
            sleepFn = { ms -> fakeClockMs += ms }
        )

        val result = runner.run(
            config = ExploreRunConfig(bridgeFolderId = "bridge_root"),
            onState = {}
        )

        assertTrue(result.isError)
        assertTrue(result.logUploaded)
        assertTrue(result.endReason.contains("quick_settings"))
        val steps = JSONObject(fakeDrive.uploadedTexts["explore-log.json"]!!).getJSONArray("steps")
        assertEquals("gesture_failed", steps.getJSONObject(0).getString("status"))
        assertEquals("quick_settings", steps.getJSONObject(0).getString("global_action"))
    }

    private class FakeExploreDevice(
        private val width: Int,
        private val height: Int,
        private val failSwipe: Boolean = false,
        private val failGlobalAction: Boolean = false
    ) : ExploreDeviceController {
        val executedActions = mutableListOf<String>()

        override suspend fun captureScreenshot(outputFile: File): Result<CapturedScreenshot> {
            outputFile.parentFile?.mkdirs()
            outputFile.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
            return Result.success(CapturedScreenshot(outputFile, width, height))
        }

        override suspend fun performTap(xPx: Float, yPx: Float): Result<Unit> {
            executedActions.add("tap($xPx,$yPx)")
            return Result.success(Unit)
        }

        override suspend fun performLongPress(xPx: Float, yPx: Float): Result<Unit> {
            executedActions.add("long_press($xPx,$yPx)")
            return Result.success(Unit)
        }

        override suspend fun performSwipe(
            x1Px: Float,
            y1Px: Float,
            x2Px: Float,
            y2Px: Float,
            durationMs: Long
        ): Result<Unit> {
            executedActions.add("swipe($x1Px,$y1Px->$x2Px,$y2Px,${durationMs}ms)")
            return if (failSwipe) {
                Result.failure(IllegalStateException("Simulated swipe failure"))
            } else {
                Result.success(Unit)
            }
        }

        override suspend fun performBack(): Result<Unit> {
            executedActions.add("back")
            return Result.success(Unit)
        }

        override suspend fun performGlobalAction(action: ExploreGlobalAction): Result<Unit> {
            executedActions.add("global(${action.wireValue})")
            return if (failGlobalAction) {
                Result.failure(IllegalStateException("Simulated global action failure"))
            } else {
                Result.success(Unit)
            }
        }
    }

    private class FakeExploreDrive(
        private val scriptedActions: Map<String, String>,
        private var transientUploadFailuresRemaining: Int = 0,
        private var transientPollFailuresRemaining: Int = 0
    ) : ExploreDriveGateway {
        val uploadOrder = mutableListOf<String>()
        val uploadedTexts = linkedMapOf<String, String>()

        override suspend fun listFolders(limit: Int): List<DriveFolder> =
            listOf(DriveFolder("bridge_root", "Agent Bridge"))

        override suspend fun getFolder(folderId: String): DriveFolder =
            DriveFolder(folderId, "Agent Bridge")

        override suspend fun findOrCreateFolder(name: String, parentId: String?): DriveFolder =
            DriveFolder("folder_$name", name)

        override suspend fun createUniqueSessionFolder(
            exploreFolderId: String,
            baseName: String
        ): DriveFolder = DriveFolder("session_$baseName", baseName)

        override suspend fun uploadFile(
            parentId: String,
            fileName: String,
            mimeType: String,
            file: File
        ): String {
            if (transientUploadFailuresRemaining > 0) {
                transientUploadFailuresRemaining--
                throw IOException("Simulated Wi-Fi drop during PNG upload")
            }
            uploadOrder.add(fileName)
            return "file_$fileName"
        }

        override suspend fun uploadText(
            parentId: String,
            fileName: String,
            mimeType: String,
            content: String
        ): String {
            uploadOrder.add(fileName)
            uploadedTexts[fileName] = content
            return "file_$fileName"
        }

        override suspend fun findFileByName(parentId: String, fileName: String): DriveFileRef? {
            if (transientPollFailuresRemaining > 0) {
                transientPollFailuresRemaining--
                throw DriveHttpException(statusCode = 503, responseBody = "Service Unavailable")
            }
            return if (scriptedActions.containsKey(fileName)) {
                DriveFileRef(id = "action_$fileName", name = fileName)
            } else {
                null
            }
        }

        override suspend fun downloadText(fileId: String): String {
            val key = fileId.removePrefix("action_")
            return scriptedActions[key] ?: throw IOException("Missing scripted action $fileId")
        }
    }
}
