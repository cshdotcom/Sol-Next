/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.bg.WirelessPairingGuide.Message
import android.app.ActivityManager.RunningAppProcessInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroWifiVirtualScreenPersistenceTest {

    @Test
    fun shouldStayAliveOnAppDeathSupportsWakeupSocketAndLegacyThreeArgContract() {
        // Mobile mode: wakeup socket alone keeps helper alive across off-Wi-Fi app restarts
        assertTrue(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = true,
                uidWatcherRegistered = false,
                wakeupSocketActive = true,
            ),
        )
        assertTrue(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = true,
                uidWatcherRegistered = true,
                wakeupSocketActive = false,
            ),
        )
        assertTrue(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = true,
                uidWatcherRegistered = true,
                wakeupSocketActive = true,
            ),
        )
        // Without either UID watcher or wakeup socket in mobile mode, helper exits cleanly
        assertFalse(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = true,
                uidWatcherRegistered = false,
                wakeupSocketActive = false,
            ),
        )
        // Uninstalled package ALWAYS exits even when both watcher and wakeup socket are active
        assertFalse(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = false,
                uidWatcherRegistered = true,
                wakeupSocketActive = true,
            ),
        )
        assertFalse(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = false,
                uidWatcherRegistered = false,
                wakeupSocketActive = true,
            ),
        )
        // Backward-compatible 3-arg overload defaults wakeupSocketActive = false
        assertTrue(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = true,
                uidWatcherRegistered = true,
            ),
        )
        assertFalse(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = true,
                packageStillInstalled = true,
                uidWatcherRegistered = false,
            ),
        )
        assertTrue(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = false,
                packageStillInstalled = true,
                uidWatcherRegistered = false,
            ),
        )
        assertFalse(
            SolBgHelperMain.shouldStayAliveOnAppDeath(
                mobileMode = false,
                packageStillInstalled = false,
                uidWatcherRegistered = true,
            ),
        )
    }

    @Test
    fun fallbackImportanceFromProcStateMatchesMobileRedeliveryPolicy() {
        assertEquals(RunningAppProcessInfo.IMPORTANCE_FOREGROUND, SolBgHelperMain.fallbackImportanceFromProcState(2))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE, SolBgHelperMain.fallbackImportanceFromProcState(4))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE, SolBgHelperMain.fallbackImportanceFromProcState(5))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_VISIBLE, SolBgHelperMain.fallbackImportanceFromProcState(6))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_SERVICE, SolBgHelperMain.fallbackImportanceFromProcState(10))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_CACHED, SolBgHelperMain.fallbackImportanceFromProcState(15))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_GONE, SolBgHelperMain.fallbackImportanceFromProcState(20))
        assertEquals(RunningAppProcessInfo.IMPORTANCE_GONE, SolBgHelperMain.fallbackImportanceFromProcState(-1))

        assertTrue(SolBgHelperMain.shouldRedeliverForUidImportance(SolBgHelperMain.fallbackImportanceFromProcState(2), mobileMode = true))
        assertTrue(SolBgHelperMain.shouldRedeliverForUidImportance(SolBgHelperMain.fallbackImportanceFromProcState(6), mobileMode = true))
        assertFalse(SolBgHelperMain.shouldRedeliverForUidImportance(SolBgHelperMain.fallbackImportanceFromProcState(10), mobileMode = true))
        assertFalse(SolBgHelperMain.shouldRedeliverForUidImportance(SolBgHelperMain.fallbackImportanceFromProcState(15), mobileMode = true))
        assertFalse(SolBgHelperMain.shouldRedeliverForUidImportance(SolBgHelperMain.fallbackImportanceFromProcState(20), mobileMode = true))
    }

    @Test
    fun wakeupSocketNameIsDeterministicScopedAndFitsUnixSunPath() {
        val nameA = SolBgHandoff.wakeupSocketName("ai.sol.next")
        val nameA2 = SolBgHandoff.wakeupSocketName("ai.sol.next")
        val nameB = SolBgHandoff.wakeupSocketName("ai.sol.next.debug")
        assertEquals("solnext.bg.wakeup.ai.sol.next", nameA)
        assertEquals(nameA, nameA2)
        assertNotEquals(nameA, nameB)
        assertTrue(nameA.toByteArray(Charsets.UTF_8).size < 107)
        assertTrue(nameB.toByteArray(Charsets.UTF_8).size < 107)
    }

    @Test
    fun usbStartScriptDetachesViaSetsidAndUnlinksNonceBeforeExecWithoutAdbdPipe() {
        val nonce = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val script = SolBgHandoff.buildUsbStartScript(
            apkPath = "/data/app/~~abc==/ai.sol.next-xyz==/base.apk",
            packageName = "ai.sol.next",
            appUid = 10240,
            certPin = "deadbeef",
            nonce = nonce,
            scriptPath = "/storage/emulated/0/Android/data/ai.sol.next/files/usb-start.sh",
        )

        // Existing contract invariants
        assertTrue(script.contains("trap '' HUP PIPE TERM"))
        assertTrue(script.contains("trap '' HUP PIPE TERM INT QUIT"))
        assertTrue(script.contains("setsid"))
        assertTrue(script.contains("app_process /system/bin"))
        assertTrue(script.contains("--nice-name='ai.sol.next:helper'"))
        assertTrue(script.contains("ai.sol.next.bg.SolBgHelperMain"))
        assertTrue(script.contains(nonce))

        // 0600 temp nonce file under umask 077 in /data/local/tmp
        assertTrue(script.contains("umask 077"))
        assertTrue(script.contains("/data/local/tmp/.sol_bg_nonce"))
        assertTrue(script.contains("chmod 600"))

        // Unlinked BEFORE exec app_process, FD 3 moved to stdin and closed
        val openFdIdx = script.indexOf("exec 3<\"\$1\"")
        val unlinkIdx = script.indexOf("rm -f \"\$1\"")
        val dupCloseIdx = script.indexOf("exec <&3 3<&-")
        val execIdx = script.indexOf("exec \"\$@\"")
        assertTrue("Expected FD 3 open of nonce file", openFdIdx >= 0)
        assertTrue("Expected unlink of nonce file after FD 3 open", unlinkIdx > openFdIdx)
        assertTrue("Expected FD 3 dup2-to-stdin and close after unlink", dupCloseIdx > unlinkIdx)
        assertTrue("Expected exec app_process after unlink & FD cleanup", execIdx > dupCloseIdx)

        // Zero pipe tied to adbd or feeding app_process
        assertFalse("Must not pipe nonce directly into app_process", script.contains("| CLASSPATH="))
        assertFalse("Must not use printf pipe to launch helper", script.contains("printf '%s\\n' \"\\\$1\" |"))
        // Double-fork detachment with all standard FDs redirected to /dev/null
        assertTrue(script.contains(") </dev/null >/dev/null 2>&1"))
        assertTrue(script.contains("</dev/null >/dev/null 2>&1 &"))

        val stub = SolBgHandoff.buildConnectedStubScript(
            packageName = "ai.sol.next",
            scriptPath = "/storage/emulated/0/Android/data/ai.sol.next/files/usb-start.sh",
        )
        assertFalse(stub.contains(nonce))
        assertFalse(stub.contains(".sol_bg_nonce"))
    }

    @Test
    fun wirelessUiStateRestoresLocalOnlineOnZeroWifiReattach() {
        val coldOffline = SolWirelessAdb.WirelessUiState(
            paired = true,
            wirelessSupported = true,
            wifiConnected = false,
            wirelessEnabled = false,
            helperOnline = false,
            statusMessage = Message.WAIT_WIFI.english,
        )
        val reattached = coldOffline.withHelperStatus(online = true, sdk = 36) { it.english }
        assertTrue(reattached.helperOnline)
        assertTrue(reattached.paired)
        assertFalse(reattached.busy)
        assertFalse(reattached.isError)
        assertEquals(Message.LOCAL_ONLINE.english, reattached.statusMessage)
    }

    @Test
    fun zeroWifiWakeupAllowsUsbOnlyBootstrappedHelpersAndCapsLoopbackPromptTimeout() {
        // Fast local Unix-socket wakeup is NOT gated on wireless pairing (works for USB-only helpers).
        assertTrue(
            SolWirelessAdb.shouldAttemptZeroWifiWakeup(
                helperConnected = false,
                autoWatching = false,
                pairingInFlight = false,
            ),
        )
        assertFalse(
            SolWirelessAdb.shouldAttemptZeroWifiWakeup(
                helperConnected = true,
                autoWatching = false,
                pairingInFlight = false,
            ),
        )
        assertFalse(
            SolWirelessAdb.shouldAttemptZeroWifiWakeup(
                helperConnected = false,
                autoWatching = true,
                pairingInFlight = false,
            ),
        )
        assertFalse(
            SolWirelessAdb.shouldAttemptZeroWifiWakeup(
                helperConnected = false,
                autoWatching = false,
                pairingInFlight = true,
            ),
        )

        // Unpaired (USB-only) state still transitions cleanly to HELPER_ONLINE when wakeup attaches.
        val usbOnlyOffline = SolWirelessAdb.WirelessUiState(
            paired = false,
            wirelessSupported = true,
            wifiConnected = false,
            wirelessEnabled = false,
            helperOnline = false,
        )
        val usbOnlyOnline = usbOnlyOffline.withHelperStatus(online = true, sdk = 36) { it.english }
        assertTrue(usbOnlyOnline.helperOnline)
        assertFalse(usbOnlyOnline.paired)
        assertEquals(Message.HELPER_ONLINE.english, usbOnlyOnline.statusMessage)

        // Silent off-Wi-Fi loopback TCP recovery ALWAYS uses a short non-interactive timeout (2_000ms).
        assertEquals(2_000, SolWirelessAdb.zeroWifiLoopbackPromptTimeoutMs(silent = true))
        assertEquals(2_000, SolWirelessAdb.zeroWifiLoopbackPromptTimeoutMs(silent = false))
    }

    @Test
    fun skydiveEnsureHelperConnectedRejectsStaleConnectedStateWhenPingFails() = runBlocking {
        // Stale connected=true with ping()=false MUST return false (never falsely return true!).
        var wakeCalls = 0
        val staleResult = SkydiveVirtualCore.ensureHelperConnected(
            isConnected = { true },
            ping = { false },
            tryWake = {
                wakeCalls++
                false
            },
            isWirelessPaired = { false },
            reconnectWireless = {},
            isShizukuReady = { false },
            launchShizuku = {},
        )
        assertFalse("Stale connected.value=true after ping()=false must return false", staleResult)
        assertEquals(1, wakeCalls)

        // USB-only helper (not wirelessly paired, no Shizuku) succeeds when local wakeup + ping succeed.
        var connected = false
        var alive = false
        val usbRecovered = SkydiveVirtualCore.ensureHelperConnected(
            isConnected = { connected },
            ping = { alive },
            tryWake = {
                connected = true
                alive = true
                true
            },
            isWirelessPaired = { false },
            reconnectWireless = {},
            isShizukuReady = { false },
            launchShizuku = {},
        )
        assertTrue("USB-only wakeup should recover cleanly when connected and ping succeed", usbRecovered)

        // CancellationException during silent reconnect must propagate instead of being swallowed.
        var cancelled = false
        try {
            SkydiveVirtualCore.ensureHelperConnected(
                isConnected = { false },
                ping = { false },
                tryWake = { false },
                isWirelessPaired = { true },
                reconnectWireless = { throw CancellationException("cancelled") },
                isShizukuReady = { false },
                launchShizuku = {},
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException must propagate from ensureHelperConnected", cancelled)
    }
}
