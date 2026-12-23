package com.koalamacrobar.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

class KoalaHaloBgWriterTest {

    private val validPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    )

    @Test
    fun writesVerifiedHaloBgViaPartialAndRename() {
        val folder = FakeKoalaRootFolder(authority = "com.elf.koala.documents", rootName = "Koala")
        val writer = KoalaHaloBgWriter(rootFolder = folder, pngBytesProvider = { validPng })

        val result = writer.writeHaloBg()
        assertTrue("Expected Success, got $result", result is HaloBgWriteResult.Success)
        val success = result as HaloBgWriteResult.Success
        assertEquals("bg.png", success.fileName)
        assertEquals(validPng.size.toLong(), success.bytesWritten)
        assertFalse(success.replacedExisting)
        assertArrayEquals(validPng, folder.fileBytesByName("bg.png"))
        assertEquals(1, folder.listChildren().size)
    }

    @Test
    fun replacesExistingBgPngAndCleansStalePartial() {
        val folder = FakeKoalaRootFolder(authority = "com.elf.koala.documents", rootName = "Koala")
        folder.seedFile("bg.png", byteArrayOf(1, 2, 3))
        folder.seedFile("bg.png.partial", byteArrayOf(9, 9))
        val writer = KoalaHaloBgWriter(rootFolder = folder, pngBytesProvider = { validPng })

        val result = writer.writeHaloBg()
        assertTrue(result is HaloBgWriteResult.Success)
        assertTrue((result as HaloBgWriteResult.Success).replacedExisting)
        assertArrayEquals(validPng, folder.fileBytesByName("bg.png"))
        assertEquals(listOf("bg.png"), folder.listChildren().map { it.name })
    }

    @Test
    fun fallsBackToDirectWriteWhenRenameThrows() {
        val folder = FakeKoalaRootFolder(
            authority = "com.elf.koala.documents",
            rootName = "Koala",
            failRename = true
        )
        val writer = KoalaHaloBgWriter(rootFolder = folder, pngBytesProvider = { validPng })

        val result = writer.writeHaloBg()
        assertTrue(result is HaloBgWriteResult.Success)
        val success = result as HaloBgWriteResult.Success
        assertTrue(success.note?.contains("rename unsupported") == true)
        assertArrayEquals(validPng, folder.fileBytesByName("bg.png"))
    }

    @Test
    fun refusesExternalStorageAndSongsSubfolderAndInvalidPng() {
        val extFolder = FakeKoalaRootFolder(
            authority = "com.android.externalstorage.documents",
            rootName = "Koala"
        )
        val extRes = KoalaHaloBgWriter(extFolder, { validPng }).writeHaloBg()
        assertTrue(extRes is HaloBgWriteResult.Failure)

        val songsFolder = FakeKoalaRootFolder(
            authority = "com.elf.koala.documents",
            rootName = "songs"
        )
        val songsRes = KoalaHaloBgWriter(songsFolder, { validPng }).writeHaloBg()
        assertTrue(songsRes is HaloBgWriteResult.Failure)

        val koalaFolder = FakeKoalaRootFolder(
            authority = "com.elf.koala.documents",
            rootName = "Koala"
        )
        val badPngRes = KoalaHaloBgWriter(koalaFolder, { "not-a-png".toByteArray() }).writeHaloBg()
        assertTrue(badPngRes is HaloBgWriteResult.Failure)
    }

    @Test
    fun haloSpecBoundsStayWithinCanvas() {
        val spec = KoalaHaloBgSpec()
        val bounds = spec.haloBoundsPx()
        assertEquals(4, bounds.size)
        assertTrue(bounds[0] in 0 until bounds[2])
        assertTrue(bounds[1] in 0 until bounds[3])
        assertTrue(bounds[2] <= spec.width)
        assertTrue(bounds[3] <= spec.height)
    }

    private class FakeKoalaRootFolder(
        override val authority: String?,
        override val rootName: String?,
        private val failRename: Boolean = false
    ) : KoalaRootFolder {
        private var nextId = 1
        private val files = linkedMapOf<String, Pair<String, ByteArray>>()

        fun seedFile(name: String, bytes: ByteArray) {
            files["doc_${nextId++}"] = name to bytes
        }

        fun fileBytesByName(name: String): ByteArray? =
            files.values.firstOrNull { it.first == name }?.second

        override fun rootFlags(): Int = 0

        override fun listChildren(): List<FolderEntry> = files.map { (id, pair) ->
            FolderEntry(
                documentId = id,
                name = pair.first,
                mimeType = "application/octet-stream",
                isDirectory = false,
                size = pair.second.size.toLong(),
                lastModified = 1000L,
                flags = 0
            )
        }

        override fun createFile(name: String, mimeType: String): CreatedDocument {
            val id = "doc_${nextId++}"
            files[id] = name to ByteArray(0)
            return CreatedDocument(id, name)
        }

        override fun write(documentId: String, input: InputStream): Long {
            val bytes = input.readBytes()
            val name = files[documentId]?.first ?: error("Missing $documentId")
            files[documentId] = name to bytes
            return bytes.size.toLong()
        }

        override fun readBackSize(documentId: String): Long =
            files[documentId]?.second?.size?.toLong() ?: error("Missing $documentId")

        override fun reportedSize(documentId: String): Long? =
            files[documentId]?.second?.size?.toLong()

        override fun displayName(documentId: String): String? = files[documentId]?.first

        override fun rename(documentId: String, newName: String): String {
            if (failRename) throw UnsupportedOperationException("Rename unsupported")
            val bytes = files[documentId]?.second ?: error("Missing $documentId")
            files[documentId] = newName to bytes
            return documentId
        }

        override fun delete(documentId: String) {
            files.remove(documentId)
        }
    }
}
