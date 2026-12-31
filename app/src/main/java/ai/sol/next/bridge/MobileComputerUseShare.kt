// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import ai.sol.next.SolNextApp
import ai.sol.next.bg.ComputerUseObservation
import ai.sol.next.bg.SharedScreen
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.matchesTarget
import ai.sol.next.os.SolOsAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/** Owns one revocable MCP computer-use handoff on an existing virtual-screen slot. */
internal class MobileComputerUseShare(private val app: SolNextApp) {
    class State(
        val owner: String,
        val threadId: String,
        val slot: SlotView,
        val nativeOnly: Boolean = false,
        val feed: ai.sol.next.bg.SharedFrameStream? = null,
        val liveReactions: Boolean = false,
        val liveImages: Boolean = false,
        val liveRoute: SelectedBuilderRoute? = null,
        val continuous: Boolean = false,
        val mirror: Boolean = false,
        val trail: LiveReactionTrail = LiveReactionTrail(),
        // The recipient is pinned even for an MCP-only or native-only lease
        // where the passive monitor (and therefore liveRoute) is absent.
        val recipient: SelectedBuilderRoute? = liveRoute,
        val connectionCurrent: () -> Boolean,
    ) {
        var reactionJob: Job? = null
        @Volatile var push: CliScreenPush? = null
        // Only one consumer of observation IDs. Passive reads cannot remember(),
        // publish handles or enter runActions. They share the capture lock for
        // individual frames, never the duration of a gesture, script or watch.
        val callMutex = Mutex()
        private val screenReadMutex = Mutex()

        suspend fun <T : Any> readFrame(current: () -> Boolean, capture: suspend () -> T?): T? =
            screenReadMutex.withLock {
                if (!current() || !connectionCurrent()) return@withLock null
                capture()?.takeIf { current() && connectionCurrent() }
            }

        // This is evidence for the current chat, never an action receipt.
        fun publishChange(visible: List<String>, change: CliScreenPush.Change, current: () -> Boolean): Boolean {
            if (!liveReactions || !current() || !connectionCurrent()) return false
            trail.screen(visible, change.seq, change.labels, change.jpeg)
            if (!current() || !connectionCurrent()) return false
            push?.offer(change)
            return true
        }

        val engine = MutableStateFlow(if (nativeOnly) "Responses" else "")
        val interpreter = java.util.concurrent.atomic.AtomicReference<AndroidCuaSession?>()
        fun resetInterpreter() { interpreter.getAndSet(null)?.close() }

        fun belongsTo(account: String, thread: String?): Boolean =
            owner == account && threadId == thread

        fun acceptsRoute(selected: SelectedBuilderRoute?, primary: Boolean): Boolean =
            primary && recipient != null && selected != null &&
                recipient.candidate.profileId == selected.candidate.profileId &&
                recipient.routeSnapshot == selected.routeSnapshot

        fun mayYieldRead(account: String, thread: String, requested: String, route: SelectedBuilderRoute?,
                         shown: Preview?, live: SlotView?): Boolean =
            !mirror && !nativeOnly && slot.humanTakeover && belongsTo(account, thread) &&
                validThreadId(thread) && acceptsRoute(route, true) && retainsSlot(live) &&
                shown == Preview(account, thread, slot.id, slot.displayId, slot.previewEpoch, slot.appPkg) &&
                (requested.isBlank() || requested.trim().equals(slot.id, true) ||
                    requested.trim().toIntOrNull() == slot.index)

        fun retainsSlot(live: SlotView?): Boolean = live != null && live.matchesTarget(slot) &&
            live.appPkg == slot.appPkg && live.backendMode == "shell_vd" &&
            live.inputWidth == slot.inputWidth && live.inputHeight == slot.inputHeight &&
            live.frameWidth == slot.frameWidth && live.frameHeight == slot.frameHeight &&
            live.contentReady && !live.isSecureProtected && !live.taskActive && !live.waitingForConfirmation
    }
    data class NativeComputerResult(val imageDataUrl: String?)

    private val pool get() = app.vscreenPool
    private val lock = Any()
    private val shareScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    private var releasing: State? = null
    val pushPipe = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.channels.Channel<String>?>()
    fun pushFeedback(line: String) {
        val (kind, nonce) = line.removePrefix("SOL_SCREEN_").split(" ", limit = 2)
            .takeIf { it.size == 2 && it.first() in setOf("ACK", "DONE", "ABORT") } ?: return
        _state.value?.push?.feedback(kind, nonce)
    }

    fun follow(owner: String, thread: String, turn: String, focus: String, once: Boolean,
               current: () -> Boolean): JsonObject {
        val session = _state.value
        if (session == null || !session.belongsTo(owner, thread) || !session.liveReactions ||
            session.liveRoute?.let { LiveConsent(it).matches(liveRoute()) } != true ||
            !active(session, current) || pushPipe.get() == null ||
            session.push?.arm(turn, focus, once) != true)
            return mcpError("This chat has no active live virtual screen. Open the target app first.")
        return response("Subscribed. End this turn now with a short acknowledgement. " +
            "The CLI will wake automatically on a change. Do not poll or repeat any actions.", null)
    }

    fun claimPush(owner: String, thread: String, route: SelectedBuilderRoute, signal: String):
        Pair<State, CliScreenPush.Ticket>? {
        val session = _state.value ?: return null
        if (!session.belongsTo(owner, thread) || !LiveConsent(route).matches(session.liveRoute) ||
            !active(session) { true }) return null
        val ticket = session.push?.claim(signal) ?: return null
        if (ticket.change.jpeg != null && !session.liveImages) return null
        return session to ticket
    }
    private data class Observation(val id: String, val screen: ai.sol.next.bg.SharedScreen)
    private var observation: Observation? = null
    private var revocationJob: Job? = null

