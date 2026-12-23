package com.koalamacrobar.sync

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoalaSongReloadRunnerTest {

    private val fastTimeouts = KoalaReloadTimeouts(
        pollIntervalMs = 50L,
        menuTimeoutMs = 200L,
        loadListTimeoutMs = 300L,
        postSelectSettleMs = 100L,
        dialogAndLoadTimeoutMs = 400L,
        verifyTimeoutMs = 150L,
        scrollSettleMs = 50L,
        maxScrollAttempts = 3
    )

    private fun samplePlan(
        target: String = "MarkVMHouse.koala",
        others: List<String> = emptyList()
    ): AutoReloadPlan = AutoReloadPlan(
        targetSongName = target,
        targetDisplayName = KoalaReloadConstants.stripKoalaExtension(target),
        otherUpdatedSongs = others
    )

    private fun sampleReport(
        uploadedForTarget: Boolean = false,
        target: String = "MarkVMHouse.koala"
    ): SyncReport = SyncReport(
        startedAtMs = 1_000L,
        finishedAtMs = 2_000L,
        driveFileCount = 1,
        items = listOf(SyncItemResult(target, SyncOutcome.REPLACED, "updated")),
        uploadItems = if (uploadedForTarget) {
            listOf(InstructionUploadItemResult(target, InstructionUploadOutcome.UPLOADED, "uploaded"))
        } else {
            emptyList()
        }
    )

    private fun mainSampleScreen(bpmText: String? = null): UiTreeSnapshot {
        val nodes = mutableListOf(
            UiNodeSnapshot(text = "SAMPLE", bounds = UiBounds(20, 40, 260, 140)),
            UiNodeSnapshot(text = "SEQUENCE", bounds = UiBounds(280, 40, 560, 140)),
            UiNodeSnapshot(text = "PERFORM", bounds = UiBounds(580, 40, 860, 140)),
            UiNodeSnapshot(contentDescription = "Menu", bounds = UiBounds(920, 40, 1040, 140))
        )
        if (bpmText != null) {
            nodes += UiNodeSnapshot(text = bpmText, bounds = UiBounds(420, 220, 680, 310))
        }
        return UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = nodes,
            screenWidth = 1080,
            screenHeight = 2340
        )
    }

    private fun hamburgerMenuScreen(currentSong: String?): UiTreeSnapshot {
        val nodes = mutableListOf(
            UiNodeSnapshot(text = "NEW", bounds = UiBounds(720, 200, 1020, 300)),
            UiNodeSnapshot(text = "LOAD", bounds = UiBounds(720, 310, 1020, 410)),
            UiNodeSnapshot(text = "SAVE", bounds = UiBounds(720, 420, 1020, 520)),
            UiNodeSnapshot(text = "SETTINGS", bounds = UiBounds(720, 860, 1020, 960))
        )
        if (currentSong != null) {
            nodes += UiNodeSnapshot(text = "Song: $currentSong", bounds = UiBounds(60, 220, 520, 300))
        }
        return UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = nodes,
            screenWidth = 1080,
            screenHeight = 2340
        )
    }

    private fun loadSongScreen(songs: List<String>, scrollable: Boolean = false): UiTreeSnapshot {
        val nodes = mutableListOf(
            UiNodeSnapshot(text = "LOAD SONG", bounds = UiBounds(150, 220, 650, 320)),
            UiNodeSnapshot(text = "X", bounds = UiBounds(820, 220, 910, 310)),
            UiNodeSnapshot(text = "IMPORT SONG", bounds = UiBounds(150, 340, 520, 440)),
            UiNodeSnapshot(text = "Sort: A-Z", bounds = UiBounds(540, 340, 900, 440))
        )
        if (scrollable) {
            nodes += UiNodeSnapshot(
                bounds = UiBounds(140, 460, 920, 2000),
                isScrollable = true
            )
        }
        songs.forEachIndexed { idx, name ->
            val top = 480 + idx * 140
            // Wide row container (left=140, right=920 -> width=780 > 55% of 1080) with delete X on right.
            nodes += UiNodeSnapshot(
                text = "$name\n823.1 kB",
                bounds = UiBounds(140, top, 920, top + 120),
                isClickable = true
            )
            nodes += UiNodeSnapshot(
                text = "X",
                bounds = UiBounds(830, top + 20, 900, top + 100),
                isClickable = true
            )
        }
        return UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = nodes,
            screenWidth = 1080,
            screenHeight = 2340
        )
    }

    private fun saveDiscardDialogScreen(): UiTreeSnapshot = UiTreeSnapshot(
        packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
        nodes = listOf(
            UiNodeSnapshot(text = "SAVE SONG", bounds = UiBounds(240, 1100, 840, 1220)),
            UiNodeSnapshot(text = "DISCARD CHANGES", bounds = UiBounds(240, 1240, 840, 1360)),
            UiNodeSnapshot(text = "CANCEL", bounds = UiBounds(240, 1380, 840, 1500))
        ),
        screenWidth = 1080,
        screenHeight = 2340
    )

    @Test
    fun happyPathNavigatesByNodeTextAndVerifiesBpm() = runTest {
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    // Hamburger node center (980, 90)
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    // LOAD node center (870, 360)
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("OtherBeat", "MarkVMHouse"))
                    // MarkVMHouse row (y=620..740); ensure tap is on left title half, NOT delete X (>=830)
                    y in 620f..740f && x < 700f -> mainSampleScreen(bpmText = "124 BPM")
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Succeeded)
        val ok = result as KoalaReloadResult.Succeeded
        assertEquals(ReloadVerification.Verified("124 BPM"), ok.verification)
        assertFalse(ok.autoDiscardedDirtyState)
        assertEquals(3, driver.taps.size)
        // Confirm row tap stayed safely away from right-side delete X (830..900).
        val rowTapX = driver.taps[2].first
        assertTrue("Row tap x=$rowTapX must stay left of delete X", rowTapX < 500f)
    }

    @Test
    fun reportsUnverifiedWhenReloadCompletesWithoutAccessibleBpmOrName() = runTest {
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("MarkVMHouse"))
                    y in 480f..600f && x < 700f -> mainSampleScreen(bpmText = null)
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Succeeded)
        assertEquals(ReloadVerification.Unverified, (result as KoalaReloadResult.Succeeded).verification)
    }

    @Test
    fun scrollsLoadSongListToFindTargetSong() = runTest {
        var scrolled = false
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    x in 720f..1020f && y in 310f..410f ->
                        loadSongScreen(listOf("Alpha", "Beta"), scrollable = true)
                    scrolled && y in 480f..600f && x < 700f ->
                        mainSampleScreen(bpmText = "128 BPM")
                    else -> screen
                }
            },
            onScroll = {
                scrolled = true
                loadSongScreen(listOf("MarkVMHouse", "Zeta"), scrollable = true)
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Succeeded)
        assertTrue(driver.scrollCount >= 1)
        assertEquals(ReloadVerification.Verified("128 BPM"), (result as KoalaReloadResult.Succeeded).verification)
    }

    @Test
    fun autoDiscardsOnlyWhenSameSongAndInstructionsUploadSucceededInThisSync() = runTest {
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("MarkVMHouse"))
                    y in 480f..600f && x < 700f -> saveDiscardDialogScreen()
                    // DISCARD CHANGES button (240..840, 1240..1360)
                    x in 240f..840f && y in 1240f..1360f -> mainSampleScreen(bpmText = "124 BPM")
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport(uploadedForTarget = true))

        assertTrue(result is KoalaReloadResult.Succeeded)
        val ok = result as KoalaReloadResult.Succeeded
        assertTrue(ok.autoDiscardedDirtyState)
        assertEquals(ReloadVerification.Verified("124 BPM"), ok.verification)
        assertEquals(4, driver.taps.size)
    }

    @Test
    fun stopsAndAsksUserWhenSaveDiscardAppearsWithoutInstructionsUpload() = runTest {
        var discardTapped = false
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("MarkVMHouse"))
                    y in 480f..600f && x < 700f -> saveDiscardDialogScreen()
                    x in 240f..840f && y in 1240f..1360f -> {
                        discardTapped = true
                        mainSampleScreen()
                    }
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport(uploadedForTarget = false))

        assertFalse("DISCARD must NEVER be tapped without instructions upload", discardTapped)
        assertTrue(result is KoalaReloadResult.NeedsUserConfirmation)
        val confirm = result as KoalaReloadResult.NeedsUserConfirmation
        assertEquals(DiscardDenyReason.INSTRUCTIONS_NOT_UPLOADED, confirm.denyReason)
        assertEquals("MarkVMHouse", confirm.currentKoalaSongName)
        assertEquals("Dialog must be left open for Tyler, not backed out", 0, driver.backCount)
    }

    @Test
    fun stopsAndAsksUserWhenSaveDiscardAppearsForDifferentSongOrUnknownSong() = runTest {
        for (openSong in listOf("TylerOtherSong", null)) {
            var discardTapped = false
            val driver = FakeKoalaUiDriver(
                initialScreen = mainSampleScreen(),
                onTap = { screen, x, y ->
                    when {
                        x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen(openSong)
                        x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("MarkVMHouse"))
                        y in 480f..600f && x < 700f -> saveDiscardDialogScreen()
                        x in 240f..840f && y in 1240f..1360f -> {
                            discardTapped = true
                            mainSampleScreen()
                        }
                        else -> screen
                    }
                }
            )

            val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
            val result = runner.reload(samplePlan(), sampleReport(uploadedForTarget = true))

            assertFalse("DISCARD must NEVER be tapped when openSong=$openSong", discardTapped)
            assertTrue(result is KoalaReloadResult.NeedsUserConfirmation)
            val expectedReason = if (openSong == null) {
                DiscardDenyReason.CURRENT_SONG_UNKNOWN
            } else {
                DiscardDenyReason.DIFFERENT_SONG_OPEN
            }
            assertEquals(expectedReason, (result as KoalaReloadResult.NeedsUserConfirmation).denyReason)
        }
    }

    @Test
    fun timesOutCleanlyDismissesModalAndShowsManualLoadError() = runTest {
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("SomeOtherSong"))
                    // Close X button at modal header (820..910, 220..310)
                    x in 820f..910f && y in 220f..310f -> mainSampleScreen()
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan("MissingSong.koala"), sampleReport())

        assertTrue(result is KoalaReloadResult.Failed)
        val failed = result as KoalaReloadResult.Failed
        assertEquals(KoalaReloadConstants.RELOAD_FAILED_OVERLAY_MESSAGE, failed.overlayMessage)
        // Modal was dismissed cleanly via header close X (leaving Koala on main screen).
        assertFalse(KoalaSongReloadRunner.isLoadSongModalVisible(driver.currentScreen))
    }

    @Test
    fun canvasOnlyEmptyTreeNeverBlindTapsSongRowAndReturnsManualLoadError() = runTest {
        val emptyCanvas = UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = emptyList(),
            screenWidth = 1080,
            screenHeight = 2340
        )
        val driver = FakeKoalaUiDriver(
            initialScreen = emptyCanvas,
            onTap = { screen, _, _ -> screen }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Failed)
        assertEquals(
            KoalaReloadConstants.RELOAD_FAILED_OVERLAY_MESSAGE,
            (result as KoalaReloadResult.Failed).overlayMessage
        )
        // Hamburger + LOAD fallback per attempt, retried once; ZERO blind song row taps.
        assertEquals(4, driver.taps.size)
        assertEquals(0, driver.backCount)
    }

    @Test
    fun abortsImmediatelyIfUserSwitchesAwayFromKoalaMidReload() = runTest {
        lateinit var driver: FakeKoalaUiDriver
        driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, _, _ ->
                driver.koalaForeground = false
                screen
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Failed)
        val failed = result as KoalaReloadResult.Failed
        assertTrue("Expected step tag in reason: ${failed.reason}", failed.reason.contains("step=hamburger-menu:"))
        assertFalse("Should not retry after foreground loss: ${failed.reason}", failed.reason.contains("after 1 retry"))
        assertEquals(1, driver.taps.size)
        assertEquals(0, driver.backCount)
    }

    @Test
    fun normalizesToSequenceTabWhenHamburgerAbsentAndRecapturesSnapshot() = runTest {
        val editorWithoutHamburger = UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = listOf(
                UiNodeSnapshot(text = "SAMPLE", bounds = UiBounds(20, 40, 260, 140)),
                UiNodeSnapshot(text = "SEQUENCE", bounds = UiBounds(280, 40, 560, 140)),
                UiNodeSnapshot(text = "PERFORM", bounds = UiBounds(580, 40, 860, 140))
            ),
            screenWidth = 1080,
            screenHeight = 2340
        )
        val sequenceWithAccessibleHamburger = UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = listOf(
                UiNodeSnapshot(text = "SAMPLE", bounds = UiBounds(20, 40, 260, 140)),
                UiNodeSnapshot(text = "SEQUENCE", bounds = UiBounds(280, 40, 560, 140)),
                UiNodeSnapshot(text = "PERFORM", bounds = UiBounds(580, 40, 860, 140)),
                // Placed intentionally away from fallback coords to verify recaptured node tap.
                UiNodeSnapshot(contentDescription = "Menu", bounds = UiBounds(800, 180, 920, 280))
            ),
            screenWidth = 1080,
            screenHeight = 2340
        )

        val driver = FakeKoalaUiDriver(
            initialScreen = editorWithoutHamburger,
            onTap = { screen, x, y ->
                when {
                    // SEQUENCE tab (280..560, 40..140)
                    x in 280f..560f && y in 40f..140f -> sequenceWithAccessibleHamburger
                    // Recaptured accessible hamburger node (800..920, 180..280)
                    x in 800f..920f && y in 180f..280f -> hamburgerMenuScreen("MarkVMHouse")
                    // LOAD node
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("MarkVMHouse"))
                    // Song row
                    y in 480f..600f && x < 700f -> mainSampleScreen(bpmText = "122 BPM")
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue("Expected Succeeded after SEQUENCE normalization, got $result", result is KoalaReloadResult.Succeeded)
        assertEquals(ReloadVerification.Verified("122 BPM"), (result as KoalaReloadResult.Succeeded).verification)
        // SEQUENCE tap + recaptured hamburger node tap + LOAD tap + song row tap
        assertEquals(4, driver.taps.size)
        assertEquals(420f, driver.taps[0].first, 1f)
        assertEquals(860f, driver.taps[1].first, 1f)
    }

    @Test
    fun retriesOnceOnTransientFailureAndSucceedsOnSecondAttempt() = runTest {
        var hamburgerTaps = 0
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> {
                        hamburgerTaps++
                        // First attempt fails to open menu; second attempt opens menu normally.
                        if (hamburgerTaps == 1) screen else hamburgerMenuScreen("MarkVMHouse")
                    }
                    x in 720f..1020f && y in 310f..410f -> loadSongScreen(listOf("MarkVMHouse"))
                    y in 480f..600f && x < 700f -> mainSampleScreen(bpmText = "130 BPM")
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue("Expected Succeeded on 2nd attempt, got $result", result is KoalaReloadResult.Succeeded)
        assertEquals(ReloadVerification.Verified("130 BPM"), (result as KoalaReloadResult.Succeeded).verification)
        assertEquals(2, hamburgerTaps)
    }

    @Test
    fun persistentFailureIncludesStepTagsAndFirstAttemptReason() = runTest {
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, _, _ -> screen }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Failed)
        val failed = result as KoalaReloadResult.Failed
        assertTrue("Expected step=hamburger-menu tag: ${failed.reason}", failed.reason.contains("step=hamburger-menu:"))
        assertTrue("Expected retry summary: ${failed.reason}", failed.reason.contains("(after 1 retry; first: step=hamburger-menu:"))
    }

    @Test
    fun preExistingSaveDiscardDialogNeverAutoDiscardsBeforeSongSelection() = runTest {
        var discardTapped = false
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> hamburgerMenuScreen("MarkVMHouse")
                    // Unexpectedly shows SAVE/DISCARD before LOAD SONG list even opens.
                    x in 720f..1020f && y in 310f..410f -> saveDiscardDialogScreen()
                    x in 240f..840f && y in 1240f..1360f -> {
                        discardTapped = true
                        mainSampleScreen()
                    }
                    else -> screen
                }
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport(uploadedForTarget = true))

        assertFalse("DISCARD must never be tapped before target song row is selected", discardTapped)
        assertTrue(result is KoalaReloadResult.NeedsUserConfirmation)
        assertEquals(0, driver.backCount)
    }

    @Test
    fun waitsForLoadSongModalBeforeMatchingSongNameAndFallsBackToSwipeWhenScrollActionReturnsFalse() = runTest {
        var swiped = false
        val menuWithMatchingLabel = UiTreeSnapshot(
            packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
            nodes = listOf(
                UiNodeSnapshot(text = "NEW", bounds = UiBounds(720, 200, 1020, 300)),
                UiNodeSnapshot(text = "LOAD", bounds = UiBounds(720, 310, 1020, 410)),
                UiNodeSnapshot(text = "SAVE", bounds = UiBounds(720, 420, 1020, 520)),
                // Stray song title on menu screen must NOT be tapped before LOAD SONG opens.
                UiNodeSnapshot(text = "MarkVMHouse", bounds = UiBounds(60, 220, 520, 300))
            ),
            screenWidth = 1080,
            screenHeight = 2340
        )
        var loadTapPolls = 0
        val driver = FakeKoalaUiDriver(
            initialScreen = mainSampleScreen(),
            onTap = { screen, x, y ->
                when {
                    x in 920f..1040f && y in 40f..140f -> menuWithMatchingLabel
                    x in 720f..1020f && y in 310f..410f -> {
                        // Remain on menu for 1 snapshot, then show LOAD SONG modal.
                        loadTapPolls = 1
                        menuWithMatchingLabel
                    }
                    swiped && y in 480f..600f && x < 700f ->
                        mainSampleScreen(bpmText = "BPM: 124.50")
                    else -> screen
                }
            },
            onCapture = { current ->
                if (loadTapPolls == 1) {
                    loadTapPolls = 2
                    current
                } else if (loadTapPolls == 2) {
                    loadTapPolls = 3
                    loadSongScreen(listOf("Alpha", "Beta"), scrollable = true)
                } else {
                    current
                }
            },
            scrollForwardSucceeds = false,
            onSwipe = {
                swiped = true
                loadSongScreen(listOf("MarkVMHouse", "Zeta"), scrollable = true)
            }
        )

        val runner = KoalaSongReloadRunner(driver = driver, timeouts = fastTimeouts, delayFn = {})
        val result = runner.reload(samplePlan(), sampleReport())

        assertTrue(result is KoalaReloadResult.Succeeded)
        val ok = result as KoalaReloadResult.Succeeded
        assertEquals(ReloadVerification.Verified("124.50 BPM"), ok.verification)
        assertTrue("Expected swipe fallback after scrollForward returned false", driver.swipeCount >= 1)
    }

    // ---- Test double -------------------------------------------------------------------

    private class FakeKoalaUiDriver(
        initialScreen: UiTreeSnapshot,
        private val onTap: (UiTreeSnapshot, Float, Float) -> UiTreeSnapshot,
        private val onScroll: (UiTreeSnapshot) -> UiTreeSnapshot = { it },
        private val onSwipe: (UiTreeSnapshot) -> UiTreeSnapshot = onScroll,
        private val onCapture: (UiTreeSnapshot) -> UiTreeSnapshot = { it },
        private val scrollForwardSucceeds: Boolean = true
    ) : KoalaUiDriver {
        var connected: Boolean = true
        var koalaForeground: Boolean = true
        var currentScreen: UiTreeSnapshot = initialScreen
        val taps = mutableListOf<Pair<Float, Float>>()
        var scrollCount: Int = 0
        var swipeCount: Int = 0
        var backCount: Int = 0

        override fun isConnected(): Boolean = connected
        override fun isKoalaForeground(): Boolean = koalaForeground

        override suspend fun captureUiSnapshot(): UiTreeSnapshot? {
            if (!koalaForeground) return null
            currentScreen = onCapture(currentScreen)
            return currentScreen
        }

        override suspend fun tap(x: Float, y: Float): Boolean {
            taps += x to y
            currentScreen = onTap(currentScreen, x, y)
            return true
        }

        override suspend fun scrollForward(node: UiNodeSnapshot?): Boolean {
            scrollCount++
            if (!scrollForwardSucceeds) return false
            currentScreen = onScroll(currentScreen)
            return true
        }

        override suspend fun swipeUpInList(screenWidth: Int, screenHeight: Int): Boolean {
            scrollCount++
            swipeCount++
            currentScreen = onSwipe(currentScreen)
            return true
        }

        override suspend fun performBack(): Boolean {
            backCount++
            return true
        }
    }
}
