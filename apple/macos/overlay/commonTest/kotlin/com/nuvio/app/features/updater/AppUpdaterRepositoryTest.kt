package com.nuvio.app.features.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppUpdaterRepositoryTest {
    @Test
    fun channelsUseTheSameReleaseEndpointsAsTv() {
        assertEquals("releases/latest", AppUpdaterRepository.releasePath(UpdateChannel.STABLE))
        assertEquals("releases?per_page=100", AppUpdaterRepository.releasePath(UpdateChannel.BETA))
        assertEquals("releases?per_page=20", AppUpdaterRepository.releasePath(UpdateChannel.ALL_RELEASES))
    }

    @Test
    fun stableAcceptsReleasesFromAnyBranch() {
        listOf("main", "master", "cmp-rewrite", "1234567").forEach { branch ->
            val response = """{
                "tag_name": "v1.1.0", "target_commitish": "$branch",
                "assets": [{"name": "app.apk", "browser_download_url": "https://example.com/app.apk"}]
            }"""
            assertEquals("v1.1.0", select(response, UpdateChannel.STABLE)?.tag)
        }
    }

    @Test
    fun stableRejectsLegacyBetaNamesEvenIfGithubMarksThemStable() {
        val response = """{
            "tag_name": "1.1.0", "name": "Beta 1.1.0 Hotfix",
            "assets": [{"name": "app.apk", "browser_download_url": "https://example.com/app.apk"}]
        }"""
        assertNull(select(response, UpdateChannel.STABLE))
    }

    @Test
    fun betaSkipsReleasesWithoutAnApkAndSortsByVersion() {
        val response = """[
            {"tag_name": "1.1.0-beta.9", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta9.apk"}]},
            {"tag_name": "1.2.0", "assets": [
                {"name": "app.ipa", "browser_download_url": "https://example.com/app.ipa"}]},
            {"tag_name": "1.1.0-beta.10", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta10.apk"}]}
        ]"""
        assertEquals("1.1.0-beta.10", select(response, UpdateChannel.BETA)?.tag)
    }

    @Test
    fun betaReceivesFinalPromotion() {
        val response = """[
            {"tag_name": "1.1.0-beta.10", "prerelease": true, "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta.apk"}]},
            {"tag_name": "1.1.0", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/stable.apk"}]}
        ]"""
        assertEquals("1.1.0", select(response, UpdateChannel.BETA)?.tag)
    }

    @Test
    fun desktopReadsTheVersionOfTheRollingAppleReleaseFromItsTitle() {
        val response = """{"tag_name": "apple-latest", "name": "Meowio for Apple 0.1.42", "prerelease": true, "assets": [
            {"name": "Meowio-ios.ipa", "browser_download_url": "https://example.com/ios.ipa"},
            {"name": "Meowio-macos-arm64.dmg", "browser_download_url": "https://example.com/arm64.dmg"},
            {"name": "Meowio-macos-x86_64.dmg", "browser_download_url": "https://example.com/intel.dmg"}]}"""

        val update = AppUpdaterRepository.selectUpdate(
            responseBody = response,
            channel = UpdateChannel.ALL_RELEASES,
            supportedAbis = emptyList(),
            selector = AppUpdateAssetSelector(
                fileExtensions = listOf(".dmg"),
                preferredNameFragments = listOf("x86_64"),
            ),
            singleRelease = true,
        )

        assertEquals("0.1.42", update?.tag)
        assertEquals("https://example.com/intel.dmg", update?.assetUrl)
    }

    @Test
    fun anIntelMacNeverPicksTheArmOnlyBuild() {
        val assets = listOf(AppUpdateAssetCandidate("Meowio-macos-arm64.dmg", "https://example.com/arm64.dmg"))
        val intel = AppUpdateAssetSelector(
            fileExtensions = listOf(".dmg"),
            preferredNameFragments = listOf("x64", "x86_64", "amd64", "macos"),
            architectureFragments = listOf("x64", "x86_64", "amd64"),
        )
        assertNull(selectBestUpdateAsset(assets, intel))
        val arm = intel.copy(architectureFragments = listOf("arm64", "aarch64"))
        assertEquals("Meowio-macos-arm64.dmg", selectBestUpdateAsset(assets, arm)?.name)
        val universal = listOf(AppUpdateAssetCandidate("Meowio-macos-universal.dmg", "https://example.com/u.dmg"))
        assertEquals("Meowio-macos-universal.dmg", selectBestUpdateAsset(universal, intel)?.name)
    }

    @Test
    fun apkSelectionPreservesDeviceAbiPreference() {
        val response = """{
            "tag_name": "1.1.0", "assets": [
                {"name": "app-universal.apk", "browser_download_url": "https://example.com/universal.apk"},
                {"name": "app-arm64-v8a.apk", "browser_download_url": "https://example.com/arm64.apk"},
                {"name": "app-x86_64.apk", "browser_download_url": "https://example.com/x86.apk"}
            ]
        }"""
        assertEquals("app-arm64-v8a.apk", select(response, UpdateChannel.STABLE)?.assetName)
        assertEquals(
            "app-universal.apk",
            AppUpdaterRepository.selectUpdate(response, UpdateChannel.STABLE, listOf("armeabi-v7a"))?.assetName,
        )
    }

    private fun select(response: String, channel: UpdateChannel): AppUpdate? =
        AppUpdaterRepository.selectUpdate(response, channel, listOf("arm64-v8a"))
}
