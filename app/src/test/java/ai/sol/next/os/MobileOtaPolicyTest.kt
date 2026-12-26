package ai.sol.next.os

import ai.sol.next.core.net.SolReleaseUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileOtaPolicyTest {
    private val official = "ai.sol.next"
    private val developer = "ai.sol.next.dev"
    private val cdn = "https://dl.solnext.app/"
    private val vps = "https://webui.67-230-181-51.sslip.io/sol-world/v1/ota/"
    private val publicApk = cdn + "v0.3.8/Sol-Next-v0.3.8-build.1059-arm64.apk"
    private val devApk = vps + "download/v0.3.8/Sol-Next-v0.3.8-dev-arm64.apk"
    private val hash = "a".repeat(64)

    @Test fun wifiCellularOfflineAndOptOut() {
        assertEquals(8, MobileOtaPolicy.automaticStreams(enabled = true, online = true, unmetered = true))
        assertEquals(4, MobileOtaPolicy.automaticStreams(enabled = true, online = true, unmetered = false))
        for (unmetered in listOf(true, false)) {
            assertEquals(0, MobileOtaPolicy.automaticStreams(false, true, unmetered))
            assertEquals(0, MobileOtaPolicy.automaticStreams(true, false, unmetered))
        }
    }

    @Test fun largePublicUpdatesUseTheCorrectBinaryAndDigest() {
        val universal = publicApk.replace("-arm64.apk", "-universal.apk")
        val json = entry(official, publicApk).substringBeforeLast('}') +
            ""","universalUrl":"$universal","universalSha256":"${"b".repeat(64)}","universalSizeBytes":820000000}"""
        val x86 = MobileOtaPolicy.parse(json, official, listOf("x86_64"), "0.3.7", 1043)
        assertTrue(x86.isNewer)
        assertEquals(820000000L, x86.arm64SizeBytes)
        assertEquals(universal, x86.arm64DownloadUrl)
        assertEquals("b".repeat(64), x86.arm64Sha256)
        assertEquals(publicApk, parse(json).arm64DownloadUrl)
        assertFalse(parse(json, code = 1059).isNewer)
    }

    @Test fun onlyMatchingReleaseBuildsCanConnect() {
        val publicFeed = cdn + "latest.json"
        val devFeed = vps + "latest"
        assertTrue(MobileOtaPolicy.enabled(true, false, official, true, publicFeed))
        assertTrue(MobileOtaPolicy.enabled(true, false, developer, false, devFeed))
        assertFalse(MobileOtaPolicy.enabled(false, false, official, true, publicFeed))
        assertFalse(MobileOtaPolicy.enabled(true, true, official, true, publicFeed))
        assertFalse(MobileOtaPolicy.enabled(true, false, official, false, devFeed))
        assertFalse(MobileOtaPolicy.enabled(true, false, developer, false, publicFeed))
        assertFalse(MobileOtaPolicy.enabled(true, false, developer, true, devFeed))
        assertFalse(MobileOtaPolicy.enabled(true, false, "ai.sol.next.aurora", false, devFeed))
        assertFalse(MobileOtaPolicy.enabled(true, false, "ai.sol.next.coretest", true, publicFeed))
    }

    @Test fun onlyDirectEditionApksAreAccepted() {
        assertTrue(MobileOtaPolicy.allowedApk(official, publicApk))
        assertTrue(MobileOtaPolicy.allowedApk(developer, devApk))
        assertFalse(MobileOtaPolicy.allowedApk(developer, publicApk))
        for (url in listOf(
            devApk, publicApk.replace("https:", "http:"), publicApk + "?query=1", publicApk + "#anchor",
            publicApk.replace(".app/", ".app:444/"), publicApk.replace(".app/", ".app.example/"),
            publicApk.replace(".app/", ".app@example.org/"), cdn + "../x.apk", cdn + "%2e%2e/x.apk",
            cdn + "v1/%2Fother.apk", cdn + "latest.json", cdn + "v1/x.apk.html",
        )) assertFalse(url, MobileOtaPolicy.allowedApk(official, url))
    }

    private fun entry(pkg: String, url: String) = """{
        "packageName":"$pkg","versionName":"0.3.8","versionCode":1059,
        "arm64Url":"$url","arm64Sha256":"$hash","arm64SizeBytes":450000000,
        "mirrors":["https://example.org/other.apk"]
    }"""

    private fun parse(body: String, pkg: String = official, code: Int = 1058) =
        MobileOtaPolicy.parse(body, pkg, listOf("arm64-v8a"), "0.3.8", code)

    @Test fun sharedAndSeparateFeedsAreIsolated() {
        val publicEntry = entry(official, publicApk)
        val devEntry = entry(developer, devApk)
        val shared = publicEntry.substringBeforeLast('}') + ""","dev":$devEntry}"""
        assertEquals(listOf(publicApk), parse(shared).downloadMirrors)
        assertEquals(listOf(devApk), parse(shared, developer).downloadMirrors)
        assertEquals(devApk, parse(devEntry, developer).arm64DownloadUrl)
        assertFalse(parse(shared, code = 1059).isNewer)
        assertFalse(parse(shared, code = 1060).isNewer)
        assertTrue(parse(shared).isNewer)
        assertTrue(runCatching { parse(devEntry) }.isFailure)
        assertTrue(runCatching { parse(publicEntry, developer) }.isFailure)
        assertTrue(runCatching { parse(entry(official, devApk)) }.isFailure)
        assertTrue(runCatching { parse(shared.replace(hash, "invalid")) }.isFailure)
        assertTrue(runCatching { parse(publicEntry.replace("packageName", "other")) }.isFailure)
        assertTrue(runCatching { parse(publicEntry.replace("450000000", "0")) }.isFailure)
    }

    @Test fun installedSignerSetAndAdvertisedBuildMustMatchExactly() {
        fun valid(code: Long = 1059, debug: Boolean = false, signers: Set<String> = setOf("current")) =
            MobileOtaPolicy.matchesRelease(1058, code, 1059, debug, setOf("current"), signers)
        assertTrue(valid())
        assertFalse(valid(1058))
        assertFalse(valid(1060))
        assertFalse(valid(debug = true))
        assertFalse(valid(signers = emptySet()))
        assertFalse(valid(signers = setOf("other")))
        assertFalse(valid(signers = setOf("current", "other")))
        assertFalse(MobileOtaPolicy.matchesRelease(1059, 1059, 1059, false, setOf("a"), setOf("a")))
        assertFalse(MobileOtaPolicy.matchesRelease(1058, 1059, 1059, false, emptySet(), emptySet()))
    }

    @Test fun sourceBuildUpgradePolicyDistinguishesOfficialAndSourceBuilds() {
        val officialSigner = setOf(SourceBuildUpgradePolicy.OFFICIAL_SIGNER_SDK33_PLUS)
        val legacySigner = setOf(SourceBuildUpgradePolicy.OFFICIAL_SIGNER_LINEAGE_LEGACY)
        val customSigner = setOf("f".repeat(64))

        // Official signed public release is NEVER treated as a source build
        assertFalse(SourceBuildUpgradePolicy.isSourceCompiledBuild(official, false, false, officialSigner))
        assertFalse(SourceBuildUpgradePolicy.isSourceCompiledBuild(official, false, false, legacySigner))
        // Private dev channel remains isolated when configured as private mobile channel
        assertFalse(SourceBuildUpgradePolicy.isSourceCompiledBuild(developer, false, true, customSigner))

        // Debug, dev, lab, aurora, and self-signed official-package builds ARE source-compiled builds
        assertTrue(SourceBuildUpgradePolicy.isSourceCompiledBuild(developer, true, false, customSigner))
        assertTrue(SourceBuildUpgradePolicy.isSourceCompiledBuild(developer, false, false, customSigner))
        assertTrue(SourceBuildUpgradePolicy.isSourceCompiledBuild("ai.sol.next.coretest", true, false, customSigner))
        assertTrue(SourceBuildUpgradePolicy.isSourceCompiledBuild("ai.sol.next.aurora", true, false, customSigner))
        assertTrue(SourceBuildUpgradePolicy.isSourceCompiledBuild(official, true, false, officialSigner))
        assertTrue(SourceBuildUpgradePolicy.isSourceCompiledBuild(official, false, false, customSigner))

        // Only self-signed `ai.sol.next` needs uninstall first; `.dev`/`.coretest`/`.aurora` install directly
        assertTrue(SourceBuildUpgradePolicy.requiresUninstallBeforeOfficialInstall(official, customSigner))
        assertFalse(SourceBuildUpgradePolicy.requiresUninstallBeforeOfficialInstall(official, officialSigner))
        assertFalse(SourceBuildUpgradePolicy.requiresUninstallBeforeOfficialInstall(developer, customSigner))
        assertFalse(SourceBuildUpgradePolicy.requiresUninstallBeforeOfficialInstall("ai.sol.next.coretest", customSigner))
    }

    @Test fun sourceBuildUpgradePolicyStrictlyPinsOfficialReleaseCertificates() {
        val sdk33Signer = setOf(SourceBuildUpgradePolicy.OFFICIAL_SIGNER_SDK33_PLUS)
        val legacySigner = setOf(SourceBuildUpgradePolicy.OFFICIAL_SIGNER_LINEAGE_LEGACY)
        val fullLineage = setOf(
            SourceBuildUpgradePolicy.OFFICIAL_SIGNER_LINEAGE_LEGACY,
            SourceBuildUpgradePolicy.OFFICIAL_SIGNER_SDK33_PLUS,
        )
        val spoofed = setOf("e".repeat(64))

        // Valid official release APK on API 33+ and API 29-32
        assertTrue(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 0, false, 35, sdk33Signer, fullLineage,
            ),
        )
        assertTrue(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 1098, false, 31, legacySigner, legacySigner,
            ),
        )
        // Reject spoofed cert, debuggable APK, wrong package, wrong versionCode, downgrade, or extra signer
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 0, false, 35, spoofed, spoofed,
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 0, false, 35, legacySigner, legacySigner,
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 0, true, 35, sdk33Signer, fullLineage,
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                developer, 1099, 1099, 0, false, 35, sdk33Signer, fullLineage,
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 1099, false, 35, sdk33Signer, fullLineage,
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1098, 1099, 0, false, 35, sdk33Signer, fullLineage,
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseArchiveValid(
                official, 1099, 1099, 0, false, 31, legacySigner, setOf(SourceBuildUpgradePolicy.OFFICIAL_SIGNER_LINEAGE_LEGACY, "e".repeat(64)),
            ),
        )
    }

    @Test fun sourceBuildVersionComparisonAndExportFilenameHandleSameVersionNameAndAbi() {
        // When official slot is NOT installed (code == 0), same versionName ("0.3.8") must still offer official upgrade.
        assertTrue(
            SourceBuildUpgradePolicy.isOfficialReleaseNewerForSourceBuild(
                installedOfficialVersionCode = 0L,
                latestVersionCode = 1100,
                latestVersion = "0.3.8",
                currentVersion = "0.3.8",
            ),
        )
        assertTrue(
            SourceBuildUpgradePolicy.isOfficialReleaseNewerForSourceBuild(
                installedOfficialVersionCode = 1099L,
                latestVersionCode = 1100,
                latestVersion = "0.3.8",
                currentVersion = "0.3.8-source",
            ),
        )
        assertFalse(
            SourceBuildUpgradePolicy.isOfficialReleaseNewerForSourceBuild(
                installedOfficialVersionCode = 1100L,
                latestVersionCode = 1100,
                latestVersion = "0.3.8",
                currentVersion = "0.3.8",
            ),
        )
        assertEquals(
            "Sol-Next-v0.3.8-build.1100-arm64.apk",
            SourceBuildUpgradePolicy.exportDisplayNameForOfficialApk("0.3.8", 1100, "arm64"),
        )
        assertEquals(
            "Sol-Next-v0.3.8-build.1100-universal.apk",
            SourceBuildUpgradePolicy.exportDisplayNameForOfficialApk("0.3.8", 1100, "universal"),
        )
        assertEquals(
            "Sol-Next-v0.3.8-build.1100-x86_64.apk",
            SourceBuildUpgradePolicy.exportDisplayNameForOfficialApk("0.3.8", 1100, "x86_64"),
        )
    }

    @Test fun installedPackageVersionCodeOverridesStaleBuildConfigAndPreventsUpdateLoop() {
        // Reproduce Build 1103 stale-cache bug: installed PackageManager longVersionCode is 1103,
        // while compile-time BuildConfig.VERSION_CODE was left stale at 1102.
        val resolved = SolOtaManager.resolveInstalledVersionCode(
            packageVersionProvider = { 1103L },
            buildConfigVersionCode = 1102,
        )
        assertEquals(1103, resolved)

        val feed1103 = """{
            "packageName":"$official","versionName":"0.3.8","versionCode":1103,
            "arm64Url":"${cdn}v0.3.8/Sol-Next-v0.3.8-build.1103-arm64.apk",
            "arm64Sha256":"$hash","arm64SizeBytes":601429761
        }"""
        val sameBuildCheck = MobileOtaPolicy.parse(feed1103, official, listOf("arm64-v8a"), "0.3.8", resolved)
        assertFalse(sameBuildCheck.isNewer)
        assertFalse(
            SolReleaseUpdater.isReleaseNewer(
                latestVersion = "0.3.8",
                currentVersion = "0.3.8",
                latestVersionCode = 1103,
                currentVersionCode = resolved,
            ),
        )

        // Legitimate newer release (1104) is still detected cleanly.
        val feed1104 = feed1103.replace("1103", "1104")
        val nextBuildCheck = MobileOtaPolicy.parse(feed1104, official, listOf("arm64-v8a"), "0.3.8", resolved)
        assertTrue(nextBuildCheck.isNewer)
        assertTrue(
            SolReleaseUpdater.isReleaseNewer(
                latestVersion = "0.3.8",
                currentVersion = "0.3.8",
                latestVersionCode = 1104,
                currentVersionCode = resolved,
            ),
        )
    }

    @Test fun installedPackageVersionCodeFallsBackCleanlyWhenPackageManagerUnavailable() {
        assertEquals(
            1103,
            SolOtaManager.resolveInstalledVersionCode(
                packageVersionProvider = { throw IllegalStateException("PackageManager unavailable in unit test") },
                buildConfigVersionCode = 1103,
            ),
        )
        assertEquals(
            1103,
            SolOtaManager.resolveInstalledVersionCode(
                packageVersionProvider = { null },
                buildConfigVersionCode = 1103,
            ),
        )
        assertEquals(
            1103,
            SolOtaManager.resolveInstalledVersionCode(
                packageVersionProvider = { 0L },
                buildConfigVersionCode = 1103,
            ),
        )
        assertEquals(
            1103,
            SolOtaManager.resolveInstalledVersionCode(
                packageVersionProvider = { -7L },
                buildConfigVersionCode = 1103,
            ),
        )
        assertEquals(
            Int.MAX_VALUE,
            SolOtaManager.resolveInstalledVersionCode(
                packageVersionProvider = { Long.MAX_VALUE },
                buildConfigVersionCode = 1103,
            ),
        )
    }
}
