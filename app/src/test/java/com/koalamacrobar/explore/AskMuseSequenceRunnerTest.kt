package com.koalamacrobar.explore

import com.koalamacrobar.data.AskMuseConfig
import com.koalamacrobar.data.NormalizedPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskMuseSequenceRunnerTest {

    @Test
    fun matcherPrefersExactLabelMatchAndIgnoresMusicAndMuseum() {
        val candidates = listOf(
            LauncherAppCandidate(
                packageName = "com.google.android.music",
                activityLabel = "Music",
                applicationLabel = "YouTube Music"
            ),
            LauncherAppCandidate(
                packageName = "com.example.museum",
                activityLabel = "Museum Guide",
                applicationLabel = "Museum"
            ),
            LauncherAppCandidate(
                packageName = "com.other.musechat",
                activityLabel = "Muse Chat",
                applicationLabel = "Muse Chat"
            ),
            LauncherAppCandidate(
                packageName = "com.muse.app",
                activityLabel = "Muse",
                applicationLabel = "Muse"
            )
        )

        assertEquals(
            "com.muse.app",
            MuseAppMatcher.findBestPackage(candidates, targetLabel = "Muse")
        )
        assertEquals(
            "com.muse.app",
            MuseAppMatcher.findBestPackage(candidates, targetLabel = "  muse  ")
        )
    }

    @Test
    fun matcherFallsBackToWholeWordPrefixAndRejectsPartialWordsAndSelfPackage() {
        val onlyPartialWords = listOf(
            LauncherAppCandidate("com.music.app", "Music", "Music"),
            LauncherAppCandidate("com.museum.app", "Museum", "Museum"),
            LauncherAppCandidate("com.koalamacrobar", "Muse", "Muse")
        )
        assertNull(
            MuseAppMatcher.findBestPackage(
                candidates = onlyPartialWords,
                targetLabel = "Muse",
                selfPackageName = "com.koalamacrobar"
            )
        )

        val withPrefixWord = onlyPartialWords + LauncherAppCandidate(
            packageName = "com.muse.chat",
            activityLabel = "Muse Chat",
            applicationLabel = "Muse AI"
        )
        assertEquals(
            "com.muse.chat",
            MuseAppMatcher.findBestPackage(
                candidates = withPrefixWord,
                targetLabel = "Muse",
                selfPackageName = "com.koalamacrobar"
            )
        )
    }

    @Test
    fun launchesByPackageWaitsToSettleAndTapsMicOn1080x2340() = runTest {
        val gateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.LaunchedByPackage("com.muse.app"),
            screenW = 1080,
            screenH = 2340
        )
        val recordedDelays = mutableListOf<Long>()
        val runner = AskMuseSequenceRunner(
            gateway = gateway,
            sleepFn = { ms -> recordedDelays.add(ms) }
        )

        val outcome = runner.run(AskMuseConfig())

        assertEquals(
            AskMuseOutcome.Success(
                launchMethod = AskMuseOutcome.LaunchMethod.PACKAGE_INTENT,
                dismissedKeyboard = false
            ),
            outcome
        )
        assertEquals(listOf(1_500L), recordedDelays)
        assertEquals(1, gateway.actions.size)
        val expectedMicX = ExploreJsonCodec.normalizedToPixel(0.895, 1080)
        val expectedMicY = ExploreJsonCodec.normalizedToPixel(0.878, 2340)
        assertEquals("tap($expectedMicX,$expectedMicY)", gateway.actions.single())
    }

    @Test
    fun fallsBackToHomeWaitAndHomeIconTapWhenPackageNotFound() = runTest {
        val gateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.NotFound,
            screenW = 1080,
            screenH = 2340
        )
        val recordedDelays = mutableListOf<Long>()
        val runner = AskMuseSequenceRunner(
            gateway = gateway,
            sleepFn = { ms -> recordedDelays.add(ms) }
        )

        val outcome = runner.run(AskMuseConfig())

        assertEquals(
            AskMuseOutcome.Success(
                launchMethod = AskMuseOutcome.LaunchMethod.HOME_SCREEN_FALLBACK,
                dismissedKeyboard = false
            ),
            outcome
        )
        assertEquals(listOf(1_200L, 1_500L), recordedDelays)

        val expectedIconX = ExploreJsonCodec.normalizedToPixel(0.314, 1080)
        val expectedIconY = ExploreJsonCodec.normalizedToPixel(0.72, 2340)
        val expectedMicX = ExploreJsonCodec.normalizedToPixel(0.895, 1080)
        val expectedMicY = ExploreJsonCodec.normalizedToPixel(0.878, 2340)
        assertEquals(
            listOf(
                "home",
                "tap($expectedIconX,$expectedIconY)",
                "tap($expectedMicX,$expectedMicY)"
            ),
            gateway.actions
        )
    }

    @Test
    fun fallsBackToHomeScreenWhenPackageLaunchFails() = runTest {
        val gateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.Failed("ActivityNotFoundException"),
            screenW = 1080,
            screenH = 2340
        )
        val recordedDelays = mutableListOf<Long>()
        val runner = AskMuseSequenceRunner(
            gateway = gateway,
            sleepFn = { ms -> recordedDelays.add(ms) }
        )

        val outcome = runner.run(AskMuseConfig())

        assertEquals(
            AskMuseOutcome.Success(
                launchMethod = AskMuseOutcome.LaunchMethod.HOME_SCREEN_FALLBACK,
                dismissedKeyboard = false
            ),
            outcome
        )
        assertEquals(listOf(1_200L, 1_500L), recordedDelays)
        assertEquals("home", gateway.actions.first())
        assertEquals(3, gateway.actions.size)
    }

    @Test
    fun dispatchesBackAndWaits600msOnlyWhenKeyboardVisibilityIsDetected() = runTest {
        val gateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.LaunchedByPackage("com.muse.app"),
            screenW = 1080,
            screenH = 2340,
            keyboardVisible = true
        )
        val recordedDelays = mutableListOf<Long>()
        val runner = AskMuseSequenceRunner(
            gateway = gateway,
            sleepFn = { ms -> recordedDelays.add(ms) }
        )

        val outcome = runner.run(AskMuseConfig())

        assertEquals(
            AskMuseOutcome.Success(
                launchMethod = AskMuseOutcome.LaunchMethod.PACKAGE_INTENT,
                dismissedKeyboard = true
            ),
            outcome
        )
        assertEquals(listOf(1_500L, 600L), recordedDelays)
        val expectedMicX = ExploreJsonCodec.normalizedToPixel(0.895, 1080)
        val expectedMicY = ExploreJsonCodec.normalizedToPixel(0.878, 2340)
        assertEquals(
            listOf("back", "tap($expectedMicX,$expectedMicY)"),
            gateway.actions
        )
    }

    @Test
    fun reportsCleanFailureWhenHomeFallbackOrMicTapFails() = runTest {
        val homeFailGateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.NotFound,
            failHome = true
        )
        val homeFailRunner = AskMuseSequenceRunner(gateway = homeFailGateway, sleepFn = {})
        val homeOutcome = homeFailRunner.run(AskMuseConfig())
        assertTrue(homeOutcome is AskMuseOutcome.Failure)
        assertEquals("home", (homeOutcome as AskMuseOutcome.Failure).stage)

        val micFailGateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.LaunchedByPackage("com.muse.app"),
            failTapOnCall = 1
        )
        val micFailRunner = AskMuseSequenceRunner(gateway = micFailGateway, sleepFn = {})
        val micOutcome = micFailRunner.run(AskMuseConfig())
        assertTrue(micOutcome is AskMuseOutcome.Failure)
        assertEquals("mic_tap", (micOutcome as AskMuseOutcome.Failure).stage)
    }

    @Test
    fun honorsCustomEditableCoordinatesAndDelays() = runTest {
        val gateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.NotFound,
            screenW = 1000,
            screenH = 2000
        )
        val recordedDelays = mutableListOf<Long>()
        val runner = AskMuseSequenceRunner(
            gateway = gateway,
            sleepFn = { ms -> recordedDelays.add(ms) }
        )

        val customConfig = AskMuseConfig(
            appLabel = "Muse",
            homeIcon = NormalizedPoint(0.2, 0.5),
            micButton = NormalizedPoint(0.8, 0.9),
            homeSettleDelayMs = 800L,
            appSettleDelayMs = 1_100L
        )
        val outcome = runner.run(customConfig)

        assertTrue(outcome is AskMuseOutcome.Success)
        assertEquals(listOf(800L, 1_100L), recordedDelays)
        assertEquals(
            listOf(
                "home",
                "tap(${ExploreJsonCodec.normalizedToPixel(0.2, 1000)},${ExploreJsonCodec.normalizedToPixel(0.5, 2000)})",
                "tap(${ExploreJsonCodec.normalizedToPixel(0.8, 1000)},${ExploreJsonCodec.normalizedToPixel(0.9, 2000)})"
            ),
            gateway.actions
        )
    }

    @Test
    fun cancellationDuringSettlePropagatesImmediately() = runTest {
        val gateway = FakeAskMuseGateway(
            launchResult = MuseLaunchAttempt.LaunchedByPackage("com.muse.app")
        )
        val runner = AskMuseSequenceRunner(
            gateway = gateway,
            sleepFn = { throw CancellationException("User tapped STOP") }
        )

        var cancelled = false
        try {
            runner.run(AskMuseConfig())
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertFalse(gateway.actions.any { it.startsWith("tap(") })
    }

    private class FakeAskMuseGateway(
        private val launchResult: MuseLaunchAttempt,
        private val screenW: Int = 1080,
        private val screenH: Int = 2340,
        private val keyboardVisible: Boolean = false,
        private val failHome: Boolean = false,
        private val failBack: Boolean = false,
        private val failTapOnCall: Int? = null
    ) : AskMuseGateway {
        val actions = mutableListOf<String>()
        private var tapCount = 0

        override suspend fun launchMuseByPackage(config: AskMuseConfig): MuseLaunchAttempt =
            launchResult

        override fun getScreenBounds(): Pair<Int, Int> = screenW to screenH

        override suspend fun performHome(): Result<Unit> {
            actions.add("home")
            return if (failHome) {
                Result.failure(IllegalStateException("Simulated home failure"))
            } else {
                Result.success(Unit)
            }
        }

        override suspend fun performBack(): Result<Unit> {
            actions.add("back")
            return if (failBack) {
                Result.failure(IllegalStateException("Simulated back failure"))
            } else {
                Result.success(Unit)
            }
        }

        override suspend fun performTap(xPx: Float, yPx: Float): Result<Unit> {
            tapCount++
            actions.add("tap($xPx,$yPx)")
            return if (failTapOnCall == tapCount) {
                Result.failure(IllegalStateException("Simulated tap failure"))
            } else {
                Result.success(Unit)
            }
        }

        override suspend fun isKeyboardVisible(): Boolean = keyboardVisible
    }
}