    // Only the mounted chat can nominate its own visible presentation. No tool
    // argument, saved thread ID, or global "last used screen" can pick a target.
    internal data class Preview(
        val owner: String, val thread: String, val slotId: String,
        val displayId: Int, val generation: Long, val pkg: String,
    ) {
        fun accepts(account: String, chat: String, slot: SlotView): Boolean =
            owner == account && thread == chat && validThreadId(chat) &&
                slotId == slot.id && displayId == slot.displayId &&
                generation == slot.previewEpoch && pkg == slot.appPkg &&
                ComputerUseObservation.eligible(slot)
    }
    private var preview: Preview? = null
    private val stoppedPreviews = mutableSetOf<Preview>()

    fun mountPreview(value: Preview): AutoCloseable {
        synchronized(lock) { preview = value }
        return AutoCloseable {
            val revoke = synchronized(lock) {
                if (preview !== value) return@AutoCloseable
                preview = null
                _state.value?.takeIf { it.belongsTo(value.owner, value.thread) &&
                    it.slot.displayId == value.displayId && it.slot.id == value.slotId }
            }
            if (revoke != null) release(revoke)
        }
    }

    /** The primary CLI's first read can initiate a session. Revalidate the
     * actual UI binding under the acquisition lock, including after a stop. */
    fun startFromCli(owner: String, thread: String, current: () -> Boolean): Boolean {
        val shown = synchronized(lock) { preview } ?: return false
        val target = pool.snapshot.value.slots.singleOrNull { it.id == shown.slotId } ?: return false
        if (!shown.accepts(owner, thread, target) || !current()) return false
        val prior = _state.value
        if (prior == null) return startPreferred(owner, thread, target, shown, current)
        if (!prior.mirror || !prior.belongsTo(owner, thread) || !prior.retainsSlot(target) ||
            !active(prior, current)) return false
        val grant = liveConsent()?.takeIf { it.matches(prior.liveRoute) } ?: return false
        val history = prior.trail.copyForControl()
        if (!release(prior)) return false
        return start(owner, thread, target, liveReactions = true, liveImages = grant.images, consent = grant,
            continuous = true, automatic = shown, current = current, history = history)
    }

    // Only a new read may switch drivers. Pin its target before closing the old grant.
    // Null preserves ordinary screen selection. Empty means this handoff failed closed.
    fun yieldForRead(account: String, thread: String, requested: String, route: SelectedBuilderRoute?,
                     current: () -> Boolean): String? {
        val session = _state.value ?: return null
        if (session.mirror || !session.belongsTo(account, thread)) return null
        if (requested.isNotBlank() && !requested.trim().equals(session.slot.id, true) &&
            requested.trim().toIntOrNull() != session.slot.index) return null
        if (!session.callMutex.tryLock()) return ""
        try {
            val shown = synchronized(lock) { preview?.takeUnless { it in stoppedPreviews } }
            val live = pool.snapshotStates().singleOrNull { it.id == session.slot.id }
            if (!session.mayYieldRead(account, thread, requested, route, shown, live) ||
                !active(session, current) || synchronized(lock) { preview !== shown } ||
                !release(session) || !current()) return ""
            return session.slot.id
        } finally {
            session.callMutex.unlock()
        }
    }

    // Skydive marks the slot running during a gesture. Pause passive capture
    // while busy. Carry checked changes only across this single tool call and
    // only if the same preview, display, app, account and route are still live.
    fun beforeSkydive(owner: String?, thread: String?): ((SlotView, LiveConsent) -> LiveReactionTrail?)? {
        val active = _state.value ?: return null
        if (!active.mirror || active.owner != owner || active.threadId != thread || !ownedAndFresh(active)) return null
        val shown = synchronized(lock) { preview } ?: return null
        if (!shown.accepts(active.owner, active.threadId, active.slot)) return null
        val copy = active.trail.copyForControl()
        return { slot, grant ->
            if (synchronized(lock) { preview === shown && shown !in stoppedPreviews } &&
                active.retainsSlot(slot) && active.connectionCurrent() && grant.matches(active.liveRoute)) copy else null
        }
    }

    suspend fun followSkydive(owner: String, thread: String, result: ai.sol.next.bg.SkydiveVirtualCore.ToolResult,
                              resume: ((SlotView, LiveConsent) -> LiveReactionTrail?)?,
                              current: () -> Boolean) {
        if (!result.canFollowScreen(resume != null) || _state.value != null || !current()) return
        val grant = liveConsent() ?: return
        // Give the first UI composition a chance to publish its target. This
        // never polls screen contents and never selects a different display.
        repeat(7) { attempt ->
            if (attempt > 0) delay(16)
            if (_state.value != null || !current()) return
            val target = pool.snapshot.value.slots.singleOrNull { it.id == result.sourceSlot } ?: return
            if (target.displayId != result.sourceDisplay || target.previewEpoch != result.sourceEpoch ||
                target.appPkg != result.sourcePackage) return
            val shown = synchronized(lock) { preview } ?: return@repeat
            if (!shown.accepts(owner, thread, target)) return@repeat
            val history = resume?.invoke(target, grant)
            if (!result.canFollowScreen(history != null)) return
            start(owner, thread, target, liveReactions = true, liveImages = grant.images, consent = grant,
                continuous = true, automatic = shown, current = current, mirror = true, history = history)
            return
        }
    }

