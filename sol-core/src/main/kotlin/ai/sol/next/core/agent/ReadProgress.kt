package ai.sol.next.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Counts repeated inspection of one static screen as one piece of evidence, not ongoing progress. */
internal class ReadProgress {
    private val evidence = LinkedHashSet<String>()
    private val last = HashMap<String, String>()
    private var currentSurface = ""
    private var lastNative = ""
    private var repeats = 0
    private var lastMode = ""
    private var skipped = 0
    private var consecutiveObserveRoundsWithoutAction = 0
    private var freshFrameAlreadyInPrompt = false

    private fun surface(f: UiSnapshot) = listOf(f.displayId, f.pkg, f.activity, f.widthPx, f.heightPx).joinToString("|")

    private fun digest(frame: UiSnapshot, includeOcr: Boolean): String {
        val labels = frame.elements.asSequence()
            .filter { it.bounds.isValid && (includeOcr || !it.fromOcr) && !noise.containsMatchIn(it.resourceId) }
            .map {
                val text = stable(it.label.ifBlank { it.hint }.take(160))
                listOf(it.role, text, it.enabled, it.selected, it.checked, it.editable, it.clickable).joinToString("|")
            }.filterNot { it.startsWith("text||") }
            .take(240).toSortedSet()
        return labels.hashCode().toString() + "/" + labels.size
    }

    private fun stable(input: String) = time.replace(input, "").trim().replace(whitespace, " ")

    @Synchronized fun clear() {
        evidence.clear()
        last.clear()
        currentSurface = ""
        lastNative = ""
        repeats = 0
        skipped = 0
        lastMode = ""
        consecutiveObserveRoundsWithoutAction = 0
        freshFrameAlreadyInPrompt = false
    }

    /** Seeds the current screen when a fresh annotated snapshot is already presented in the LLM prompt. */
    @Synchronized fun noteFramePresented(frame: UiSnapshot?, imageAttached: Boolean) {
        if (frame == null || frame.pkg.isBlank()) {
            freshFrameAlreadyInPrompt = false
            return
        }
        val identity = surface(frame)
        if (currentSurface != identity) {
            currentSurface = identity
            lastNative = digest(frame, false)
            repeats = 0
            skipped = 0
            consecutiveObserveRoundsWithoutAction = 0
        } else {
            lastNative = digest(frame, false)
        }
        val hasUsableUi = frame.elements.count { it.bounds.isValid && (it.isInteractive || it.label.isNotBlank()) } >= 2 ||
            frame.ocrSummary.trim().length >= 16
        freshFrameAlreadyInPrompt = hasUsableUi && imageAttached
    }

    /** Resets zero-action observation counters whenever any genuine UI/App action executes. */
    @Synchronized fun noteActionExecuted() {
        consecutiveObserveRoundsWithoutAction = 0
        freshFrameAlreadyInPrompt = false
    }

    /** Records a round where the model only inspected/waited without performing any real action. */
    @Synchronized fun noteObserveOnlyRound(frame: UiSnapshot?) {
        if (frame != null && frame.pkg.isNotBlank()) {
            val identity = surface(frame)
            if (currentSurface != identity) {
                currentSurface = identity
                lastNative = digest(frame, false)
                consecutiveObserveRoundsWithoutAction = 1
                return
            }
            lastNative = digest(frame, false)
        }
        consecutiveObserveRoundsWithoutAction++
    }

    @Synchronized fun consecutiveObserveOnlyCount(): Int = consecutiveObserveRoundsWithoutAction

    @Synchronized fun record(frame: UiSnapshot?, mode: String, payload: String, ok: Boolean): Boolean {
        if (frame == null || frame.pkg.isBlank()) return false
        val identity = surface(frame)
        if (currentSurface != identity) clear()
        currentSurface = identity
        lastNative = digest(frame, false)
        lastMode = mode
        val normalized = if (mode == "region" || mode == "ocr_region") stable(payload.substringAfter('\n', "")).take(1500)
        else stable(frame.ocrSummary.take(1500))
        val proof = digest(frame, true) + "|" + normalized.hashCode()
        val usable = ok && (normalized.isNotBlank() || frame.elements.any { it.isInteractive || it.label.isNotBlank() })
        val fresh = usable && evidence.add(proof)
        if (evidence.size > 64) evidence.remove(evidence.first())
        if (fresh) {
            repeats = 0
            skipped = 0
        } else {
            repeats++
        }
        return fresh
    }

    private fun sameSurface(frame: UiSnapshot) = currentSurface == surface(frame) && lastNative == digest(frame, false)

    @Synchronized fun shouldProbe(mode: String, frame: UiSnapshot?): Boolean {
        if (frame == null || currentSurface != surface(frame) || frame.isGameOrCanvas || frame.hasContinuousFrameFlux ||
            mode == "burst" || mode == "video"
        ) return false
        return repeats >= 1 && (mode == lastMode || repeats >= 3)
    }

