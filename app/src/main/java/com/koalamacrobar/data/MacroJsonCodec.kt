package com.koalamacrobar.data

import org.json.JSONArray
import org.json.JSONObject

object MacroJsonCodec {

    fun parse(jsonText: String): MacroConfig {
        val root = JSONObject(jsonText)

        val targets = LinkedHashMap<String, TargetPoint>()
        val targetsObj = root.optJSONObject("targets")
        if (targetsObj != null) {
            val keys = targetsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val pointObj = targetsObj.getJSONObject(key)
                targets[key] = TargetPoint(
                    x = pointObj.getInt("x"),
                    y = pointObj.getInt("y")
                )
            }
        }

        val macros = mutableListOf<MacroDefinition>()
        val macrosArr = root.optJSONArray("macros")
        if (macrosArr != null) {
            for (i in 0 until macrosArr.length()) {
                val macroObj = macrosArr.getJSONObject(i)
                val name = macroObj.getString("name")
                val id = macroObj.optString("id").ifBlank {
                    name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
                }
                val shortLabel = macroObj.optString("short_label").ifBlank {
                    name.take(8)
                }

                val steps = mutableListOf<MacroStep>()
                val stepsArr = macroObj.optJSONArray("steps")
                if (stepsArr != null) {
                    for (j in 0 until stepsArr.length()) {
                        val stepObj = stepsArr.getJSONObject(j)
                        val hasInlineCoords = stepObj.has("x") && stepObj.has("y")
                        val target = stepObj.optString("target").ifBlank {
                            if (hasInlineCoords) "point_${j + 1}" else throw IllegalArgumentException(
                                "Macro '$name' step ${j + 1} must specify 'target' or ('x', 'y')"
                            )
                        }
                        steps.add(
                            MacroStep(
                                target = target,
                                delayMs = stepObj.optLong("delay_ms", MacroStep.DEFAULT_DELAY_MS),
                                tapDurationMs = stepObj.optLong(
                                    "tap_duration_ms",
                                    MacroStep.DEFAULT_TAP_DURATION_MS
                                ),
                                x = if (hasInlineCoords) stepObj.getInt("x") else null,
                                y = if (hasInlineCoords) stepObj.getInt("y") else null
                            )
                        )
                    }
                }

                macros.add(
                    MacroDefinition(
                        id = id,
                        name = name,
                        shortLabel = shortLabel,
                        steps = steps
                    )
                )
            }
        }

        val askMuse = parseAskMuseConfig(root)

