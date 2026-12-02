/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.hyper.BrowserBlocker
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.v2.ApprovalFact
import ai.sol.next.core.v2.ApprovalView
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.SolSentinelGate
import ai.sol.next.core.v2.ThreadMediaView
import ai.sol.next.settings.SolSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * **Antigravity-Speed Autonomous Built-in Browser Agent Engine**:
 * - Extracts ultra-compact structured DOM `[1]..[60]` ref trees + clean text excerpts in <25ms (NO slow screenshot OCR!).
 * - Executes multi-action JSON batches (`open`, `type`, `click`, `click_text`, `scroll`, `back`, `screenshot`, `extract`)
 *   in a single turn right on the visible built-in WebView with glowing Vermilion element badges and a live
 *   Black-Lacquer + Gilt HUD pill (`接管` 1-tap user takeover).
 * - Dual-lane speed:
 *   1. **Full LLM Autonomous Batch Ref-Loop** whenever any CC-Switch / New API / Sub2API / OpenAI / Anthropic / Gemini
 *      key is configured — up to 6 multi-action rounds with real-time mid-flight voice/text steering!
 *   2. **Zero-Key Instant Fast Path (<1.5s)** for direct browse / search / click-first / click-[ref] / scroll /
 *      screenshot / summarize commands — works out of the box with ZERO API keys!
 */
class SolBrowserAgentEngine(private val app: SolNextApp) {

    @Serializable
    private data class BrowserAction(
        val op: String = "",
        val url: String = "",
        val ref: Int = 0,
        val text: String = "",
        val submit: Boolean = false,
        val dy: Int = 620,
    )

    @Serializable
    private data class BrowserBatchPlan(
        val thought: String = "",
        val done: Boolean = false,
        val summary: String = "",
        val actions: List<BrowserAction> = emptyList(),
    )

    private data class BrowserLoopOutcome(
        val status: String, // done | need_user | cancelled | incomplete
        val summary: String,
    )

    private data class BrowserLlmRoute(
        val useMesh: Boolean,
        val profile: SolCcSwitchStore.ProviderProfile? = null,
        val apiKey: String = "",
    )

    companion object {
        private val SAFE_EXIT_REGEX = Regex(
            """(取消付款|取消支付|取消订单|放弃付款|放弃支付|暂不支付|不买了|返回|关闭|取消|cancel|back|close|dismiss)""",
            RegexOption.IGNORE_CASE,
        )
        private val BENIGN_PAYMENT_PHRASES_REGEX = Regex(
            """(退款进度|退款规则|支付方式说明|支付记录|账单明细|交易记录|余额明细|取消付款|取消支付|取消订单|放弃付款)""",
            RegexOption.IGNORE_CASE,
        )
        private val TRAILING_URL_PUNCTUATION = setOf(
            '.', ',', ';', ':', '!', '?', ')', ']', '}', '"', '\'', '>',
            '。', '，', '；', '：', '！', '？', '）', '】', '》', '」', '』', '、',
        )
        private const val APPROVAL_WAIT_TIMEOUT_MS = 90_000L
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val knownSites = mapOf(
        "github" to "https://github.com",
        "bing" to "https://www.bing.com",
        "必应" to "https://www.bing.com",
        "百度" to "https://www.baidu.com",
        "baidu" to "https://www.baidu.com",
        "知乎" to "https://www.zhihu.com",
        "zhihu" to "https://www.zhihu.com",
        "b站" to "https://m.bilibili.com",
        "bilibili" to "https://m.bilibili.com",
        "小红书" to "https://www.xiaohongshu.com",
        "维基百科" to "https://zh.wikipedia.org",
        "wikipedia" to "https://en.wikipedia.org",
        "hacker news" to "https://news.ycombinator.com",
        "hn" to "https://news.ycombinator.com",
    )

    fun isBrowserTask(task: String): Boolean {
        val t = task.trim()
        val low = t.lowercase()
        if (t.isEmpty()) return false
        val hasUrl = Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE).containsMatchIn(t)
        if (hasUrl) return true
        // Never hijack conceptual / explanatory Q&A such as "浏览器渲染原理", "网页布局机制", "浏览器缓存区别"!
        val isConceptualQuestion = Regex(
            """(原理|机制|架构|流程|区别|对比|教程|概念|怎么工作|什么是|为什么|如何实现|面试|底层|内核|渲染|引擎|缓存策略|how\s+does|what\s+is|explain)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
        val hasBrowserActionVerb = Regex(
            """(用内置浏览器|用浏览器|打开浏览器|在浏览器里?|访问|打开|浏览|进入|跳转|去|帮我搜|帮我查|点开|open|visit|go\s+to|browse|navigate)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
        val hasExplicitBrowserNoun = low.contains("内置浏览器") || low.contains("浏览器") || low.contains("browser") ||
            low.contains("网页") || low.contains("网站") || low.contains("当前页面") || low.contains("当前网页")
        if (hasExplicitBrowserNoun && hasBrowserActionVerb && !isConceptualQuestion) return true
        val hasDomain = Regex("""\b[a-z0-9-]+\.(com|cn|org|net|io|ai|dev|edu|gov)\b""", RegexOption.IGNORE_CASE).containsMatchIn(low)
        if (hasDomain && hasBrowserActionVerb && !isConceptualQuestion) {
            return true
        }
        // If browser is currently visible on screen, short page-operation commands steer it directly!
        if (app.interactiveBrowser.state.value.visible && !isConceptualQuestion) {
            val isPageOp = Regex("""(点|点击|打开第|输入|搜|往下|往上|滚动|翻页|截图|截屏|总结|提取|分析|返回|click|type|scroll|screenshot|summarize|extract|back)""", RegexOption.IGNORE_CASE).containsMatchIn(t)
            if (isPageOp) return true
        }
        return false
    }

    suspend fun runBrowserTask(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        consumeSteering: () -> String? = { null },
        runId: String = "",
    ): Boolean {
        val browser = app.interactiveBrowser
        val runGen = browser.beginAgentRunGeneration()
        val resolvedRunId = runId.trim().ifBlank {
            app.flagshipBridge.port.state.value.runsActive.firstOrNull()?.id?.takeIf { it.isNotBlank() }
                ?: "browser_${System.nanoTime()}"
        }
        val t0 = System.nanoTime()
        var stepIdx = 0
        val savedMedia = mutableListOf<ThreadMediaView>()

        fun finishOutcome(status: String, text: String) {
            if (savedMedia.isNotEmpty()) {
                controller.finishWithMedia(status, LocalizedText.literal(text), savedMedia)
            } else {
                controller.finish(status, LocalizedText.literal(text))
            }
        }

        try {
            browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "正在准备页面…")

            // Step 0: Smart initial navigation (zero wasted turns!)
            val initialUrl = detectInitialUrl(task)
            if (initialUrl != null) {
                controller.updateStep(
                    RunStepView(index = stepIdx, state = "active", op = "open", target = "极速打开 $initialUrl"),
                    totalEstimate = 3,
                )
                browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "打开 $initialUrl")
                val s0 = System.nanoTime()
                browser.openAndWait(initialUrl)
                controller.updateStep(
                    RunStepView(
                        index = stepIdx,
                        state = "ok",
                        op = "open",
                        target = "已打开 ${browser.state.value.title.ifBlank { initialUrl }}",
                        durationMs = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L),
                    ),
                )
                stepIdx++
            } else if (!browser.state.value.visible) {
                browser.openAndWait(browser.state.value.url.ifBlank { "https://www.bing.com" })
            } else {
                browser.waitForWebViewReady()
            }

