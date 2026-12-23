package com.koalamacrobar.overlay

import android.content.Context
import android.content.SharedPreferences

/**
 * SharedPreferences-backed persistence for the floating INSTRUCTIONS pad's screen position
 * and idle transparency setting.
 */
class InstructionsPadPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSavedPosition(): Pair<Int, Int>? {
        if (!prefs.getBoolean(KEY_HAS_POSITION, false)) return null
        return prefs.getInt(KEY_PAD_X, 0) to prefs.getInt(KEY_PAD_Y, 0)
    }

    fun savePosition(x: Int, y: Int) {
        prefs.edit()
            .putBoolean(KEY_HAS_POSITION, true)
            .putInt(KEY_PAD_X, x)
            .putInt(KEY_PAD_Y, y)
            .apply()
    }

    fun clearPosition() {
        prefs.edit()
            .putBoolean(KEY_HAS_POSITION, false)
            .remove(KEY_PAD_X)
            .remove(KEY_PAD_Y)
            .apply()
    }

    var semiTransparentIdle: Boolean
        get() = prefs.getBoolean(KEY_SEMI_TRANSPARENT_IDLE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SEMI_TRANSPARENT_IDLE, value).apply()
        }

    /** When true (default), floating pad only shows while Koala is foreground. */
    var lockPadToKoala: Boolean
        get() = prefs.getBoolean(KEY_LOCK_PAD_TO_KOALA, true)
        set(value) {
            prefs.edit().putBoolean(KEY_LOCK_PAD_TO_KOALA, value).apply()
        }

    companion object {
        private const val PREFS_NAME = "koala_instructions_pad_prefs"
        private const val KEY_HAS_POSITION = "has_position"
        private const val KEY_PAD_X = "pad_x"
        private const val KEY_PAD_Y = "pad_y"
        private const val KEY_SEMI_TRANSPARENT_IDLE = "semi_transparent_idle"
        private const val KEY_LOCK_PAD_TO_KOALA = "lock_pad_to_koala"
    }
}
