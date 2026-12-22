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
        val cleanInstruction = metadata.instruction?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanInstruction != null) {
            obj.put("instruction", cleanInstruction)
        }
        return obj.toString(2) + "\n"
    }

    fun parseAction(jsonText: String): ExploreAction {
        val trimmed = jsonText.trim()
        require(trimmed.isNotEmpty()) { "Action JSON is empty" }
        val obj = JSONObject(trimmed)
        return parseActionObject(obj, isBatchStep = false)
    }

    private fun parseActionObject(obj: JSONObject, isBatchStep: Boolean): ExploreAction {
        val actionRaw = (obj.opt("action") as? String)?.trim().orEmpty()
        require(actionRaw.isNotEmpty()) {
            if (isBatchStep) {
                "Batch step missing required 'action' field"
            } else {
                "Action JSON missing required 'action' field"
            }
        }
        val actionType = ExploreActionType.fromWireValue(actionRaw)

        if (isBatchStep) {
            require(
                actionType != ExploreActionType.BATCH &&
                    actionType != ExploreActionType.DONE &&
                    actionType != ExploreActionType.STOP
            ) {
                "Action '${actionType.wireValue}' is not allowed inside batch 'steps'"
            }
        }

        var x: Double? = null
        var y: Double? = null
        var x1: Double? = null
        var y1: Double? = null
        var x2: Double? = null
        var y2: Double? = null
        var durationMs: Long? = null
        var globalAction: ExploreGlobalAction? = null
        var steps: List<ExploreAction> = emptyList()

        when (actionType) {
            ExploreActionType.TAP, ExploreActionType.LONG_PRESS -> {
                x = requireNormalizedCoord(obj, "x", actionType)
                y = requireNormalizedCoord(obj, "y", actionType)
            }
            ExploreActionType.SWIPE -> {
                x1 = requireNormalizedCoord(obj, "x1", actionType)
                y1 = requireNormalizedCoord(obj, "y1", actionType)
                x2 = requireNormalizedCoord(obj, "x2", actionType)
                y2 = requireNormalizedCoord(obj, "y2", actionType)
                val rawDuration = optLongField(obj, "duration_ms")
                    ?: ExploreConstants.DEFAULT_SWIPE_DURATION_MS
                durationMs = rawDuration.coerceIn(
                    ExploreConstants.MIN_SWIPE_DURATION_MS,
                    ExploreConstants.MAX_SWIPE_DURATION_MS
                )
            }
            ExploreActionType.GLOBAL -> {
                val rawGlobal = if (obj.has("global_action") && !obj.isNull("global_action")) {
                    val value = obj.opt("global_action")
                    require(value is String) {
                        "Action 'global' requires string 'global_action' field"
                    }
                    value
                } else {
                    ""
                }
                require(rawGlobal.isNotBlank()) {
                    "Action 'global' requires 'global_action' field (home, recents, notifications, quick_settings)"
                }
                globalAction = ExploreGlobalAction.fromWireValue(rawGlobal)
            }
            ExploreActionType.BATCH -> {
                require(obj.has("steps") && !obj.isNull("steps")) {
                    "Action 'batch' requires a non-empty 'steps' array"
                }
                val rawSteps = obj.opt("steps")
                require(rawSteps is JSONArray) {
                    "Action 'batch' field 'steps' must be a JSON array"
                }
                require(rawSteps.length() > 0) {
                    "Action 'batch' requires a non-empty 'steps' array"
                }
                require(rawSteps.length() <= ExploreConstants.MAX_BATCH_STEPS) {
                    "Action 'batch' supports at most ${ExploreConstants.MAX_BATCH_STEPS} steps (got ${rawSteps.length()})"
                }
                val parsedSteps = ArrayList<ExploreAction>(rawSteps.length())
                for (i in 0 until rawSteps.length()) {
                    val item = rawSteps.opt(i)
                    require(item is JSONObject) {
                        "Batch step at index $i must be a JSON object"
                    }
                    try {
                        parsedSteps.add(parseActionObject(item, isBatchStep = true))
                    } catch (e: IllegalArgumentException) {
                        throw IllegalArgumentException(
                            "Invalid batch step at index $i: ${e.message}",
                            e
                        )
                    }
                }
                steps = parsedSteps
            }
            ExploreActionType.BACK, ExploreActionType.DONE, ExploreActionType.STOP -> Unit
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

        // Top-level batch defaults to 0ms extra delay since each sub-step already has its own delay_after_ms.
        val defaultDelayMs = if (actionType == ExploreActionType.BATCH) {
            0L
        } else {
            ExploreConstants.DEFAULT_DELAY_AFTER_MS
        }
        val rawDelay = optLongField(obj, "delay_after_ms") ?: defaultDelayMs
        val delayAfterMs = rawDelay.coerceIn(0L, ExploreConstants.MAX_DELAY_AFTER_MS)

        return ExploreAction(
            action = actionType,
            x = x,
            y = y,
            x1 = x1,
            y1 = y1,
            x2 = x2,
            y2 = y2,
            durationMs = durationMs,
            globalAction = globalAction,
            steps = steps,
            element = element,
            reason = reason,
            delayAfterMs = delayAfterMs
        )
    }

    private fun requireNormalizedCoord(
        obj: JSONObject,
        key: String,
        actionType: ExploreActionType
    ): Double {
        require(obj.has(key) && !obj.isNull(key)) {
            "Action '${actionType.wireValue}' requires numeric '$key' coordinate in [0.0, 1.0]"
        }
        val raw = obj.opt(key)
        require(raw is Number) {
            "Action '${actionType.wireValue}' coordinate '$key' must be a number"
        }
        val value = raw.toDouble()
        require(value.isFinite()) {
            "Action coordinate '$key' must be a finite number"
        }
        require(value in 0.0..1.0) {
            "Action coordinate '$key' ($value) must be a normalized fraction in [0.0, 1.0]"
        }
        return value
    }

    private fun optLongField(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        require(raw is Number) {
            "Field '$key' must be a number"
        }
        val asDouble = raw.toDouble()
        require(asDouble.isFinite()) {
            "Field '$key' must be a finite number"
        }
        return raw.toLong()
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
        val cleanInstruction = log.instruction?.trim()?.takeIf { it.isNotEmpty() }
        root.put("instruction", cleanInstruction ?: JSONObject.NULL)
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
            if (entry.x1 != null) item.put("x1", entry.x1)
            if (entry.y1 != null) item.put("y1", entry.y1)
            if (entry.x2 != null) item.put("x2", entry.x2)
            if (entry.y2 != null) item.put("y2", entry.y2)
            if (entry.durationMs != null) item.put("duration_ms", entry.durationMs)
            if (entry.globalAction != null) item.put("global_action", entry.globalAction)
            if (entry.subActions != null) {
                val subArr = JSONArray()
                for (sub in entry.subActions) {
                    val subObj = JSONObject()
                    subObj.put("index", sub.index)
                    subObj.put("action", sub.action)
                    if (sub.element != null) subObj.put("element", sub.element)
                    if (sub.reason != null) subObj.put("reason", sub.reason)
                    if (sub.x != null) subObj.put("x", sub.x)
                    if (sub.y != null) subObj.put("y", sub.y)
                    if (sub.x1 != null) subObj.put("x1", sub.x1)
                    if (sub.y1 != null) subObj.put("y1", sub.y1)
                    if (sub.x2 != null) subObj.put("x2", sub.x2)
                    if (sub.y2 != null) subObj.put("y2", sub.y2)
                    if (sub.durationMs != null) subObj.put("duration_ms", sub.durationMs)
                    if (sub.globalAction != null) subObj.put("global_action", sub.globalAction)
                    if (sub.delayAfterMs != null) subObj.put("delay_after_ms", sub.delayAfterMs)
                    subObj.put("timestamp", sub.timestamp)
                    subObj.put("status", sub.status)
                    subArr.put(subObj)
                }
                item.put("sub_actions", subArr)
            }
            if (entry.interrupted != null) item.put("interrupted", entry.interrupted)
            if (entry.interruptedAtIndex != null) {
                item.put("interrupted_at_index", entry.interruptedAtIndex)
            }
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
