package com.koalamacrobar.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PadVisibilityPolicyTest {
    @Test fun lockedHidesOutsideKoalaShowsInside() {
        assertFalse(PadVisibilityPolicy.shouldShow(true, "com.example.chat", InstructionsPadState.Idle))
        assertFalse(PadVisibilityPolicy.shouldShow(true, "com.example.chat", InstructionsPadState.Ready()))
        assertTrue(PadVisibilityPolicy.shouldShow(true, "com.elf.koalasampler", InstructionsPadState.Idle))
    }
    @Test fun unlockedOrUnknownAlwaysShows() {
        assertTrue(PadVisibilityPolicy.shouldShow(false, "com.example.chat", InstructionsPadState.Idle))
        assertTrue(PadVisibilityPolicy.shouldShow(true, null, InstructionsPadState.Idle))
    }
    @Test fun inFlightStatesStayVisible() {
        assertTrue(PadVisibilityPolicy.shouldShow(true, "com.example.chat",
            InstructionsPadState.Recording(elapsedMs = 0L)))
    }
}
