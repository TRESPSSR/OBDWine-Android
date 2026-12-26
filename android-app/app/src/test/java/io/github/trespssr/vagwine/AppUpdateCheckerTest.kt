package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.AppUpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {
    @Test
    fun comparesSemVerCorrectlyAndRejectsNonSemVerTags() {
        assertNull(AppUpdateChecker.parseSemVer("runtime-bionic-11.18"))
        assertNull(AppUpdateChecker.parseSemVer("runtime-bionic-11.18-r2"))
        assertNull(AppUpdateChecker.parseSemVer("runtime-bionic-11.18-r3"))
        assertNull(AppUpdateChecker.parseSemVer("runtime-bionic-11.18-r4"))
        assertNotNull(AppUpdateChecker.parseSemVer("v0.2.0-alpha.9"))

        assertTrue(AppUpdateChecker.compareVersions("0.2.0", "0.2.0-alpha.9") > 0)
        assertTrue(AppUpdateChecker.compareVersions("v0.2.0-beta.1", "0.2.0-alpha.9") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.2.0-alpha.10", "0.2.0-alpha.2") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.3.0-alpha.1", "0.2.9") > 0)
        assertEquals(0, AppUpdateChecker.compareVersions("v0.2.0-alpha.9", "0.2.0-alpha.9"))
    }

    @Test
    fun findsHighestNewerReleaseSkippingDraftsAndRuntimeTags() {
        val json = """
            [
              {
                "tag_name": "runtime-bionic-11.18",
                "name": "Wine 11.18 Bionic ARM64EC Runtime",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/runtime-bionic-11.18",
                "assets": []
              },
              {
                "tag_name": "v0.3.0",
                "name": "Draft Release",
                "draft": true,
                "prerelease": false,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.3.0",
                "assets": []
              },
              {
                "tag_name": "v0.2.0-alpha.10",
                "name": "OBDWine 0.2.0-alpha.10",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.2.0-alpha.10",
                "assets": [
                  {
                    "name": "OBDWine-0.2.0-alpha.10-full-release.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.2.0-alpha.10/OBDWine-0.2.0-alpha.10-full-release.apk"
                  },
                  {
                    "name": "OBDWine-0.2.0-alpha.10-lean-debug.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.2.0-alpha.10/OBDWine-0.2.0-alpha.10-lean-debug.apk"
                  }
                ]
              },
              {
                "tag_name": "v0.2.0-alpha.8",
                "name": "Older",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.2.0-alpha.8",
                "assets": []
              }
            ]
        """.trimIndent()

        val leanUpdate = AppUpdateChecker.findNewerRelease(
            releasesJson = json,
            currentVersion = "0.2.0-alpha.9",
            bundledRuntime = false,
        )
        assertNotNull(leanUpdate)
        assertEquals("0.2.0-alpha.10", leanUpdate!!.latestVersion)
        assertEquals("v0.2.0-alpha.10", leanUpdate.tagName)
        assertEquals("OBDWine-0.2.0-alpha.10-lean-debug.apk", leanUpdate.apkAssetName)

        val fullUpdate = AppUpdateChecker.findNewerRelease(
            releasesJson = json,
            currentVersion = "0.2.0-alpha.9",
            bundledRuntime = true,
        )
        assertNotNull(fullUpdate)
        assertEquals("OBDWine-0.2.0-alpha.10-full-release.apk", fullUpdate!!.apkAssetName)

        assertNull(
            AppUpdateChecker.findNewerRelease(
                releasesJson = json,
                currentVersion = "0.2.0-alpha.10",
                bundledRuntime = false,
            ),
        )
        assertNull(
            AppUpdateChecker.findNewerRelease(
                releasesJson = json,
                currentVersion = "0.2.0",
                bundledRuntime = false,
            ),
        )
    }

    @Test
    fun handlesEscapedJsonStringsAndEmptyAssetsGracefully() {
        val json = """
            [
              {
                "tag_name": "v0.2.1",
                "name": "Release \"0.2.1\"\nNotes",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.2.1",
                "assets": []
              }
            ]
        """.trimIndent()

        val update = AppUpdateChecker.findNewerRelease(
            releasesJson = json,
            currentVersion = "0.2.0",
            bundledRuntime = false,
        )
        assertNotNull(update)
        assertEquals("v0.2.1", update!!.tagName)
        assertEquals("Release \"0.2.1\"\nNotes", update.releaseTitle)
        assertNull(update.apkDownloadUrl)
        assertEquals("https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.2.1", update.releasePageUrl)
    }

    @Test
    fun stableBuildsSkipPrereleasesAndFullBuildsDoNotFallbackToLeanApk() {
        val json = """
            [
              {
                "tag_name": "v0.2.1-alpha.1",
                "name": "Alpha",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.2.1-alpha.1",
                "assets": [
                  {
                    "name": "OBDWine-0.2.1-alpha.1-lean-release.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.2.1-alpha.1/OBDWine-0.2.1-alpha.1-lean-release.apk"
                  }
                ]
              },
              {
                "tag_name": "v0.2.1",
                "name": "Stable Lean Only",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.2.1",
                "assets": [
                  {
                    "name": "OBDWine-0.2.1-lean-release.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.2.1/OBDWine-0.2.1-lean-release.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        // Stable currentVersion defaults includePrereleases=false -> skips v0.2.1-alpha.1 and picks v0.2.1.
        // bundledRuntime=true must NOT fall back to the -lean-release.apk asset.
        val updateForFull = AppUpdateChecker.findNewerRelease(
            releasesJson = json,
            currentVersion = "0.2.0",
            bundledRuntime = true,
        )
        assertNotNull(updateForFull)
        assertEquals("v0.2.1", updateForFull!!.tagName)
        assertNull(updateForFull.apkDownloadUrl)
        assertNull(updateForFull.apkAssetName)
    }

    @Test
    fun prefersReleaseApkOverDebugApkForBothFlavors() {
        val json = """
            [
              {
                "tag_name": "v0.3.0",
                "name": "OBDWine 0.3.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/tag/v0.3.0",
                "assets": [
                  {
                    "name": "OBDWine-0.3.0-lean-debug.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.3.0/OBDWine-0.3.0-lean-debug.apk"
                  },
                  {
                    "name": "OBDWine-0.3.0-lean-release.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.3.0/OBDWine-0.3.0-lean-release.apk"
                  },
                  {
                    "name": "OBDWine-0.3.0-full-debug.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.3.0/OBDWine-0.3.0-full-debug.apk"
                  },
                  {
                    "name": "OBDWine-0.3.0-full-release.apk",
                    "browser_download_url": "https://github.com/TRESPSSR/OBDWine-Android/releases/download/v0.3.0/OBDWine-0.3.0-full-release.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        val lean = AppUpdateChecker.findNewerRelease(json, currentVersion = "0.2.0", bundledRuntime = false)
        assertEquals("OBDWine-0.3.0-lean-release.apk", lean?.apkAssetName)

        val full = AppUpdateChecker.findNewerRelease(json, currentVersion = "0.2.0", bundledRuntime = true)
        assertEquals("OBDWine-0.3.0-full-release.apk", full?.apkAssetName)
    }
}
