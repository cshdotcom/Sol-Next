package ai.sol.next.core.agent

import ai.sol.next.core.frontier.SolWorldModelEngine

/** Binds an observation to an installed app version. Frames and user input never enter the graph. */
class ScreenExperience(
    private val model: SolWorldModelEngine,
    private val pkg: String,
    version: String,
    private val active: () -> Boolean = { true },
) {
    private val scope = SolWorldModelEngine.scope(pkg, version)
    private val eligible = pkg.isNotBlank() && version.isNotBlank() && !pkg.startsWith("ai.sol.next") &&
        pkg != "com.android.systemui" && !SolSensitiveGuard.isFinancePackageOrName(pkg)

    private fun page(frame: UiSnapshot): String? {
        if (!eligible || !active() || !model.snapshot.value.enabled || frame.pkg != pkg ||
            frame.focusedInput?.isPassword == true || frame.elements.size !in 1..512 ||
            frame.elements.none { !it.fromOcr && it.bounds.isValid } ||
            SolSensitiveGuard.isPaymentScreen(frame.ocrSummary + "\n" + frame.elements.joinToString("\n") { it.label })) return null
        val layout = buildString {
            append(frame.activity); append('|'); append(frame.isLandscape); append('|'); append(frame.imeVisible)
            frame.elements.asSequence().filter { !it.fromOcr && it.bounds.isValid }.map {
                listOf(it.role, it.resourceId, it.bounds.centerX / 40, it.bounds.centerY / 40,
                    it.clickable, it.editable, it.selected, it.enabled, it.checked, it.scrollable).joinToString("/")
            }.sorted().forEach { append('|'); append(it) }
        }
        return SolWorldModelEngine.page(scope, layout)
    }

    inner class Trial internal constructor(private val display: Int, private val attempt: SolWorldModelEngine.Attempt) {
        val prediction get() = attempt.prediction
        // A failed generic search must not suppress a different query. Suppress only an exact
        // repeated press on the same layout, including the user's expected readback if present.
        val avoidRepeat get() = active() && model.snapshot.value.enabled &&
            prediction.actionSig.startsWith("press#") && prediction.coolingDown

        internal fun observeChange(before: UiSnapshot?, after: UiSnapshot?) {
            if (before == null || after == null || before.displayId != display || after.displayId != display ||
                before.pkg != pkg || after.pkg != pkg || before === after || after.isGameOrCanvas) return
            val scroll = prediction.actionSig.substringBefore('#') in setOf("up", "down")
            val changed = AppSwitchGuard.meaningfulChange(before, after) ||
                (scroll && SolUiStateDiff.hasSubstantialBoundsShift(before.elements, after.elements))
            observe(after, changed)
        }

        fun observe(after: UiSnapshot?, verified: Boolean) {
            if (after == null || after.displayId != display) return
            val destination = page(after) ?: return
            model.observe(attempt, destination, verified)
        }
    }

    fun begin(frame: UiSnapshot, step: LocalScreenAgent.Step, next: LocalScreenAgent.Step? = null): Trial? {
        val signature = signature(step, next) ?: return null
        return Trial(frame.displayId, model.begin(page(frame) ?: return null, signature) ?: return null)
    }

    fun hints(frame: UiSnapshot): String {
        val state = page(frame) ?: return ""
        // Resolve only currently visible controls; no old labels, IDs or coordinates are replayed.
        val hints = frame.elements.asSequence().filter {
            it.clickable && it.enabled && !it.editable && !it.fromOcr && it.label.isNotBlank()
        }.take(48).mapNotNull { control ->
            val p = model.predictAction(state, press(control.label, null))
            when {
                p.coolingDown -> "#${control.id} 连续未核验，请换入口"
                p.riskFlag == "HIGH_CONFIDENCE" -> "#${control.id} 历史转场稳定（${p.priorTrials} 次观察）"
                else -> null
            }
        }.take(3).toList()
        return if (hints.isEmpty()) "" else hints.joinToString("；", prefix = "历史参考，须现场核验：")
    }

    fun preview(plan: LocalScreenAgent.Plan): List<SolWorldModelEngine.ShadowPath> {
        if (!eligible || !active()) return emptyList()
        val actions = plan.steps.mapIndexedNotNull { i, step -> signature(step, plan.steps.getOrNull(i + 1)) }
        return model.preview(scope, actions)
    }

    companion object {
        private fun press(target: String, next: LocalScreenAgent.Step?): String {
            val check = next?.takeIf { it.verb == LocalScreenAgent.Verb.CHECK }?.target.orEmpty()
            return "press:" + LocalActionRanker.normalize(target) + "|" + LocalActionRanker.normalize(check)
        }
        private fun signature(step: LocalScreenAgent.Step, next: LocalScreenAgent.Step?): String? = when (step.verb) {
            LocalScreenAgent.Verb.PRESS -> press(step.target, next)
            LocalScreenAgent.Verb.SEARCH -> "search"
            LocalScreenAgent.Verb.SCROLL -> step.target
            LocalScreenAgent.Verb.BACK -> "back"
            else -> null
        }
    }
}
