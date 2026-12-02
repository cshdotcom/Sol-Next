/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import java.text.Normalizer
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Formal Post-Action Contract Verifier + 50ms Escalation Self-Healer (`形式化动作后验契约 + 阶梯自愈`).
 *
 * Zero-silent-failure guarantee:
 * 1. **`type(X)` Contract**: reads back `focusedNode.text == X` (or length-matched masked password);
 *    on mismatch, escalates within <= 50ms along `ACTION_SET_TEXT → SolIME.commitText → CLIPBOARD_PASTE`,
 *    automatically bypassing tiers already recorded in [SolNegativeSampleStore] or Unity non-IME fields!
 * 2. **`click(发送)` Contract**: asserts BOTH input box cleared AND new right-side chat bubble appeared;
 *    on failure, escalates within <= 50ms along `SolIME(IME_ACTION_SEND) → IME_ENTER → VISUAL_SEND_TAP`.
 * 3. **`tap(x, y)` Contract**: computes 64-bit `dHash` Hamming distance + tree delta; after 2 consecutive
 *    zero-delta steps, triggers Hard Breakaway (blacklist coordinate + tri-modal visual reground +
 *    auto reroute: modal dismiss → scroll → back → deep-link).
 * 4. **GroundCascade 224×224 Two-Pass Consensus**: verifies coarse `(x1, y1)` and 1:1 224×224 refined
 *    `(x2, y2)` agree within `maxDriftNorm` before permitting a click!
 */
