// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAutoPairingNavigatorTest {
    private var fakeNow = 10_000L
    private val nav = WirelessAutoPairingNavigator(nowMs = { fakeNow })

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        cls: String = "android.widget.TextView",
        clickable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        enabled: Boolean = true,
        scrollable: Boolean = false,
        visible: Boolean = true,
        hasClickableAncestor: Boolean = true,
        clickableAncestorEnabled: Boolean = enabled,
        rowContextLabel: String = "",
    ) = WirelessAutoPairingNavigator.NavNode(
        id = id,
        text = text,
        contentDescription = desc,
        className = cls,
        clickable = clickable,
        checkable = checkable,
        checked = checked,
        enabled = enabled,
        scrollable = scrollable,
        visible = visible,
        hasClickableAncestor = hasClickableAncestor,
        clickableAncestorEnabled = clickableAncestorEnabled,
        rowContextLabel = rowContextLabel,
    )

    @Test
    fun pairingDialogReturnsReadOnlyWithoutClickingAnything() {
        val decision = nav.decide(
            ticket = 1L,
            nodes = listOf(
                node(1, "使用配对码配对设备"),
                node(2, "Wi-Fi 配对码"),
                node(3, "482917"),
                node(4, "192.168.1.25:38911"),
            ),
        )
        assertEquals(WirelessAutoPairingNavigator.Decision.ReadPairingCode, decision)
    }

    @Test
    fun networkSecurityConsentDialogAlwaysYieldsAndNeverAutoClicksAllow() {
        val zh = nav.decide(
            ticket = 1L,
            nodes = listOf(
                node(1, "允许在此网络上进行无线调试？"),
                node(2, "在此网络上始终允许", checkable = true, checked = false, clickable = true),
                node(3, "允许", cls = "android.widget.Button", clickable = true),
            ),
        )
        assertEquals(WirelessAutoPairingNavigator.Decision.YieldForSecurityDialog, zh)

        val en = nav.decide(
            ticket = 2L,
            nodes = listOf(
                node(1, "Allow wireless debugging on this network?"),
                node(2, "Allow", cls = "android.widget.Button", clickable = true),
            ),
        )
        assertEquals(WirelessAutoPairingNavigator.Decision.YieldForSecurityDialog, en)
    }

    @Test
    fun wirelessSubpageTogglesSwitchOnlyWhenExplicitlyAuthorizedAndIdentifiedThenClicksPairWithCode() {
        val subpageOff = listOf(
            node(1, "使用无线调试"),
            node(
                2,
                "",
                cls = "android.widget.Switch",
                checkable = true,
                checked = false,
                clickable = true,
                rowContextLabel = "使用无线调试",
            ),
            node(3, "使用配对码配对设备", enabled = false, clickableAncestorEnabled = false),
        )
        // Without explicit authorization to toggle master switch, must NOT toggle it!
        assertEquals(
            WirelessAutoPairingNavigator.Decision.None,
            nav.decide(ticket = 3L, nodes = subpageOff, allowToggleMasterSwitch = false),
        )

        // An unrelated sole switch on the page (no wireless-debugging label/row context) MUST NEVER be toggled!
        assertEquals(
            WirelessAutoPairingNavigator.Decision.None,
            nav.decide(
                ticket = 3L,
                nodes = listOf(
                    node(1, "使用无线调试"),
                    node(2, "自动授权", cls = "android.widget.Switch", checkable = true, checked = false, clickable = true),
                ),
                allowToggleMasterSwitch = true,
            ),
        )

        // Multiple matching wireless-labeled switches are ambiguous and MUST NEVER be guessed!
        assertEquals(
            WirelessAutoPairingNavigator.Decision.None,
            nav.decide(
                ticket = 3L,
                nodes = listOf(
                    node(1, "使用无线调试"),
                    node(2, "使用无线调试", cls = "android.widget.Switch", checkable = true, checked = false, clickable = true),
                    node(3, "无线调试", cls = "android.widget.Switch", checkable = true, checked = false, clickable = true),
                ),
                allowToggleMasterSwitch = true,
            ),
        )

        // With explicit authorization + single positively identified wireless switch -> toggle switch ON
        val toggle = nav.decide(ticket = 3L, nodes = subpageOff, allowToggleMasterSwitch = true)
        assertEquals(WirelessAutoPairingNavigator.Decision.ClickWirelessSwitch(2), toggle)

        // Cooldown returns RetryAfter so event worker schedules follow-up instead of stalling!
        val throttled = nav.decide(ticket = 3L, nodes = subpageOff, allowToggleMasterSwitch = true)
        assertTrue(throttled is WirelessAutoPairingNavigator.Decision.RetryAfter)

        // After cooldown, switch is ON and "Pair device with pairing code" is enabled -> click it
        fakeNow += 2_000L
        val pair = nav.decide(
            ticket = 3L,
            nodes = listOf(
                node(1, "使用无线调试"),
                node(2, "", cls = "android.widget.Switch", checkable = true, checked = true, clickable = true),
                node(3, "使用配对码配对设备", enabled = true),
            ),
        )
        assertEquals(WirelessAutoPairingNavigator.Decision.ClickPairWithCode(3), pair)
    }

    @Test
    fun devOptionsScrollsUntilWirelessEntryAppearsThenClicksRowAndRespectsBudget() {
        val listOnly = listOf(
            node(1, "开发者选项"),
            node(2, "USB 调试"),
            node(3, "", cls = "androidx.recyclerview.widget.RecyclerView", scrollable = true),
        )
        val scroll = nav.decide(ticket = 4L, nodes = listOnly)
        assertEquals(WirelessAutoPairingNavigator.Decision.ScrollDevOptions(3), scroll)

        fakeNow += 1_500L
        val enterWireless = nav.decide(
            ticket = 4L,
            nodes = listOf(
                node(1, "开发者选项"),
                node(2, "无线调试", enabled = true),
                node(3, "", cls = "android.widget.Switch", checkable = true, checked = false, clickable = true),
            ),
        )
        assertEquals(WirelessAutoPairingNavigator.Decision.ClickWirelessEntry(2), enterWireless)

        // Exhausting the 65-second navigation budget stops all further automated actions cleanly
        fakeNow += 70_000L
        assertEquals(
            WirelessAutoPairingNavigator.Decision.None,
            nav.decide(ticket = 4L, nodes = listOnly),
        )
        assertTrue(nav.looksLikeWirelessSubpage(listOf("Pair device with pairing code")))
    }
}
