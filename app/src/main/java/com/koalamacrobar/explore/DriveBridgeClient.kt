package com.koalamacrobar.explore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlin.coroutines.resume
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

    /**
     * Lists non-folder, non-trashed files directly inside [folderId], with the metadata Koala
     * Sync needs for change detection. Follows `nextPageToken` up to [maxPages] pages.
     * Files created by other clients (e.g. Mark's VM) are only visible with `drive.readonly`.
     */
    suspend fun listChildFiles(folderId: String, maxPages: Int = 20): List<DriveFileMetadata> {
        val query = "'${escapeDriveQueryLiteral(folderId)}' in parents and " +
            "mimeType != '$FOLDER_MIME_TYPE' and trashed = false"
        val out = mutableListOf<DriveFileMetadata>()
        var pageToken: String? = null
        var pages = 0
        do {
            val builder = FILES_BASE_URL.toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size,md5Checksum,modifiedTime)")
                .addQueryParameter("orderBy", "name")
                .addQueryParameter("pageSize", "200")
            if (pageToken != null) builder.addQueryParameter("pageToken", pageToken)
            val url = builder.build()

            val responseText = executeCancellableTextWithRetry("listChildFiles") { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            }
            val (files, next) = parseFileListPage(responseText)
            out += files
            if (next == pageToken) break
            pageToken = next
            pages++
        } while (pageToken != null && pages < maxPages)
        return out
    }

    /** Streams a binary file's content into [dest]; returns the number of bytes written. */
    suspend fun downloadToFile(fileId: String, dest: File): Long {
        val url = "$FILES_BASE_URL/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("alt", "media")
            .build()
        return executeDownloadWithRetry("downloadToFile($fileId)", dest) { token ->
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

    /**
     * Cancellable GET helper used by [listChildFiles] so coroutine timeouts (`withTimeout`)
     * cancel the underlying OkHttp [Call] immediately. Kept separate from [executeWithRetry] so
     * Explore Mode's HTTP path is untouched.
     */
    private suspend fun executeCancellableTextWithRetry(
        operationName: String,
        requestFactory: (token: String) -> Request
    ): String {
        var lastError: Throwable? = null
        for (attempt in 1..retryPolicy.maxAttempts) {
            try {
                val token = tokenProvider.getAccessToken()
                val first = executeSingleCancellableText(requestFactory(token))
                if (first.isSuccess) return first.getOrThrow()
                val error = first.exceptionOrNull()
                if (error is DriveHttpException && error.statusCode == 401) {
                    tokenProvider.invalidateToken(token)
                    val refreshed = tokenProvider.getAccessToken()
                    return executeSingleCancellableText(requestFactory(refreshed)).getOrThrow()
                }
                throw error ?: IOException("Unknown Drive request failure")
            } catch (e: DriveAuthException) {
                throw e
            } catch (e: DriveHttpException) {
                lastError = e
                if (!e.isRetryable || attempt >= retryPolicy.maxAttempts) throw e
                sleepFn(retryPolicy.computeDelayMs(attempt, e.retryAfterSeconds))
            } catch (e: IOException) {
                lastError = e
                if (attempt >= retryPolicy.maxAttempts) {
                    throw IOException("Drive $operationName failed after $attempt attempts: ${e.message}", e)
                }
                sleepFn(retryPolicy.computeDelayMs(attempt))
            }
        }
        throw lastError ?: IOException("Drive $operationName failed")
    }

    private suspend fun executeSingleCancellableText(request: Request): Result<String> =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            val bodyText = resp.body?.string().orEmpty()
                            if (resp.isSuccessful) {
                                Result.success(bodyText)
                            } else {
                                val retryAfter = resp.header("Retry-After")?.toLongOrNull()
                                Result.failure(
                                    DriveHttpException(
                                        statusCode = resp.code,
                                        responseBody = bodyText,
                                        retryAfterSeconds = retryAfter
                                    )
                                )
                            }
                        }
                    } catch (e: IOException) {
                        Result.failure(e)
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    /**
     * Binary counterpart of [executeWithRetry] used by [downloadToFile]: same retry policy and
     * one-shot token refresh on HTTP 401, but streams the response body to [dest] instead of
     * buffering it as a String, and cancels the OkHttp [Call] immediately on coroutine timeout.
     */
    private suspend fun executeDownloadWithRetry(
        operationName: String,
        dest: File,
        requestFactory: (token: String) -> Request
    ): Long {
        var lastError: Throwable? = null
        for (attempt in 1..retryPolicy.maxAttempts) {
            try {
                val token = tokenProvider.getAccessToken()
                val first = executeSingleDownload(requestFactory(token), dest)
                if (first.isSuccess) return first.getOrThrow()
                val error = first.exceptionOrNull()
                if (error is DriveHttpException && error.statusCode == 401) {
                    tokenProvider.invalidateToken(token)
                    val refreshed = tokenProvider.getAccessToken()
                    return executeSingleDownload(requestFactory(refreshed), dest).getOrThrow()
                }
                throw error ?: IOException("Unknown Drive download failure")
            } catch (e: DriveAuthException) {
                throw e
            } catch (e: DriveHttpException) {
                lastError = e
                if (!e.isRetryable || attempt >= retryPolicy.maxAttempts) throw e
                sleepFn(retryPolicy.computeDelayMs(attempt, e.retryAfterSeconds))
            } catch (e: IOException) {
                lastError = e
                if (attempt >= retryPolicy.maxAttempts) {
                    throw IOException("Drive $operationName failed after $attempt attempts: ${e.message}", e)
                }
                sleepFn(retryPolicy.computeDelayMs(attempt))
            }
        }
        throw lastError ?: IOException("Drive $operationName failed")
    }

    private suspend fun executeSingleDownload(request: Request, dest: File): Result<Long> =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                val bodyText = resp.body?.string().orEmpty()
                                val retryAfter = resp.header("Retry-After")?.toLongOrNull()
                                Result.failure(
                                    DriveHttpException(
                                        statusCode = resp.code,
                                        responseBody = bodyText,
                                        retryAfterSeconds = retryAfter
                                    )
                                )
                            } else {
                                val body = resp.body
                                    ?: return@use Result.failure(IOException("Empty response body"))
                                dest.parentFile?.mkdirs()
                                var total = 0L
                                body.byteStream().use { input ->
                                    dest.outputStream().use { output ->
                                        val buf = ByteArray(64 * 1024)
                                        while (cont.isActive) {
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            output.write(buf, 0, n)
                                            total += n
                                        }
                                    }
                                }
                                if (!cont.isActive) {
                                    Result.failure(IOException("Download cancelled"))
                                } else {
                                    Result.success(total)
                                }
                            }
                        }
                    } catch (e: IOException) {
                        Result.failure(e)
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    companion object {
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val FILES_BASE_URL = "https://www.googleapis.com/drive/v3/files"
        const val UPLOAD_BASE_URL = "https://www.googleapis.com/upload/drive/v3/files"

        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val MULTIPART_RELATED_MEDIA_TYPE = "multipart/related".toMediaType()

        fun escapeDriveQueryLiteral(value: String): String =
            value.replace("\\", "\\\\").replace("'", "\\'")

        /** Parses one `files.list` page into file metadata and the next page token (if any). */
        fun parseFileListPage(json: String): Pair<List<DriveFileMetadata>, String?> {
            val root = JSONObject(json)
            val arr = root.optJSONArray("files") ?: JSONArray()
            val files = ArrayList<DriveFileMetadata>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                files += DriveFileMetadata(
                    id = item.getString("id"),
                    name = item.optString("name", ""),
                    mimeType = item.optString("mimeType", "").ifEmpty { null },
                    // Drive returns int64 fields such as `size` as JSON strings.
                    size = item.optString("size", "").toLongOrNull(),
                    md5Checksum = item.optString("md5Checksum", "").ifEmpty { null },
                    modifiedTime = item.optString("modifiedTime", "").ifEmpty { null }
                )
            }
            val next = root.optString("nextPageToken", "").ifEmpty { null }
            return files to next
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/** File metadata returned by [GoogleDriveBridgeClient.listChildFiles]. */
data class DriveFileMetadata(
    val id: String,
    val name: String,
    val mimeType: String?,
    val size: Long?,
    val md5Checksum: String?,
    val modifiedTime: String?
)
