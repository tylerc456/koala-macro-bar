package com.koalamacrobar.explore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExploreBannerPolicyTest {

    @Test
    fun padSessionsSuppressExploreBannerAndLifecycleToastsByDefault() {
        assertFalse(ExploreBannerPolicy.DEFAULT_SHOW_BANNER_FOR_PAD_SESSIONS)
        assertFalse(
            ExploreBannerPolicy.shouldShowBanner(
                origin = ExploreSessionOrigin.INSTRUCTIONS_PAD,
                showBannerForPadSessions = false
            )
        )
        assertFalse(
            ExploreBannerPolicy.shouldShowLifecycleToasts(
                origin = ExploreSessionOrigin.INSTRUCTIONS_PAD,
                showBannerForPadSessions = false
            )
        )
    }

    @Test
    fun padSessionsShowExploreBannerWhenSettingIsReEnabled() {
        assertTrue(
            ExploreBannerPolicy.shouldShowBanner(
                origin = ExploreSessionOrigin.INSTRUCTIONS_PAD,
                showBannerForPadSessions = true
            )
        )
        assertTrue(
            ExploreBannerPolicy.shouldShowLifecycleToasts(
                origin = ExploreSessionOrigin.INSTRUCTIONS_PAD,
                showBannerForPadSessions = true
            )
        )
    }

    @Test
    fun explicitExploreAndAskSessionsAlwaysShowBannerRegardlessOfPadSetting() {
        val explicitOrigins = listOf(
            ExploreSessionOrigin.EXPLICIT_EXPLORE,
            ExploreSessionOrigin.VOICE_ASK,
            ExploreSessionOrigin.LEGACY_ASK
        )
        for (origin in explicitOrigins) {
            assertTrue(
                "Expected banner shown for $origin when pad setting is false",
                ExploreBannerPolicy.shouldShowBanner(origin, showBannerForPadSessions = false)
            )
            assertTrue(
                "Expected banner shown for $origin when pad setting is true",
                ExploreBannerPolicy.shouldShowBanner(origin, showBannerForPadSessions = true)
            )
            assertTrue(
                "Expected lifecycle toasts shown for $origin",
                ExploreBannerPolicy.shouldShowLifecycleToasts(origin, showBannerForPadSessions = false)
            )
        }
    }

    @Test
    fun sessionOriginWireValuesRoundTripAndFallbackSafely() {
        for (origin in ExploreSessionOrigin.entries) {
            assertEquals(origin, ExploreSessionOrigin.fromWireValue(origin.wireValue))
            assertEquals(origin, ExploreSessionOrigin.fromWireValue("  ${origin.wireValue.uppercase()}  "))
        }
        assertEquals(ExploreSessionOrigin.EXPLICIT_EXPLORE, ExploreSessionOrigin.fromWireValue(null))
        assertEquals(ExploreSessionOrigin.EXPLICIT_EXPLORE, ExploreSessionOrigin.fromWireValue(""))
        assertEquals(ExploreSessionOrigin.EXPLICIT_EXPLORE, ExploreSessionOrigin.fromWireValue("unknown_origin"))
    }

    @Test
    fun sessionManagerTracksAndResetsBannerVisibilityAndOrigin() {
        ExploreSessionManager.resetToIdle()
        assertFalse(ExploreSessionManager.isBannerVisible.value)
        assertNull(ExploreSessionManager.sessionOrigin.value)

        ExploreSessionManager.setSessionOrigin(ExploreSessionOrigin.INSTRUCTIONS_PAD)
        ExploreSessionManager.setBannerVisible(false)
        ExploreSessionManager.updateState(
            ExploreState.Running(sessionId = "2026-12-23-0700", step = 1, phase = "Waiting for Mark")
        )
        assertTrue(ExploreSessionManager.isRunning.value)
        assertFalse(ExploreSessionManager.isBannerVisible.value)
        assertEquals(ExploreSessionOrigin.INSTRUCTIONS_PAD, ExploreSessionManager.sessionOrigin.value)

        // Ending session clears running, banner visibility, and origin cleanly.
        ExploreSessionManager.setBannerVisible(true)
        ExploreSessionManager.updateState(
            ExploreState.Ended(sessionId = "2026-12-23-0700", totalSteps = 1, reason = "Done")
        )
        assertFalse(ExploreSessionManager.isRunning.value)
        assertFalse(ExploreSessionManager.isBannerVisible.value)
        assertNull(ExploreSessionManager.sessionOrigin.value)
    }
}
