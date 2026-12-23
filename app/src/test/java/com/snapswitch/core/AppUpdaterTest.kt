package com.snapswitch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdaterTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdater.isNewerVersion("1.0.13", "1.0.12"))
        assertTrue(AppUpdater.isNewerVersion("v1.1.0", "1.0.99"))
        assertTrue(AppUpdater.isNewerVersion("2.0", "1.9.9"))
        assertFalse(AppUpdater.isNewerVersion("1.0.12", "1.0.12"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.11", "1.0.12"))
        assertFalse(AppUpdater.isNewerVersion("", "1.0.12"))
        assertFalse(AppUpdater.isNewerVersion("invalid", "1.0.12"))
    }

    @Test
    fun allowsOnlyTrustedHttpsGithubReleaseUrls() {
        assertTrue(
            AppUpdater.isTrustedDownloadUrl(
                "https://github.com/Duy-D3v/snapswitch/releases/download/v1.0.13/SnapSwitch-v1.0.13-release.apk"
            )
        )
        assertTrue(
            AppUpdater.isTrustedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/12345"
            )
        )
        assertFalse(
            AppUpdater.isTrustedDownloadUrl(
                "http://github.com/Duy-D3v/snapswitch/releases/download/v1.0.13/SnapSwitch.apk"
            )
        )
        assertFalse(
            AppUpdater.isTrustedDownloadUrl(
                "https://github.com/other-user/evil-repo/releases/download/v1/app.apk"
            )
        )
        assertFalse(AppUpdater.isTrustedDownloadUrl("https://evil.example.com/app.apk"))
    }

    @Test
    fun parsesValidReleaseJsonAndRejectsInvalidPayloads() {
        val validJson = """
            {
              "tag_name": "v1.0.13",
              "body": "In-app updater",
              "assets": [
                {
                  "name": "SnapSwitch-v1.0.13-release.apk",
                  "size": 325000,
                  "browser_download_url": "https://github.com/Duy-D3v/snapswitch/releases/download/v1.0.13/SnapSwitch-v1.0.13-release.apk"
                }
              ]
            }
        """.trimIndent()

        val parsed = AppUpdater.parseReleaseJson(validJson)
        assertNotNull(parsed)
        assertEquals("v1.0.13", parsed?.tagName)
        assertEquals("1.0.13", parsed?.versionName)
        assertEquals("SnapSwitch-v1.0.13-release.apk", parsed?.assetName)
        assertEquals(325000L, parsed?.sizeBytes)

        val untrustedJson = """
            {
              "tag_name": "v9.9.9",
              "assets": [
                {
                  "name": "evil.apk",
                  "size": 300000,
                  "browser_download_url": "https://evil.example.com/evil.apk"
                }
              ]
            }
        """.trimIndent()
        assertNull(AppUpdater.parseReleaseJson(untrustedJson))
        assertNull(AppUpdater.parseReleaseJson("not json"))
        assertNull(AppUpdater.parseReleaseJson(""))
    }
}