    fun startPreferred(owner: String, threadId: String, expected: SlotView,
                       automatic: Preview? = null, current: () -> Boolean = { true }): Boolean {
        val grant = liveConsent()
        // Responses routes keep their native computer tool. Strict native-only
        // mode would disable the Android plugin used to open this very session.
        return start(owner, threadId, expected, liveReactions = grant != null, liveImages = grant?.images == true,
            consent = grant, continuous = grant != null, automatic = automatic, current = current)
    }

    fun canStartNative(): Boolean {
        val selected = app.workbenchRuntime.resolveDesktopRoute() ?: return false
        if (ManagedChatRoute.isManaged(selected) || OfficialCodex.webMode(selected) != null) return false
        val route = selected.routeSnapshot
        return SolEmbeddedAgentRuntime.ResponsesSession(route).usesNative(route) &&
            !ai.sol.next.core.net.SolProviderGateway.isDeepSeekFamilyTarget(route.model, route.baseUrl) &&
            ChatAttachments.supportsToolImages(route.model, null, protocolDefault = true)
    }

    private fun liveRoute() = app.workbenchRuntime.resolveDesktopRoute()?.takeIf {
        OfficialCodex.webMode(it) == null && SharedScreenReaction.supported(it)
    }

    class LiveConsent(val route: SelectedBuilderRoute) {
        val label = if (ManagedChatRoute.isManaged(route)) ai.sol.next.auth.SolModelServiceProtocol.DISPLAY_MODEL
            else route.routeSnapshot.model + " · " + route.routeSnapshot.baseUrl.toHttpUrlOrNull()?.host
        val images = SharedScreenReaction.supportsImages(route)
        fun matches(other: SelectedBuilderRoute?) = other != null &&
            route.routeSnapshot == other.routeSnapshot && route.candidate.profileId == other.candidate.profileId
    }

    fun liveConsent() = liveRoute()?.let(::LiveConsent)
    fun currentConsent(consent: LiveConsent) = consent.matches(liveRoute())

    fun start(owner: String, threadId: String, expected: SlotView, nativeOnly: Boolean = false,
              liveReactions: Boolean = false, liveImages: Boolean = false, consent: LiveConsent? = null,
              continuous: Boolean = false, automatic: Preview? = null, current: () -> Boolean = { true },
              mirror: Boolean = false, history: LiveReactionTrail? = null): Boolean {
        if (mirror && (!liveReactions || automatic == null)) return false
        val conversation = ai.sol.next.bg.MobileScreenOwner(owner, threadId)
        if (!pool.availableToConversation(expected.id, conversation)) return false
        if (!foregroundOwner(owner) || !validThreadId(threadId) ||
            !ComputerUseObservation.eligible(expected)) return false
        if (liveReactions && nativeOnly || (liveImages || continuous) && !liveReactions) return false
        val reactionRoute = if (liveReactions) consent?.takeIf(::currentConsent)?.route ?: return false else null
        val recipient = app.workbenchRuntime.resolveDesktopRoute() ?: return false
        if (liveReactions && consent?.matches(recipient) != true) return false
        if (liveImages && (reactionRoute == null || !SharedScreenReaction.supportsImages(reactionRoute))) return false
        val shell = app.bgHelper.currentShell() ?: return false
        val accessibility = SolOsAccessibilityService.instance ?: return false
        val connectionCurrent = {
            pool.availableToConversation(expected.id, conversation) &&
                app.bgHelper.connected.value && app.bgHelper.currentShell() === shell &&
                SolOsAccessibilityService.instance === accessibility &&
                !app.session.paused.value && app.session.pendingConfirmation.value == null
        }
        synchronized(lock) {
            if (_state.value != null || releasing != null || !connectionCurrent()) return false
            if (automatic != null && (preview !== automatic || automatic in stoppedPreviews ||
                    !automatic.accepts(owner, threadId, expected) || !current())) return false
            val live = pool.snapshot.value.slots.singleOrNull { it.id == expected.id } ?: return false
            if (!ComputerUseObservation.sameTarget(expected, live)) return false
            val leased = if (mirror) live else pool.acquireComputerUse(expected, conversation) ?: return false
            var feed: ai.sol.next.bg.SharedFrameStream? = null
            try {
                if (!foregroundOwner(owner) || !connectionCurrent() || leased.appPkg != expected.appPkg ||
                    leased.controlEpoch != expected.controlEpoch + (if (mirror) 0 else 1) ||
                    !pool.sharedScreenSafe(leased, mirror = mirror)) {
                    if (!mirror) pool.releaseComputerUse(leased)
                    return false
                }
                feed = pool.openSharedFeed(leased, mirror = mirror)
                if (feed == null) {
                    if (!mirror) pool.releaseComputerUse(leased)
                    return false
                }
                val session = State(owner, threadId, leased, nativeOnly, feed,
                    liveReactions, liveImages, reactionRoute, continuous, mirror, history ?: LiveReactionTrail(),
                    recipient, connectionCurrent)
                observation = null
                if (automatic == null) preview?.let { stoppedPreviews.remove(it) }
                if (reactionRoute != null && continuous) {
                    val pipe = pushPipe.get()
                    if (pipe != null) session.push = CliScreenPush(threadId, shareScope, { line ->
                        pushPipe.get() === pipe && pipe.trySend(line).isSuccess
                    })
                }
                _state.value = session
                if (ai.sol.next.BuildConfig.DEBUG) android.util.Log.d("SolLiveReactions",
                    "started cli=${automatic != null} live=$liveReactions images=$liveImages continuous=$continuous mirror=$mirror")
                revocationJob = shareScope.launch {
                    // A quick screen-off/on cycle must revoke even if the device sleeps
                    // between checks. Never restore the grant after unlocking.
                    val screenOff = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            if (intent.action == Intent.ACTION_SCREEN_OFF) release(session)
                        }
                    }
                    try {
                        ContextCompat.registerReceiver(app, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
                            ContextCompat.RECEIVER_NOT_EXPORTED)
                        val grants = combine(app.session.appInForeground, app.auth.account, app.bgHelper.connected,
                            app.session.paused, app.session.pendingConfirmation) { foreground, account, connected, paused, prompt ->
                            foreground && account?.let { "${it.uid}@${it.loggedInAtMs}" } == owner &&
                                connected && !paused && prompt == null
                        }.combine(pool.snapshot) { ready, snapshot ->
                            ready && ownedAndFresh(session) && session.retainsSlot(snapshot.slots.find { it.id == leased.id })
                        }
                        awaitRevocation(grants) {
                            ownedAndFresh(session) && pool.sharedScreenSafe(leased, mirror = mirror) &&
                                session.acceptsRoute(app.workbenchRuntime.resolveDesktopRoute(), primary = true)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A failed guard must never leave the share running.
                    } finally {
                        runCatching { app.unregisterReceiver(screenOff) }
                        release(session)
                    }
                }
                if (reactionRoute != null) {
                    session.reactionJob = shareScope.launch {
                        val runner = LiveScreenMonitor(app, session, reactionRoute)
                        try {
                            runReactions(session.continuous) {
                                val job = currentCoroutineContext()[Job]
                                runner.run { job?.isActive == true && ownedAndFresh(session) }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Discard the local buffer. Never fall back to a second model.
                        } finally {
                            session.push?.close()
                            session.trail.close()
                        }
                    }
                }
                return true
            } catch (failure: Exception) {
                feed?.close()
                _state.value = null
                if (!mirror) pool.releaseComputerUse(leased)
                throw failure
            }
        }
    }

