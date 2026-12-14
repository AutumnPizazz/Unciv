package com.unciv.testing

import com.sun.net.httpserver.HttpServer
import com.unciv.json.json
import com.unciv.logic.UpdateCheckResult
import com.unciv.logic.UpdateChecker
import com.unciv.logic.compareVersionStrings
import com.unciv.logic.github.GithubAPI
import com.unciv.logic.github.GithubAPI.ModDownloadSource
import com.unciv.models.metadata.GameSettings
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress

@RunWith(BaseTestRunner::class)
class UpdateCheckTests {
    private fun releaseWithAssets(vararg names: String) = GithubAPI.LatestRelease().apply {
        assets.addAll(names.map { GithubAPI.ReleaseAsset().apply { name = it } })
    }
    @Test
    fun versionComparison() {
        // CN fork scheme: four segments (upstream major.minor.patch.cn-subversion)
        Assert.assertEquals(0, compareVersionStrings("4.21.6.5", "4.21.6.5"))
        Assert.assertTrue(compareVersionStrings("4.21.6.6", "4.21.6.5") > 0)
        Assert.assertTrue(compareVersionStrings("4.21.6.5", "4.21.6.6") < 0)
        Assert.assertTrue(compareVersionStrings("4.21.7.1", "4.21.6.9") > 0)

        // Upstream release tags: patch suffix and optional 'v' prefix
        Assert.assertTrue(compareVersionStrings("4.21.7-patch2", "4.21.7") > 0)
        Assert.assertTrue(compareVersionStrings("4.21.7-patch2", "4.21.7-patch10") < 0)
        Assert.assertTrue(compareVersionStrings("v4.21.6", "4.21.5.9") > 0)

        // Missing trailing segments count as zero
        Assert.assertTrue(compareVersionStrings("4.21.6.5", "4.21.6") > 0)
        Assert.assertTrue(compareVersionStrings("4.21.6", "4.21.6.5") < 0)
    }

    @Test
    fun isNewerThanCurrent() {
        Assert.assertTrue(UpdateChecker.isNewerThan("4.21.6.6", "4.21.6.5"))
        Assert.assertFalse(UpdateChecker.isNewerThan("4.21.6.5", "4.21.6.5"))
        Assert.assertFalse(UpdateChecker.isNewerThan("4.21.6.4", "4.21.6.5"))
    }

    /** Asset names mirror the real release layout of the CN fork repo (AutumnPizazz/Unciv) */
    private val fullRelease = releaseWithAssets(
        "linuxFilesForJar-4.21.7.1.zip",
        "unciv-lua-api-4.21.7.1.vsix",
        "UncivCN-4.21.7.1.apk",
        "UncivCN-4.21.7.1.jar",
        "UncivCN-4.21.7.1.msi",
        "UncivCN-Linux64-4.21.7.1.tar.zst",
        "UncivServer-4.21.7.1.jar",
    )

    @Test
    fun pickDownloadAsset_platformSpecific() {
        Assert.assertEquals("UncivCN-4.21.7.1.apk", fullRelease.pickDownloadAsset("android")?.name)
        Assert.assertEquals("UncivCN-4.21.7.1.msi", fullRelease.pickDownloadAsset("windows")?.name)
        Assert.assertEquals("UncivCN-Linux64-4.21.7.1.tar.zst", fullRelease.pickDownloadAsset("linux")?.name)
    }

    @Test
    fun listDownloadAssets_preferenceOrder() {
        Assert.assertEquals(
            listOf("UncivCN-4.21.7.1.msi", "UncivCN-4.21.7.1.jar"),
            fullRelease.listDownloadAssets("windows").map { it.name }
        )
        Assert.assertEquals(
            listOf("UncivCN-Linux64-4.21.7.1.tar.zst", "UncivCN-4.21.7.1.jar"),
            fullRelease.listDownloadAssets("linux").map { it.name }
        )
        Assert.assertEquals(
            listOf("UncivCN-4.21.7.1.apk"),
            fullRelease.listDownloadAssets("android").map { it.name }
        )
        Assert.assertEquals(
            listOf("UncivCN-4.21.7.1.jar"),
            fullRelease.listDownloadAssets("mac").map { it.name }
        )
    }

    @Test
    fun listDownloadAssets_ignoresLegacyZipPackages() {
        val legacy = releaseWithAssets(
            "UncivCN-4.21.7.1.jar",
            "UncivCN-4.21.7.1.msi",
            "UncivCN-Windows64-4.21.7.1.zip",
            "UncivCN-Linux64-4.21.7.1.zip",
        )
        Assert.assertEquals(
            listOf("UncivCN-4.21.7.1.msi", "UncivCN-4.21.7.1.jar"),
            legacy.listDownloadAssets("windows").map { it.name }
        )
        Assert.assertEquals(
            listOf("UncivCN-4.21.7.1.jar"),
            legacy.listDownloadAssets("linux").map { it.name }
        )
    }

