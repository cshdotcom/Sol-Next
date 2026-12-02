/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.ThreadMediaView
import ai.sol.next.os.SolOsAccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * End-to-End Social Media Creation & Publishing Engine for **Xiaohongshu (`com.xingin.xhs`)**
 * and **Douyin (`com.ss.android.ugc.aweme`)** (plus WeChat / Bilibili).
 *
 * Works seamlessly from ALL surfaces:
 * 1. Inside Sol Chat / Task / Voice (`生成一张赛博朋克咖啡馆图片发到小红书` / `在抖音生成海边日落视频发布`)
 * 2. Directly **INSIDE Xiaohongshu or Douyin** via the Floating Window (`生成一张xxx图发送` — auto-detects foreground app!)
 * 3. 1-tap `📕 发小红书` / `🎵 发抖音` buttons directly under every generated Image or Video card in Chat!
 *
 * Pipeline:
 *  Generate via configured Image/Video model → Persist to Sol File Assistant & MediaStore Gallery (#1 newest)
 *  → Emit inline chat preview immediately → Draft tailored viral Title/Body/#Tags & copy to clipboard
 *  → Launch Xiaohongshu / Douyin via native `ACTION_SEND` or direct launch
 *  → Drive grounded UI takeover (`SolScreenTakeoverEngine`) to pick newest item, fill copy & publish/confirm
 *  → Automatically hand screen control back to the user!
 */
class SolSocialMediaPublishEngine(private val app: SolNextApp) {

    data class SocialCreateRequest(
        val mediaKind: String, // "image" | "video"
        val platform: String, // "" | "xiaohongshu" | "douyin" | "wechat" | "bilibili"
        val visualPrompt: String,
        val explicitTitle: String = "",
        val explicitTags: List<String> = emptyList(),
        val saveDraftOnly: Boolean = false,
        val autoPublishRequested: Boolean = false,
        val rawTask: String = "",
    )

    data class SocialPostCopy(
        val title: String,
        val body: String,
        val hashtags: List<String>,
    ) {
        val fullCaption: String
            get() = buildString {
                if (title.isNotBlank()) append(title.trim()).append("\n")
                if (body.isNotBlank()) append(body.trim())
                if (hashtags.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append(hashtags.joinToString(" ") { t -> if (t.startsWith("#")) t else "#$t" })
                }
            }.trim()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseCreateRequest(
        task: String,
        foregroundPkg: String = SolOsAccessibilityService.foregroundPkg.value,
    ): SocialCreateRequest? = parseCreateRequestStatic(task, foregroundPkg)

    /**
     * Full end-to-end execution: Generate Image/Video -> Stream preview into Chat -> Auto-publish to Xiaohongshu / Douyin.
     */
    suspend fun executeCreateAndPublish(
        req: SocialCreateRequest,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        onMediaReady: (List<ThreadMediaView>) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        val isVid = req.mediaKind == "video"
        val hasPlatform = req.platform.isNotBlank()
        val appLabel = platformLabel(req.platform)
        val totalEst = if (hasPlatform) 4 else 2

        controller.updateStep(
            RunStepView(
                index = 0,
                state = "active",
                op = if (isVid) "generate_video" else "generate_image",
                target = if (isVid) "正在调用生视频模型生成短视频…" else "正在调用生图模型生成高清图片…",
            ),
            totalEstimate = totalEst,
        )

        val aspectRatio = when {
            isVid && (req.platform == "douyin" || req.platform == "xiaohongshu") -> "9:16"
            !isVid && req.platform == "xiaohongshu" -> "3:4"
            !isVid && req.platform == "douyin" -> "9:16"
            isVid -> "9:16"
            else -> "1:1"
        }

        val genRes = if (isVid) {
            app.mediaGen.generateVideo(
                prompt = req.visualPrompt,
                durationSec = 5,
                aspectRatioHint = aspectRatio,
            ) { prog ->
                controller.updateStep(
                    RunStepView(index = 0, state = "active", op = "generate_video", target = prog),
                    totalEstimate = totalEst,
                )
            }
        } else {
            app.mediaGen.generateImage(
                prompt = req.visualPrompt,
                aspectRatioHint = aspectRatio,
            ) { prog ->
                controller.updateStep(
                    RunStepView(index = 0, state = "active", op = "generate_image", target = prog),
                    totalEstimate = totalEst,
                )
            }
        }

        val genMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val file = genRes.file
        if (!genRes.ok || file == null) {
            controller.updateStep(
                RunStepView(
                    index = 0,
                    state = "failed",
                    op = if (isVid) "generate_video" else "generate_image",
                    target = genRes.message.take(96),
                    durationMs = genMs,
                ),
                totalEstimate = 1,
            )
            controller.finish("failed", LocalizedText.literal(genRes.message))
            return@withContext true
        }

        controller.updateStep(
            RunStepView(
                index = 0,
                state = "ok",
                op = if (isVid) "generate_video" else "generate_image",
                target = "✓ ${genRes.modelUsed} 已生成并写入相册最新位（${genMs}ms）",
                durationMs = genMs,
            ),
            totalEstimate = totalEst,
        )

        val mediaView = ThreadMediaView(
            kind = if (isVid) "video" else "image",
            fileId = file.id,
            url = file.localUrl,
            title = if (genRes.modelUsed.isNotBlank()) "${genRes.modelUsed} · ${req.visualPrompt.take(24)}" else file.name,
            locationGuide = file.displayLocation,
            savedToGallery = file.savedToGallery,
        )
        // Push generated media to chat immediately so user can already see/play it!
        onMediaReady(listOf(mediaView))

        if (!hasPlatform) {
            controller.finishWithMedia(
                status = "done",
                summary = LocalizedText.literal(
                    buildString {
                        append(genRes.message)
                        append("\n模型：`").append(genRes.modelUsed).append("`（").append(genRes.providerUsed).append("）")
                        append("\n保存位置：").append(file.displayLocation)
                    },
                ),
                media = listOf(mediaView),
            )
            return@withContext true
        }

        // Phase 2: Generate tailored Xiaohongshu / Douyin viral copy + copy to clipboard
        controller.updateStep(
            RunStepView(index = 1, state = "active", op = "copywrite", target = "正在生成${appLabel}高转化标题、正文与话题标签…"),
            totalEstimate = totalEst,
        )
        val copy = generatePlatformCopy(req.platform, req.visualPrompt, req.explicitTitle, req.explicitTags)
        copyToClipboard(copy.fullCaption)
        controller.updateStep(
            RunStepView(index = 1, state = "ok", op = "copywrite", target = "✓ 文案已就绪并复制到剪贴板：《${copy.title.take(18)}》"),
            totalEstimate = totalEst,
        )

        // Phase 3: Publish to Xiaohongshu / Douyin (Direct Share + Grounded Takeover with Auto-Handback!)
        val publishOutcome = publishFileToPlatformInternal(
            file = file,
            isVideo = isVid,
            platform = req.platform,
            copy = copy,
            saveDraftOnly = req.saveDraftOnly,
            autoPublishRequested = req.autoPublishRequested,
            controller = controller,
            t0 = t0,
        )

        controller.finishWithMedia(
            status = "done",
            summary = LocalizedText.literal(
                buildString {
                    append(genRes.message).append("\n\n")
                    append("**${appLabel}配套文案（已自动复制剪贴板）**\n")
                    if (copy.title.isNotBlank()) append("- **标题**：").append(copy.title).append("\n")
                    if (copy.body.isNotBlank()) append("- **正文**：").append(copy.body).append("\n")
                    if (copy.hashtags.isNotEmpty()) {
                        append("- **话题**：").append(copy.hashtags.joinToString(" ") { if (it.startsWith("#")) it else "#$it" }).append("\n")
                    }
                    append("\n").append(publishOutcome)
                },
            ),
            media = listOf(mediaView),
        )
        true
    }

    /**
     * Publishes an ALREADY-GENERATED image or video (e.g. when user clicks `📕 发小红书` / `🎵 发抖音`
     * right below an inline image/video card in the Chat UI!).
     */
    suspend fun publishExistingMedia(
        fileId: String,
        filePath: String,
        kind: String,
        promptHint: String,
        platform: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        val entry = app.fileAssistant.files.value.firstOrNull { it.id == fileId || (filePath.isNotBlank() && it.filePath == filePath) }
        if (entry == null) {
            controller.finish("failed", LocalizedText.literal("未找到要发布的本地媒体文件，可能已被清理。"))
            return@withContext true
        }
        val isVid = kind.equals("video", ignoreCase = true) || entry.folder == "videos"
        val appLabel = platformLabel(platform)

        // Re-sync to Gallery with fresh timestamp so it's #1 newest in Xiaohongshu/Douyin picker!
        runCatching { app.fileAssistant.saveEntryToPhoneGallery(entry.id) }

        controller.updateStep(
            RunStepView(index = 0, state = "active", op = "copywrite", target = "正在生成${appLabel}爆款文案并准备发布…"),
            totalEstimate = 3,
        )
        val copy = generatePlatformCopy(platform, promptHint.ifBlank { entry.caption.ifBlank { entry.name } }, "", emptyList())
        copyToClipboard(copy.fullCaption)
        controller.updateStep(
            RunStepView(index = 0, state = "ok", op = "copywrite", target = "✓ ${appLabel}文案已准备：《${copy.title.take(18)}》"),
            totalEstimate = 3,
        )

        val outcome = publishFileToPlatformInternal(
            file = entry,
            isVideo = isVid,
            platform = platform,
            copy = copy,
            saveDraftOnly = false,
            autoPublishRequested = false,
            controller = controller,
            t0 = t0,
        )
        controller.finish(
            "done",
            LocalizedText.literal(
                buildString {
                    append("**已将${if (isVid) "视频" else "图片"}送入 $appLabel 发布流程**\n")
                    append("- **标题**：").append(copy.title).append("\n")
                    append("- **正文**：").append(copy.body).append("\n")
                    if (copy.hashtags.isNotEmpty()) {
                        append("- **话题**：").append(copy.hashtags.joinToString(" ") { if (it.startsWith("#")) it else "#$it" }).append("\n")
                    }
                    append("\n").append(outcome)
                },
            ),
        )
        true
    }

    private suspend fun publishFileToPlatformInternal(
        file: SolFileAssistantManager.SolFileEntry,
        isVideo: Boolean,
        platform: String,
        copy: SocialPostCopy,
        saveDraftOnly: Boolean,
        autoPublishRequested: Boolean,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): String {
        val appLabel = platformLabel(platform)
        val pkgCandidates = packageCandidatesFor(platform)
        val installedPkg = pkgCandidates.firstOrNull { isPackageInstalled(it) }

        if (installedPkg == null) {
            val (_, shareMsg) = app.fileAssistant.shareEntry(file.id, targetApp = "", caption = copy.fullCaption)
            return "未检测到手机安装 $appLabel，已为您唤起系统分享面板（$shareMsg）。"
        }

        val currentFg = SolOsAccessibilityService.foregroundPkg.value
        val alreadyInTargetApp = currentFg == installedPkg

        controller.updateStep(
            RunStepView(
                index = 2,
                state = "active",
                op = "launch_$platform",
                target = if (alreadyInTargetApp) "已在 $appLabel 内，准备自动选图/视频并填入文案…" else "正在携${if (isVideo) "视频" else "图片"}拉起 $appLabel…",
            ),
            totalEstimate = 4,
        )

        // Step A: If NOT already inside Xiaohongshu/Douyin, first try direct targeted ACTION_SEND so supported versions jump straight into composer;
        // if ACTION_SEND isn't accepted cleanly, launch the app directly via LaunchIntent!
        var shareSent = false
        if (!alreadyInTargetApp) {
            val (okShare, _) = app.fileAssistant.shareEntry(file.id, targetApp = platform, caption = copy.fullCaption)
            shareSent = okShare
            delay(1_100L)
            val afterPkg = SolOsAccessibilityService.foregroundPkg.value
            if (afterPkg != installedPkg) {
                launchPackage(installedPkg)
                delay(1_300L)
            }
        }

        controller.updateStep(
            RunStepView(index = 2, state = "ok", op = "launch_$platform", target = "✓ 已就位于 $appLabel"),
            totalEstimate = 4,
        )

        // Step B: If Accessibility is online, run Display-0 Grounded Takeover with platform playbook -> auto-handback control!
        val svc = SolOsAccessibilityService.instance
        if (svc == null) {
            return if (shareSent) {
                "已把${if (isVideo) "视频" else "图片"}和文案通过分享接口送入 **$appLabel**（也已存至手机相册第 1 位并复制文案到剪贴板）。开启「无障碍辅助服务」后可自动选素材、填标题并完成发布。"
            } else {
                "已为您打开 **$appLabel**，生成的${if (isVideo) "视频" else "图片"}已保存在手机相册最新第 1 位，文案已复制到剪贴板，点击底部「+」即可直接发布。"
            }
        }

        val playbookGoal = buildTakeoverPlaybook(
            platform = platform,
            appLabel = appLabel,
            isVideo = isVideo,
            copy = copy,
            saveDraftOnly = saveDraftOnly,
            autoPublishRequested = autoPublishRequested,
        )

        var takeoverSummary = ""
        val subController = object : SolLocalFrontendPort.RunController by controller {
            override fun finish(status: String, summary: LocalizedText) {
                takeoverSummary = summary.text.orEmpty()
            }

            override fun finishWithMedia(status: String, summary: LocalizedText, media: List<ThreadMediaView>) {
                takeoverSummary = summary.text.orEmpty()
            }
        }

        app.screenTakeover.runTakeover(
            task = playbookGoal,
            controller = subController,
            t0 = t0,
            targetAppHint = installedPkg,
            autoHandbackLabel = "$appLabel 发布流程处理完成，屏幕控制权已自动交还给你",
        )

        return takeoverSummary.ifBlank {
            "已在 **$appLabel** 完成素材载入与文案填充，并自动将屏幕控制权交还给您。"
        }
    }

    private fun buildTakeoverPlaybook(
        platform: String,
        appLabel: String,
        isVideo: Boolean,
        copy: SocialPostCopy,
        saveDraftOnly: Boolean,
        autoPublishRequested: Boolean,
    ): String {
        val mediaWord = if (isVideo) "视频" else "图片"
        val finalStep = when {
            saveDraftOnly -> "最后点击「存草稿」保存草稿，完成后立即 done 并将屏幕控制权交还给用户。"
            autoPublishRequested -> "文案与素材都确认无误后，点击「发布笔记」或「发布」按钮完成发送（若触发安全确认则等待用户确认），完成后立即 done 交还控制权。"
            else -> "把标题、正文和话题全部填写完毕停留在发布确认页，不要误点最终发布，直接 done 并提示用户检查后一键点发布，同时交还屏幕控制权。"
        }
        return when (platform) {
            "xiaohongshu" -> """
                在当前小红书（com.xingin.xhs）中发布刚刚由 Sol 生成并保存在手机相册第 1 位（最新）的$mediaWord：
                1. 如果当前已经在小红书「发布笔记 / 填写标题」编辑页，直接跳到第 4 步填写文案。
                2. 如果当前在小红书首页或发现页，点击底部正中间的「+」（红色发布按钮）。
                3. 进入相册选素材页后，确保选中的是第 1 个最新的$mediaWord（顶部最左第 1 张/条，刚写入 Pictures/SolNext 或 Movies/SolNext），然后点击「下一步」直到进入笔记发布编辑页（出现「填写标题」和「添加正文」）。
                4. 在标题输入框填入：「${copy.title}」；在正文输入框填入：「${copy.body} ${copy.hashtags.joinToString(" ") { if (it.startsWith("#")) it else "#$it" }}」。
                5. $finalStep
            """.trimIndent()
            "douyin" -> """
                在当前抖音（com.ss.android.ugc.aweme）中发布刚刚由 Sol 生成并保存在手机相册第 1 位（最新）的$mediaWord：
                1. 如果当前已经在抖音「发布 / 添加作品描述」编辑页，直接跳到第 4 步填写文案。
                2. 如果当前在抖音刷视频首页，点击底部正中间的「+」按钮进入拍摄页，再点击右下角「相册」按钮。
                3. 在相册网格中勾选第 1 个最新的$mediaWord（刚写入 Movies/SolNext 或 Pictures/SolNext），点击「下一步」进入编辑页，再点「下一步」进入发布页（出现「添加作品描述」或「填写标题」）。
                4. 在作品描述/正文框填入：「${copy.fullCaption}」。
                5. $finalStep
            """.trimIndent()
            else -> """
                在当前 $appLabel 中把刚刚保存到相册最新第 1 位的$mediaWord 发布出去，并填入文案：「${copy.fullCaption}」。$finalStep
            """.trimIndent()
        }
    }

    private suspend fun generatePlatformCopy(
        platform: String,
        visualPrompt: String,
        explicitTitle: String,
        explicitTags: List<String>,
    ): SocialPostCopy {
        val cleanPrompt = visualPrompt.trim().take(120)
        val fallbackTitle = explicitTitle.ifBlank {
            cleanPrompt.replace(Regex("[，。,.!！?？:：]+"), " ").trim().take(18).ifBlank {
                if (platform == "xiaohongshu") "今日灵感分享 ✨" else "绝美画面分享"
            }
        }
        val fallbackTags = explicitTags.ifEmpty {
            if (platform == "xiaohongshu") listOf("#AI创作", "#灵感分享", "#审美积累")
            else listOf("#AI视频", "#视觉美学", "#热门")
        }
        val fallbackBody = if (platform == "xiaohongshu") {
            "分享一组刚生成的灵感作品：$cleanPrompt\n喜欢这种氛围感的话记得点赞收藏哦～"
        } else {
            "$cleanPrompt，沉浸式感受这一刻的氛围感！"
        }

        if (!app.hasConfiguredModelApi()) {
            return SocialPostCopy(fallbackTitle, fallbackBody, fallbackTags)
        }

        val platformGuide = if (platform == "xiaohongshu") {
            "小红书爆款图文/视频笔记风格：标题≤18字带1个吸睛emoji，正文60-110字自然真诚无AI腔，3-4个精准#话题标签"
        } else {
            "抖音高完播短文案风格：标题≤15字抓眼球，正文30-60字短平快有情绪张力，3-4个热门#话题标签"
        }

        val llmJson = withTimeoutOrNull(4_500L) {
            runCatching {
                app.mesh.quickChat(
                    systemPrompt = "你是资深社媒爆款文案专家。只输出严格 JSON：{\"title\":\"...\",\"body\":\"...\",\"tags\":[\"#标签1\",\"#标签2\",\"#标签3\"]}，不要输出 markdown 代码块或多余解释。",
                    userText = "请按「$platformGuide」为下面画面生成配套发布文案：\n主题：$cleanPrompt" +
                        (if (explicitTitle.isNotBlank()) "\n指定标题：$explicitTitle" else "") +
                        (if (explicitTags.isNotEmpty()) "\n指定标签：${explicitTags.joinToString(" ")}" else ""),
                )
            }.getOrNull()
        }.orEmpty()

        return runCatching {
            val s = llmJson.indexOf('{')
            val e = llmJson.lastIndexOf('}')
            if (s < 0 || e <= s) return@runCatching null
            val obj = json.parseToJsonElement(llmJson.substring(s, e + 1)).jsonObject
            val title = explicitTitle.ifBlank { obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim() }.ifBlank { fallbackTitle }
            val body = obj["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().ifBlank { fallbackBody }
            val tags = obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { t -> t.isNotBlank() } }
                ?.takeIf { it.isNotEmpty() } ?: fallbackTags
            SocialPostCopy(title = title.take(28), body = body.take(280), hashtags = tags.take(6))
        }.getOrNull() ?: SocialPostCopy(fallbackTitle, fallbackBody, fallbackTags)
    }

    private suspend fun copyToClipboard(text: String) {
        if (text.isBlank()) return
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@withContext
                cm.setPrimaryClip(ClipData.newPlainText("SolNextSocialCopy", text))
            }
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        app.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun launchPackage(pkg: String): Boolean = runCatching {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: return false
        app.startActivity(intent)
        true
    }.getOrDefault(false)

    companion object {
        fun platformLabel(platform: String): String = when (platform.lowercase()) {
            "xiaohongshu", "xhs" -> "小红书"
            "douyin", "aweme" -> "抖音"
            "wechat" -> "微信"
            "bilibili" -> "哔哩哔哩"
            else -> platform
        }

        fun packageCandidatesFor(platform: String): List<String> = when (platform.lowercase()) {
            "xiaohongshu", "xhs" -> listOf("com.xingin.xhs")
            "douyin", "aweme" -> listOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite")
            "wechat" -> listOf("com.tencent.mm")
            "bilibili" -> listOf("tv.danmaku.bili")
            else -> emptyList()
        }

        private val VIDEO_GEN_REGEX = Regex(
            """(生视频|生成.{0,32}视频|做(?:一个|一段|个).{0,24}视频|制作.{0,24}视频|拍(?:一个|一段|个).{0,24}视频|AI\s*视频|generate\s+(?:a\s+)?.{0,32}video|create\s+(?:a\s+)?.{0,32}video|make\s+(?:a\s+)?.{0,32}video)""",
            RegexOption.IGNORE_CASE,
        )
        private val IMAGE_GEN_REGEX = Regex(
            """(生图|生成.{0,32}图(?:片)?|画(?:一张|一幅|个|一下)|帮我画|绘制|AI\s*生图|做(?:一张|个).{0,20}配图|generate\s+(?:an?\s+)?.{0,32}image|draw\s+(?:a\s+)?|create\s+(?:an?\s+)?.{0,32}image)""",
            RegexOption.IGNORE_CASE,
        )
        private val PUBLISH_ACTION_REGEX = Regex(
            """(发布|发送|发到|发给|发在|发出去|发笔记|发小红书|发抖音|发作品|发图文|发视频|存草稿|草稿箱|发一条|post\s+to|publish\s+to)""",
            RegexOption.IGNORE_CASE,
        )
        private val CODING_OR_DIAGRAM_REGEX = Regex(
            """(\b(?:matplotlib|pyplot|seaborn|echarts|plotly|ggplot|d3\.?js|chart\.?js|mermaid|graphviz|plantuml|canvas|svg|html|css|python|javascript|typescript|kotlin|java|swift|flutter|compose|react|vue|tikz|latex)\b|柱状图|条形图|折线图|散点图|饼图|雷达图|箱线图|直方图|热力图|流程图|时序图|架构图|类图|状态图|甘特图|实体关系图|ER图|代码|函数|脚本)""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Pure static parser (unit-tested!) recognizing ALL natural image/video generation
         * & Xiaohongshu/Douyin create+publish commands (including foreground-app context!).
         */
        fun parseCreateRequestStatic(
            task: String,
            foregroundPkg: String = "",
        ): SocialCreateRequest? {
            val clean = task.trim()
            if (clean.isEmpty()) return null
            val low = clean.lowercase()

            // Exclude pure copywriting-only requests like "帮我写一篇小红书文案" unless they also ask for image/video generation!
            val wantsVideo = VIDEO_GEN_REGEX.containsMatchIn(clean)
            val wantsImage = !wantsVideo && IMAGE_GEN_REGEX.containsMatchIn(clean)
            if (!wantsVideo && !wantsImage) return null

            // Exclude coding, plotting, and technical diagram requests (e.g. "matplotlib 绘制柱状图", "python 画折线图", "mermaid 绘制流程图", "css 绘制").
            if (wantsImage && CODING_OR_DIAGRAM_REGEX.containsMatchIn(clean) &&
                !Regex("""(AI\s*生图|文生图|小红书|抖音|壁纸|写实|油画|动漫|写真)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
            ) {
                return null
            }

            // Avoid hijacking "看视频 / 总结视频 / 截视频里的人"
            if (Regex("""^(?:看|帮我看|总结|分析|解读|截图|截下)""").containsMatchIn(clean) &&
                !clean.contains("生成") && !clean.contains("画") && !clean.contains("生图") && !clean.contains("生视频")
            ) {
                return null
            }

            val explicitPlatform = when {
                low.contains("小红书") || low.contains("xiaohongshu") || Regex("""\bxhs\b""").containsMatchIn(low) -> "xiaohongshu"
                low.contains("抖音") || low.contains("douyin") -> "douyin"
                low.contains("微信") || low.contains("wechat") -> "wechat"
                low.contains("b站") || low.contains("哔哩") || low.contains("bilibili") -> "bilibili"
                else -> ""
            }

            val hasPublishVerb = PUBLISH_ACTION_REGEX.containsMatchIn(clean) ||
                Regex("""(在小红书|在抖音|小红书内|抖音内)""").containsMatchIn(clean)

            // Context-aware inside Xiaohongshu or Douyin via Floating Window!
            val inferredPlatform = when {
                explicitPlatform.isNotBlank() && hasPublishVerb -> explicitPlatform
                explicitPlatform.isNotBlank() && Regex("""(小红书|抖音).{0,8}(图|视频|笔记|作品)""").containsMatchIn(clean) -> explicitPlatform
                explicitPlatform.isBlank() && hasPublishVerb && foregroundPkg == "com.xingin.xhs" -> "xiaohongshu"
                explicitPlatform.isBlank() && hasPublishVerb && (foregroundPkg == "com.ss.android.ugc.aweme" || foregroundPkg == "com.ss.android.ugc.aweme.lite") -> "douyin"
                else -> ""
            }

            val explicitTitle = Regex("""(?:标题(?:写|为|叫|是)?|title)\s*[:：]?\s*[「『"“]?([^，。,！!？?\n「『"”」』]{2,28})[」』"”]?""")
                .find(clean)?.groupValues?.get(1)?.trim().orEmpty()

            val explicitTags = Regex("""#([^\s#,，。！!？?]{1,18})""")
                .findAll(clean).map { "#${it.groupValues[1]}" }.distinct().toList()

            val saveDraftOnly = Regex("""(存草稿|草稿箱|先保存草稿|save\s+draft)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
            val autoPublish = !saveDraftOnly && Regex("""(直接发|立即发|自动发|帮我发出去|直接发送|直接发布|发送出去|发布出去)""").containsMatchIn(clean)

            val visualPrompt = extractCleanVisualPrompt(clean)
            return SocialCreateRequest(
                mediaKind = if (wantsVideo) "video" else "image",
                platform = inferredPlatform,
                visualPrompt = visualPrompt.ifBlank { clean },
                explicitTitle = explicitTitle,
                explicitTags = explicitTags,
                saveDraftOnly = saveDraftOnly,
                autoPublishRequested = autoPublish,
                rawTask = clean,
            )
        }

        private fun extractCleanVisualPrompt(raw: String): String {
            var s = raw
            // Strip platform & publishing wrapper clauses cleanly so the image/video model gets a pure visual description
            s = s.replace(Regex("""^(?:请你?|帮我|麻烦|马上|立刻)?(?:在)?(?:小红书|抖音)(?:里|内|上|中)?"""), "")
            s = s.replace(Regex("""(?:然后|并|并且)?(?:自动)?(?:直接)?(?:发布|发送|发到|发给|发在|发出去|发笔记|发作品|存草稿)(?:到|至|在)?(?:小红书|抖音|微信|B站|草稿箱)?"""), "")
            s = s.replace(Regex("""(?:标题(?:写|为|叫|是)?)\s*[:：]?\s*[「『"“]?[^，。,！!？?\n「『"”」』]{2,28}[」』"”]?"""), "")
            s = s.replace(Regex("""(?:带上?|加个?)(?:话题|标签)?\s*(?:#[^\s#,，。]+[\s,，]*)+"""), "")
            s = s.replace(Regex("""^(?:请你?|帮我)?(?:AI\s*)?(?:生图|生成(?:一张|一幅|几张|一段|一个|个)?(?:图(?:片)?|视频)?|画(?:一张|一幅|个|一下)|绘制|生视频|做(?:一个|一段|个)?(?:视频|配图)?|制作(?:一个|一段|个)?视频?|拍(?:一个|一段|个)?视频?)\s*[:：，,]?\s*"""), "")
            s = s.replace(Regex("""(?:的)?(?:图片|配图|图|视频)\s*$"""), "")
            s = s.replace(Regex("""^[的，,：:\s]+|[，,：:\s]+$"""), "").trim()
            return s
        }
    }
}
