package com.koalamacrobar.explore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

interface ExploreDriveGateway {
    suspend fun listFolders(limit: Int = 50): List<DriveFolder>
    suspend fun getFolder(folderId: String): DriveFolder
    suspend fun findOrCreateFolder(name: String, parentId: String?): DriveFolder
    suspend fun createUniqueSessionFolder(exploreFolderId: String, baseName: String): DriveFolder
    suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String
    suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String
    suspend fun findFileByName(parentId: String, fileName: String): DriveFileRef?
    suspend fun downloadText(fileId: String): String
}

class DriveHttpException(
    val statusCode: Int,
    val responseBody: String,
    val retryAfterSeconds: Long? = null
) : IOException("Google Drive API error HTTP $statusCode: ${responseBody.take(300)}") {
    val isRetryable: Boolean
        get() = statusCode == 408 || statusCode == 429 || statusCode in 500..599
}

data class DriveRetryPolicy(
    val maxAttempts: Int = 6,
    val initialBackoffMs: Long = 2_000L,
    val maxBackoffMs: Long = 60_000L,
    val jitterRatio: Double = 0.2
) {
    fun computeDelayMs(attempt: Int, retryAfterSeconds: Long? = null): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return min(retryAfterSeconds * 1000L, maxBackoffMs)
        }
        val shift = (attempt - 1).coerceIn(0, 10)
        val base = min(initialBackoffMs shl shift, maxBackoffMs)
        if (jitterRatio <= 0.0) {
            return base.coerceIn(500L, maxBackoffMs)
        }
        val jitterRange = (base * jitterRatio).toLong().coerceAtLeast(1L)
        val jitter = Random.nextLong(-jitterRange, jitterRange + 1)
        return (base + jitter).coerceIn(500L, maxBackoffMs)
    }
}

/**
 * Lightweight Google Drive REST API v3 client using OkHttp with:
 * - Automatic OAuth2 token refresh on HTTP 401 (essential for 4-hour overnight runs)
 * - Exponential backoff + jitter for transient network/429/5xx failures
 * - `multipart/related` uploads for screenshots and JSON files
 */
