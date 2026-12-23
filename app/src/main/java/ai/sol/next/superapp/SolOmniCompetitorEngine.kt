/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.ThreadMediaView
import ai.sol.next.office.PptThemeStyle
import ai.sol.next.office.SlideItem
import ai.sol.next.personal.SolNoticeListenerService
import ai.sol.next.personal.SolRoutine
import ai.sol.next.personal.SolRoutineReceiver
import ai.sol.next.personal.SolRoutineScheduler
import ai.sol.next.personal.SolRoutineStore
import ai.sol.next.pet.StarPetSkin
import ai.sol.next.settings.SolSettingsStore
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.AlarmClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * **Sol Omni Competitor Natural-Conversation Engine**
 *
 * 100% original Apache-2.0 clean-room orchestrator exposing ALL flagship capabilities of
 * RikkaHub, Nano Muse (Living Pet + Personal Assistant + Transparent Markdown Memory —
 * strictly keeping our scientist-breakthrough Virtual Screen execution core!), WPS AI / Kimi
 * Office Suite, NotebookLM Audio Podcast Overview, ChatGPT/Claude Memory & Tasks, and
 * Apple Intelligence / Xiaomi / Huawei OS assistants — triggered PURELY through natural voice
 * and text conversation with ZERO cluttered UI buttons.
 */
