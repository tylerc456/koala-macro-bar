package com.koalamacrobar.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class RelayClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun configValidationRequiresHttpsHostAndToken() {
        assertNull(RelayConfig.validate("https://koala-relay.tylerc456.workers.dev", "tok"))
        assertNotNull(RelayConfig.validate("http://koala-relay.tylerc456.workers.dev", "tok"))
        assertNotNull(RelayConfig.validate("", "tok"))
        assertNotNull(RelayConfig.validate("https://localhost", "tok"))
        assertNotNull(RelayConfig.validate("https://koala-relay.tylerc456.workers.dev", " "))
    }

    @Test
    fun uploadRequestCarriesBearerTokenAndCompactMetadataHeader() {
        val bundle = File(tempFolder.newFolder("b"), "bundle.zip").apply { writeBytes(byteArrayOf(1, 2)) }
        val request = RelayClient.buildUploadRequest(
            config = RelayConfig("https://relay.example.com/", "phone-secret"),
            bundleFile = bundle,
            metadataJson = "{\n  \"source\": \"instructions_pad\",\n  \"publish_back_as\": \"song.koala\"\n}"
        )
        assertEquals("https://relay.example.com/bundles", request.url.toString())
        assertEquals("Bearer phone-secret", request.header("Authorization"))
        val meta = request.header("x-meta")!!
        assertTrue("x-meta must be single-line JSON", !meta.contains('\n'))
        assertTrue(meta.contains("publish_back_as"))
    }

    @Test
    fun resultRequestTargetsBundleResultRoute() {
        val request = RelayClient.buildResultRequest(
            RelayConfig("https://relay.example.com", "phone-secret"),
            "abc-123"
        )
        assertEquals(
            "https://relay.example.com/bundles/abc-123/result",
            request.url.toString()
        )
        assertEquals("GET", request.method)
    }

    @Test
    fun parseUploadResponseExtractsBundleId() {
        val result = RelayClient.parseUploadResponse("""{"id":"bundle-1","bytes":1234}""")
        assertEquals("bundle-1", result.bundleId)
        assertEquals(1234L, result.bytes)
    }

    @Test
    fun bundleZipContainsAudioMetadataAndHandoffSong() {
        val dir = tempFolder.newFolder("zip")
        val audio = File(dir, "prompt.m4a").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val song = File(dir, "base.koala").apply { writeBytes(byteArrayOf(5, 4, 3, 2)) }
        val out = File(dir, "bundle.zip")
        RelayClient.buildBundleZip(
            outFile = out,
            audioFile = audio,
            audioEntryName = "instructions-pad-20261223-120000.m4a",
            metadataJson = """{"source":"instructions_pad"}""",
            handoffSongFile = song,
            handoffEntryName = "handoff-instructions-pad-20261223-120000-song.koala"
        )
        ZipFile(out).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(
                listOf(
                    "instructions-pad-20261223-120000.m4a",
                    "metadata.json",
                    "handoff-instructions-pad-20261223-120000-song.koala"
                ),
                names
            )
        }
    }

    @Test
    fun uploadRequestEscapesNonAsciiMetadataSoHeaderIsLegal() {
        val bundle = File(tempFolder.newFolder("na"), "bundle.zip").apply { writeBytes(byteArrayOf(1)) }
        val request = RelayClient.buildUploadRequest(
            config = RelayConfig("https://relay.example.com", "phone-secret"),
            bundleFile = bundle,
            metadataJson = "{\"publish_back_as\":\"Café ♪.koala\"}"
        )
        val meta = request.header("x-meta")!!
        assertTrue(meta.all { it.code in 0x20..0x7e })
        assertEquals("Café ♪.koala", org.json.JSONObject(meta).getString("publish_back_as"))
    }

    @Test
    fun configToStringRedactsToken() {
        val text = RelayConfig("https://relay.example.com", "phone-secret").toString()
        assertTrue(!text.contains("phone-secret"))
    }

    @Test
    fun validationAcceptsMixedCaseHttpsAndRejectsPlainHttp() {
        assertNull(RelayConfig.validate("HTTPS://relay.example.com", "tok"))
        assertNull(RelayConfig.validate("Https://relay.example.com/", "tok"))
        assertNotNull(RelayConfig.validate("ftp://relay.example.com", "tok"))
    }

    @Test
    fun defaultClientDoesNotFollowRedirects() {
        val client = RelayClient.defaultHttpClient()
        assertTrue(!client.followRedirects && !client.followSslRedirects)
    }
}
