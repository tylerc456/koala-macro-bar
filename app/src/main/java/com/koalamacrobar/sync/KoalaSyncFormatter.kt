package com.koalamacrobar.sync

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Formats a [SyncReport] into a plain summary suitable for on-screen display and screenshots. */
object KoalaSyncFormatter {

    fun formatTimestamp(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        if (epochMs <= 0L) return "Never"
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        fmt.timeZone = timeZone
        return fmt.format(Date(epochMs))
    }

    fun formatReport(
        report: SyncReport,
        readOnlyScopeEnabled: Boolean = true,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String = buildString {
        append("Last sync: ").append(formatTimestamp(report.finishedAtMs, timeZone)).append('\n')

        if (report.fatalError != null) {
            append("Sync failed: ").append(report.fatalError)
            return@buildString
        }

        val downloaded = report.named(SyncOutcome.DOWNLOADED)
        val replaced = report.named(SyncOutcome.REPLACED)
        val alreadySynced = report.named(SyncOutcome.ALREADY_SYNCED)
        val skipped = report.named(SyncOutcome.SKIPPED)
        val failed = report.named(SyncOutcome.FAILED)
        val uploaded = report.uploadNamed(InstructionUploadOutcome.UPLOADED)
        val uploadFailed = report.uploadNamed(InstructionUploadOutcome.FAILED)

        append("Summary: ")
        append("${downloaded.size} downloaded, ")
        append("${replaced.size} replaced, ")
        append("${alreadySynced.size} already synced, ")
        append("${skipped.size} skipped, ")
        append("${failed.size} failed, ")
        append("${uploaded.size} instructions uploaded")
        if (uploadFailed.isNotEmpty()) {
            append(", ${uploadFailed.size} upload failed")
        }

        if (report.driveFileCount == 0 && report.items.isEmpty()) {
            append("\nNo .koala files found in Agent Bridge.")
            if (!readOnlyScopeEnabled) {
                append("\nNote: 'drive.readonly' is unchecked above; enable it and re-sign-in to see files uploaded by Mark.")
            }
        }

        if (downloaded.isNotEmpty()) {
            append("\nDownloaded:")
            downloaded.forEach { append("\n  + ").append(it.name).append(" (").append(it.detail).append(')') }
        }
        if (replaced.isNotEmpty()) {
            append("\nReplaced:")
            replaced.forEach { append("\n  ~ ").append(it.name).append(" (").append(it.detail).append(')') }
        }
        if (alreadySynced.isNotEmpty()) {
            append("\nAlready synced:")
            alreadySynced.forEach { append("\n  = ").append(it.name) }
        }
        if (skipped.isNotEmpty()) {
            append("\nSkipped:")
            skipped.forEach { append("\n  - ").append(it.name).append(" — ").append(it.detail) }
        }
        if (failed.isNotEmpty()) {
            append("\nFailed:")
            failed.forEach { append("\n  ! ").append(it.name).append(" — ").append(it.detail) }
        }
        if (uploaded.isNotEmpty()) {
            append("\nInstructions uploaded:")
            uploaded.forEach { append("\n  ^ ").append(it.songName).append(" (").append(it.detail).append(')') }
        }
        if (uploadFailed.isNotEmpty()) {
            append("\nInstructions upload failed:")
            uploadFailed.forEach { append("\n  ! ").append(it.songName).append(" — ").append(it.detail) }
        }
        if (report.uploadError != null) {
            append("\nInstructions upload error:\n  ! ").append(report.uploadError)
        }
    }

    /**
     * Compact single-line summary for the floating overlay status panel.
     *
     * Produces "Synced: X downloaded, [U instructions uploaded,] Y already synced, Z skipped"
     * (plus replaced/failed/upload-error notes when non-zero), or "Sync failed: <error>" on
     * fatal errors.
     */
    fun formatOverlaySummary(report: SyncReport): String {
        if (report.fatalError != null) {
            return "Sync failed: ${report.fatalError}"
        }

        val downloaded = report.named(SyncOutcome.DOWNLOADED).size
        val replaced = report.named(SyncOutcome.REPLACED).size
        val alreadySynced = report.named(SyncOutcome.ALREADY_SYNCED).size
        val skipped = report.named(SyncOutcome.SKIPPED).size
        val failed = report.named(SyncOutcome.FAILED).size
        val uploaded = report.uploadNamed(InstructionUploadOutcome.UPLOADED).size
        val uploadFailed = report.uploadNamed(InstructionUploadOutcome.FAILED).size

        val parts = mutableListOf<String>()
        parts += "$downloaded downloaded"
        if (replaced > 0) parts += "$replaced replaced"
        if (uploaded > 0) parts += "$uploaded instructions uploaded"
        parts += "$alreadySynced already synced"
        parts += "$skipped skipped"
        val totalFailed = failed + uploadFailed
        if (totalFailed > 0) parts += "$totalFailed failed"
        if (report.uploadError != null) parts += "upload error"
        return "Synced: ${parts.joinToString(", ")}"
    }
}
