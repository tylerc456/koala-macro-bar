package com.koalamacrobar.overlay

import android.content.Context
import android.content.SharedPreferences
import com.koalamacrobar.data.MacroDefinition

/**
 * Visibility configuration for optional buttons on the floating overlay pill.
 *
 * Both 4S Blue and CAL default to hidden (`false`) so the floating pill stays compact, while
 * keeping underlying macro execution, `macros.json` data, and Calibration Mode intact and
 * easy to restore later.
 */
data class PillButtonVisibility(
    val showFourSliceBlue: Boolean = DEFAULT_SHOW_FOUR_SLICE_BLUE,
    val showCalibrate: Boolean = DEFAULT_SHOW_CALIBRATE
) {
    /**
     * Filters [macros] for rendering on the floating pill, preserving order.
     * Hides the built-in 4S Blue macro when [showFourSliceBlue] is false, while leaving any
     * other custom macros visible.
     */
    fun visibleMacros(macros: List<MacroDefinition>): List<MacroDefinition> {
        if (showFourSliceBlue) return macros
        return macros.filterNot { isFourSliceBlueMacro(it) }
    }

    fun shouldShowMacroSection(macros: List<MacroDefinition>): Boolean {
        return visibleMacros(macros).isNotEmpty()
    }

    companion object {
        const val DEFAULT_SHOW_FOUR_SLICE_BLUE = false
        const val DEFAULT_SHOW_CALIBRATE = false

        private val FOUR_SLICE_BLUE_IDS = setOf("4_slice_blue", "4_slice_blue_loop")
        private val FOUR_SLICE_BLUE_LABELS = setOf(
            "4s blue",
            "4-slice blue",
            "4-slice blue loop"
        )

        fun isFourSliceBlueMacro(macro: MacroDefinition): Boolean {
            val id = macro.id.trim().lowercase()
            val shortLabel = macro.shortLabel.trim().lowercase()
            val name = macro.name.trim().lowercase()
            return id in FOUR_SLICE_BLUE_IDS ||
                shortLabel in FOUR_SLICE_BLUE_LABELS ||
                name in FOUR_SLICE_BLUE_LABELS
        }
    }
}

/**
 * SharedPreferences-backed visibility flags for optional floating pill buttons.
 * Defaults to hiding 4S Blue and CAL; flip either flag to `true` to show them again.
 */
class PillPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var showFourSliceBlue: Boolean
        get() = prefs.getBoolean(
            KEY_SHOW_FOUR_SLICE_BLUE,
            PillButtonVisibility.DEFAULT_SHOW_FOUR_SLICE_BLUE
        )
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_FOUR_SLICE_BLUE, value).apply()
        }

    var showCalibrate: Boolean
        get() = prefs.getBoolean(
            KEY_SHOW_CALIBRATE,
            PillButtonVisibility.DEFAULT_SHOW_CALIBRATE
        )
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_CALIBRATE, value).apply()
        }

    fun currentVisibility(): PillButtonVisibility = PillButtonVisibility(
        showFourSliceBlue = showFourSliceBlue,
        showCalibrate = showCalibrate
    )

    companion object {
        private const val PREFS_NAME = "koala_pill_prefs"
        private const val KEY_SHOW_FOUR_SLICE_BLUE = "show_four_slice_blue"
        private const val KEY_SHOW_CALIBRATE = "show_calibrate"
    }
}
