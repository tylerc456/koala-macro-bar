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

    private class FakeExploreDevice(
        private val width: Int,
        private val height: Int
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

        override suspend fun performBack(): Result<Unit> {
            executedActions.add("back")
            return Result.success(Unit)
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
