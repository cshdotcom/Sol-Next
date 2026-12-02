/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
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
import androidx.annotation.RequiresApi

/**
 * Shell-attributed Android [Context] for `app_process` (`uid 2000` / `0`).
 * System services validate that the reported package name matches the caller UID,
 * so this wrapper reports `com.android.shell` (and on Android 12+ an explicit [AttributionSource]).
 */
internal open class SolShellContext protected constructor(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE
    override fun getOpPackageName(): String = SHELL_PACKAGE
    override fun getApplicationContext(): Context = this

    @RequiresApi(Build.VERSION_CODES.S)
    private class Api31SolShellContext(base: Context) : SolShellContext(base) {
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build()
    }

    companion object {
        const val SHELL_UID = 2000
        const val SHELL_PACKAGE = "com.android.shell"

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        fun create(): Context {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
                ?: runCatching { atClass.getMethod("systemMain").invoke(null) }.getOrNull()
                ?: runCatching { buildManualActivityThread(atClass) }.getOrNull()
            val systemCtx = thread?.let { t ->
                runCatching { atClass.getDeclaredMethod("getSystemContext").invoke(t) as? Context }.getOrNull()
            } ?: createFallbackSystemContext(atClass)
            val shellCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31SolShellContext(systemCtx)
            } else {
                SolShellContext(systemCtx)
            }
            if (thread != null) {
                runCatching {
                    val initAppField = atClass.getDeclaredField("mInitialApplication").apply { isAccessible = true }
                    if (initAppField.get(thread) == null) {
                        val app = Instrumentation.newApplication(Application::class.java, shellCtx)
                        initAppField.set(thread, app)
                    }
                }
            }
            return shellCtx
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
        private fun buildManualActivityThread(atClass: Class<*>): Any {
            val thread = atClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            // Android 17 hardens reflective writes to internal/static-final fields; guard every field write safely.
            runCatching {
                atClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            }
            runCatching {
                atClass.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
            }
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

        /**
         * Clean Android 17+ fallback when `ActivityThread` internals change or reflective field writes
         * are blocked in `app_process` (`uid=2000`): tries `ActivityThread.currentApplication()` and
         * `ContextImpl.createSystemContext(ActivityThread)` directly.
         */
        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun createFallbackSystemContext(atClass: Class<*>): Context {
            runCatching {
                val curApp = atClass.getMethod("currentApplication").invoke(null) as? Context
                if (curApp != null) return curApp
            }
            val rawThread = runCatching {
                atClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }.getOrNull()
            if (rawThread != null) {
                runCatching {
                    val ctxImplClass = Class.forName("android.app.ContextImpl")
                    val createSys = ctxImplClass.getDeclaredMethod("createSystemContext", atClass)
                        .apply { isAccessible = true }
                    val ctx = createSys.invoke(null, rawThread) as? Context
                    if (ctx != null) return ctx
                }
            }
            throw IllegalStateException("Unable to synthesize Android shell Context via ActivityThread/ContextImpl")
        }
    }
}
