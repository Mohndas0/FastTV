package com.fasttv.app

import com.fasttv.app.updater.AppUpdater
import com.fasttv.app.updater.GitHubAssetDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun testSemanticVersionComparison() {
        assertTrue(AppUpdater.isNewerVersion("v1.2.0", "1.1.0-phase2"))
        assertTrue(AppUpdater.isNewerVersion("2.0.0", "1.9.9"))
        assertTrue(AppUpdater.isNewerVersion("v1.1.1", "1.1.0-phase2"))
        assertFalse(AppUpdater.isNewerVersion("v1.1.0", "1.1.0-phase2"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.9", "1.1.0-phase2"))
        assertFalse(AppUpdater.isNewerVersion("", "1.1.0-phase2"))
    }

    @Test
    fun testApkAssetSelectionPrefersReleaseApk() {
        val assets = listOf(
            GitHubAssetDto(name = "checksums.txt", browserDownloadUrl = "https://example.com/sums.txt"),
            GitHubAssetDto(name = "FastTV-debug.apk", browserDownloadUrl = "https://example.com/debug.apk"),
            GitHubAssetDto(name = "FastTV-release.apk", browserDownloadUrl = "https://example.com/release.apk")
        )
        val selected = AppUpdater.selectApkAsset(assets)
        assertEquals("FastTV-release.apk", selected?.name)
    }
}
