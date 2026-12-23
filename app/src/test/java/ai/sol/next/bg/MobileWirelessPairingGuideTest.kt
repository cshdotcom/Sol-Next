/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.bg.WirelessPairingGuide.Message
import ai.sol.next.bg.WirelessPairingGuide.Entry
import ai.sol.next.bg.WirelessPairingGuide.ReplyAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileWirelessPairingGuideTest {
    @Test fun android11AllowsReconnectAndUsbButNewPairingsNeedAndroid12() {
        assertFalse(WirelessPairingGuide.canPair(29))
        assertFalse(WirelessPairingGuide.canPair(30))
        assertTrue(WirelessPairingGuide.canPair(31))
        assertTrue(WirelessPairingGuide.canPair(37))
        assertEquals(Entry.RECONNECT, WirelessPairingGuide.entry(false, false, false, true))
        for (language in listOf("zh-CN", "zh-TW", "en")) {
            val hint = Message.NEEDS_ANDROID_12.text(language)
            assertTrue("Android 12" in hint)
            assertTrue("USB" in hint)
        }
    }

    @Test fun lateVerifiedHelperReplacesTimeoutAndDisconnectKeepsThePairing() {
        val late = SolWirelessAdb.WirelessUiState(
            wirelessSupported = true, paired = true, isError = true, statusMessage = "timeout",
        )
        val online = late.withHelperStatus(true, 30) { it.english }
        assertEquals(Message.DONE.english, online.statusMessage)
        assertFalse(online.isError)
        val offline = online.withHelperStatus(false, 30) { it.english }
        assertEquals(Message.PAIRED_OFFLINE.english, offline.statusMessage)
        assertTrue(offline.paired)
        assertFalse(offline.helperOnline)
    }

    @Test fun usbHelperDoesNotCreateAPairingOrOverwriteAnActiveSetupOnDisconnect() {
        val initial = SolWirelessAdb.WirelessUiState(wirelessSupported = true, statusMessage = "initial")
        assertEquals(initial, initial.withHelperStatus(false, 31) { it.english })
        val usb = initial.withHelperStatus(true, 30) { it.english }
        assertEquals(Message.HELPER_ONLINE.english, usb.statusMessage)
        assertFalse(usb.paired)
        assertEquals(Message.NEEDS_ANDROID_12.english, usb.withHelperStatus(false, 30) { it.english }.statusMessage)
        assertEquals(Message.HELPER_OFFLINE.english, usb.withHelperStatus(false, 31) { it.english }.statusMessage)
        val active = usb.copy(autoWatching = true, busy = true, statusMessage = "setup")
        assertEquals(active.copy(helperOnline = false), active.withHelperStatus(false, 31) { it.english })
    }

    @Test fun savedPairingAlwaysOffersReconnectUnlessAConnectionOrPairingIsActive() {
        for (paired in listOf(false, true)) {
            assertEquals(Entry.CONNECTED, WirelessPairingGuide.entry(true, true, true, paired))
            assertEquals(Entry.BUSY, WirelessPairingGuide.entry(false, true, false, paired))
            assertEquals(Entry.BUSY, WirelessPairingGuide.entry(false, true, true, paired))
            assertEquals(Entry.WAITING, WirelessPairingGuide.entry(false, false, true, paired))
        }
        assertEquals(Entry.RECONNECT, WirelessPairingGuide.entry(false, false, false, true))
        assertEquals(Entry.PAIR, WirelessPairingGuide.entry(false, false, false, false))
    }

    @Test fun pairedOfflineAndRevokedUseDistinctGuidance() {
        for (language in listOf("zh-CN", "zh-TW", "en")) {
            assertTrue(Message.RECONNECT.text(language) in Message.PAIRED_OFFLINE.text(language))
            assertTrue(Message.RECONNECT.text(language) !in Message.REVOKED.text(language))
            val statuses = listOf(Message.CONNECTING, Message.PAIRED_OFFLINE, Message.REVOKED, Message.DONE)
            assertEquals(statuses.size, statuses.map { it.text(language) }.toSet().size)
        }
        assertTrue("授权后自动连接" in Message.GUIDE.text("zh-CN"))
        assertTrue("授權後自動連線" in Message.GUIDE.text("zh-TW"))
        assertTrue("automatically after authorization" in Message.GUIDE.text("en"))
    }

    @Test fun notificationPermissionAndBothSettingsAreIndependent() {
        for (granted in listOf(false, true)) {
            for (app in listOf(false, true)) {
                for (channel in listOf(false, true)) {
                    val actual = WirelessPairingGuide.replyAccess(granted, app, channel)
                    assertEquals(granted && app && channel, actual == ReplyAccess.AVAILABLE)
                }
            }
        }
        assertEquals(ReplyAccess.REQUEST, WirelessPairingGuide.replyAccess(false, false, false))
        assertEquals(ReplyAccess.APP_SETTINGS, WirelessPairingGuide.replyAccess(true, false, false))
        assertEquals(ReplyAccess.CHANNEL_SETTINGS, WirelessPairingGuide.replyAccess(true, true, false))
    }

    @Test fun updatesDoNotExtendTheOriginalWait() {
        val deadline = 1_000L + WirelessPairingGuide.WINDOW_MS
        assertEquals(300_000L, WirelessPairingGuide.remaining(deadline, 1_000L))
        assertEquals(5_000L, WirelessPairingGuide.remaining(deadline, deadline - 5_000L))
        assertEquals(0L, WirelessPairingGuide.remaining(deadline, deadline))
        assertEquals(0L, WirelessPairingGuide.remaining(deadline, deadline + 1L))
        assertEquals(0L, WirelessPairingGuide.remaining(0L, 1_000L))
    }

    @Test fun usersCanFindTheNamedActionAndManualAlternative() {
        for (language in listOf("zh-CN", "zh-TW", "en")) {
            val action = Message.REPLY.text(language)
            for (state in listOf(Message.GUIDE, Message.WAITING, Message.FOUND)) {
                assertTrue(action in state.text(language))
            }
            assertTrue("5" in Message.TIME.text(language))
            assertTrue("codex go" in Message.EXPIRED.text(language))
        }
        assertTrue("無線偵錯" in Message.TITLE.text("zh-TW"))
        assertTrue("分割畫面" in Message.SPLIT.text("zh-TW"))
        assertTrue("連接埠" in Message.HINT.text("zh-TW"))
    }
}
