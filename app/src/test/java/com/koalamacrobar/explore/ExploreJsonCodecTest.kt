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
    fun parseActionRejectsInvalidCoordinatesOrUnknownAction() {
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action": "tap", "x": 1.2, "y": 0.5}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action": "long_press", "x": 0.5}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExploreJsonCodec.parseAction("""{"action": "swipe", "x": 0.5, "y": 0.5}""")
        }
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
