package com.koalamacrobar.explore

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64

class GmailWakePingClientTest {

    @Test
    fun defaultConstantsMatchSpec() {
        assertEquals("mark88@muse.ai", GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL)
        assertEquals("INSTRUCTIONS pad upload", GmailWakePingConstants.SUBJECT)
        assertEquals(2, GmailWakePingConstants.MAX_ATTEMPTS)
    }

    @Test
    fun buildSendRequestJsonEncodesValidBase64UrlRfc2822MessageWithAllRequiredFields() {
        val payload = EmailWakePingPayload(
            driveFileId = "drv_file_987654",
            driveFileName = "instructions-pad-20261223-070500.m4a",
            timestampIso = "2026-12-23T07:05:00Z",
            songName = "MarkVMHouse.koala",
            exploreSessionId = "2026-12-23-0705",
            durationMs = 7_400L
        )

        val requestJson = GmailWakePingFormatter.buildSendRequestJson(
            fromEmail = "tyler@example.com",
            toEmail = "mark88@muse.ai",
            payload = payload
        )

        val rawEncoded = JSONObject(requestJson).getString("raw")
        assertFalse("Base64URL must not contain '+'", rawEncoded.contains('+'))
        assertFalse("Base64URL must not contain '/'", rawEncoded.contains('/'))
        assertFalse("Base64URL must not contain '=' padding", rawEncoded.contains('='))

        val decoded = String(Base64.getUrlDecoder().decode(rawEncoded), Charsets.UTF_8)
        assertTrue("Expected From header in:\n$decoded", decoded.contains("From: tyler@example.com\r\n"))
        assertTrue("Expected To header in:\n$decoded", decoded.contains("To: mark88@muse.ai\r\n"))
        assertTrue(
            "Expected exact Subject header in:\n$decoded",
            decoded.contains("Subject: INSTRUCTIONS pad upload\r\n")
        )
        assertTrue(decoded.contains("Content-Type: text/plain; charset=\"UTF-8\"\r\n"))
        assertTrue("Expected Drive File ID in body:\n$decoded", decoded.contains("Drive File ID: drv_file_987654"))
        assertTrue(
            "Expected File Name in body:\n$decoded",
            decoded.contains("File Name: instructions-pad-20261223-070500.m4a")
        )
        assertTrue(
            "Expected Timestamp in body:\n$decoded",
            decoded.contains("Timestamp: 2026-12-23T07:05:00Z")
        )
        assertTrue(
            "Expected Song Name in body:\n$decoded",
            decoded.contains("Song Name: MarkVMHouse.koala")
        )
        assertTrue(
            "Expected Explore Session in body:\n$decoded",
            decoded.contains("Explore Session: 2026-12-23-0705")
        )
    }

    @Test
    fun emailValidationAndHeaderSanitizationGuardAgainstMalformedInput() {
        assertTrue(GmailWakePingFormatter.isValidEmail("mark88@muse.ai"))
        assertTrue(GmailWakePingFormatter.isValidEmail("tyler.c+koala@gmail.com"))
        assertFalse(GmailWakePingFormatter.isValidEmail(""))
        assertFalse(GmailWakePingFormatter.isValidEmail("not-an-email"))
        assertFalse(GmailWakePingFormatter.isValidEmail("mark@localhost"))
        assertFalse(GmailWakePingFormatter.isValidEmail("mark@muse.ai\r\nBcc: evil@test.com"))

        val sanitized = GmailWakePingFormatter.sanitizeHeaderValue("INSTRUCTIONS\r\nBcc: bad@example.com")
        assertFalse(sanitized.contains('\r'))
        assertFalse(sanitized.contains('\n'))
    }

