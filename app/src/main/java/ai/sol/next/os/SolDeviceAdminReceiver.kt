/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Android System Device Administrator receiver for Sol Next.
 *
 * Explicitly scoped to safe, non-destructive system management capabilities (`force-lock` only,
 * zero wipe/reset permissions) so Sol Next gains:
 *  - Instant 0-ADB hardware screen lock (`DevicePolicyManager.lockNow()`)
 *  - Elevated Android/OEM background process priority & reduced aggressive task killing
 *  - Transparent system-management elevation verifiable in Android Settings -> Device admin apps
 */
class SolDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(TAG, "Sol Next Device Administrator enabled")
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        "关闭设备管理器后，Sol Next 将失去一键原生锁屏与部分系统级防杀保活能力，但仍可正常使用基础功能。"

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Log.i(TAG, "Sol Next Device Administrator disabled")
    }

    companion object {
        private const val TAG = "SolDeviceAdmin"

        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, SolDeviceAdminReceiver::class.java)

        fun isActive(context: Context): Boolean = runCatching {
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            dpm?.isAdminActive(componentName(context)) == true
        }.getOrDefault(false)

        fun buildActivationIntent(context: Context): Intent =
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName(context))
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "授予 Sol Next 系统设备管理权限，用于强化底层锁屏控制、后台任务防杀保活与全自动执行稳定性（绝不包含清除数据或重置密码策略）。",
                )
            }

        fun tryLockScreenNow(context: Context): Boolean = runCatching {
            val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
            val cn = componentName(context)
            if (!dpm.isAdminActive(cn)) return false
            dpm.lockNow()
            true
        }.getOrDefault(false)
    }
}