    @Test
    fun listDownloadAssets_emptyForUnknownOrServerOnly() {
        Assert.assertTrue(fullRelease.listDownloadAssets("web").isEmpty())
        Assert.assertTrue(fullRelease.listDownloadAssets("").isEmpty())
        Assert.assertTrue(
            releaseWithAssets("UncivServer-4.21.7.1.jar", "linuxFilesForJar-4.21.7.1.zip")
                .listDownloadAssets("windows").isEmpty()
        )
    }

    @Test
    fun pickDownloadAsset_neverPicksServerOrHelperPackages() {
        // Only server jar and helper files available - nothing may be offered
        val onlyServer = releaseWithAssets("UncivServer-4.21.7.1.jar", "linuxFilesForJar-4.21.7.1.zip")
        Assert.assertNull(onlyServer.pickDownloadAsset("windows"))
        Assert.assertNull(onlyServer.pickDownloadAsset("linux"))
        Assert.assertNull(onlyServer.pickDownloadAsset("mac"))
    }

    @Test
    fun pickDownloadAsset_fallsBackToUniversalJar() {
        // Windows without msi falls back to the runnable jar; mac has no native package
        val jarAndLinux = releaseWithAssets("UncivCN-4.21.7.1.jar", "UncivCN-Linux64-4.21.7.1.tar.zst")
        Assert.assertEquals("UncivCN-4.21.7.1.jar", jarAndLinux.pickDownloadAsset("windows")?.name)
        Assert.assertEquals("UncivCN-4.21.7.1.jar", fullRelease.pickDownloadAsset("mac")?.name)
        Assert.assertEquals("UncivCN-Linux64-4.21.7.1.tar.zst", jarAndLinux.pickDownloadAsset("linux")?.name)
    }

    @Test
    fun pickDownloadAsset_androidAndUnknownPlatforms() {
        // A jar is useless on Android, unknown platforms get nothing
        val jarOnly = releaseWithAssets("UncivCN-4.21.7.1.jar")
        Assert.assertNull(jarOnly.pickDownloadAsset("android"))
        Assert.assertNull(fullRelease.pickDownloadAsset("web"))
        Assert.assertNull(fullRelease.pickDownloadAsset(""))
    }

    @Test
    fun updateCheckAndInstallerLinksFollowTheDownloadSource() {
        val updateUrl = "https://api.github.com/repos/AutumnPizazz/Unciv/releases/latest"
        val installerUrl = "https://github.com/AutumnPizazz/Unciv/releases/download/5.0.1.1/UncivCN-5.0.1.1.apk"
        val settings = GameSettings()
        for (url in listOf(updateUrl, installerUrl)) {
            settings.modDownloadSource = ModDownloadSource.Official.name
            Assert.assertEquals(url, GithubAPI.proxify(url, settings))

            settings.modDownloadSource = ModDownloadSource.GhFastTop.name
            Assert.assertEquals("https://ghfast.top/$url", GithubAPI.proxify(url, settings))
        }
    }

    @Test
    fun updateCheckUsesTheSelectedMirrorEvenWithLegacyRegionSettings() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val tag = "999.0.0"
        server.createContext("/https://api.github.com/repos/AutumnPizazz/Unciv/releases/latest") { exchange ->
            val body = """{"tag_name":"$tag"}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            for (region in listOf("", "MainlandChina", "Overseas")) {
                val settings = json().fromJson(GameSettings::class.java, """
                    {
                        "playerRegion": "$region",
                        "modDownloadSource": "Custom",
                        "customModDownloadPrefix": "http://127.0.0.1:${server.address.port}/"
                    }
                """.trimIndent())
                val result = runBlocking { withTimeout(5000) { UpdateChecker.checkForUpdates(settings) } }
                Assert.assertTrue("Unexpected update check result for legacy region '$region': $result",
                    result is UpdateCheckResult.UpdateAvailable)
                Assert.assertEquals(tag, (result as UpdateCheckResult.UpdateAvailable).latestRelease.tag_name)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun customMirrorPrefixesGitHubReleaseLinksExactlyOnce() {
        val settings = GameSettings().apply {
            modDownloadSource = ModDownloadSource.Custom.name
            customModDownloadPrefix = " https://mirror.example/gh/// "
        }
        val release = "https://github.com/AutumnPizazz/Unciv/releases/tag/5.0.1.1"
        val installer = "https://github.com/AutumnPizazz/Unciv/releases/download/5.0.1.1/UncivCN-5.0.1.1.msi"
        for (url in listOf(release, installer)) {
            val mirrored = "https://mirror.example/gh/$url"
            Assert.assertEquals(mirrored, GithubAPI.proxify(url, settings))
            Assert.assertEquals(mirrored, GithubAPI.proxify(mirrored, settings))
        }
    }
}