    @Test
    fun sendsEmailAndRetriesOnceOnTransientNetworkError() = runTest {
        val tokens = FakeGmailTokenProvider(email = "tyler@gmail.com", tokens = ArrayDeque(listOf("tok-1", "tok-1")))
        var postCalls = 0
        var sleepCalls = 0
        var capturedUrl: String? = null
        var capturedToken: String? = null
        var capturedBody: String? = null

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            isEnabled = { true },
            getRecipientEmail = { "mark88@muse.ai" },
            sleepFn = { sleepCalls++ },
            retryDelayMs = 500L,
            httpPostExecutor = { url, token, jsonBody ->
                postCalls++
                capturedUrl = url
                capturedToken = token
                capturedBody = jsonBody
                if (postCalls == 1) {
                    Result.failure(IOException("Temporary socket reset"))
                } else {
                    Result.success("""{"id":"gmail_msg_42"}""")
                }
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue("Expected Sent on retry, got $outcome", outcome is WakePingOutcome.Sent)
        val sent = outcome as WakePingOutcome.Sent
        assertEquals("gmail_msg_42", sent.messageId)
        assertEquals("mark88@muse.ai", sent.recipient)
        assertEquals(2, sent.attempts)
        assertEquals(2, postCalls)
        assertEquals(1, sleepCalls)
        assertEquals(GmailWakePingConstants.SEND_URL, capturedUrl)
        assertEquals("tok-1", capturedToken)
        assertTrue(JSONObject(capturedBody!!).has("raw"))
    }

    @Test
    fun failsAfterSingleRetryWhenTransientErrorPersists() = runTest {
        val tokens = FakeGmailTokenProvider(email = "tyler@gmail.com")
        var postCalls = 0
        var sleepCalls = 0

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            sleepFn = { sleepCalls++ },
            httpPostExecutor = { _, _, _ ->
                postCalls++
                Result.failure(GmailHttpException(503, "Service Unavailable"))
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue("Expected Failed, got $outcome", outcome is WakePingOutcome.Failed)
        val failed = outcome as WakePingOutcome.Failed
        assertFalse(failed.isAuthError)
        assertEquals(2, failed.attempts)
        assertEquals(2, postCalls)
        assertEquals(1, sleepCalls)
    }

    @Test
    fun refreshesTokenOnceOn401AndSucceeds() = runTest {
        val tokens = FakeGmailTokenProvider(
            email = "tyler@gmail.com",
            tokens = ArrayDeque(listOf("expired-tok", "fresh-tok"))
        )
        val seenTokens = mutableListOf<String>()

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            sleepFn = {},
            httpPostExecutor = { _, token, _ ->
                seenTokens += token
                if (token == "expired-tok") {
                    Result.failure(GmailHttpException(401, "Invalid Credentials"))
                } else {
                    Result.success("""{"id":"msg_refreshed"}""")
                }
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue("Expected Sent after 401 refresh, got $outcome", outcome is WakePingOutcome.Sent)
        assertEquals(listOf("expired-tok", "fresh-tok"), seenTokens)
        assertEquals(listOf("expired-tok"), tokens.invalidatedTokens)
    }

    @Test
    fun authErrorDoesNotRetryAndFlagsAuthError() = runTest {
        val tokens = FakeGmailTokenProvider(
            email = "tyler@gmail.com",
            throwAuthException = DriveAuthException("Gmail send scope missing")
        )
        var postCalls = 0
        var sleepCalls = 0

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            sleepFn = { sleepCalls++ },
            httpPostExecutor = { _, _, _ ->
                postCalls++
                Result.success("""{"id":"never"}""")
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue(outcome is WakePingOutcome.Failed)
        val failed = outcome as WakePingOutcome.Failed
        assertTrue(failed.isAuthError)
        assertEquals(1, failed.attempts)
        assertEquals(0, postCalls)
        assertEquals(0, sleepCalls)
    }

    @Test
    fun insufficientScope403RefreshesTokenOnceAndFlagsAuthError() = runTest {
        val tokens = FakeGmailTokenProvider(
            email = "tyler@gmail.com",
            tokens = ArrayDeque(listOf("stale-tok", "fresh-tok"))
        )
        var postCalls = 0
        var sleepCalls = 0

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            sleepFn = { sleepCalls++ },
            httpPostExecutor = { _, _, _ ->
                postCalls++
                Result.failure(GmailHttpException(403, """{"error":{"message":"Request had insufficient authentication scopes."}}"""))
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue(outcome is WakePingOutcome.Failed)
        val failed = outcome as WakePingOutcome.Failed
        assertTrue(failed.isAuthError)
        // Stale pre-consent cached token: invalidate + fresh token + one retry, no outer auth loop.
        assertEquals(1, failed.attempts)
        assertEquals(2, postCalls)
        assertEquals(0, sleepCalls)
        assertEquals(listOf("stale-tok"), tokens.invalidatedTokens)
        assertTrue(failed.message.contains("re-consent"))
    }

    @Test
    fun insufficientScope403RefreshesTokenOnceAndSucceedsOnRetry() = runTest {
        val tokens = FakeGmailTokenProvider(
            email = "tyler@gmail.com",
            tokens = ArrayDeque(listOf("stale-tok", "fresh-tok"))
        )
        val seenTokens = mutableListOf<String>()
        var sleepCalls = 0

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            sleepFn = { sleepCalls++ },
            httpPostExecutor = { _, token, _ ->
                seenTokens += token
                if (token == "stale-tok") {
                    Result.failure(
                        GmailHttpException(
                            403,
                            """{"error":{"status":"PERMISSION_DENIED","details":[{"reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}"""
                        )
                    )
                } else {
                    Result.success("""{"id":"msg_after_scope_refresh"}""")
                }
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue("Expected Sent after scope refresh, got $outcome", outcome is WakePingOutcome.Sent)
        val sent = outcome as WakePingOutcome.Sent
        assertEquals("msg_after_scope_refresh", sent.messageId)
        assertEquals(1, sent.attempts)
        assertEquals(listOf("stale-tok", "fresh-tok"), seenTokens)
        assertEquals(listOf("stale-tok"), tokens.invalidatedTokens)
        assertEquals(0, sleepCalls)
    }

    @Test
    fun apiNotEnabled403ExplainsCloudProjectFixWithoutTokenRefreshOrAuthLoop() = runTest {
        val bodies = listOf(
            """{"error":{"status":"PERMISSION_DENIED","details":[{"reason":"SERVICE_DISABLED"}]}}""",
            """{"error":{"code":403,"errors":[{"reason":"accessNotConfigured"}],"status":"PERMISSION_DENIED"}}"""
        )
        for (body in bodies) {
            val tokens = FakeGmailTokenProvider(email = "tyler@gmail.com")
            var postCalls = 0
            var sleepCalls = 0
            val client = GoogleGmailWakePingClient(
                tokenProvider = tokens,
                sleepFn = { sleepCalls++ },
                httpPostExecutor = { _, _, _ ->
                    postCalls++
                    Result.failure(GmailHttpException(403, body))
                }
            )
            val outcome = client.sendWakePing(samplePayload())
            assertTrue(outcome is WakePingOutcome.Failed)
            val failed = outcome as WakePingOutcome.Failed
            assertTrue(failed.message.contains("not enabled"))
            assertFalse("API_NOT_ENABLED must not be flagged as user consent auth error", failed.isAuthError)
            assertEquals(1, postCalls)
            assertEquals(0, sleepCalls)
            assertTrue(tokens.invalidatedTokens.isEmpty())
        }
    }

    @Test
    fun rateLimited403WithPermissionDeniedRetriesOnceAndIsNotAuthError() = runTest {
        val tokens = FakeGmailTokenProvider(email = "tyler@gmail.com")
        var postCalls = 0
        var sleepCalls = 0

        val client = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            sleepFn = { sleepCalls++ },
            httpPostExecutor = { _, _, _ ->
                postCalls++
                if (postCalls == 1) {
                    Result.failure(
                        GmailHttpException(
                            403,
                            """{"error":{"code":403,"status":"PERMISSION_DENIED","errors":[{"reason":"userRateLimitExceeded"}]}}"""
                        )
                    )
                } else {
                    Result.success("""{"id":"msg_after_rate_limit"}""")
                }
            }
        )

        val outcome = client.sendWakePing(samplePayload())
        assertTrue("Expected Sent on rate-limit retry, got $outcome", outcome is WakePingOutcome.Sent)
        assertEquals(2, (outcome as WakePingOutcome.Sent).attempts)
        assertEquals(2, postCalls)
        assertEquals(1, sleepCalls)
        assertTrue(tokens.invalidatedTokens.isEmpty())
    }

    @Test
    fun skippedWhenDisabledAndFailedWithoutHttpCallWhenEmailInvalid() = runTest {
        val tokens = FakeGmailTokenProvider(email = "tyler@gmail.com")
        var postCalls = 0

        val disabledClient = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            isEnabled = { false },
            httpPostExecutor = { _, _, _ ->
                postCalls++
                Result.success("{}")
            }
        )
        assertTrue(disabledClient.sendWakePing(samplePayload()) is WakePingOutcome.Skipped)
        assertEquals(0, postCalls)

        val badRecipientClient = GoogleGmailWakePingClient(
            tokenProvider = tokens,
            isEnabled = { true },
            getRecipientEmail = { "not-a-valid-email" },
            httpPostExecutor = { _, _, _ ->
                postCalls++
                Result.success("{}")
            }
        )
        val badOutcome = badRecipientClient.sendWakePing(samplePayload())
        assertTrue(badOutcome is WakePingOutcome.Failed)
        assertEquals(0, postCalls)
    }

    private fun samplePayload() = EmailWakePingPayload(
        driveFileId = "drv_123",
        driveFileName = "instructions-pad-20261223-070000.m4a",
        timestampIso = "2026-12-23T07:00:00Z",
        songName = "QuokkaBeat.koala"
    )

    private class FakeGmailTokenProvider(
        private val email: String?,
        private val tokens: ArrayDeque<String> = ArrayDeque(listOf("tok-default")),
        private val throwAuthException: DriveAuthException? = null
    ) : GmailTokenProvider {
        val invalidatedTokens = mutableListOf<String>()

        override suspend fun getGmailSendAccessToken(): String {
            throwAuthException?.let { throw it }
            return if (tokens.size > 1) tokens.removeFirst() else tokens.first()
        }

        override suspend fun invalidateGmailToken(token: String) {
            invalidatedTokens += token
        }

        override fun getSignedInEmail(): String? = email

        override fun hasGmailSendScope(): Boolean = throwAuthException == null
    }
}
