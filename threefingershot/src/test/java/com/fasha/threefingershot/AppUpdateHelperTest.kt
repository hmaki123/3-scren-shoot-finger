package com.fasha.threefingershot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppUpdateHelperTest {

    @Test
    fun isTrustedApkUrl_allowsOnlyOfficialGitHubHttpsHosts() {
        assertTrue(
            AppUpdateHelper.isTrustedApkUrl(
                "https://github.com/hmaki123/3-scren-shoot-finger-releases/releases/download/latest/ThreeFingerShot-release.apk"
            )
        )
        assertTrue(
            AppUpdateHelper.isTrustedApkUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/12345/app.apk"
            )
        )
        assertTrue(
            AppUpdateHelper.isTrustedApkUrl(
                "https://release-assets.githubusercontent.com/asset/ThreeFingerShot-release.apk"
            )
        )
        assertTrue(
            AppUpdateHelper.isTrustedApkUrl(
                "https://raw.githubusercontent.com/hmaki123/3-scren-shoot-finger/main/version.json"
            )
        )
        assertTrue(
            AppUpdateHelper.isTrustedApkUrl(
                "https://raw.githubusercontent.com/hmaki123/3-scren-shoot-finger-apk/main/ThreeFingerShot-release.apk"
            )
        )

        // Reject plaintext HTTP, spoofed subdomains, arbitrary third-party hosts, and malformed strings
        assertFalse(AppUpdateHelper.isTrustedApkUrl("http://github.com/hmaki123/repo/releases/download/latest/app.apk"))
        assertFalse(AppUpdateHelper.isTrustedApkUrl("https://evil.example.com/ThreeFingerShot.apk"))
        assertFalse(AppUpdateHelper.isTrustedApkUrl("https://github.com.evil.com/ThreeFingerShot.apk"))
        assertFalse(AppUpdateHelper.isTrustedApkUrl("file:///sdcard/app.apk"))
        assertFalse(AppUpdateHelper.isTrustedApkUrl(""))
        assertFalse(AppUpdateHelper.isTrustedApkUrl("not a url"))
    }

    @Test
    fun computeSha256_matchesKnownDigest() {
        val tempFile = Files.createTempFile("fasha_sha_test", ".bin").toFile()
        try {
            tempFile.writeText("hello world", Charsets.UTF_8)
            assertEquals(
                "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9",
                AppUpdateHelper.computeSha256(tempFile)
            )
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun isRemoteUpdateNewer_preventsDowngradesAndDuplicateShaLoops() {
        // Same SHA -> up to date
        assertFalse(AppUpdateHelper.isRemoteUpdateNewer("abc1234", 100L, "abc1234", 99L))
        assertFalse(AppUpdateHelper.isRemoteUpdateNewer("ABC1234", 100L, "abc1234", 99L))
        // Blank remote SHA -> rejected
        assertFalse(AppUpdateHelper.isRemoteUpdateNewer("", 100L, "abc1234", 99L))
        // Strictly lower or equal versionCode -> downgrade blocked even if SHA differs
        assertFalse(AppUpdateHelper.isRemoteUpdateNewer("def5678", 100L, "abc1234", 100L))
        assertFalse(AppUpdateHelper.isRemoteUpdateNewer("def5678", 95L, "abc1234", 100L))
        // Strictly newer versionCode -> allowed
        assertTrue(AppUpdateHelper.isRemoteUpdateNewer("def5678", 105L, "abc1234", 100L))
        // Legacy version.json without version_code (0) -> falls back to SHA difference
        assertTrue(AppUpdateHelper.isRemoteUpdateNewer("def5678", 0L, "abc1234", 100L))
    }
}
