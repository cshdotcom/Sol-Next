// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenServices
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.canReceiveTask
import ai.sol.next.bg.mobileGuidanceRejection
import ai.sol.next.canvas.orbit.overviewStatus
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import android.graphics.Bitmap
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Only wake-ups are queued. A slow consumer samples the current surface on demand.
 * Keep the existing per-session image budget independent of local probe frequency. */
internal class VoiceFramePacer {
    private var activeUntil = 0L
    private var lastSent: Long? = null
    private var nextProbe = 0L
    private var blockedUntil = 0L
    private var backoff = 0L
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun speech(now: Long, duration: Long) {
        activeUntil = maxOf(activeUntil, now + duration)
        nextProbe = now
        wake.trySend(Unit)
    }

    fun waitMs(now: Long): Long {
        val rate = if (now < activeUntil) 650L else 1_800L
        return (maxOf(nextProbe, blockedUntil, lastSent?.plus(rate) ?: 0L) - now).coerceAtLeast(0L)
    }

    suspend fun await(ms: Long) { withTimeoutOrNull(ms) { wake.receive() } }

    fun checked(now: Long, elapsed: Long, sent: Boolean) {
        if (sent) lastSent = now
        backoff = 0L
        // Idle checks cost less than maintaining a separate capture stream.
        nextProbe = now + if (now < activeUntil) 120L else 450L
        blockedUntil = now + (elapsed * 4).coerceIn(0L, 2_000L)
    }

    fun blocked(now: Long) {
        backoff = (backoff * 2).coerceIn(250L, 2_000L)
        blockedUntil = now + backoff
    }
}


/** Session lifetime is independent of preview frame recompositions. The consent is for
 * a specific virtual surface and the worker on it, never whichever tab has focus later. */
