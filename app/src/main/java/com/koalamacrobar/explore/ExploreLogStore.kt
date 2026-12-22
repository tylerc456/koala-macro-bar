package com.koalamacrobar.explore

import java.io.File

/**
 * Persists the current Explore session's audit log atomically to `explore-log.json` in app
 * storage after every step so the session remains auditable even if Drive polling fails midway.
 */
class ExploreLogStore(private val storageDir: File) {

    private val lock = Any()
    private val entries = mutableListOf<ExploreLogEntry>()
    private var sessionId: String = ""
    private var startedAt: String = ""
    private var endedAt: String? = null
    private var endReason: String? = null
    private var instruction: String? = null

    val logFile: File
        get() = File(storageDir, ExploreConstants.EXPLORE_LOG_FILE_NAME)

    fun startSession(
        sessionId: String,
        startedAtIso: String,
        instruction: String? = null
    ) = synchronized(lock) {
        this.sessionId = sessionId
        this.startedAt = startedAtIso
        this.endedAt = null
        this.endReason = null
        this.instruction = instruction?.trim()?.takeIf { it.isNotEmpty() }
        entries.clear()
        flushLocked()
    }

    fun recordStep(entry: ExploreLogEntry) = synchronized(lock) {
        entries.add(entry)
        flushLocked()
    }

    fun finishSession(endedAtIso: String, reason: String) = synchronized(lock) {
        endedAt = endedAtIso
        endReason = reason
        flushLocked()
    }

    fun snapshot(): ExploreSessionLog = synchronized(lock) {
        ExploreSessionLog(
            sessionId = sessionId,
            startedAt = startedAt,
            endedAt = endedAt,
            endReason = endReason,
            instruction = instruction,
            steps = entries.toList()
        )
    }

    fun serializeCurrentLog(): String = ExploreJsonCodec.serializeSessionLog(snapshot())

    private fun flushLocked() {
        storageDir.mkdirs()
        val content = ExploreJsonCodec.serializeSessionLog(
            ExploreSessionLog(
                sessionId = sessionId,
                startedAt = startedAt,
                endedAt = endedAt,
                endReason = endReason,
                instruction = instruction,
                steps = entries.toList()
            )
        )
        val target = logFile
        val temp = File(storageDir, "${ExploreConstants.EXPLORE_LOG_FILE_NAME}.tmp")
        temp.writeText(content, Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            temp.delete()
        }
    }
}
