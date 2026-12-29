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

/** Optional lock-screen policy only. Activation always belongs to Android. */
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
                    context.getString(ai.sol.next.R.string.device_admin_desc),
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