        return MacroConfig(targets = targets, macros = macros, askMuse = askMuse)
    }

    fun serialize(config: MacroConfig): String {
        val root = JSONObject()

        root.put("ask_muse", serializeAskMuseConfig(config.askMuse))

        val targetsObj = JSONObject()
        for ((name, point) in config.targets) {
            val pointObj = JSONObject()
            pointObj.put("x", point.x)
            pointObj.put("y", point.y)
            targetsObj.put(name, pointObj)
        }
        root.put("targets", targetsObj)

        val macrosArr = JSONArray()
        for (macro in config.macros) {
            val macroObj = JSONObject()
            macroObj.put("id", macro.id)
            macroObj.put("name", macro.name)
            macroObj.put("short_label", macro.shortLabel)

            val stepsArr = JSONArray()
            for (step in macro.steps) {
                val stepObj = JSONObject()
                stepObj.put("target", step.target)
                stepObj.put("delay_ms", step.delayMs)
                if (step.tapDurationMs != MacroStep.DEFAULT_TAP_DURATION_MS) {
                    stepObj.put("tap_duration_ms", step.tapDurationMs)
                }
                if (step.x != null && step.y != null) {
                    stepObj.put("x", step.x)
                    stepObj.put("y", step.y)
                }
                stepsArr.put(stepObj)
            }
            macroObj.put("steps", stepsArr)
            macrosArr.put(macroObj)
        }
        root.put("macros", macrosArr)

        return root.toString(2) + "\n"
    }

    private fun parseAskMuseConfig(root: JSONObject): AskMuseConfig {
        if (!root.has("ask_muse") || root.isNull("ask_muse")) {
            return AskMuseConfig()
        }
        val raw = root.opt("ask_muse")
        require(raw is JSONObject) { "Field 'ask_muse' must be a JSON object" }

        val appLabel = if (raw.has("app_label") && !raw.isNull("app_label")) {
            val value = raw.opt("app_label")
            require(value is String) { "Field 'ask_muse.app_label' must be a string" }
            value.trim().ifEmpty { AskMuseConfig.DEFAULT_APP_LABEL }
        } else {
            AskMuseConfig.DEFAULT_APP_LABEL
        }

        val packageName = if (raw.has("package_name") && !raw.isNull("package_name")) {
            val value = raw.opt("package_name")
            require(value is String) { "Field 'ask_muse.package_name' must be a string or null" }
            value.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

        val homeIcon = parseNormalizedPoint(
            parent = raw,
            key = "home_icon",
            defaultPoint = NormalizedPoint(
                AskMuseConfig.DEFAULT_HOME_ICON_X,
                AskMuseConfig.DEFAULT_HOME_ICON_Y
            )
        )
        val micButton = parseNormalizedPoint(
            parent = raw,
            key = "mic_button",
            defaultPoint = NormalizedPoint(
                AskMuseConfig.DEFAULT_MIC_BUTTON_X,
                AskMuseConfig.DEFAULT_MIC_BUTTON_Y
            )
        )

        val homeSettleDelayMs = parseClampedDelayMs(
            parent = raw,
            key = "home_settle_delay_ms",
            defaultMs = AskMuseConfig.DEFAULT_HOME_SETTLE_DELAY_MS
        )
        val appSettleDelayMs = parseClampedDelayMs(
            parent = raw,
            key = "app_settle_delay_ms",
            defaultMs = AskMuseConfig.DEFAULT_APP_SETTLE_DELAY_MS
        )
        val keyboardDismissDelayMs = parseClampedDelayMs(
            parent = raw,
            key = "keyboard_dismiss_delay_ms",
            defaultMs = AskMuseConfig.DEFAULT_KEYBOARD_DISMISS_DELAY_MS
        )

        return AskMuseConfig(
            appLabel = appLabel,
            packageName = packageName,
            homeIcon = homeIcon,
            micButton = micButton,
            homeSettleDelayMs = homeSettleDelayMs,
            appSettleDelayMs = appSettleDelayMs,
            keyboardDismissDelayMs = keyboardDismissDelayMs
        )
    }

    private fun parseNormalizedPoint(
        parent: JSONObject,
        key: String,
        defaultPoint: NormalizedPoint
    ): NormalizedPoint {
        if (!parent.has(key) || parent.isNull(key)) {
            return defaultPoint
        }
        val obj = parent.opt(key)
        require(obj is JSONObject) { "Field 'ask_muse.$key' must be a JSON object with 'x' and 'y'" }
        val x = requireNormalizedCoord(obj, "x", "ask_muse.$key")
        val y = requireNormalizedCoord(obj, "y", "ask_muse.$key")
        return NormalizedPoint(x = x, y = y)
    }

    private fun requireNormalizedCoord(
        obj: JSONObject,
        coordKey: String,
        pathPrefix: String
    ): Double {
        require(obj.has(coordKey) && !obj.isNull(coordKey)) {
            "Field '$pathPrefix.$coordKey' is required"
        }
        val raw = obj.opt(coordKey)
        require(raw is Number) { "Field '$pathPrefix.$coordKey' must be a number" }
        val value = raw.toDouble()
        require(value.isFinite() && value in 0.0..1.0) {
            "Field '$pathPrefix.$coordKey' ($value) must be a normalized fraction in [0.0, 1.0]"
        }
        return value
    }

    private fun parseClampedDelayMs(
        parent: JSONObject,
        key: String,
        defaultMs: Long
    ): Long {
        if (!parent.has(key) || parent.isNull(key)) {
            return defaultMs
        }
        val raw = parent.opt(key)
        require(raw is Number) { "Field 'ask_muse.$key' must be a number" }
        val asDouble = raw.toDouble()
        require(asDouble.isFinite()) { "Field 'ask_muse.$key' must be a finite number" }
        return raw.toLong().coerceIn(0L, AskMuseConfig.MAX_DELAY_MS)
    }

    private fun serializeAskMuseConfig(config: AskMuseConfig): JSONObject {
        val obj = JSONObject()
        obj.put("app_label", config.appLabel)
        if (!config.packageName.isNullOrBlank()) {
            obj.put("package_name", config.packageName.trim())
        }
        obj.put(
            "home_icon",
            JSONObject().apply {
                put("x", config.homeIcon.x)
                put("y", config.homeIcon.y)
            }
        )
        obj.put(
            "mic_button",
            JSONObject().apply {
                put("x", config.micButton.x)
                put("y", config.micButton.y)
            }
        )
        obj.put("home_settle_delay_ms", config.homeSettleDelayMs)
        obj.put("app_settle_delay_ms", config.appSettleDelayMs)
        if (config.keyboardDismissDelayMs != AskMuseConfig.DEFAULT_KEYBOARD_DISMISS_DELAY_MS) {
            obj.put("keyboard_dismiss_delay_ms", config.keyboardDismissDelayMs)
        }
        return obj
    }
}
