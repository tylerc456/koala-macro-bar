package com.koalamacrobar.explore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

object GmailWakePingConstants {
    const val DEFAULT_RECIPIENT_EMAIL = "mark88@muse.ai"
    const val SUBJECT = "INSTRUCTIONS pad upload"
    const val SEND_URL = "https://gmail.googleapis.com/gmail/v1/users/me/messages/send"
    const val MAX_ATTEMPTS = 2 // initial attempt + retry once
    const val RETRY_DELAY_MS = 1_500L
}

/** Structured metadata included in the wake-ping email body sent to Mark's Muse Mail address. */
data class EmailWakePingPayload(
    val driveFileId: String,
    val driveFileName: String,
    val timestampIso: String,
    val songName: String,
    val exploreSessionId: String? = null,
    val durationMs: Long? = null,
    val instructionType: String? = null
)

sealed interface WakePingOutcome {
    data class Sent(
        val messageId: String?,
        val recipient: String,
        val attempts: Int
    ) : WakePingOutcome

    data class Skipped(
        val reason: String
    ) : WakePingOutcome

    data class Failed(
        val message: String,
        val isAuthError: Boolean = false,
        val attempts: Int = 1
    ) : WakePingOutcome
}

interface GmailTokenProvider {
    suspend fun getGmailSendAccessToken(): String
    suspend fun invalidateGmailToken(token: String)
    fun getSignedInEmail(): String?
    fun hasGmailSendScope(): Boolean
}

interface EmailWakePingSender {
    suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome
}

enum class GmailErrorReason {
    INSUFFICIENT_SCOPE, API_NOT_ENABLED, RATE_LIMITED, UNAUTHORIZED, OTHER;

    companion object {
        fun parse(statusCode: Int, body: String): GmailErrorReason {
            if (statusCode == 401) return UNAUTHORIZED
            if (statusCode == 429) return RATE_LIMITED
            if (statusCode != 403) return OTHER
            val lower = body.lowercase(Locale.US)
            return when {
                lower.contains("access_not_configured") || lower.contains("accessnotconfigured") ||
                    lower.contains("service_disabled") ||
                    lower.contains("has not been used") || lower.contains("api has not been enabled") ->
                    API_NOT_ENABLED
                lower.contains("insufficient") || lower.contains("access_token_scope_insufficient") ||
                    lower.contains("insufficientpermissions") -> INSUFFICIENT_SCOPE
                lower.contains("ratelimit") || lower.contains("rate_limit") ||
                    lower.contains("quota") -> RATE_LIMITED
                else -> OTHER
            }
        }
    }
}

class GmailHttpException(
    val statusCode: Int,
    val responseBody: String
) : IOException("Gmail API error HTTP $statusCode: ${responseBody.take(300)}") {
    val isAuthError: Boolean
        get() {
            if (statusCode == 401) return true
            if (statusCode == 403) {
                val parsed = reason
                if (parsed == GmailErrorReason.RATE_LIMITED || parsed == GmailErrorReason.API_NOT_ENABLED) {
                    return false
                }
                if (parsed == GmailErrorReason.INSUFFICIENT_SCOPE) return true
                val lower = responseBody.lowercase(Locale.US)
                return lower.contains("insufficient") ||
                    lower.contains("scope") ||
                    lower.contains("permission") ||
                    lower.contains("forbidden")
            }
            return false
        }

    val isRetryable: Boolean
        get() = statusCode == 408 || statusCode == 429 || statusCode in 500..599 ||
            (statusCode == 403 && reason == GmailErrorReason.RATE_LIMITED)

    /** Parsed Gmail API error reason; distinguishes stale-scope 403 from API-disabled 403. */
    val reason: GmailErrorReason
        get() = GmailErrorReason.parse(statusCode, responseBody)
}

/**
 * Pure JVM formatter for Gmail API `messages.send` RFC 2822 payloads.
 */
object GmailWakePingFormatter {

    private val SIMPLE_EMAIL_REGEX =
        Regex("""^[^\s@<>(),;:\\"\[\]]+@[^\s@<>(),;:\\"\[\]]+\.[^\s@<>(),;:\\"\[\]]+$""")

