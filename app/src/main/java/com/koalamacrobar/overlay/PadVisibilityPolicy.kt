package com.koalamacrobar.overlay

import com.koalamacrobar.sync.KoalaReloadConstants

/** Pure decision: should the floating pad be visible for this foreground app/state? */
object PadVisibilityPolicy {
    fun shouldShow(
        lockToKoala: Boolean,
        foregroundPackage: String?,
        state: InstructionsPadState
    ): Boolean {
        if (!lockToKoala) return true
        // Unknown foreground (accessibility not yet reported): keep visible.
        if (foregroundPackage.isNullOrBlank()) return true
        if (KoalaReloadConstants.isKoalaPackage(foregroundPackage)) return true
        // Never strand an in-flight recording/upload/sync without its stop/status pad.
        return state is InstructionsPadState.Recording ||
            state is InstructionsPadState.Uploading ||
            state is InstructionsPadState.SyncingBeforeRecord ||
            state is InstructionsPadState.SyncingAndReloading
    }
}
