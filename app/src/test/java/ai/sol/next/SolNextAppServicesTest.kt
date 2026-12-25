package ai.sol.next

import ai.sol.next.bg.SolBgHandoff
import ai.sol.next.bg.SolBgShellService
import ai.sol.next.bg.SolDisplayGeometry
import ai.sol.next.bg.SolDualDisplayDriver
import ai.sol.next.bg.SolRgbaPlaneReader
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.canvas.SolPipSizing
import ai.sol.next.personal.SolLocalCipher
import ai.sol.next.personal.SolPerceptionSnapshot
import ai.sol.next.settings.SolModelCredentials
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.vision.OcrBox
import ai.sol.next.vision.SolVisionEngine
import android.content.SharedPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

class SolNextAppServicesTest {
    @Test
    fun android16VirtualDisplayFlagsIncludeTrustedAndStripOnFallback() {
        val trustedFlags = SolBgShellService.buildDisplayFlags(sdkInt = 36, trusted = true)
        assertTrue((trustedFlags and SolBgShellService.FLAG_PUBLIC) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_OWN_CONTENT_ONLY) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_SUPPORTS_TOUCH) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_ROTATES_WITH_CONTENT) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_TOUCH_FEEDBACK_DISABLED) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_TRUSTED) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_OWN_DISPLAY_GROUP) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_ALWAYS_UNLOCKED) != 0)
        assertTrue((trustedFlags and SolBgShellService.FLAG_OWN_FOCUS) != 0)
        // Must omit FLAG_STEAL_TOP_FOCUS_DISABLED so Android 15–17 landscape games rotate cleanly (2400x1080)
        assertEquals(0, trustedFlags and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)

        val fallbackFlags = SolBgShellService.buildDisplayFlags(sdkInt = 36, trusted = false)
        assertTrue((fallbackFlags and SolBgShellService.FLAG_PUBLIC) != 0)
        assertTrue((fallbackFlags and SolBgShellService.FLAG_SUPPORTS_TOUCH) != 0)
        assertTrue((fallbackFlags and SolBgShellService.FLAG_TOUCH_FEEDBACK_DISABLED) != 0)
        assertEquals(0, fallbackFlags and SolBgShellService.FLAG_TRUSTED)
        assertEquals(0, fallbackFlags and SolBgShellService.FLAG_OWN_DISPLAY_GROUP)
        assertEquals(0, fallbackFlags and SolBgShellService.FLAG_ALWAYS_UNLOCKED)
        assertEquals(0, fallbackFlags and SolBgShellService.FLAG_OWN_FOCUS)
        assertEquals(0, fallbackFlags and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)
    }

    @Test
    fun bgHandoffSecurityAndUsbScriptGeneration() {
        assertEquals("ai.sol.next.helper", SolBgHandoff.authority("ai.sol.next"))
        assertEquals("ai.sol.next:helper", SolBgHandoff.processName("ai.sol.next"))
        assertTrue(SolBgHandoff.isAllowedCallerUid(2000))
        assertTrue(SolBgHandoff.isAllowedCallerUid(0))
        assertFalse(SolBgHandoff.isAllowedCallerUid(10_123))
        assertFalse(SolBgHandoff.isAllowedCallerUid(1_000))

        val pinA = SolBgHandoff.certPin(listOf("cert-1".toByteArray(), "cert-2".toByteArray()))
        val pinB = SolBgHandoff.certPin(listOf("cert-2".toByteArray(), "cert-1".toByteArray()))
        assertNotNull(pinA)
        assertEquals(pinA, pinB)
        assertNull(SolBgHandoff.certPin(emptyList()))

        val nonce = SolBgHandoff.randomNonce()
        assertEquals(64, nonce.length)
        assertTrue(SolBgHandoff.constantTimeEquals(nonce, nonce))
        assertFalse(SolBgHandoff.constantTimeEquals(nonce, "other"))

        val scriptPath = "/storage/emulated/0/Android/data/ai.sol.next/files/usb-start.sh"
        assertEquals("adb shell sh $scriptPath", SolBgHandoff.usbCommand(scriptPath))

        val script = SolBgHandoff.buildUsbStartScript(
            apkPath = "/data/app/ai.sol.next/base.apk",
            packageName = "ai.sol.next",
            appUid = 10240,
            certPin = pinA!!,
            nonce = nonce,
            scriptPath = scriptPath,
        )
        assertTrue(script.contains("trap '' HUP PIPE TERM"))
        assertTrue(script.contains("setsid"))
        assertTrue(script.contains("app_process /system/bin"))
        assertTrue(script.contains("--nice-name='ai.sol.next:helper'"))
        assertTrue(script.contains("ai.sol.next.bg.SolBgHelperMain"))
        assertTrue(script.contains(nonce))

        val connectedStub = SolBgHandoff.buildConnectedStubScript("ai.sol.next", scriptPath)
        assertFalse(connectedStub.contains(nonce))
        assertTrue(connectedStub.contains("already running"))

        // Off-Wi-Fi survival & zero-resurrection UID importance policy
        assertEquals(
            android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE,
            ai.sol.next.bg.SolBgHelperMain.uidImportanceCutpoint(mobileMode = true),
        )
        assertEquals(
            android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
            ai.sol.next.bg.SolBgHelperMain.uidImportanceCutpoint(mobileMode = false),
        )
        assertTrue(
            ai.sol.next.bg.SolBgHelperMain.shouldReconnectImmediatelyAfterDeath(
                mobileMode = true,
                latestImportance = android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
                alreadyRetrying = false,
            ),
        )
        assertFalse(
            ai.sol.next.bg.SolBgHelperMain.shouldReconnectImmediatelyAfterDeath(
                mobileMode = true,
                latestImportance = android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                alreadyRetrying = false,
            ),
        )
        assertTrue(ai.sol.next.bg.SolBgHelperMain.shouldStayAliveOnAppDeath(mobileMode = true, packageStillInstalled = true, uidWatcherRegistered = true))
        assertFalse(ai.sol.next.bg.SolBgHelperMain.shouldStayAliveOnAppDeath(mobileMode = true, packageStillInstalled = true, uidWatcherRegistered = false))
        assertFalse(ai.sol.next.bg.SolBgHelperMain.shouldStayAliveOnAppDeath(mobileMode = true, packageStillInstalled = false, uidWatcherRegistered = true))
        assertTrue(ai.sol.next.bg.SolBgHelperMain.shouldRedeliverForUidImportance(android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND, mobileMode = true))
        assertTrue(ai.sol.next.bg.SolBgHelperMain.shouldRedeliverForUidImportance(android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE, mobileMode = true))
        assertTrue(ai.sol.next.bg.SolBgHelperMain.shouldRedeliverForUidImportance(android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE, mobileMode = true))
        assertFalse(ai.sol.next.bg.SolBgHelperMain.shouldRedeliverForUidImportance(android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE, mobileMode = true))
        assertFalse(ai.sol.next.bg.SolBgHelperMain.shouldRedeliverForUidImportance(android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, mobileMode = true))
        assertFalse(ai.sol.next.bg.SolBgHelperMain.shouldRedeliverForUidImportance(android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE, mobileMode = true))
    }

    @Test
    fun virtualDisplayXmlParserExcludesPasswordsAndFindsExactTargetCenter() {
        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <hierarchy rotation="0">
              <node text="密码输入框" password="true" class="android.widget.EditText" clickable="true" bounds="[0,100][720,200]" />
              <node text="电池设置" class="android.widget.TextView" clickable="false" bounds="[0,200][720,400]" />
              <node text="电池" class="android.widget.Button" clickable="true" bounds="[180,800][540,1000]" />
            </hierarchy>
        """.trimIndent()

        val summary = SolDualDisplayDriver.parseUiXmlToSummary(
            xml = sampleXml,
            width = 720,
            height = 1600,
            displayId = 2,
            topPkg = "com.android.settings",
        )
        assertTrue(summary.contains("mode=background_virtual_display"))
        assertTrue(summary.contains("[CLICK] \"电池\""))
        assertFalse("Password nodes must never leak into UI summary", summary.contains("密码输入框"))

        val center = SolDualDisplayDriver.findTextCenterInXml(sampleXml, "电池", 720, 1600)
        assertNotNull(center)
        // centerX = (180+540)/2 = 360 -> 360/720*999 = 500; centerY = 900/1600*999 = 562
        assertEquals(500, center!!.first)
        assertEquals(562, center.second)
    }

    @Test
    fun modelCredentialsHaveZeroHardcodedSecretsAndReadRuntimeProperties() {
        SolModelCredentials.setForTest(null)
        assertEquals("", SolModelCredentials.deepseekApiKey())
        assertEquals("", SolModelCredentials.routerToken())
        assertFalse(SolModelCredentials.hasDeepseekKey())
        assertFalse(SolModelCredentials.hasRouterToken())

        val testProps = Properties().apply {
            setProperty("main", "test-deepseek-runtime-key")
            setProperty("router", "test-router-runtime-token")
        }
        SolModelCredentials.setForTest(testProps)
        try {
            assertEquals("test-deepseek-runtime-key", SolModelCredentials.deepseekApiKey())
            assertEquals("test-router-runtime-token", SolModelCredentials.routerToken())
            assertTrue(SolModelCredentials.hasDeepseekKey())
            assertTrue(SolModelCredentials.hasRouterToken())
        } finally {
            SolModelCredentials.setForTest(null)
        }
    }

    @Test
    fun perceptionSnapshotFormatsScopedPromptContextsCleanly() {
        val snap = SolPerceptionSnapshot(
            foregroundPkg = "com.android.settings",
            foregroundLabel = "设置",
            dwellSec = 42L,
            screenArchetype = "normal_native",
            brainLobe = "PREFRONTAL",
            vitalityPct = 91,
            focusPct = 84,
            cautionPct = 12,
            batteryPct = 76,
            isCharging = true,
            networkType = "Wi-Fi",
            ringerMode = "震动",
            timeSegment = "下午",
            recentApps = listOf("设置", "日历"),
            recentNotifications = listOf("日历: 16:00 产品评审"),
            todayEventCount = 19,
            todayTopApps = listOf("设置(8)", "日历(5)"),
            suggestedPrompt = "帮我整理近期的 1 条通知并挑出重点",
            updatedAtMs = 1_700_000_000_000L,
        )

        val full = snap.toPromptContext("all")
        assertTrue(full.contains("76%（充电中）"))
        assertTrue(full.contains("Wi-Fi"))
        assertTrue(full.contains("PREFRONTAL"))
        assertTrue(full.contains("设置(com.android.settings, 停留42s)"))
        assertTrue(full.contains("16:00 产品评审"))
        assertTrue(full.contains("主动建议"))

        val deviceOnly = snap.toPromptContext("device")
        assertTrue(deviceOnly.contains("76%"))
        assertFalse(deviceOnly.contains("近期安全通知"))
    }

    @Test
    fun localCipherRoundTripsAesGcmWithDistinctRandomIvs() {
        val cipher = SolLocalCipher("sol-next-unit-test-alias")
        val plain = "Sol Next 加密时间线测试事件 · 2026".toByteArray(Charsets.UTF_8)
        val enc1 = cipher.encrypt(plain)
        val enc2 = cipher.encrypt(plain)
        assertNotEquals(enc1.toList(), enc2.toList())
        assertEquals(String(plain, Charsets.UTF_8), String(cipher.decrypt(enc1), Charsets.UTF_8))
        assertEquals(String(plain, Charsets.UTF_8), String(cipher.decrypt(enc2), Charsets.UTF_8))
    }

    @Test
    fun manifestRegistersHelperProviderAndNotificationListener() {
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue(manifest.isFile)
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val providers = (0 until doc.getElementsByTagName("provider").length).map {
            (doc.getElementsByTagName("provider").item(it) as Element).getAttributeNS(androidNs, "name")
        }
        assertTrue("Missing SolHelperProvider in manifest", providers.contains(".bg.SolHelperProvider"))
        assertTrue(runCatching { Class.forName("ai.sol.next.bg.SolHelperProvider", false, javaClass.classLoader) }.isSuccess)

        val services = (0 until doc.getElementsByTagName("service").length).map {
            (doc.getElementsByTagName("service").item(it) as Element).getAttributeNS(androidNs, "name")
        }
        assertTrue("Missing SolNoticeListenerService in manifest", services.contains(".personal.SolNoticeListenerService"))
        assertTrue(runCatching { Class.forName("ai.sol.next.personal.SolNoticeListenerService", false, javaClass.classLoader) }.isSuccess)
    }

    @Test
    fun settingsStoreUsesEditionThemeDefaultOnlyWhenUnset() {
        val prefs = InMemorySharedPreferences()
        val store = SolSettingsStore(prefs)
        assertEquals(if (BuildConfig.SOL_CODEX_MOBILE) "system" else "light", store.themeMode.value)
        assertFalse(prefs.contains("theme_mode"))

        // Upgrading an existing install must preserve an explicit light theme.
        prefs.edit().putString("theme_mode", "light").apply()
        assertEquals("light", SolSettingsStore(prefs).themeMode.value)

        store.setThemeMode("dark")
        assertEquals("dark", store.themeMode.value)
        // Reload from same SharedPreferences to verify persistence
        val reloaded = SolSettingsStore(prefs)
        assertEquals("dark", reloaded.themeMode.value)

        reloaded.setThemeMode("  LIGHT ")
        assertEquals("light", reloaded.themeMode.value)
        assertEquals("light", SolSettingsStore(prefs).themeMode.value)

        reloaded.setThemeMode("unknown-theme")
        assertEquals("system", reloaded.themeMode.value)
        assertEquals("system", SolSettingsStore(prefs).themeMode.value)
    }

    @Test
    fun ocrBoxNormalizationMatchingAndPromptFormatting() {
        val box = SolVisionEngine.normalizeBoundsToOcrBox(
            text = "电池",
            left = 180,
            top = 800,
            right = 540,
            bottom = 1000,
            imageWidth = 720,
            imageHeight = 1600,
        )
        assertNotNull(box)
        assertEquals("电池", box!!.text)
        assertEquals(500, box.xNorm)
        assertEquals(562, box.yNorm)
        assertEquals(250, box.leftNorm)
        assertEquals(500, box.topNorm)
        assertEquals(750, box.rightNorm)
        assertEquals(625, box.bottomNorm)

        assertNull(SolVisionEngine.normalizeBoundsToOcrBox("", 0, 0, 100, 100, 720, 1600))
        assertNull(SolVisionEngine.normalizeBoundsToOcrBox("电池", 100, 100, 100, 200, 720, 1600))

        val candidates = listOf(
            OcrBox("点击此处查看电池使用详情和省电建议", 500, 200, 40, 180, 960, 220),
            OcrBox("电池管理", 500, 350, 100, 330, 420, 370),
            OcrBox("电池", 500, 562, 250, 500, 749, 624),
            OcrBox("Wi-Fi设置", 300, 700, 120, 680, 480, 720),
        )

        // Exact match wins over substring matches
        assertEquals(1.0f, SolVisionEngine.scoreOcrBoxMatch("电池", "电池"), 0.001f)
        assertEquals("电池", SolVisionEngine.matchBestOcrBox(candidates, "电池")?.text)

        // Tighter substring match beats verbose line
        val subOnly = candidates.filterNot { it.text == "电池" }
        assertEquals("电池管理", SolVisionEngine.matchBestOcrBox(subOnly, "电池")?.text)
        assertTrue(SolVisionEngine.scoreOcrBoxMatch("电池管理", "电池") >= 0.85f)

        // Fuzzy match handles OCR punctuation drift via SolNativeKernel.fuzzyScore (>= 0.65)
        val fuzzyHit = SolVisionEngine.matchBestOcrBox(candidates, "WiFi设置")
        assertNotNull(fuzzyHit)
        assertEquals("Wi-Fi设置", fuzzyHit!!.text)

        // Unrelated query returns null
        assertNull(SolVisionEngine.matchBestOcrBox(candidates, "蓝牙配对"))

        // Prompt summary emits [OCR] "text" @(x,y) and suppresses redundant enclosed sub-elements
        val summaryBoxes = listOf(
            OcrBox("电池使用情况", 300, 200, 100, 180, 500, 220),
            OcrBox("电池", 160, 200, 102, 182, 220, 218),
            OcrBox("无线网络", 300, 320, 100, 300, 450, 340),
        )
        val summary = SolVisionEngine.formatOcrBoxesForSummary(summaryBoxes)
        assertTrue(summary.contains("[OCR] \"电池使用情况\" @(300,200)"))
        assertTrue(summary.contains("[OCR] \"无线网络\" @(300,320)"))
        assertFalse(summary.contains("[OCR] \"电池\" @(160,200)"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun virtualDisplayAwaitFrameSettledDetectsChangeAndStabilityWindow() = runTest {
        // Case 1: Transitions from sigA -> sigB at 40ms, then stays stable for 95ms -> settles ~135ms
        val seq1 = MutableStateFlow(1L)
        var sig1 = "sigA"
        val producer1 = launch {
            delay(40L)
            sig1 = "sigB"
            seq1.value = 2L
        }
        val tStart1 = currentTime
        val settled1 = SolVirtualDisplay.awaitSignatureSettled(
            previousSignature = "sigA",
            maxWaitMs = 700L,
            frameSequence = seq1,
            signatureProvider = { sig1 },
            nowMs = { currentTime },
        )
        val elapsed1 = currentTime - tStart1
        producer1.join()
        assertTrue("Expected frame to settle after transition", settled1)
        assertTrue("Expected fast settling (< 150ms), was ${elapsed1}ms", elapsed1 in 70L..150L)

        // Case 2: Never changes from sigA -> exits after 180ms change window returning false
        val seq2 = MutableStateFlow(1L)
        val tStart2 = currentTime
        val settled2 = SolVirtualDisplay.awaitSignatureSettled(
            previousSignature = "sigA",
            maxWaitMs = 700L,
            frameSequence = seq2,
            signatureProvider = { "sigA" },
            nowMs = { currentTime },
        )
        val elapsed2 = currentTime - tStart2
        assertFalse("Unchanged frame should return false", settled2)
        assertTrue("Should stop after ~180ms change timeout, was ${elapsed2}ms", elapsed2 in 180L..220L)

        // Case 3: Mid-animation sigB@30ms -> sigC@60ms (< 45ms stability window) -> settles 45ms after final frame (~105ms)
        val seq3 = MutableStateFlow(1L)
        var sig3 = "sigA"
        val producer3 = launch {
            delay(30L)
            sig3 = "sigB"
            seq3.value = 2L
            delay(30L)
            sig3 = "sigC"
            seq3.value = 3L
        }
        val tStart3 = currentTime
        val settled3 = SolVirtualDisplay.awaitSignatureSettled(
            previousSignature = "sigA",
            maxWaitMs = 700L,
            frameSequence = seq3,
            signatureProvider = { sig3 },
            nowMs = { currentTime },
        )
        val elapsed3 = currentTime - tStart3
        producer3.join()
        assertTrue("Expected animated transition to settle on final frame", settled3)
        assertTrue("Expected settle after final frame (>= 105ms), was ${elapsed3}ms", elapsed3 in 105L..190L)

        // Case 4: Empty previous signature with an already-available frame settles in 45ms
        val seq4 = MutableStateFlow(5L)
        val tStart4 = currentTime
        val settled4 = SolVirtualDisplay.awaitSignatureSettled(
            previousSignature = "",
            maxWaitMs = 700L,
            frameSequence = seq4,
            signatureProvider = { "sigReady" },
            nowMs = { currentTime },
        )
        val elapsed4 = currentTime - tStart4
        assertTrue("Expected existing frame to settle with empty previousSignature", settled4)
        assertTrue("Expected ~45ms stability window, was ${elapsed4}ms", elapsed4 in 45L..90L)
    }

    @Test
    fun dualDisplayDriverSupportsSemanticDeepLinksAndFrontierOverrides() {
        val expectedKinds = listOf(
            "settings", "battery", "wifi", "bluetooth",
            "storage", "display", "sound", "apps",
            "notifications", "alarm", "timer", "calendar",
            "dial", "sms", "url", "camera",
            "about", "device", "contact", "contacts",
        )
        assertEquals(expectedKinds.toSet(), SolDualDisplayDriver.SUPPORTED_SEMANTIC_KINDS)
        for (kind in expectedKinds) {
            assertTrue("Missing semantic kind: $kind", kind in SolDualDisplayDriver.SUPPORTED_SEMANTIC_KINDS)
            val link = SolDualDisplayDriver.resolveSemanticDeepLink(kind, "")
            assertNotNull("Expected deep link for kind=$kind", link)
            assertTrue("Expected non-blank action for kind=$kind", link!!.primaryAction.isNotBlank())
        }

        // Verify specific Android OS deep-link actions & URIs
        assertEquals(
            "android.settings.INTERNAL_STORAGE_SETTINGS",
            SolDualDisplayDriver.resolveSemanticDeepLink("storage")?.primaryAction,
        )
        assertEquals(
            "android.settings.DISPLAY_SETTINGS",
            SolDualDisplayDriver.resolveSemanticDeepLink("display")?.primaryAction,
        )
        assertEquals(
            "android.settings.SOUND_SETTINGS",
            SolDualDisplayDriver.resolveSemanticDeepLink("sound")?.primaryAction,
        )
        assertEquals(
            "android.settings.APPLICATION_SETTINGS",
            SolDualDisplayDriver.resolveSemanticDeepLink("apps")?.primaryAction,
        )
        val notifDefault = SolDualDisplayDriver.resolveSemanticDeepLink("notifications")!!
        assertEquals("android.settings.APP_NOTIFICATION_SETTINGS", notifDefault.primaryAction)
        assertEquals("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS", notifDefault.fallbackAction)
        val notifListener = SolDualDisplayDriver.resolveSemanticDeepLink("notifications", "listener")!!
        assertEquals("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS", notifListener.primaryAction)

        assertEquals("tel:+8613800138000", SolDualDisplayDriver.resolveSemanticDeepLink("dial", "+86 138-0013-8000")?.uri?.replace("-", ""))
        assertEquals("smsto:10086", SolDualDisplayDriver.resolveSemanticDeepLink("sms", "10086")?.uri)
        assertEquals("https://example.com", SolDualDisplayDriver.resolveSemanticDeepLink("url", "example.com")?.uri)
        assertEquals("content://com.android.calendar/time", SolDualDisplayDriver.resolveSemanticDeepLink("calendar")?.uri)
        assertNull(SolDualDisplayDriver.resolveSemanticDeepLink("unsupported_kind"))

        // Verify UI tree meaningfulness check (header-only Accessibility dump falls through to OCR)
        assertFalse(SolDualDisplayDriver.hasMeaningfulUiTree(null))
        assertFalse(SolDualDisplayDriver.hasMeaningfulUiTree("display=2 foreground=com.example screen=720x1600"))
        assertTrue(
            SolDualDisplayDriver.hasMeaningfulUiTree(
                "display=2 foreground=com.android.settings screen=720x1600\n[CLICK] \"电池\" @(500,562)",
            ),
        )

        // Verify OsDriverPort frontier override methods exist on SolDualDisplayDriver
        val cls = SolDualDisplayDriver::class.java
        assertNotNull(cls.getMethod("currentFrameSignature"))
        assertNotNull(cls.getMethod("supportsOcrCoordinateClick"))
        assertTrue(cls.methods.any { it.name == "awaitSettledAndReadScreen" })
    }

    @Test
    fun wirelessAdbExtractsSixDigitCodeAndIpv4OrIpv6PortFromSettingsDialog() {
        val v4 = ai.sol.next.bg.SolWirelessAdb.extractPairingScreen(
            listOf("使用配对码配对设备", "WLAN 配对码", "482 917", "IP 地址和端口", "192.168.1.24:38419", "取消"),
        )
        assertEquals("482917", v4.code)
        assertEquals(38419, v4.port)

        val v6 = ai.sol.next.bg.SolWirelessAdb.extractPairingScreen(
            listOf("Pair with device", "105392", "[fe80::1a2b:3c4d%wlan0]:41235"),
        )
        assertEquals("105392", v6.code)
        assertEquals(41235, v6.port)

        // Ambiguity guard: two different 6-digit codes return null instead of guessing
        val ambiguous = ai.sol.next.bg.SolWirelessAdb.extractPairingScreen(
            listOf("111222", "333444", "192.168.1.24:38419"),
        )
        assertNull(ambiguous.code)
        assertEquals(38419, ambiguous.port)

        // OEM single-TextView labeled pairing code + multi-port disambiguation (background page + pairing dialog)
        val oemMultiPort = ai.sol.next.bg.SolWirelessAdb.extractPairingScreen(
            listOf(
                "无线调试",
                "IP 地址和端口",
                "192.168.1.24:37211",
                "使用配对码配对设备",
                "WLAN 配对码：482913",
                "IP 地址和端口",
                "192.168.1.24:41902",
            ),
        )
        assertEquals("482913", oemMultiPort.code)
        assertEquals(41902, oemMultiPort.port)
        assertEquals("192.168.1.24", oemMultiPort.host)
        assertEquals(listOf(41902, 37211), oemMultiPort.candidatePorts)
    }

    @Test
    fun taskScreenFollowUpAndConciseVoiceReportAndNeuralCallResamplerWork() {
        // Screen 2 follow-up right after opening Taobao MUST route to DEVICE_TASK even without "打开"
        assertEquals(
            ai.sol.next.voice.SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK,
            ai.sol.next.voice.SolLiveVoiceEngine.classifyUtterance("找个卖5090的商家", taskRunning = false, onTaskScreen = false),
        )
        assertEquals(
            ai.sol.next.voice.SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK,
            ai.sol.next.voice.SolLiveVoiceEngine.classifyUtterance("帮我换一家便宜点的", taskRunning = false, onTaskScreen = true),
        )
        // Pure conceptual questions stay CHAT even on Screen 2
        assertEquals(
            ai.sol.next.voice.SolLiveVoiceEngine.UtteranceRoute.CHAT,
            ai.sol.next.voice.SolLiveVoiceEngine.classifyUtterance("什么是5090显卡", taskRunning = false, onTaskScreen = true),
        )

        // Concise task voice report strips verbose markdown, packages, timings and keeps <= 39 chars
        val verbose = "✓ 已完成\n⚡ 已成功打开 com.taobao.taobao 并为你找到排名前三的 RTX 5090 商家（耗时 1820ms，共 14 个元素）：\n1. 旗舰店A 19999元\n2. 专卖店B 20999元"
        val spoken = ai.sol.next.voice.SolLiveVoiceEngine.formatConciseTaskReport(verbose, verified = true)
        assertTrue("Spoken report should be concise (<= 40 chars), got: $spoken", spoken.length <= 40)
        assertFalse(spoken.contains("com.taobao.taobao"))
        assertFalse(spoken.contains("1820ms"))
        assertFalse(spoken.contains("✓"))

        // Local neural call TTS 8kHz -> 24kHz resampler produces exact 3x samples (6 bytes per input sample)
        val out24k = ai.sol.next.calls.SolLocalNeuralCallSession.resampleFloatToPcm16_24k(
            FloatArray(80) { 0.5f },
            srcRate = 8_000,
        )
        assertEquals(80 * 3 * 2, out24k.size)

        // Call policy never mentions stale "后台手机" wording and respects Shell-only best route
        val reason = ai.sol.next.calls.SolCallPolicy.autoAnswerBlockedReason(
            config = ai.sol.next.calls.CallConfig(enabled = true, autoAnswer = true, allowAllIncoming = true),
            phonePermissionsGranted = true,
            helperConnected = false,
            telecomReady = false,
            audioReady = false,
            hasVoiceBrain = true,
        )
        assertNotNull(reason)
        assertFalse("Must not contain stale '后台手机' copy: $reason", reason!!.contains("后台手机"))
        assertTrue("Must mention Shell 助手 / 无线调试: $reason", reason.contains("Shell"))

        // Zero-Voice-API Mandarin CTC homophone + spoken digit sequence normalizer
        assertEquals(
            "打开淘宝找个卖5090的商家",
            ai.sol.next.voice.SolLiveVoiceEngine.normalizeVoiceUtterance("嗯打开陶宝找哥卖五零九零的商加。"),
        )
        assertEquals(
            "拨打10086",
            ai.sol.next.voice.SolLiveVoiceEngine.normalizeVoiceUtterance("拨打一零零八六"),
        )
        assertEquals(
            "开启无线调试",
            ai.sol.next.voice.SolLiveVoiceEngine.normalizeVoiceUtterance("开起无仙调试"),
        )

        // Rich AI Call templates, personas & share brief formatter
        assertTrue(ai.sol.next.calls.SolCallPolicy.SCENARIO_TEMPLATES.size >= 6)
        assertTrue(ai.sol.next.calls.SolCallPolicy.PERSONA_PRESETS.size >= 4)
        val shareText = ai.sol.next.calls.SolCallPolicy.formatRecordForShare(
            ai.sol.next.calls.CallRecord(
                id = "c1",
                number = "13800138000",
                direction = ai.sol.next.calls.CallDirection.OUTGOING,
                startedAtMs = 1000L,
                endedAtMs = 6000L,
                result = "已订好今晚 7 点 2 人位",
                transcript = emptyList(),
                summary = ai.sol.next.calls.CallSummary(
                    conclusion = "已成功预订今晚 7 点 2 人靠窗位",
                    highlights = listOf("保留至 19:20"),
                    actions = listOf("按时到店"),
                ),
            ),
        )
        assertTrue(shareText.contains("13800138000"))
        assertTrue(shareText.contains("已成功预订今晚 7 点 2 人靠窗位"))
        assertTrue(shareText.contains("按时到店"))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    @Test
    fun displayGeometryAndPipSizingPreserveExactAspectAcrossPortraitAndLandscape() {
        val portrait = SolDisplayGeometry(bufferWidth = 1080, bufferHeight = 2400, rotation = 0)
        assertEquals(1080, portrait.width)
        assertEquals(2400, portrait.height)
        assertEquals(540, portrait.previewWidth(540))
        assertEquals(540 to 1200, portrait.previewSize(540))

        val landscape = SolDisplayGeometry(bufferWidth = 1080, bufferHeight = 2400, rotation = 1)
        assertEquals(2400, landscape.width)
        assertEquals(1080, landscape.height)
        assertEquals(1200, landscape.previewWidth(540))
        assertEquals(1200 to 540, landscape.previewSize(1200))

        // PipSizing must preserve exact aspect ratio without stretching or overflowing available bounds
        val fittedPortrait = SolPipSizing.fit(
            baseWidth = 700f,
            aspect = 2400f / 1080f,
            availableWidth = 1000f,
            availableHeight = 1200f,
            inset = 16f,
        )
        assertTrue("Fitted height must fit availableHeight", fittedPortrait.height <= 1200.5f)
        val innerRatio = (fittedPortrait.height - 16f) / (fittedPortrait.width - 16f)
        assertEquals(2400f / 1080f, innerRatio, 0.01f)

        assertEquals(SolPipSizing.MIN_SCALE, SolPipSizing.scale(0.1f), 0.001f)
        assertEquals(SolPipSizing.MAX_SCALE, SolPipSizing.scale(5.0f), 0.001f)

        // RgbaPlaneReader handles padded rowStride without trailing final-row padding
        val reader = SolRgbaPlaneReader()
        val width = 2
        val height = 2
        val rowStride = 12 // 2*4=8 bytes visible + 4 bytes padding
        val buf = java.nio.ByteBuffer.allocate(rowStride + width * 4) // no padding after final row!
        buf.put(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 0, 0, 0, 0, 9, 10, 11, 12, 13, 14, 15, 16))
        buf.flip()
        val tight = reader.pixels(buf, width, height, rowStride, pixelStride = 4)
        assertNotNull(tight)
        assertEquals(16, tight!!.remaining())
        assertEquals(1.toByte(), tight.get(0))
        assertEquals(9.toByte(), tight.get(8))
        assertEquals(16.toByte(), tight.get(15))
    }

    @Test
    fun modelCredentialsLoadsAllFiveSolDistributionKeys() {
        val props = java.util.Properties().apply {
            setProperty("main", "sk-test-deepseek")
            setProperty("router", "sol-test-router")
            setProperty("voiceAppId", "test-app-id")
            setProperty("voiceAccessKey", "test-access-key")
            setProperty("decision", "test-decision-key")
        }
        try {
            ai.sol.next.settings.SolModelCredentials.setForTest(props)
            assertTrue(ai.sol.next.settings.SolModelCredentials.hasDeepseekKey())
            assertTrue(ai.sol.next.settings.SolModelCredentials.hasRouterToken())
            assertTrue(ai.sol.next.settings.SolModelCredentials.hasBundledVoiceCredentials())
            assertTrue(ai.sol.next.settings.SolModelCredentials.hasDecisionKey())
            assertEquals("test-app-id" to "test-access-key", ai.sol.next.settings.SolModelCredentials.bundledVoicePair())
            assertTrue(ai.sol.next.settings.SolModelCredentials.summaryLine().contains("AI电话实时语音 ✓"))
        } finally {
            ai.sol.next.settings.SolModelCredentials.setForTest(null)
        }
    }

    @Test
    fun callPolicyRealtimeProtocolAndResamplerWorkCleanly() {
        // +86 normalization & allowlist/bypass matching
        assertEquals("+8613800138000", ai.sol.next.calls.SolCallPolicy.incomingMatchKey("138-0013-8000"))
        assertEquals("+8613800138000", ai.sol.next.calls.SolCallPolicy.incomingMatchKey("+86 13800138000"))
        assertNull(ai.sol.next.calls.SolCallPolicy.outgoingNumber("*#06#"))
        assertEquals("13800138000", ai.sol.next.calls.SolCallPolicy.outgoingNumber("138 0013 8000"))

        val cfg = ai.sol.next.calls.CallConfig(
            enabled = true,
            autoAnswer = true,
            allowAllIncoming = false,
            allowedIncomingNumbers = setOf("13800138000"),
            bypassIncomingNumbers = setOf("13900139000"),
            credentialsConfigured = true,
            audioVerified = true,
        )
        assertTrue(ai.sol.next.calls.SolCallPolicy.callerAllowed(cfg, "+8613800138000"))
        assertFalse(ai.sol.next.calls.SolCallPolicy.callerAllowed(cfg, "13900139000"))
        assertFalse(ai.sol.next.calls.SolCallPolicy.callerAllowed(cfg, "13700137000"))

        // Volcengine protocol frame round-trip
        val createFrame = ai.sol.next.calls.VolcRealtimeProtocol.create("sol_1", ai.sol.next.calls.VolcRealtimeConfig())
        val parsed = ai.sol.next.calls.VolcRealtimeProtocol.parse(createFrame)
        assertNotNull(parsed)
        assertEquals("session.create", with(ai.sol.next.calls.VolcRealtimeProtocol) { parsed!!.string("type") })

        // 16kHz -> 24kHz resampler produces 3 samples (6 bytes) per 2 input samples (4 bytes)
        val resampler = ai.sol.next.calls.CallPcm16To24()
        val input16k = ByteArray(640) // 320 samples -> 160 pairs -> 480 samples = 960 bytes
        val output24k = resampler.convert(input16k, input16k.size)
        assertEquals(960, output24k.size)

        // Farewell detection
        assertTrue(ai.sol.next.calls.CallFarewellPolicy.isExplicitCallerFarewell("好的，谢谢，再见"))
        assertTrue(ai.sol.next.calls.CallFarewellPolicy.isAssistantClosing("好的，那就先这样"))
        assertFalse(ai.sol.next.calls.CallFarewellPolicy.isAssistantClosing("请问还有什么可以帮您的吗？"))
    }

    @Test
    fun minimalPrivacyManifestExcludesSolImeDigitalAssistantAndDeclaresSafeSystemAdmin() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertFalse("SolInputMethodService (SolIME) must be removed", manifest.contains("SolInputMethodService"))
        assertFalse("SolVoiceAssistantService (Default Assistant) must be removed", manifest.contains("SolVoiceAssistantService"))
        assertTrue("Safe non-destructive SolDeviceAdminReceiver must be declared", manifest.contains("SolDeviceAdminReceiver"))
        assertTrue("System management MANAGE_EXTERNAL_STORAGE must be declared", manifest.contains("MANAGE_EXTERNAL_STORAGE"))
        assertTrue("System management WRITE_SETTINGS must be declared", manifest.contains("WRITE_SETTINGS"))
        assertTrue("System management PACKAGE_USAGE_STATS must be declared", manifest.contains("PACKAGE_USAGE_STATS"))
        assertFalse("Camera permission must not be requested", manifest.contains("android.permission.CAMERA"))
        // On-demand GPS location (built-in OSM Map) & Bluetooth earbuds stay excluded from startup runtime permissions!
        assertTrue("Built-in OSM Map GPS permission declared for on-demand use", manifest.contains("ACCESS_FINE_LOCATION"))
        assertFalse("SMS permission must not be requested", manifest.contains("READ_SMS"))
        assertEquals(
            listOf(android.Manifest.permission.RECORD_AUDIO),
            ai.sol.next.os.SolPermissionBootstrap.allRuntimePermissions(),
        )

        // Proactive Personal Assistant message increments unread counter and marks read cleanly
        val agent = ai.sol.next.core.personal.SolPersonalTwinAgent(
            mesh = ai.sol.next.core.net.SolMeshClient(),
            port = object : ai.sol.next.core.personal.SolPersonalTwinPort {},
        )
        assertEquals(0, agent.state.value.unreadProactiveCount)
        val msg = agent.postProactiveMessage("电量仅剩 18%，建议开启省电模式。", kind = "battery")
        assertTrue(msg.proactive)
        assertEquals("battery", msg.proactiveKind)
        assertEquals(1, agent.state.value.unreadProactiveCount)
        agent.markProactiveRead()
        assertEquals(0, agent.state.value.unreadProactiveCount)
    }

    @Test
    fun rustUiTreePrunerAndZeroAnimationSettingsPersistCleanly() {
        // Optimization #2A: Verify layout container stripping, password stripping, [1][2] index mapping, and >= 65% compression
        val rawTsv = buildString {
            repeat(20) { i ->
                appendLine("android.widget.LinearLayout\t\t\t\tcom.android.settings:id/frame_container_$i\t0\t0\t0\t0\t0\t0\t1\t0\t500\t${100 + i * 25}\t50000")
            }
            appendLine("android.widget.TextView\tWLAN\t\t\tcom.android.settings:id/wifi_tile\t1\t0\t0\t0\t0\t0\t1\t0\t320\t240\t12000")
            appendLine("android.widget.Switch\t蓝牙\t\t\tcom.android.settings:id/bt_switch\t1\t0\t1\t1\t0\t0\t1\t0\t860\t360\t8000")
            appendLine("android.widget.EditText\tsecret_pwd\t\t\tcom.app:id/password\t1\t1\t0\t0\t0\t0\t1\t1\t500\t500\t9000")
            appendLine("android.widget.Button\t隐藏按钮\t\t\tcom.app:id/hidden\t1\t0\t0\t0\t0\t0\t0\t0\t500\t600\t9000")
        }
        val pruned = ai.sol.next.kernel.SolNativeKernel.pruneUiTreeTsv(rawTsv, 48)
        assertEquals(24, pruned.rawNodes)
        assertEquals(2, pruned.keptNodes)
        assertEquals(1, pruned.nodes[0].index)
        assertEquals("C", pruned.nodes[0].tag)
        assertEquals("WLAN", pruned.nodes[0].label)
        assertEquals(2, pruned.nodes[1].index)
        assertEquals("S1", pruned.nodes[1].tag)
        assertTrue("Expected >= 70% token/char reduction, got ${pruned.savedPct}%", pruned.savedPct >= 70)

        // Optimization #3A: Zero-animation setting defaults ON and backs up original animation scales once
        val store = SolSettingsStore(InMemorySharedPreferences())
        assertTrue(store.zeroAnimationTurbo.value)
        store.saveOriginalAnimationScalesOnce("0.5", "0.5", "1.0")
        store.saveOriginalAnimationScalesOnce("0", "0", "0") // must NOT overwrite saved originals!
        assertEquals(Triple("0.5", "0.5", "1.0"), store.getSavedAnimationScales())
        store.setZeroAnimationTurbo(false)
        assertFalse(store.zeroAnimationTurbo.value)
    }

    @Test
    fun aiPhoneCallPolicySupportsServiceHotlinesBlocksEmergencyAndAutoAudioFallsBack() {
        // 5-digit customer service / courier / carrier hotlines MUST be dialable
        assertEquals("10086", ai.sol.next.calls.SolCallPolicy.outgoingNumber("10086"))
        assertEquals("10010", ai.sol.next.calls.SolCallPolicy.outgoingNumber("10010"))
        assertEquals("95338", ai.sol.next.calls.SolCallPolicy.outgoingNumber("95338"))
        assertEquals("95588", ai.sol.next.calls.SolCallPolicy.outgoingNumber("95588"))
        assertEquals("12306", ai.sol.next.calls.SolCallPolicy.outgoingNumber("12306"))
        assertEquals("+8613800138000", ai.sol.next.calls.SolCallPolicy.outgoingNumber("+86 138-0013-8000"))

        // Emergency numbers & USSD/MMI codes MUST be strictly rejected
        listOf("110", "119", "120", "122", "911", "112", "999", "*100#", "*#06#").forEach { blocked ->
            assertNull("Must reject $blocked", ai.sol.next.calls.SolCallPolicy.outgoingNumber(blocked))
        }

        // System prompt includes DTMF IVR rules
        val prompt = ai.sol.next.calls.SolCallPolicy.prompt("", ai.sol.next.calls.CallDirection.OUTGOING)
        assertTrue("Prompt must instruct send_dtmf for IVR menus", prompt.contains("send_dtmf"))

        // AUTO audio mode is default and falls back seamlessly between DIRECT & REDIRECT
        assertEquals(ai.sol.next.calls.CallAudioMode.AUTO, ai.sol.next.calls.CallConfig().audioMode)
        assertEquals(
            listOf(ai.sol.next.bg.SolShellCallAudio.DIRECT, ai.sol.next.bg.SolShellCallAudio.REDIRECT),
            ai.sol.next.bg.SolShellCallAudio.candidates(ai.sol.next.bg.SolShellCallAudio.AUTO, direct = true, redirect = true),
        )
        assertEquals(
            listOf(ai.sol.next.bg.SolShellCallAudio.REDIRECT),
            ai.sol.next.bg.SolShellCallAudio.candidates(ai.sol.next.bg.SolShellCallAudio.AUTO, direct = false, redirect = true),
        )

        // Blocker reason clearly guides user when any prerequisite is missing
        val cfg = ai.sol.next.calls.CallConfig(enabled = true, autoAnswer = true, credentialsConfigured = true, allowAllIncoming = true)
        assertNotNull(ai.sol.next.calls.SolCallPolicy.autoAnswerBlockedReason(cfg, true, true, false, true))
        assertNull(ai.sol.next.calls.SolCallPolicy.autoAnswerBlockedReason(cfg, true, true, true, true))
    }

    @Test
    fun oneToOneVirtualDisplayCoordinatesHaveZeroQuantizationDrift() {
        // Xiaomi 15 Ultra 1440x3200 physical panel: OCR exact fraction -> native pixel has 0.0 px drift!
        val w = 1440
        val h = 3200
        val box = ai.sol.next.vision.SolVisionEngine.normalizeBoundsToOcrBox(
            text = "确认",
            left = 700,
            top = 1580,
            right = 740,
            bottom = 1620,
            imageWidth = w,
            imageHeight = h,
        )!!
        val reconstructedX = kotlin.math.round(box.centerXFrac.toDouble() * (w - 1)).toInt()
        val reconstructedY = kotlin.math.round(box.centerYFrac.toDouble() * (h - 1)).toInt()
        assertEquals(720, reconstructedX)
        assertEquals(1600, reconstructedY)

        // Edges map identically without systematic off-by-one shift
        val edge = ai.sol.next.vision.SolVisionEngine.normalizeBoundsToOcrBox(
            text = "角标",
            left = 1438,
            top = 3198,
            right = 1440,
            bottom = 3200,
            imageWidth = w,
            imageHeight = h,
        )!!
        assertEquals(999, edge.xNorm)
        assertEquals(999, edge.yNorm)
    }

    @Test
    fun liveVoiceEngineDetectsActionableCommandsAndCleansAsrHomophones() {
        // ASR hesitation filler stripping + high-frequency Mandarin homophone correction
        assertEquals("打开微信给张三发消息", ai.sol.next.voice.SolLiveVoiceEngine.normalizeVoiceUtterance("嗯，打开卫信给张三发消息"))
        assertEquals("打开设置开启深色模式", ai.sol.next.voice.SolLiveVoiceEngine.normalizeVoiceUtterance("那个 打开设制开启深色魔式"))
        assertEquals("关闭蓝牙", ai.sol.next.voice.SolLiveVoiceEngine.normalizeVoiceUtterance("呃 关闭蓝芽"))

        // Actionable OS/device/game commands route directly to Sol Grounded Agent
        assertTrue(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("帮我查一下当前电量和剩余存储空间"))
        assertTrue(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("打开系统设置开启深色主题"))
        assertTrue(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("帮我打一局斗地主"))
        assertTrue(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("给妈妈打个电话"))
        assertTrue(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("截取当前屏幕并翻译"))

        // Pure casual conversation stays on ultra-fast full-duplex S2S voice dialogue (<400ms)
        assertFalse(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("你好呀，今天心情怎么样"))
        assertFalse(ai.sol.next.voice.SolLiveVoiceEngine.isActionableDeviceCommand("给我讲个关于宇宙的冷知识"))
    }

    @Test
    fun dawnTaskExecutionHumanizesRawStepsWithoutTechJargon() {
        assertEquals("打开「系统设置」", ai.sol.next.canvas.v8.humanizeExecutionStep("直达应用：已打开「Settings」(com.android.settings)"))
        assertEquals("进入「显示与触控」页面", ai.sol.next.canvas.v8.humanizeExecutionStep("精准点击：已原生精准点击 #26 Display & touch Dark theme"))
        assertEquals("切换「深色主题」开关", ai.sol.next.canvas.v8.humanizeExecutionStep("已原生精准点击 #18 Dark theme"))
        assertEquals("打开「微信」", ai.sol.next.canvas.v8.humanizeExecutionStep("已在后台虚拟屏启动「WeChat」(com.tencent.mm)"))
        assertEquals("执行实时画面操作", ai.sol.next.canvas.v8.humanizeExecutionStep("已精准点击游戏坐标 (501,562)"))
        assertNull(ai.sol.next.canvas.v8.humanizeExecutionStep("⟳ 👁 自动视觉精校 (#1..#0 同步标注) ..."))
        assertNull(ai.sol.next.canvas.v8.humanizeExecutionStep("已获取 1:1 #1..#11 视觉标注截图 (361ms)"))
    }

    @Test
    fun sensitiveGuardEnforcesPaymentConfirmationOnlyByDefault() {
        val defaultPolicy = ai.sol.next.core.agent.SolSensitiveGuard.SensitivePolicy()
        // Payment-only confirmation policy: WeChat & non-payment app entry execute directly without nagging,
        // while payment/transfer ALWAYS requires confirmation!
        val wxOpen = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAppEntry("微信", "", defaultPolicy)
        assertNotNull(wxOpen)
        assertEquals(ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.WECHAT, wxOpen!!.category)
        assertFalse(wxOpen.requiresConfirmation)

        val payCode = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAppEntry("支付宝", "确认付款", defaultPolicy)
        assertNotNull(payCode)
        assertEquals(ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.PAYMENT, payCode!!.category)
        assertTrue(payCode.requiresConfirmation)

        val alipayOpen = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAppEntry("支付宝", "", defaultPolicy)
        assertNotNull(alipayOpen)
        assertEquals(ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM, alipayOpen!!.category)
        assertFalse(alipayOpen.requiresConfirmation)

        // Explicit opt-in WeChat guard still works if a caller constructs allowWechat = false
        val wxGuarded = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAppEntry("微信", "", defaultPolicy.copy(allowWechat = false))
        assertNotNull(wxGuarded)
        assertTrue(wxGuarded!!.requiresConfirmation)

        val wxAllowedPolicy = defaultPolicy.copy(allowWechat = true)
        val wxAfterAllow = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAppEntry("微信", "", wxAllowedPolicy)
        assertNotNull(wxAfterAllow)
        assertFalse(wxAfterAllow!!.requiresConfirmation)

        val wxTransfer = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "确认支付 88元",
            currentPackage = "com.tencent.mm",
            screenText = "微信支付 确认付款",
            policy = wxAllowedPolicy,
            turnApprovedCategories = setOf(ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.WECHAT),
        )
        assertNotNull(wxTransfer)
        assertEquals(ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.PAYMENT, wxTransfer!!.category)
        assertTrue(wxTransfer.requiresConfirmation)

        // Turning ON allowPayment allows payment cleanly
        val payAllowed = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "确认支付",
            currentPackage = "com.tencent.mm",
            screenText = "确认付款",
            policy = defaultPolicy.copy(allowPayment = true),
        )
        assertNotNull(payAllowed)
        assertFalse(payAllowed!!.requiresConfirmation)

        // Benign settings & non-sensitive apps (Taobao) pass freely
        assertNull(ai.sol.next.core.agent.SolSensitiveGuard.evaluateAppEntry("淘宝", "5090", defaultPolicy))
        assertNull(ai.sol.next.core.agent.SolSensitiveGuard.evaluateAction("ui_click", "支付设置", "com.android.settings", "", defaultPolicy))
    }

    @Test
    fun virtualDisplayIsolatesMainScreenImeAndPreventsFocusStealingOnHyperOs() {
        assertEquals(2, SolBgShellService.DISPLAY_IME_POLICY_HIDE)
        val hyperNoSteal = SolBgShellService.buildDisplayFlagsForTier(
            sdkInt = 35,
            tier = SolBgShellService.Companion.DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED,
        )
        assertTrue((hyperNoSteal and SolBgShellService.FLAG_TRUSTED) != 0)
        assertTrue((hyperNoSteal and SolBgShellService.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, hyperNoSteal and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)
        assertEquals(
            "HYPEROS_NO_STEAL_TRUSTED must omit FLAG_OWN_DISPLAY_GROUP to avoid OEM black-screen bugs",
            0,
            hyperNoSteal and SolBgShellService.FLAG_OWN_DISPLAY_GROUP,
        )
    }

    @Test
    fun taskCenterAndAgentPersonaStoresPersistCrudCleanly() {
        val taskFile = File.createTempFile("sol_task_center_", ".json").apply { delete() }
        val taskStore = ai.sol.next.personal.SolTaskCenterStore(taskFile)
        assertTrue(taskStore.tasks.value.size >= 4)
        val created = taskStore.addTask("订下午咖啡", "热拿铁", "帮我订一杯大杯热拿铁")
        assertEquals(ai.sol.next.personal.SolTaskCenterStore.TaskIconKind.COFFEE, created.iconKind)
        taskStore.updateStatus(created.id, ai.sol.next.personal.SolTaskCenterStore.TaskStatus.DONE)
        val reloadedTasks = ai.sol.next.personal.SolTaskCenterStore(taskFile)
        assertEquals(
            ai.sol.next.personal.SolTaskCenterStore.TaskStatus.DONE,
            reloadedTasks.tasks.value.first { it.id == created.id }.status,
        )

        val agentFile = File.createTempFile("sol_agents_", ".json").apply { delete() }
        val agentStore = ai.sol.next.personal.SolAgentPersonaStore(agentFile)
        assertEquals(5, agentStore.agents.value.size)
        val custom = agentStore.createCustomAgent("架构审查官", "代码与性能审计", "我的", "审查架构缺陷")
        val reloadedAgents = ai.sol.next.personal.SolAgentPersonaStore(agentFile)
        assertTrue(reloadedAgents.agents.value.any { it.id == custom.id && it.isCustom })
        assertTrue(reloadedAgents.deleteCustomAgent(custom.id))
        assertFalse(reloadedAgents.agents.value.any { it.id == custom.id })
    }
}
