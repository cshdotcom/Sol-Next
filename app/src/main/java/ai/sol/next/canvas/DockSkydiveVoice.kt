// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bg.MobileScreenOwner
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.idleForNewTask
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.skydive.CodexVoiceHandoffs
import ai.sol.next.skydive.SkydiveVoicePhase
import ai.sol.next.skydive.SolOfficialSkydiveService as Official
import ai.sol.next.skydive.SolOpenAiPkceLogin
import ai.sol.next.skydive.SolUniversalSkydiveService as Universal
import ai.sol.next.superapp.managedVoice
import android.app.KeyguardManager
import android.app.Service
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** No transcript, screenshot, credential or task body belongs to the overlay. */
internal data class DockSkydiveState(
    val active: Boolean = false,
    val muted: Boolean = false,
    val statusText: String = "",
    val target: DockScreen? = null,
    val speaking: Boolean = false,
    val listening: Boolean = false,
    val error: String? = null,
)

internal fun DockScreen.acceptsVoice(slot: SlotView): Boolean =
    matches(slot) && revision == slot.controlEpoch && !manual && !slot.humanTakeover &&
        !shielded && !slot.isSecureProtected && !waiting && !slot.waitingForConfirmation &&
        active == slot.taskActive && if (active) slot.status == "running" else slot.idleForNewTask()

/**
 * One main-thread owner from the user gesture until the foreground service ends.
 * The unpersisted ticket prevents an old Android start intent, mute or hang-up
 * from affecting a newer call. No automatic resume after process death.
 */
internal class DockSkydiveVoice(private val app: SolNextApp) {
    private val changes = MutableStateFlow(DockSkydiveState())
    val state: StateFlow<DockSkydiveState> = changes.asStateFlow()
    private val power = app.getSystemService(PowerManager::class.java)
    private val keys = app.getSystemService(KeyguardManager::class.java)
    private var closed = false
    private val pool get() = app.vscreenPool
    private fun account() = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
    private fun permitted() = power?.isInteractive == true && keys?.isKeyguardLocked == false &&
        app.settings.floatingCapsule.value && SolPermissionBootstrap.hasOverlayPermission(app) &&
        SolPermissionBootstrap.hasMicrophonePermission(app) && app.bgHelper.connected.value

    companion object {
        const val EXTRA = "ai.sol.next.dock.VOICE_TICKET"
        @Volatile private var current: Call? = null

        /** Invoked on the service main thread before either service opens a mic. */
        fun attach(service: Service, id: String?, slot: String?): Boolean {
            val call = current
            if (id == null) return call == null && !MobileLiveTalk.busy() && activeMic == null
            if (call == null || call.id != id || slot == null || call.slot?.id != slot ||
                call.service != null || !call.directValid() || MobileLiveTalk.busy() || activeMic != null ||
                Official.state.value.canStop || Universal.state.value.active) return false
            call.service = service
            return true
        }

        fun bound(service: Service, id: String): Boolean =
            current?.let { it.id == id && it.service === service && it.directValid() } == true

        fun enqueue(service: Service, id: String, text: String): Boolean {
            val call = current ?: return false
            return bound(service, id) && CodexVoiceHandoffs.enqueueAt(call.destination, text)
        }

        fun released(service: Service, error: String?) {
            current?.takeIf { it.service === service }?.finish(error, stopService = false)
        }

        fun reserved() = current != null
        fun initialMute(id: String): Boolean = current?.takeIf { it.id == id }?.requestedMute() ?: true
    }