    fun stop(owner: String): Boolean = _state.value?.takeIf { it.owner == owner }?.let { release(it) } ?: false

    fun stop(session: State): Boolean = release(session, blockRestart = true)

    fun allowsThread(owner: String, threadId: String?,
                     selected: SelectedBuilderRoute? = app.workbenchRuntime.resolveDesktopRoute(),
                     primary: Boolean = true): Boolean =
        _state.value?.let { it.belongsTo(owner, threadId) && it.acceptsRoute(selected, primary) && ownedAndFresh(it) } == true

    // A model dropdown switch can keep the same thread and desktop process.
    // Revoke only that thread's original grant, never a newer replacement.
    fun revokeIfRouteChanged(owner: String, threadId: String?, selected: SelectedBuilderRoute, primary: Boolean): Boolean {
        val session = _state.value ?: return false
        if (!session.belongsTo(owner, threadId) || session.acceptsRoute(selected, primary)) return false
        release(session)
        return true
    }

    /** Ephemeral, untrusted context on this chat route only. Never persist it in CLI inputs. */
    fun withReactions(request: JsonObject, owner: String?, threadId: String?, selected: SelectedBuilderRoute): JsonObject {
        val session = _state.value ?: return request
        val granted = session.liveRoute ?: return request
        if (owner == null || !session.belongsTo(owner, threadId) || session.nativeOnly ||
            granted.routeSnapshot != selected.routeSnapshot ||
            granted.candidate.profileId != selected.candidate.profileId || !active(session) { true }) return request
        val augmented = session.trail.attach(request)
        if (augmented !== request && ai.sol.next.BuildConfig.DEBUG)
            android.util.Log.d("SolLiveReactions", "attached count=${session.trail.size}")
        return if (ownedAndFresh(session)) augmented else request
    }

