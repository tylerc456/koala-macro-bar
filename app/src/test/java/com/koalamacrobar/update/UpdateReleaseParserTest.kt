package com.koalamacrobar.update

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateReleaseParserTest {

    @Test
    fun parseBuildNumberFromTagParsesValidTags() {
        assertEquals(1, UpdateReleaseParser.parseBuildNumberFromTag("build-1"))
        assertEquals(42, UpdateReleaseParser.parseBuildNumberFromTag("build-42"))
        assertEquals(1024, UpdateReleaseParser.parseBuildNumberFromTag("  build-1024  "))
        assertEquals(9, UpdateReleaseParser.parseBuildNumberFromTag("BUILD-9"))
    }

    @Test
    fun parseBuildNumberFromTagRejectsInvalidTags() {
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag(""))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("v1.0.0"))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("build-0"))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("build--3"))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("build-"))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("build-abc"))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("build-12-beta"))
        assertNull(UpdateReleaseParser.parseBuildNumberFromTag("build-999999999999999"))
    }

    @Test
    fun parseLatestReleaseParsesGitHubReleasePayload() {
        val json = """
            {
              "tag_name": "build-24",
              "name": "Build #24 (8067f59)",
              "body": "Automated debug APK build from main.\nCommit: 8067f59",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/tylerc456/koala-macro-bar/releases/tag/build-24",
              "assets": [
                {
                  "name": "SHA256SUMS.txt",
                  "size": 128,
                  "browser_download_url": "https://github.com/tylerc456/koala-macro-bar/releases/download/build-24/SHA256SUMS.txt"
                },
                {
                  "name": "app-debug.apk",
                  "size": 5242880,
                  "browser_download_url": "https://github.com/tylerc456/koala-macro-bar/releases/download/build-24/app-debug.apk"
                }
              ]
            }
        """.trimIndent()

        val release = UpdateReleaseParser.parseLatestRelease(json)

        assertEquals("build-24", release.tagName)
        assertEquals(24, release.buildNumber)
        assertEquals("Build #24 (8067f59)", release.releaseName)
        assertTrue(release.releaseNotes.contains("8067f59"))
        assertEquals("app-debug.apk", release.apkAssetName)
        assertEquals(
            "https://github.com/tylerc456/koala-macro-bar/releases/download/build-24/app-debug.apk",
            release.apkDownloadUrl
        )
        assertEquals(5242880L, release.apkSizeBytes)
        assertEquals(
            "https://github.com/tylerc456/koala-macro-bar/releases/tag/build-24",
            release.htmlUrl
        )
    }

    @Test
    fun parseLatestReleaseHandlesMissingOptionalFieldsAndCaseInsensitiveAsset() {
        val json = """
            {
              "tag_name": "build-7",
              "assets": [
                {
                  "name": "App-Debug.APK",
                  "browser_download_url": "https://github.com/tylerc456/koala-macro-bar/releases/download/build-7/App-Debug.APK"
                }
              ]
            }
        """.trimIndent()

        val release = UpdateReleaseParser.parseLatestRelease(json)

        assertEquals("build-7", release.tagName)
        assertEquals(7, release.buildNumber)
        assertEquals("build-7", release.releaseName)
        assertEquals("", release.releaseNotes)
        assertEquals("App-Debug.APK", release.apkAssetName)
        assertNull(release.apkSizeBytes)
        assertNull(release.htmlUrl)
    }

    @Test
    fun parseLatestReleaseRejectsMissingApkAsset() {
        val json = """
            {
              "tag_name": "build-19",
              "assets": [
                {
                  "name": "notes.txt",
                  "browser_download_url": "https://github.com/tylerc456/koala-macro-bar/releases/download/build-19/notes.txt"
                }
              ]
            }
        """.trimIndent()

        val error = assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.parseLatestRelease(json)
        }
        assertTrue(error.message.orEmpty().contains("app-debug.apk"))
    }

    @Test
    fun parseLatestReleaseRejectsDraftInvalidTagInsecureUrlAndMalformedJson() {
        val draftJson = """
            {
              "tag_name": "build-20",
              "draft": true,
              "assets": [
                {
                  "name": "app-debug.apk",
                  "browser_download_url": "https://github.com/tylerc456/koala-macro-bar/releases/download/build-20/app-debug.apk"
                }
              ]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.parseLatestRelease(draftJson)
        }

        val badTagJson = """
            {
              "tag_name": "v1.0.0",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "browser_download_url": "https://github.com/tylerc456/koala-macro-bar/releases/download/v1.0.0/app-debug.apk"
                }
              ]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.parseLatestRelease(badTagJson)
        }

        val httpUrlJson = """
            {
              "tag_name": "build-20",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "browser_download_url": "http://github.com/tylerc456/koala-macro-bar/releases/download/build-20/app-debug.apk"
                }
              ]
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.parseLatestRelease(httpUrlJson)
        }

        assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.parseLatestRelease("   ")
        }

        assertThrows(JSONException::class.java) {
            UpdateReleaseParser.parseLatestRelease("{not valid json")
        }
    }

    @Test
    fun compareInstalledToReleaseHandlesLocalOlderEqualAndNewerBuilds() {
        val release = GitHubReleaseInfo(
            tagName = "build-18",
            buildNumber = 18,
            releaseName = "Build #18 (8067f59)",
            releaseNotes = "",
            apkAssetName = "app-debug.apk",
            apkDownloadUrl = "https://github.com/tylerc456/koala-macro-bar/releases/download/build-18/app-debug.apk",
            apkSizeBytes = 4_000_000L,
            htmlUrl = null
        )

        // Local build (0) should always see any CI release as newer.
        val localDecision = UpdateReleaseParser.compareInstalledToRelease(0, release)
        assertEquals(UpdateStatus.UPDATE_AVAILABLE, localDecision.status)
        assertTrue(localDecision.isUpdateAvailable)

        // Older CI build sees newer release.
        val olderDecision = UpdateReleaseParser.compareInstalledToRelease(17, release)
        assertEquals(UpdateStatus.UPDATE_AVAILABLE, olderDecision.status)
        assertTrue(olderDecision.isUpdateAvailable)

        // Same CI build is already current.
        val equalDecision = UpdateReleaseParser.compareInstalledToRelease(18, release)
        assertEquals(UpdateStatus.UP_TO_DATE, equalDecision.status)
        assertFalse(equalDecision.isUpdateAvailable)

        // Ahead build (e.g., PR test build) is treated as already current.
        val aheadDecision = UpdateReleaseParser.compareInstalledToRelease(25, release)
        assertEquals(UpdateStatus.UP_TO_DATE, aheadDecision.status)
        assertFalse(aheadDecision.isUpdateAvailable)
    }

    @Test
    fun isNewerBuildRejectsInvalidNumbers() {
        assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.isNewerBuild(installedBuildNumber = -1, remoteBuildNumber = 5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateReleaseParser.isNewerBuild(installedBuildNumber = 0, remoteBuildNumber = 0)
        }
    }

    @Test
    fun formatInstalledVersionFormatsCiAndLocalBuilds() {
        assertEquals(
            "v1.0.0 (build 24 · 8067f59)",
            UpdateReleaseParser.formatInstalledVersion("1.0.0", 24, "8067f59")
        )
        assertEquals(
            "v1.0.0 (build 24)",
            UpdateReleaseParser.formatInstalledVersion("1.0.0", 24, "")
        )
        assertEquals(
            "v1.0.0 (local build 0)",
            UpdateReleaseParser.formatInstalledVersion("1.0.0", 0, "")
        )
    }

    @Test
    fun downloadProgressComputesBoundedPercent() {
        assertEquals(0, DownloadProgress(0L, 1000L).percent)
        assertEquals(50, DownloadProgress(500L, 1000L).percent)
        assertEquals(100, DownloadProgress(1000L, 1000L).percent)
        assertEquals(100, DownloadProgress(1200L, 1000L).percent)
        assertNull(DownloadProgress(500L, null).percent)
        assertNull(DownloadProgress(500L, 0L).percent)
    }
}
