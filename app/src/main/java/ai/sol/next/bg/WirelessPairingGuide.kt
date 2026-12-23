/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

/** Presentation only. This type never receives pairing input or endpoint data. */
internal object WirelessPairingGuide {
    const val WINDOW_MS = 5L * 60_000L
    enum class ReplyAccess { REQUEST, APP_SETTINGS, CHANNEL_SETTINGS, AVAILABLE }
    enum class Entry { CONNECTED, BUSY, WAITING, RECONNECT, PAIR }

    // The TLS exporter is only needed when establishing a new pairing.
    fun canPair(sdk: Int) = sdk >= 31

    // A temporary helper failure is not evidence that Android revoked the pairing.
    fun entry(connected: Boolean, busy: Boolean, watching: Boolean, paired: Boolean) = when {
        connected -> Entry.CONNECTED
        busy -> Entry.BUSY
        watching -> Entry.WAITING
        paired -> Entry.RECONNECT
        else -> Entry.PAIR
    }

    fun replyAccess(granted: Boolean, appEnabled: Boolean, channelEnabled: Boolean) = when {
        !granted -> ReplyAccess.REQUEST
        !appEnabled -> ReplyAccess.APP_SETTINGS
        !channelEnabled -> ReplyAccess.CHANNEL_SETTINGS
        else -> ReplyAccess.AVAILABLE
    }

    /** Refreshing a notification must not display a new five-minute window. */
    fun remaining(deadline: Long, now: Long): Long = (deadline - now).coerceIn(0L, WINDOW_MS)

