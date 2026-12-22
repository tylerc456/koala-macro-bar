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

        return MacroConfig(targets = targets, macros = macros)
    }

    fun serialize(config: MacroConfig): String {
        val root = JSONObject()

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
}
