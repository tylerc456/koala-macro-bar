package com.koalamacrobar.sync

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Formats a [SyncReport] into a plain summary suitable for on-screen display and screenshots. */
object KoalaSyncFormatter {

    private const val MAX_OVERLAY_DETAIL_LINES = 6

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
        val backups = replaced.mapNotNull { item -> item.backupFileName?.let { item.name to it } }

        append("Summary: ")
        append("${downloaded.size} downloaded, ")
        append("${replaced.size} replaced")
        if (backups.isNotEmpty()) {
            append(" (${backups.size} backup${if (backups.size == 1) "" else "s"})")
        }
        append(", ")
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
        if (backups.isNotEmpty()) {
            append("\nBackups kept in Koala/songs:")
            backups.forEach { (song, backup) ->
                append("\n  * ").append(backup).append(" (before replacing ").append(song).append(')')
            }
        }
        if (alreadySynced.isNotEmpty()) {
            append("\nAlready synced:")
            alreadySynced.forEach { item ->
                append("\n  = ").append(item.name)
                if (item.detail.isNotBlank() && item.detail != "already synced") {
                    append(" — ").append(item.detail)
                }
            }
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
     * Multi-line summary for the floating overlay status panel.
     *
     * Line 1 gives compact counts ("Synced: X downloaded, R replaced, ..."), followed by clear
     * per-song status lines ("downloaded / replaced / skipped / failed + reason per song") so
     * skips and backups are never silent.
     */
    fun formatOverlaySummary(report: SyncReport): String {
        if (report.fatalError != null) {
            return "Sync failed: ${report.fatalError}"
        }

        val downloaded = report.named(SyncOutcome.DOWNLOADED)
        val replaced = report.named(SyncOutcome.REPLACED)
        val alreadySynced = report.named(SyncOutcome.ALREADY_SYNCED)
        val skipped = report.named(SyncOutcome.SKIPPED)
        val failed = report.named(SyncOutcome.FAILED)
        val uploaded = report.uploadNamed(InstructionUploadOutcome.UPLOADED)
        val uploadFailed = report.uploadNamed(InstructionUploadOutcome.FAILED)
        val backupCount = replaced.count { it.backupFileName != null }

        val parts = mutableListOf<String>()
        parts += "${downloaded.size} downloaded"
        if (replaced.isNotEmpty()) {
            parts += if (backupCount > 0) {
                "${replaced.size} replaced ($backupCount backup${if (backupCount == 1) "" else "s"})"
            } else {
                "${replaced.size} replaced"
            }
        }
        if (uploaded.isNotEmpty()) parts += "${uploaded.size} instructions uploaded"
        parts += "${alreadySynced.size} already synced"
        parts += "${skipped.size} skipped"
        val totalFailed = failed.size + uploadFailed.size
        if (totalFailed > 0) parts += "$totalFailed failed"
        if (report.uploadError != null) parts += "upload error"
        val header = "Synced: ${parts.joinToString(", ")}"

        // Build per-song detail lines in priority order so skips/failures/replacements are never silent.
        val detailLines = mutableListOf<String>()
        failed.forEach { detailLines += "• failed ${it.name}: ${it.detail}" }
        skipped.forEach { detailLines += "• skipped ${it.name}: ${it.detail}" }
        replaced.forEach { detailLines += "• replaced ${it.name}: ${it.detail}" }
        downloaded.forEach { detailLines += "• downloaded ${it.name}: ${it.detail}" }
        uploadFailed.forEach { detailLines += "• upload failed ${it.songName}: ${it.detail}" }
        if (report.uploadError != null) {
            detailLines += "• upload error: ${report.uploadError}"
        }
        uploaded.forEach { detailLines += "• instructions uploaded ${it.songName}: ${it.detail}" }

        // Surface already-synced songs with notable notes (e.g. Drive unchanged, local edits kept),
        // or when no other songs had activity.
        val notableAlreadySynced = alreadySynced.filter {
            it.detail.isNotBlank() && it.detail != "already synced"
        }
        val alreadyToDisplay = if (detailLines.isEmpty()) alreadySynced else notableAlreadySynced
        alreadyToDisplay.forEach { detailLines += "• already synced ${it.name}: ${it.detail}" }

        if (detailLines.isEmpty()) {
            return header
        }

        val visibleLines = if (detailLines.size <= MAX_OVERLAY_DETAIL_LINES) {
            detailLines
        } else {
            detailLines.take(MAX_OVERLAY_DETAIL_LINES) +
                "• +${detailLines.size - MAX_OVERLAY_DETAIL_LINES} more (tap for full log)"
        }
        return (listOf(header) + visibleLines).joinToString("\n")
    }
}