            if (!browser.isAgentRunCurrent(runGen)) {
                finishOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
                return true
            }

            // Path 0: Clean-Room JEV System-1 Ultrafast Browser Engine (if user configured a JEV model!)
            if (app.jevBrowser.isConfiguredAndEnabled()) {
                val jevRes = app.jevBrowser.runJevLoop(
                    goal = task,
                    controller = controller,
                    startStepIndex = stepIdx,
                    consumeSteering = consumeSteering,
                    runGeneration = runGen,
                )
                if (jevRes.handled) {
                    val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val sec = "%.1f".format(elapsedMs / 1000.0)
                    val finalText = when (jevRes.status) {
                        "done" -> "${jevRes.summary}\n\n_⚡ JEV System-1 浏览器极速完成 · ${sec}s_"
                        else -> jevRes.summary
                    }
                    finishOutcome(jevRes.status, finalText)
                    return true
                }
                if (!browser.isAgentRunCurrent(runGen)) {
                    finishOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
                    return true
                }
            }

            // Resolve LLM route via primary route snapshot / mesh FIRST so ¥5.00 charity quota, local endpoints,
            // and explicit Settings custom profiles NEVER cross-spend saved CC-Switch BYOK keys!
            val llmRoute = resolveBrowserLlmRoute()

            // Path 1: Full Antigravity-Speed Multi-Round Batch Ref LLM Loop
            if (llmRoute != null) {
                llmRoute.profile?.let { app.ccSwitch.recordUsage(it.id) }
                val llmOutcome = runLlmBatchLoop(
                    task = task,
                    route = llmRoute,
                    controller = controller,
                    resolvedRunId = resolvedRunId,
                    runGen = runGen,
                    startStepIndex = stepIdx,
                    savedMedia = savedMedia,
                    consumeSteering = consumeSteering,
                )
                if (llmOutcome != null) {
                    val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val sec = "%.1f".format(elapsedMs / 1000.0)
                    val finalText = if (llmOutcome.status == "done") {
                        "${llmOutcome.summary}\n\n_⚡ 内置浏览器极速完成 · ${sec}s_"
                    } else {
                        llmOutcome.summary
                    }
                    finishOutcome(llmOutcome.status, finalText)
                    return true
                }
                if (!browser.isAgentRunCurrent(runGen)) {
                    finishOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
                    return true
                }
            }