internal class MobileTaskVoice(
    private val app:SolNextApp,
    private val target:SlotView,
    private val profile:ProviderProfile?,
    private val feedback:(String)->Unit,
    private val ended:(String)->Unit,
    private val onLevels:(List<Float>)->Unit = {},
    private val overlayValid: (() -> Boolean)? = null,
    private val phoneApproved: Boolean = MobileLiveTalk.usesPhone(profile),
    private val sponsored: SponsoredSpeech? = null,
    private val onSpeaking: (Boolean) -> Unit = {},
    private val onTarget: (SlotView) -> Unit = {},
) {
    companion object {
        /** Builds a concise spoken screen summary for non-ChatGPT / local OCR screen inspection. */
        internal fun buildLocalScreenSummary(
            screenIndex: Int,
            statusLabel: String,
            lastStep: String,
            ocrText: String,
            taskActive: Boolean,
        ): String {
            val cleanStep = lastStep.trim().takeIf { it.isNotBlank() && !it.contains('「') }?.take(72)
            val state = cleanStep ?: statusLabel.ifBlank { if (taskActive) "运行中" else "待命" }
            val lines = ocrText.lineSequence()
                .map { it.trim() }
                .filter { it.length >= 2 }
                .distinct()
                .take(4)
                .joinToString("，")
                .take(140)
            return when {
                lines.isNotBlank() -> "第${screenIndex}屏，${state}。画面内容：${lines}"
                !taskActive -> "第${screenIndex}屏当前${state}，可以直接说出你想执行的任务"
                else -> "第${screenIndex}屏，${state}"
            }
        }
    }
    private val pool=app.vscreenPool
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val user=app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private val thread=app.conversations.activeThreadId.value
    // The call may span a rotation. Gestures, observations and speech already in
    // flight retain their original preview epoch and must pass the strict check.
    private val voiceFrames=if(overlayValid!=null)pool.pipSource(target)?.frames else null
    @Volatile private var expected=target
    private var key:String?=null
    private var changing=false
    private var ownPause=false
    private var delta=MobileFrameDelta()
    private var lastFrame=0L
    private val pacer=VoiceFramePacer()
    private var captureEpoch=0L
    private var speechStart:SlotView?=null
    private val guidance = VoiceGuidanceQueue()
    private var running: MobileUtterance? = null
    private val busy get() = running != null
    private val controlChanging get() = changing || running==MobileUtterance.STOP || guidance.priority!=null
    private var closed=false
    private class ViewCheck(val slot: SlotView, val key: String, val epoch: Long,
                            val reference: MobileFrameDelta, val edge: Int)
    private var pendingLook: ViewCheck? = null
    private var lookJob: Job? = null
    private fun retireLook() {
        captureEpoch++
        pendingLook = null
        lookJob?.cancel()
        lookJob = null
    }
    @Volatile private var muted = false
    private var verified = false
    private var voice = newVoice()
    private fun newVoice() = MobileLiveTalk(app,profile,phoneApproved,{ !muted && valid() },
        feedback,::heard,::end,onAnswer=::answerLook,onBeginning={
            speechStart=current()
            retireLook()
            pacer.speech(now(), 4_000)
        },onLevels=onLevels,sponsored=sponsored, dockTask=overlayValid != null,
        onPartial = if (overlayValid == null) null else { _ ->
            onSpeaking(false)
            feedback("正在听")
        },
        // Scope this to a pending handoff or an active visual question, never
        // to the lifetime of the worker or an unanswered socket token.
        awaitingReply = { !closed && (busy || lookJob?.isActive == true) })
    private fun now()=SystemClock.elapsedRealtime()
    private fun current()=pool.snapshot.value.slots.firstOrNull { it.id==target.id }
    private fun bound(v:SlotView)=v.id==target.id && v.displayId==target.displayId && v.displayId>0 &&
        (v.previewEpoch==target.previewEpoch || voiceFrames!=null && pool.pipSource(v)?.frames===voiceFrames) &&
        v.backendMode=="shell_vd" && !v.isSecureProtected &&
        !v.waitingForConfirmation
    private fun valid():Boolean {
        val v=current() ?: return false
        return !closed && bound(v) && user!=null && user==app.auth.account.value?.let { it.uid to it.loggedInAtMs } &&
            thread==app.conversations.activeThreadId.value && app.bgHelper.connected.value &&
            (overlayValid?.invoke() ?: app.session.appInForeground.value) &&
            (changing || MobileVoiceRules.sameCall(v,expected,voiceFrames!=null))
    }

    fun currentForDock(): Boolean {
        if(overlayValid==null || !valid())return false
        val next=current() ?: return false
        if(!changing && next.previewEpoch!=expected.previewEpoch) {
            if(!bound(next) || !MobileVoiceRules.sameCall(next,expected,voiceFrames!=null))return false
            retireLook()
            delta=MobileFrameDelta()
            lastFrame=0L
            expected=next
            onTarget(next)
        }
        return true
    }

    /** Release capture (including any queued ASR) on mute. Keep the same
     * worker capability, including a pause made by this user in this call. */
    fun mute(value: Boolean) {
        if (closed || muted == value) return
        muted = value
        if (value) {
            guidance.clear()
            retireLook()
            speechStart = null
            voice.close()
            onSpeaking(false)
            lastFrame = 0
            delta = MobileFrameDelta()
        } else {
            if (!valid()) return end("任务已变化，已结束语音")
            voice = newVoice()
            if (verified) voice.start()
        }
    }

    fun start(initiallyMuted: Boolean = false) {
        muted = initiallyMuted
        if (muted) voice.close()
        feedback("正在核验虚拟屏…")
        scope.launch {
            if (!valid()) return@launch end("任务或屏幕已变化，请重新选择")
            if (target.taskActive) {
                key=withContext(Dispatchers.IO) { runCatching { pool.controlKey(target.id) }.getOrNull() }
                if (key==null || !valid()) return@launch end("请回到发起任务的对话开启语音")
            } else if (!target.canReceiveTask(target)) return@launch end("当前屏幕还不能接收任务")
            verified = true
            if (!muted) voice.start()
            while (isActive) {
                if (!valid()) return@launch end("任务已结束或屏幕已变化，已关闭语音")
                val wait = if (!voice.streaming || key==null || controlChanging || expected.humanTakeover)
                    350L else pacer.waitMs(now())
                if (wait > 0) {
                    pacer.await(wait)
                    continue
                }
                try {
                    sample()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@launch end("取画面失败，已停止语音共享")
                }
            }
        }
    }
    private fun say(text:String) {
        if (muted || !valid()) return
        feedback(if (overlayValid == null) text else "正在回答")
        onSpeaking(true)
        voice.speak(text) { onSpeaking(false) }
    }
    private fun end(text:String) {
        if (closed) return
        close()
        ended(text)
    }
    fun close() {
        closed=true
        guidance.clear()
        retireLook()
        voice.close()
        scope.cancel()
    }

    private fun heard(text:String) {
        if (muted || !valid()) return
        onSpeaking(false)
        val slot=current() ?: return end("屏幕已关闭")
        val first=speechStart
        speechStart=null
        retireLook()
        val activeLang=ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
        val kind=MobileVoiceRules.parse(text, activeLang)
        pacer.speech(now(), 5_000)
        if (kind == MobileUtterance.END) return end("")
        if (!valid() || first!=null && !MobileVoiceRules.sameTurn(slot,first))
            return feedback("任务已变化，请重新说一次")
        val capability=key
        if (busy && (kind==MobileUtterance.STOP || kind==MobileUtterance.PAUSE)) {
            // Urgent commands invalidate unsent guidance. Wait only for the current atomic
            // handoff, then check its receipt and worker key before touching that surface.
            if (running==MobileUtterance.STOP || running==kind) return
            guidance.interrupt(kind)
            voice.interrupt()
            return feedback(if (guidance.priority==MobileUtterance.STOP) "正在停止任务" else "正在暂停任务")
        }
        if (controlChanging)
            return feedback("任务正在切换，未执行")
        when (kind) {
            MobileUtterance.END -> return end("")
            MobileUtterance.REJECT -> return feedback("未执行。请用文字核对，确认请求请点屏幕")
            MobileUtterance.LOOK -> return look(slot, capability)
            MobileUtterance.PROGRESS -> {
                val status=slot.lastStep.takeIf { it.isNotBlank() && !it.contains('「') }?.take(72)
                return say("第"+slot.index+"屏，"+(status ?: slot.overviewStatus()))
            }
            MobileUtterance.STOP -> if (capability==null) return end("已结束语音")
            MobileUtterance.PAUSE -> if (capability==null || slot.humanTakeover) return feedback("当前没有可暂停的任务")
            MobileUtterance.RESUME -> if (!slot.humanTakeover || !ownPause) return feedback("手动接管请在屏幕上点交回")
            MobileUtterance.STEER -> {
                if (capability!=null) slot.mobileGuidanceRejection(text)?.let { return feedback(it) }
                if (capability==null && !slot.canReceiveTask(slot)) return feedback("任务已变化，未发送")
                if (capability==null) app.workbenchRuntime.mobileScreens.composerStartRejection()?.let { return feedback(it) }
            }
        }
        if (busy) {
            if (running==MobileUtterance.STEER && kind==MobileUtterance.STEER && capability!=null &&
                guidance.offer(slot, capability, text, now())) return feedback("已排队，正在核对当前任务")
            return feedback("上一句仍在处理，本句未发送")
        }
        dispatch(kind, slot, capability, text)
    }

    private fun dispatchNext() {
        if (closed) return
        val priority=guidance.priority
        if (priority==null && !guidance.hasNotes()) return
        val slot=current()
        val cap=key
        if (slot==null || cap==null || !valid() || !MobileVoiceRules.sameTurn(slot,expected) || !slot.taskActive) {
            guidance.clear()
            return feedback("任务已变化，后续指令未发送")
        }
        if (priority!=null) {
            guidance.clear()
            if (priority==MobileUtterance.PAUSE && slot.humanTakeover) return
            return dispatch(priority, slot, cap, if (priority==MobileUtterance.STOP) "停止任务" else "暂停任务")
        }
        val note=guidance.poll(slot,cap,now()) ?: return feedback("补充已过期或当前步骤不支持，未发送")
        dispatch(MobileUtterance.STEER, note.slot, cap, note.text)
    }

    private fun dispatch(kind:MobileUtterance, slot:SlotView, capability:String?, text:String) {
        retireLook()
        running=kind
        changing=kind==MobileUtterance.PAUSE || kind==MobileUtterance.RESUME || capability==null
        feedback(if (overlayValid == null) text.take(80) else "正在核对当前任务")
        scope.launch {
            try {
                var newKey:String?=null
                val accepted=withContext(Dispatchers.IO) {
                    ensureActive()
                    val latest=current()
                    if (muted || !valid() || latest==null || !MobileVoiceRules.sameTurn(latest,slot) ||
                        (kind==MobileUtterance.STEER && guidance.priority!=null)) false
                    else when(kind) {
                        MobileUtterance.STOP -> capability!=null && pool.controlStop(slot.id,capability,slot)
                        MobileUtterance.PAUSE,MobileUtterance.RESUME -> capability!=null &&
                            pool.controlTakeover(slot.id,capability,kind==MobileUtterance.PAUSE,slot)
                        MobileUtterance.STEER -> if (capability!=null)
                            pool.controlSteer(slot.id,capability,text,slot)
                        else app.workbenchRuntime.mobileScreens.submitFromComposer(
                            slot,text,UUID.randomUUID().toString(),onBoundKey={ newKey=it })
                        else -> false
                    }
                }
                if (!accepted) {
                    if (guidance.priority==null) feedback("当前任务不接受这条指令，未自动重试")
                    return@launch
                }
                if (kind==MobileUtterance.STOP) return@launch end("已发送停止请求")
                if (changing) {
                    val next=current()
                    val expectedKey=capability ?: newKey
                    if (next==null || !bound(next) || !next.taskActive ||
                        next.controlEpoch!=slot.controlEpoch+1 || expectedKey==null ||
                        next.humanTakeover!=(kind==MobileUtterance.PAUSE) ||
                        withContext(Dispatchers.IO){ pool.controlKey(slot.id) }!=expectedKey ||
                        !valid() || current()?.let { MobileVoiceRules.sameTurn(it,next) }!=true)
                        return@launch end("已发送，任务状态变化，语音已关闭")
                    expected=next
                    onTarget(next)
                    key=expectedKey
                    ownPause=next.humanTakeover
                    lastFrame=0L
                    delta=MobileFrameDelta()
                }
                if (guidance.priority!=null) return@launch
                feedback(when(kind) {
                    MobileUtterance.PAUSE -> "已暂停 · 说「继续执行」交回"
                    MobileUtterance.RESUME -> "已交回 · 可以继续补充"
                    else -> if (overlayValid != null) "已发送补充指令"
                        else (if(capability==null)"已发送 · " else "已补充 · ")+text.take(65)
                })
            } catch (e:CancellationException) { throw e }
              catch (_:Exception) { end("未能核实操作，已停止语音，请查看任务状态") }
            finally {
                running=null
                changing=false
                dispatchNext()
            }
        }
    }

    private val lookHttp by lazy {
        SolSharedHttp.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(25, TimeUnit.SECONDS).build()
    }

    private fun owns(view: ViewCheck) = view.epoch==captureEpoch && view.key==key &&
        !controlChanging && valid() && current()?.let { MobileVoiceRules.sameView(it,view.slot) }==true

    // A frame number changes even while idle. Recheck the same surface and actual pixels
    // instead of assuming an answer still applies because the worker is unchanged.
    private suspend fun matches(view: ViewCheck): Boolean {
        if (!owns(view)) return false
        val same=withContext(Dispatchers.Default) {
            val bmp=runCatching { pool.copyCapsulePreview(view.slot,view.key,view.edge) }.getOrNull()
                ?: return@withContext false
            try { !view.reference.changed(grid(bmp)) } finally { bmp.recycle() }
        }
        return same && owns(view)
    }

    private fun answerLook(text: String) {
        val asked=pendingLook ?: return
        pendingLook=null
        lookJob=scope.launch {
            if (matches(asked)) say(text)
            else if (owns(asked)) feedback("画面已变化，未朗读旧内容")
        }
    }

    private fun look(slot: SlotView, capability: String?) {
        if (capability==null || !MobileVoiceRules.canRead(slot))
            return feedback("当前画面不可用，未读取")
        val live=ViewCheck(slot,capability,captureEpoch,delta,768)
        feedback("正在查看第 ${slot.index} 屏实时画面…")
        lookJob=scope.launch {
            val recent=voice.streaming && lastFrame>0 && now()-lastFrame<2_250
            val aligned=recent && matches(live) && live.reference===delta
            if (aligned && voice.describe()) {
                pendingLook=live
                return@launch
            }
            if (!owns(live)) return@launch
            val local=ViewCheck(slot,capability,live.epoch,MobileFrameDelta(),1080)
            // A stale streaming image is not consent for an additional provider call.
            val vision=if (recent && !aligned) null else withContext(Dispatchers.Default) {
                ShareVision.route(app.ccSwitch.explicitModuleProfile("vision"))
            }
            if (!owns(local)) return@launch
            val capture=withContext(Dispatchers.Default) {
                val bmp=runCatching { pool.copyCapsulePreview(slot,capability,1080) }.getOrNull()
                    ?: return@withContext null
                try {
                    local.reference.sent(grid(bmp))
                    val bytes=if (vision!=null) {
                        val out=ByteArrayOutputStream(64*1024)
                        if (bmp.compress(Bitmap.CompressFormat.JPEG,78,out)) out.toByteArray() else null
                    } else null
                    bytes to if (bytes==null) readText(bmp) else ""
                } finally { bmp.recycle() }
            } ?: return@launch feedback("没能获取当前画面")
            if (!owns(local)) return@launch
            val jpeg=capture.first
            if (vision!=null && jpeg!=null) {
                val reply=withContext(Dispatchers.IO) {
                    ensureActive()
                    runCatching {
                        val req=vision.request(emptyList(), "请用简短口语描述当前手机虚拟屏画面内容和当前所在页面，控制在80字以内。",jpeg)
                        vision.send(lookHttp.newCall(req))
                    }.getOrNull()
                }
                if (!owns(local)) return@launch
                if (reply?.ok==true && reply.text.isNotBlank()) {
                    if (matches(local)) say("第${slot.index}屏，"+reply.text.trim().take(240))
                    else if (owns(local)) feedback("画面已变化，未朗读旧内容")
                    return@launch
                }
            }
            // A failed vision request can fall back to the newest local frame. Do not
            // combine old OCR with the next page or issue another network request.
            val text=if (jpeg==null) capture.second else withContext(Dispatchers.Default) {
                val bmp=runCatching { pool.copyCapsulePreview(slot,capability,1080) }.getOrNull()
                    ?: return@withContext ""
                try {
                    local.reference.sent(grid(bmp))
                    readText(bmp)
                } finally { bmp.recycle() }
            }
            if (!matches(local)) {
                if (owns(local)) feedback("画面已变化，未朗读旧内容")
                return@launch
            }
            val latest=current() ?: return@launch
            say(buildLocalScreenSummary(latest.index,latest.overviewStatus(),latest.lastStep,text,latest.taskActive))
        }
    }

    private suspend fun readText(bmp: Bitmap) =
        runCatching { SpokenServices.ocr(bmp,Locale.getDefault().language) }.getOrDefault("")

    private fun grid(bmp: Bitmap): IntArray {
        val samples=IntArray(48*76)
        val line=IntArray(bmp.width)
        for (y in 0 until 76) {
            bmp.getPixels(line,0,bmp.width,0,y*bmp.height/76,bmp.width,1)
            for (x in 0 until 48) {
                val pixel=line[x*bmp.width/48]
                samples[y*48+x]=((pixel shr 16 and 255)*3+(pixel shr 8 and 255)*6+(pixel and 255))/10
            }
        }
        return samples
    }

    // Copy under the existing preview lease and release the Android bitmap immediately.
    // No extra ImageReader, no saved image history, no physical-display fallback.
    private suspend fun sample() {
        val slot=current() ?: return pacer.blocked(now())
        val cap=key ?: return pacer.blocked(now())
        if (!slot.contentReady || slot.humanTakeover || !slot.taskActive || !valid()) return pacer.blocked(now())
        val started=now()
        val epoch=captureEpoch
        val reference=delta
        val frame=withContext(Dispatchers.Default) {
            val b=pool.copyCapsulePreview(slot,cap,768) ?: return@withContext null
            try {
                val grid=grid(b)
                ensureActive()
                if (!reference.changed(grid)) grid to null
                else {
                    val out=ByteArrayOutputStream(64*1024)
                    if (!b.compress(Bitmap.CompressFormat.JPEG,74,out)) return@withContext null
                    grid to out.toByteArray()
                }
            } finally { b.recycle() }
        }
        // A new utterance or control transition invalidates even an already encoded frame.
        if (epoch!=captureEpoch) return
        val elapsed=now()-started
        if (frame==null || elapsed>=2_250 || !valid() || controlChanging || key!=cap ||
            !current().let { it!=null && MobileVoiceRules.sameView(it,slot) })
            return pacer.blocked(now())
        val bytes=frame.second
        if (bytes!=null) {
            if (!voice.frame(bytes)) {
                lastFrame=0L
                return pacer.blocked(now())
            }
            delta=MobileFrameDelta().apply { sent(frame.first) }
        }
        lastFrame=started
        pacer.checked(now(), now()-started, sent=bytes!=null)
    }
}
