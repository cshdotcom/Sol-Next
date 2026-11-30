/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.calls

import ai.sol.next.bg.SolBgHelperHub
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.telecom.TelecomManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages Sol Next's non-UI Telecom companion registration and `MANAGE_ONGOING_CALLS` app-op
 * via the authenticated `uid=2000` Shell helper — never changes the user's native dialer.
 */
internal class SolCallTelecomAccess(private val context: Context) {
    private val telecom get() = context.getSystemService(TelecomManager::class.java)
    private val journal = context.getSharedPreferences("sol_next_call_access", Context.MODE_PRIVATE)
    private val pkg = context.packageName.also { check(it.matches(Regex("[A-Za-z0-9_.]+"))) }
    private val user = Process.myUid() / 100_000
    private val boot get() = runCatching {
        Settings.Global.getString(context.contentResolver, Settings.Global.BOOT_COUNT)
    }.getOrNull()
    @Volatile private var currentBootPrepared = false

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= 31 && user == 0 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    fun hasPhonePermissions(): Boolean = listOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.ANSWER_PHONE_CALLS,
    ).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun ready(): Boolean {
        if (!supported || !hasPhonePermissions()) return false
        val preparedHere = currentBootPrepared || boot?.let { it == journal.getString(PREPARED, null) } == true
        return preparedHere && managePermission()
    }

    private fun managePermission(): Boolean = Build.VERSION.SDK_INT >= 31 &&
        runCatching { telecom?.hasManageOngoingCallsPermission() == true }.getOrDefault(false)

    fun prepare(helper: SolBgHelperHub): String? {
        if (!supported) return "电话伴侣模式需要 Android 12 及以上、主用户及运营商通话功能"
        if (!hasPhonePermissions()) return "请先在系统权限中允许 Sol Next 的电话权限"
        if (!helper.connected.value) return "尚未连接无线调试 Shell 助手，请点击「一键开启无线调试」完成配对"
        val original = readOp(helper) ?: return "无法读回电话管理权限状态"
        val systemDialer = runCatching { telecom?.defaultDialerPackage }.getOrNull()
            ?: return "无法读回系统默认拨号器"
        val restoreOp = journal.getString(PREVIOUS_OP, null)
        if (original != "allow") {
            if (restoreOp == null && !journal.edit().putString(PREVIOUS_OP, original).commit()) {
                return "无法保存电话权限还原信息"
            }
            val change = command(helper, "cmd appops set --user $user $pkg MANAGE_ONGOING_CALLS allow")
            val readBack = if (change == CallTelecomCommandOutcome.OK) readOp(helper) else null
            val failure = change.verificationFailure(readBack, readBack == "allow" && managePermission())
            if (failure != null) {
                rollback(helper)
                return failure
            }
        } else if (!managePermission()) {
            return "此系统不允许 Sol Next 管理运营商通话"
        }
        // ALWAYS register Sol Next as a non-UI Telecom Call Companion App even when MANAGE_ONGOING_CALLS
        // was already `allow` (e.g. after in-place APK update or device reboot — otherwise Telecom never binds SolInCallService!).
        if (!journal.edit().putBoolean(COMPANION, true).commit()) {
            rollback(helper)
            return "无法保存电话伴侣还原信息"
        }
        if (command(helper, "cmd telecom add-or-remove-call-companion-app $pkg 1") != CallTelecomCommandOutcome.OK) {
            rollback(helper)
            return "此系统未接受电话伴侣注册"
        }
        if (runCatching { telecom?.defaultDialerPackage }.getOrNull() != systemDialer) {
            rollback(helper)
            return "系统默认拨号器发生变化，已停止配置"
        }
        if (!journal.edit().putString(PREPARED, boot).commit()) {
            rollback(helper)
            return "无法保存电话伴侣配置"
        }
        currentBootPrepared = true
        return null
    }

    fun rollback(helper: SolBgHelperHub?): Boolean {
        currentBootPrepared = false
        val disabled = journal.edit().remove(PREPARED).commit()
        if (!journal.getBoolean(COMPANION, false) && !journal.contains(PREVIOUS_OP)) return disabled
        if (helper == null || !helper.connected.value) return false
        var restored = disabled
        if (journal.getBoolean(COMPANION, false)) {
            if (command(helper, "cmd telecom add-or-remove-call-companion-app $pkg 0") == CallTelecomCommandOutcome.OK) {
                if (!journal.edit().remove(COMPANION).commit()) restored = false
            } else {
                restored = false
            }
        }
        val original = journal.getString(PREVIOUS_OP, null)
        if (original != null) {
            val current = readOp(helper)
            val normalized = if (original == "errored") "deny" else original
            val reverted = current != null && (
                current != "allow" ||
                    (
                        command(helper, "cmd appops set --user $user $pkg MANAGE_ONGOING_CALLS $normalized") == CallTelecomCommandOutcome.OK &&
                            readOp(helper) == original
                        )
                )
            if (reverted) {
                if (!journal.edit().remove(PREVIOUS_OP).commit()) restored = false
            } else {
                restored = false
            }
        }
        return restored
    }

    private fun readOp(helper: SolBgHelperHub): String? {
        val (code, output) = helper.runShellCommand("cmd appops get --user $user $pkg MANAGE_ONGOING_CALLS") ?: return null
        if (code != 0) return null
        return SolCallPolicy.previousAppOpMode(output)
    }

    private fun command(helper: SolBgHelperHub, cmd: String): CallTelecomCommandOutcome {
        val (code, output) = helper.runShellCommand(cmd) ?: return CallTelecomCommandOutcome.FAILED
        return CallTelecomCommandOutcome.classify(code, output)
    }

    private companion object {
        const val PREPARED = "prepared_boot"
        const val PREVIOUS_OP = "previous_call_op"
        const val COMPANION = "owns_companion"
    }
}