            // Path 2: Zero-Key Instant Deterministic Fast Path (<1.5s!)
            val fastOutcome = runZeroKeyFastPath(
                task = task,
                controller = controller,
                resolvedRunId = resolvedRunId,
                runGen = runGen,
                startStepIndex = stepIdx,
                savedMedia = savedMedia,
            )
            finishOutcome(fastOutcome.status, fastOutcome.summary)
            return true
        } finally {
            browser.setAgentHud(false)
        }
    }

    private fun resolveBrowserLlmRoute(): BrowserLlmRoute? {
        val cfg = app.settings.primaryRouteConfig.value
        val activeId = cfg.activeProfileId.trim()
        val primary = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        val isCharityActive = cfg.isBuiltInCharity ||
            activeId == SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeId == SolSettingsStore.BUILTIN_DEEPSEEK_PRO ||
            primary?.isBuiltInCharity == true
        val isLocalActive = cfg.allowKeylessLocal ||
            (cfg.baseUrl.isNotBlank() && SolCcSwitchStore.isLocalEndpoint(cfg.baseUrl)) ||
            primary?.allowKeylessLocal == true
        val isExplicitCustomActive = activeId.isNotBlank() &&
            activeId != SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
            activeId != "legacy_custom"

        if (app.hasConfiguredModelApi() ||
            (primary != null && (primary.apiKey.isNotBlank() || primary.allowKeylessLocal))
        ) {
            return BrowserLlmRoute(useMesh = true)
        }
        if (isCharityActive || isLocalActive || isExplicitCustomActive || primary?.suppressCloudFallback == true) {
            return null
        }

        val activeProfile = app.ccSwitch.activeAgentProfile() ?: app.ccSwitch.resolveConfiguredChatEndpoint()
        val apiKey = activeProfile?.apiKey?.trim().orEmpty()
        return if (activeProfile != null && app.ccSwitch.isProfileConfigured(activeProfile)) {
            BrowserLlmRoute(useMesh = false, profile = activeProfile, apiKey = apiKey)
        } else {
            null
        }
    }

    private suspend fun runLlmBatchLoop(
        task: String,
        route: BrowserLlmRoute,
        controller: SolLocalFrontendPort.RunController,
        resolvedRunId: String,
        runGen: Long,
        startStepIndex: Int,
        savedMedia: MutableList<ThreadMediaView>,
        consumeSteering: () -> String?,
    ): BrowserLoopOutcome? {
        val browser = app.interactiveBrowser
        fun isRunCurrent(): Boolean = browser.isAgentRunCurrent(runGen)
        var stepIdx = startStepIndex
        val historyNotes = mutableListOf<String>()
        var latestSteering = ""

        for (round in 1..6) {
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已按你的点击交还浏览器控制权。")
            }
            consumeSteering()?.takeIf { it.isNotBlank() }?.let { st ->
                latestSteering = st
                historyNotes.add("用户最新实时要求：$st")
            }

            browser.setAgentHud(true, "⚡ Sol 极速操作浏览器 · 第 $round 轮", "正在秒级解析 DOM 元素编号…")
            val dom = browser.captureFastDomContext(showVisualBadges = true)
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已按你的点击交还浏览器控制权。")
            }

            // Fail-closed CAPTCHA / human-verification handoff before planning or acting!
            val pageBlocker = SolBrowserSafetyGuard.inspectPageContent(dom.url, dom.title, dom.excerpt)
            if (pageBlocker?.kind == "CAPTCHA_DETECTED") {
                browser.setAgentHud(true, "🛡️ 检测到人机验证", "请点击「接管」亲自完成验证")
                controller.updateStep(
                    RunStepView(
                        index = stepIdx++,
                        state = "ok",
                        op = "captcha_handoff",
                        target = "🛡️ 检测到人机验证/滑块门禁，已暂停交由用户接管",
                        durationMs = 1L,
                    ),
                )
                return BrowserLoopOutcome(
                    status = "need_user",
                    summary = "🛡️ 检测到当前页面出现人机验证（${pageBlocker.reason}），已为你停在 **${dom.title.ifBlank { dom.url }}**。请直接点「接管」亲自完成验证后告诉我继续。",
                )
            }

            val plan = requestBatchPlan(
                task = task,
                steering = latestSteering,
                dom = dom,
                history = historyNotes,
                route = route,
            )
            // Recheck generation IMMEDIATELY after network call so user takeover blocks stale in-flight actions!
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已按你的点击交还浏览器控制权。")
            }
            if (plan == null) {
                return if (round == 1 && historyNotes.isEmpty()) {
                    null
                } else {
                    BrowserLoopOutcome(
                        status = "incomplete",
                        summary = buildIncompleteDigest(dom, browser.extractReadableText(), "模型规划请求暂时失败，任务尚未确认完成。"),
                    )
                }
            }

            if (plan.actions.isEmpty()) {
                val sum = plan.summary.ifBlank { buildCleanDigest(dom, browser.extractReadableText()) }
                val finalStatus = if (plan.done) "done" else "incomplete"
                return BrowserLoopOutcome(finalStatus, sum)
            }

            // Execute entire action batch in ONE turn at Antigravity speed!
            for (act in plan.actions) {
                if (!isRunCurrent()) {
                    return BrowserLoopOutcome("cancelled", "已交还浏览器控制权。")
                }
                consumeSteering()?.takeIf { it.isNotBlank() }?.let { st ->
                    latestSteering = st
                    historyNotes.add("中途纠偏：$st")
                }
                val s0 = System.nanoTime()
                val op = act.op.lowercase().trim()
                val desc = describeAction(act)

                // Payment / transfer confirmation gate for clicks and form submissions!
                val needsPaymentCheck = op == "click" || op == "click_text" ||
                    ((op == "type" || op == "input" || op == "fill") && act.submit)
                if (needsPaymentCheck && !app.settings.allowSensitivePayment.value) {
                    val refLabel = if (act.ref > 0) {
                        dom.items.firstOrNull { it.ref == act.ref }?.label.orEmpty()
                    } else {
                        act.text
                    }
                    if (isPaymentSensitiveAction(refLabel, dom, pageBlocker)) {
                        val labelDesc = refLabel.ifBlank { desc }
                        val approved = requestBrowserPaymentApproval(
                            controller = controller,
                            runId = resolvedRunId,
                            stepIndex = stepIdx,
                            labelDesc = labelDesc,
                            dom = dom,
                        )
                        if (!isRunCurrent()) {
                            return BrowserLoopOutcome("cancelled", "已交还浏览器控制权。")
                        }
                        if (!approved) {
                            controller.updateStep(
                                RunStepView(
                                    index = stepIdx++,
                                    state = "ok",
                                    op = "payment_guard",
                                    target = "🛡️ 支付/转账操作「$labelDesc」未获批准，已安全暂停",
                                    durationMs = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L),
                                ),
                            )
                            return BrowserLoopOutcome(
                                status = "need_user",
                                summary = "🛡️ 已在支付/转账操作 **「$labelDesc」** 前自动暂停并等待人工确认。请直接在浏览器中人工操作或确认后继续。",
                            )
                        }
                    }
                }

                browser.setAgentHud(true, "⚡ Sol 极速操作浏览器 · 第 $round 轮", desc)
                controller.updateStep(
                    RunStepView(index = stepIdx, state = "active", op = op.ifBlank { "browser" }, target = desc),
                    totalEstimate = stepIdx + 2,
                )

                var ok = true
                when (op) {
                    "open", "goto", "navigate" -> {
                        val cleanUrl = sanitizeAndValidateHttpUrl(act.url)
                        ok = if (cleanUrl != null && isRunCurrent()) {
                            browser.openAndWait(cleanUrl)
                        } else {
                            false
                        }
                    }
                    "type", "input", "fill" -> {
                        if (act.ref > 0 && isRunCurrent()) {
                            ok = browser.typeRef(act.ref, act.text, submit = act.submit)
                            if (act.submit && isRunCurrent()) browser.waitForPageSettle()
                        } else ok = false
                    }
                    "click" -> {
                        if (act.ref > 0 && isRunCurrent()) {
                            ok = browser.clickRef(act.ref)
                            if (ok && isRunCurrent()) browser.waitForPageSettle()
                        } else ok = false
                    }
                    "click_text" -> {
                        if (isRunCurrent()) {
                            val hit = browser.clickByText(act.text.ifBlank { "first_result" })
                            ok = hit.isNotBlank()
                            if (ok && isRunCurrent()) browser.waitForPageSettle()
                        } else ok = false
                    }
                    "scroll" -> if (isRunCurrent()) browser.scrollBy(act.dy) else ok = false
                    "back" -> if (isRunCurrent()) browser.goBack() else ok = false
                    "forward" -> if (isRunCurrent()) browser.goForward() else ok = false
                    "screenshot" -> {
                        val entry = if (isRunCurrent()) browser.captureScreenshotToFiles(app.fileAssistant) else null
                        if (entry != null) {
                            savedMedia.add(
                                ThreadMediaView(
                                    kind = "image",
                                    fileId = entry.id,
                                    url = entry.localUrl,
                                    title = entry.name,
                                    locationGuide = entry.displayLocation,
                                    savedToGallery = entry.savedToGallery,
                                ),
                            )
                            historyNotes.add("已截图保存到 ${entry.displayLocation}")
                        } else ok = false
                    }
                    "extract" -> {
                        val txt = browser.extractReadableText(2400)
                        historyNotes.add("已提取正文(${txt.length}字)：${txt.take(260)}")
                    }
                }
                val dur = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(
                    RunStepView(
                        index = stepIdx,
                        state = if (ok) "ok" else "failed",
                        op = op.ifBlank { "browser" },
                        target = desc,
                        durationMs = dur,
                    ),
                )
                historyNotes.add("${if (ok) "✓" else "✕"} $desc (${dur}ms)")
                stepIdx++
            }

            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已交还浏览器控制权。")
            }
            if (plan.done) {
                val finalDom = browser.captureFastDomContext(showVisualBadges = true)
                val postBlocker = SolBrowserSafetyGuard.inspectPageContent(finalDom.url, finalDom.title, finalDom.excerpt)
                if (postBlocker?.kind == "CAPTCHA_DETECTED") {
                    return BrowserLoopOutcome(
                        status = "need_user",
                        summary = "🛡️ 页面跳转后出现人机验证（${postBlocker.reason}），请点「接管」亲自完成验证后告诉我继续。",
                    )
                }
                val doneSum = plan.summary.ifBlank { buildCleanDigest(finalDom, browser.extractReadableText()) }
                return BrowserLoopOutcome("done", doneSum)
            }
        }

        if (!isRunCurrent()) {
            return BrowserLoopOutcome("cancelled", "已交还浏览器控制权。")
        }
        val endDom = browser.captureFastDomContext(showVisualBadges = true)
        return BrowserLoopOutcome(
            status = "incomplete",
            summary = buildIncompleteDigest(endDom, browser.extractReadableText(), "已执行完 6 轮浏览器规划，但目标尚未确认完全达成。"),
        )
    }

    private suspend fun runZeroKeyFastPath(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        resolvedRunId: String,
        runGen: Long,
        startStepIndex: Int,
        savedMedia: MutableList<ThreadMediaView>,
    ): BrowserLoopOutcome {
        val browser = app.interactiveBrowser
        fun isRunCurrent(): Boolean = browser.isAgentRunCurrent(runGen)
        var stepIdx = startStepIndex
        val low = task.lowercase()
        var hadFailedExplicitAction = false

        if (!isRunCurrent()) {
            return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
        }

        browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "正在标出可交互元素并读取页面…")
        var dom = browser.captureFastDomContext(showVisualBadges = true)
        if (!isRunCurrent()) {
            return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
        }

        val initialBlocker = SolBrowserSafetyGuard.inspectPageContent(dom.url, dom.title, dom.excerpt)
        if (initialBlocker?.kind == "CAPTCHA_DETECTED") {
            browser.setAgentHud(true, "🛡️ 检测到人机验证", "请点击「接管」亲自完成验证")
            controller.updateStep(
                RunStepView(
                    index = stepIdx++,
                    state = "ok",
                    op = "captcha_handoff",
                    target = "🛡️ 检测到人机验证/滑块门禁，已暂停交由用户接管",
                    durationMs = 1L,
                ),
            )
            return BrowserLoopOutcome(
                status = "need_user",
                summary = "🛡️ 检测到当前页面出现人机验证（${initialBlocker.reason}），已为你停在 **${dom.title.ifBlank { dom.url }}**。请直接点「接管」亲自完成验证后告诉我继续。",
            )
        }

        // 1. Direct numbered ref click: "点击 3" / "点[4]" / "click 5"
        val refClick = Regex("""(?:点|点击|click)\s*[\[#第]?\s*(\d{1,2})\s*[\]个条]?""", RegexOption.IGNORE_CASE).find(task)
        if (refClick != null) {
            val refNum = refClick.groupValues[1].toIntOrNull() ?: 0
            if (refNum > 0) {
                val targetLabel = dom.items.firstOrNull { it.ref == refNum }?.label.orEmpty()
                if (!app.settings.allowSensitivePayment.value &&
                    isPaymentSensitiveAction(targetLabel, dom, initialBlocker)
                ) {
                    val labelDesc = targetLabel.ifBlank { "元素 [$refNum]" }
                    val approved = requestBrowserPaymentApproval(
                        controller = controller,
                        runId = resolvedRunId,
                        stepIndex = stepIdx,
                        labelDesc = labelDesc,
                        dom = dom,
                    )
                    if (!isRunCurrent()) {
                        return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
                    }
                    if (!approved) {
                        return BrowserLoopOutcome(
                            status = "need_user",
                            summary = "🛡️ 已在支付/转账操作 **「$labelDesc」** 前自动暂停并等待人工确认。",
                        )
                    }
                }
                if (!isRunCurrent()) {
                    return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
                }
                val s0 = System.nanoTime()
                browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "点击元素 [$refNum]")
                val ok = browser.clickRef(refNum)
                if (!ok) hadFailedExplicitAction = true
                if (ok && isRunCurrent()) browser.waitForPageSettle()
                controller.updateStep(
                    RunStepView(
                        index = stepIdx++,
                        state = if (ok) "ok" else "failed",
                        op = "click",
                        target = "点击页面元素 [$refNum]",
                        durationMs = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L),
                    ),
                )
                dom = browser.captureFastDomContext(showVisualBadges = true)
            }
        }

        // 2. Click first search result if requested
        if (Regex("""(点开第一|点击第一|打开第一|第一条|第一个结果|first\s+result)""", RegexOption.IGNORE_CASE).containsMatchIn(task)) {
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
            }
            val s0 = System.nanoTime()
            browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "点开第一条主结果…")
            val clickedLabel = browser.clickByText("first_result")
            if (clickedLabel.isBlank()) hadFailedExplicitAction = true
            if (clickedLabel.isNotBlank() && isRunCurrent()) browser.waitForPageSettle()
            controller.updateStep(
                RunStepView(
                    index = stepIdx++,
                    state = if (clickedLabel.isNotBlank()) "ok" else "failed",
                    op = "click_text",
                    target = if (clickedLabel.isNotBlank()) "已点开：$clickedLabel" else "未找到可点击的首条结果",
                    durationMs = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L),
                ),
            )
            dom = browser.captureFastDomContext(showVisualBadges = true)
        }

        // 3. Scroll if requested
        if (low.contains("往下") || low.contains("向下") || low.contains("scroll down")) {
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
            }
            browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "向下滚动浏览…")
            browser.scrollBy(720)
            controller.updateStep(RunStepView(index = stepIdx++, state = "ok", op = "scroll", target = "向下滚动一屏", durationMs = 180L))
            dom = browser.captureFastDomContext(showVisualBadges = true)
        } else if (low.contains("往上") || low.contains("向上") || low.contains("scroll up")) {
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
            }
            browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "向上滚动…")
            browser.scrollBy(-720)
            controller.updateStep(RunStepView(index = stepIdx++, state = "ok", op = "scroll", target = "向上滚动一屏", durationMs = 180L))
            dom = browser.captureFastDomContext(showVisualBadges = true)
        }

        // 4. Screenshot to Sol File Assistant if requested
        if (low.contains("截图") || low.contains("截屏") || low.contains("screenshot")) {
            if (!isRunCurrent()) {
                return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
            }
            val s0 = System.nanoTime()
            browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "正在截图存入 Sol 文件助手…")
            val entry = browser.captureScreenshotToFiles(app.fileAssistant)
            if (entry != null) {
                savedMedia.add(
                    ThreadMediaView(
                        kind = "image",
                        fileId = entry.id,
                        url = entry.localUrl,
                        title = entry.name,
                        locationGuide = entry.displayLocation,
                        savedToGallery = entry.savedToGallery,
                    ),
                )
                controller.updateStep(
                    RunStepView(
                        index = stepIdx++,
                        state = "ok",
                        op = "screenshot",
                        target = "已截图保存到 ${entry.displayLocation}",
                        durationMs = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L),
                    ),
                )
            }
        }

        if (!isRunCurrent()) {
            return BrowserLoopOutcome("cancelled", "已暂停自动操控，浏览器已交还给你亲自操作。")
        }

        val postBlocker = SolBrowserSafetyGuard.inspectPageContent(dom.url, dom.title, dom.excerpt)
        if (postBlocker?.kind == "CAPTCHA_DETECTED") {
            return BrowserLoopOutcome(
                status = "need_user",
                summary = "🛡️ 当前页面出现人机验证（${postBlocker.reason}），请点「接管」亲自完成验证后告诉我继续。",
            )
        }

        // 5. Fast readable text extraction & structured summary
        val sEx = System.nanoTime()
        browser.setAgentHud(true, "⚡ Sol 极速操作浏览器", "正在提取页面重点…")
        val readable = browser.extractReadableText(2800)
        controller.updateStep(
            RunStepView(
                index = stepIdx,
                state = "ok",
                op = "extract",
                target = "已标出 ${dom.count} 个可操作元素并提取正文",
                durationMs = ((System.nanoTime() - sEx) / 1_000_000L).coerceAtLeast(1L),
            ),
        )
        return if (hadFailedExplicitAction) {
            BrowserLoopOutcome(
                status = "incomplete",
                summary = buildIncompleteDigest(dom, readable, "部分直达点击操作未命中目标元素，请结合下方编号继续指示。"),
            )
        } else {
            BrowserLoopOutcome("done", buildCleanDigest(dom, readable))
        }
    }

    private fun stripTrailingUrlPunctuation(raw: String): String {
        var s = raw.trim()
        while (s.isNotEmpty() && s.last() in TRAILING_URL_PUNCTUATION) {
            s = s.dropLast(1)
        }
        return s
    }

    private fun sanitizeAndValidateHttpUrl(raw: String): String? {
        val clean = stripTrailingUrlPunctuation(raw)
        if (clean.isBlank()) return null
        val parsed = runCatching { clean.toHttpUrlOrNull() }.getOrNull() ?: return null
        return if (parsed.scheme == "http" || parsed.scheme == "https") parsed.toString() else null
    }

    private fun isPaymentSensitiveAction(
        targetLabel: String,
        dom: SolInteractiveBrowserController.FastDomContext,
        pageBlocker: BrowserBlocker?,
    ): Boolean {
        val cleanTarget = targetLabel.trim()
        if (cleanTarget.isNotEmpty() && SAFE_EXIT_REGEX.containsMatchIn(cleanTarget)) {
            return false
        }
        val sanitizedTarget = cleanTarget.replace(BENIGN_PAYMENT_PHRASES_REGEX, " ").trim()
        if (sanitizedTarget.isNotBlank()) {
            val gate = SolSentinelGate.evaluate(
                SolSentinelGate.ActionCandidate(op = "click", target = sanitizedTarget, screenTitle = dom.title),
            )
            val isPaymentOrTransfer = gate.kind == SolSentinelGate.RiskKind.PAYMENT ||
                gate.kind == SolSentinelGate.RiskKind.TRANSFER
            if (gate.verdict != SolSentinelGate.Verdict.ALLOW && isPaymentOrTransfer) {
                return true
            }
        }
        if (pageBlocker?.kind == "PAYMENT_SENSITIVE") {
            if (cleanTarget.isBlank() ||
                Regex("""(确认|提交|确定|支付|付款|下单|结算|继续|下一步|pay|submit|confirm|checkout|order)""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(cleanTarget)
            ) {
                return true
            }
        }
        return false
    }

    private suspend fun requestBrowserPaymentApproval(
        controller: SolLocalFrontendPort.RunController,
        runId: String,
        stepIndex: Int,
        labelDesc: String,
        dom: SolInteractiveBrowserController.FastDomContext,
    ): Boolean {
        val decision = CompletableDeferred<Boolean>()
        val approvalId = "apv_browser_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val digest = "browser:${dom.url.take(64)}:${labelDesc.take(40)}"
        controller.registerApprovalResume { approved ->
            decision.complete(approved)
        }
        app.interactiveBrowser.setAgentHud(true, "🛡️ 等待支付确认", "请在卡片中右滑确认「${labelDesc.take(20)}」")
        controller.requestApproval(
            ApprovalView(
                id = approvalId,
                runId = runId,
                stepIndex = stepIndex,
                kind = "payment",
                affordance = "slide",
                action = LocalizedText.literal("确认浏览器支付/转账操作：$labelDesc"),
                facts = listOf(
                    ApprovalFact(LocalizedText.literal("页面"), dom.title.ifBlank { dom.url }.take(60)),
                    ApprovalFact(LocalizedText.literal("目标控件"), labelDesc.take(60)),
                ),
                appLabel = "内置浏览器",
                digest = digest,
                rule = "browser_payment_confirm",
                requiresPresence = true,
                createdAt = System.currentTimeMillis(),
            ),
        )
        return withTimeoutOrNull(APPROVAL_WAIT_TIMEOUT_MS) { decision.await() } == true
    }

    private fun detectInitialUrl(task: String): String? {
        val urlMatch = Regex("""(https?://[^\s)）\]》」]+)""", RegexOption.IGNORE_CASE).find(task)
        if (urlMatch != null) {
            sanitizeAndValidateHttpUrl(urlMatch.groupValues[1])?.let { return it }
        }

        val low = task.lowercase()
        // Browser search shortcut: "用浏览器搜索 xxx" -> direct Bing search URL (saves 1 full LLM round!)
        val searchInBrowser = Regex(
            """(?:用内置浏览器|用浏览器|打开浏览器|在浏览器里?|browser)\s*(?:帮我)?(?:搜索|搜一下|搜|查一下|查|search(?:\s+for)?)\s*[:：]?\s*(.+?)(?:并.*|然后.*|$)""",
            RegexOption.IGNORE_CASE,
        ).find(task)
        if (searchInBrowser != null) {
            val q = searchInBrowser.groupValues[1].trim()
            if (q.isNotBlank()) {
                return "https://www.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8")
            }
        }

        val domainMatch = Regex("""\b([a-z0-9-]+\.(?:com|cn|org|net|io|ai|dev|edu|gov)(?:/[^\s]*)?)\b""", RegexOption.IGNORE_CASE).find(low)
        if (domainMatch != null) {
            sanitizeAndValidateHttpUrl("https://" + domainMatch.groupValues[1])?.let { return it }
        }

        for ((k, u) in knownSites) {
            if (low.contains(k) && (low.contains("打开") || low.contains("访问") || low.contains("去") || low.contains("open") || low.contains("browser") || low.contains("浏览器"))) {
                return u
            }
        }
        return null
    }

    private suspend fun requestBatchPlan(
        task: String,
        steering: String,
        dom: SolInteractiveBrowserController.FastDomContext,
        history: List<String>,
        route: BrowserLlmRoute,
    ): BrowserBatchPlan? = withContext(Dispatchers.IO) {
        val elemLines = dom.items.take(45).joinToString("\n") { it ->
            val extra = buildString {
                if (it.type.isNotBlank()) append(" type=${it.type}")
                if (it.value.isNotBlank()) append(" val=\"${it.value}\"")
                if (it.href.isNotBlank()) append(" href=${it.href.take(70)}")
            }
            "[${it.ref}] <${it.tag}$extra> ${it.label}"
        }
        val sysPrompt = """
            You are Sol's Antigravity-speed autonomous mobile browser operator.
            Given the live page's numbered interactive DOM elements [1]..[N] and visible text, output a SINGLE compact JSON object ONLY (no markdown fences) with a batch of fast actions to accomplish the user's goal in minimal rounds.
            Schema:
            {"thought":"brief plan","done":false,"summary":"Markdown answer when done=true","actions":[{"op":"open|type|click|click_text|scroll|back|screenshot|extract","url":"","ref":0,"text":"","submit":false,"dy":620}]}
            Rules:
            - Batch multiple deterministic steps together (e.g. type with submit=true, or scroll + screenshot) for maximum speed.
            - If the user's goal is already answered by the visible page text, set "done":true, "actions":[], and provide a concise helpful Markdown "summary" in the user's language.
            - Never click payment/purchase buttons automatically.
        """.trimIndent()
        val userPrompt = buildString {
            append("Goal: $task\n")
            if (steering.isNotBlank()) append("LATEST USER STEERING (HIGHEST PRIORITY): $steering\n")
            append("Current URL: ${dom.url}\nTitle: ${dom.title}\n")
            if (history.isNotEmpty()) append("Executed so far:\n${history.takeLast(8).joinToString("\n")}\n")
            append("Interactive elements:\n$elemLines\n")
            if (dom.excerpt.isNotBlank()) append("Visible text excerpt:\n${dom.excerpt.take(1800)}")
        }

        if (route.useMesh) {
            return@withContext try {
                val raw = app.mesh.quickChat(
                    systemPrompt = sysPrompt,
                    userText = userPrompt,
                    history = emptyList(),
                )
                parsePlanFromText(raw)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }

        val profile = route.profile ?: return@withContext null
        val apiKey = route.apiKey
        val normBase = SolProviderGateway.normalizeGatewayBaseUrl(profile.baseUrl).ifBlank { profile.baseUrl.trimEnd('/') }
        val proto = SolProviderGateway.normalizeProtocol(profile.protocol)
        val modelId = profile.chatModel.ifBlank { "deepseek-chat" }

        try {
            val isAnthropic = proto == SolProviderGateway.PROTO_ANTHROPIC || normBase.contains("anthropic.com", ignoreCase = true)
            val endpoint = if (isAnthropic) "$normBase/messages" else "$normBase/chat/completions"
            val bodyObj = if (isAnthropic) {
                JsonObject(
                    mapOf(
                        "model" to JsonPrimitive(modelId),
                        "max_tokens" to JsonPrimitive(700),
                        "system" to JsonPrimitive(sysPrompt),
                        "messages" to JsonArray(
                            listOf(
                                JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(userPrompt))),
                            ),
                        ),
                    ),
                )
            } else {
                JsonObject(
                    mapOf(
                        "model" to JsonPrimitive(modelId),
                        "temperature" to JsonPrimitive(0.1),
                        "max_tokens" to JsonPrimitive(700),
                        "messages" to JsonArray(
                            listOf(
                                JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(sysPrompt))),
                                JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(userPrompt))),
                            ),
                        ),
                    ),
                )
            }
            val req = Request.Builder()
                .url(endpoint)
                .post(bodyObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .apply {
                    if (isAnthropic) {
                        if (apiKey.isNotBlank()) header("x-api-key", apiKey)
                        header("anthropic-version", "2023-06-01")
                        if (apiKey.isNotBlank() && !normBase.contains("api.anthropic.com", ignoreCase = true)) {
                            header("Authorization", "Bearer $apiKey")
                        }
                    } else if (apiKey.isNotBlank()) {
                        header("Authorization", "Bearer $apiKey")
                    }
                }
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val raw = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(raw).jsonObject
                val content = if (isAnthropic) {
                    root["content"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                } else {
                    root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                }
                parsePlanFromText(content)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildIncompleteDigest(
        dom: SolInteractiveBrowserController.FastDomContext,
        readable: String,
        reason: String,
    ): String = buildString {
        append("⚠️ **浏览器任务尚未完全结束**：$reason\n\n")
        append(buildCleanDigest(dom, readable))
    }

    private fun parsePlanFromText(raw: String): BrowserBatchPlan? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val slice = raw.substring(start, end + 1)
        return runCatching { json.decodeFromString(BrowserBatchPlan.serializer(), slice) }.getOrNull()
    }

    private fun describeAction(a: BrowserAction): String = when (a.op.lowercase()) {
        "open", "goto", "navigate" -> "打开 ${a.url.take(48)}"
        "type", "input", "fill" -> "在 [${a.ref}] 输入「${a.text.take(24)}」${if (a.submit) "并回车" else ""}"
        "click" -> "点击元素 [${a.ref}]"
        "click_text" -> "点击「${a.text.ifBlank { "首条结果" }.take(24)}」"
        "scroll" -> if (a.dy >= 0) "向下滚动页面" else "向上滚动页面"
        "back" -> "返回上一页"
        "forward" -> "前进下一页"
        "screenshot" -> "截取当前网页存入 Sol 文件助手"
        "extract" -> "提取页面正文重点"
        else -> "执行浏览器动作 ${a.op}"
    }

    private fun buildCleanDigest(dom: SolInteractiveBrowserController.FastDomContext, readable: String): String {
        val lines = readable.lines().map { it.trim() }.filter { it.length >= 12 }.distinct().take(6)
        val topLinks = dom.items.filter { it.tag == "a" && it.label.length >= 4 && it.href.startsWith("http") }.take(5)
        return buildString {
            append("### ${dom.title.ifBlank { "当前网页" }}\n")
            if (dom.url.isNotBlank()) append("链接：${dom.url}\n\n")
            if (lines.isNotEmpty()) {
                append("**页面重点摘录：**\n")
                lines.forEach { append("- ${it.take(140)}\n") }
            }
            if (topLinks.isNotEmpty()) {
                append("\n**已标出可一键点击的元素（共 ${dom.count} 个）：**\n")
                topLinks.forEach { append("- `[${it.ref}]` ${it.label}\n") }
            }
            append("\n你可以直接说「点击 [编号]」、「点开第一个」、「向下滚动」或「截图」，我会立刻操作内置浏览器。")
        }
    }
}