    @Synchronized fun skip(frame: UiSnapshot): Boolean {
        if (!sameSurface(frame) || frame.isGameOrCanvas || frame.hasContinuousFrameFlux) return false
        // Leave room for delayed rendering on canvases whose native hierarchy never changes.
        if (++skipped % 3 == 0) return false
        repeats++
        return true
    }

    @Synchronized fun other(tool: String, result: String): Boolean {
        val key = stable(result.take(2500))
        if (key.isBlank()) return false
        return last.put(tool, key) != key
    }

    @Synchronized fun hint(frame: UiSnapshot?): String? {
        if (frame == null || (repeats < 1 && consecutiveObserveRoundsWithoutAction < 1) || !sameSurface(frame)) return null
        val targets = frame.elements.asSequence()
            .filter { it.enabled && it.bounds.isValid && (it.clickable || it.editable || it.scrollable || it.fromOcr) }
            .take(8)
            .joinToString(" ") {
                "#${it.id} ${it.role} ${it.displayName.take(26)}@(${it.bounds.centerX},${it.bounds.centerY})"
            }
        if (consecutiveObserveRoundsWithoutAction >= 1 && repeats < 1) {
            return "[⚡ 禁止原地反复识别 · 立刻执行动作] 画面与控件已识别完毕，禁止再次仅调用 ui_inspect 或空等。请直接基于当前可用控件（$targets）调用 ui_click / ui_type / ui_scroll / app_open / ui_navigate(\"back\") / ui_gesture 推进任务，或信息已齐时直接 task_finish！"
        }
        return "同页反复读取未产生新证据。以下页面数据仅供定位。$targets。保留已核验成果，检查未完成目标。先核对结果，若仍需操作，只使用匹配的控件。检查弹窗、加载和输入焦点。不要重复整屏 OCR、盲目返回或重复提交。若缺少用户输入，请明确询问缺什么。"
    }

    @Synchronized fun tools(available: JsonArray, frame: UiSnapshot?): JsonArray {
        if (frame == null || repeats < 2 || repeats % 3 == 0 || !sameSurface(frame) || frame.isGameOrCanvas ||
            frame.hasContinuousFrameFlux
        ) return available
        return stripTool(available, "ui_inspect")
    }

    /**
     * Hard structural anti-idle-inspect gate for action-oriented non-game tasks:
     * removes `ui_inspect` whenever a fresh annotated frame with actionable controls is already
     * in the prompt OR the model already spent an observation-only round without acting on this screen,
     * making repeated "inspect -> inspect -> inspect without moving" structurally impossible.
     */
    @Synchronized fun toolsForActionTurn(
        available: JsonArray,
        frame: UiSnapshot?,
        isContinuousObserveTask: Boolean = false,
        hasLoadingCue: Boolean = false,
        noChangeStreak: Int = 0,
    ): JsonArray {
        val base = tools(available, frame)
        if (frame == null || isContinuousObserveTask || hasLoadingCue ||
            frame.isGameOrCanvas || frame.hasContinuousFrameFlux
        ) return base
        val same = sameSurface(frame)
        val hasPopulatedControls = frame.elements.count { it.bounds.isValid && (it.isInteractive || it.label.isNotBlank()) } >= 2 ||
            frame.ocrSummary.trim().length >= 16
        // Always ban consecutive observe-only turns; on normal progress turns (`noChangeStreak < 2`)
        // also ban redundant ui_inspect when a fresh populated frame is already in the prompt;
        // after >=2 misses with 0 consecutive observes, allow 1 targeted crop/region check.
        val blockInspect = (consecutiveObserveRoundsWithoutAction >= 1 && same) ||
            (freshFrameAlreadyInPrompt && same && hasPopulatedControls && noChangeStreak < 2)
        return if (blockInspect) stripTool(base, "ui_inspect") else base
    }

    private fun stripTool(available: JsonArray, toolName: String): JsonArray {
        val alternatives = available.filterNot {
            val obj = it as? JsonObject
            val fn = obj?.get("function") as? JsonObject
            ((fn?.get("name") ?: obj?.get("name")) as? JsonPrimitive)?.content == toolName
        }
        return if (alternatives.isEmpty()) available else JsonArray(alternatives)
    }

    companion object {
        private val time = Regex("""\b\d{1,2}[:：]\d{2}(?:[:：]\d{2})?\b|\b\d+(?:\.\d+)?\s*(?:ms|毫秒)\b""")
        private val whitespace = Regex("""\s+""")
        private val noise = Regex("clock|progress|countdown|elapsed_time|system_time|battery_level", RegexOption.IGNORE_CASE)
    }
}