    private var own: Call? = null
    fun start(target: DockScreen?): Boolean {
        if (closed || own != null) return false
        fun fail(text: String): Boolean {
            changes.value = DockSkydiveState(statusText = text, error = text)
            return false
        }
        if (current != null || Official.state.value.canStop || Universal.state.value.active ||
            MobileLiveTalk.busy() || activeMic != null || app.liveVoice.state.value.active)
            return fail("请先结束另一段语音")
        if (!app.bgHelper.connected.value) return fail("请先连接无线调试")
        if (!permitted()) return fail("请解锁并检查麦克风和悬浮窗权限")
        val owner = account() ?: return fail("请先登录")
        val destination = CodexVoiceHandoffs.destination(owner) ?: return fail("对话已变化，请重新选择")
        val expected = target?.let { selected ->
            pool.snapshot.value.slots.singleOrNull(selected::acceptsVoice)
                ?: return fail("任务或屏幕已变化，请重新选择")
        }
        val call = Call(destination, expected)
        own = call
        current = call
        changes.value = DockSkydiveState(active = true, target = target, statusText = "正在连接 Skydive…")
        call.begin()
        return own === call
    }

    fun mute(muted: Boolean) { own?.mute(muted) }
    fun stop() { own?.finish(null) }
    fun close() { closed = true; stop() }

