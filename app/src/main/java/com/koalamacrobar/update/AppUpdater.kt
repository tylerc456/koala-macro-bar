package com.koalamacrobar.update

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.koalamacrobar.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long?
) {
    val percent: Int?
        get() {
            val total = totalBytes ?: return null
            if (total <= 0L) return null
            return ((bytesDownloaded * 100L) / total).toInt().coerceIn(0, 100)
        }
}

sealed class UpdateCheckOutcome {
    data class UpdateAvailable(val release: GitHubReleaseInfo) : UpdateCheckOutcome()
    data class AlreadyUpToDate(val latestRelease: GitHubReleaseInfo) : UpdateCheckOutcome()
    data class Failure(val userMessage: String) : UpdateCheckOutcome()
}

sealed class ApkDownloadOutcome {
    data class Success(val apkFile: File) : ApkDownloadOutcome()
    data class Failure(val userMessage: String) : ApkDownloadOutcome()
}

/**
 * Checks GitHub Releases for `tylerc456/koala-macro-bar` without authentication and streams
 * `app-debug.apk` to app-specific cache storage with progress callbacks.
 */
class GitHubAppUpdater(
    private val repoSlug: String = BuildConfig.GITHUB_REPO,
    private val installedBuildNumber: Int = BuildConfig.BUILD_NUMBER,
    private val installedVersionName: String = BuildConfig.VERSION_NAME,
    private val apiBaseUrl: String = GITHUB_API_BASE_URL,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {

    private val userAgent: String =
        "KoalaMacroBar-Android/$installedVersionName-build.$installedBuildNumber"

    suspend fun checkLatestRelease(): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$repoSlug/releases/latest"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", userAgent)
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext UpdateCheckOutcome.Failure(
                        classifyApiHttpError(
                            statusCode = response.code,
                            rateLimitRemaining = response.header("X-RateLimit-Remaining"),
                            responseBody = bodyText
                        )
                    )
                }

                val release = UpdateReleaseParser.parseLatestRelease(bodyText)
                val decision = UpdateReleaseParser.compareInstalledToRelease(
                    installedBuildNumber = installedBuildNumber,
                    latestRelease = release
                )
                if (decision.isUpdateAvailable) {
                    UpdateCheckOutcome.UpdateAvailable(release)
                } else {
                    UpdateCheckOutcome.AlreadyUpToDate(release)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnknownHostException) {
            UpdateCheckOutcome.Failure("No network connection.")
        } catch (e: ConnectException) {
            UpdateCheckOutcome.Failure("Could not reach GitHub.")
        } catch (e: SocketTimeoutException) {
            UpdateCheckOutcome.Failure("Update check timed out.")
        } catch (e: JSONException) {
            UpdateCheckOutcome.Failure("Could not parse GitHub release response.")
        } catch (e: IllegalArgumentException) {
            UpdateCheckOutcome.Failure(e.message ?: "Invalid GitHub release format.")
        } catch (e: IOException) {
            UpdateCheckOutcome.Failure("Network error while checking updates: ${e.message ?: "connection failed"}")
        } catch (e: Exception) {
            UpdateCheckOutcome.Failure("Update check failed: ${e.message ?: "unexpected error"}")
        }
    }

    suspend fun downloadApk(
        release: GitHubReleaseInfo,
        updatesDir: File,
        onProgress: (DownloadProgress) -> Unit
    ): ApkDownloadOutcome = withContext(Dispatchers.IO) {
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            return@withContext ApkDownloadOutcome.Failure("Could not prepare update download folder.")
        }

        // Clean up any stale APK or partial downloads before starting.
        updatesDir.listFiles()?.forEach { existing ->
            if (existing.isFile && (existing.name.endsWith(".apk") || existing.name.endsWith(".part"))) {
                existing.delete()
            }
        }

        val safeAssetName = File(release.apkAssetName).name
            .takeIf { it.endsWith(".apk", ignoreCase = true) }
            ?: UpdateReleaseParser.EXPECTED_APK_ASSET_NAME
        val partFile = File(updatesDir, "$safeAssetName.part")
        val targetFile = File(updatesDir, safeAssetName)

        val request = Request.Builder()
            .url(release.apkDownloadUrl)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", userAgent)
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext ApkDownloadOutcome.Failure(
                        "Download failed (HTTP ${response.code})."
                    )
                }

                val body = response.body
                    ?: return@withContext ApkDownloadOutcome.Failure("Download failed: empty response.")

                val headerLength = body.contentLength().takeIf { it > 0L }
                val totalBytes = headerLength ?: release.apkSizeBytes

                var bytesReadTotal = 0L
                var lastReportTimeMs = 0L
                var lastReportedPercent = -1

                onProgress(DownloadProgress(0L, totalBytes))

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            bytesReadTotal += read

                            val now = System.currentTimeMillis()
                            val currentPercent = if (totalBytes != null && totalBytes > 0L) {
                                ((bytesReadTotal * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            if (currentPercent != lastReportedPercent || now - lastReportTimeMs >= 150L) {
                                lastReportedPercent = currentPercent
                                lastReportTimeMs = now
                                onProgress(DownloadProgress(bytesReadTotal, totalBytes))
                            }
                        }
                        output.flush()
                    }
                }

                if (bytesReadTotal <= 0L) {
                    partFile.delete()
                    return@withContext ApkDownloadOutcome.Failure("Downloaded APK is empty.")
                }

                if (headerLength != null && bytesReadTotal != headerLength) {
                    partFile.delete()
                    return@withContext ApkDownloadOutcome.Failure(
                        "Download incomplete (${ApkInstaller.formatBytes(bytesReadTotal)} of ${ApkInstaller.formatBytes(headerLength)})."
                    )
                }

                if (targetFile.exists() && !targetFile.delete()) {
                    partFile.delete()
                    return@withContext ApkDownloadOutcome.Failure("Could not replace previous APK file.")
                }

                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }

                onProgress(DownloadProgress(bytesReadTotal, totalBytes ?: bytesReadTotal))
                ApkDownloadOutcome.Success(targetFile)
            }
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: UnknownHostException) {
            partFile.delete()
            ApkDownloadOutcome.Failure("Download failed: no network connection.")
        } catch (e: ConnectException) {
            partFile.delete()
            ApkDownloadOutcome.Failure("Download failed: could not connect to GitHub.")
        } catch (e: SocketTimeoutException) {
            partFile.delete()
            ApkDownloadOutcome.Failure("Download timed out.")
        } catch (e: IOException) {
            partFile.delete()
            ApkDownloadOutcome.Failure("Download failed: ${e.message ?: "network error"}")
        } catch (e: Exception) {
            partFile.delete()
            ApkDownloadOutcome.Failure("Download failed: ${e.message ?: "unexpected error"}")
        }
    }

    private fun classifyApiHttpError(
        statusCode: Int,
        rateLimitRemaining: String?,
        responseBody: String
    ): String {
        return when (statusCode) {
            404 -> "No release published yet."
            403 -> {
                if (rateLimitRemaining == "0" || responseBody.contains("rate limit", ignoreCase = true)) {
                    "GitHub API rate limit reached. Try again later."
                } else {
                    "GitHub API access denied (HTTP 403)."
                }
            }
            in 500..599 -> "GitHub is temporarily unavailable (HTTP $statusCode)."
            else -> "Update check failed (HTTP $statusCode)."
        }
    }

    companion object {
        const val GITHUB_API_BASE_URL = "https://api.github.com"

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.MINUTES)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
    }
}

/**
 * Handles network pre-check, `REQUEST_INSTALL_PACKAGES` settings intent, and launching
 * the Android system package installer via `FileProvider`.
 */
object ApkInstaller {

    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    fun getUpdatesDir(context: Context): File = File(context.cacheDir, "updates")

    fun hasNetworkConnectivity(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun canInstallPackages(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun launchInstaller(context: Context, apkFile: File): Result<Unit> {
        return runCatching {
            require(apkFile.exists() && apkFile.length() > 0L) {
                "Downloaded APK file is missing or empty."
            }
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
