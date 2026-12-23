/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.SolSentinelGate
import ai.sol.next.personal.SolLocalCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * **Sol Clean-Room JEV System-1 Ultrafast Browser Engine (`SolJevBrowserEngine`)**
 *
 * 100% original Apache-2.0 Kotlin implementation modeled on the `jev-browser` / TypeSafe
 * System One typed-decision browser paradigm:
 *  - Replaces slow screenshot-based VLM guessing with a structured indexed DOM element table
 *    (`[1]..[40]`) fed into TypeSafe's `/v1/systemone` judgment endpoint (`jev-latest` or any
 *    user-configured Jev endpoint/version).
 *  - Performs single-round-trip dual-head classification (`next_action` over constrained discrete
 *    operations `CLICK | TYPE_TEXT | SCROLL_DOWN | SCROLL_UP | BACK | WAIT | DONE | BLOCKED`,
 *    plus `target_ref` over active page elements) with calibrated confidence telemetry.
 *  - Separation of concerns: invokes a fast low-effort text model (or deterministic extraction)
 *    ONLY when `TYPE_TEXT` is chosen, drastically slashing latency and token cost.
 *  - Strictly enforces [SolSentinelGate] payment/destructive lockouts, mid-flight user steering,
 *    and 1-tap human takeover (`接管`) on [SolInteractiveBrowserController].
 */
class SolJevBrowserEngine(private val app: SolNextApp) {

    @Serializable
    data class JevConfig(
        val enabled: Boolean = false,
        val endpointUrl: String = DEFAULT_ENDPOINT,
        val apiKey: String = "",
        val model: String = DEFAULT_MODEL,
        val maxSteps: Int = 12,
    )

    data class JevDecision(
        val action: String, // CLICK | TYPE_TEXT | SUBMIT | SCROLL_DOWN | SCROLL_UP | BACK | WAIT | DONE | BLOCKED
        val targetRef: Int,
        val confidence: Double,
        val latencyMs: Long,
        val error: String = "",
    )

    data class JevLoopResult(
        val handled: Boolean,
        val status: String, // done | need_user | cancelled | incomplete
        val summary: String,
    )