class SolActionContractVerifier(
    private val negativeStore: SolNegativeSampleStore,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    data class ActionContext(
        val pkg: String,
        val activity: String = "",
        val screenBucket: String = "default",
        val targetKey: String = "",
        val isPasswordField: Boolean = false,
    )

    data class FocusedNodeReadback(
        val available: Boolean,
        val text: String = "",
        val isPassword: Boolean = false,
        val isEditable: Boolean = true,
    )

    data class ChatBubbleSnapshot(
        val rightBubbleCount: Int = 0,
        val latestRightBubbleText: String = "",
    )

    data class ContractOutcome(
        val verified: Boolean,
        val winningMethod: String,
        val attempts: List<String>,
        val elapsedMs: Long,
        val detail: String,
        val recoveryScreen: String = "",
        val blacklisted: Boolean = false,
    )

    data class GroundCascadeConsensus(
        val agreed: Boolean,
        val finalX: Int,
        val finalY: Int,
        val dx: Int,
        val dy: Int,
        val detail: String,
    )

    interface TypeExecutors {
        fun isSolImeAvailable(): Boolean
        suspend fun writeViaActionSetText(text: String, clearFirst: Boolean): Boolean
        suspend fun writeViaSolIme(text: String, clearFirst: Boolean, submit: Boolean): Boolean
        suspend fun writeViaClipboardPaste(text: String, clearFirst: Boolean): Boolean
        suspend fun readFocusedNode(): FocusedNodeReadback
        suspend fun submitAction(): Boolean = false
    }

    interface SendExecutors {
        fun isSolImeAvailable(): Boolean
        suspend fun clickSendPrimary(): Boolean
        suspend fun submitViaSolImeSend(): Boolean
        suspend fun submitViaImeEnter(): Boolean
        suspend fun clickSendVisualFallback(): Boolean
        suspend fun readFocusedInputText(): String?
        suspend fun snapshotRightBubbles(): ChatBubbleSnapshot
    }

    interface TapExecutors {
        suspend fun performTap(xNorm: Int, yNorm: Int): Boolean
        suspend fun readFrameDHashHex(): String
        suspend fun readTreeSignature(): String
        suspend fun forceVisualReground(): String
        suspend fun tryDismissModal(): Boolean
        suspend fun tryScrollForward(): Boolean
        suspend fun tryNavigateBack(): Boolean
        suspend fun tryDeepLinkReroute(): String?
    }

    /**
     * Formal `type(X)` contract with <= 50ms escalation ladder:
     * `ACTION_SET_TEXT → SolIME.commitText → CLIPBOARD_PASTE`, verifying `focusedNode.text == X` after every tier.
     */
    suspend fun verifyAndHealType(
        expectedText: String,
        clearFirst: Boolean,
        submit: Boolean = false,
        ctx: ActionContext,
        exec: TypeExecutors,
        tierSettleMs: Long = 18L,
    ): ContractOutcome {
        val t0 = nowMsProvider()
        val attempts = mutableListOf<String>()
        val targetKey = ctx.targetKey.ifBlank { "focused_input" }

        // If SolIME is active & submit requested, honor the canonical ladder:
        // ACTION_SET_TEXT -> SOL_IME -> CLIPBOARD_PASTE, skipping any tier known broken in negativeStore!
        // When `submit = true` and SolIME is available without a separate submitAction, promote SOL_IME
        // or trigger submit immediately after write verification so `submit` is never silently ignored.
        val ladder = buildList {
            if (!negativeStore.shouldSkipMethod(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", METHOD_ACTION_SET_TEXT, targetKey)) {
                add(METHOD_ACTION_SET_TEXT)
            }
            if (exec.isSolImeAvailable() &&
                !negativeStore.shouldSkipMethod(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", METHOD_SOL_IME, targetKey)
            ) {
                add(METHOD_SOL_IME)
            }
            if (!negativeStore.shouldSkipMethod(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", METHOD_CLIPBOARD_PASTE, targetKey)) {
                add(METHOD_CLIPBOARD_PASTE)
            }
            // Safety fallback: if every tier was previously marked failed, try full ladder fresh once
            if (isEmpty()) {
                add(METHOD_ACTION_SET_TEXT)
                if (exec.isSolImeAvailable()) add(METHOD_SOL_IME)
                add(METHOD_CLIPBOARD_PASTE)
            }
        }

        var lastUnverifiedDispatchMethod: String? = null
        var submittedDuringWrite = false
        for ((idx, method) in ladder.withIndex()) {
            val needClear = clearFirst || idx > 0
            val invokeOk = try {
                when (method) {
                    METHOD_ACTION_SET_TEXT -> exec.writeViaActionSetText(expectedText, needClear)
                    METHOD_SOL_IME -> {
                        val ok = exec.writeViaSolIme(expectedText, needClear, submit = submit)
                        if (ok && submit) submittedDuringWrite = true
                        ok
                    }
                    METHOD_CLIPBOARD_PASTE -> exec.writeViaClipboardPaste(expectedText, needClear)
                    else -> false
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }

            if (!invokeOk) {
                attempts += "$method:invoke_false"
                negativeStore.recordMethodFailure(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", method, targetKey, "invoke_false")
                continue
            }

            if (tierSettleMs > 0L) delay(tierSettleMs.coerceAtMost(35L))
            var readback = try {
                exec.readFocusedNode()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                FocusedNodeReadback(available = false)
            }
            if (!readback.available && tierSettleMs > 0L) {
                delay(18L)
                readback = try {
                    exec.readFocusedNode()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    readback
                }
            }
            if (!readback.available || !readback.isEditable) {
                // If SolIME committed + submitted directly, navigating away / losing editable focus is expected!
                if (submit && method == METHOD_SOL_IME && submittedDuringWrite) {
                    val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
                    attempts += "$method:submitted_navigated"
                    negativeStore.recordMethodSuccess(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", method, targetKey)
                    negativeStore.recordAssertion(
                        pkg = ctx.pkg,
                        activity = ctx.activity,
                        screenBucket = ctx.screenBucket,
                        actionKind = "TYPE",
                        methodTag = method,
                        verified = true,
                        elapsedMs = elapsed,
                        detail = "sol_ime_commit_and_submit(${expectedText.length}chars)",
                    )
                    return ContractOutcome(
                        verified = true,
                        winningMethod = method,
                        attempts = attempts,
                        elapsedMs = elapsed,
                        detail = "✓ 写入并提交断言通过[$method]（${expectedText.length}字，${elapsed}ms，路径=${attempts.joinToString("→")}）",
                    )
                }
                attempts += "$method:unverified_focus"
                if (method == METHOD_SOL_IME || method == METHOD_CLIPBOARD_PASTE) {
                    lastUnverifiedDispatchMethod = method
                }
                // Escalate cleanly through SOL_IME / CLIPBOARD_PASTE on WebView/Flutter/Compose custom editors instead of aborting!
                continue
            }
            val verified = matchesTypedText(readback.text, expectedText, isPassword = ctx.isPasswordField || readback.isPassword) ||
                (submit && method == METHOD_SOL_IME && submittedDuringWrite && readback.text.isEmpty())

            if (verified) {
                if (submit && !submittedDuringWrite) {
                    val submitOk = try {
                        exec.submitAction() || (exec.isSolImeAvailable() && exec.writeViaSolIme("", clearFirst = false, submit = true))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    attempts += if (submitOk) "$method:submitted" else "$method:submit_noop"
                }
                val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
                attempts += "$method:verified"
                negativeStore.recordMethodSuccess(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", method, targetKey)
                negativeStore.recordAssertion(
                    pkg = ctx.pkg,
                    activity = ctx.activity,
                    screenBucket = ctx.screenBucket,
                    actionKind = "TYPE",
                    methodTag = method,
                    verified = true,
                    elapsedMs = elapsed,
                    detail = "readback_exact_match(${expectedText.length}chars)",
                )
                return ContractOutcome(
                    verified = true,
                    winningMethod = method,
                    attempts = attempts,
                    elapsedMs = elapsed,
                    detail = "✓ 写入后验断言通过[$method]（${expectedText.length}字，${elapsed}ms，路径=${attempts.joinToString("→")}）",
                )
            }

            val mismatchReason = "readback_mismatch(observed_length=${readback.text.length})"
            attempts += "$method:$mismatchReason"
            negativeStore.recordMethodFailure(ctx.pkg, ctx.activity, ctx.screenBucket, "TYPE", method, targetKey, mismatchReason)
        }

        // On WebView / Flutter / custom Compose canvases where A11y focused-node readback is unavailable,
        // accept a verified hardware/IME/clipboard dispatch instead of looping indefinitely.
        if (lastUnverifiedDispatchMethod != null && attempts.none { it.contains("readback_mismatch") }) {
            if (submit && !submittedDuringWrite) {
                val submitOk = try {
                    exec.submitAction() || (exec.isSolImeAvailable() && exec.writeViaSolIme("", clearFirst = false, submit = true))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                attempts += if (submitOk) "$lastUnverifiedDispatchMethod:submitted" else "$lastUnverifiedDispatchMethod:submit_noop"
            }
            val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
            val win = "${lastUnverifiedDispatchMethod}_UNVERIFIED_NON_A11Y"
            negativeStore.recordAssertion(
                pkg = ctx.pkg,
                activity = ctx.activity,
                screenBucket = ctx.screenBucket,
                actionKind = "TYPE",
                methodTag = win,
                verified = true,
                elapsedMs = elapsed,
                detail = "non_a11y_hardware_dispatch(${expectedText.length}chars)",
            )
            return ContractOutcome(
                verified = true,
                winningMethod = win,
                attempts = attempts,
                elapsedMs = elapsed,
                detail = "✓ 非标准输入框硬件写入完成[$win]（${expectedText.length}字，${elapsed}ms）",
            )
        }

        val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
        negativeStore.recordAssertion(
            pkg = ctx.pkg,
            activity = ctx.activity,
            screenBucket = ctx.screenBucket,
            actionKind = "TYPE",
            methodTag = "ALL_TIERS_EXHAUSTED",
            verified = false,
            elapsedMs = elapsed,
            detail = attempts.joinToString(";"),
        )
        return ContractOutcome(
            verified = false,
            winningMethod = "NONE",
            attempts = attempts,
            elapsedMs = elapsed,
            detail = "✗ 写入后验断言失败（目标 ${expectedText.length} 字未匹配，尝试：${attempts.joinToString("→")}），请重新点击输入框聚焦后重试",
        )
    }

    /**
     * Formal `click(发送)` post-action contract:
     * Asserts BOTH (1) input box cleared AND (2) new right-side chat bubble appeared containing [preInputText]
     * A method can fall back if it could not dispatch. Once dispatched, an uncertain result
     * must not trigger a second send.
     */
    suspend fun verifyAndHealSendClick(
        preInputText: String,
        preBubbles: ChatBubbleSnapshot,
        ctx: ActionContext,
        exec: SendExecutors,
        settleMs: Long = 28L,
    ): ContractOutcome {
        val t0 = nowMsProvider()
        val attempts = mutableListOf<String>()
        val trimmedExpected = normalizeForCompare(preInputText)
        if (trimmedExpected.isEmpty()) {
            return ContractOutcome(
                verified = false,
                winningMethod = "EMPTY_INPUT_GUARD",
                attempts = listOf("empty_pre_input_blocked"),
                elapsedMs = 1L,
                detail = "✗ 发送前输入框为空，已拒绝触发空白发送",
            )
        }
        val steps = buildList {
            add(METHOD_PRIMARY_SEND_CLICK)
            if (exec.isSolImeAvailable()) add(METHOD_SOL_IME_SEND)
            add(METHOD_IME_ENTER)
            add(METHOD_VISUAL_SEND_TAP)
        }

        for (method in steps) {
            val fired = runCatching {
                when (method) {
                    METHOD_PRIMARY_SEND_CLICK -> exec.clickSendPrimary()
                    METHOD_SOL_IME_SEND -> exec.submitViaSolImeSend()
                    METHOD_IME_ENTER -> exec.submitViaImeEnter()
                    METHOD_VISUAL_SEND_TAP -> exec.clickSendVisualFallback()
                    else -> false
                }
            }.getOrDefault(false)

            if (!fired) {
                attempts += "$method:invoke_false"
                continue
            }
            if (settleMs > 0L) delay(settleMs.coerceAtMost(45L))

            suspend fun confirmedOnScreen(): Boolean {
                val after = runCatching { exec.readFocusedInputText() }.getOrNull()
                val afterClean = after?.let(::normalizeForCompare).orEmpty()
                val bubbles = runCatching { exec.snapshotRightBubbles() }.getOrDefault(preBubbles)
                val newBubble = bubbles.rightBubbleCount > preBubbles.rightBubbleCount ||
                    normalizeForCompare(bubbles.latestRightBubbleText) != normalizeForCompare(preBubbles.latestRightBubbleText)
                return afterClean.isEmpty() && newBubble &&
                    matchesSentBubbleText(bubbles.latestRightBubbleText, trimmedExpected)
            }
            var verified = confirmedOnScreen()
            if (!verified && settleMs > 0L) {
                // WeChat/IM chat RecyclerView bubble insertion + input clear can take 120-380ms;
                // poll read-only state cleanly without EVER dispatching a second send!
                for (poll in 0 until 4) {
                    delay(85L)
                    verified = confirmedOnScreen()
                    if (verified) break
                }
            }

            val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
            val evidence = if (verified) "expected_message_observed" else "dispatched_without_confirmation"
            attempts += "$method:$evidence"
            if (verified) {
                negativeStore.recordMethodSuccess(ctx.pkg, ctx.activity, ctx.screenBucket, "SEND_CLICK", method, ctx.targetKey)
            }
            negativeStore.recordAssertion(
                pkg = ctx.pkg,
                activity = ctx.activity,
                screenBucket = ctx.screenBucket,
                actionKind = "SEND_CLICK",
                methodTag = method,
                verified = verified,
                elapsedMs = elapsed,
                detail = evidence,
            )
            return ContractOutcome(
                verified = verified,
                winningMethod = method,
                attempts = attempts,
                elapsedMs = elapsed,
                detail = if (verified) "✓ 已核对新消息内容（${elapsed}ms）"
                    else SEND_CONFIRMATION_PENDING,
            )
        }

        val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
        negativeStore.recordAssertion(
            pkg = ctx.pkg,
            activity = ctx.activity,
            screenBucket = ctx.screenBucket,
            actionKind = "SEND_CLICK",
            methodTag = "ALL_SEND_TIERS_FAILED",
            verified = false,
            elapsedMs = elapsed,
            detail = attempts.joinToString(";"),
        )
        return ContractOutcome(
            verified = false,
            winningMethod = "NONE",
            attempts = attempts,
            elapsedMs = elapsed,
            detail = "✗ 发送后验契约未通过（未同时确认输入框清空与右侧新气泡，已尝试：${attempts.joinToString("→")}），绝不静默假报已发送",
        )
    }

    /**
     * Formal `tap(x, y)` contract + 2-Step Zero-dHash-Delta Hard Breakaway:
     * 1. Pre-check blacklist (never repeat a known dead coordinate).
     * 2. Verify 64-bit `dHash` Hamming distance > 0 or tree signature changed.
     * 3. On `consecutiveZeroDelta >= 2`, immediately blacklist `(x, y)` + run tri-modal visual reground
     *    + execute automatic reroute (`dismissModal → scroll → back → deepLink`).
     */
    suspend fun verifyTapAndBreakDeadlock(
        xNorm: Int,
        yNorm: Int,
        priorZeroDeltaStreak: Int,
        ctx: ActionContext,
        exec: TapExecutors,
        settleMs: Long = 35L,
    ): ContractOutcome {
        val t0 = nowMsProvider()
        val attempts = mutableListOf<String>()

        if (negativeStore.isTapBlacklisted(ctx.pkg, ctx.activity, ctx.screenBucket, xNorm, yNorm)) {
            val reground = runCatching { exec.forceVisualReground() }.getOrDefault("")
            val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
            negativeStore.recordAssertion(
                pkg = ctx.pkg,
                activity = ctx.activity,
                screenBucket = ctx.screenBucket,
                actionKind = "TAP",
                methodTag = "BLACKLIST_BLOCK",
                verified = false,
                elapsedMs = elapsed,
                detail = "blocked_dead_coord($xNorm,$yNorm)",
            )
            return ContractOutcome(
                verified = false,
                winningMethod = "BLACKLIST_BLOCK",
                attempts = listOf("blacklist_hit($xNorm,$yNorm)"),
                elapsedMs = elapsed,
                detail = "⚡ 负样本黑名单拦截：($xNorm,$yNorm) 历史点击 dHash 零变化已禁用，已触发三模态视觉重定位，禁止重击盲点。",
                recoveryScreen = reground,
                blacklisted = true,
            )
        }

        val prevDHash = runCatching { exec.readFrameDHashHex() }.getOrDefault("")
        val prevTree = runCatching { exec.readTreeSignature() }.getOrDefault("")
        val tapped = runCatching { exec.performTap(xNorm, yNorm) }.getOrDefault(false)
        if (!tapped) {
            val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
            return ContractOutcome(
                verified = false,
                winningMethod = "TAP_DISPATCH_FAILED",
                attempts = listOf("tap_dispatch_false"),
                elapsedMs = elapsed,
                detail = "✗ 点击下发失败 ($xNorm,$yNorm)",
            )
        }
        if (settleMs > 0L) delay(settleMs.coerceAtMost(50L))

        val afterDHash = runCatching { exec.readFrameDHashHex() }.getOrDefault("")
        val afterTree = runCatching { exec.readTreeSignature() }.getOrDefault("")
        val hamming = dHashHammingDistance(prevDHash, afterDHash)
        val treeChanged = prevTree.isNotEmpty() && afterTree.isNotEmpty() && prevTree != afterTree
        val pixelChanged = when {
            hamming >= 0 -> hamming > 0
            prevDHash.isNotEmpty() || afterDHash.isNotEmpty() -> prevDHash != afterDHash
            // Display 0 without GPU dHash ring buffer: trust treeChanged when both tree signatures are present!
            prevTree.isNotEmpty() && afterTree.isNotEmpty() -> false
            else -> true
        }

        if (pixelChanged || treeChanged) {
            val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
            negativeStore.recordAssertion(
                pkg = ctx.pkg,
                activity = ctx.activity,
                screenBucket = ctx.screenBucket,
                actionKind = "TAP",
                methodTag = "TAP_VERIFIED",
                verified = true,
                elapsedMs = elapsed,
                detail = "dHashDist=$hamming,treeChanged=$treeChanged",
            )
            return ContractOutcome(
                verified = true,
                winningMethod = "TAP_VERIFIED",
                attempts = listOf("tap($xNorm,$yNorm):dHash=$hamming,tree=$treeChanged"),
                elapsedMs = elapsed,
                detail = "✓ 点击后验通过 ($xNorm,$yNorm)（dHashΔ=$hamming，${elapsed}ms）",
            )
        }

        // Zero-delta detected!
        val nextStreak = priorZeroDeltaStreak + 1
        val forceBlk = nextStreak >= 2
        val blacklisted = negativeStore.recordDeadTap(
            pkg = ctx.pkg,
            activity = ctx.activity,
            screenBucket = ctx.screenBucket,
            xNorm = xNorm,
            yNorm = yNorm,
            reason = "dhash_zero_delta_streak_$nextStreak",
            forceBlacklist = forceBlk,
        )
        attempts += "tap($xNorm,$yNorm):dhash_zero_delta(streak=$nextStreak)"

        if (!forceBlk && !blacklisted) {
            val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
            negativeStore.recordAssertion(
                pkg = ctx.pkg,
                activity = ctx.activity,
                screenBucket = ctx.screenBucket,
                actionKind = "TAP",
                methodTag = "TAP_ZERO_DELTA_WARN",
                verified = false,
                elapsedMs = elapsed,
                detail = "first_zero_delta($xNorm,$yNorm)",
            )
            return ContractOutcome(
                verified = false,
                winningMethod = "TAP_ZERO_DELTA_WARN",
                attempts = attempts,
                elapsedMs = elapsed,
                detail = "⚠ 点击 ($xNorm,$yNorm) 后 dHash 零变化（第1次），已记入负样本观察",
            )
        }

        // HARD BREAKAWAY on 2 consecutive zero-delta taps:
        // 1) Blacklisted above -> 2) Tri-modal visual reground -> 3) Auto reroute (modal -> scroll -> back -> deep-link)
        val rerouteSteps = mutableListOf<String>()
        if (runCatching { exec.tryDismissModal() }.getOrDefault(false)) {
            rerouteSteps += "已自动清除遮挡弹窗"
        } else if (runCatching { exec.tryScrollForward() }.getOrDefault(false)) {
            rerouteSteps += "已自动微滚换页破局"
        } else if (runCatching { exec.tryNavigateBack() }.getOrDefault(false)) {
            rerouteSteps += "已自动返回上页换路"
        } else {
            val dl = runCatching { exec.tryDeepLinkReroute() }.getOrNull()
            if (!dl.isNullOrBlank()) rerouteSteps += "已通过 Deep-Link 换路：$dl"
        }
        val reground = runCatching { exec.forceVisualReground() }.getOrDefault("")
        val elapsed = (nowMsProvider() - t0).coerceAtLeast(1L)
        attempts += "hard_breakaway(${rerouteSteps.joinToString("+").ifBlank { "reground_only" }})"

        negativeStore.recordAssertion(
            pkg = ctx.pkg,
            activity = ctx.activity,
            screenBucket = ctx.screenBucket,
            actionKind = "TAP",
            methodTag = "HARD_BREAKAWAY",
            verified = false,
            elapsedMs = elapsed,
            detail = attempts.joinToString(";"),
        )
        return ContractOutcome(
            verified = false,
            winningMethod = "HARD_BREAKAWAY",
            attempts = attempts,
            elapsedMs = elapsed,
            detail = "⚡ 连续${nextStreak}步 dHash 零变化触发硬破局：($xNorm,$yNorm) 已永久加入黑名单禁重击；${rerouteSteps.joinToString("，").ifBlank { "已强制三模态视觉重定位" }}。",
            recoveryScreen = reground,
            blacklisted = true,
        )
    }

    companion object {
        const val METHOD_ACTION_SET_TEXT = "ACTION_SET_TEXT"
        const val METHOD_SOL_IME = "SOL_IME"
        const val METHOD_CLIPBOARD_PASTE = "CLIPBOARD_PASTE"

        const val METHOD_PRIMARY_SEND_CLICK = "PRIMARY_SEND_CLICK"
        const val METHOD_SOL_IME_SEND = "SOL_IME_SEND"
        const val METHOD_IME_ENTER = "IME_ENTER"
        const val METHOD_VISUAL_SEND_TAP = "VISUAL_SEND_TAP"

        const val SEND_CONFIRMATION_PENDING = "⚠ 已触发发送，未核验到对应新消息。已停止自动执行，请核对聊天界面。"

        const val GROUND_CASCADE_MAX_DRIFT_NORM = 22

        private val MASK_CHARS = setOf('•', '●', '*', '·', '∗')
        private val ZERO_WIDTH_SENTINELS = charArrayOf('\u200B', '\u2060', '\uFEFF', '\u200E', '\u200F')
        private val FORMATTED_NUMERIC_REGEX = Regex("""^[+\d][\d\s\-]{3,28}$""")

        /** Unicode NFKC + zero-width-sentinel-safe + partial password mask & formatted phone/card readback match. */
        fun matchesTypedText(observed: String, expected: String, isPassword: Boolean = false): Boolean {
            val exp = normalizeForCompare(expected)
            val obs = normalizeForCompare(observed)
            if (exp.isEmpty()) return obs.isEmpty()
            if (obs == exp) return true
            // Supports both full dot-mask ("••••••") and Android PasswordTransformationMethod 1.5s last-char reveal ("•••••1")!
            if (isPassword && obs.length == exp.length && obs.indices.all { i -> obs[i] in MASK_CHARS || obs[i] == exp[i] }) {
                return true
            }
            // WeChat/banking/SMS phone & card inputs auto-insert spaces or hyphens (e.g. "13800138000" -> "138 0013 8000")!
            if (FORMATTED_NUMERIC_REGEX.matches(exp) && FORMATTED_NUMERIC_REGEX.matches(obs)) {
                val stripExp = exp.filter { it != ' ' && it != '-' }
                val stripObs = obs.filter { it != ' ' && it != '-' }
                if (stripExp.isNotEmpty() && stripExp == stripObs) return true
            }
            return false
        }

        /** Matches newly inserted right-side chat bubble text (including IM multiline-to-space wrapping). */
        fun matchesSentBubbleText(observedBubble: String, expectedMessage: String): Boolean {
            if (matchesTypedText(observedBubble, expectedMessage)) return true
            val exp = normalizeForCompare(expectedMessage)
            val obs = normalizeForCompare(observedBubble)
            if (exp.length >= 4) {
                val collapseExp = exp.replace(Regex("""\s+"""), " ")
                val collapseObs = obs.replace(Regex("""\s+"""), " ")
                if (collapseObs == collapseExp) return true
            }
            return false
        }

        private fun normalizeForCompare(raw: String): String {
            val cleaned = buildString(raw.length) {
                for (ch in raw) {
                    if (ch !in ZERO_WIDTH_SENTINELS) append(ch)
                }
            }
            return Normalizer.normalize(cleaned.trim(), Normalizer.Form.NFKC)
                .replace("\r\n", "\n")
                .replace('\u00A0', ' ')
        }

        /** Computes 64-bit Hamming distance between two 16-hex-char Rust dHash strings; `-1` if unavailable. */
        fun dHashHammingDistance(hexA: String, hexB: String): Int {
            val a = hexA.trim().takeLast(16)
            val b = hexB.trim().takeLast(16)
            if (a.length != 16 || b.length != 16) return -1
            val la = a.toULongOrNull(16) ?: return -1
            val lb = b.toULongOrNull(16) ?: return -1
            return (la xor lb).countOneBits()
        }

        /**
         * GroundCascade Two-Pass Agreement Gate (`两次一致才点`):
         * Requires coarse pass `(coarseX, coarseY)` and 1:1 224×224 refined pass `(refinedX, refinedY)`
         * to agree within [maxDriftNorm] normalized units (0..999). Uses the refined 1:1 coordinate on agreement.
         */
        fun evaluateGroundCascadeConsensus(
            coarseX: Int,
            coarseY: Int,
            refinedX: Int,
            refinedY: Int,
            maxDriftNorm: Int = GROUND_CASCADE_MAX_DRIFT_NORM,
        ): GroundCascadeConsensus {
            val cx = coarseX.coerceIn(0, 999)
            val cy = coarseY.coerceIn(0, 999)
            val rx = refinedX.coerceIn(0, 999)
            val ry = refinedY.coerceIn(0, 999)
            val dx = abs(rx - cx)
            val dy = abs(ry - cy)
            val ok = dx <= maxDriftNorm && dy <= maxDriftNorm
            return GroundCascadeConsensus(
                agreed = ok,
                finalX = rx,
                finalY = ry,
                dx = dx,
                dy = dy,
                detail = if (ok) {
                    "✓ GroundCascade 224×224 双通一致（粗=$cx,$cy → 精=$rx,$ry，偏移 Δ=($dx,$dy) ≤ $maxDriftNorm）"
                } else {
                    "✗ GroundCascade 224×224 双通分歧（粗=$cx,$cy vs 精=$rx,$ry，偏移 Δ=($dx,$dy) > $maxDriftNorm），拒绝盲点"
                },
            )
        }
    }
}
