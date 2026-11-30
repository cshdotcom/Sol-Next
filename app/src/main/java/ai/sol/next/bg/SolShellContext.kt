/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process

/**
 * Shell-attributed Android [Context] for `app_process` (`uid 2000` / `0`).
 * System services validate that the reported package name matches the caller UID,
 * so this wrapper reports `com.android.shell` with an explicit [AttributionSource].
 */
internal class SolShellContext private constructor(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE
    override fun getOpPackageName(): String = SHELL_PACKAGE
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build()
    override fun getApplicationContext(): Context = this

    companion object {
        const val SHELL_UID = 2000
        const val SHELL_PACKAGE = "com.android.shell"

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        fun create(): Context {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
                ?: runCatching { atClass.getMethod("systemMain").invoke(null) }.getOrNull()
                ?: buildManualActivityThread(atClass)
            val systemCtx = atClass.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            val shellCtx = SolShellContext(systemCtx)
            runCatching {
                val initAppField = atClass.getDeclaredField("mInitialApplication").apply { isAccessible = true }
                if (initAppField.get(thread) == null) {
                    val app = Instrumentation.newApplication(Application::class.java, shellCtx)
                    initAppField.set(thread, app)
                }
            }
            return shellCtx
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
        private fun buildManualActivityThread(atClass: Class<*>): Any {
            val thread = atClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            atClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            atClass.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    val ccClass = Class.forName("android.app.ConfigurationController")
                    val internalClass = Class.forName("android.app.ActivityThreadInternal")
                    val controller = ccClass.getDeclaredConstructor(internalClass)
                        .apply { isAccessible = true }
                        .newInstance(thread)
                    atClass.getDeclaredField("mConfigurationController").apply { isAccessible = true }
                        .set(thread, controller)
                }
            }
            runCatching {
                val bindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
                val data = bindDataClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                bindDataClass.getDeclaredField("appInfo").apply { isAccessible = true }
                    .set(data, ApplicationInfo().apply { packageName = SHELL_PACKAGE })
                atClass.getDeclaredField("mBoundApplication").apply { isAccessible = true }
                    .set(thread, data)
            }
            return thread
        }
    }
}