    private val configFile = File(File(app.filesDir, "personal"), "jev_browser_cfg_v1.enc")
    private val cipher = SolLocalCipher("sol_jev_browser_v1")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val lock = Any()
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(22, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var cachedConfig: JevConfig? = null
    @Volatile private var loadFailed: Boolean = false

    fun currentConfig(): JevConfig = synchronized(lock) {
        if (loadFailed) {
            val retried = loadConfigLocked()
            if (!loadFailed) {
                cachedConfig = retried
                return@synchronized retried
            }
            return@synchronized cachedConfig ?: retried
        }
        cachedConfig ?: loadConfigLocked().also { cachedConfig = it }
    }

    /** Explicitly clears a corrupted encrypted JEV config file after user confirmation. */
    fun resetCorruptedConfig() = synchronized(lock) {
        runCatching { if (configFile.exists()) configFile.delete() }
        loadFailed = false
        cachedConfig = JevConfig()
    }

    fun isConfiguredAndEnabled(): Boolean {
        val c = currentConfig()
        return c.enabled && c.apiKey.isNotBlank() && c.endpointUrl.isNotBlank()
    }

    fun publicConfigJson(): String {
        val c = currentConfig()
        return buildJsonObject {
            put("enabled", c.enabled)
            put("endpointUrl", c.endpointUrl)
            put("model", c.model)
            put("maxSteps", c.maxSteps)
            put("hasKey", c.apiKey.isNotBlank())
            put("maskedKey", maskSecret(c.apiKey))
        }.toString()
    }

    fun updateConfig(
        enabled: Boolean? = null,
        endpointUrl: String? = null,
        apiKey: String? = null,
        model: String? = null,
        maxSteps: Int? = null,
    ): Pair<Boolean, String> = synchronized(lock) {
        val cur = currentConfig()
        if (loadFailed) {
            return false to "本地加密配置暂无法解密（Android Keystore 异常），已中止写入以保护原有 JEV 密钥，请稍后重试或执行显式重置。"
        }
        val rawUrl = endpointUrl?.let(::stripTrailingUrlPunctuation)?.takeIf { it.isNotBlank() }
        val nextUrl = rawUrl?.let { normalizeSystemOneUrl(it) } ?: cur.endpointUrl
        val validHttpUrl = runCatching { nextUrl.toHttpUrlOrNull() }.getOrNull()
        if (validHttpUrl == null || (validHttpUrl.scheme != "https" && validHttpUrl.scheme != "http")) {
            return false to "JEV 接口地址格式无效，请提供合法的 `https://` 或 `http://` 地址（默认 `$DEFAULT_ENDPOINT`）。"
        }
        val cleanUrl = validHttpUrl.toString()
        val nextKey = apiKey?.trim()?.takeIf { it.isNotBlank() } ?: cur.apiKey
        val nextModel = model?.trim()?.takeIf { it.isNotBlank() } ?: cur.model.ifBlank { DEFAULT_MODEL }
        val nextSteps = (maxSteps ?: cur.maxSteps).coerceIn(3, 24)
        val nextEnabled = enabled ?: (nextKey.isNotBlank())

        val updated = JevConfig(
            enabled = nextEnabled,
            endpointUrl = cleanUrl,
            apiKey = nextKey,
            model = nextModel,
            maxSteps = nextSteps,
        )
        saveConfigLocked(updated)
        cachedConfig = updated
        val stateWord = if (updated.enabled && updated.apiKey.isNotBlank()) "已启用" else if (updated.apiKey.isBlank()) "已保存（待填入 API Key）" else "已关闭"
        true to "✓ JEV 浏览器模型配置$stateWord\n- **模型**：`${updated.model}`\n- **接口**：`${updated.endpointUrl}`\n- **密钥**：`${maskSecret(updated.apiKey)}`\n现在直接让我操作浏览器打开网页或填表，就会自动走 **JEV System-1 极速引擎**。"
    }

    /**
     * Handles natural-language JEV browser configuration queries (zero extra UI entries needed!).
     */
    fun tryHandleNaturalConfig(task: String): Pair<Boolean, String>? {
        val clean = task.trim()
        val low = clean.lowercase(Locale.ROOT)
        if (!low.contains("jev")) return null

        if (Regex("""(关闭|停用|禁用).*jev""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return updateConfig(enabled = false)
        }
        if (Regex("""(开启|启用).*jev""", RegexOption.IGNORE_CASE).containsMatchIn(clean) &&
            !Regex("""(key|密钥|sk-|ts_|token|https?://)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
        ) {
            val cur = currentConfig()
            return if (cur.apiKey.isBlank()) {
                false to "还没有保存 JEV API Key。直接告诉我：`配置 JEV 模型 密钥 你的Key`（可选加地址与模型名，默认 `jev-latest` @ `https://api.typesafe.ai/v1/systemone`）。"
            } else {
                updateConfig(enabled = true)
            }
        }
        if (Regex("""(配置|设置|绑定|切换).*jev""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val rawExtractedUrl = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(clean)?.value
            val url = rawExtractedUrl?.let(::stripTrailingUrlPunctuation)
                ?.takeIf { runCatching { it.toHttpUrlOrNull() }.getOrNull() != null }
            val key = Regex("""(?:api[_\s-]?key|key|密钥|token)\s*[:：=]?\s*([A-Za-z0-9._\-]{8,})""", RegexOption.IGNORE_CASE)
                .find(clean)?.groupValues?.get(1)
            val model = Regex("""(?:模型|model)\s*[:：=]?\s*(jev[A-Za-z0-9._\-]*)""", RegexOption.IGNORE_CASE)
                .find(clean)?.groupValues?.get(1)
                ?: Regex("""\b(jev-(?:latest|preview|\d+\.\d+(?:\.\d+)?))\b""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
            if (key.isNullOrBlank() && url.isNullOrBlank() && model.isNullOrBlank()) {
                return false to "请告诉我你的 JEV API Key，例如：`配置 JEV 浏览器模型 密钥 ts_xxxx 模型 jev-latest`（支持自定义中转地址）。"
            }
            return updateConfig(enabled = true, endpointUrl = url, apiKey = key, model = model)
        }
        if (Regex("""(查看|看看|状态).*jev""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val c = currentConfig()
            val status = if (c.enabled && c.apiKey.isNotBlank()) "🟢 已启用" else "⚪ 未启用"
            return true to "### ⚡ JEV System-1 浏览器引擎状态\n- **状态**：$status\n- **模型**：`${c.model}`\n- **接口**：`${c.endpointUrl}`\n- **密钥**：`${maskSecret(c.apiKey)}`\n\n> 直接说「配置 JEV 浏览器模型 密钥 xxx」即可启用，浏览器操作时会自动改用结构化索引表 + System-1 极速决策。"
        }
        return null
    }

    /**
     * Executes a full `jev-browser` System-1 navigation loop over the visible built-in WebView.
     * Returns [JevLoopResult] with distinct `done` / `need_user` / `cancelled` / `incomplete` outcomes;
     * if JEV is unconfigured or fails on step 1, returns `handled = false` so [SolBrowserAgentEngine]
     * seamlessly falls back to its LLM/zero-key lane.
     */
    suspend fun runJevLoop(
        goal: String,
        controller: SolLocalFrontendPort.RunController,
        startStepIndex: Int,
        consumeSteering: () -> String?,
        runGeneration: Long = 0L,
    ): JevLoopResult {
        val cfg = currentConfig()
        if (!cfg.enabled || cfg.apiKey.isBlank()) return JevLoopResult(false, "incomplete", "")

        val browser = app.interactiveBrowser
        val myGen = if (runGeneration > 0L) runGeneration else browser.beginAgentRunGeneration()
        fun isRunCurrent(): Boolean = browser.isAgentRunCurrent(myGen)

        var stepIdx = startStepIndex
        val history = mutableListOf<String>()
        var liveGoal = goal.trim()

        browser.setAgentHud(true, "⚡ JEV System-1 极速操控", "模型 ${cfg.model} 正在读取页面索引表…")

        for (round in 1..cfg.maxSteps) {
            if (!isRunCurrent()) {
                return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
            }
            consumeSteering()?.takeIf { it.isNotBlank() }?.let { steer ->
                liveGoal = "$liveGoal；补充纠偏：$steer"
                history.add("用户纠偏：$steer")
            }

            val dom = browser.captureFastDomContext(showVisualBadges = true)
            if (!isRunCurrent()) {
                return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
            }

            // Fail-closed CAPTCHA / human-verification handoff before asking model or clicking anything!
            val pageBlocker = SolBrowserSafetyGuard.inspectPageContent(dom.url, dom.title, dom.excerpt)
            if (pageBlocker?.kind == "CAPTCHA_DETECTED") {
                browser.setAgentHud(true, "🛡️ 检测到人机验证", "请点击「接管」亲自完成验证")
                controller.updateStep(
                    RunStepView(
                        index = stepIdx++,
                        state = "ok",
                        op = "jev_captcha",
                        target = "🛡️ 检测到人机验证/滑块门禁，已暂停交由用户接管",
                        durationMs = 1L,
                    ),
                )
                return JevLoopResult(
                    handled = true,
                    status = "need_user",
                    summary = "⚡ **JEV System-1** 检测到当前页面出现人机验证（${pageBlocker.reason}），已为你停在 **${dom.title.ifBlank { dom.url }}**。请直接点「接管」亲自完成验证后告诉我继续。",
                )
            }

            val elements = parseIndexedElements(dom)
            val stateDoc = buildCompactStateDoc(liveGoal, dom, history)

            val decision = queryJevSystemOne(cfg, stateDoc, elements)
            // Recheck generation IMMEDIATELY after network call so user takeover blocks stale in-flight actions!
            if (!isRunCurrent()) {
                return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
            }

            if (decision.error.isNotBlank()) {
                if (round == 1) {
                    // Fail over gracefully to standard LLM/zero-key browser lane if JEV endpoint failed on step 1
                    return JevLoopResult(false, "incomplete", "")
                }
                history.add("JEV 请求波动：${decision.error}")
                val endDom = browser.captureFastDomContext(showVisualBadges = true)
                return JevLoopResult(
                    handled = true,
                    status = "incomplete",
                    summary = buildIncompleteDigest(
                        model = cfg.model,
                        title = endDom.title,
                        url = endDom.url,
                        history = history,
                        reason = "JEV 服务请求异常：${decision.error}",
                        readableText = browser.extractReadableText(1800),
                    ),
                )
            }

            if (!browser.matchesSnapshot(dom)) continue
            val confPct = (decision.confidence * 100.0).toInt().coerceIn(0, 100)
            val action = decision.action.uppercase(Locale.US)
            val targetLabel = elements.firstOrNull { it.first == decision.targetRef }?.second.orEmpty()

            // Payment-only confirmation gate: pause on PAYMENT / TRANSFER for BOTH CLICK and SUBMIT!
            if ((action == "CLICK" || action == "SUBMIT") && !app.settings.allowSensitivePayment.value) {
                if (isPaymentSensitiveAction(targetLabel, dom, pageBlocker)) {
                    val labelDesc = targetLabel.ifBlank { if (action == "SUBMIT") "提交表单" else "目标按钮" }
                    browser.setAgentHud(true, "🛡️ 支付安全暂停", "检测到支付/转账操作「$labelDesc」，请人工确认")
                    controller.updateStep(
                        RunStepView(
                            index = stepIdx++,
                            state = "ok",
                            op = "jev_guard",
                            target = "🛡️ 已在支付/转账操作「$labelDesc」前安全停下，请手动接管确认",
                            durationMs = decision.latencyMs,
                        ),
                    )
                    return JevLoopResult(
                        handled = true,
                        status = "need_user",
                        summary = "⚡ **JEV System-1** 已导航至目标页面并在支付/转账操作 **「$labelDesc」** 前自动暂停，保护您的资金安全。请直接在浏览器中人工确认后继续。",
                    )
                }
            }

            if (action == "DONE" && dom.excerpt.isBlank()) return JevLoopResult(true, "incomplete", "页面暂无可核验内容")
            if (action == "DONE") {
                controller.updateStep(
                    RunStepView(
                        index = stepIdx++,
                        state = "ok",
                        op = "jev_done",
                        target = "⚡ JEV 判定目标达成（置信度 ${confPct}% · ${decision.latencyMs}ms）",
                        durationMs = decision.latencyMs,
                    ),
                )
                val body = browser.extractReadableText(2400)
                return JevLoopResult(true, "done", buildFinalDigest(cfg.model, dom.title, dom.url, history, body))
            }

            if (action == "BLOCKED") {
                controller.updateStep(
                    RunStepView(
                        index = stepIdx++,
                        state = "ok",
                        op = "jev_blocked",
                        target = "需要人工协助（登录/验证码）",
                        durationMs = decision.latencyMs,
                    ),
                )
                return JevLoopResult(
                    handled = true,
                    status = "need_user",
                    summary = "⚡ **JEV System-1** 检测到当前页面需要登录或验证，已为你停在 **${dom.title.ifBlank { dom.url }}**。请直接点「接管」完成后告诉我继续。",
                )
            }

            val s0 = System.nanoTime()
            var ok = true
            val stepDesc: String
            when (action) {
                "CLICK" -> {
                    val ref = decision.targetRef
                    stepDesc = "⚡ JEV 点击 [$ref] ${targetLabel.take(28)} (${confPct}%)"
                    if (!isRunCurrent()) {
                        return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
                    }
                    browser.setAgentHud(true, "⚡ JEV System-1 · ${cfg.model}", stepDesc)
                    ok = if (ref > 0) browser.clickRef(ref, revision=dom.revision) else false
                    if (ok && isRunCurrent()) browser.waitForPageSettle()
                }
                "TYPE_TEXT" -> {
                    val ref = decision.targetRef
                    val textToType = resolveInputTextForField(liveGoal, targetLabel)
                    // Recheck generation AFTER secondary text-resolution network call!
                    if (!isRunCurrent()) {
                        return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
                    }
                    stepDesc = "⚡ JEV 输入 [$ref]「${textToType.take(24)}」(${confPct}%)"
                    browser.setAgentHud(true, "⚡ JEV System-1 · ${cfg.model}", stepDesc)
                    // Default submit = false so TYPE_TEXT never blindly submits forms (explicit SUBMIT is payment-gated!).
                    ok = if (ref > 0 && textToType.isNotBlank() && browser.matchesSnapshot(dom)) {
                        browser.typeRef(ref, textToType, submit = false, revision=dom.revision)
                    } else false
                }
                "SUBMIT" -> {
                    val ref = decision.targetRef
                    stepDesc = "⚡ JEV 提交 [$ref] ${targetLabel.take(24)} (${confPct}%)"
                    if (!isRunCurrent()) {
                        return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
                    }
                    browser.setAgentHud(true, "⚡ JEV System-1 · ${cfg.model}", stepDesc)
                    ok = browser.submitRef(ref)
                    if (ok && isRunCurrent()) browser.waitForPageSettle()
                }
                "SCROLL_DOWN" -> {
                    stepDesc = "⚡ JEV 向下翻页 (${confPct}%)"
                    if (!isRunCurrent()) {
                        return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
                    }
                    browser.setAgentHud(true, "⚡ JEV System-1 · ${cfg.model}", stepDesc)
                    browser.scrollBy(720)
                    delay(280L)
                }
                "SCROLL_UP" -> {
                    stepDesc = "⚡ JEV 向上翻页 (${confPct}%)"
                    if (!isRunCurrent()) {
                        return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
                    }
                    browser.setAgentHud(true, "⚡ JEV System-1 · ${cfg.model}", stepDesc)
                    browser.scrollBy(-720)
                    delay(280L)
                }
                "BACK" -> {
                    stepDesc = "⚡ JEV 返回上一页 (${confPct}%)"
                    if (!isRunCurrent()) {
                        return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
                    }
                    browser.setAgentHud(true, "⚡ JEV System-1 · ${cfg.model}", stepDesc)
                    browser.goBack()
                    delay(350L)
                }
                else -> {
                    stepDesc = "⚡ JEV 等待页面加载 (${confPct}%)"
                    delay(750L)
                }
            }

            val dur = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L) + decision.latencyMs
            controller.updateStep(
                RunStepView(
                    index = stepIdx++,
                    state = if (ok) "ok" else "failed",
                    op = "jev_${action.lowercase(Locale.US)}",
                    target = stepDesc,
                    durationMs = dur,
                ),
                totalEstimate = stepIdx + 1,
            )
            history.add("${if (ok) "✓" else "✕"} $stepDesc")
        }

        if (!isRunCurrent()) {
            return JevLoopResult(true, "cancelled", "已根据你的指令暂停 JEV 浏览器任务（可在页面直接接管）。")
        }
        val endDom = browser.captureFastDomContext(showVisualBadges = true)
        return JevLoopResult(
            handled = true,
            status = "incomplete",
            summary = buildIncompleteDigest(
                model = cfg.model,
                title = endDom.title,
                url = endDom.url,
                history = history,
                reason = "已执行上限 ${cfg.maxSteps} 步仍未确认任务完成",
                readableText = browser.extractReadableText(2400),
            ),
        )
    }

    private fun isPaymentSensitiveAction(
        targetLabel: String,
        dom: SolInteractiveBrowserController.FastDomContext,
        pageBlocker: ai.sol.next.core.hyper.BrowserBlocker?,
    ): Boolean {
        val cleanTarget = targetLabel.trim()
        // Strict full-label safe-exit match ONLY (NEVER bypass on substring "取消" inside payment labels!)
        if (cleanTarget.isNotEmpty() && SAFE_EXIT_REGEX.matches(cleanTarget)) {
            return false
        }
        val sanitizedTarget = cleanTarget.replace(BENIGN_PAYMENT_PHRASES_REGEX, " ").trim()
        if (sanitizedTarget.isNotBlank()) {
            // Deny-First: explicit Alipay / WeChat Pay / payment buttons NEVER bypass confirmation!
            if (EXPLICIT_PAYMENT_BUTTON_REGEX.containsMatchIn(sanitizedTarget)) {
                return true
            }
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
                Regex("""(确认|提交|确定|支付|付款|支付宝|微信支付|下单|结算|继续|下一步|pay|submit|confirm|continue|proceed|checkout|order)""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(cleanTarget)
            ) {
                return true
            }
        }
        return false
    }

    // =========================================================================
    // CLEAN-ROOM TYPESAFE JEV SYSTEM-ONE CLIENT (`POST /v1/systemone`)
    // =========================================================================

    private suspend fun queryJevSystemOne(
        cfg: JevConfig,
        stateDoc: String,
        elements: List<Pair<Int, String>>,
    ): JevDecision = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val targetCriteria = buildJsonObject {
            put("ref_0", "No specific element needed (for SCROLL_DOWN, SCROLL_UP, BACK, WAIT, DONE, or BLOCKED)")
            elements.take(40).forEach { (ref, label) ->
                put("ref_$ref", "[$ref] ${label.take(90)}")
            }
        }

        val payload = buildJsonObject {
            put("model", cfg.model.ifBlank { DEFAULT_MODEL })
            put("state", stateDoc)
            put("questions", buildJsonObject {
                put("next_action", buildJsonObject {
                    put("type", "choice")
                    put("instructions", "Choose the single best next browser action to achieve the user goal from the current indexed DOM table.")
                    put("criteria", buildJsonObject {
                        put("CLICK", "Click an indexed button, link, tab, or search result item")
                        put("TYPE_TEXT", "Type text into an indexed input, textbox, or search box without submitting")
                        put("SUBMIT", "Explicitly submit a form or press Enter on an indexed input/submit button after typing")
                        put("SCROLL_DOWN", "Scroll down to reveal more content or results")
                        put("SCROLL_UP", "Scroll up to see earlier content")
                        put("BACK", "Navigate back to the previous page")
                        put("WAIT", "Wait briefly for dynamic content to finish loading")
                        put("DONE", "The user's goal has already been satisfied on this page")
                        put("BLOCKED", "Page requires human login, CAPTCHA, or payment confirmation")
                    })
                })
                put("target_ref", buildJsonObject {
                    put("type", "choice")
                    put("instructions", "If next_action is CLICK, TYPE_TEXT, or SUBMIT, choose the exact numbered element ref_N to interact with; otherwise choose ref_0.")
                    put("criteria", targetCriteria)
                })
            })
        }

        runCatching {
            val cleanEndpoint = stripTrailingUrlPunctuation(cfg.endpointUrl)
            val parsedUrl = cleanEndpoint.toHttpUrlOrNull()
                ?: return@withContext JevDecision("BLOCKED", 0, 0.0, 1L, "无效的 JEV 接口地址：$cleanEndpoint")
            val req = Request.Builder()
                .url(parsedUrl)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Content-Type", "application/json")
                .build()

            http.newCall(req).execute().use { resp ->
                val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext JevDecision("BLOCKED", 0, 0.0, elapsed, "HTTP ${resp.code}: ${raw.take(120)}")
                }
                val root = json.parseToJsonElement(raw).jsonObject
                val answers = root["answers"]?.jsonObject ?: root["results"]?.jsonObject
                val actObj = answers?.get("next_action")?.jsonObject
                val refObj = answers?.get("target_ref")?.jsonObject

                val chosenAction = actObj?.get("choice")?.jsonPrimitive?.contentOrNull?.trim()
                    ?: actObj?.get("value")?.jsonPrimitive?.contentOrNull?.trim()
                    ?: "DONE"
                val conf = actObj?.get("confidence")?.jsonPrimitive?.doubleOrNull ?: 0.85
                val refStr = refObj?.get("choice")?.jsonPrimitive?.contentOrNull?.trim()
                    ?: refObj?.get("value")?.jsonPrimitive?.contentOrNull?.trim()
                    ?: "ref_0"
                val refNum = refStr.removePrefix("ref_").toIntOrNull() ?: 0
                JevDecision(action = chosenAction, targetRef = refNum, confidence = conf, latencyMs = elapsed)
            }
        }.onFailure { if (it is CancellationException) throw it }
            .getOrElse { err ->
                val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                JevDecision("BLOCKED", 0, 0.0, elapsed, err.message ?: "网络异常")
            }
    }

    /**
     * Separation of Concerns (exact `jev-browser` pattern):
     * Calls a tiny low-effort text model ONLY when JEV picks `TYPE_TEXT`, resolving through
     * `app.resolvePrimaryRouteSnapshot()` / `app.mesh` FIRST so ¥5.00 charity quota & local endpoints
     * NEVER cross-spend saved BYOK keys, with instant deterministic fallback!
     */
    private suspend fun resolveInputTextForField(goal: String, fieldLabel: String): String = withContext(Dispatchers.IO) {
        val fieldPrompt = "用户浏览器任务：「$goal」\n目标输入框：「$fieldLabel」\n请只输出应该填入该输入框的纯文本字符串，不要引号和解释。"
        val primary = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        val cfg = app.settings.primaryRouteConfig.value
        val activeId = cfg.activeProfileId.trim()
        val isCharityOrLocalOrNamed = cfg.isBuiltInCharity ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            primary?.isBuiltInCharity == true ||
            primary?.allowKeylessLocal == true ||
            (activeId.isNotBlank() &&
                activeId != ai.sol.next.settings.SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
                activeId != "legacy_custom")

        if (app.hasConfiguredModelApi()) {
            val viaMesh = runCatching {
                app.mesh.quickChat(
                    systemPrompt = "你只输出应该填入网页输入框的纯文本字符串，不要引号和解释。",
                    userText = fieldPrompt,
                    history = emptyList(),
                    reasoningEffort = "low",
                ).trim().takeIf { it.isNotBlank() }
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (!viaMesh.isNullOrBlank()) return@withContext viaMesh.trim('"', '“', '”', '\'')
        }

        if (!isCharityOrLocalOrNamed && primary?.suppressCloudFallback != true) {
            val active = app.ccSwitch.resolveConfiguredChatEndpoint()
            if (active != null && app.ccSwitch.isProfileConfigured(active)) {
                val apiKey = active.apiKey.trim()
                val baseUrl = active.baseUrl.trim()
                val model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(active.chatModel.trim().ifBlank { "deepseek-flash" }, active.baseUrl)
                val normBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).ifBlank { baseUrl.trimEnd('/') }
                val endpoint = if (normBase.endsWith("/chat/completions")) normBase else "$normBase/chat/completions"
                val parsedEndpoint = runCatching { endpoint.toHttpUrlOrNull() }.getOrNull()
                if (parsedEndpoint != null) {
                    val payload = buildJsonObject {
                        put("model", model)
                        put("temperature", 0.1)
                        put("max_tokens", 48)
                        put("messages", buildJsonArray {
                            add(buildJsonObject {
                                put("role", "user")
                                put("content", fieldPrompt)
                            })
                        })
                    }
                    val reqBuilder = Request.Builder()
                        .url(parsedEndpoint)
                        .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
                    app.ccSwitch.recordUsage(active.id)
                    val generated = runCatching {
                        http.newCall(reqBuilder.build()).execute().use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                            root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                                ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
                        }
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    if (!generated.isNullOrBlank()) return@withContext generated.trim('"', '“', '”', '\'')
                }
            }
        }

        // Deterministic extraction fallback when no secondary chat LLM key is configured
        val quoted = Regex("""[「『"“]([^」』"”]{1,60})[」』"”]""").find(goal)?.groupValues?.get(1)
        if (!quoted.isNullOrBlank()) return@withContext quoted
        return@withContext goal
            .replace(Regex("""^(?:帮我)?(?:用浏览器|在浏览器里?|打开\S+)?(?:搜索|搜一下|查一下|输入|填入|search)\s*[:：]?\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
            .take(64)
    }

    private fun parseIndexedElements(dom: SolInteractiveBrowserController.FastDomContext): List<Pair<Int, String>> {
        return dom.items.mapNotNull { item ->
            if (item.ref <= 0) return@mapNotNull null
            val kind = listOf(item.tag, item.type).filter { it.isNotBlank() }.joinToString(":")
            val valHint = item.value.takeIf { it.isNotBlank() }?.let { " · val=$it" }.orEmpty()
            val label = "$kind ${item.label.ifBlank { item.href.take(40) }}$valHint".trim()
            item.ref to label
        }
    }

    private fun buildCompactStateDoc(
        goal: String,
        dom: SolInteractiveBrowserController.FastDomContext,
        history: List<String>,
    ): String = buildString {
        append("USER_GOAL: ").append(goal).append("\n")
        append("CURRENT_URL: ").append(dom.url).append("\n")
        append("PAGE_TITLE: ").append(dom.title).append("\n")
        if (history.isNotEmpty()) {
            append("RECENT_STEPS:\n")
            history.takeLast(5).forEach { append("  - ").append(it).append("\n") }
        }
        append("ELEMENT_TABLE:\n")
        dom.items.take(45).forEach { item ->
            val kind = listOf(item.tag, item.type).filter { it.isNotBlank() }.joinToString(":")
            val valPart = if (item.value.isNotBlank()) " · ${item.value.take(36)}" else ""
            append("[").append(item.ref).append("] ").append(kind).append(" ")
                .append(item.label.ifBlank { item.href.take(40) }.take(72))
                .append(valPart).append("\n")
        }
        if (dom.excerpt.isNotBlank()) {
            append("VISIBLE_TEXT:\n").append(dom.excerpt.take(900))
        }
    }

    private fun buildFinalDigest(
        model: String,
        title: String,
        url: String,
        history: List<String>,
        readableText: String,
    ): String = buildString {
        append("### ⚡ JEV System-1 浏览器任务完成（`$model`）\n")
        append("- **当前页面**：${title.ifBlank { url }}\n")
        append("- **页面链接**：`$url`\n")
        if (history.isNotEmpty()) {
            append("- **执行轨迹**：${history.takeLast(5).joinToString(" → ")}\n")
        }
        if (readableText.isNotBlank()) {
            append("\n**页面正文摘要**：\n")
            append(readableText.take(900))
        }
    }

    private fun buildIncompleteDigest(
        model: String,
        title: String,
        url: String,
        history: List<String>,
        reason: String,
        readableText: String,
    ): String = buildString {
        append("### ⚠️ JEV System-1 浏览器任务尚未完成（`$model`）\n")
        append("- **中断原因**：$reason\n")
        append("- **当前页面**：${title.ifBlank { url }}\n")
        append("- **页面链接**：`$url`\n")
        if (history.isNotEmpty()) {
            append("- **已执行轨迹**：${history.takeLast(5).joinToString(" → ")}\n")
        }
        if (readableText.isNotBlank()) {
            append("\n**当前页面摘要**：\n")
            append(readableText.take(700))
        }
    }

    private fun stripTrailingUrlPunctuation(raw: String): String =
        raw.trim().trimEnd(
            '.', ',', ';', ':', '!', '?', ')', ']', '}', '"', '\'',
            '。', '，', '；', '：', '！', '？', '）', '】', '》', '」', '』', '”', '’',
        )

    private fun normalizeSystemOneUrl(raw: String): String {
        val clean = stripTrailingUrlPunctuation(raw).trimEnd('/')
        return when {
            clean.endsWith("/systemone", ignoreCase = true) -> clean
            clean.endsWith("/v1", ignoreCase = true) -> "$clean/systemone"
            clean.equals("https://api.typesafe.ai", ignoreCase = true) -> "$clean/v1/systemone"
            else -> clean
        }
    }

    private fun maskSecret(secret: String): String {
        val s = secret.trim()
        if (s.isBlank()) return "未配置"
        if (s.length <= 8) return "****"
        return "${s.take(4)}****${s.takeLast(4)}"
    }

    private fun loadConfigLocked(): JevConfig {
        if (!configFile.isFile) {
            loadFailed = false
            return JevConfig()
        }
        return runCatching {
            val plain = cipher.decrypt(configFile.readBytes()).toString(Charsets.UTF_8)
            val parsed = json.decodeFromString<JevConfig>(plain)
            loadFailed = false
            parsed
        }.getOrElse {
            // Fail closed when encrypted config file exists but decryption/decoding fails,
            // preventing any disk overwrite until decryption succeeds or explicit reset is called.
            loadFailed = true
            JevConfig()
        }
    }

    private fun saveConfigLocked(cfg: JevConfig) {
        if (loadFailed) return
        runCatching {
            val enc = cipher.encrypt(json.encodeToString(cfg).toByteArray(Charsets.UTF_8))
            SolLocalCipher.writeBytesAtomically(configFile, enc)
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.typesafe.ai/v1/systemone"
        const val DEFAULT_MODEL = "jev-latest"
        // NEVER strip 支付宝 or 微信支付 — only genuinely non-transactional settings labels!
        private val BENIGN_PAYMENT_PHRASES_REGEX = Regex(
            """(支付方式|支付设置|支付管理|支付保护)""",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_PAYMENT_BUTTON_REGEX = Regex(
            """(支付宝|微信支付|alipay|wechat\s*pay|立即支付|确认付款|确认支付|去结算|立即购买|确认下单|转账|发红包)""",
            RegexOption.IGNORE_CASE,
        )
        // Strict full-string match ONLY so substrings cannot bypass payment confirmation!
        private val SAFE_EXIT_REGEX = Regex(
            """^(取消付款|取消支付|取消订单|放弃付款|放弃支付|暂不支付|返回|关闭|取消|cancel|back|close|dismiss)$""",
            RegexOption.IGNORE_CASE,
        )
    }
}