internal enum class CallTelecomCommandOutcome {
    OK,
    FAILED,
    SHELL_APP_OPS_DENIED;

    val appOpsFailureMessage: String
        get() = when (this) {
            SHELL_APP_OPS_DENIED -> "系统限制 ADB 修改通话管理权限（缺少 MANAGE_APP_OPS_MODES），无法启用电话伴侣"
            else -> "系统未授予管理通话权限"
        }

    fun verificationFailure(readBack: String?, telecomGranted: Boolean): String? = when {
        this != OK -> appOpsFailureMessage
        readBack in setOf("default", "ignore", "deny", "errored", "foreground") ->
            "已尝试授权，但系统读回的通话管理权限仍为 $readBack，无法启用电话伴侣"
        readBack != "allow" -> "授权命令已执行，但无法读回通话管理权限状态，请重试"
        !telecomGranted -> "通话管理权限已读回 allow，但系统通话服务仍未授权，无法启用电话伴侣"
        else -> null
    }

    companion object {
        private val shellAppOpsDenied = Regex(
            """(?im)^\h*(?:java\.lang\.)?SecurityException:\h*uid\h+2000\h+does not have\h+android\.permission\.MANAGE_APP_OPS_MODES\b""",
        )
        private val commandError = Regex(
            """(?im)^\s*(unknown command|error[: ]|command\[.*]\s*:\s*error|exception|permission denial|securityexception)""",
        )

        fun classify(exitCode: Int, output: String): CallTelecomCommandOutcome = when {
            shellAppOpsDenied.containsMatchIn(output) -> SHELL_APP_OPS_DENIED
            exitCode != 0 || commandError.containsMatchIn(output) -> FAILED
            else -> OK
        }
    }
}

internal class TelecomMuteLease private constructor(private val originalMuted: Boolean) {
    enum class Release {
        PRESERVE, VERIFY_OVERRIDE, REQUEST_UNMUTE, VERIFY_UNMUTED;

        fun confirmed(sameCall: Boolean, telecomMuted: Boolean?, hardwareMuted: Boolean?): Boolean = when (this) {
            PRESERVE, VERIFY_OVERRIDE -> !sameCall || telecomMuted != null && telecomMuted == hardwareMuted
            REQUEST_UNMUTE, VERIFY_UNMUTED -> hardwareMuted == false && (!sameCall || telecomMuted == false)
        }
    }

    val needsMuteRequest: Boolean get() = !originalMuted
    private var muteRequested = false
    private var telecomAcknowledged = originalMuted
    private var relinquished = false
    private var releasing = false

    fun markMuteRequested() {
        check(needsMuteRequest && !muteRequested && !releasing)
        muteRequested = true
    }

    fun observeTelecomMute(muted: Boolean): Boolean {
        if (releasing || relinquished) return false
        if (muted) {
            telecomAcknowledged = true
        } else if (telecomAcknowledged) {
            relinquished = true
            return true
        }
        return false
    }

