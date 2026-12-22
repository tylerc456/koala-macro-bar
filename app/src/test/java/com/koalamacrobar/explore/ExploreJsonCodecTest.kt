package com.koalamacrobar.explore

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ExploreJsonCodecTest {

    @Test
    fun stepFileNamesAreZeroPaddedToThreeDigits() {
        assertEquals("step-001.png", ExploreJsonCodec.stepScreenshotFileName(1))
        assertEquals("step-001.json", ExploreJsonCodec.stepMetadataFileName(1))
        assertEquals("step-001-action.json", ExploreJsonCodec.stepActionFileName(1))
        assertEquals("step-042.png", ExploreJsonCodec.stepScreenshotFileName(42))
        assertEquals("step-200-action.json", ExploreJsonCodec.stepActionFileName(200))
    }

    @Test
    fun serializeStepMetadataMatchesProtocolSchema() {
        val meta = ExploreStepMetadata(
            step = 7,
            screenW = 1080,
            screenH = 2400,
            lastAction = "tap edit_btn",
            timestamp = "2026-12-22T05:30:00Z"
        )
        val parsed = JSONObject(ExploreJsonCodec.serializeStepMetadata(meta))
        assertEquals(7, parsed.getInt("step"))
        assertEquals(1080, parsed.getInt("screen_w"))
        assertEquals(2400, parsed.getInt("screen_h"))
        assertEquals("tap edit_btn", parsed.getString("last_action"))
        assertEquals("2026-12-22T05:30:00Z", parsed.getString("timestamp"))
        assertEquals(false, parsed.has("instruction"))
    }

    @Test
    fun serializeStepMetadataIncludesInstructionOnlyWhenPresent() {
        val withInstruction = ExploreStepMetadata(
            step = 1,
            screenW = 1080,
            screenH = 2400,
            lastAction = "start",
            timestamp = "2026-12-22T05:30:00Z",
            instruction = "  Chop pad 1 into 4 blue slices  "
        )
        val parsedWith = JSONObject(ExploreJsonCodec.serializeStepMetadata(withInstruction))
        assertEquals("Chop pad 1 into 4 blue slices", parsedWith.getString("instruction"))

        val withBlank = withInstruction.copy(instruction = "   ")
        val parsedBlank = JSONObject(ExploreJsonCodec.serializeStepMetadata(withBlank))
        assertEquals(false, parsedBlank.has("instruction"))
    }

    @Test
    fun serializeSessionLogLogsInstructionAndItsAbsence() {
        val withInstruction = ExploreSessionLog(
            sessionId = "2026-12-22-0700",
            startedAt = "2026-12-22T07:00:00Z",
            instruction = "Open Koala settings and enable MIDI"
        )
        val parsedWith = JSONObject(ExploreJsonCodec.serializeSessionLog(withInstruction))
        assertEquals("Open Koala settings and enable MIDI", parsedWith.getString("instruction"))

        val withoutInstruction = ExploreSessionLog(
            sessionId = "2026-12-22-0701",
            startedAt = "2026-12-22T07:01:00Z",
            instruction = null
        )
        val parsedWithout = JSONObject(ExploreJsonCodec.serializeSessionLog(withoutInstruction))
        assertEquals(true, parsedWithout.has("instruction"))
        assertEquals(true, parsedWithout.isNull("instruction"))
    }

    @Test
    fun parseActionSupportsAllActionsAndDefaults() {
        val tap = ExploreJsonCodec.parseAction(
            """
            {
              "action": "tap",
              "x": 0.25,
              "y": 0.75,
              "element": "edit_btn",
              "reason": "Inspect edit screen",
              "delay_after_ms": 950
            }
            """.trimIndent()
        )
        assertEquals(ExploreActionType.TAP, tap.action)
        assertEquals(0.25, tap.x!!, 1e-6)
        assertEquals(0.75, tap.y!!, 1e-6)
        assertEquals("edit_btn", tap.element)
        assertEquals("Inspect edit screen", tap.reason)
        assertEquals(950L, tap.delayAfterMs)
        assertEquals("tap edit_btn", tap.formatLastAction())

        val back = ExploreJsonCodec.parseAction("""{"action": "back"}""")
        assertEquals(ExploreActionType.BACK, back.action)
        assertNull(back.x)
        assertNull(back.y)
        assertEquals(ExploreConstants.DEFAULT_DELAY_AFTER_MS, back.delayAfterMs)
        assertEquals("back", back.formatLastAction())

        val done = ExploreJsonCodec.parseAction("""{"action": "done", "reason": "Finished"}""")
        assertEquals(ExploreActionType.DONE, done.action)
        assertEquals("Finished", done.reason)

        val stop = ExploreJsonCodec.parseAction("""{"action": "stop"}""")
        assertEquals(ExploreActionType.STOP, stop.action)
    }

    @Test
    fun parseActionSupportsSwipeAndClampsDuration() {
        val swipe = ExploreJsonCodec.parseAction(
            """
            {
              "action": "swipe",
              "x1": 0.5,
              "y1": 0.98,
              "x2": 0.5,
              "y2": 0.25,
              "duration_ms": 450,
              "element": "home_gesture",
              "reason": "Swipe up from bottom edge",
              "delay_after_ms": 1000
            }
            """.trimIndent()
        )
        assertEquals(ExploreActionType.SWIPE, swipe.action)
        assertEquals(0.5, swipe.x1!!, 1e-6)
        assertEquals(0.98, swipe.y1!!, 1e-6)
        assertEquals(0.5, swipe.x2!!, 1e-6)
        assertEquals(0.25, swipe.y2!!, 1e-6)
        assertEquals(450L, swipe.durationMs)
        assertNull(swipe.x)
        assertNull(swipe.y)
        assertNull(swipe.globalAction)
        assertEquals("home_gesture", swipe.element)
        assertEquals("Swipe up from bottom edge", swipe.reason)
        assertEquals(1000L, swipe.delayAfterMs)
        assertEquals("swipe home_gesture", swipe.formatLastAction())

        val defaultDuration = ExploreJsonCodec.parseAction(
            """{"action": "swipe", "x1": 0.0, "y1": 1.0, "x2": 1.0, "y2": 0.0}"""
        )
        assertEquals(ExploreConstants.DEFAULT_SWIPE_DURATION_MS, defaultDuration.durationMs)
        assertEquals("swipe", defaultDuration.formatLastAction())

        val clampedLow = ExploreJsonCodec.parseAction(
            """{"action": "swipe", "x1": 0.1, "y1": 0.9, "x2": 0.1, "y2": 0.2, "duration_ms": 10}"""
        )
        assertEquals(ExploreConstants.MIN_SWIPE_DURATION_MS, clampedLow.durationMs)

        val clampedNegative = ExploreJsonCodec.parseAction(
            """{"action": "swipe", "x1": 0.1, "y1": 0.9, "x2": 0.1, "y2": 0.2, "duration_ms": -50}"""
        )
        assertEquals(ExploreConstants.MIN_SWIPE_DURATION_MS, clampedNegative.durationMs)

        val clampedHigh = ExploreJsonCodec.parseAction(
            """{"action": "swipe", "x1": 0.1, "y1": 0.9, "x2": 0.1, "y2": 0.2, "duration_ms": 5000}"""
        )
        assertEquals(ExploreConstants.MAX_SWIPE_DURATION_MS, clampedHigh.durationMs)

        val exactMin = ExploreJsonCodec.parseAction(
            """{"action": "swipe", "x1": 0.2, "y1": 0.8, "x2": 0.2, "y2": 0.2, "duration_ms": 50}"""
        )
        assertEquals(50L, exactMin.durationMs)

        val exactMax = ExploreJsonCodec.parseAction(
            """{"action": "swipe", "x1": 0.2, "y1": 0.8, "x2": 0.2, "y2": 0.2, "duration_ms": 2000}"""
        )
        assertEquals(2000L, exactMax.durationMs)
    }

    @Test
    fun parseActionSupportsAllGlobalActions() {
        val cases = listOf(
            "home" to ExploreGlobalAction.HOME,
            "recents" to ExploreGlobalAction.RECENTS,
            "notifications" to ExploreGlobalAction.NOTIFICATIONS,
            "quick_settings" to ExploreGlobalAction.QUICK_SETTINGS,
            " HOME " to ExploreGlobalAction.HOME
        )
        for ((wire, expected) in cases) {
            val action = ExploreJsonCodec.parseAction(
                """{"action": "global", "global_action": "$wire", "reason": "switch app"}"""
            )
            assertEquals(ExploreActionType.GLOBAL, action.action)
            assertEquals(expected, action.globalAction)
            assertNull(action.x)
            assertNull(action.y)
            assertNull(action.x1)
            assertNull(action.durationMs)
            assertEquals("global ${expected.wireValue}", action.formatLastAction())
            assertEquals("switch app", action.reason)
            assertEquals(ExploreConstants.DEFAULT_DELAY_AFTER_MS, action.delayAfterMs)
        }
    }

    @Test
    fun parseActionRejectsInvalidCoordinatesOrUnknownAction() {
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action": "tap", "x": 1.2, "y": 0.5}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action": "long_press", "x": 0.5}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action": "pinch", "x": 0.5, "y": 0.5}""")
        }
    }

    @Test
    fun parseActionRejectsInvalidSwipeValues() {
        val invalidSwipes = listOf(
            """{"action": "swipe", "x": 0.5, "y": 0.5}""",
            """{"action": "swipe", "y1": 0.8, "x2": 0.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "x2": 0.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "y1": 0.8, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "y1": 0.8, "x2": 0.5}""",
            """{"action": "swipe", "x1": null, "y1": 0.8, "x2": 0.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": -0.01, "y1": 0.8, "x2": 0.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "y1": 1.01, "x2": 0.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "y1": 0.8, "x2": 1.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "y1": 0.8, "x2": 0.5, "y2": -0.5}""",
            """{"action": "swipe", "x1": "0.5", "y1": 0.8, "x2": 0.5, "y2": 0.2}""",
            """{"action": "swipe", "x1": 0.5, "y1": 0.8, "x2": 0.5, "y2": true}""",
            """{"action": "swipe", "x1": 0.5, "y1": 0.8, "x2": 0.5, "y2": 0.2, "duration_ms": "fast"}"""
        )
        for (payload in invalidSwipes) {
            assertThrows("Expected rejection for: $payload", IllegalArgumentException::class.java) {
                ExploreJsonCodec.parseAction(payload)
            }
        }
    }

    @Test
    fun parseActionRejectsInvalidGlobalActions() {
        val invalidGlobals = listOf(
            """{"action": "global"}""",
            """{"action": "global", "global_action": null}""",
            """{"action": "global", "global_action": ""}""",
            """{"action": "global", "global_action": "   "}""",
            """{"action": "global", "global_action": 123}""",
            """{"action": "global", "global_action": true}""",
            """{"action": "global", "global_action": "back"}""",
            """{"action": "global", "global_action": "power"}""",
            """{"action": "global", "global_action": "lock_screen"}""",
            """{"action": "global", "global_action": "unknown"}"""
        )
        for (payload in invalidGlobals) {
            assertThrows("Expected rejection for: $payload", IllegalArgumentException::class.java) {
                ExploreJsonCodec.parseAction(payload)
            }
        }
    }

    @Test
    fun serializeSessionLogIncludesSwipeAndGlobalFields() {
        val log = ExploreSessionLog(
            sessionId = "2026-12-22-0600",
            startedAt = "2026-12-22T06:00:00Z",
            steps = listOf(
                ExploreLogEntry(
                    step = 1,
                    action = "swipe",
                    element = "home_gesture",
                    x1 = 0.5,
                    y1 = 0.98,
                    x2 = 0.5,
                    y2 = 0.3,
                    durationMs = 300L,
                    screenW = 1080,
                    screenH = 2400,
                    timestamp = "2026-12-22T06:00:01Z"
                ),
                ExploreLogEntry(
                    step = 2,
                    action = "global",
                    globalAction = "recents",
                    screenW = 1080,
                    screenH = 2400,
                    timestamp = "2026-12-22T06:00:02Z"
                )
            )
        )
        val parsed = JSONObject(ExploreJsonCodec.serializeSessionLog(log))
        val steps = parsed.getJSONArray("steps")
        val swipeEntry = steps.getJSONObject(0)
        assertEquals(0.5, swipeEntry.getDouble("x1"), 1e-6)
        assertEquals(0.98, swipeEntry.getDouble("y1"), 1e-6)
        assertEquals(0.5, swipeEntry.getDouble("x2"), 1e-6)
        assertEquals(0.3, swipeEntry.getDouble("y2"), 1e-6)
        assertEquals(300L, swipeEntry.getLong("duration_ms"))
        assertEquals(false, swipeEntry.has("global_action"))

        val globalEntry = steps.getJSONObject(1)
        assertEquals("recents", globalEntry.getString("global_action"))
        assertEquals(false, globalEntry.has("x1"))
        assertEquals(false, globalEntry.has("duration_ms"))
        assertEquals(false, globalEntry.has("sub_actions"))
        assertEquals(false, globalEntry.has("interrupted"))
    }

    @Test
    fun parseActionSupportsValidBatchAndClampsDelays() {
        val batch = ExploreJsonCodec.parseAction(
            """
            {
              "action": "batch",
              "element": "open_waveform_home",
              "reason": "Open edit waveform menu then return home",
              "steps": [
                {"action": "tap", "x": 0.85, "y": 0.425, "element": "edit_btn", "delay_after_ms": 500},
                {"action": "long_press", "x": 0.2, "y": 0.3, "element": "pad_1", "delay_after_ms": -10},
                {"action": "swipe", "x1": 0.5, "y1": 0.8, "x2": 0.5, "y2": 0.2, "duration_ms": 4000, "delay_after_ms": 99999},
                {"action": "back"},
                {"action": "global", "global_action": "home", "delay_after_ms": 1000}
              ]
            }
            """.trimIndent()
        )
        assertEquals(ExploreActionType.BATCH, batch.action)
        assertEquals("open_waveform_home", batch.element)
        assertEquals("Open edit waveform menu then return home", batch.reason)
        assertEquals("batch open_waveform_home", batch.formatLastAction())
        assertEquals(0L, batch.delayAfterMs)
        assertEquals(5, batch.steps.size)

        val s0 = batch.steps[0]
        assertEquals(ExploreActionType.TAP, s0.action)
        assertEquals(0.85, s0.x!!, 1e-6)
        assertEquals(0.425, s0.y!!, 1e-6)
        assertEquals("edit_btn", s0.element)
        assertEquals(500L, s0.delayAfterMs)

        val s1 = batch.steps[1]
        assertEquals(ExploreActionType.LONG_PRESS, s1.action)
        assertEquals(0L, s1.delayAfterMs)

        val s2 = batch.steps[2]
        assertEquals(ExploreActionType.SWIPE, s2.action)
        assertEquals(ExploreConstants.MAX_SWIPE_DURATION_MS, s2.durationMs)
        assertEquals(ExploreConstants.MAX_DELAY_AFTER_MS, s2.delayAfterMs)

        val s3 = batch.steps[3]
        assertEquals(ExploreActionType.BACK, s3.action)
        assertEquals(ExploreConstants.DEFAULT_DELAY_AFTER_MS, s3.delayAfterMs)

        val s4 = batch.steps[4]
        assertEquals(ExploreActionType.GLOBAL, s4.action)
        assertEquals(ExploreGlobalAction.HOME, s4.globalAction)
        assertEquals(1000L, s4.delayAfterMs)

        val unlabeled = ExploreJsonCodec.parseAction(
            """{"action": "batch", "delay_after_ms": 250, "steps": [{"action": "back"}]}"""
        )
        assertEquals("batch", unlabeled.formatLastAction())
        assertEquals(250L, unlabeled.delayAfterMs)

        val fiftySteps = (1..ExploreConstants.MAX_BATCH_STEPS)
            .joinToString(",") { """{"action":"back","delay_after_ms":0}""" }
        val maxBatch = ExploreJsonCodec.parseAction("""{"action":"batch","steps":[$fiftySteps]}""")
        assertEquals(ExploreConstants.MAX_BATCH_STEPS, maxBatch.steps.size)
    }

    @Test
    fun parseActionRejectsEmptyOrMalformedBatchSteps() {
        val invalidBatches = listOf(
            """{"action": "batch"}""",
            """{"action": "batch", "steps": null}""",
            """{"action": "batch", "steps": []}""",
            """{"action": "batch", "steps": "tap"}""",
            """{"action": "batch", "steps": [123]}""",
            """{"action": "batch", "steps": [{}]}""",
            """{"action": "batch", "steps": [{"action": "tap", "x": 1.5, "y": 0.5}]}""",
            """{"action": "batch", "steps": [{"action": "global", "global_action": "invalid"}]}"""
        )
        for (payload in invalidBatches) {
            assertThrows("Expected rejection for: $payload", IllegalArgumentException::class.java) {
                ExploreJsonCodec.parseAction(payload)
            }
        }
    }

    @Test
    fun parseActionRejectsBatchWithMoreThanFiftySteps() {
        val fiftyOneSteps = (1..(ExploreConstants.MAX_BATCH_STEPS + 1))
            .joinToString(",") { """{"action":"back"}""" }
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action":"batch","steps":[$fiftyOneSteps]}""")
        }
    }

    @Test
    fun parseActionRejectsNestedBatchInsideSteps() {
        val payload = """
            {
              "action": "batch",
              "element": "outer",
              "steps": [
                {"action": "back"},
                {
                  "action": "batch",
                  "element": "inner",
                  "steps": [{"action": "back"}]
                }
              ]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction(payload)
        }
    }

    @Test
    fun parseActionRejectsDoneAndStopInsideBatchSteps() {
        val withDone = """
            {
              "action": "batch",
              "steps": [
                {"action": "tap", "x": 0.5, "y": 0.5},
                {"action": "done", "reason": "finish"}
              ]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction(withDone)
        }

        val withStop = """
            {
              "action": "batch",
              "steps": [
                {"action": "stop", "reason": "halt"}
              ]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction(withStop)
        }
    }

    @Test
    fun serializeSessionLogIncludesBatchSubActionsAndInterruptionMetadata() {
        val log = ExploreSessionLog(
            sessionId = "2026-12-22-0615",
            startedAt = "2026-12-22T06:15:00Z",
            steps = listOf(
                ExploreLogEntry(
                    step = 1,
                    action = "batch",
                    element = "open_menu",
                    reason = "Open menu sequence",
                    subActions = listOf(
                        ExploreBatchSubActionLog(
                            index = 0,
                            action = "tap",
                            element = "edit_btn",
                            x = 0.85,
                            y = 0.425,
                            delayAfterMs = 500L,
                            timestamp = "2026-12-22T06:15:01Z",
                            status = "ok"
                        )
                    ),
                    interrupted = true,
                    interruptedAtIndex = 1,
                    screenW = 1080,
                    screenH = 2400,
                    timestamp = "2026-12-22T06:15:02Z",
                    status = "interrupted"
                )
            )
        )
        val parsed = JSONObject(ExploreJsonCodec.serializeSessionLog(log))
        val batchEntry = parsed.getJSONArray("steps").getJSONObject(0)
        assertEquals("batch", batchEntry.getString("action"))
        assertEquals("open_menu", batchEntry.getString("element"))
        assertEquals(true, batchEntry.getBoolean("interrupted"))
        assertEquals(1, batchEntry.getInt("interrupted_at_index"))
        assertEquals("interrupted", batchEntry.getString("status"))
        val subActions = batchEntry.getJSONArray("sub_actions")
        assertEquals(1, subActions.length())
        assertEquals(0, subActions.getJSONObject(0).getInt("index"))
        assertEquals("tap", subActions.getJSONObject(0).getString("action"))
        assertEquals("edit_btn", subActions.getJSONObject(0).getString("element"))
        assertEquals(0.85, subActions.getJSONObject(0).getDouble("x"), 1e-6)
        assertEquals(500L, subActions.getJSONObject(0).getLong("delay_after_ms"))
    }

    @Test
    fun extractFolderIdHandlesRawIdAndDriveUrls() {
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz",
            ExploreJsonCodec.extractFolderId("1AbCdEfGhIjKlMnOpQrStUvWxYz")
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz",
            ExploreJsonCodec.extractFolderId(
                "https://drive.google.com/drive/folders/1AbCdEfGhIjKlMnOpQrStUvWxYz?usp=sharing"
            )
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz",
            ExploreJsonCodec.extractFolderId(
                "https://drive.google.com/open?id=1AbCdEfGhIjKlMnOpQrStUvWxYz"
            )
        )
    }

    @Test
    fun normalizedToPixelClampsWithinScreenBounds() {
        assertEquals(0f, ExploreJsonCodec.normalizedToPixel(0.0, 1080), 0.01f)
        assertEquals(539.5f, ExploreJsonCodec.normalizedToPixel(0.5, 1080), 0.01f)
        assertEquals(1079f, ExploreJsonCodec.normalizedToPixel(1.0, 1080), 0.01f)
    }
}
