package com.koalamacrobar.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class MacroRepository private constructor(private val appContext: Context) {

    private val lock = Any()
    private val macrosFile = File(appContext.filesDir, FILE_NAME)

    private val _configFlow = MutableStateFlow(loadInternal())
    val configFlow: StateFlow<MacroConfig> = _configFlow.asStateFlow()

    val currentConfig: MacroConfig
        get() = _configFlow.value

    fun getFilePath(): String = macrosFile.absolutePath

    fun reload(): Result<MacroConfig> = synchronized(lock) {
        runCatching {
            val loaded = loadInternal()
            _configFlow.value = loaded
            loaded
        }
    }

    fun updateTarget(name: String, point: TargetPoint): MacroConfig = synchronized(lock) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Target name must not be blank" }
        val updated = _configFlow.value.withUpdatedTarget(trimmed, point)
        writeAtomically(MacroJsonCodec.serialize(updated))
        _configFlow.value = updated
        updated
    }

    fun saveConfig(config: MacroConfig): MacroConfig = synchronized(lock) {
        writeAtomically(MacroJsonCodec.serialize(config))
        _configFlow.value = config
        config
    }

    fun saveRawJson(rawJson: String): Result<MacroConfig> = synchronized(lock) {
        runCatching {
            val parsed = MacroJsonCodec.parse(rawJson)
            writeAtomically(MacroJsonCodec.serialize(parsed))
            _configFlow.value = parsed
            parsed
        }
    }

    fun readRawJson(): String = synchronized(lock) {
        ensureSeeded()
        macrosFile.readText(Charsets.UTF_8)
    }

    fun resetToDefault(): MacroConfig = synchronized(lock) {
        val defaultJson = appContext.assets.open(FILE_NAME).bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        val parsed = MacroJsonCodec.parse(defaultJson)
        writeAtomically(MacroJsonCodec.serialize(parsed))
        _configFlow.value = parsed
        parsed
    }

    private fun loadInternal(): MacroConfig {
        ensureSeeded()
        val text = macrosFile.readText(Charsets.UTF_8)
        return MacroJsonCodec.parse(text)
    }

    private fun ensureSeeded() {
        if (!macrosFile.exists()) {
            val defaultJson = appContext.assets.open(FILE_NAME).bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
            writeAtomically(defaultJson)
        }
    }

    private fun writeAtomically(content: String) {
        val tempFile = File(appContext.filesDir, "$FILE_NAME.tmp")
        tempFile.writeText(content, Charsets.UTF_8)
        if (!tempFile.renameTo(macrosFile)) {
            macrosFile.writeText(content, Charsets.UTF_8)
            tempFile.delete()
        }
    }

    companion object {
        const val FILE_NAME = "macros.json"

        @Volatile
        private var instance: MacroRepository? = null

        fun getInstance(context: Context): MacroRepository {
            return instance ?: synchronized(this) {
                instance ?: MacroRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