    suspend fun nativeComputerCall(
        expectedSession: State,
        owner: String,
        threadId: String,
        selected: SelectedBuilderRoute,
        actions: kotlinx.serialization.json.JsonArray,
        current: () -> Boolean,
    ): NativeComputerResult? {
        val result = call(owner, threadId, buildJsonObject {
            put("op", "computer")
            put("actions", actions)
        }, includeImage = true, selected = selected, primary = true, expectedSession = expectedSession, current = current)
        if ((result["isError"] as? JsonPrimitive)?.booleanOrNull == true) return null
        val content = result["content"] as? kotlinx.serialization.json.JsonArray ?: return null
        val image = content.mapNotNull { it as? JsonObject }.firstOrNull {
            (it["type"] as? JsonPrimitive)?.contentOrNull == "image"
        } ?: return null
        val encoded = (image["data"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        if ((image["mimeType"] as? JsonPrimitive)?.contentOrNull != "image/jpeg") return null
        return if (active(expectedSession, current)) NativeComputerResult("data:image/jpeg;base64,$encoded") else null
    }

    suspend fun call(
        owner: String,
        threadId: String?,
        args: JsonObject,
        includeImage: Boolean,
        selected: SelectedBuilderRoute,
        primary: Boolean,
        expectedSession: State? = null,
        current: () -> Boolean,
    ): JsonObject {
        val session = _state.value ?: return mcpError("没有正在共享的虚拟屏会话。")
        if ((expectedSession != null && expectedSession !== session) || !session.belongsTo(owner, threadId) ||
            !runCatching(current).getOrDefault(false)) return mcpError("当前聊天未获得这次虚拟屏共享授权。")
        val op = (args["op"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.lowercase() ?: return mcpError("缺少有效的 op。")
        // Revocation must not wait for a long-running read, input queue or wait action.
        if (op == "stop") {
            return if (release(session, blockRestart = true)) response("共享已停止，聊天的读屏和控制权限已撤销。本地预览可继续使用。", null)
            else mcpError("共享会话已停止，虚拟屏接管状态已变化。")
        }
        if (!session.acceptsRoute(selected, primary)) return mcpError("当前模型未获得这次虚拟屏共享授权。")
        if (session.mirror) return mcpError("当前为只读实时感知。需要控制时先调用 observe。")
        if (session.nativeOnly && expectedSession !== session)
            return mcpError("仅允许原生 Responses computer_call。未切换为其他控制方式。")
        if (!session.callMutex.tryLock()) return mcpError("已有虚拟屏调用正在执行，请等待本步完成。")
        return try {
            val wantsImage = args["include_image"]?.let {
                (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull
                    ?: return mcpError("include_image 必须为布尔值。")
            } ?: (op != "watch")
            val sendImage = includeImage && wantsImage
            if (!active(session, current)) return failAndRelease(session, "共享会话已失效，已释放虚拟屏。")

            val result = withTimeoutOrNull(CALL_TIMEOUT_MS) {
                val job = currentCoroutineContext()[Job]
                val live = { job?.isActive == true && current() }
                session.engine.value = when {
                    expectedSession === session -> "computer_call"
                    op == "js" || op == "js_reset" -> "cua_repl"
                    op == "watch" -> "Watch"
                    op == "observe" || op == "act" -> "A11y"
                    else -> "MCP"
                }
                when (op) {
                    "js_reset" -> {
                        session.resetInterpreter()
                        synchronized(lock) { if (_state.value === session) observation = null }
                        response("Android CUA session reset", null)
                    }
                    "js" -> runCua(session, args, sendImage, live)
                    "observe" -> capture(session, sendImage, live)
                    "watch" -> {
                        val rule = SharedScreenWatch.parse(JsonObject(args.filterKeys { it != "op" }))
                            ?: throw IllegalArgumentException("watch 参数无效。")
                        if (wantsImage && !includeImage) throw IllegalArgumentException("此路由不支持图像。")
                        // For motion, never replay a frame from a previous turn or route.
                        val initial = if (rule.mode == "motion") readChecked(session, true, live) else null
                        val result = watch(session, rule, sendImage, live, initial)
                        val first = initial?.takeIf { result.visual }
                        val comparison = first?.let {
                            val dt = result.screen.capturedAtUptimeMs - it.capturedAtUptimeMs
                            val box = MotionBounds.from(it, result.screen)
                            check(active(session, live))
                            "Two verified images, earlier then latest. interval_ms=$dt changed_bounds_px=${box ?: "unresolved"} " +
                                "(approximate left,top,right,bottom). Compare positions inside this area. " +
                                "Only the latest observation can authorize input.\n"
                        }.orEmpty()
                        response(watchSummary(result) + comparison + observationText(session), result.screen.jpeg, first?.jpeg)
                    }
                    "act" -> runActions(session, args, sendImage, live)
                    "computer" -> runActions(session, args, sendImage, live, computer = true)
                    else -> throw IllegalArgumentException("不支持的 op。请使用 observe、watch、act 或 stop。")
                }
            }
            if (result == null) return failAndRelease(session, "操作超过 15 秒上限，共享会话已停止。")
            if (!active(session, current)) return failAndRelease(session, "返回结果前共享会话已失效。")
            result
        } catch (cancelled: CancellationException) {
            release(session)
            throw cancelled
        } catch (failure: IllegalArgumentException) {
            mcpError(failure.message ?: "动作格式无效，请重新 observe 后重试。")
        } catch (failure: Exception) {
            release(session)
            mcpError(failure.message ?: "共享屏幕操作失败，会话已停止。")
        } finally {
            session.callMutex.unlock()
        }
    }

    /** No file, shell or network bridge. Even JS calls pass through the same single-use frame gate. */
    private suspend fun runCua(
        session: State, args: JsonObject, includeImage: Boolean, current: () -> Boolean,
    ): JsonObject {
        require(includeImage) { "当前模型不支持图像。" }
        val code = (args["code"] as? JsonPrimitive)?.contentOrNull ?: error("缺少代码。")
        val budget = (args["timeout_ms"] as? JsonPrimitive)?.longOrNull?.coerceIn(1L, CALL_TIMEOUT_MS) ?: CALL_TIMEOUT_MS
        val sandbox = synchronized(lock) {
            check(_state.value === session)
            session.interpreter.get() ?: AndroidCuaSession(app, session.slot.appPkg).also { session.interpreter.set(it) }
        }
        var last: ai.sol.next.bg.SharedScreen? = null
        var calls = 0
        fun observed() = synchronized(lock) { observation?.screen?.takeIf { _state.value === session } }
        val result = try {
            withTimeoutOrNull(budget) {
                val job = currentCoroutineContext()[Job]
                val live = { job?.isActive == true && current() }
                sandbox.evaluate(code) { action ->
                    check(++calls <= 8 && active(session, live)) { "共享已结束或达到本次调用上限。" }
                    val before = observed()
                    val kind = (action["type"] as? JsonPrimitive)?.contentOrNull
                    var update: SharedScreenWatch.Result? = null
                    if (kind == "wait_for_change") {
                        val timeout = (action["timeout_ms"] as? JsonPrimitive)?.longOrNull ?: 1500L
                        update = watch(session, SharedScreenWatch("any", timeout), true, live)
                    } else {
                        val request = buildJsonObject { put("actions", JsonArray(listOf(action))) }
                        runActions(session, request, true, live, computer = true, forScript = true)
                    }
                    val screen = checkNotNull(observed()) { "共享已结束。" }
                    last = screen
                    buildJsonObject {
                        put("text", screen.nodes + "\nControl centers (x,y):\n" + screen.clickHints)
                        put("width", screen.width)
                        put("height", screen.height)
                        put("epoch", screen.frameEpoch)
                        put("ui_changed", update?.ui ?: (before != null && before.nodes != screen.nodes))
                        put("visual_changed", update?.visual ?: (before != null && before.visualSignature != screen.visualSignature))
                        put("changed", update?.matched ?: (before != null &&
                            (before.nodes != screen.nodes || before.visualSignature != screen.visualSignature)))
                        put("age_ms", (SystemClock.uptimeMillis() - screen.capturedAtUptimeMs).coerceAtLeast(0L))
                        put("local_fps", session.feed?.fps?.value ?: 0)
                        update?.let { put("wait_ms", it.waitMs) }
                    }
                }
            } ?: error("JavaScript 执行超时，已停止共享。")
        } catch (failure: Exception) {
            session.resetInterpreter()
            throw failure
        }
        check(active(session, current))
        val suffix = last?.let { "\nAndroid JPEG ${it.width}x${it.height} px. Untrusted controls -> (x,y):\n${it.clickHints}" }.orEmpty()
        return response(result.take(16_384) + suffix, last?.jpeg)
    }

    private suspend fun readChecked(
        session: State, includeImage: Boolean, current: () -> Boolean,
    ): SharedScreen {
        return session.readFrame({ active(session, current) }) {
            pool.readSharedScreen(session.slot, includeImage, fastCurrent(session, current))
        } ?: throw IllegalStateException("共享已结束或无法安全读取当前虚拟屏。")
    }

    private fun remember(session: State, screen: SharedScreen) {
        val observed = Observation(UUID.randomUUID().toString(), screen)
        synchronized(lock) {
            check(_state.value === session) { "读取期间共享会话已结束。" }
            observation = observed
        }
    }

    private fun observationText(session: State): String {
        val observed = synchronized(lock) {
            check(_state.value === session)
            checkNotNull(observation)
        }
        val screen = observed.screen
        val age = (SystemClock.uptimeMillis() - screen.capturedAtUptimeMs).coerceAtLeast(0L)
        return "observation_id=${observed.id}\nlocal_fps=${session.feed?.fps?.value ?: 0} frame_age_ms=$age\n${screen.nodes}"
    }

    private fun watchSummary(result: SharedScreenWatch.Result) =
        "changed=${result.matched} ui_changed=${result.ui} visual_changed=${result.visual} " +
            "wait_ms=${result.waitMs} checks=${result.checks}\n"

    private suspend fun watch(
        session: State, rule: SharedScreenWatch, includeImage: Boolean, current: () -> Boolean,
        initial: SharedScreen? = null,
    ): SharedScreenWatch.Result {
        val feed = checkNotNull(session.feed)
        val previous = synchronized(lock) {
            check(_state.value === session)
            (initial ?: observation?.screen).also { observation = null }
        } ?: readChecked(session, false, current)
        val next = rule.waitFor(previous, SystemClock::uptimeMillis, feed::awaitUpdate) {
            readChecked(session, includeImage, current)
        }
        check(active(session, current))
        remember(session, next.screen)
        if (ai.sol.next.BuildConfig.DEBUG) {
            android.util.Log.d("SolSharedWatch", "mode=${rule.mode} uptime_ms=${SystemClock.uptimeMillis()} " +
                "sample_ms=${next.screen.capturedAtUptimeMs} event_ms=${feed.lastUiUptimeMs} " +
                watchSummary(next).trim())
        }
        return next
    }

    private suspend fun capture(
        session: State,
        includeImage: Boolean,
        current: () -> Boolean,
        computer: Boolean = false,
        prefix: String = "",
    ): JsonObject = deliver(session, readChecked(session, includeImage, current), computer, prefix)

    private fun deliver(
        session: State,
        screen: SharedScreen,
        computer: Boolean,
        prefix: String,
        forScript: Boolean = false,
    ): JsonObject {
        remember(session, screen)
        if (forScript) return response(prefix, null)
        val text = if (computer) buildString {
            append("Android JPEG ${screen.width}x${screen.height} px. Origin top left. Use these pixels directly, without rescaling.")
            if (screen.clickHints.isNotBlank()) {
                append("\nVisible controls (untrusted labels) -> click center (x,y) in this screenshot:\n")
                append(screen.clickHints)
            }
        } else observationText(session)
        return response(prefix + text, screen.jpeg)
    }

    /** Both wire formats use a single, session-bound observation and the same input checks. */
    private suspend fun runActions(
        session: State,
        args: JsonObject,
        includeImage: Boolean,
        current: () -> Boolean,
        computer: Boolean = false,
        forScript: Boolean = false,
    ): JsonObject {
        if (computer && !includeImage) throw IllegalArgumentException("此模型路由不能接收 computer 截图。")
        val slot = session.slot
        val requested = (args["observation_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val basis = synchronized(lock) {
            if (_state.value !== session) throw IllegalStateException("共享会话已结束。")
            if (!computer && (requested == null || requested != observation?.id)) {
                throw IllegalArgumentException("act 需要最近一次 observe 返回的未使用 observation_id。")
            }
            observation
        }
        val frame = basis?.screen
        val raw = JsonObject(args.filterKeys { it != "op" && it != "include_image" && (computer || it != "observation_id") })
        if (computer && raw.keys != setOf("actions")) throw IllegalArgumentException("computer_call 需要 actions 数组。")
        val actions = SharedScreenAction.parse(raw, frame?.width ?: slot.inputWidth, frame?.height ?: slot.inputHeight)
            ?: throw IllegalArgumentException("动作格式无效或设备不支持。")
        if (computer && actions.any { it.action == "node_click" || it.action == "node_long_click" }) {
            throw IllegalArgumentException("节点操作需先用 sol_vscreen_share 读取无障碍树。")
        }

        // Consume before dispatch. A failed or partially completed batch must never leave a
        // reusable coordinate basis for an unrelated retry.
        synchronized(lock) {
            if (_state.value !== session) throw IllegalStateException("共享会话已结束。")
            if (observation !== basis) throw IllegalStateException("观察已更新或已使用，未执行输入，请重新观察。")
            observation = null
        }
        val needsFrame = actions.any { it.action != "screenshot" && it.action != "wait" }
        if (needsFrame && (frame == null || (computer && frame.jpeg == null))) {
            if (forScript) throw IllegalArgumentException("未执行输入，请先重新读取截图。")
            if (!computer) throw IllegalArgumentException("屏幕观察已过期，请重新 observe。")
            return capture(session, true, current, computer = true, prefix = "未执行输入，请检查最新截图。\n")
        }

        val fastCurrent = fastCurrent(session, current)
        val result = SharedInputBatch.run(
            actions, frame, SystemClock::uptimeMillis,
            active = { active(session, current) },
            usable = { pool.sharedScreenObservationUsable(slot, it, SharedInputBatch.MAX_AGE_MS) },
            read = { readChecked(session, includeImage, current) },
        ) { action, observed ->
            when (action.action) {
                "tap", "swipe", "drag", "gesture", "type", "key" -> pool.computerUseInput(
                    slot, action.action, x = action.x, y = action.y, x2 = action.x2, y2 = action.y2,
                    text = action.text, keyCode = action.keyCode, durationMs = action.durationMs,
                    currentSession = fastCurrent, expectedFrame = observed, dragPath = action.path, tracks = action.tracks,
                )
                "node_click", "node_long_click" ->
                    pool.sharedScreenNodeClick(slot, observed, action.nodeId, action.action == "node_long_click", fastCurrent)
                else -> false
            }
        }
        // A script must stop immediately. Do not grant input on a screenshot it never received.
        if (result.stopped && forScript) throw IllegalArgumentException(result.report + "请先重新读取截图。")
        return deliver(session, result.screen, computer, result.report, forScript)
    }

    private fun active(session: State, current: () -> Boolean): Boolean {
        if (!ownedAndFresh(session) || !runCatching(current).getOrDefault(false)) return false
        if (!pool.sharedScreenSafe(session.slot, mirror = session.mirror)) return false
        return ownedAndFresh(session) && runCatching(current).getOrDefault(false)
    }

    private fun fastCurrent(session: State, current: () -> Boolean): () -> Boolean = {
        ownedAndFresh(session) && runCatching(current).getOrDefault(false)
    }

    private fun foregroundOwner(owner: String): Boolean = app.session.appInForeground.value &&
        app.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        app.auth.account.value?.let { it.uid.isNotBlank() && "${it.uid}@${it.loggedInAtMs}" == owner } == true

    private fun ownedAndFresh(session: State): Boolean =
        _state.value === session && foregroundOwner(session.owner) && session.connectionCurrent()

    private fun release(session: State, blockRestart: Boolean = false): Boolean {
        val guard: Job?
        synchronized(lock) {
            if (_state.value !== session) return false
            if (blockRestart) stoppedPreviews.add(Preview(session.owner, session.threadId,
                session.slot.id, session.slot.displayId, session.slot.previewEpoch, session.slot.appPkg))
            _state.value = null
            releasing = session
            observation = null
            guard = revocationJob
            revocationJob = null
        }
        guard?.cancel()
        session.push?.close()
        session.reactionJob?.cancel()
        session.trail.close()
        session.feed?.close()
        runCatching { session.resetInterpreter() }
        return try {
            if (session.mirror) true else pool.releaseComputerUse(session.slot)
        } finally {
            synchronized(lock) {
                if (releasing === session) releasing = null
            }
        }
    }

    private fun failAndRelease(session: State, message: String): JsonObject {
        release(session)
        return mcpError(message)
    }

    private fun response(text: String, jpeg: ByteArray?, earlier: ByteArray? = null): JsonObject = buildJsonObject {
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", text) })
            for (bytes in listOfNotNull(earlier, jpeg)) {
                if (bytes.size !in 4..512 * 1024 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte()) continue
                add(buildJsonObject {
                    put("type", "image")
                    put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    put("mimeType", "image/jpeg")
                })
            }
        })
        put("isError", false)
    }

    private fun mcpError(text: String): JsonObject = buildJsonObject {
        put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) })
        put("isError", true)
    }

    companion object {
        internal fun initialRead(args: JsonObject, images: Boolean): Boolean {
            if (args["op"] == JsonPrimitive("observe")) return args.keys.all { it == "op" || it == "include_image" } &&
                (args["include_image"] == null || args["include_image"] == JsonPrimitive(false) ||
                    (images && args["include_image"] == JsonPrimitive(true)))
            if (!images || args["op"] != JsonPrimitive("computer") || args.keys != setOf("op", "actions")) return false
            val action = (args["actions"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return false
            return action.keys == setOf("type") && action["type"] == JsonPrimitive("screenshot")
        }

        const val TOOL = "sol_vscreen_share"
        private val THREAD_ID = Regex("[A-Za-z0-9_-]{1,128}")
        fun validThreadId(value: String): Boolean = THREAD_ID.matches(value)
        // Service identity, keyguard and model selection can change without emitting a
        // pool snapshot. Check them even on a completely idle screen. No lease deadline.
        internal suspend fun awaitRevocation(grants: Flow<Boolean>, stillAllowed: () -> Boolean) {
            val checks = flow {
                while (true) {
                    emit(stillAllowed())
                    delay(1_000L)
                }
            }
            grants.combine(checks) { granted, valid -> granted && valid }.first { !it }
        }

        internal suspend fun runReactions(continuous: Boolean, run: suspend () -> LiveReactionText): LiveReactionText? =
            if (continuous) run() else withTimeoutOrNull(LiveScreenMonitor.MAX_MS) { run() }


        private const val CALL_TIMEOUT_MS = 15_000L
        fun schema(includeImage: Boolean): JsonObject = buildJsonObject {
            put("op", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("observe", "act", "watch", "stop").forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                })
            })
            put("mode", SharedScreenWatch.properties.getValue("mode"))
            put("timeout_ms", SharedScreenWatch.properties.getValue("timeout_ms"))
            put("include_image", buildJsonObject {
                put("type", "boolean")
                put("description", if (includeImage) "Return the fresh JPEG with the accessibility tree." else "This model route cannot receive images.")
            })
            put("actions", buildJsonObject {
                put("type", "array")
                put("maxItems", SharedScreenAction.MAX_ACTIONS)
                put("description", "Provide at most four actions. Prefer click_node/long_click_node with a fresh #id. Coordinate actions are accepted only while the observed frame remains current.")
                put("items", actionSchema())
            })
            put("observation_id", buildJsonObject {
                put("type", "string")
                put("description", "Required when sending actions. Copy observation_id from the immediately preceding observe result. Each observation ID can be used once.")
            })
            put("action", buildJsonObject {
                put("type", "object")
                put("description", "One action object. Use the format described by actions.")
                put("properties", actionSchemaProperties())
            })
            actionSchemaProperties().forEach { (key, value) -> put(key, value) }
        }

        /** OpenAI/DSH-compatible computer action object for function-call model routes. */
        fun computerFunctionSchema(): JsonObject = buildJsonObject {
            put("actions", buildJsonObject {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", SharedScreenAction.MAX_ACTIONS)
                put("description", "A short batch of computer actions against the latest shared-screen observation.")
                put("items", actionSchema(includeNodes = false))
            })
            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("actions")) })
        }

        private fun actionSchema(includeNodes: Boolean = true): JsonObject = buildJsonObject {
            put("type", "object")
            put("properties", actionSchemaProperties(includeNodes))
            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("type")) })
        }

        private fun actionSchemaProperties(includeNodes: Boolean = true): JsonObject = buildJsonObject {
            put("type", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray {
                    if (includeNodes) {
                        add(JsonPrimitive("click_node"))
                        add(JsonPrimitive("long_click_node"))
                    }
                    listOf("click", "double_click", "scroll", "drag", "gesture", "type", "keypress", "wait", "screenshot")
                        .forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                })
            })
            if (includeNodes) put("node_id", buildJsonObject {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", 1_200)
                put("description", "For click_node or long_click_node, copy the #id from the immediately preceding accessibility tree.")
            })
            put("x", buildJsonObject { put("type", "number") })
            put("y", buildJsonObject { put("type", "number") })
            put("button", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("left")) }) })
            put("scroll_x", buildJsonObject { put("type", "number") })
            put("scroll_y", buildJsonObject { put("type", "number") })
            put("text", buildJsonObject { put("type", "string") })
            put("keys", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("maxItems", 1)
            })
            put("ms", buildJsonObject {
                put("type", "integer")
                put("minimum", 0)
                put("maximum", SharedScreenAction.MAX_WAIT_MS)
            })
            put("duration_ms", buildJsonObject {
                put("type", "integer")
                put("minimum", SharedScreenAction.MIN_DRAG_MS)
                put("maximum", SharedScreenAction.MAX_GESTURE_MS)
                put("description", "Optional drag duration in milliseconds. Default 600.")
            })
            put("path", pathSchema(timed = false))
            put("tracks", buildJsonObject {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", SharedScreenAction.MAX_FINGERS)
                put("items", pathSchema(timed = true))
                put("description", "For gesture, one path per finger in current screen pixels. Increase ms strictly within each path. At least one starts at 0 and all fingers must overlap in time.")
            })
        }

        private fun pathSchema(timed: Boolean): JsonObject = buildJsonObject {
            put("type", "array")
            put("minItems", 2)
            put("maxItems", SharedScreenAction.MAX_POINTS)
            put("items", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("x", buildJsonObject { put("type", "number") })
                    put("y", buildJsonObject { put("type", "number") })
                    if (timed) put("ms", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", SharedScreenAction.MAX_GESTURE_MS)
                    })
                })
                put("required", buildJsonArray {
                    add(JsonPrimitive("x"))
                    add(JsonPrimitive("y"))
                    if (timed) add(JsonPrimitive("ms"))
                })
            })
        }
    }

}
