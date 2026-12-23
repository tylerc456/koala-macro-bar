package com.koalamacrobar.overlay

import com.koalamacrobar.data.MacroDefinition
import com.koalamacrobar.data.MacroJsonCodec
import com.koalamacrobar.data.MacroStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PillButtonVisibilityTest {

    private val fourSliceBlue = MacroDefinition(
        id = "4_slice_blue",
        name = "4-Slice Blue",
        shortLabel = "4S Blue",
        steps = listOf(MacroStep(target = "edit_btn", delayMs = 500))
    )

    private val legacyFourSliceBlue = MacroDefinition(
        id = "4_slice_blue_loop",
        name = "4-Slice Blue Loop",
        shortLabel = "4S Blue",
        steps = listOf(MacroStep(target = "edit_btn", delayMs = 350))
    )

    private val customMacro = MacroDefinition(
        id = "normalize_sample",
        name = "Normalize Sample",
        shortLabel = "Norm",
        steps = listOf(MacroStep(target = "edit_btn", delayMs = 300))
    )

    @Test
    fun defaultsHideFourSliceBlueAndCalibrate() {
        val defaults = PillButtonVisibility()
        assertFalse(defaults.showFourSliceBlue)
        assertFalse(defaults.showCalibrate)
    }

    @Test
    fun defaultVisibilityHidesFourSliceBlueAndCollapsesMacroSectionWhenOnlyMacro() {
        val defaults = PillButtonVisibility()

        assertTrue(defaults.visibleMacros(listOf(fourSliceBlue)).isEmpty())
        assertFalse(defaults.shouldShowMacroSection(listOf(fourSliceBlue)))

        assertTrue(defaults.visibleMacros(listOf(legacyFourSliceBlue)).isEmpty())
        assertFalse(defaults.shouldShowMacroSection(listOf(legacyFourSliceBlue)))
    }

    @Test
    fun defaultVisibilityPreservesOtherCustomMacrosInOrder() {
        val defaults = PillButtonVisibility()
        val anotherCustom = customMacro.copy(id = "loop_pad", name = "Loop Pad", shortLabel = "Loop")

        val visible = defaults.visibleMacros(listOf(customMacro, fourSliceBlue, anotherCustom))
        assertEquals(listOf(customMacro, anotherCustom), visible)
        assertTrue(defaults.shouldShowMacroSection(listOf(customMacro, fourSliceBlue)))
    }

    @Test
    fun enablingShowFourSliceBlueRestoresMacroOnPill() {
        val restored = PillButtonVisibility(showFourSliceBlue = true, showCalibrate = true)

        val visible = restored.visibleMacros(listOf(fourSliceBlue, customMacro))
        assertEquals(listOf(fourSliceBlue, customMacro), visible)
        assertTrue(restored.shouldShowMacroSection(listOf(fourSliceBlue)))
        assertTrue(restored.showCalibrate)
    }

    @Test
    fun matchesFourSliceBlueByIdOrLabelCaseInsensitively() {
        val renamedId = fourSliceBlue.copy(id = "custom_id", shortLabel = " 4s blue ", name = "Other")
        val renamedLabel = fourSliceBlue.copy(id = "custom_id", shortLabel = "Chop", name = "4-SLICE BLUE")

        assertTrue(PillButtonVisibility.isFourSliceBlueMacro(renamedId))
        assertTrue(PillButtonVisibility.isFourSliceBlueMacro(renamedLabel))
        assertFalse(PillButtonVisibility.isFourSliceBlueMacro(customMacro))
    }

    @Test
    fun bundledMacrosJsonRetainsFourSliceBlueDataWhilePillHidesItByDefault() {
        val assetFile = listOf(
            File("src/main/assets/macros.json"),
            File("app/src/main/assets/macros.json")
        ).firstOrNull { it.exists() }
        assertTrue("Expected bundled assets/macros.json to exist", assetFile != null)

        val parsed = MacroJsonCodec.parse(assetFile!!.readText(Charsets.UTF_8))
        assertEquals(1, parsed.macros.size)
        assertEquals("4_slice_blue", parsed.macros.first().id)
        assertEquals("4S Blue", parsed.macros.first().shortLabel)

        val defaults = PillButtonVisibility()
        assertTrue(defaults.visibleMacros(parsed.macros).isEmpty())
        assertFalse(defaults.shouldShowMacroSection(parsed.macros))
    }
}
