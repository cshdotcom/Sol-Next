// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import ai.sol.next.bg.VirtualAudioGuard.*
import ai.sol.next.bg.VirtualAudioGuard.Target

/**
 * Runs in the already paired display helper. Only its owned display's real foreground package
 * can be acquired. No system volume, audio device, recording, or audio-focus request is used.
 */
internal class SolShellVirtualAudio(
    private val context: Context,
    private val ownerUid: Int,
    private val owns: (Int) -> Boolean,
    private val tasks: (Int) -> List<Task>,
    private val command: (Array<String>) -> Pair<Int, String>,
) : Operations {
    data class Task(val pkg: String, val base: String, val activity: String, val user: Int)
    private val guard = VirtualAudioGuard(this)
    private val user = ownerUid / 100_000
    private val moving = mutableSetOf<Int>()
    private val watchdog by lazy {
        Executors.newSingleThreadScheduledExecutor { work ->
            Thread(work, "virtual-audio-recovery").apply { isDaemon = true }
        }
    }
    private var watching = false

    /** A cancelled or hung app observer must not leave a package muted indefinitely. */
    @Synchronized
    private fun watchIfNeeded() {
        if (watching || !guard.needsWatch()) return
        watching = true
        watchdog.schedule({
            synchronized(this) {
                watching = false
                guard.retryPending()
                guard.expire(SystemClock.elapsedRealtime())
                watchIfNeeded()
            }
        }, 6L, TimeUnit.SECONDS)
    }

    @Synchronized fun remove(display: Int): Boolean = guard.forget(display)
    @Synchronized fun clear() = guard.clear()
    @Synchronized fun transfer(from: Int, to: Int) = guard.transfer(from, to)

    /** Prevent an in-flight observer from re-applying the lease during the move. */
    @Synchronized fun beforeMove(display: Int): Boolean {
        if (!moving.add(display)) return false
        if (guard.forget(display)) return true
        moving.remove(display)
        return false
    }
    @Synchronized fun afterMove(display: Int) { moving.remove(display) }

    @Synchronized
    fun execute(request: String): String {
        val now = SystemClock.elapsedRealtime()
        val reply = if (request == "drain") Reply(State.IDLE)
        else if (request.startsWith("recover:")) {
            val lease = Lease.parse(request.removePrefix("recover:")) ?: return "ERR:1:bad_audio_record"
            if (guard.recover(lease)) Reply(State.IDLE) else Reply(State.FAILED)
        } else {
            val fields = request.split(':', limit = 5)
            if (fields.size != 5) return "ERR:1:bad_audio_request"
            val id = fields[0].toIntOrNull() ?: return "ERR:1:bad_display"
            val action = Action.entries.firstOrNull { it.name == fields[1] } ?: return "ERR:1:bad_action"
            if (!owns(id) || id in moving) return "ERR:1:display_changed"
            val commit = fields[4].takeIf { it.isNotBlank() }?.let {
                Lease.parse(it) ?: return "ERR:1:bad_audio_record"
            }
            val candidate = candidate(id, fields[3])
            if (candidate != null && (fields[2].isNotEmpty() && candidate.target.pkg != fields[2] ||
                    commit != null && commit.target != candidate.target)) {
                // A stale tap or delayed commit must never apply to a replacement app.
                Reply(State.PROTECTED)
            } else guard.sync(id, candidate, action, now, commit)
        }
        watchIfNeeded()
        return "OK:audio2:${reply.state}:${reply.lease?.record.orEmpty()}|" +
            guard.drainReleased().joinToString(",") { it.record }
    }

    override fun safe(display: Int, target: Target) =
        owns(display) && display !in moving && candidate(display, "")?.target == target

    @Suppress("DEPRECATION")
    private fun candidate(display: Int, dynamicGame: String): Candidate? = runCatching {
        val top = tasks(display).firstOrNull() ?: return null
        if (top.user != user || top.pkg.isBlank()) return null
        val pm = context.packageManager
        val info = pm.getPackageInfo(top.pkg, PackageManager.GET_PERMISSIONS)
        val app = info.applicationInfo ?: return null
        val target = Target(top.pkg, app.uid)
        val phone = tasks(0)
        if (phone.firstOrNull()?.pkg.isNullOrBlank()) return null
        // Include split screen, PiP, recently backgrounded players and shared identities.
        val phonePackages = phone.flatMapTo(mutableSetOf()) { listOf(it.pkg, it.base) }
        val protected = app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
            app.category == ApplicationInfo.CATEGORY_AUDIO ||
            info.requestedPermissions.orEmpty().any { it in callPermissions } ||
            top.pkg.lowercase() in callPackages
        if (!VirtualAudioGuard.eligible(
                target, ownerUid, phonePackages, pm.getPackagesForUid(app.uid)?.toList(),
                context.getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_NORMAL,
                protected,
            )) return null
        Candidate(target, dynamicGame == top.pkg || SolGameRuntimeClassifier.isGameActivityClass(top.activity) ||
            SolGameRuntimeClassifier.isStaticGamePackage(context, top.pkg))
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun current(target: Target): Boolean =
        target.uid / 100_000 == user && target.uid != ownerUid && target.uid % 100_000 in 10_000..19_999 &&
            context.packageManager.getApplicationInfo(target.pkg, 0).uid == target.uid &&
            context.packageManager.getPackagesForUid(target.uid)?.singleOrNull() == target.pkg

    override fun read(target: Target, op: Op): String? = try {
        if (!current(target)) "gone" else {
            val (code, out) = command(arrayOf("cmd", "appops", "get", "--user", "$user", target.pkg, op.name))
            if (code == 0) VirtualAudioGuard.parseMode(out, op) else null
        }
    } catch (_: PackageManager.NameNotFoundException) { "gone" }
      catch (_: Exception) { null }

    override fun write(target: Target, op: Op, mode: String): Boolean = runCatching {
        current(target) && (mode == "allow" || mode == "ignore" || (op == Op.TAKE_AUDIO_FOCUS && mode == "foreground")) &&
            command(arrayOf("cmd", "appops", "set", "--user", "$user", target.pkg, op.name, mode)).first == 0
    }.getOrDefault(false)

    private companion object {
        val callPermissions = setOf("android.permission.ANSWER_PHONE_CALLS", "android.permission.MANAGE_OWN_CALLS",
            "android.permission.MODIFY_PHONE_STATE", "android.permission.CALL_PRIVILEGED")
        val callPackages = setOf("com.tencent.mm", "com.tencent.mobileqq", "com.whatsapp",
            "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms",
            "com.google.android.apps.tachyon", "com.facebook.orca", "us.zoom.videomeetings",
            "com.microsoft.teams", "com.alibaba.android.rimet", "com.tencent.wework")
    }
}
