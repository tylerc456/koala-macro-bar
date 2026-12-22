package com.koalamacrobar.update

import org.json.JSONArray
import org.json.JSONObject

data class GitHubReleaseInfo(
    val tagName: String,
    val buildNumber: Int,
    val releaseName: String,
    val releaseNotes: String,
    val apkAssetName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long?,
    val htmlUrl: String?
)

enum class UpdateStatus {
    UPDATE_AVAILABLE,
    UP_TO_DATE
}

data class UpdateCheckDecision(
    val status: UpdateStatus,
    val installedBuildNumber: Int,
    val latestRelease: GitHubReleaseInfo
) {
    val isUpdateAvailable: Boolean
        get() = status == UpdateStatus.UPDATE_AVAILABLE
}

/**
 * Parses GitHub Releases API JSON responses and compares CI build numbers.
 * Kept free of Android framework dependencies so it can be unit-tested on the JVM.
 */
object UpdateReleaseParser {

    const val EXPECTED_APK_ASSET_NAME = "app-debug.apk"
    private val BUILD_TAG_REGEX = Regex("^build-(\\d+)$", RegexOption.IGNORE_CASE)

    /**
     * Extracts a positive integer build number from a release tag formatted as `build-<number>`.
     * Returns `null` if the tag does not match or the number is not a positive 32-bit integer.
     */
    fun parseBuildNumberFromTag(tagName: String): Int? {
        val trimmed = tagName.trim()
        val match = BUILD_TAG_REGEX.matchEntire(trimmed) ?: return null
        val parsed = match.groupValues[1].toIntOrNull() ?: return null
        return parsed.takeIf { it > 0 }
    }

    /**
     * Parses the JSON response from `GET /repos/{owner}/{repo}/releases/latest`.
     *
     * @throws IllegalArgumentException if required fields are missing, the tag is not a valid
     *   `build-<number>` tag, the release is a draft, or the `app-debug.apk` asset is missing.
     */
    fun parseLatestRelease(jsonText: String): GitHubReleaseInfo {
        val trimmed = jsonText.trim()
        require(trimmed.isNotEmpty()) { "Release response is empty" }

        val obj = JSONObject(trimmed)
        require(!obj.optBoolean("draft", false)) {
            "Latest release is a draft"
        }

        val tagName = optNonBlankString(obj, "tag_name")
            ?: throw IllegalArgumentException("Release is missing 'tag_name'")

        val buildNumber = parseBuildNumberFromTag(tagName)
            ?: throw IllegalArgumentException(
                "Release tag '$tagName' does not match expected format 'build-<number>'"
            )

        val releaseName = optNonBlankString(obj, "name") ?: tagName
        val releaseNotes = optNonBlankString(obj, "body").orEmpty()
        val htmlUrl = optNonBlankString(obj, "html_url")

        val assets = obj.opt("assets") as? JSONArray
            ?: throw IllegalArgumentException("Release '$tagName' has no assets list")

        val apkAsset = findApkAsset(assets)
            ?: throw IllegalArgumentException(
                "Release '$tagName' is missing the '$EXPECTED_APK_ASSET_NAME' asset"
            )

        val assetName = optNonBlankString(apkAsset, "name") ?: EXPECTED_APK_ASSET_NAME
        val downloadUrl = optNonBlankString(apkAsset, "browser_download_url")
            ?: throw IllegalArgumentException(
                "Asset '$assetName' is missing 'browser_download_url'"
            )
        require(downloadUrl.startsWith("https://", ignoreCase = true)) {
            "Asset download URL must use HTTPS"
        }

        val rawSize = apkAsset.opt("size")
        val sizeBytes = when (rawSize) {
            is Number -> rawSize.toLong().takeIf { it > 0L }
            else -> null
        }

        return GitHubReleaseInfo(
            tagName = tagName,
            buildNumber = buildNumber,
            releaseName = releaseName,
            releaseNotes = releaseNotes,
            apkAssetName = assetName,
            apkDownloadUrl = downloadUrl,
            apkSizeBytes = sizeBytes,
            htmlUrl = htmlUrl
        )
    }

    /**
     * Returns true when [remoteBuildNumber] is strictly newer than [installedBuildNumber].
     * Local builds default to `installedBuildNumber = 0`, so any positive CI release is newer.
     */
    fun isNewerBuild(installedBuildNumber: Int, remoteBuildNumber: Int): Boolean {
        require(installedBuildNumber >= 0) {
            "Installed build number must be non-negative: $installedBuildNumber"
        }
        require(remoteBuildNumber > 0) {
            "Remote build number must be positive: $remoteBuildNumber"
        }
        return remoteBuildNumber > installedBuildNumber
    }

    fun compareInstalledToRelease(
        installedBuildNumber: Int,
        latestRelease: GitHubReleaseInfo
    ): UpdateCheckDecision {
        val status = if (isNewerBuild(installedBuildNumber, latestRelease.buildNumber)) {
            UpdateStatus.UPDATE_AVAILABLE
        } else {
            UpdateStatus.UP_TO_DATE
        }
        return UpdateCheckDecision(
            status = status,
            installedBuildNumber = installedBuildNumber,
            latestRelease = latestRelease
        )
    }

    fun formatInstalledVersion(
        versionName: String,
        buildNumber: Int,
        commitSha: String = ""
    ): String {
        val cleanVersion = versionName.trim().ifEmpty { "0.0.0" }
        val cleanSha = commitSha.trim()
        return if (buildNumber > 0) {
            if (cleanSha.isNotEmpty()) {
                "v$cleanVersion (build $buildNumber · $cleanSha)"
            } else {
                "v$cleanVersion (build $buildNumber)"
            }
        } else {
            "v$cleanVersion (local build 0)"
        }
    }

    private fun findApkAsset(assets: JSONArray): JSONObject? {
        var caseInsensitiveFallback: JSONObject? = null
        for (i in 0 until assets.length()) {
            val item = assets.opt(i) as? JSONObject ?: continue
            val name = optNonBlankString(item, "name") ?: continue
            if (name == EXPECTED_APK_ASSET_NAME) {
                return item
            }
            if (caseInsensitiveFallback == null && name.equals(EXPECTED_APK_ASSET_NAME, ignoreCase = true)) {
                caseInsensitiveFallback = item
            }
        }
        return caseInsensitiveFallback
    }

    private fun optNonBlankString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key) as? String ?: return null
        return value.trim().takeIf { it.isNotEmpty() }
    }
}
