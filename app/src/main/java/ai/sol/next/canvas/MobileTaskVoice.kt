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

/** Session lifetime is independent of preview frame recompositions. The consent is for
 * a specific virtual surface and the worker on it, never whichever tab has focus later. */
internal class MobileTaskVoice(
    private val app:SolNextApp,
    private val target:SlotView,
    private val profile:ProviderProfile?,
    private val feedback:(String)->Unit,
    private val ended:(String)->Unit,
    private val onLevels:(List<Float>)->Unit = {},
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
    private var expected=target
    private var key:String?=null
    private var changing=false
    private var ownPause=false
    private val delta=MobileFrameDelta()
    private var lastFrame=0L
    private var activeUntil=0L
    private var speechStart:SlotView?=null
    private var busy=false
    private var closed=false
    private val voice=MobileLiveTalk(app,profile,MobileLiveTalk.usesPhone(profile),::valid,
        feedback,::heard,::end,onAnswer={ if (valid() && !changing) say(it) },onBeginning={
            speechStart=current()
            activeUntil=now()+4_000
        },onLevels=onLevels)
    private fun now()=SystemClock.elapsedRealtime()
    private fun current()=pool.snapshot.value.slots.firstOrNull { it.id==target.id }
    private fun bound(v:SlotView)=v.id==target.id && v.displayId==target.displayId && v.displayId>0 &&
        v.previewEpoch==target.previewEpoch && v.backendMode=="shell_vd" && !v.isSecureProtected &&
        !v.waitingForConfirmation
    private fun valid():Boolean {
        val v=current() ?: return false
        return !closed && bound(v) && user!=null && user==app.auth.account.value?.let { it.uid to it.loggedInAtMs } &&
            thread==app.conversations.activeThreadId.value && app.bgHelper.connected.value &&
            app.session.appInForeground.value && (changing || MobileVoiceRules.sameTurn(v,expected))
    }

    fun start() {
        feedback("正在核验虚拟屏…")
        scope.launch {
            if (!valid()) return@launch end("任务或屏幕已变化，请重新选择")
            if (target.taskActive) {
                key=withContext(Dispatchers.IO) { runCatching { pool.controlKey(target.id) }.getOrNull() }
                if (key==null || !valid()) return@launch end("请回到发起任务的对话开启语音")
            } else if (!target.canReceiveTask(target)) return@launch end("当前屏幕还不能接收任务")
            voice.start()
            while (isActive) {
                if (!valid()) return@launch end("任务已结束或屏幕已变化，已关闭语音")
                if (voice.streaming && key!=null && !changing && !expected.humanTakeover) {
                    kotlin.runCatching { sample() }.onFailure {
                        if (it is CancellationException) throw it
                        end("取画面失败，已停止语音共享")
                    }
                }
                delay(if (!voice.streaming || key==null) 350 else if (now()<activeUntil) 650 else 1_800)
            }
        }
    }
    private fun say(text:String) { feedback(text); voice.speak(text) }
    private fun end(text:String) {
        if (closed) return
        close()
        ended(text)
    }
    fun close() {
        closed=true
        voice.close()
        scope.cancel()
    }

    private fun heard(text:String) {
        val slot=current() ?: return end("屏幕已关闭")
        val first=speechStart
        speechStart=null
        if (!valid() || changing || first!=null && !MobileVoiceRules.sameTurn(slot,first))
            return feedback("任务已变化，请重新说一次")
        val activeLang=ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
        val kind=MobileVoiceRules.parse(text, activeLang)
        activeUntil=now()+5_000
        val capability=key
        when (kind) {
            MobileUtterance.END -> return end("")
            MobileUtterance.REJECT -> return feedback("未执行。请用文字核对，确认请求请点屏幕")
            MobileUtterance.LOOK -> {
                if (voice.streaming && lastFrame>0 && now()-lastFrame<2_250 && voice.describe())
                    return feedback("正在看这块屏…")
                return describeScreenLocally(slot, capability)
            }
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
        if (busy && kind!=MobileUtterance.STOP) return feedback("上一句仍在处理，请稍后再说")
        busy=true
        changing=kind==MobileUtterance.PAUSE || kind==MobileUtterance.RESUME || capability==null
        feedback(text.take(80))
        scope.launch {
            try {
                var newKey:String?=null
                val accepted=withContext(Dispatchers.IO) {
                    ensureActive()
                    val latest=current()
                    if (!valid() || latest==null || !MobileVoiceRules.sameTurn(latest,slot)) false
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
                if (!accepted) return@launch feedback("当前任务不接受这条指令，未自动重试")
                if (kind==MobileUtterance.STOP) return@launch end("已发送停止请求")
                if (changing) {
                    val next=current()
                    val expectedKey=capability ?: newKey
                    if (next==null || !bound(next) || !next.taskActive ||
                        next.controlEpoch!=slot.controlEpoch+1 || expectedKey==null ||
                        next.humanTakeover!=(kind==MobileUtterance.PAUSE) ||
                        withContext(Dispatchers.IO){ pool.controlKey(slot.id) }!=expectedKey)
                        return@launch end("已发送，任务状态变化，语音已关闭")
                    expected=next
                    key=expectedKey
                    ownPause=next.humanTakeover
                    lastFrame=0L
                    speechStart=null
                }
                feedback(when(kind) {
                    MobileUtterance.PAUSE -> "已暂停 · 说「继续执行」交回"
                    MobileUtterance.RESUME -> "已交回 · 可以继续补充"
                    else -> (if(capability==null)"已发送 · " else "已补充 · ")+text.take(65)
                })
            } catch (e:CancellationException) { throw e }
              catch (_:Exception) { end("未能核实操作，已停止语音，请查看任务状态") }
            finally { busy=false; changing=false }
        }
    }

    private val lookHttp by lazy {
        SolSharedHttp.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(25, TimeUnit.SECONDS).build()
    }

    private fun describeScreenLocally(slot: SlotView, capability: String?) {
        feedback("正在查看第 ${slot.index} 屏实时画面…")
        scope.launch {
            val captured = withContext(Dispatchers.Default) {
                if (capability == null || !slot.contentReady || slot.isSecureProtected || !valid()) return@withContext null
                val bmp = runCatching { pool.copyCapsulePreview(slot, capability, 1080) }.getOrNull() ?: return@withContext null
                try {
                    val jpegOut = ByteArrayOutputStream(64 * 1024)
                    val jpeg = if (bmp.compress(Bitmap.CompressFormat.JPEG, 78, jpegOut)) jpegOut.toByteArray() else null
                    val vision = ShareVision.route(app.ccSwitch.explicitModuleProfile("vision"))
                    val ocr = if (vision == null) {
                        runCatching { SpokenServices.ocr(bmp, Locale.getDefault().language) }.getOrDefault("")
                    } else ""
                    Triple(vision, jpeg, ocr)
                } finally {
                    bmp.recycle()
                }
            }
            var visionAnswer: String? = null
            if (captured != null) {
                val (vision, jpeg, _) = captured
                if (vision != null && jpeg != null && valid() && !changing) {
                    val reply = withContext(Dispatchers.IO) {
                        runCatching {
                            val req = vision.request(emptyList(), "请用简短口语描述当前手机虚拟屏画面内容和当前所在页面，控制在80字以内。", jpeg)
                            vision.send(lookHttp.newCall(req))
                        }.getOrNull()
                    }
                    if (reply?.ok == true && reply.text.isNotBlank()) {
                        visionAnswer = reply.text.trim().take(240)
                    }
                }
            }
            val latest = current() ?: return@launch
            if (!valid() || changing || !MobileVoiceRules.sameTurn(latest, slot)) return@launch
            if (!visionAnswer.isNullOrBlank()) {
                say("第${latest.index}屏，$visionAnswer")
                return@launch
            }
            val fallbackOcr = captured?.third.orEmpty().ifBlank {
                if (capability != null && latest.contentReady && !latest.isSecureProtected && valid()) {
                    withContext(Dispatchers.Default) {
                        val bmp = runCatching { pool.copyCapsulePreview(latest, capability, 1080) }.getOrNull() ?: return@withContext ""
                        try {
                            runCatching { SpokenServices.ocr(bmp, Locale.getDefault().language) }.getOrDefault("")
                        } finally {
                            bmp.recycle()
                        }
                    }
                } else ""
            }
            if (!valid() || changing || !MobileVoiceRules.sameTurn(latest, slot)) return@launch
            val summary = buildLocalScreenSummary(
                screenIndex = latest.index,
                statusLabel = latest.overviewStatus(),
                lastStep = latest.lastStep,
                ocrText = fallbackOcr,
                taskActive = latest.taskActive,
            )
            say(summary)
        }
    }

    // Copy under the existing preview lease and release the Android bitmap immediately.
    // No extra ImageReader, no saved image history, no physical-display fallback.
    private suspend fun sample() {
        val slot=current() ?: return
        val cap=key ?: return
        if (!slot.contentReady || slot.humanTakeover || !slot.taskActive || !valid()) return
        val frame=withContext(Dispatchers.Default) {
            val b=pool.copyCapsulePreview(slot,cap,768) ?: return@withContext null
            try {
                val grid=IntArray(48*76)
                val line=IntArray(b.width)
                for (y in 0 until 76) {
                    b.getPixels(line,0,b.width,0,y*b.height/76,b.width,1)
                    for (x in 0 until 48) {
                        val pixel=line[x*b.width/48]
                        grid[y*48+x]=((pixel shr 16 and 255)*3+(pixel shr 8 and 255)*6+(pixel and 255))/10
                    }
                }
                if (!delta.changed(grid) && lastFrame>0) grid to null
                else {
                    val out=ByteArrayOutputStream(64*1024)
                    if (!b.compress(Bitmap.CompressFormat.JPEG,74,out)) return@withContext null
                    grid to out.toByteArray()
                }
            } finally { b.recycle() }
        } ?: return
        if (!valid() || changing || key!=cap || !current().let { it!=null && MobileVoiceRules.sameTurn(it,slot) }) return
        val bytes=frame.second
        if (bytes==null || voice.frame(bytes)) {
            delta.sent(frame.first)
            lastFrame=now()
        } else lastFrame=0L
    }
}
