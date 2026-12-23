package com.koalamacrobar.relay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class RelayConfig(val baseUrl: String, val phoneToken: String) {
    /** Never include the bearer token in logs / string templates. */
    override fun toString(): String = "RelayConfig(baseUrl=$baseUrl, phoneToken=<redacted>)"

    val isUsable: Boolean get() = validate(baseUrl, phoneToken) == null
    fun normalizedBaseUrl(): String = baseUrl.trim().trimEnd('/')

    companion object {
        const val DEFAULT_URL = "https://koala-relay.tylerc456.workers.dev"

        /** Returns a user-facing validation error, or null when usable. HTTPS only. */
        fun validate(baseUrl: String, phoneToken: String): String? {
            val url = baseUrl.trim()
            if (url.isEmpty()) return "Relay URL is empty."
            if (!url.startsWith("https://", ignoreCase = true)) {
                return "Relay URL must start with https://"
            }
            val host = url.substring("https://".length)
                .substringBefore('/').substringBefore(':')
            if (host.isBlank() || !host.contains('.')) return "Relay URL host looks invalid."
            if (phoneToken.isBlank()) return "Relay phone token is empty."
            return null
        }
    }
}

data class RelayUploadResult(val bundleId: String, val bytes: Long)

/** Abstraction so pad upload fallback logic is unit-testable without network. */
interface RelayBundleUploader {
    suspend fun uploadBundle(bundleFile: File, metadataJson: String): RelayUploadResult
    suspend fun isResultReady(bundleId: String): Boolean
}

/**
 * Client for the Cloudflare Worker relay (koala-relay).
 *
 * Phone token is write-only on the Worker: POST /bundles and
 * GET /bundles/:id/result are the only routes it may use. A 404 on the
 * result route means Mark is still working.
 */
class RelayClient(
    private val configProvider: () -> RelayConfig?,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : RelayBundleUploader {

    override suspend fun uploadBundle(bundleFile: File, metadataJson: String): RelayUploadResult {
        val config = requireConfig()
        val request = buildUploadRequest(config, bundleFile, metadataJson)
        return withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("Relay upload HTTP ${response.code}: ${body.take(160)}")
                }
                parseUploadResponse(body)
            }
        }
    }

    override suspend fun isResultReady(bundleId: String): Boolean {
        val config = requireConfig()
        val request = buildResultRequest(config, bundleId)
        return withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> false
                    response.isSuccessful -> true
                    else -> throw IOException(
                        "Relay result check HTTP ${response.code}: " +
                            response.body?.string().orEmpty().take(160)
                    )
                }
            }
        }
    }

    private fun requireConfig(): RelayConfig {
        val config = configProvider() ?: throw IOException("Relay is not configured.")
        RelayConfig.validate(config.baseUrl, config.phoneToken)?.let { throw IOException(it) }
        return config
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            // Never follow redirects: a redirect to http:// would resend the bearer token in clear.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun buildUploadRequest(config: RelayConfig, bundleFile: File, metadataJson: String): Request {
            // x-meta is a header: collapse whitespace so pretty-printed JSON stays legal.
            // Non-ASCII (e.g. song names) is JSON-unicode-escaped: raw chars make OkHttp reject the header
            // and would silently force the Drive fallback.
            val metaHeader = asciiHeaderSafe(JSONObject(metadataJson).toString())
            return Request.Builder()
                .url("${config.normalizedBaseUrl()}/bundles")
                .header("Authorization", "Bearer ${config.phoneToken}")
                .header("x-meta", metaHeader)
                .header("User-Agent", "KoalaMacroBar-Android")
                .post(bundleFile.asRequestBody("application/zip".toMediaType()))
                .build()
        }

        internal fun asciiHeaderSafe(value: String): String = buildString {
            for (c in value) {
                if (c.code in 0x20..0x7e) append(c) else append("\\u%04x".format(c.code))
            }
        }

        fun buildResultRequest(config: RelayConfig, bundleId: String): Request =
            Request.Builder()
                .url("${config.normalizedBaseUrl()}/bundles/$bundleId/result")
                .header("Authorization", "Bearer ${config.phoneToken}")
                .header("User-Agent", "KoalaMacroBar-Android")
                .get()
                .build()

        fun parseUploadResponse(body: String): RelayUploadResult {
            val json = JSONObject(body)
            val id = json.optString("id").takeIf { it.isNotBlank() }
                ?: throw IOException("Relay upload response missing bundle id.")
            return RelayUploadResult(bundleId = id, bytes = json.optLong("bytes", 0L))
        }

        /**
         * Builds the relay bundle zip Mark's listener expects:
         * `audio.m4a`, `metadata.json`, and optionally the handoff song
         * under its publish-back name.
         */
        fun buildBundleZip(
            outFile: File,
            audioFile: File? = null,
            audioEntryName: String? = null,
            metadataJson: String,
            handoffSongFile: File? = null,
            handoffEntryName: String? = null
        ): File {
            outFile.parentFile?.mkdirs()
            ZipOutputStream(outFile.outputStream().buffered()).use { zip ->
                if (audioFile != null && !audioEntryName.isNullOrBlank() && audioFile.exists()) {
                    zip.putNextEntry(ZipEntry(audioEntryName))
                    audioFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("metadata.json"))
                zip.write(metadataJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (handoffSongFile != null && !handoffEntryName.isNullOrBlank() &&
                    handoffSongFile.exists()
                ) {
                    zip.putNextEntry(ZipEntry(handoffEntryName))
                    handoffSongFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            return outFile
        }
    }
}
