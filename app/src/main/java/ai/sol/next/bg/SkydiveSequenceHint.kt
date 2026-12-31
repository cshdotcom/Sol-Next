// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.core.agent.SolSensitiveGuard
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Optional argument completion for an explicitly ordered, counted user request.
 * Only the original user goal supplies the order and limit. UI text is evidence only.
 * No input, state mutation, inferred macros, or implicit continuation. */
internal object SkydiveSequenceHint {
    private val ordered = Regex(
        """(?:请)?(?:在(?:手机)?虚拟屏(?:上)?)?(?:(?:打开|进入) *[\p{L}\p{N} ._-]{1,48}[，,。] *)?""" +
            """(?:依次|按顺序|按以下顺序)(?:点击|点按|单击|点) *(.+?)[，,；; ]+""" +
            """(?:重复|循环)(?:此顺序|这个顺序|该顺序|上述顺序|此操作|点击)?[，, ]*(?:直到|直至|到) *(.+)"""
    )
    private val orderedEnglish = Regex(
        """(?:please )?(?:tap|click) (.+?) in order[,; ]+(?:and )?repeat(?: this order)? until (.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val label = Regex("""[\p{L}\p{N}][\p{L}\p{N} _.-]{0,63}""")
    private val progress = Regex("""([\p{L} _:：]*)([0-9]{1,18})([\p{L} ]*)""")
    private val separator = Regex("""[、,，→]|->""")
    private val stopOnError = Regex(
        """(?:(?:出现|发生|有|如有|遇到|遇)(?:错误|失败|异常|错)(?:就|时)?(?:立即|马上)?停止|零错误|stop on error)""",
        RegexOption.IGNORE_CASE,
    )
    private val verify = Regex("""每步(?:确认|检查|核实|验证)(?:结果|数字|数量|计数|进度)(?:递增|增加一|加一|\+1)""")
    private val errorName = Regex("""^(?:错误|失误|异常|失败|errors?\b|failures?\b)""", RegexOption.IGNORE_CASE)
    private val zeroErrors = Regex(
        """(?:(?:错误|失误|异常|失败)(?:次数|数)?|(?:errors?|failures?)(?: count)?) *[:：]? *0+(?: *次)?""",
        RegexOption.IGNORE_CASE,
    )
    private val unsafe = Regex(
        """取消|停止|暂停|不要|别点|禁止|跳过|随机|任选|或|登录|注册|允许|同意|授权|分享|送出|转发|赠送|安装|移除|重置|清除|领券|兑换|点赞|关注|投票|订阅|拒绝|""" +
            """\b(?:cancel|stop|pause|skip|random|either|or|not|allow|agree|authorize|accept|login|sign in|register|share|install|reset|vote|like|subscribe)\b""",
        RegexOption.IGNORE_CASE,
    )
    internal fun unsafeText(text: String) = unsafe.containsMatchIn(text)
    private val slot = Regex("""[a-zA-Z0-9_.-]{1,48}""")
    private val packageName = Regex("""[a-zA-Z][a-zA-Z0-9_.]*""")
    private val strict = SolSensitiveGuard.SensitivePolicy(false, false, false)

    private data class Order(val cycle: List<String>, val prefix: String, val suffix: String,
                             val limit: Long, val checks: List<String>)

    private fun parseOrder(goal: String): Order? {
        if (goal.length !in 1..384 || goal.any { it.isISOControl() }) return null
        val request = goal.trim().removeSuffix("。").removeSuffix(".")
        val match = ordered.matchEntire(request) ?: orderedEnglish.matchEntire(request) ?: return null
        val cycle = separator.split(match.groupValues[1]).map(String::trim)
        if (cycle.size !in 1..SkydiveSequence.MAX_TARGETS || cycle.any { !label.matches(it) }) return null
        val clauses = match.groupValues[2].split('，', ',', '。', '；', ';').map(String::trim)
        val target = progress.matchEntire(clauses.first()) ?: return null
        val (prefix, digits, suffix) = target.destructured
        if ((prefix + suffix).none(Char::isLetter) || unsafe.containsMatchIn(request.dropLast(match.groupValues[2].length)) ||
            unsafe.containsMatchIn(clauses.first()) || errorName.containsMatchIn(clauses.first())) return null
        val checks = clauses.drop(1)
        if (checks.any { !verify.matches(it) && !stopOnError.matches(it) }) return null
        val limit = digits.toLongOrNull() ?: return null
        return Order(cycle, prefix, suffix, limit, checks)
    }

    // Only a single, explicitly app-scoped order with no independent job key
    // can return synchronously. A worker or delegated goal keeps its own queue.
    fun singleOrder(original: String?, proposal: String, fields: Set<String>): Boolean {
        val choice = SkydiveChoice.parse(original)
        if (choice != null) {
            if (fields.any { it !in setOf("goal", "await_result", "screen") }) return false
            // A matching app prefix is not proof of a matching order. A proposal
            // may identify just the app, or repeat the entire verified instruction.
            fun normalized(text: String) = text.trim().removePrefix("请").removePrefix("帮我").trimEnd('。', '.')
            val command = normalized(proposal)
            if (command == normalized(requireNotNull(original))) return true
            return listOf("打开", "进入", "启动").any { verb ->
                command.startsWith(verb) && command.drop(verb.length).trim() == choice.app
            }
        }
        if (original == null || fields.any { it != "goal" && it != "await_result" } ||
            parseOrder(original) == null) return false
        fun app(text: String) = SkydiveVirtualCore.launchSubject(text)?.takeWhile { it !in "，,。" }?.trim()
        val target = app(original)?.takeIf { it.isNotEmpty() } ?: return false
        return app(proposal) == target && (original == proposal || parseOrder(proposal) == parseOrder(original) ||
            proposal.trimEnd('。','.') == "打开$target" || proposal.trimEnd('。','.') == "打开 $target")
    }

    // Bind a model's explicit selection to the server-held proposal only.
    // Operation-irrelevant fields are never used to derive coordinates, time
    // limits, labels or acceptance conditions. A conflicting field fails closed.
    fun accepts(proposal: JsonObject, call: JsonObject, selectedTurn: String?, originalTurn: String?): Boolean {
        if (selectedTurn.isNullOrBlank() || originalTurn != selectedTurn ||
            call["op"] != JsonPrimitive("run_sequence") || call["screen"] != proposal["screen"]) return false
        if (call["expected_state"] == null && call["targets"] != proposal["targets"]) return false
        return call.all { (key,value) ->
            when (key) {
                "watch_ms", "timeout_ms" -> value is JsonPrimitive && !value.isString &&
                    value.content.toLongOrNull()?.let { it in 0..300000L } == true
                "zoom_id" -> value is JsonPrimitive && value.isString && value.content.length <= 96
                else -> proposal[key] == value
            }
        }
    }

    /** verifiedSteps is relative to this user goal, never the absolute value of the
     * visible counter. Only pass zero for a new order, and omit hints on lost receipts. */
    fun suggest(goal: String, screen: ScreenRead, slotId: String, verifiedSteps: Int = 0): String? {
        val args = arguments(goal, screen, slotId, verifiedSteps) ?: return null
        return "Optional next sol_vscreen_skydive call for this user-requested cycle: " +
            args.toString() + ". Check it against the goal first. Inspect the returned progress. Never replay uncertain taps."
    }

    fun arguments(goal: String, screen: ScreenRead, slotId: String, verifiedSteps: Int = 0,
                  choice: SkydiveChoice? = null): JsonObject? {
        if (goal.length !in 1..384 || goal.any { it.isISOControl() } || verifiedSteps < 0 ||
            !slot.matches(slotId) || !packageName.matches(screen.pkg) || screen.stateId.isBlank() ||
            screen.hasCanvasSurface || screen.hasWebView || screen.displayId <= 0) return null
        val (cycle, prefix, suffix, limit, checks) = if (choice == null) parseOrder(goal) ?: return null else {
            val end = progress.matchEntire(choice.until) ?: return null
            if (errorName.containsMatchIn(choice.until) || choice.select(screen) == null) return null
            val (leading, number, trailing) = end.destructured
            val sample = screen.items.mapNotNull { progress.matchEntire(it.label) }.singleOrNull {
                it.groupValues[1].trim() == leading.trim() && it.groupValues[3].trim() == trailing.trim()
            } ?: return null
            Order(choice.targets, sample.groupValues[1], sample.groupValues[3],
                number.toLongOrNull() ?: return null, emptyList())
        }
        val sample = screen.items.singleOrNull {
            val parts = progress.matchEntire(it.label) ?: return@singleOrNull false
            parts.groupValues[1] == prefix && parts.groupValues[3] == suffix
        }?.label ?: return null
        val current = sample.removePrefix(prefix).removeSuffix(suffix).toLongOrNull() ?: return null
        if (current < verifiedSteps || current >= limit) return null
        val invariants = screen.items.map { it.label }.filter(errorName::containsMatchIn)
        if (invariants.any { !zeroErrors.matches(it) } || checks.any(stopOnError::matches) && invariants.isEmpty()) return null

        val screenText = screen.items.joinToString(" ") { it.label }.take(2048)
        for (name in cycle.distinct()) {
            val hit = SkydiveVirtualCore.exactTextTap(screen.items, name) ?: return null
            if (hit.label != name || hit.role != "btn" || hit.checkable || hit.leftPx < 0 || hit.topPx < 0 ||
                hit.rightPx > screen.width || hit.bottomPx > screen.height ||
                SkydiveFeedback.signInControl(name) || SkydiveFeedback.sendControl(hit) ||
                unsafe.containsMatchIn((name + " " + hit.hint + " " + hit.resId).replace('_', ' ')) ||
                SolSensitiveGuard.evaluateAction("ui_click", name, screen.pkg, screenText, strict) != null) return null
        }
        // Keep full cycles at an intermediate boundary. Truncate the last one exactly
        // at the user's limit, including when fewer than one cycle of taps remain.
        val remaining = limit - current
        val max = SkydiveSequence.MAX_COUNT
        if (choice != null && remaining > SkydiveChoice.MAX_COUNT) return null
        val count = if (choice == null && remaining > max) max - max % cycle.size else remaining.toInt()
        val offset = verifiedSteps % cycle.size
        // Keep every allowed target even when only one decision remains.
        val targets = choice?.targets ?: List(minOf(count, cycle.size)) { cycle[(offset + it) % cycle.size] }
        val args = buildJsonObject {
            put("op", "run_sequence")
            put("screen", slotId)
            put("expected_pkg", screen.pkg)
            put("expected_state", screen.stateId)
            put("targets", JsonArray(targets.map(::JsonPrimitive)))
            put("count", count)
            put("counter", sample)
            if (invariants.isNotEmpty()) put("invariants", JsonArray(invariants.map(::JsonPrimitive)))
        }
        val plan = SkydiveSequence.parse(args, choice) ?: return null
        return args.takeIf { plan.check(screen, 0) }
    }
}
