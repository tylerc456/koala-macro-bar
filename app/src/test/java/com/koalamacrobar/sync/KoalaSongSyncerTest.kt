package com.koalamacrobar.sync

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

class KoalaSongSyncerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun downloadsNewSongViaPartialAndRenameThenSecondSyncIsNoOp() = runTest {
        val payload = "PK\u0003\u0004fake-koala-song-zip".toByteArray()
        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(mapOf("drv-1" to ("MarkVMLofi.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val first = syncer.run()
        assertNull(first.fatalError)
        assertEquals(1, first.items.size)
        assertEquals(SyncOutcome.DOWNLOADED, first.items.single().outcome)
        assertEquals(listOf("MarkVMLofi.koala"), folder.names())
        assertArrayEquals(payload, folder.bytesByName("MarkVMLofi.koala"))
        assertTrue(folder.operations.any { it.startsWith("create:MarkVMLofi.koala.partial") })
        assertTrue(folder.operations.any { it == "rename:MarkVMLofi.koala" })

        // Immediate second sync: nothing duplicated, reports already synced.
        folder.operations.clear()
        val second = syncer.run()
        assertEquals(SyncOutcome.ALREADY_SYNCED, second.items.single().outcome)
        assertEquals(listOf("MarkVMLofi.koala"), folder.names())
        assertTrue("No writes should occur on repeat sync", folder.operations.isEmpty())
    }

    @Test
    fun fallsBackToDirectWriteWhenRenameIsUnsupported() = runTest {
        val payload = "koala-bytes-direct".toByteArray()
        val folder = InMemorySongsFolder(renameError = UnsupportedOperationException("no rename"))
        val source = InMemorySongSource(mapOf("drv-1" to ("DirectSong.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.DOWNLOADED, report.items.single().outcome)
        assertTrue(report.items.single().detail.contains("rename unsupported"))
        assertEquals(listOf("DirectSong.koala"), folder.names())
        assertArrayEquals(payload, folder.bytesByName("DirectSong.koala"))
        assertTrue(store.pendingPartials("koala::songs").isEmpty())
    }

    @Test
    fun neverOverwritesUserSongAndReplacesOnlyMacroBarSong() = runTest {
        val userBytes = "USER_ORIGINAL_SONG".toByteArray()
        val markV1 = "MARK_V1_DATA".toByteArray()
        val markV2 = "MARK_V2_UPDATED_DATA".toByteArray()

        val folder = InMemorySongsFolder()
        folder.seed("UserSong.koala", userBytes)

        val source = InMemorySongSource(
            mutableMapOf(
                "drv-user" to ("UserSong.koala" to "DIFFERENT_DRIVE_VERSION".toByteArray()),
                "drv-mark" to ("MarkSong.koala" to markV1)
            )
        )
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val first = syncer.run()
        val byName1 = first.items.associateBy { it.name }
        assertEquals(SyncOutcome.SKIPPED, byName1.getValue("UserSong.koala").outcome)
        assertTrue(byName1.getValue("UserSong.koala").detail.contains("skipped, already exists"))
        assertEquals(SyncOutcome.DOWNLOADED, byName1.getValue("MarkSong.koala").outcome)
        assertArrayEquals(userBytes, folder.bytesByName("UserSong.koala"))
        assertArrayEquals(markV1, folder.bytesByName("MarkSong.koala"))

        // Update Mark's song in Drive; UserSong stays untouched, MarkSong is replaced.
        source.files["drv-mark"] = "MarkSong.koala" to markV2
        val second = syncer.run()
        val byName2 = second.items.associateBy { it.name }
        assertEquals(SyncOutcome.SKIPPED, byName2.getValue("UserSong.koala").outcome)
        assertEquals(SyncOutcome.REPLACED, byName2.getValue("MarkSong.koala").outcome)
        assertArrayEquals(userBytes, folder.bytesByName("UserSong.koala"))
        assertArrayEquals(markV2, folder.bytesByName("MarkSong.koala"))
    }

    @Test
    fun failsAndCleansUpWhenProviderAppendsExtension() = runTest {
        val payload = "koala-bytes".toByteArray()
        val folder = InMemorySongsFolder(nameMangler = { name ->
            if (name.endsWith(".koala")) "$name.bin" else name
        })
        val source = InMemorySongSource(mapOf("drv-1" to ("Mangled.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.FAILED, report.items.single().outcome)
        assertTrue(report.items.single().detail.contains("Mangled.koala.bin"))
        assertTrue("Mangled file should be cleaned up", folder.names().isEmpty())
        assertTrue("Failed sync must not record ownership", store.records("koala::songs").isEmpty())
    }

    @Test
    fun cleansUpPartialOnWriteSizeMismatch() = runTest {
        val payload = "0123456789".toByteArray()
        val folder = InMemorySongsFolder(truncateWriteTo = 4)
        val source = InMemorySongSource(mapOf("drv-1" to ("Short.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.FAILED, report.items.single().outcome)
        assertTrue("Partial must be cleaned up on failure", folder.names().isEmpty())
        assertTrue(store.pendingPartials("koala::songs").isEmpty())
        assertTrue(store.records("koala::songs").isEmpty())
    }

    @Test
    fun cleansUpOnlyTrackedPendingPartialsFromInterruptedSync() = runTest {
        val folder = InMemorySongsFolder()
        folder.seed("OldCrash.koala.partial", "half".toByteArray())
        folder.seed("NotOurs.koala.partial", "keep-me".toByteArray())

        val store = InMemoryRecordStore()
        store.addPendingPartial("koala::songs", "OldCrash.koala.partial")

        val source = InMemorySongSource(emptyMap())
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        syncer.run()
        assertFalse(folder.names().contains("OldCrash.koala.partial"))
        assertTrue("Untracked partial must never be deleted", folder.names().contains("NotOurs.koala.partial"))
        assertTrue(store.pendingPartials("koala::songs").isEmpty())
    }

    @Test
    fun failsBeforeTouchingKoalaFolderWhenDownloadMd5Mismatches() = runTest {
        val payload = "good-bytes".toByteArray()
        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(
            mapOf("drv-1" to ("Corrupt.koala" to payload)),
            reportedMd5Override = "00000000000000000000000000000000"
        )
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.FAILED, report.items.single().outcome)
        assertTrue(report.items.single().detail.contains("MD5"))
        assertTrue("Koala folder should not be mutated on download error", folder.operations.isEmpty())
    }

    @Test
    fun logsAllPhasesInOrderFromAuthToDone() = runTest {
        val payload = "koala-bytes".toByteArray()
        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(mapOf("drv-1" to ("Beat.koala" to payload)))
        val store = InMemoryRecordStore()
        val logs = mutableListOf<String>()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            log = { logs += it }
        )

        val report = syncer.run()
        assertNull(report.fatalError)
        assertTrue("Expected auth phase log in $logs", logs.any { it.startsWith("Auth: checking") })
        assertTrue("Expected auth OK log in $logs", logs.any { it == "Auth: OK" })
        assertTrue("Expected Koala folder log in $logs", logs.any { it.startsWith("Koala folder:") })
        assertTrue("Expected Drive count log in $logs", logs.any { it.contains("1 .koala file(s) found") })
        assertTrue("Expected Downloading log in $logs", logs.any { it.startsWith("Downloading Beat.koala") })
        assertTrue("Expected Writing log in $logs", logs.any { it.startsWith("Writing Beat.koala") })
        assertTrue("Expected outcome log in $logs", logs.any { it.startsWith("downloaded: Beat.koala") })
        assertTrue("Expected Sync done log in $logs", logs.last().startsWith("Sync done:"))
    }

    @Test
    fun timesOutOnHungDriveAuthAndReportsFailure() = runTest {
        val folder = InMemorySongsFolder()
        val source = object : KoalaSongSource {
            override suspend fun checkAuth() {
                delay(60_000)
            }
            override suspend fun listSongs(): List<DriveSongFile> = emptyList()
            override suspend fun download(file: DriveSongFile, dest: File): Long = 0L
        }
        val logs = mutableListOf<String>()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = InMemoryRecordStore(),
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            authTimeoutMs = 1_000L,
            log = { logs += it }
        )

        val report = syncer.run()
        assertNotNull(report.fatalError)
        assertTrue("Expected timeout message, got: ${report.fatalError}", report.fatalError!!.contains("timed out"))
        assertTrue(logs.any { it.contains("ERROR:") && it.contains("timed out") })
    }

    @Test
    fun timesOutOnHungDriveListAndReportsFailure() = runTest {
        val folder = InMemorySongsFolder()
        val source = object : KoalaSongSource {
            override suspend fun listSongs(): List<DriveSongFile> {
                delay(60_000)
                return emptyList()
            }
            override suspend fun download(file: DriveSongFile, dest: File): Long = 0L
        }
        val logs = mutableListOf<String>()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = InMemoryRecordStore(),
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            listTimeoutMs = 1_000L,
            log = { logs += it }
        )

        val report = syncer.run()
        assertNotNull(report.fatalError)
        assertTrue("Expected timeout message, got: ${report.fatalError}", report.fatalError!!.contains("timed out"))
        assertTrue(logs.any { it.contains("ERROR:") && it.contains("timed out") })
    }

    @Test
    fun timesOutOnHungFileDownloadAndContinuesRemainingFiles() = runTest {
        val goodPayload = "good-song-bytes".toByteArray()
        val goodMd5 = MessageDigest.getInstance("MD5").digest(goodPayload).joinToString("") { "%02x".format(it) }
        val folder = InMemorySongsFolder()
        val source = object : KoalaSongSource {
            override suspend fun listSongs(): List<DriveSongFile> = listOf(
                DriveSongFile("drv-slow", "A_Hung.koala", 100L, null, "2026-12-22T12:00:00Z"),
                DriveSongFile("drv-good", "B_Good.koala", goodPayload.size.toLong(), goodMd5, "2026-12-22T12:00:00Z")
            )
            override suspend fun download(file: DriveSongFile, dest: File): Long {
                if (file.id == "drv-slow") {
                    delay(120_000)
                }
                dest.writeBytes(goodPayload)
                return goodPayload.size.toLong()
            }
        }
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            downloadTimeoutMs = 1_000L
        )

        val report = syncer.run()
        assertNull(report.fatalError)
        val byName = report.items.associateBy { it.name }
        assertEquals(SyncOutcome.FAILED, byName.getValue("A_Hung.koala").outcome)
        assertTrue(byName.getValue("A_Hung.koala").detail.contains("timed out"))
        assertEquals(SyncOutcome.DOWNLOADED, byName.getValue("B_Good.koala").outcome)
        assertEquals(listOf("B_Good.koala"), folder.names())
    }

    // ---- Test doubles ------------------------------------------------------------------

    private class InMemorySongsFolder(
        private val renameError: Throwable? = null,
        private val nameMangler: (String) -> String = { it },
        private val truncateWriteTo: Int? = null
    ) : KoalaSongsFolder {

        private data class Stored(var name: String, var bytes: ByteArray, var mod: Long)
        private val docs = LinkedHashMap<String, Stored>()
        private var seq = 1
        private var modClock = 10_000L
        val operations = mutableListOf<String>()

        fun seed(name: String, bytes: ByteArray): String {
            val id = "seed-${seq++}"
            docs[id] = Stored(name, bytes.copyOf(), modClock++)
            return id
        }

        fun names(): List<String> = docs.values.map { it.name }
        fun bytesByName(name: String): ByteArray = docs.values.first { it.name == name }.bytes

        override fun listChildren(): List<FolderEntry> = docs.map { (id, s) ->
            FolderEntry(id, s.name, KoalaSyncConstants.WRITE_MIME_TYPE, s.bytes.size.toLong(), s.mod, 0x46, false)
        }

        override fun createFile(name: String, mimeType: String): CreatedDocument {
            val actual = nameMangler(name)
            operations += "create:$actual"
            val id = "doc-${seq++}"
            docs[id] = Stored(actual, ByteArray(0), modClock++)
            return CreatedDocument(id, actual)
        }

        override fun write(documentId: String, input: InputStream): Long {
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            val all = out.toByteArray()
            val stored = if (truncateWriteTo != null) all.copyOf(truncateWriteTo.coerceAtMost(all.size)) else all
            docs.getValue(documentId).apply {
                bytes = stored
                mod = modClock++
            }
            operations += "write:${stored.size}"
            return stored.size.toLong()
        }

        override fun reportedSize(documentId: String): Long? = docs[documentId]?.bytes?.size?.toLong()
        override fun readBackSize(documentId: String): Long = docs.getValue(documentId).bytes.size.toLong()
        override fun displayName(documentId: String): String? = docs[documentId]?.name
        override fun flags(documentId: String): Int = 0x46

        override fun rename(documentId: String, newName: String): String {
            renameError?.let { throw it }
            val actual = nameMangler(newName)
            docs.getValue(documentId).name = actual
            operations += "rename:$actual"
            return documentId
        }

        override fun delete(documentId: String) {
            val removed = docs.remove(documentId)
            operations += "delete:${removed?.name ?: documentId}"
        }
    }

    private class InMemorySongSource(
        initial: Map<String, Pair<String, ByteArray>>,
        private val reportedMd5Override: String? = null
    ) : KoalaSongSource {
        val files = initial.toMutableMap()

        override suspend fun listSongs(): List<DriveSongFile> = files.map { (id, pair) ->
            val (name, bytes) = pair
            val md5 = reportedMd5Override ?: MessageDigest.getInstance("MD5")
                .digest(bytes).joinToString("") { "%02x".format(it) }
            DriveSongFile(id, name, bytes.size.toLong(), md5, "2026-12-22T12:00:00Z")
        }

        override suspend fun download(file: DriveSongFile, dest: File): Long {
            val bytes = files.getValue(file.id).second
            dest.writeBytes(bytes)
            return bytes.size.toLong()
        }
    }

    private class InMemoryRecordStore : SyncRecordStore {
        private val records = mutableListOf<SyncedSongRecord>()
        private val pending = LinkedHashSet<Pair<String, String>>()

        override fun records(folderKey: String): List<SyncedSongRecord> =
            records.filter { it.folderKey == folderKey }

        override fun upsert(record: SyncedSongRecord) {
            records.removeAll {
                it.folderKey == record.folderKey && it.localName.equals(record.localName, ignoreCase = true)
            }
            records += record
        }

        override fun pendingPartials(folderKey: String): Set<String> =
            pending.filter { it.first == folderKey }.map { it.second }.toSet()

        override fun addPendingPartial(folderKey: String, name: String) {
            pending += folderKey to name
        }

        override fun removePendingPartial(folderKey: String, name: String) {
            pending -= folderKey to name
        }
    }
}