    fun isValidEmail(email: String?): Boolean {
        val trimmed = email?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 254) return false
        if (trimmed.contains('\r') || trimmed.contains('\n')) return false
        return SIMPLE_EMAIL_REGEX.matches(trimmed)
    }

    fun sanitizeHeaderValue(value: String): String =
        value.replace("\r", " ").replace("\n", " ").trim()

    fun buildPlainTextBody(payload: EmailWakePingPayload): String = buildString {
        appendLine("INSTRUCTIONS pad upload")
        appendLine()
        appendLine("Drive File ID: ${payload.driveFileId.trim()}")
        appendLine("File Name: ${payload.driveFileName.trim()}")
        appendLine("Timestamp: ${payload.timestampIso.trim()}")
        appendLine("Song Name: ${payload.songName.trim().ifEmpty { "unknown" }}")
        payload.instructionType?.trim()?.takeIf { it.isNotEmpty() }?.let { type ->
            appendLine("Instruction Type: $type")
        }
        payload.exploreSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { sessionId ->
            appendLine("Explore Session: $sessionId")
        }
        payload.durationMs?.takeIf { it > 0L }?.let { durationMs ->
            appendLine("Duration: ${VoiceAskJsonCodec.formatDuration(durationMs)} (${durationMs}ms)")
        }
    }

    fun buildRawRfc2822Message(
        fromEmail: String?,
        toEmail: String,
        subject: String = GmailWakePingConstants.SUBJECT,
        body: String
    ): String {
        val normalizedBody = body.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        return buildString {
            val cleanFrom = fromEmail?.let(::sanitizeHeaderValue)?.takeIf { it.isNotEmpty() }
            if (cleanFrom != null) {
                append("From: ").append(cleanFrom).append("\r\n")
            }
            append("To: ").append(sanitizeHeaderValue(toEmail)).append("\r\n")
            append("Subject: ").append(sanitizeHeaderValue(subject)).append("\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=\"UTF-8\"\r\n")
            append("Content-Transfer-Encoding: 8bit\r\n")
            append("\r\n")
            append(normalizedBody)
        }
    }

    fun encodeRawBase64Url(rawMessage: String): String =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(rawMessage.toByteArray(Charsets.UTF_8))

    fun buildSendRequestJson(
        fromEmail: String?,
        toEmail: String,
        payload: EmailWakePingPayload,
        subject: String = GmailWakePingConstants.SUBJECT
    ): String {
        val body = buildPlainTextBody(payload)
        val rawMessage = buildRawRfc2822Message(
            fromEmail = fromEmail,
            toEmail = toEmail,
            subject = subject,
            body = body
        )
        return JSONObject().apply {
            put("raw", encodeRawBase64Url(rawMessage))
        }.toString()
    }
}

/**
 * Sends a wake-ping email via Gmail REST API v1 (`users.messages.send`) using Tyler's signed-in
 * Google account with narrow `gmail.send` OAuth scope.
 *
 * Designed for fire-and-forget post-upload notification with automatic retry-once on transient
 * failures and one-shot OAuth token refresh on HTTP 401.
 */