class GoogleDriveBridgeClient(
    private val tokenProvider: DriveTokenProvider,
    private val retryPolicy: DriveRetryPolicy = DriveRetryPolicy(),
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val httpClient: OkHttpClient = defaultHttpClient()
) : ExploreDriveGateway {

    override suspend fun listFolders(limit: Int): List<DriveFolder> {
        val query = "mimeType = '$FOLDER_MIME_TYPE' and trashed = false"
        val url = FILES_BASE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("fields", "files(id,name)")
            .addQueryParameter("orderBy", "modifiedTime desc")
            .addQueryParameter("pageSize", limit.coerceIn(1, 100).toString())
            .build()

        val responseText = executeWithRetry("listFolders") { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }

        val root = JSONObject(responseText)
        val arr = root.optJSONArray("files") ?: JSONArray()
        val folders = ArrayList<DriveFolder>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            folders.add(
                DriveFolder(
                    id = item.getString("id"),
                    name = item.getString("name")
                )
            )
        }
        return folders
    }

    override suspend fun getFolder(folderId: String): DriveFolder {
        val url = "$FILES_BASE_URL/$folderId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id,name,mimeType,trashed")
            .build()

        val responseText = executeWithRetry("getFolder") { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }

        val obj = JSONObject(responseText)
        if (obj.optBoolean("trashed", false)) {
            throw IllegalStateException("Selected Google Drive folder is in the trash.")
        }
        val mime = obj.optString("mimeType", "")
        if (mime.isNotEmpty() && mime != FOLDER_MIME_TYPE) {
            throw IllegalStateException("The selected Drive ID is not a folder.")
        }
        return DriveFolder(
            id = obj.getString("id"),
            name = obj.optString("name", ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME)
        )
    }

    override suspend fun findOrCreateFolder(name: String, parentId: String?): DriveFolder {
        val existing = findFolderByName(name, parentId)
        if (existing != null) return existing
        return createFolder(name, parentId)
    }

    override suspend fun createUniqueSessionFolder(
        exploreFolderId: String,
        baseName: String
    ): DriveFolder {
        var candidate = baseName
        var suffix = 2
        while (findFolderByName(candidate, exploreFolderId) != null) {
            candidate = String.format("%s-%02d", baseName, suffix)
            suffix++
            if (suffix > 99) {
                candidate = "${baseName}-${System.currentTimeMillis() % 100000}"
                break
            }
        }
        return createFolder(candidate, exploreFolderId)
    }

    override suspend fun uploadFile(
        parentId: String,
        fileName: String,
        mimeType: String,
        file: File
    ): String {
        val metadataJson = JSONObject().apply {
            put("name", fileName)
            put("parents", JSONArray().put(parentId))
        }.toString()

        val url = UPLOAD_BASE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", "id,name")
            .build()

        val responseText = executeWithRetry("uploadFile($fileName)") { token ->
            val body = buildMultipartRelatedBody(
                metadataJson = metadataJson,
                mediaBody = file.asRequestBody(mimeType.toMediaType())
            )
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()
        }

        return JSONObject(responseText).getString("id")
    }

    override suspend fun uploadText(
        parentId: String,
        fileName: String,
        mimeType: String,
        content: String
    ): String {
        val metadataJson = JSONObject().apply {
            put("name", fileName)
            put("parents", JSONArray().put(parentId))
        }.toString()

        val url = UPLOAD_BASE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", "id,name")
            .build()

        val responseText = executeWithRetry("uploadText($fileName)") { token ->
            val mediaBody = content.toByteArray(Charsets.UTF_8)
                .toRequestBody(mimeType.toMediaType())
            val body = buildMultipartRelatedBody(
                metadataJson = metadataJson,
                mediaBody = mediaBody
            )
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()
        }

        return JSONObject(responseText).getString("id")
    }

    override suspend fun findFileByName(parentId: String, fileName: String): DriveFileRef? {
        val escapedName = escapeDriveQueryLiteral(fileName)
        val escapedParent = escapeDriveQueryLiteral(parentId)
        val query = "name = '$escapedName' and '$escapedParent' in parents and trashed = false"
        val url = FILES_BASE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("fields", "files(id,name,modifiedTime)")
            .addQueryParameter("orderBy", "modifiedTime desc")
            .addQueryParameter("pageSize", "1")
            .build()

        val responseText = executeWithRetry("findFileByName($fileName)") { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }

        val arr = JSONObject(responseText).optJSONArray("files") ?: return null
        if (arr.length() == 0) return null
        val first = arr.getJSONObject(0)
        return DriveFileRef(
            id = first.getString("id"),
            name = first.getString("name")
        )
    }

    override suspend fun downloadText(fileId: String): String {
        val url = "$FILES_BASE_URL/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("alt", "media")
            .build()

        return executeWithRetry("downloadText($fileId)") { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }
    }

    private suspend fun findFolderByName(name: String, parentId: String?): DriveFolder? {
        val escapedName = escapeDriveQueryLiteral(name)
        val parentClause = if (parentId != null) {
            "'${escapeDriveQueryLiteral(parentId)}' in parents"
        } else {
            "'root' in parents"
        }
        val query =
            "name = '$escapedName' and mimeType = '$FOLDER_MIME_TYPE' and $parentClause and trashed = false"
        val url = FILES_BASE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("fields", "files(id,name)")
            .addQueryParameter("pageSize", "1")
            .build()

        val responseText = executeWithRetry("findFolder($name)") { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }

        val arr = JSONObject(responseText).optJSONArray("files") ?: return null
        if (arr.length() == 0) return null
        val first = arr.getJSONObject(0)
        return DriveFolder(id = first.getString("id"), name = first.getString("name"))
    }

    private suspend fun createFolder(name: String, parentId: String?): DriveFolder {
        val payload = JSONObject().apply {
            put("name", name)
            put("mimeType", FOLDER_MIME_TYPE)
            if (parentId != null) {
                put("parents", JSONArray().put(parentId))
            }
        }.toString()

        val url = FILES_BASE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id,name")
            .build()

        val responseText = executeWithRetry("createFolder($name)") { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        }

        val obj = JSONObject(responseText)
        return DriveFolder(id = obj.getString("id"), name = obj.getString("name"))
    }

    internal fun buildMultipartRelatedBody(
        metadataJson: String,
        mediaBody: RequestBody
    ): RequestBody {
        val metadataPart = MultipartBody.Part.create(
            metadataJson.toRequestBody(JSON_MEDIA_TYPE)
        )
        val contentPart = MultipartBody.Part.create(mediaBody)
        return MultipartBody.Builder()
            .setType(MULTIPART_RELATED_MEDIA_TYPE)
            .addPart(metadataPart)
            .addPart(contentPart)
            .build()
    }

    private suspend fun executeWithRetry(
        operationName: String,
        requestFactory: (token: String) -> Request
    ): String {
        var lastError: Throwable? = null
        for (attempt in 1..retryPolicy.maxAttempts) {
            try {
                return executeWithTokenRefresh(requestFactory)
            } catch (e: DriveAuthException) {
                // Auth recovery requires user action; do not mask as transient.
                throw e
            } catch (e: DriveHttpException) {
                lastError = e
                if (!e.isRetryable || attempt >= retryPolicy.maxAttempts) {
                    throw e
                }
                val delayMs = retryPolicy.computeDelayMs(attempt, e.retryAfterSeconds)
                sleepFn(delayMs)
            } catch (e: IOException) {
                lastError = e
                if (attempt >= retryPolicy.maxAttempts) {
                    throw IOException("Drive $operationName failed after $attempt attempts: ${e.message}", e)
                }
                val delayMs = retryPolicy.computeDelayMs(attempt)
                sleepFn(delayMs)
            }
        }
        throw lastError ?: IOException("Drive $operationName failed")
    }

    private suspend fun executeWithTokenRefresh(
        requestFactory: (token: String) -> Request
    ): String {
        val token = tokenProvider.getAccessToken()
        val firstResult = executeSingleHttp(requestFactory(token))
        if (firstResult.isSuccess) {
            return firstResult.getOrThrow()
        }
        val error = firstResult.exceptionOrNull()
        if (error is DriveHttpException && error.statusCode == 401) {
            // Access token likely expired (1-hour lifetime); clear and fetch a fresh token once.
            tokenProvider.invalidateToken(token)
            val refreshedToken = tokenProvider.getAccessToken()
            return executeSingleHttp(requestFactory(refreshedToken)).getOrThrow()
        }
        throw error ?: IOException("Unknown Drive request failure")
    }

    private suspend fun executeSingleHttp(request: Request): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                httpClient.newCall(request).execute().use { response ->
                    val bodyText = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        Result.success(bodyText)
                    } else {
                        val retryAfter = response.header("Retry-After")?.toLongOrNull()
                        Result.failure(
                            DriveHttpException(
                                statusCode = response.code,
                                responseBody = bodyText,
                                retryAfterSeconds = retryAfter
                            )
                        )
                    }
                }
            } catch (e: IOException) {
                Result.failure(e)
            }
        }

    companion object {
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val FILES_BASE_URL = "https://www.googleapis.com/drive/v3/files"
        const val UPLOAD_BASE_URL = "https://www.googleapis.com/upload/drive/v3/files"

        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val MULTIPART_RELATED_MEDIA_TYPE = "multipart/related".toMediaType()

        fun escapeDriveQueryLiteral(value: String): String =
            value.replace("\\", "\\\\").replace("'", "\\'")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
