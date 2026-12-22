package com.koalamacrobar.explore

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

object ExploreJsonCodec {

    fun formatStepPrefix(step: Int): String {
        require(step >= 0) { "Step number must be non-negative: $step" }
        return String.format(Locale.US, "step-%03d", step)
    }

    fun stepScreenshotFileName(step: Int): String = "${formatStepPrefix(step)}.png"

    fun stepMetadataFileName(step: Int): String = "${formatStepPrefix(step)}.json"

    fun stepActionFileName(step: Int): String = "${formatStepPrefix(step)}-action.json"

    fun serializeStepMetadata(metadata: ExploreStepMetadata): String {
        val obj = JSONObject()
        obj.put("step", metadata.step)
        obj.put("screen_w", metadata.screenW)
        obj.put("screen_h", metadata.screenH)
        obj.put("last_action", metadata.lastAction)
        obj.put("timestamp", metadata.timestamp)
        return obj.toString(2) + "\n"
    }

    fun parseAction(jsonText: String): ExploreAction {
        val trimmed = jsonText.trim()
        require(trimmed.isNotEmpty()) { "Action JSON is empty" }
        val obj = JSONObject(trimmed)

        val actionRaw = obj.optString("action", "")
        require(actionRaw.isNotBlank()) { "Action JSON missing required 'action' field" }
        val actionType = ExploreActionType.fromWireValue(actionRaw)

        val hasX = obj.has("x") && !obj.isNull("x")
        val hasY = obj.has("y") && !obj.isNull("y")
        val x = if (hasX) obj.getDouble("x") else null
        val y = if (hasY) obj.getDouble("y") else null

        if (actionType == ExploreActionType.TAP || actionType == ExploreActionType.LONG_PRESS) {
            require(x != null && y != null) {
                "Action '${actionType.wireValue}' requires numeric 'x' and 'y' coordinates in [0.0, 1.0]"
            }
            require(x.isFinite() && y.isFinite()) {
                "Action coordinates must be finite numbers"
            }
            require(x in 0.0..1.0 && y in 0.0..1.0) {
                "Action coordinates ($x, $y) must be normalized fractions in [0.0, 1.0]"
            }
        }

        val element = if (obj.has("element") && !obj.isNull("element")) {
            obj.optString("element").takeIf { it.isNotBlank() }
        } else {
            null
        }

        val reason = if (obj.has("reason") && !obj.isNull("reason")) {
            obj.optString("reason").takeIf { it.isNotBlank() }
        } else {
            null
        }

        val rawDelay = if (obj.has("delay_after_ms") && !obj.isNull("delay_after_ms")) {
            obj.getLong("delay_after_ms")
        } else {
            ExploreConstants.DEFAULT_DELAY_AFTER_MS
        }
        val delayAfterMs = rawDelay.coerceIn(0L, ExploreConstants.MAX_DELAY_AFTER_MS)

        return ExploreAction(
            action = actionType,
            x = x,
            y = y,
            element = element,
            reason = reason,
            delayAfterMs = delayAfterMs
        )
    }

    fun serializeSessionLog(log: ExploreSessionLog): String {
        val root = JSONObject()
        root.put("session_id", log.sessionId)
        root.put("started_at", log.startedAt)
        if (log.endedAt != null) {
            root.put("ended_at", log.endedAt)
        }
        if (log.endReason != null) {
            root.put("end_reason", log.endReason)
        }
        root.put("total_steps", log.steps.size)

        val arr = JSONArray()
        for (entry in log.steps) {
            val item = JSONObject()
            item.put("step", entry.step)
            item.put("action", entry.action)
            if (entry.element != null) item.put("element", entry.element)
            if (entry.reason != null) item.put("reason", entry.reason)
            if (entry.x != null) item.put("x", entry.x)
            if (entry.y != null) item.put("y", entry.y)
            if (entry.screenW != null) item.put("screen_w", entry.screenW)
            if (entry.screenH != null) item.put("screen_h", entry.screenH)
            item.put("timestamp", entry.timestamp)
            item.put("status", entry.status)
            arr.put(item)
        }
        root.put("steps", arr)
        return root.toString(2) + "\n"
    }

    /**
     * Extracts a Google Drive folder ID from either a raw folder ID or a full Drive folder URL
     * such as `https://drive.google.com/drive/folders/<ID>?usp=sharing`.
     */
    fun extractFolderId(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ""

        val foldersMarker = "/folders/"
        val markerIdx = trimmed.indexOf(foldersMarker)
        if (markerIdx >= 0) {
            val after = trimmed.substring(markerIdx + foldersMarker.length)
            return after.substringBefore('?').substringBefore('/').trim()
        }

        val idParamRegex = Regex("[?&]id=([A-Za-z0-9_-]+)")
        val match = idParamRegex.find(trimmed)
        if (match != null) {
            return match.groupValues[1]
        }

        return trimmed
    }

    /**
     * Maps a normalized fraction [0.0, 1.0] to a valid pixel coordinate in [0, dimension - 1].
     */
    fun normalizedToPixel(fraction: Double, dimensionPx: Int): Float {
        require(dimensionPx > 0) { "Screen dimension must be positive: $dimensionPx" }
        val clamped = fraction.coerceIn(0.0, 1.0)
        val maxCoord = (dimensionPx - 1).toDouble()
        return (clamped * maxCoord).toFloat().coerceIn(0f, maxCoord.toFloat())
    }
}
