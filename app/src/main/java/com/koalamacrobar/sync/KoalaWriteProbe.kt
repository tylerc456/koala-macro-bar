package com.koalamacrobar.sync

import java.io.ByteArrayInputStream

/**
 * One-shot write probe against Koala's songs folder: create `.macrobar-probe`, write a few
 * bytes, read back the size, then delete it. Each step is reported verbatim (including the
 * exact exception) so the result can be screenshotted. No step is retried.
 */
class KoalaWriteProbe(
    private val folder: KoalaSongsFolder,
    private val flagFormatter: (Int) -> String = { "0x" + Integer.toHexString(it) },
    private val clock: () -> Long = System::currentTimeMillis
) {

    fun run(): ProbeReport {
        val steps = mutableListOf<ProbeStep>()
        val probeName = KoalaSyncConstants.PROBE_FILE_NAME

        // 0. Inspect songs folder flags and list children (detects leftovers from an earlier run).
        val dirFlags = runCatching { folder.folderFlags() }.getOrNull()
        steps += ProbeStep(
            "Songs folder flags",
            true,
            if (dirFlags != null) flagFormatter(dirFlags) else "<not reported>"
        )

        val before = try {
            folder.listChildren()
        } catch (t: Throwable) {
            steps += ProbeStep("List songs folder", false, describeThrowable(t))
            return ProbeReport(
                ProbeVerdict.FAILED,
                steps,
                "Could not list the songs folder, so nothing was written."
            )
        }
        val leftovers = before.filter { it.name.startsWith(probeName) }
        steps += ProbeStep(
            "List songs folder",
            true,
            "${before.size} entries" + if (leftovers.isNotEmpty()) {
                "; existing probe file(s) from an earlier run: " +
                    leftovers.joinToString { "'${it.name}'" }
            } else {
                ""
            }
        )

        // 1. Create.
        val created = try {
            folder.createFile(probeName, KoalaSyncConstants.WRITE_MIME_TYPE)
        } catch (t: Throwable) {
            val flagNote = dirFlags?.let { " [folder flags: ${flagFormatter(it)}]" }.orEmpty()
            steps += ProbeStep("Create $probeName", false, describeThrowable(t) + flagNote)
            return ProbeReport(
                ProbeVerdict.READ_ONLY,
                steps,
                "Koala's provider refused to create a file. It appears to be read-only, " +
                    "so Koala Sync stays disabled."
            )
        }
        steps += ProbeStep("Create $probeName", true, "documentId=${created.documentId}")

        // 2. Display name check (providers may append an extension based on MIME type).
        val actualName = created.displayName ?: runCatching { folder.displayName(created.documentId) }.getOrNull()
        val nameOk = actualName == probeName
        steps += ProbeStep(
            "Check display name",
            nameOk,
            if (nameOk) {
                "'$actualName' (unchanged)"
            } else {
                "requested '$probeName' but provider reports '${actualName ?: "<null>"}'"
            }
        )

        // 3. Write.
        val payload = "macrobar probe ${clock()}\n".toByteArray(Charsets.UTF_8)
        val written = try {
            folder.write(created.documentId, ByteArrayInputStream(payload))
        } catch (t: Throwable) {
            val docFlags = runCatching { folder.flags(created.documentId) }.getOrNull()
            val flagNote = docFlags?.let { " [doc flags: ${flagFormatter(it)}]" }.orEmpty()
            steps += ProbeStep("Write ${payload.size} bytes", false, describeThrowable(t) + flagNote)
            val cleanup = attemptDelete(created.documentId, actualName ?: probeName)
            steps += cleanup
            return ProbeReport(
                ProbeVerdict.READ_ONLY,
                steps,
                "Koala's provider allowed creating a file but refused writing to it, " +
                    "so Koala Sync stays disabled." +
                    if (!cleanup.ok) " The empty probe file was left behind." else ""
            )
        }
        steps += ProbeStep("Write ${payload.size} bytes", written == payload.size.toLong(), "wrote $written bytes")

        // 4. Read back size.
        val reported = runCatching { folder.reportedSize(created.documentId) }
        val readBack = runCatching { folder.readBackSize(created.documentId) }
        val sizeOk = readBack.getOrNull() == payload.size.toLong() ||
            (readBack.isFailure && reported.getOrNull() == payload.size.toLong())
        steps += ProbeStep(
            "Read back size",
            sizeOk,
            "expected ${payload.size}; provider-reported=" +
                reported.fold({ it?.toString() ?: "<not reported>" }, { describeThrowable(it) }) +
                "; read-back=" +
                readBack.fold({ it.toString() }, { describeThrowable(it) })
        )

        // 5. Flags (informational: tells us whether rename/delete are advertised).
        val flags = runCatching { folder.flags(created.documentId) }.getOrNull()
        steps += ProbeStep(
            "Document flags",
            true,
            if (flags != null) flagFormatter(flags) else "<not reported>"
        )

        // 6. Delete (exactly once).
        val deleteStep = attemptDelete(created.documentId, actualName ?: probeName)
        steps += deleteStep

        val failed = steps.filterNot { it.ok }
        if (failed.isEmpty()) {
            return ProbeReport(
                ProbeVerdict.PASSED,
                steps,
                "Koala's songs folder accepts create, write, and delete. Sync is enabled."
            )
        }

        val summary = buildString {
            if (!deleteStep.ok) {
                append("Create worked but delete failed: the probe file '")
                append(actualName ?: probeName)
                append("' was left in Koala's songs folder (delete it manually). ")
                append("Sync stays disabled because cleaning up partial files needs delete. ")
            }
            if (!nameOk) {
                append("The provider changed the file name, so exact .koala names cannot be guaranteed. ")
            }
            if (!sizeOk) {
                append("The read-back size did not match what was written. ")
            }
            append("Koala Sync stays disabled.")
        }
        return ProbeReport(ProbeVerdict.FAILED, steps, summary)
    }

    private fun attemptDelete(documentId: String, name: String): ProbeStep {
        return try {
            folder.delete(documentId)
            val stillThere = runCatching {
                folder.listChildren().any { it.documentId == documentId }
            }.getOrDefault(false)
            if (stillThere) {
                ProbeStep("Delete $name", false, "delete returned success but the file is still listed")
            } else {
                ProbeStep("Delete $name", true, "deleted")
            }
        } catch (t: Throwable) {
            ProbeStep("Delete $name", false, describeThrowable(t) + " (file left in place; not retried)")
        }
    }
}
