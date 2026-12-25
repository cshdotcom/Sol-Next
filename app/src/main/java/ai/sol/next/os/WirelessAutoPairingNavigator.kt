// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.bg.SolWirelessAdb

/**
 * Strictly bounded, user-initiated state machine that assists Accessibility navigation inside
 * trusted Android System Settings windows while a Wireless Debugging pairing ticket is active.
 *
 * Security & consent boundaries:
 * - Only runs during an explicit pairing ticket initiated by the user.
 * - Only inspects the verified Display-0 System Settings window ([PairingWindow]).
 * - NEVER auto-clicks system security consent dialogs ("Allow wireless debugging on this network?").
 *   Instead it yields and temporarily hides our floating overlay so nothing obscures the user's tap.
 * - Enforces strict per-ticket click/scroll budgets and cooldowns so it can never loop or fight the user.
 */
internal class WirelessAutoPairingNavigator(
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    data class NavNode(
        val id: Int,
        val text: String,
        val contentDescription: String,
        val className: String,
        val clickable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val enabled: Boolean,
        val scrollable: Boolean,
        val visible: Boolean,
        val hasClickableAncestor: Boolean = clickable,
        val clickableAncestorEnabled: Boolean = enabled,
        val rowContextLabel: String = "",
    ) {
        val label: String
            get() = text.ifBlank { contentDescription }.trim()

        val isSwitchLike: Boolean
            get() = checkable ||
                className.endsWith("Switch") ||
                className.endsWith("SwitchCompat") ||
                className.endsWith("MaterialSwitch") ||
                className.endsWith("CheckBox") ||
                className.endsWith("ToggleButton")
    }

    sealed class Decision {
        /** 6-digit pairing dialog is visible — do not click anything, read & pair immediately. */
        data object ReadPairingCode : Decision()

        /** System network security dialog is visible — hide overlay & let the user tap Allow once. */
        data object YieldForSecurityDialog : Decision()

        /** Click "Pair device with pairing code" inside Wireless Debugging. */
        data class ClickPairWithCode(val nodeId: Int) : Decision()

        /** Toggle the Wireless Debugging master switch ON inside the Wireless Debugging page. */
        data class ClickWirelessSwitch(val nodeId: Int) : Decision()

        /** Tap the "Wireless debugging" entry row inside Developer Options to open its subpage. */
        data class ClickWirelessEntry(val nodeId: Int) : Decision()

        /** Scroll Developer Options forward to locate "Wireless debugging". */
        data class ScrollDevOptions(val nodeId: Int) : Decision()

        /** Action is currently in cooldown — schedule a single delayed re-read so navigation never stalls. */
        data class RetryAfter(val delayMs: Long) : Decision()

        /** No automated UI action should be performed right now. */
        data object None : Decision()
    }

    private var activeTicket: Long = 0L
    private var ticketStartedAtMs: Long = 0L
    private var lastActionAtMs: Long = 0L
    private var pairClicks: Int = 0
    private var switchClicks: Int = 0
    private var entryClicks: Int = 0
    private var scrolls: Int = 0

    @Synchronized
    fun reset() {
        activeTicket = 0L
        ticketStartedAtMs = 0L
        lastActionAtMs = 0L
        pairClicks = 0
        switchClicks = 0
        entryClicks = 0
        scrolls = 0
    }

    @Synchronized
    fun decide(ticket: Long, nodes: List<NavNode>, allowToggleMasterSwitch: Boolean = false): Decision {
        if (ticket <= 0L || nodes.isEmpty()) return Decision.None
        val now = nowMs()
        if (ticket != activeTicket) {
            activeTicket = ticket
            ticketStartedAtMs = now
            lastActionAtMs = 0L
            pairClicks = 0
            switchClicks = 0
            entryClicks = 0
            scrolls = 0
        }
        if ((now - ticketStartedAtMs) > MAX_NAV_BUDGET_MS) return Decision.None

        val visibleNodes = nodes.filter { it.visible }
        val texts = visibleNodes.flatMap { n ->
            buildList {
                if (n.text.isNotBlank()) add(n.text.trim())
                if (n.contentDescription.isNotBlank() && n.contentDescription.trim() != n.text.trim()) {
                    add(n.contentDescription.trim())
                }
            }
        }
        if (texts.isEmpty()) return Decision.None

        // 1. Pairing code dialog already on screen -> read only, zero clicks!
        if (looksLikePairingCodeDialog(texts)) {
            return Decision.ReadPairingCode
        }

        // 2. System "Allow wireless debugging on this network?" security dialog -> NEVER auto-click!
        // Yield immediately so we hide any floating overlay and let the user tap Allow smoothly.
        if (looksLikeNetworkConsentDialog(texts)) {
            return Decision.YieldForSecurityDialog
        }

        val inWirelessSubpage = looksLikeWirelessSubpage(texts)
        val inDevOptions = !inWirelessSubpage && looksLikeDeveloperOptions(texts)

        // 3. Inside Wireless Debugging subpage: click "Pair device with pairing code" if enabled.
        // Only toggle the master Wireless Debugging switch when explicitly authorized AND strictly
        // identified as the Wireless Debugging master switch (never an arbitrary unchecked switch).
        if (inWirelessSubpage) {
            val pairNode = visibleNodes.firstOrNull { n ->
                !n.isSwitchLike &&
                    n.enabled &&
                    n.hasClickableAncestor &&
                    n.clickableAncestorEnabled &&
                    PAIR_WITH_CODE_REGEX.containsMatchIn(n.label)
            }
            if (pairNode != null) {
                if (pairClicks >= MAX_PAIR_CLICKS) return Decision.None
                if (lastActionAtMs > 0L) {
                    val waitMs = CLICK_COOLDOWN_MS - (now - lastActionAtMs)
                    if (waitMs > 0L) return Decision.RetryAfter(waitMs)
                }
                pairClicks++
                lastActionAtMs = now
                return Decision.ClickPairWithCode(pairNode.id)
            }

            if (allowToggleMasterSwitch) {
                val switches = visibleNodes.filter { n ->
                    n.isSwitchLike && n.enabled && (n.clickable || n.hasClickableAncestor)
                }
                val matchingMasterSwitches = switches.filter { n ->
                    WIRELESS_MASTER_SWITCH_LABEL_REGEX.containsMatchIn(n.label) ||
                        WIRELESS_MASTER_SWITCH_LABEL_REGEX.containsMatchIn(n.rowContextLabel)
                }
                val masterSwitch = matchingMasterSwitches.singleOrNull()?.takeIf { !it.checked }
                if (masterSwitch != null) {
                    if (switchClicks >= MAX_SWITCH_CLICKS) return Decision.None
                    if (lastActionAtMs > 0L) {
                        val waitMs = CLICK_COOLDOWN_MS - (now - lastActionAtMs)
                        if (waitMs > 0L) return Decision.RetryAfter(waitMs)
                    }
                    switchClicks++
                    lastActionAtMs = now
                    return Decision.ClickWirelessSwitch(masterSwitch.id)
                }
            }
            return Decision.None
        }

        // 4. On Developer Options list: click the "Wireless debugging" row (label node, never a switch!).
        val wirelessEntry = visibleNodes.firstOrNull { n ->
            !n.isSwitchLike &&
                n.enabled &&
                n.hasClickableAncestor &&
                n.clickableAncestorEnabled &&
                WIRELESS_ENTRY_EXACT_REGEX.matches(n.label)
        }
        if (wirelessEntry != null && (inDevOptions || texts.any { DEV_LIST_CONTEXT_REGEX.containsMatchIn(it) })) {
            if (entryClicks >= MAX_ENTRY_CLICKS) return Decision.None
            if (lastActionAtMs > 0L) {
                val waitMs = CLICK_COOLDOWN_MS - (now - lastActionAtMs)
                if (waitMs > 0L) return Decision.RetryAfter(waitMs)
            }
            entryClicks++
            lastActionAtMs = now
            return Decision.ClickWirelessEntry(wirelessEntry.id)
        }

        // 5. On Developer Options list, "Wireless debugging" not visible yet -> bounded forward scroll.
        if (inDevOptions) {
            val scroller = visibleNodes.firstOrNull { it.scrollable && it.enabled }
            if (scroller != null) {
                if (scrolls >= MAX_SCROLLS) return Decision.None
                if (lastActionAtMs > 0L) {
                    val waitMs = SCROLL_COOLDOWN_MS - (now - lastActionAtMs)
                    if (waitMs > 0L) return Decision.RetryAfter(waitMs)
                }
                scrolls++
                lastActionAtMs = now
                return Decision.ScrollDevOptions(scroller.id)
            }
        }

        return Decision.None
    }

    internal fun looksLikePairingCodeDialog(texts: List<String>): Boolean {
        val hasHint = texts.any { PAIRING_DIALOG_HINT_REGEX.containsMatchIn(it) }
        if (!hasHint) return false
        return SolWirelessAdb.extractPairingScreen(texts).code != null
    }

    internal fun looksLikeNetworkConsentDialog(texts: List<String>): Boolean {
        val joined = texts.joinToString("\n")
        return NETWORK_CONSENT_REGEX.containsMatchIn(joined)
    }

    internal fun looksLikeWirelessSubpage(texts: List<String>): Boolean {
        return texts.any { WIRELESS_SUBPAGE_HINT_REGEX.containsMatchIn(it) }
    }

    internal fun looksLikeDeveloperOptions(texts: List<String>): Boolean {
        return texts.any { DEV_OPTIONS_HINT_REGEX.containsMatchIn(it) }
    }

    companion object {
        private const val MAX_NAV_BUDGET_MS = 65_000L
        private const val CLICK_COOLDOWN_MS = 1_300L
        private const val SCROLL_COOLDOWN_MS = 850L
        private const val MAX_PAIR_CLICKS = 2
        private const val MAX_SWITCH_CLICKS = 2
        private const val MAX_ENTRY_CLICKS = 2
        private const val MAX_SCROLLS = 8

        private val PAIRING_DIALOG_HINT_REGEX = Regex(
            "(?:Wi-?Fi\\s*配对码|Wi-?Fi\\s*配對碼|WLAN\\s*配对码|WLAN\\s*配對碼|配对码|配對碼|pairing\\s+code|pair\\s+with\\s+device)",
            RegexOption.IGNORE_CASE,
        )

        private val NETWORK_CONSENT_REGEX = Regex(
            "(?:允许在此网络上进行无线调试|允許在此網路上進行無線偵錯|是否允许在此网络上进行无线调试|在此网络上始终允许|在此網路上始終允許|始终允许通过此网络进行调试|Allow\\s+wireless\\s+debugging\\s+on\\s+this\\s+network|Always\\s+allow\\s+on\\s+this\\s+network)",
            RegexOption.IGNORE_CASE,
        )

        private val PAIR_WITH_CODE_REGEX = Regex(
            "(?:使用配对码配对设备|使用配對碼配對裝置|通过配对码配对|透過配對碼配對|Pair\\s+device\\s+with\\s+pairing\\s+code)",
            RegexOption.IGNORE_CASE,
        )

        private val WIRELESS_SUBPAGE_HINT_REGEX = Regex(
            "(?:使用配对码配对设备|使用配對碼配對裝置|使用二维码配对设备|使用\\s*QR\\s*碼配對裝置|使用无线调试|使用無線偵錯|已配对的设备|已配對的裝置|IP\\s*地址和端口|IP\\s*地址与端口|IP\\s*位址和連接埠|Pair\\s+device\\s+with\\s+pairing\\s+code|Pair\\s+device\\s+with\\s+QR\\s+code|Use\\s+wireless\\s+debugging|Paired\\s+devices|IP\\s+address\\s*&\\s*Port)",
            RegexOption.IGNORE_CASE,
        )

        private val WIRELESS_ENTRY_EXACT_REGEX = Regex(
            "^\\s*(?:无线调试|無線偵錯|Wireless\\s+debugging)\\s*$",
            RegexOption.IGNORE_CASE,
        )

        private val WIRELESS_MASTER_SWITCH_LABEL_REGEX = Regex(
            "(?:使用无线调试|使用無線偵錯|无线调试|無線偵錯|Use\\s+wireless\\s+debugging|Wireless\\s+debugging)",
            RegexOption.IGNORE_CASE,
        )

        private val DEV_OPTIONS_HINT_REGEX = Regex(
            "(?:开发者选项|開發人員選項|开发人员选项|Developer\\s+options|USB\\s*调试|USB\\s*偵錯|USB\\s+debugging|不锁定屏幕|Stay\\s+awake|撤销\\s*USB\\s*调试授权|Revoke\\s+USB\\s+debugging)",
            RegexOption.IGNORE_CASE,
        )

        private val DEV_LIST_CONTEXT_REGEX = Regex(
            "(?:调试|偵錯|Debugging|USB\\s*调试|USB\\s+debugging|开发者选项|開發人員選項|Developer\\s+options)",
            RegexOption.IGNORE_CASE,
        )
    }
}
