package com.koalamacrobar.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PadVisibilityPolicyTest {
    @Test fun lockedHidesOutsideKoalaShowsInside() {
        val err = InstructionsPadState.Error(
            message = "fail",
            kind = PadErrorKind.UPLOAD_FAILED,
            retryAction = PadRetryAction.UPLOAD_RECORDING
        )
        assertFalse(PadVisibilityPolicy.shouldShow(true, "com.example.chat", InstructionsPadState.Idle))
        assertFalse(PadVisibilityPolicy.shouldShow(true, "com.example.chat", InstructionsPadState.Working()))
        assertFalse(PadVisibilityPolicy.shouldShow(true, "com.example.chat", InstructionsPadState.Ready()))
        assertFalse(PadVisibilityPolicy.shouldShow(true, "com.example.chat", err))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "com.elf.koalasampler", InstructionsPadState.Idle))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "com.elf.koalasampler", InstructionsPadState.Working()))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "com.elf.koalasampler", InstructionsPadState.Ready()))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "com.elf.koalasampler", err))
    }

    @Test fun unlockedOrUnknownAlwaysShows() {
        assertTrue(PadVisibilityPolicy.shouldShow(false, "com.example.chat", InstructionsPadState.Idle))
        assertTrue(PadVisibilityPolicy.shouldShow(true, null, InstructionsPadState.Idle))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "", InstructionsPadState.Idle))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "   ", InstructionsPadState.Idle))
    }

    @Test fun allInFlightStatesStayVisibleOutsideKoala() {
        assertTrue(
            PadVisibilityPolicy.shouldShow(
                true,
                "com.example.chat",
                InstructionsPadState.SyncingBeforeRecord()
            )
        )
        assertTrue(
            PadVisibilityPolicy.shouldShow(
                true,
                "com.example.chat",
                InstructionsPadState.Recording(elapsedMs = 0L)
            )
        )
        assertTrue(
            PadVisibilityPolicy.shouldShow(
                true,
                "com.example.chat",
                InstructionsPadState.Uploading(phase = "Uploading", durationMs = 1_000L)
            )
        )
        assertTrue(
            PadVisibilityPolicy.shouldShow(
                true,
                "com.example.chat",
                InstructionsPadState.SyncingAndReloading(isReloading = true)
            )
        )
    }
}
