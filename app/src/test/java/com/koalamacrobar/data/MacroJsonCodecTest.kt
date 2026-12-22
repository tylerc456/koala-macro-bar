package com.koalamacrobar.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroJsonCodecTest {

    private val defaultSampleJson = """
        {
          "targets": {
            "edit_btn": { "x": 180, "y": 2100 },
            "tools_btn": { "x": 900, "y": 2100 },
            "auto_chop_btn": { "x": 540, "y": 1460 },
            "slices_4": { "x": 360, "y": 1220 },
            "color_blue": { "x": 720, "y": 1640 },
            "loop_toggle": { "x": 540, "y": 1920 }
          },
          "macros": [
            {
              "id": "4_slice_blue_loop",
              "name": "4-Slice Blue Loop",
              "short_label": "4S Blue",
              "steps": [
                { "target": "edit_btn", "delay_ms": 350 },
                { "target": "tools_btn", "delay_ms": 300 },
                { "target": "auto_chop_btn", "delay_ms": 350 },
                { "target": "slices_4", "delay_ms": 300 },
                { "target": "color_blue", "delay_ms": 250 },
                { "target": "loop_toggle", "delay_ms": 150 }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parseAndSerializeRoundTripPreservesOrderAndSteps() {
        val parsed = MacroJsonCodec.parse(defaultSampleJson)

        assertEquals(6, parsed.targets.size)
        assertEquals(TargetPoint(180, 2100), parsed.targets["edit_btn"])
        assertEquals(1, parsed.macros.size)

        val macro = parsed.macros.first()
        assertEquals("4-Slice Blue Loop", macro.name)
        assertEquals("4S Blue", macro.shortLabel)
        assertEquals(6, macro.steps.size)
        assertEquals(350L, macro.steps[0].delayMs)

        val serialized = MacroJsonCodec.serialize(parsed)
        val reparsed = MacroJsonCodec.parse(serialized)
        assertEquals(parsed, reparsed)
        assertEquals(
            setOf("edit_btn", "tools_btn", "auto_chop_btn", "slices_4", "color_blue", "loop_toggle"),
            reparsed.targets.keys
        )
    }

    @Test
    fun resolveStepsMapsTargetsAndUpdatesCoordinates() {
        val parsed = MacroJsonCodec.parse(defaultSampleJson)
        val updated = parsed.withUpdatedTarget("slices_4", TargetPoint(412, 1295))

        val resolved = updated.resolveSteps(updated.macros.first()).getOrThrow()
        assertEquals(6, resolved.size)
        assertEquals("slices_4", resolved[3].targetName)
        assertEquals(412, resolved[3].x)
        assertEquals(1295, resolved[3].y)
        assertEquals(300L, resolved[3].delayMs)
    }

    @Test
    fun resolveStepsFailsCleanlyWhenTargetMissing() {
        val config = MacroConfig(
            targets = mapOf("edit_btn" to TargetPoint(100, 200)),
            macros = listOf(
                MacroDefinition(
                    id = "broken",
                    name = "Broken Macro",
                    shortLabel = "Broken",
                    steps = listOf(
                        MacroStep(target = "edit_btn", delayMs = 100),
                        MacroStep(target = "missing_btn", delayMs = 100)
                    )
                )
            )
        )

        val result = config.resolveSteps(config.macros.first())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("missing_btn") == true)
    }
}
