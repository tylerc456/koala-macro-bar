package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream

class KoalaWriteProbeTest {

    @Test
    fun passesWhenCreateWriteReadBackAndDeleteSucceed() {
        val fake = FakeSongsFolder(dirFlags = 0x08)
        val report = KoalaWriteProbe(fake, clock = { 123456L }).run()

        assertEquals(ProbeVerdict.PASSED, report.verdict)
        assertTrue(report.steps.all { it.ok })
        assertTrue("Probe file should be cleaned up", fake.listChildren().isEmpty())
        assertEquals(1, fake.deleteAttempts)
    }

    @Test
    fun reportsReadOnlyWithFolderFlagsWhenCreateFails() {
        val fake = FakeSongsFolder(
            dirFlags = 0x00,
            createError = UnsupportedOperationException("createDocument not supported")
        )
        val report = KoalaWriteProbe(
            folder = fake,
            flagFormatter = { "0x${Integer.toHexString(it)} (none)" }
        ).run()

        assertEquals(ProbeVerdict.READ_ONLY, report.verdict)
        val createStep = report.steps.first { it.name.startsWith("Create") }
        assertFalse(createStep.ok)
        assertTrue(createStep.detail.contains("UnsupportedOperationException"))
        assertTrue(createStep.detail.contains("0x0 (none)"))
    }

    @Test
    fun reportsReadOnlyAndCleansUpWhenWriteFails() {
        val fake = FakeSongsFolder(
            dirFlags = 0x08,
            docFlags = 0x04,
            writeError = SecurityException("read-only stream")
        )
        val report = KoalaWriteProbe(fake).run()

        assertEquals(ProbeVerdict.READ_ONLY, report.verdict)
        val writeStep = report.steps.first { it.name.startsWith("Write") }
        assertFalse(writeStep.ok)
        assertTrue(writeStep.detail.contains("SecurityException"))
        assertTrue(writeStep.detail.contains("0x4"))
        assertEquals(1, fake.deleteAttempts)
        assertTrue(fake.listChildren().isEmpty())
    }

    @Test
    fun reportsFailedAndDoesNotRetryWhenDeleteFails() {
        val fake = FakeSongsFolder(
            dirFlags = 0x08,
            deleteError = UnsupportedOperationException("delete unsupported")
        )
        val report = KoalaWriteProbe(fake).run()

        assertEquals(ProbeVerdict.FAILED, report.verdict)
        assertEquals("Must never retry delete in a loop", 1, fake.deleteAttempts)
        assertEquals(1, fake.listChildren().size)
        assertTrue(report.summary.contains("Create worked but delete failed"))
        assertTrue(report.summary.contains(".macrobar-probe"))
        val deleteStep = report.steps.first { it.name.startsWith("Delete") }
        assertFalse(deleteStep.ok)
        assertTrue(deleteStep.detail.contains("UnsupportedOperationException"))
    }

    @Test
    fun reportsFailedWhenProviderAppendsExtensionToProbeName() {
        val fake = FakeSongsFolder(
            dirFlags = 0x08,
            nameMangler = { "$it.bin" }
        )
        val report = KoalaWriteProbe(fake).run()

        assertEquals(ProbeVerdict.FAILED, report.verdict)
        val nameStep = report.steps.first { it.name == "Check display name" }
        assertFalse(nameStep.ok)
        assertTrue(nameStep.detail.contains(".macrobar-probe.bin"))
        // Still cleans up the mangled probe file cleanly.
        assertTrue(fake.listChildren().isEmpty())
    }

    private class FakeSongsFolder(
        private val dirFlags: Int? = 0x08,
        private val docFlags: Int? = 0x46,
        private val createError: Throwable? = null,
        private val writeError: Throwable? = null,
        private val deleteError: Throwable? = null,
        private val nameMangler: (String) -> String = { it }
    ) : KoalaSongsFolder {

        private data class Stored(var name: String, var bytes: ByteArray)
        private val files = LinkedHashMap<String, Stored>()
        private var seq = 1
        var deleteAttempts = 0

        override fun folderFlags(): Int? = dirFlags

        override fun listChildren(): List<FolderEntry> = files.map { (id, s) ->
            FolderEntry(
                documentId = id,
                name = s.name,
                mimeType = KoalaSyncConstants.WRITE_MIME_TYPE,
                size = s.bytes.size.toLong(),
                lastModified = 1000L,
                flags = docFlags ?: 0,
                isDirectory = false
            )
        }

        override fun createFile(name: String, mimeType: String): CreatedDocument {
            createError?.let { throw it }
            val actualName = nameMangler(name)
            val id = "doc-${seq++}"
            files[id] = Stored(actualName, ByteArray(0))
            return CreatedDocument(id, actualName)
        }

        override fun write(documentId: String, input: InputStream): Long {
            writeError?.let { throw it }
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            val bytes = out.toByteArray()
            files.getValue(documentId).bytes = bytes
            return bytes.size.toLong()
        }

        override fun reportedSize(documentId: String): Long? = files[documentId]?.bytes?.size?.toLong()

        override fun readBackSize(documentId: String): Long = files.getValue(documentId).bytes.size.toLong()

        override fun displayName(documentId: String): String? = files[documentId]?.name

        override fun flags(documentId: String): Int? = docFlags

        override fun rename(documentId: String, newName: String): String {
            files.getValue(documentId).name = nameMangler(newName)
            return documentId
        }

        override fun delete(documentId: String) {
            deleteAttempts++
            deleteError?.let { throw it }
            files.remove(documentId)
        }
    }
}