    private inner class Call(val destination: CodexVoiceHandoffs.Destination, private val initial: SlotView?) {
        val id = UUID.randomUUID().toString()
        private val thread = app.conversations.activeThreadId.value
        private val policy = MobileVoicePolicy(app)
        private val named = destination.path?.let(::mobileShareThread)
        private val owner = MobileScreenOwner(destination.owner, named ?: "dock-$id")
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val started = SystemClock.elapsedRealtime()
        private val worker = initial?.taskActive == true
        private var task: MobileTaskVoice? = null
        @Volatile var service: Service? = null
        @Volatile var slot: SlotView? = null
        private var launched = false

        private fun valid() = current === this && account() == destination.owner &&
            CodexVoiceHandoffs.destination(destination.owner) == destination &&
            app.conversations.activeThreadId.value == thread && policy.current() && permitted() &&
            !app.liveVoice.state.value.active

        fun directValid() = valid() && !worker && slot?.let { pool.ownsDockVoice(it, owner, this) } == true
        fun requestedMute() = state.value.muted

        fun begin() {
            scope.launch {
                try {
                    if (worker) startTask(checkNotNull(initial)) else startDirect()
                    while (isActive && current === this@Call) {
                        if (!valid() || !worker && !directValid()) return@launch finish("账号、对话或虚拟屏已变化，已结束语音")
                        if (worker) {
                            if (task?.currentForDock() != true) return@launch finish("任务已变化，已结束语音")
                        } else {
                            if (service == null && SystemClock.elapsedRealtime() - started > 15_000L)
                                return@launch finish("录音服务未就绪，请返回应用后重试")
                            val selected=slot ?: return@launch finish("虚拟屏已关闭")
                            val latest=pool.snapshot.value.slots.singleOrNull { it.id==selected.id }
                            if(latest!=null && latest.previewEpoch!=selected.previewEpoch && directValid() &&
                                latest.displayId==selected.displayId && latest.controlEpoch==selected.controlEpoch &&
                                !latest.isSecureProtected && !latest.waitingForConfirmation) {
                                slot=latest
                                changes.value=state.value.copy(target=dockScreens(listOf(latest)).singleOrNull())
                            }
                            refresh()
                        }
                        delay(180)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { finish("无法开启 Skydive，请返回应用并检查权限") }
            }
        }

        private suspend fun startDirect() {
            val official = withContext(Dispatchers.IO) { SolOpenAiPkceLogin.hasOfficialChatGptAuth(app) }
            if (!valid()) return finish("对话已变化，请重新选择")
            val selected = withContext(Dispatchers.IO) {
                val display = pool.reserveDockVoice(initial, owner, this@Call)
                // A display creation can finish after the window was dismissed.
                if (current !== this@Call) pool.releaseDockVoice(owner, this@Call, named == null)
                display
            } ?: return finish("此屏正在使用或无法连接，请重新选择")
            slot = selected
            if (!directValid() || activeMic != null || MobileLiveTalk.busy() ||
                Official.state.value.canStop || Universal.state.value.active) return finish("任务或语音状态已变化，请重试")
            changes.value = state.value.copy(target = dockScreens(listOf(selected)).single())
            launched = true
            if (official) Official.startOnVirtualScreen(app, slotId = selected.id, muted = state.value.muted, dockId = id)
            else Universal.startOnVirtualScreen(app, slotId = selected.id, muted = state.value.muted, dockId = id)
        }

        private suspend fun startTask(selected: SlotView) {
            val profile = app.ccSwitch.explicitModuleProfile("voice")
            val prefs = app.realtimeVoicePrefs.state.value
            val phoneApproved = !policy.localOnly && app.getSharedPreferences("mobile_voice", Context.MODE_PRIVATE)
                .getBoolean("phone_asr_v2_" + ai.sol.next.settings.SolSettingsStore.modelReviewId(
                    app.auth.account.value?.uid.orEmpty()), false)
            val relay = if (app.managedVoice("transcription") == null &&
                offerSponsoredSpeech(prefs, app.ccSwitch.state.value, profile)) SponsoredSpeech(app).takeIf { it.available() }
                else null
            if (!valid() || !MobileVoiceRules.sameTurn(pool.snapshot.value.slots.firstOrNull { it.id == selected.id }
                    ?: return finish("虚拟屏已关闭"), selected)) return finish("任务已变化，请重新选择")
            val voice = MobileTaskVoice(app, selected, profile,
                feedback = { text ->
                    if (current === this && !state.value.muted) changes.value = state.value.copy(
                        statusText = text.take(100), listening = true)
                },
                ended = { reason -> finish(reason.takeUnless { it.isBlank() || it.startsWith("已结束") || it.startsWith("已发送停止") }) },
                overlayValid = ::valid, phoneApproved = phoneApproved, sponsored = relay,
                onSpeaking = { if (current === this) changes.value = state.value.copy(speaking = it) },
                onTarget = { if (current === this) changes.value = state.value.copy(target = dockScreens(listOf(it)).singleOrNull()) },
            )
            task = voice
            voice.start(state.value.muted)
        }

        private fun refresh() {
            val now = state.value
            val next = when (val active = service) {
                is Official -> {
                    val s = Official.state.value
                    if (Official.active !== active || !s.active) return
                    now.copy(muted = s.muted, statusText = s.statusText, listening = !s.muted && s.connected)
                }
                is Universal -> {
                    val s = Universal.state.value
                    if (Universal.active !== active || !s.active) return
                    now.copy(muted = s.muted, statusText = s.statusText, speaking = s.voicePhase == SkydiveVoicePhase.SPEAKING_AI,
                        listening = !s.muted && s.voicePhase in listOf(SkydiveVoicePhase.LISTENING,
                            SkydiveVoicePhase.SPEAKING_USER, SkydiveVoicePhase.CONTINUING))
                }
                else -> return
            }
            if (current === this) changes.value = next
        }

        fun mute(value: Boolean) {
            if (!valid()) return finish("已结束语音")
            changes.value = state.value.copy(muted = value, listening = false, speaking = false,
                statusText = if (value) "已静音" else "正在恢复语音…")
            task?.mute(value)
            when (val active = service) {
                is Official -> active.setMicrophoneMuted(value)
                is Universal -> active.setMicrophoneMuted(value)
            }
        }

        fun finish(error: String?, stopService: Boolean = true) {
            if (current !== this) return
            current = null
            own = null
            scope.cancel()
            task?.close()
            task = null
            if (stopService && launched) when (val active = service) {
                is Official -> active.end(allowUniversalFallback = false)
                is Universal -> active.end()
            }
            if (!worker) pool.releaseDockVoice(owner, this, named == null)
            changes.value = DockSkydiveState(statusText = error ?: "已结束语音", error = error)
        }
    }
}
