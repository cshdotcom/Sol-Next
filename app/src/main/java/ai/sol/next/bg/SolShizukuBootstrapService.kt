/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import androidx.annotation.Keep
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Lightweight Shizuku UserService running inside Shizuku's `uid=2000` (or `uid=0`) process.
 * Its sole purpose is launching Sol Next's signed, nonce-authenticated `SolBgHelperMain`
 * (`usb-start.sh`) with zero manual Wireless Debugging pairing when the user authorizes Shizuku.
 */
@Keep
class SolShizukuBootstrapService() : ISolShizukuBootstrap.Stub() {
    override fun runCommand(command: String?): Int {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) return -1
        return try {
            val proc = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(15L, TimeUnit.SECONDS)
            if (finished) proc.exitValue() else {
                proc.destroyForcibly()
                124
            }
        } catch (_: Throwable) {
            -1
        }
    }

    override fun destroy() {
        exitProcess(0)
    }
}