class GoogleGmailWakePingClient(
    private val tokenProvider: GmailTokenProvider,
    private val isEnabled: () -> Boolean = { true },
    private val getRecipientEmail: () -> String = { GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL },
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val retryDelayMs: Long = GmailWakePingConstants.RETRY_DELAY_MS,
    private val maxAttempts: Int = GmailWakePingConstants.MAX_ATTEMPTS,
    private val sendUrl: String = GmailWakePingConstants.SEND_URL,
    private val httpPostExecutor: (suspend (url: String, token: String, jsonBody: String) -> Result<String>)? = null
) : EmailWakePingSender {

    override suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome {
        if (!isEnabled()) {
            return WakePingOutcome.Skipped("Email wake ping is disabled in dashboard.")
        }

        val recipient = getRecipientEmail().trim().ifBlank { GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL }
        if (!GmailWakePingFormatter.isValidEmail(recipient)) {
            return WakePingOutcome.Failed(
                message = "Invalid wake ping email address: '$recipient'. Update it in the dashboard.",
                isAuthError = false,
                attempts = 0
            )
        }

        val senderEmail = tokenProvider.getSignedInEmail()
        val requestJson = GmailWakePingFormatter.buildSendRequestJson(
            fromEmail = senderEmail,
            toEmail = recipient,
            payload = payload
        )

        val totalAttempts = maxAttempts.coerceAtLeast(1)
        var lastErrorMessage = "Unknown Gmail send failure"
        var lastIsAuthError = false

        for (attempt in 1..totalAttempts) {
            try {
                val responseBody = executeWithTokenRefresh(requestJson)
                val messageId = runCatching {
                    JSONObject(responseBody).optString("id", "").ifBlank { null }
                }.getOrNull()
                return WakePingOutcome.Sent(
                    messageId = messageId,
                    recipient = recipient,
                    attempts = attempt
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveAuthException) {
                return WakePingOutcome.Failed(
                    message = e.message ?: "Gmail send authorization required in dashboard.",
                    isAuthError = true,
                    attempts = attempt
                )
            } catch (e: GmailHttpException) {
                lastIsAuthError = e.isAuthError
                lastErrorMessage = when (e.reason) {
                    GmailErrorReason.API_NOT_ENABLED ->
                        "Gmail API is not enabled for this app's Google Cloud project (HTTP 403). " +
                            "Consent alone cannot fix this; enable the Gmail API in Google Cloud Console."
                    GmailErrorReason.INSUFFICIENT_SCOPE ->
                        "Gmail send scope missing from access token (HTTP 403) even after token refresh. " +
                            "Tap Authorize Gmail Send in the dashboard to re-consent."
                    else -> if (e.isAuthError) {
                        "Gmail send not authorized (HTTP ${e.statusCode}). Authorize Gmail Send in the dashboard."
                    } else {
                        e.message ?: "Gmail API HTTP ${e.statusCode}"
                    }
                }
                if (e.isAuthError || !e.isRetryable || attempt >= totalAttempts) {
                    return WakePingOutcome.Failed(
                        message = lastErrorMessage,
                        isAuthError = lastIsAuthError,
                        attempts = attempt
                    )
                }
                sleepFn(retryDelayMs)
            } catch (e: IOException) {
                lastErrorMessage = e.message ?: "Network error contacting Gmail API"
                lastIsAuthError = false
                if (attempt >= totalAttempts) {
                    return WakePingOutcome.Failed(
                        message = lastErrorMessage,
                        isAuthError = false,
                        attempts = attempt
                    )
                }
                sleepFn(retryDelayMs)
            } catch (t: Throwable) {
                lastErrorMessage = t.message ?: t.javaClass.simpleName
                lastIsAuthError = false
                if (attempt >= totalAttempts) {
                    return WakePingOutcome.Failed(
                        message = lastErrorMessage,
                        isAuthError = false,
                        attempts = attempt
                    )
                }
                sleepFn(retryDelayMs)
            }
        }

        return WakePingOutcome.Failed(
            message = lastErrorMessage,
            isAuthError = lastIsAuthError,
            attempts = totalAttempts
        )
    }

    private suspend fun executeWithTokenRefresh(requestJson: String): String {
        val token = tokenProvider.getGmailSendAccessToken()
        val first = postJson(sendUrl, token, requestJson)
        if (first.isSuccess) return first.getOrThrow()

        val error = first.exceptionOrNull()
        // 401, or 403 insufficient-scope from a token cached before gmail.send consent
        // was granted: drop the cached token and retry once with a freshly minted one.
        if (error is GmailHttpException &&
            (error.statusCode == 401 ||
                (error.statusCode == 403 && error.reason == GmailErrorReason.INSUFFICIENT_SCOPE))
        ) {
            tokenProvider.invalidateGmailToken(token)
            val refreshed = tokenProvider.getGmailSendAccessToken()
            return postJson(sendUrl, refreshed, requestJson).getOrThrow()
        }
        throw error ?: IOException("Unknown Gmail send error")
    }

    private suspend fun postJson(url: String, token: String, jsonBody: String): Result<String> {
        httpPostExecutor?.let { return it(url, token, jsonBody) }
        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            try {
                httpClient.newCall(request).execute().use { response ->
                    val bodyText = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        Result.success(bodyText)
                    } else {
                        Result.failure(
                            GmailHttpException(
                                statusCode = response.code,
                                responseBody = bodyText
                            )
                        )
                    }
                }
            } catch (e: IOException) {
                Result.failure(e)
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