    enum class Message(val simplified: String, val traditional: String, val english: String) {
        NEEDS_ANDROID_12(
            "新建无线调试配对需要 Android 12 或更高版本。已有配对可重新连接，也可通过 USB 启动助手。",
            "建立新的無線偵錯配對需要 Android 12 或以上版本。已有配對可重新連線，也可透過 USB 啟動助手。",
            "New wireless debugging pairings require Android 12 or later. Reconnect an existing pairing or start the helper over USB.",
        ),
        HELPER_ONLINE("虚拟屏助手已连接。", "虛擬螢幕助手已連線。", "Virtual screen helper connected."),
        HELPER_OFFLINE(
            "虚拟屏助手已断开。可重新通过 USB 启动助手，或配对本机无线调试。",
            "虛擬螢幕助手已中斷連線。可重新透過 USB 啟動助手，或配對本機無線偵錯。",
            "The virtual screen helper disconnected. Restart it over USB or pair this device using Wireless debugging.",
        ),
        START(
            "选择系统配对并保持弹窗打开。codex go 会自动查找本机端口，授权后自动连接。",
            "選擇系統配對並保持視窗開啟。codex go 會自動尋找本機連接埠，授權後自動連線。",
            "Choose pairing in Settings and leave the dialog open. codex go finds the local port and connects automatically after authorization.",
        ),
        GUIDE(
            "在系统设置选择「使用配对码配对设备」，保持弹窗打开。codex go 会自动查找本机端口，授权后自动连接。若仍在等待，展开通知，点「输入配对码」回复 6 位码。",
            "在系統設定選擇「使用配對碼配對裝置」，保持視窗開啟。codex go 會自動尋找本機連接埠，授權後自動連線。若仍在等待，展開通知，點「輸入配對碼」回覆 6 位數字。",
            "Choose Pair device with pairing code in Settings. Leave the dialog open. codex go finds the local port and connects automatically after authorization. If still waiting, expand the notification and tap Enter code to reply with six digits.",
        ),
        CONNECTING(
            "已配对，正在连接虚拟屏助手…",
            "已配對，正在連線至虛擬螢幕助手…",
            "Paired. Connecting to the virtual screen helper…",
        ),
        PAIRED_OFFLINE(
            "已配对，虚拟屏助手暂未就绪。请确认 Wi-Fi 和无线调试已开启，再点「恢复连接」。",
            "已配對，虛擬螢幕助手尚未就緒。請確認已開啟 Wi-Fi 和無線偵錯，再點「恢復連線」。",
            "Paired. The virtual screen helper is offline. Check Wi-Fi and Wireless debugging, then tap Reconnect.",
        ),
        REVOKED(
            "无线调试授权已失效。请返回 codex go，点「配对」重新授权。",
            "無線偵錯授權已失效。請返回 codex go，點「配對」重新授權。",
            "Wireless debugging authorization expired. Return to codex go and tap Pair to authorize again.",
        ),
        RECONNECT("恢复连接", "恢復連線", "Reconnect"),
        CONNECTION_OPTIONS("连接选项", "連線選項", "Connection options"),
        MANUAL_CONNECT(
            "可在无线调试主页查看连接端口，或留空自动查找。只有授权失效后才需要重新配对。",
            "可在無線偵錯首頁查看連線連接埠，或留空自動尋找。只有授權失效後才需要重新配對。",
            "Enter the connection port from the Wireless debugging main page, or leave it blank for automatic discovery. Pair again if authorization expires.",
        ),
        TIME(
            "通知配对最多等待 5 分钟。弹窗关闭或配对码失效后，请重新配对并使用新码。",
            "通知配對最多等待 5 分鐘。視窗關閉或配對碼失效後，請重新配對並使用新碼。",
            "Notification pairing waits up to 5 minutes. If the dialog closes or the code expires, pair again with a new code.",
        ),
        NO_REPLY(
            "配对通知已关闭。如需备用输入，可开启通知或用分屏手动输入。",
            "配對通知已關閉。如需備用輸入，可開啟通知或以分割畫面手動輸入。",
            "Pairing notifications are off. For a backup, enable them or enter the code manually in split screen.",
        ),
        MANUAL(
            "手动配对",
            "手動配對",
            "Pair manually",
        ),
        SPLIT(
            "先分屏打开 codex go 和系统设置，再点「使用配对码配对设备」。保持弹窗打开，在本页输入 6 位码。端口可留空。",
            "先以分割畫面開啟 codex go 和「設定」，再於「無線偵錯」選擇使用配對碼配對裝置。保持視窗開啟，在本頁輸入 6 位數字。連接埠可留空。",
            "Open codex go and Settings in split screen first. Choose Pair device with pairing code in Wireless debugging. Leave that dialog open while entering the code here. Ports are optional.",
        ),
        NOTIFICATIONS(
            "开启配对通知",
            "開啟配對通知",
            "Enable pairing notifications",
        ),
        CHANNEL(
            "检查配对通知类别",
            "檢查配對通知類別",
            "Check pairing notification category",
        ),
        TITLE(
            "codex go · 无线调试配对",
            "codex go · 無線偵錯配對",
            "codex go · Wireless debugging",
        ),
        REPLY(
            "输入配对码",
            "輸入配對碼",
            "Enter code",
        ),
        HINT(
            "6 位配对码，可加空格和配对端口",
            "6 位配對碼，可加空格與配對連接埠",
            "Six digits, optionally a space and pairing port",
        ),
        WAITING(
            "点「使用配对码配对设备」并保持弹窗打开！看到 6 位数字后直接点下方「输入配对码」发送，切勿切走页面。",
            "點「使用配對碼配對裝置」並保持視窗開啟！看到 6 位數字後直接點下方「輸入配對碼」傳送，切勿離開頁面。",
            "Tap Pair device with pairing code and keep the dialog open! Tap Enter code below to send the 6 digits without leaving.",
        ),
        FOUND(
            "✓ 已找到本机配对端口！保持弹窗别关，点下方「输入配对码」填 6 位数字发送，配好立刻自动配齐全部权限。",
            "✓ 已找到本機配對連接埠！保持視窗勿關，點下方「輸入配對碼」填 6 位數字傳送，配好立刻自動配齊全部權限。",
            "Pairing port found! Keep the dialog open, tap Enter code below, and send the 6 digits — all permissions auto-configure next.",
        ),
        RETRY(
            "配对未完成：请确认 6 位配对码弹窗未关闭且数字无误，若已关闭请重新点「使用配对码配对设备」。",
            "配對未完成：請確認 6 位配對碼視窗未關閉且數字無誤，若已關閉請重新點「使用配對碼配對裝置」。",
            "Pairing incomplete. Make sure the 6-digit code dialog stayed open; reopen Pair device with pairing code to try again.",
        ),
        WORKING(
            "正在配对并启动后台引擎，请稍候 2 秒…",
            "正在配對並啟動背景引擎，請稍候 2 秒…",
            "Pairing and launching background engine, please wait 2 seconds…",
        ),
        DONE(
            "✓ 无线调试已连接，正在自动配齐全部权限！点此返回 codex go。",
            "✓ 無線偵錯已連線，正在自動配齊全部權限！點此返回 codex go。",
            "Wireless debugging connected! All permissions are auto-configuring — tap to return to codex go.",
        ),
        EXPIRED(
            "本次等待已结束。关闭旧弹窗，返回 codex go 重新配对并使用新码。",
            "本次等待已結束。請關閉舊視窗，返回 codex go 重新配對並使用新碼。",
            "Pairing timed out. Close the old dialog, return to codex go and pair again with a new code.",
        );

        fun text(language: String) = when (language) {
            "zh-TW" -> traditional
            "zh-CN" -> simplified
            else -> english
        }
    }
}
