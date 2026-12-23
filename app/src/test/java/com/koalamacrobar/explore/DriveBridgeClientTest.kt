package com.koalamacrobar.explore

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveBridgeClientTest {

    @Test
    fun multipartRelatedBodyEncodesValidDriveV3Upload() {
        val client = GoogleDriveBridgeClient(
            tokenProvider = object : DriveTokenProvider {
                override suspend fun getAccessToken(): String = "fake"
                override suspend fun invalidateToken(token: String) = Unit
            }
        )

        val body = client.buildMultipartRelatedBody(
            metadataJson = """{"name":"step-001.jpg","parents":["abc123"]}""",
            mediaBody = byteArrayOf(1, 2, 3, 4).toRequestBody("image/png".toMediaType())
        )

        val contentType = body.contentType().toString()
        assertTrue("Expected multipart/related, got $contentType", contentType.startsWith("multipart/related; boundary="))

        val buffer = Buffer()
        body.writeTo(buffer)
        val wire = buffer.readUtf8()

        assertTrue(
            "Expected JSON Content-Type header in:\n$wire",
            wire.contains("Content-Type: application/json; charset=utf-8", ignoreCase = true)
        )
        assertTrue(wire.contains("""{"name":"step-001.jpg","parents":["abc123"]}"""))
        assertTrue(wire.contains("Content-Type: image/png"))
    }

    @Test
    fun escapeDriveQueryLiteralHandlesQuotesAndBackslashes() {
        assertEquals("Agent\\'s\\\\Bridge", GoogleDriveBridgeClient.escapeDriveQueryLiteral("Agent's\\Bridge"))
    }

    @Test
    fun retryPolicyRespectsRetryAfterAndCapsBackoff() {
        val policy = DriveRetryPolicy(
            maxAttempts = 6,
            initialBackoffMs = 2_000L,
            maxBackoffMs = 60_000L,
            jitterRatio = 0.0
        )
        assertEquals(2_000L, policy.computeDelayMs(attempt = 1))
        assertEquals(4_000L, policy.computeDelayMs(attempt = 2))
        assertEquals(60_000L, policy.computeDelayMs(attempt = 10))
        assertEquals(15_000L, policy.computeDelayMs(attempt = 1, retryAfterSeconds = 15L))
        assertEquals(60_000L, policy.computeDelayMs(attempt = 1, retryAfterSeconds = 120L))
    }

    @Test
    fun parseFileListPageDecodesMetadataAndNextPageToken() {
        val json = """
            {
              "nextPageToken": "tok-2",
              "files": [
                {
                  "id": "f1",
                  "name": "MarkVMLofi.koala",
                  "mimeType": "application/octet-stream",
                  "size": "48120",
                  "md5Checksum": "abcdef012345",
                  "modifiedTime": "2026-12-22T18:00:00.000Z"
                },
                {
                  "id": "f2",
                  "name": "notes.txt"
                }
              ]
            }
        """.trimIndent()

        val (files, next) = GoogleDriveBridgeClient.parseFileListPage(json)
        assertEquals("tok-2", next)
        assertEquals(2, files.size)
        assertEquals("f1", files[0].id)
        assertEquals("MarkVMLofi.koala", files[0].name)
        assertEquals(48120L, files[0].size)
        assertEquals("abcdef012345", files[0].md5Checksum)
        assertEquals("2026-12-22T18:00:00.000Z", files[0].modifiedTime)
        assertEquals(null, files[1].size)
        assertEquals(null, files[1].md5Checksum)
    }
}