class SolOmniCompetitorEngine(private val app: SolNextApp) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var lastAssistantReplyText: String = ""

    fun rememberLastReply(text: String) {
        val clean = text.trim()
        if (clean.isNotBlank()) lastAssistantReplyText = clean.take(4000)
    }

    /**
     * Evaluates a natural-language user prompt against all RikkaHub, Nano Muse (Pet & Personal
     * Assistant), Office, Podcast, Memory, Schedule, WebDAV, MCP, RAG, and Macro capabilities.
     * Returns `true` if handled cleanly; `false` to continue down the regular chat/agent/vscreen pipeline.
     */
    suspend fun tryHandle(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val clean = task.trim()
        val low = clean.lowercase(Locale.ROOT)
        if (clean.isEmpty()) return false

        // ── 1. Voice Readout / Podcast Stop & Read-Last-Reply (RikkaHub TTS + NotebookLM) ──
        if (Regex("""^(别念了|停止朗读|停止播报|闭嘴|安静|stop\s+speaking|mute\s+tts)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            app.voiceSpeaker.stop()
            finishInstant(controller, t0, "tts", "✓ 已停止语音播报", "好的，已经安静啦。")
            return true
        }
        if (Regex("""^(朗读刚才那条|念一下刚才的回复|读一下刚才的|帮我念出来|read\s+aloud)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val txt = lastAssistantReplyText
            if (txt.isBlank()) {
                finishInstant(controller, t0, "tts", "暂无可朗读回复", "刚才还没有生成新的回复内容，先和我聊一句我就能为你朗读。")
            } else {
                app.voiceSpeaker.speak(txt, force = true)
                finishInstant(controller, t0, "tts", "🔊 正在语音朗读", "正在为你朗读刚才的内容，随时说「别念了」即可停止。")
            }
            return true
        }

        // ── 2. Living Pet Companion System (Clean-Room Nano Muse Pet — zero execution framework overlap!) ──
        if (tryHandleLivingPet(clean, low, controller, t0)) return true

        // ── 3. Transparent Markdown Memory (SOUL.md / USER.md / MEMORY.md / DAILY) + Encrypted Facts ──
        if (tryHandleMemoryAndDiary(clean, low, controller, t0)) return true

        // ── 4. Personal Assistant Morning/Daily Briefing + Proactive Care + Notifications + Clipboard ──
        if (tryHandlePersonalAssistant(clean, low, controller, t0)) return true

        // ── 5. Scheduled Autonomous Tasks, Recurring Routines & One-Shot Timers (ChatGPT Tasks / Manus) ──
        if (tryHandleSchedulesAndReminders(clean, low, controller, t0)) return true

        // ── 6. Custom Assistants & Prompt Templates (Clean-Room RikkaHub Assistants) ──
        if (tryHandleCustomAssistants(clean, low, controller, t0)) return true

        // ── 7. WebDAV Cloud Backup & Sync (Clean-Room RikkaHub WebDAV) ──
        if (tryHandleWebDavSync(clean, low, controller, t0)) return true

        // ── 8. MCP JSON-RPC 2.0 Streamable HTTP/SSE + GitHub Skill Import (Clean-Room RikkaHub MCP) ──
        if (tryHandleMcpAndGitHubSkill(clean, low, controller, t0)) return true

        // ── 9. Local RAG Knowledge Base (Clean-Room RikkaHub RAG) ──
        if (tryHandleLocalRag(clean, low, controller, t0)) return true

        // ── 10. Local Ollama / LM Studio Quick Connect (Clean-Room RikkaHub Local LLM) ──
        if (tryHandleLocalLlmPreset(clean, low, controller, t0)) return true

        // ── 11. Personal Macro Learning ("以后我说X就自动Y") ──
        if (tryHandlePersonalMacro(clean, controller, t0)) return true

        // ── 12. NotebookLM-Style Instant Audio Podcast Overview ("做成播客讲给我听") ──
        if (tryHandleAudioPodcast(clean, low, controller, t0)) return true

        // ── 13. Native Office Suite Generation (PPTX / DOCX / XLSX / PDF via SolOpenOfficeEngine) ──
        if (tryHandleOfficeGeneration(clean, low, controller, t0)) return true

        return false
    }

    // =========================================================================
    // 2. LIVING PET COMPANION SYSTEM (Clean-Room Nano Muse Pet Companion)
    // =========================================================================

    private fun tryHandleLivingPet(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Floating desktop pet toggle (drives real SolCapsuleOverlay!)
        if (Regex("""(打开|开启|显示|召唤)(悬浮宠物|桌面宠物|灵狐挂件|桌宠)""").containsMatchIn(clean)) {
            app.starPet.setFloatingPetEnabled(true)
            val pet = app.starPet.state.value
            app.markdownMemory.appendDailyEntry("宠物", "开启悬浮陪伴宠物（${pet.name} · ${pet.skin.labelZh}）")
            finishInstant(
                controller, t0, "pet", "🦊 悬浮宠物已开启",
                "已为你召唤悬浮伙伴 **${pet.name}**（${pet.skin.labelZh}）。如果尚未开启系统悬浮窗权限，请在设置中授权后即可跨应用贴边陪伴；随时说「隐藏悬浮宠物」可收起。",
            )
            return true
        }
        if (Regex("""(关闭|隐藏|收起)(悬浮宠物|桌面宠物|灵狐挂件|桌宠)""").containsMatchIn(clean)) {
            app.starPet.setFloatingPetEnabled(false)
            finishInstant(controller, t0, "pet", "✓ 悬浮宠物已收起", "已收起悬浮宠物，我依然在对话里随时陪着你。")
            return true
        }

        // Skin switching — require explicit pet/companion context (never hijack general sentences with "变成"+"猫"!)
        if (Regex("""(换.*皮肤|切换.*宠物|换个宠物|宠物换装|(?:把|让)?(?:宠物|灵宠|桌宠|小狐狸|你)(?:换|切|变)成)""").containsMatchIn(clean)) {
            val targetSkin = when {
                clean.contains("云豚") || clean.contains("水豚") -> StarPetSkin.CLOUD_CAPYBARA
                clean.contains("玄猫") || clean.contains("黑猫") || clean.contains("猫") -> StarPetSkin.OBSIDIAN_CAT
                clean.contains("水母") || clean.contains("浮光") -> StarPetSkin.LUMINA_JELLY
                clean.contains("灵狐") || clean.contains("狐狸") -> StarPetSkin.SPIRIT_FOX
                else -> null
            }
            if (targetSkin != null) {
                app.starPet.setSkin(targetSkin)
                app.markdownMemory.appendDailyEntry("宠物", "切换陪伴形象为 ${targetSkin.labelZh}")
                finishInstant(
                    controller, t0, "pet", "✨ 已换装 · ${targetSkin.labelZh}",
                    "已为你切换为 **${targetSkin.labelZh}**（${targetSkin.taglineZh}）！",
                )
                return true
            }
        }

        // Rename companion pet
        Regex("""(?:给宠物改名叫|宠物改名叫|以后叫你|给你起名叫)\s*[「『"'“]?([^「『"'”\s，。！？]{1,12})[」』"'”]?""").find(clean)?.let { m ->
            val newName = m.groupValues[1].trim()
            if (newName.isNotBlank()) {
                app.starPet.rename(newName)
                app.markdownMemory.updateSoul("用户把陪伴名称改为了「$newName」")
                finishInstant(controller, t0, "pet", "🦊 已改名 · $newName", "好呀，从现在起我就是 **$newName**，随时陪着你！")
                return true
            }
        }

        // Pet status overview
        if (Regex("""^(看看宠物状态|宠物状态|小狐狸状态|看看我的宠物|宠物面板)$""").matches(clean)) {
            val s = app.starPet.state.value
            val goalsText = if (s.goals.isEmpty()) "暂无活跃长期目标" else s.goals.take(4).joinToString("\n") { "- ${it.title}（${it.status.name}）" }
            val body = buildString {
                append("### 🦊 ${s.name} · ${s.skin.labelZh}\n")
                append("- **当前心情**：${s.mood.labelZh}（${s.mood.bubbleFor(s.name)}）\n")
                append("- **亲密度等级**：Lv.${s.level} · 经验 ${s.xp} XP · 连续陪伴 ${s.streakDays} 天\n")
                append("- **今日打卡**：喝水 ${s.waterCupsToday} 杯 · 专注 ${s.focusMinutesToday} 分钟 · 今日心情 ${s.todayMoodLabel.ifBlank { "尚未记录" }}\n")
                append("- **悬浮宠状态**：${if (s.floatingPetEnabled) "已开启" else "已收起"}\n\n")
                append("**长期陪伴目标**：\n$goalsText\n\n")
                append("> 直接对我说「摸摸头」「喂星尘」「喝水打卡」「陪我专注25分钟」「换云豚皮肤」「开启悬浮宠物」即可互动。")
            }
            finishInstant(controller, t0, "pet", "🦊 ${s.name} · Lv.${s.level}", body)
            return true
        }

        // Add companion goal
        Regex("""^(?:添加|新建|设定)(?:长期)?目标[:：]?\s*(.+)$""").find(clean)?.let { m ->
            val title = m.groupValues[1].trim()
            if (title.isNotBlank()) {
                val goal = app.starPet.addGoal(title = title)
                app.markdownMemory.appendDailyEntry("目标", "新增长期目标：${goal.title}")
                finishInstant(
                    controller, t0, "pet_goal", "🎯 已立下目标",
                    "已记录长期目标 **${goal.title}**！需要推进时直接让我用虚拟屏或联网帮你执行即可。",
                )
                return true
            }
        }

        // Direct interactive pet commands handled cleanly by SolStarPetStore.tryHandleCommand
        val isPetInteraction = Regex("""^(摸摸头|摸头|撸一撸|喂星尘|喂食|喂零食|喝水打卡|喝了一杯水|喝水了|陪我专注|开始专注|开启专注|结束专注|停止专注|记录心情|今天心情)""").containsMatchIn(clean)
        if (isPetInteraction) {
            val reply = app.starPet.tryHandleCommand(clean)
            if (!reply.isNullOrBlank()) {
                app.markdownMemory.appendDailyEntry("陪伴", "$clean → ${reply.take(80)}")
                finishInstant(controller, t0, "pet", "🦊 陪伴互动", reply)
                return true
            }
        }
        return false
    }

    // =========================================================================
    // 3. TRANSPARENT MARKDOWN MEMORY (SOUL.md / USER.md / MEMORY.md / DAILY)
    // =========================================================================

    private fun tryHandleMemoryAndDiary(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Explicit "记住..." -> encrypted SolPersonalFactsStore + transparent MEMORY.md
        Regex("""^(?:请?帮我)?记住[:：，,]?\s*(.+)$""").find(clean)?.let { m ->
            val content = m.groupValues[1].trim()
            if (content.length >= 2) {
                val saved = app.personalTwin.encryptedFactsStore.addFact(content, category = inferMemoryCategory(content))
                app.markdownMemory.syncMemoryMarkdownFromFacts(app.personalTwin.encryptedFactsStore.facts.value)
                app.markdownMemory.appendDailyEntry("记忆", "新增记忆：${saved.fact}")
                finishInstant(
                    controller, t0, "memory", "🧠 已写入长期记忆",
                    "记住啦：**${saved.fact}**（已加密保存并同步至 `MEMORY.md`，之后每次聊天都会自然记得）。",
                )
                return true
            }
        }

        // Explicit "忘掉..." / "删除记忆..."
        Regex("""^(?:忘掉|忘记|删除记忆)[:：，,]?\s*(.+)$""").find(clean)?.let { m ->
            val target = m.groupValues[1].trim()
            val store = app.personalTwin.encryptedFactsStore
            val hits = store.facts.value.filter { it.fact.contains(target, ignoreCase = true) }
            if (hits.isEmpty()) {
                finishInstant(controller, t0, "memory", "未找到匹配记忆", "记忆里没有找到包含「$target」的记录。")
            } else {
                hits.forEach { store.deleteFact(it.id) }
                app.markdownMemory.syncMemoryMarkdownFromFacts(
                    facts = store.facts.value,
                    removedFactTexts = hits.map { it.fact }.toSet(),
                )
                finishInstant(
                    controller, t0, "memory", "✓ 已遗忘 ${hits.size} 条记忆",
                    "已从长期记忆与 `MEMORY.md` 中删除 ${hits.size} 条与「$target」相关的记录。",
                )
            }
            return true
        }

        // View transparent Markdown memory files (SOUL.md / USER.md / MEMORY.md / DAILY)
        if (Regex("""(看看|查看|打开)(.*SOUL\.md|灵魂设定|你的人设)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            finishInstant(controller, t0, "memory", "📄 SOUL.md", app.markdownMemory.readSoul())
            return true
        }
        if (Regex("""(看看|查看|打开)(.*USER\.md|用户画像)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            finishInstant(controller, t0, "memory", "📄 USER.md", app.markdownMemory.readUser())
            return true
        }
        if (Regex("""(你记得我什么|查看记忆|看看.*记忆|打开.*MEMORY\.md|我的记忆)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            finishInstant(controller, t0, "memory", "📄 MEMORY.md", app.markdownMemory.readMemory())
            return true
        }
        if (Regex("""(看看今天日记|查看今天日志|今天的陪伴日志|打开.*DAILY)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            finishInstant(controller, t0, "diary", "📔 今日陪伴日志", app.markdownMemory.readTodayDaily())
            return true
        }

        // Edit SOUL.md / persona rule
        Regex("""^(?:改一下|修改|更新)(?:你的)?(?:灵魂设定|人设|SOUL\.md)[:：]?\s*(.+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val note = m.groupValues[1].trim()
            if (note.isNotBlank()) {
                app.markdownMemory.updateSoul(note)
                finishInstant(controller, t0, "memory", "✨ SOUL.md 已更新", "已将这条原则写入 `SOUL.md`：**$note**，接下来我会按你的偏好陪伴与回应。")
                return true
            }
        }

        // Write a daily diary entry
        Regex("""^(?:写一条?日记|记一条?日记|今日日记)[:：]?\s*(.+)$""").find(clean)?.let { m ->
            val note = m.groupValues[1].trim()
            if (note.isNotBlank()) {
                val f = app.markdownMemory.appendDailyEntry("日记", note)
                finishInstant(controller, t0, "diary", "📔 已写入今日日记", "已记入 `${f.name}`：**$note**。")
                return true
            }
        }

        return false
    }

    // =========================================================================
    // 4. PERSONAL ASSISTANT (Briefing / Proactive Care / Notices / Clipboard)
    // =========================================================================

    private suspend fun tryHandlePersonalAssistant(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Proactive care toggle
        if (Regex("""(开启|打开)(主动关心|主动提醒|个人助理提醒)""").containsMatchIn(clean)) {
            app.settings.setPersonalProactiveNotifications(true)
            app.personalTwin.proactive.start()
            finishInstant(controller, t0, "personal", "🔔 主动关心已开启", "已开启个人助理主动提醒（低电量、重要日程、后台任务完成与早安简报会适时提醒，23:00–07:00 自动静音免打扰）。")
            return true
        }
        if (Regex("""(关闭|停掉)(主动关心|主动提醒|个人助理提醒)""").containsMatchIn(clean)) {
            app.settings.setPersonalProactiveNotifications(false)
            finishInstant(controller, t0, "personal", "✓ 主动关心已关闭", "已关闭主动通知推送，随时说「开启主动关心」可恢复。")
            return true
        }

        // Morning / Daily Personal Assistant Briefing
        if (Regex("""^(早安简报|今日简报|每天简报|给我做个今日汇总|今天的安排|个人助理简报)$""").matches(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "briefing", target = "☀️ 正在汇总今日个人简报…"), totalEstimate = 2)
            val pet = app.starPet.state.value
            val routines = app.routineStore.routines.value.filter { it.enabled }
            val factsCount = app.personalTwin.encryptedFactsStore.facts.value.size
            val latestNotice = SolNoticeListenerService.peekLatestNoticeHint().ifBlank { "暂无新通知" }
            val replyable = SolNoticeListenerService.listReplyableSenders()
            val dateLabel = SimpleDateFormat("yyyy年MM月dd日 EEEE HH:mm", Locale.CHINA).format(Date())
            val newsRes = runCatching { app.searchEngine.search("今日热点要闻") }.getOrNull()
            val headlines = newsRes?.hits?.take(3)?.joinToString("\n") { "- **${it.title}**" }.orEmpty()

            val report = buildString {
                append("### ☀️ 今日个人简报 · $dateLabel\n")
                append("> ${app.starPet.circadianGreeting()}\n\n")
                append("**📱 消息与通知**\n")
                append("- 最新动态：$latestNotice\n")
                if (replyable.isNotEmpty()) append("- 可直接回复联系人：${replyable.take(5).joinToString("、")}\n")
                append("\n**⏰ 自动定时任务（${routines.size} 项启用中）**\n")
                if (routines.isEmpty()) {
                    append("- 暂无定时任务（直接说「每天早上8点自动搜AI新闻总结给我」即可创建）\n")
                } else {
                    routines.take(5).forEach { r -> append("- `${r.formattedTime()}` · **${r.title}**（${r.badgeLabel()}）\n") }
                }
                append("\n**🦊 陪伴状态与长期记忆**\n")
                append("- ${pet.name}：${pet.mood.labelZh} · 今日喝水 ${pet.waterCupsToday} 杯 · 专注 ${pet.focusMinutesToday} 分钟 · 长期记忆 $factsCount 条\n")
                if (headlines.isNotBlank()) {
                    append("\n**🌐 今日实时速览**\n$headlines\n")
                }
            }
            app.markdownMemory.appendDailyEntry("简报", "生成今日个人简报")
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "briefing", target = "✓ 简报已生成", durationMs = elapsedMs(t0)))
            controller.finish("done", LocalizedText.literal(report))
            return true
        }

        // Notification recap ("刚才谁发消息了 / 看看未读通知")
        if (Regex("""(刚才谁.*发消息|看看未读通知|总结.*通知|最近有什么通知|谁给我发了消息)""").containsMatchIn(clean)) {
            val latest = SolNoticeListenerService.peekLatestNoticeHint()
            val senders = SolNoticeListenerService.listReplyableSenders()
            val msg = buildString {
                append("### 🔔 最近通知动态\n")
                append("- 最新一条：${latest.ifBlank { "暂未捕捉到新通知（请确认已开启通知使用权）" }}\n")
                if (senders.isNotEmpty()) {
                    append("- 当前可零界面直回联系人：**${senders.joinToString("、")}**\n")
                    append("> 直接对我说「回复 ${senders.first()}：马上到」即可无需切应用秒回。")
                }
            }
            finishInstant(controller, t0, "notice", "🔔 通知速览", msg)
            return true
        }

        // Clipboard smart read ("读一下剪贴板 / 总结剪贴板 / 翻译剪贴板")
        if (Regex("""(剪贴板|剪切板|刚复制的)""").containsMatchIn(clean) &&
            Regex("""(读一下|看看|内容|翻译|总结|润色)""").containsMatchIn(clean)
        ) {
            val clipText = readClipboardSafely()
            if (clipText.isBlank()) {
                finishInstant(controller, t0, "clipboard", "剪贴板为空", "当前剪贴板里没有文字内容（Android 限制后台读取，请确保已复制文字后回到本界面再试）。")
                return true
            }
            if (Regex("""(读一下|看看|内容)""").containsMatchIn(clean) && !Regex("""(翻译|总结|润色)""").containsMatchIn(clean)) {
                finishInstant(controller, t0, "clipboard", "📋 剪贴板内容", "剪贴板里的内容如下：\n\n> ${clipText.take(1500)}")
                return true
            }
            controller.updateStep(RunStepView(index = 0, state = "active", op = "clipboard", target = "📋 正在处理剪贴板文字…"), totalEstimate = 1)
            val action = when {
                clean.contains("翻译") -> "请将以下内容自然准确地翻译成中文（如本来是中文则翻译成地道英文）："
                clean.contains("润色") -> "请润色以下文字，使其更得体、简洁、有感染力："
                else -> "请用3-5条要点总结以下内容的核心信息："
            }
            val llmOut = callLowEffortChat("$action\n\n${clipText.take(3000)}")
            val out = llmOut ?: "已读取剪贴板（共 ${clipText.length} 字）：\n\n${clipText.take(1000)}\n\n（配置云端或试用模型后可直接智能${if (clean.contains("翻译")) "翻译" else "总结"}。）"
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "clipboard", target = "✓ 剪贴板处理完成", durationMs = elapsedMs(t0)))
            controller.finish("done", LocalizedText.literal(out))
            return true
        }

        return false
    }

    // =========================================================================
    // 5. SCHEDULED AUTONOMOUS TASKS & REMINDERS (ChatGPT Tasks / Manus)
    // =========================================================================

    private fun tryHandleSchedulesAndReminders(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // List routines
        if (Regex("""(看看|查看)(我的)?(定时任务|自动任务|提醒列表|日程任务)""").containsMatchIn(clean)) {
            val list = app.routineStore.routines.value
            val body = if (list.isEmpty()) {
                "当前还没有定时任务。直接说「每天早上8点自动搜AI新闻总结给我」或「15分钟后提醒我关火」即可创建。"
            } else {
                "### ⏰ 定时自动任务（共 ${list.size} 项）\n" +
                    list.joinToString("\n") { r ->
                        "- ${if (r.enabled) "🟢" else "⚪"} **${r.title}** · `${r.formattedTime()}` · ${r.badgeLabel()}\n  任务：${r.prompt.take(60)}"
                    } + "\n\n> 说「关闭 某任务名」或「删除 某任务名」即可管理。"
            }
            finishInstant(controller, t0, "schedule", "⏰ 定时任务列表", body)
            return true
        }

        // Disable / cancel a scheduled routine
        Regex("""^(?:关闭|取消|删掉|删除)(?:定时)?(?:任务|提醒)\s*[:：]?\s*(.+)$""").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            val match = app.routineStore.routines.value.firstOrNull {
                it.title.contains(q, true) || it.prompt.contains(q, true)
            }
            if (match != null) {
                if (clean.startsWith("删")) {
                    app.routineStore.delete(match.id)
                } else {
                    app.routineStore.toggle(match.id, false)
                }
                SolRoutineScheduler.cancel(app, match.id)
                finishInstant(controller, t0, "schedule", "✓ 已取消定时任务", "已停用定时任务 **${match.title}**（`${match.formattedTime()}`）。")
                return true
            }
        }

        // One-shot countdown reminder ("15分钟后提醒我关火" / "1小时后提醒我开会") -> real Android Timer + AlarmManager fallback!
        Regex("""(\d{1,3})\s*(分钟|小时|秒钟?)(?:后|以后)提醒我(.+)""").find(clean)?.let { m ->
            val num = m.groupValues[1].toIntOrNull()?.coerceIn(1, 720) ?: 10
            val unit = m.groupValues[2]
            val what = m.groupValues[3].trim()
            val seconds = when {
                unit.startsWith("小时") -> num * 3600
                unit.startsWith("分钟") -> num * 60
                else -> num
            }
            val startedTimer = runCatching {
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    putExtra(AlarmClock.EXTRA_MESSAGE, what.take(48))
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val resolved = intent.resolveActivity(app.packageManager) != null
                if (!resolved) return@runCatching false
                app.startActivity(intent)
                true
            }.getOrDefault(false)
            // Always provide a real fallback via exact-timestamp AlarmManager / SolRoutineScheduler when system Clock timer fails!
            var fallbackScheduled = false
            var targetTimeLabel = ""
            if (!startedTimer) {
                val nowMs = System.currentTimeMillis()
                val targetAtMs = nowMs + seconds.toLong() * 1_000L
                val targetCal = Calendar.getInstance().apply { timeInMillis = targetAtMs }
                val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
                val sameDay = targetCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
                    targetCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
                val fmtPattern = if (sameDay) "HH:mm:ss" else "MM-dd HH:mm:ss"
                targetTimeLabel = SimpleDateFormat(fmtPattern, Locale.US).format(Date(targetAtMs))
                val oneShot = SolRoutine(
                    id = "tmr_${UUID.randomUUID().toString().take(8)}",
                    title = "倒计时提醒：${what.take(18)}",
                    prompt = "提醒我：$what",
                    hour = targetCal.get(Calendar.HOUR_OF_DAY),
                    minute = targetCal.get(Calendar.MINUTE),
                    repeatDaily = false,
                    enabled = true,
                    nextTriggerAtMs = targetAtMs,
                )
                val up = app.routineStore.upsert(oneShot)
                if (up is SolRoutineStore.UpsertResult.Saved) {
                    fallbackScheduled = scheduleExactCountdownFallback(up.routine, targetAtMs, nowMs)
                }
            }
            app.markdownMemory.appendDailyEntry("提醒", "${num}${unit}后提醒：$what")
            if (!startedTimer && !fallbackScheduled) {
                controller.updateStep(RunStepView(index = 0, state = "failed", op = "timer", target = "无法设置系统倒计时与闹钟提醒", durationMs = elapsedMs(t0)))
                controller.finish("failed", LocalizedText.literal("当前系统时钟未响应倒计时请求，且未能注册应用内定时闹钟，请检查闹钟权限后重试。"))
                return true
            }
            val detailSuffix = if (startedTimer) {
                "（已调用系统时钟倒计时，准点响铃）"
            } else {
                "（系统时钟未支持静默倒计时，已自动转为 Sol 定时闹钟兜底，将于 **$targetTimeLabel** 准时通知提醒）"
            }
            finishInstant(
                controller, t0, "timer", "⏱️ 倒计时提醒已设好",
                "已为你设好 **${num}${unit}** 后提醒：**$what**$detailSuffix。",
            )
            return true
        }

        // Daily scheduled autonomous task ("每天早上8点30自动搜AI新闻总结给我")
        Regex("""每天(?:早上|上午|中午|下午|晚上)?(\d{1,2})[点:：](\d{1,2})?分?(?:自动|帮我|给我)?(.+)""").find(clean)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: 8
            val minute = m.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
            if ((clean.contains("下午") || clean.contains("晚上")) && hour in 1..11) hour += 12
            hour = hour.coerceIn(0, 23)
            val prompt = m.groupValues[3].trim()
            if (prompt.length >= 2) {
                val routine = SolRoutine(
                    id = "rt_${UUID.randomUUID().toString().take(8)}",
                    title = prompt.take(18),
                    prompt = prompt,
                    hour = hour,
                    minute = minute,
                    repeatDaily = true,
                    enabled = true,
                )
                return when (val res = app.routineStore.upsert(routine)) {
                    is SolRoutineStore.UpsertResult.Saved -> {
                        SolRoutineScheduler.schedule(app, res.routine)
                        app.markdownMemory.appendDailyEntry("定时任务", "新增每日 ${res.routine.formattedTime()}：${res.routine.prompt}")
                        finishInstant(
                            controller, t0, "schedule", "⏰ 每日定时任务已生效",
                            "已创建每日定时自动任务：\n- **时间**：每天 `${res.routine.formattedTime()}`\n- **执行内容**：${res.routine.prompt}\n\n到点后 Sol 会在后台自动完成并通知你。",
                        )
                        true
                    }
                    is SolRoutineStore.UpsertResult.Rejected -> {
                        finishInstant(controller, t0, "schedule", "安全拦截", "出于安全保护，未能创建该定时任务：${res.reason}")
                        true
                    }
                }
            }
        }

        // Interval autonomous task ("每2小时帮我查一次金价")
        Regex("""每(\d{1,2})\s*(小时|分钟)(?:自动|帮我|给我)?(.+)""").find(clean)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()?.coerceIn(1, 24) ?: 2
            val unit = m.groupValues[2]
            val intervalMin = if (unit == "小时") n * 60 else n.coerceAtLeast(15)
            val prompt = m.groupValues[3].trim()
            if (prompt.length >= 2) {
                val cal = Calendar.getInstance()
                val routine = SolRoutine(
                    id = "rt_${UUID.randomUUID().toString().take(8)}",
                    title = prompt.take(18),
                    prompt = prompt,
                    hour = cal.get(Calendar.HOUR_OF_DAY),
                    minute = cal.get(Calendar.MINUTE),
                    repeatDaily = true,
                    enabled = true,
                    mode = SolRoutine.MODE_GOAL,
                    intervalMinutes = intervalMin,
                )
                return when (val res = app.routineStore.upsert(routine)) {
                    is SolRoutineStore.UpsertResult.Saved -> {
                        SolRoutineScheduler.schedule(app, res.routine)
                        finishInstant(
                            controller, t0, "schedule", "🔄 循环监测任务已生效",
                            "已开启循环自动任务（**${res.routine.formattedTime()}**）：${res.routine.prompt}。",
                        )
                        true
                    }
                    is SolRoutineStore.UpsertResult.Rejected -> {
                        finishInstant(controller, t0, "schedule", "安全拦截", res.reason)
                        true
                    }
                }
            }
        }

        return false
    }

    /**
     * Arms a one-shot countdown fallback at the EXACT [targetAtMs] (preserving full date & seconds)
     * without truncating into an hour:minute daily schedule.
     */
    private fun scheduleExactCountdownFallback(
        routine: SolRoutine,
        targetAtMs: Long,
        nowMs: Long,
    ): Boolean {
        if (targetAtMs > nowMs + 60_000L) {
            return SolRoutineScheduler.schedule(
                context = app,
                routine = routine,
                nowMs = nowMs,
                preserveFutureTrigger = true,
            ) != null
        }
        val am = app.getSystemService(AlarmManager::class.java) ?: return false
        val intent = Intent(app, SolRoutineReceiver::class.java).apply {
            action = SolRoutineScheduler.ACTION_RUN_ROUTINE
            putExtra(SolRoutineScheduler.EXTRA_ROUTINE_ID, routine.id)
        }
        val pending = PendingIntent.getBroadcast(
            app,
            SolRoutineScheduler.requestCodeFor(routine.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        val armed = if (canExact) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAtMs, pending)
                true
            }.getOrDefault(false)
        } else {
            false
        } || runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAtMs, pending)
            true
        }.getOrDefault(false)
        if (armed) {
            runCatching { app.routineStore.updateNextTriggerAt(routine.id, targetAtMs) }
            SolRoutineScheduler.ensureWatchdogScheduled(app, anyEnabled = true)
        }
        return armed
    }

    // =========================================================================
    // 6. CUSTOM ASSISTANTS & TEMPLATE VARIABLES (Clean-Room RikkaHub)
    // =========================================================================

    private fun tryHandleCustomAssistants(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (Regex("""(看看|查看)(我的)?(助手列表|所有助手|角色列表|智能体列表)""").containsMatchIn(clean)) {
            val active = app.personaAssistants.activeProfile()
            val list = app.personaAssistants.profiles.value
            val body = buildString {
                append("### 🎭 助手角色库（当前：**${active.name}**）\n")
                list.forEach { p ->
                    val mark = if (p.id == active.id) "✦ " else "• "
                    append("$mark**${p.name}**（温度 `${p.temperature}`）— ${p.roleSummary}\n")
                }
                append("\n> 支持动态模板变量：`{{model_name}}`、`{{cur_datetime}}`、`{{device}}`、`{{memory}}`。\n")
                append("> 直接说「切换助手 首席架构师」或「新建助手 健身教练：你是专业减脂教练…」即可。")
            }
            finishInstant(controller, t0, "assistant", "🎭 助手列表（${list.size}）", body)
            return true
        }

        if (Regex("""^(恢复默认助手|切回默认助手|重置助手)$""").matches(clean)) {
            val def = app.personaAssistants.resetToDefault()
            finishInstant(controller, t0, "assistant", "✓ 已切回 ${def.name}", "已恢复为默认全能助手 **${def.name}**。")
            return true
        }

        Regex("""^(?:新建|创建|添加)(?:一个)?(?:叫)?[「『"'“]?([^「『"'”：:\s]{1,24})[」』"'”]?(?:的)?助手[，,：:\s]*(?:提示词是|设定是|人设是)?[:：]?\s*(.+)$""").find(clean)?.let { m ->
            val name = m.groupValues[1].trim()
            val prompt = m.groupValues[2].trim()
            val created = app.personaAssistants.upsertCustomAssistant(name = name, systemPrompt = prompt, activateImmediately = true)
            finishInstant(
                controller, t0, "assistant", "✨ 已创建并切换 · ${created.name}",
                "已创建自定义助手 **${created.name}** 并立即生效（支持 `{{cur_datetime}}` / `{{model_name}}` / `{{memory}}` 动态变量）。现在直接聊天就会以该角色回复，随时说「恢复默认助手」可切回。",
            )
            return true
        }
        Regex("""^(?:新建助手|创建助手)\s+([^：:\s]{1,24})\s*[:：]\s*(.+)$""").find(clean)?.let { m ->
            val name = m.groupValues[1].trim()
            val prompt = m.groupValues[2].trim()
            val created = app.personaAssistants.upsertCustomAssistant(name = name, systemPrompt = prompt, activateImmediately = true)
            finishInstant(
                controller, t0, "assistant", "✨ 已创建并切换 · ${created.name}",
                "已创建并切换到 **${created.name}**！随时说「恢复默认助手」即可切回。",
            )
            return true
        }

        Regex("""^(?:切换助手|切换成|换个助手|用)\s*[「『"'“]?([^「『"'”\s]{2,20})[」』"'”]?(?:助手|模式)?$""").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            val hit = app.personaAssistants.selectByNameOrId(q)
            if (hit != null) {
                finishInstant(
                    controller, t0, "assistant", "🎭 已切换 · ${hit.name}",
                    "已切换到 **${hit.name}**（${hit.roleSummary}）。接下来我会以这个身份和你对话。",
                )
                return true
            }
        }

        return false
    }

    // =========================================================================
    // 7. WEBDAV CLOUD BACKUP & SYNC (Clean-Room RikkaHub WebDAV)
    // =========================================================================

    private suspend fun tryHandleWebDavSync(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (!low.contains("webdav") && !clean.contains("坚果云")) return false

        // Configure WebDAV URL + user + pass
        val urlMatch = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(clean)
        if (urlMatch != null && (clean.contains("配置") || clean.contains("设置") || clean.contains("绑定"))) {
            val url = urlMatch.value
            val user = Regex("""(?:账号|用户名|user|username)\s*[:：=]?\s*(\S+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1).orEmpty()
            val pass = Regex("""(?:密码|应用密码|pass|password)\s*[:：=]?\s*(\S+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1).orEmpty()
            val (ok, msg) = app.cloudSync.configure(url, user, pass)
            finishInstant(controller, t0, "webdav", if (ok) "☁️ WebDAV 已加密配置" else "配置未完成", msg)
            return true
        }

        if (Regex("""(恢复|拉取|下载|还原)""").containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "webdav", target = "☁️ 正在从 WebDAV 恢复…"), totalEstimate = 1)
            val (ok, msg) = app.cloudSync.restoreNow()
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "webdav", target = if (ok) "✓ 恢复成功" else "恢复失败", durationMs = elapsedMs(t0)))
            controller.finish(if (ok) "done" else "failed", LocalizedText.literal(msg))
            return true
        }

        if (Regex("""(备份|同步|上传)""").containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "webdav", target = "☁️ 正在加密备份到 WebDAV…"), totalEstimate = 1)
            val (ok, msg) = app.cloudSync.backupNow()
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "webdav", target = if (ok) "✓ 备份完成" else "备份失败", durationMs = elapsedMs(t0)))
            controller.finish(if (ok) "done" else "failed", LocalizedText.literal(msg))
            return true
        }

        finishInstant(controller, t0, "webdav", "☁️ WebDAV 状态", app.cloudSync.statusSummary())
        return true
    }

    // =========================================================================
    // 8. MCP JSON-RPC 2.0 STREAMABLE HTTP/SSE + GITHUB SKILL IMPORTER
    // =========================================================================

    private suspend fun tryHandleMcpAndGitHubSkill(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // GitHub SKILL.md / .sol.md direct import
        if (low.contains("github.com") && Regex("""(导入|安装|加载).*(技能|skill)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val url = Regex("""https?://\S+""").find(clean)?.value.orEmpty()
            if (url.isNotBlank()) {
                controller.updateStep(RunStepView(index = 0, state = "active", op = "skill", target = "📦 正在从 GitHub 导入技能…"), totalEstimate = 1)
                val (ok, msg) = app.mcpClient.importSkillFromGitHubUrl(url)
                controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "skill", target = if (ok) "✓ 导入成功" else "导入失败", durationMs = elapsedMs(t0)))
                controller.finish(if (ok) "done" else "failed", LocalizedText.literal(msg))
                return true
            }
        }

        if (!low.contains("mcp")) return false

        // Connect MCP server
        val urlMatch = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(clean)
        if (urlMatch != null && Regex("""(连接|接入|添加|绑定)""").containsMatchIn(clean)) {
            val token = Regex("""(?:token|密钥|bearer)\s*[:：=]?\s*(\S+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1).orEmpty()
            controller.updateStep(RunStepView(index = 0, state = "active", op = "mcp", target = "🔌 正在握手 MCP Streamable HTTP / SSE…"), totalEstimate = 1)
            val (ok, msg) = app.mcpClient.connectAndDiscover(endpointUrl = urlMatch.value, bearerToken = token)
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "mcp", target = if (ok) "✓ MCP 已接入" else "连接失败", durationMs = elapsedMs(t0)))
            controller.finish(if (ok) "done" else "failed", LocalizedText.literal(msg))
            return true
        }

        // Call MCP tool
        Regex("""(?:调用|执行)\s*mcp\s*(?:工具)?\s*([a-zA-Z0-9_\-./]+)(?:\s+(\{[\s\S]*\}))?""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val toolName = m.groupValues[1].trim()
            val argsJson = m.groupValues[2].trim().ifBlank { "{}" }
            controller.updateStep(RunStepView(index = 0, state = "active", op = "mcp", target = "🔌 调用 MCP 工具 `$toolName`…"), totalEstimate = 1)
            val (ok, msg) = app.mcpClient.callTool(toolName, argsJson)
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "mcp", target = if (ok) "✓ 工具返回" else "调用失败", durationMs = elapsedMs(t0)))
            controller.finish(if (ok) "done" else "failed", LocalizedText.literal(msg))
            return true
        }

        // List MCP tools/servers
        if (Regex("""(查看|看看|列出).*(mcp|工具)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val list = app.mcpClient.listServers()
            val body = if (list.isEmpty()) {
                "当前还没有接入远程 MCP 服务。直接说：`连接 MCP 服务 https://你的mcp地址`（支持 Streamable HTTP、SSE 与 Bearer OAuth）即可自动发现并调用工具。"
            } else {
                "### 🔌 已接入 MCP 服务（${list.size} 个）\n" + list.joinToString("\n") { s ->
                    "- **${s.name}** (`${s.url}`) — ${s.tools.size} 个工具：${s.tools.take(5).joinToString("、") { "`${it.name}`" }}"
                }
            }
            finishInstant(controller, t0, "mcp", "🔌 MCP 服务列表", body)
            return true
        }

        return false
    }

    // =========================================================================
    // 9. LOCAL RAG KNOWLEDGE BASE (Clean-Room RikkaHub RAG)
    // =========================================================================

    private suspend fun tryHandleLocalRag(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (!clean.contains("知识库") && !low.contains("rag")) return false

        val clearKbNegationOrQuestion = Regex(
            """(不要|别|不能|不可|勿|无需|不用|停止|千万别|怎么|如何|能否|能不能|可以吗|是不是|为什么|为何|吗|呢|[?？])""",
        )
        val clearKbImperative = Regex(
            """^(?:请?帮我|给我|替我|请)?(?:立刻|马上|立即|现在)?(?:清空|清除|重置)(?:一下)?(?:我的|全部|所有|本机|本地)?(?:知识库|rag(?:\s*知识库)?)[。！!]?$""",
            RegexOption.IGNORE_CASE,
        )
        if (!clearKbNegationOrQuestion.containsMatchIn(clean) && clearKbImperative.matches(clean)) {
            val n = app.localRag.clearAll()
            finishInstant(controller, t0, "rag", "✓ 知识库已清空", "已清空本机知识库（共移除 $n 份文档）。")
            return true
        }

        if (Regex("""(看看|查看)(我的)?知识库""").containsMatchIn(clean)) {
            val docs = app.localRag.listDocuments()
            val body = if (docs.isEmpty()) {
                "本机知识库目前为空。你可以直接把 `.docx / .xlsx / .pptx / .epub / .pdf / .md` 分享给我，或者对我说「把这段加入知识库：…」，之后聊天就会自动检索引用。"
            } else {
                "### 📚 本机知识库（${docs.size} 份文档 · 本地 BM25 极速检索）\n" +
                    docs.joinToString("\n") { d -> "- **${d.title}**（`${d.sourceKind}` · ${d.charCount} 字 · ${d.chunks.size} 片段）" }
            }
            finishInstant(controller, t0, "rag", "📚 本机知识库", body)
            return true
        }

        // Ingest latest file from Sol File Assistant or inline text into RAG
        Regex("""(?:把这段|将这段|把下面内容)?(?:加入|存入|写入)知识库[:：]?\s*([\s\S]+)""").find(clean)?.let { m ->
            val noteText = m.groupValues[1].trim()
            if (noteText.length >= 6) {
                val doc = app.localRag.addNote(title = noteText.take(18), rawText = noteText, sourceKind = "note")
                finishInstant(controller, t0, "rag", "📚 已写入知识库", "已将 **${doc.title}** 加入本机知识库（${doc.chunks.size} 个语义片段），后续提问会自动检索引用。")
                return true
            }
        }
        if (Regex("""(把刚才的文件|把最新文件|把这份文件)加入知识库""").containsMatchIn(clean)) {
            val latestDoc = app.fileAssistant.files.value.firstOrNull { it.folder == "docs" || it.folder == "downloads" }
            if (latestDoc == null) {
                finishInstant(controller, t0, "rag", "未找到最近文档", "还没有导入过文档文件，先从其他 App 分享文档给 Sol 或生成一份文档即可。")
                return true
            }
            val (ok, msg) = app.localRag.ingestFile(File(latestDoc.filePath), latestDoc.name)
            finishInstant(controller, t0, "rag", if (ok) "📚 文档已入库" else "解析失败", msg)
            return true
        }

        // Explicit RAG search
        Regex("""(?:在知识库里?搜|知识库检索|查知识库)[:：]?\s*(.+)""").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            val hits = app.localRag.search(q, topK = 4)
            val body = if (hits.isEmpty()) {
                "本机知识库里暂时没有匹配「$q」的片段。"
            } else {
                "### 📚 知识库命中（${hits.size} 条）\n" +
                    hits.joinToString("\n\n") { h -> "**【${h.docTitle}】**\n> ${h.snippet}" }
            }
            finishInstant(controller, t0, "rag", "📚 知识库命中 ${hits.size} 条", body)
            return true
        }

        return false
    }

    // =========================================================================
    // 10. LOCAL OLLAMA / LM STUDIO QUICK CONNECT (RikkaHub Local Models)
    // =========================================================================

    private fun tryHandleLocalLlmPreset(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (!Regex("""(连接|切换|配置|启用).*(ollama|lm\s*studio|本地模型)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return false
        }
        val isLmStudio = low.contains("lm studio") || low.contains("lmstudio")
        val urlMatch = Regex("""https?://\S+""").find(clean)?.value
        val baseUrl = urlMatch ?: if (isLmStudio) "http://127.0.0.1:1234/v1" else "http://127.0.0.1:11434/v1"
        val modelMatch = Regex("""(?:模型|model)\s*[:：=]?\s*([a-zA-Z0-9._:/-]+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
        val model = modelMatch ?: if (isLmStudio) "local-model" else "qwen2.5:7b"
        val name = if (isLmStudio) "LM Studio 本地" else "Ollama 本地"
        app.ccSwitch.upsertProfile(
            id = if (isLmStudio) "local_lmstudio" else "local_ollama",
            name = name,
            kind = if (isLmStudio) "lmstudio" else "ollama",
            category = "chat",
            baseUrl = baseUrl,
            protocol = "openai_compatible",
            apiKey = "ollama",
            chatModel = model,
            imageModel = "",
            videoModel = "",
            activateFor = "chat",
        )
        finishInstant(
            controller, t0, "local_llm", "🖥️ 已切至 $name",
            "已切换至 **$name**（`$baseUrl`，默认模型 `$model`）。确保本机或局域网服务已运行，现在直接对话即可零云端费用本地推理！",
        )
        return true
    }

    // =========================================================================
    // 11. NATURAL PERSONAL MACRO LEARNING ("以后我说'下班了'就自动...")
    // =========================================================================

    private fun tryHandlePersonalMacro(
        clean: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        Regex("""^(?:以后|下次)?我说[「『"'“]?([^「『"'”\s，,]{2,14})[」』"'”]?就(?:自动|帮我)(.+)$""").find(clean)?.let { m ->
            val phrase = m.groupValues[1].trim()
            val action = m.groupValues[2].trim()
            if (phrase.isNotBlank() && action.length >= 2) {
                val md = "# $phrase\n> 当你说「$phrase」时自动触发的日常宏指令\n\n$action"
                app.skillRecipes.importFromMarkdownOrDeepLink(md)
                app.markdownMemory.appendDailyEntry("宏指令", "学习口令「$phrase」→ $action")
                finishInstant(
                    controller, t0, "macro", "⚡ 已学会口令「$phrase」",
                    "学会啦！以后只要对我说 **「$phrase」**，我就会自动执行：**$action**。",
                )
                return true
            }
        }
        return false
    }

    // =========================================================================
    // 12. NOTEBOOKLM-STYLE INSTANT AUDIO PODCAST OVERVIEW
    // =========================================================================

    private suspend fun tryHandleAudioPodcast(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (!Regex("""(做成播客|播客模式|播客讲给我听|音频概览|audio\s+overview|podcast)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return false
        }
        val topic = clean
            .replace(Regex("""(帮我|把|用|做成播客|播客模式|讲给我听|音频概览|介绍一下|讲讲)"""), "")
            .trim()
            .ifBlank { "今日科技热点" }

        controller.updateStep(RunStepView(index = 0, state = "active", op = "podcast", target = "🎙️ 正在编排《$topic》播客概览…"), totalEstimate = 2)
        val ragCtx = app.localRag.buildPromptContext(topic, topK = 2)
        val webRes = runCatching { app.searchEngine.search(topic) }.getOrNull()
        val webCtx = webRes?.hits?.take(3)?.joinToString("\n") { "- ${it.title}: ${it.snippet}" }.orEmpty()

        val prompt = buildString {
            append("请把主题「$topic」编排成一段适合直接语音朗读的「双人/电台风格 60 秒播客概览」（自然口语、节奏轻快、分 3 个短段落、不要出现 Markdown 符号或星号，总字数 260–400 字）。")
            if (ragCtx.isNotBlank()) append("\n\n参考本机文档：\n$ragCtx")
            if (webCtx.isNotBlank()) append("\n\n参考实时资料：\n$webCtx")
        }
        val script = callLowEffortChat(prompt) ?: buildString {
            append("欢迎收听 Sol 随身播客，今天我们来聊聊「$topic」。\n\n")
            if (webRes != null && webRes.hits.isNotEmpty()) {
                webRes.hits.take(3).forEachIndexed { idx, h ->
                    append("第${idx + 1}个看点是：${h.title}。${h.snippet.take(90)}。\n\n")
                }
            } else {
                append("这个话题的核心在于抓住关键变化，把复杂信息浓缩成三分钟就能听懂的要点。\n\n")
            }
            append("以上就是今天的播客速览，想深挖哪一部分，直接开口问我就行。")
        }

        val savedDoc = app.fileAssistant.saveBytes(
            folder = "docs",
            prefix = "podcast_${topic.take(12)}",
            ext = "md",
            bytes = "# 🎙️ 播客概览 · $topic\n\n$script\n".toByteArray(Charsets.UTF_8),
            mime = "text/markdown",
            caption = "播客概览：$topic",
            autoSaveToGallery = false,
        )
        app.voiceSpeaker.speak(script, force = true)
        controller.updateStep(RunStepView(index = 0, state = "ok", op = "podcast", target = "🔊 正在为您播放播客概览", durationMs = elapsedMs(t0)))
        controller.finish(
            "done",
            LocalizedText.literal("### 🎙️ 正在语音播报：《$topic》播客概览\n\n$script\n\n> 文稿已存入 `${savedDoc.displayLocation}` · 随时说「别念了」即可停止播报。"),
        )
        return true
    }

    // =========================================================================
    // 13. NATIVE OFFICE SUITE GENERATION (PPTX / DOCX / XLSX / PDF)
    // =========================================================================

    private suspend fun tryHandleOfficeGeneration(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val kind = when {
            Regex("""(做|生成|写|制作|导出).{0,18}(ppt|pptx|幻灯片|演示文稿)""", RegexOption.IGNORE_CASE).containsMatchIn(clean) -> "pptx"
            Regex("""(做|生成|写|制作|导出).{0,18}(excel|xlsx|电子表格|数据表格)""", RegexOption.IGNORE_CASE).containsMatchIn(clean) -> "xlsx"
            Regex("""(做|生成|写|制作|导出).{0,18}(word|docx)""", RegexOption.IGNORE_CASE).containsMatchIn(clean) -> "docx"
            Regex("""(生成|导出|做成).{0,12}pdf""", RegexOption.IGNORE_CASE).containsMatchIn(clean) -> "pdf"
            else -> return false
        }

        val topic = clean
            .replace(Regex("""(帮我|请|做一份|做一个|生成一份|生成一个|写一份|制作一份|导出成|导出|PPTX?|幻灯片|演示文稿|Word|DOCX|Excel|XLSX|电子表格|PDF|文档|报告)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""关于|的"""), " ")
            .trim()
            .ifBlank { "Sol 智能专题报告" }
            .take(36)

        controller.updateStep(
            RunStepView(index = 0, state = "active", op = "office_$kind", target = "📑 正在原生生成 .$kind 文件《$topic》…"),
            totalEstimate = 2,
        )

        val (exportedFile, summaryBody) = withContext(Dispatchers.IO) {
            when (kind) {
                "pptx" -> buildNativePptx(topic, clean)
                "xlsx" -> buildNativeXlsx(topic, clean)
                "docx" -> buildNativeDocx(topic, clean)
                else -> buildNativePdf(topic, clean)
            }
        }

        if (exportedFile == null || !exportedFile.exists()) {
            val errMsg = summaryBody.ifBlank { "原生生成 `.$kind` 文件时发生异常，请检查模型配置或网络后重试。" }
            controller.updateStep(RunStepView(index = 0, state = "failed", op = "office_$kind", target = "生成失败", durationMs = elapsedMs(t0)))
            controller.finish("failed", LocalizedText.literal(errMsg))
            return true
        }

        val mime = when (kind) {
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            else -> "application/pdf"
        }
        val rawBytes = exportedFile.readBytes()
        val entry = app.fileAssistant.saveBytes(
            folder = "docs",
            prefix = "sol_${topic.take(12)}",
            ext = kind,
            bytes = rawBytes,
            mime = mime,
            caption = "$topic.$kind",
            autoSaveToGallery = false,
        )
        // Best-effort export to public Downloads via MediaStore so the reported location is 100% honest!
        val publicDownloadsLabel = exportOfficeBytesToPublicDownloads(entry.name, mime, rawBytes)
        val locationText = if (!publicDownloadsLabel.isNullOrBlank()) {
            "`${entry.displayLocation}`（已同步导出至系统下载目录 `$publicDownloadsLabel`，可直接用系统文档应用或聊天软件打开）"
        } else {
            "`${entry.displayLocation}`（应用内文件助手私有目录，可直接点击卡片或前往文件助手分享/打开）"
        }
        val ms = elapsedMs(t0)
        controller.updateStep(
            RunStepView(index = 0, state = "ok", op = "office_$kind", target = "✓ 已生成 ${entry.name}", durationMs = ms),
        )
        val card = ThreadMediaView(
            kind = "document",
            fileId = entry.id,
            url = entry.localUrl,
            title = entry.name,
            locationGuide = entry.displayLocation,
            savedToGallery = false,
        )
        controller.finishWithMedia(
            status = "done",
            summary = LocalizedText.literal(
                "### 📑 原生 ${kind.uppercase(Locale.US)} 文件已生成\n\n$summaryBody\n\n- **保存位置**：$locationText。",
            ),
            media = listOf(card),
        )
        return true
    }

    private fun exportOfficeBytesToPublicDownloads(fileName: String, mime: String, bytes: ByteArray): String? {
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "${android.os.Environment.DIRECTORY_DOWNLOADS}/SolNext")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = app.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                try {
                    app.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("openOutputStream null")
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    app.contentResolver.update(uri, values, null, null)
                    "Download/SolNext/$fileName"
                } catch (e: Throwable) {
                    runCatching { app.contentResolver.delete(uri, null, null) }
                    null
                }
            } else {
                null
            }
        }.getOrNull()
    }

    private suspend fun buildNativePptx(topic: String, rawPrompt: String): Pair<File?, String> {
        val llmPrompt = """
            为主题「$topic」（用户原话：$rawPrompt）设计一份 5 页专业 PPT 大纲。
            严格输出 JSON 数组，不要多余文字：
            [{"title":"页面标题","bullets":["要点1","要点2","要点3"]}]
        """.trimIndent()
        val (raw, err) = callLowEffortChatDetailed(llmPrompt)
        val slides = parseSlidesFromJson(raw)
        if (slides == null) {
            val detail = err ?: "模型未返回有效的 PPT JSON 大纲"
            return null to "生成 PPT 失败：$detail。请检查模型配置或网络后重试（已避免输出占位假幻灯片）。"
        }
        val res = app.openOffice.exportPptx(deckTitle = topic, slides = slides, theme = PptThemeStyle.BUSINESS_BLUE).getOrNull()
        val preview = slides.mapIndexed { idx, s -> "**第 ${idx + 1} 页 · ${s.title}**\n" + s.bullets.joinToString("\n") { "  - $it" } }.joinToString("\n")
        return res?.file to preview
    }

    private suspend fun buildNativeXlsx(topic: String, rawPrompt: String): Pair<File?, String> {
        val llmPrompt = """
            为主题「$topic」（用户原话：$rawPrompt）生成一份可直接导入 Excel 的二维表格（包含表头和 5-8 行数据）。
            严格输出 JSON 二维数组，不要多余文字：
            [["列1","列2","列3"],["值1","值2","值3"]]
        """.trimIndent()
        val (raw, err) = callLowEffortChatDetailed(llmPrompt)
        val grid = parseGridFromJson(raw)
        if (grid == null) {
            val detail = err ?: "模型未返回有效的二维表格 JSON"
            return null to "生成 Excel 表格失败：$detail。请检查模型配置或网络后重试（已避免输出硬编码假数据表格）。"
        }
        val res = app.openOffice.exportXlsx(sheetName = topic.take(24), grid = grid).getOrNull()
        val mdTable = buildString {
            grid.firstOrNull()?.let { header ->
                append("| ").append(header.joinToString(" | ")).append(" |\n")
                append("| ").append(header.joinToString(" | ") { "---" }).append(" |\n")
            }
            grid.drop(1).take(6).forEach { row ->
                append("| ").append(row.joinToString(" | ")).append(" |\n")
            }
        }
        return res?.file to mdTable
    }

    private suspend fun buildNativeDocx(topic: String, rawPrompt: String): Pair<File?, String> {
        val (body, err) = callLowEffortChatDetailed("请以专业清晰的中文撰写一份《$topic》Word 文档正文（分 3–4 个小节，结构清晰，400–700 字，用户原话：$rawPrompt）。")
        if (body.isNullOrBlank()) {
            return null to "生成 Word 文档失败：${err ?: "模型未返回正文内容"}。请检查模型配置或网络后重试。"
        }
        val res = app.openOffice.exportDocx(title = topic, bodyText = body).getOrNull()
        return res?.file to body.take(600)
    }

    private suspend fun buildNativePdf(topic: String, rawPrompt: String): Pair<File?, String> {
        val (body, err) = callLowEffortChatDetailed("请撰写一份简洁清晰的《$topic》PDF 报告正文（3–4 段核心结论与建议，用户原话：$rawPrompt）。")
        if (body.isNullOrBlank()) {
            return null to "生成 PDF 报告失败：${err ?: "模型未返回正文内容"}。请检查模型配置或网络后重试。"
        }
        val res = app.openOffice.exportPdf(title = topic, bodyText = body).getOrNull()
        return res?.file to body.take(600)
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private fun parseSlidesFromJson(raw: String?): List<SlideItem>? {
        val txt = raw?.trim().orEmpty()
        if (txt.isBlank()) return null
        val start = txt.indexOf('[')
        val end = txt.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching {
            val arr = json.parseToJsonElement(txt.substring(start, end + 1)).jsonArray
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val bullets = obj["bullets"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }?.filter { it.isNotBlank() }.orEmpty()
                if (title.isBlank()) null else SlideItem(title = title, bullets = bullets.ifEmpty { listOf("核心要点概述") })
            }.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun parseGridFromJson(raw: String?): List<List<String>>? {
        val txt = raw?.trim().orEmpty()
        if (txt.isBlank()) return null
        val start = txt.indexOf('[')
        val end = txt.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching {
            val arr = json.parseToJsonElement(txt.substring(start, end + 1)).jsonArray
            arr.map { rowEl ->
                rowEl.jsonArray.map { cell -> cell.jsonPrimitive.contentOrNull.orEmpty() }
            }.filter { it.isNotEmpty() }.takeIf { it.size >= 2 }
        }.getOrNull()
    }

    private suspend fun callLowEffortChat(prompt: String): String? =
        callLowEffortChatDetailed(prompt).first

    private suspend fun callLowEffortChatDetailed(prompt: String): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val systemPrompt = "你是 Sol Next 极速办公与陪伴助手，默认极速响应，直击重点，不写废话。"
        val cfg = app.settings.primaryRouteConfig.value
        val activeId = cfg.activeProfileId.trim()
        val routeSnap = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        val isCharityActive = activeId == SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_PRO ||
            routeSnap?.isBuiltInCharity == true
        val isLocalActive = cfg.allowKeylessLocal ||
            (cfg.baseUrl.isNotBlank() && SolCcSwitchStore.isLocalEndpoint(cfg.baseUrl)) ||
            routeSnap?.allowKeylessLocal == true
        val isExplicitCustomActive = activeId.isNotBlank() &&
            activeId != SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
            activeId != "legacy_custom"

        // Strictly respect explicit ¥5.00 public-welfare quota, local/LAN model, or named Settings profile:
        // route through app.mesh and NEVER bypass to spend a saved BYOK CC-Switch key.
        if (isCharityActive || isLocalActive || isExplicitCustomActive) {
            if (!app.hasConfiguredModelApi()) {
                val errHint = when {
                    isCharityActive -> "请先在顶部模型菜单或「设置 → 模型与多路路由中心」配置自有 API Key 或本地模型"
                    isLocalActive -> "本地模型服务未就绪，请检查本机/局域网模型端点配置"
                    else -> "当前所选模型线路尚未配置可用的 API Key"
                }
                return@withContext null to errHint
            }
            var meshErr: String? = null
            val viaMesh = runCatching {
                app.mesh.quickChat(
                    systemPrompt = systemPrompt,
                    userText = prompt,
                    history = emptyList(),
                    reasoningEffort = "low",
                ).trim().takeIf { it.isNotBlank() }
            }.onFailure { meshErr = it.message }.getOrNull()
            return@withContext if (!viaMesh.isNullOrBlank()) {
                viaMesh to null
            } else {
                null to (meshErr ?: "当前模型线路未返回有效内容")
            }
        }

        val candidates = app.ccSwitch.failoverCandidates("chat")
        var lastErr: String? = null
        for ((idx, active) in candidates.withIndex()) {
            if (!app.ccSwitch.isProfileConfigured(active)) continue
            val apiKey = active.apiKey.trim()
            val baseUrl = active.baseUrl.trim()
            val model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(active.chatModel.trim().ifBlank { "deepseek-flash" }, active.baseUrl)
            val normBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).ifBlank { baseUrl.trimEnd('/') }
            val endpoint = if (normBase.endsWith("/chat/completions")) normBase else "$normBase/chat/completions"
            val payload = buildJsonObject {
                put("model", model)
                put("temperature", 0.35)
                put("max_tokens", 1200)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", prompt)
                    })
                })
            }
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
            app.ccSwitch.recordUsage(active.id, failoverTriggered = idx > 0)
            val attempt = runCatching {
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastErr = "线路 ${active.name} 返回 HTTP ${resp.code}"
                        return@use null
                    }
                    val root = json.parseToJsonElement(raw).jsonObject
                    root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
                }
            }.onFailure { lastErr = it.message ?: "网络连接失败" }.getOrNull()
            if (!attempt.isNullOrBlank()) return@withContext attempt to null
        }
        if (app.hasConfiguredModelApi()) {
            val viaMesh = runCatching {
                app.mesh.quickChat(
                    systemPrompt = systemPrompt,
                    userText = prompt,
                    history = emptyList(),
                    reasoningEffort = "low",
                ).trim().takeIf { it.isNotBlank() }
            }.onFailure { lastErr = it.message ?: lastErr }.getOrNull()
            if (!viaMesh.isNullOrBlank()) return@withContext viaMesh to null
        }
        null to (lastErr ?: "尚未配置可用的模型 API 线路")
    }

    private fun readClipboardSafely(): String = runCatching {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return ""
        item.coerceToText(app)?.toString()?.trim().orEmpty()
    }.getOrDefault("")

    private fun inferMemoryCategory(text: String): String = when {
        Regex("""(地址|住在|公司|学校|电话|邮箱)""").containsMatchIn(text) -> "联系与地点"
        Regex("""(项目|工作|日程|会议|目标|计划)""").containsMatchIn(text) -> "工作与目标"
        Regex("""(过敏|忌口|身高|体重|习惯|作息|咖啡|茶)""").containsMatchIn(text) -> "生活偏好"
        else -> "偏好"
    }

    private fun elapsedMs(t0: Long): Long = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

    private fun finishInstant(
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        op: String,
        stepTarget: String,
        reply: String,
    ) {
        val ms = elapsedMs(t0)
        controller.updateStep(RunStepView(index = 0, state = "ok", op = op, target = stepTarget, durationMs = ms), totalEstimate = 1)
        rememberLastReply(reply)
        controller.finish("done", LocalizedText.literal(reply))
    }
}