    fun isConfirmed(telecomMuted: Boolean?, hardwareMuted: Boolean?): Boolean =
        !releasing && !relinquished && telecomAcknowledged && telecomMuted == true && hardwareMuted == true

    fun beginRelease(sameCall: Boolean): Release {
        val alreadyReleasing = releasing
        releasing = true
        return when {
            relinquished -> Release.VERIFY_OVERRIDE
            !muteRequested -> Release.PRESERVE
            sameCall && !alreadyReleasing -> Release.REQUEST_UNMUTE
            else -> Release.VERIFY_UNMUTED
        }
    }

    companion object {
        fun fromBaseline(telecomMuted: Boolean?, hardwareMuted: Boolean?): TelecomMuteLease? =
            telecomMuted?.takeIf { it == hardwareMuted }?.let(::TelecomMuteLease)
    }
}

internal class TelecomMuteState(private val dedicatedMuteCallback: Boolean) {
    enum class Source { LEGACY_AUDIO, MUTE_CALLBACK }
    enum class Update { CHANGED, DUPLICATE, IGNORED_LEGACY }

    var value: Boolean? = null
        private set

    fun update(source: Source, muted: Boolean): Update {
        if (dedicatedMuteCallback && source == Source.LEGACY_AUDIO && value != null) return Update.IGNORED_LEGACY
        if (value == muted) return Update.DUPLICATE
        value = muted
        return Update.CHANGED
    }

    fun reset() {
        value = null
    }
}

internal data class TelecomMuteBaseline(
    val cellularModeReady: Boolean,
    val telecomMuted: Boolean?,
    val hardwareMuted: Boolean?,
    val observationRevision: Long,
)

internal suspend fun awaitTelecomMuteBaseline(
    isCurrent: () -> Boolean,
    nowMs: () -> Long,
    sample: () -> TelecomMuteBaseline,
): TelecomMuteLease {
    var stableSince: Long? = null
    var previous: TelecomMuteBaseline? = null
    var observedMutedBaseline = false
    return withTimeoutOrNull(2_500L) {
        while (true) {
            if (!isCurrent()) throw CallMediaFailure("通话身份或音频助手已变化，AI 未接入音频")
            val state = sample()
            if (observedMutedBaseline && (state.telecomMuted == false || state.hardwareMuted == false)) {
                throw CallMediaFailure("接管前通话静音已解除，AI 未接入音频")
            }
            if (state.telecomMuted == true && state.hardwareMuted == true) observedMutedBaseline = true
            val baseline = TelecomMuteLease.fromBaseline(state.telecomMuted, state.hardwareMuted)
            if (!state.cellularModeReady || baseline == null) {
                stableSince = null
                previous = null
            } else {
                val now = nowMs()
                if (previous != state || stableSince == null) stableSince = now
                previous = state
                if (now - (stableSince ?: now) >= 250L) return@withTimeoutOrNull baseline
            }
            delay(25L)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    } ?: throw CallMediaFailure("Android 通话音频或原有静音状态未稳定，AI 未接入音频")
}

internal fun shellAudioStopDiagnostic(reason: String?): String? = when (val code = reason?.trim()) {
    "Handset microphone was unmuted." -> "设备麦克风静音已解除，AI 已交还通话"
    "Cellular audio mode ended.", "Cellular audio ended." -> "运营商通话音频模式已结束，电话由系统处理"
    "Downlink consumer stopped draining audio." -> "运营商下行音频传输阻塞，电话由系统处理"
    "Android silenced the cellular audio capture." -> "安卓停止向 AI 提供通话声音，已交还系统"
    "Uplink playback stopped accepting audio." -> "运营商上行音频播放无进展，电话由系统处理"
    "Helper released.", "Call audio owner died." -> "内置助手已释放电话音频，电话由系统处理"
    else -> when {
        code == null -> null
        code.startsWith("Downlink read failed (") -> "设备无法读取运营商下行音频，电话由系统处理"
        code.startsWith("Uplink write failed (") -> "设备无法写入运营商上行音频，电话由系统处理"
        code.startsWith("Uplink flush failed:") -> "设备无法清空运营商上行音频，电话由系统处理"
        code.startsWith("Uplink did not route to the telephony device (") ||
            code.startsWith("Uplink unexpectedly routed to device type ") -> "设备上行未路由至运营商通话，电话由系统处理"
        code.startsWith("Downlink unexpectedly routed to device type ") -> "设备下行未路由至运营商通话，电话由系统处理"
        else -> null
    }
}
