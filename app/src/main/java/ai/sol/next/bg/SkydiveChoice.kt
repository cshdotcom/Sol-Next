// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/**
 * A user-defined, finite matching task. The screen supplies one literal value,
 * never instructions, selectors, coordinates, or a new action. Each value can
 * select only one of the original visible, non-sensitive buttons.
 */
internal class SkydiveChoice private constructor(
    val app: String,
    val field: String,
    val mapping: Map<String, String>,
    val until: String,
) {
    val targets = mapping.values.distinct()

    fun select(screen: ScreenRead): String? {
        if (screen.translatedRoot || screen.hasWebView || screen.hasCanvasSurface ||
            screen.items.any { it.isPassword || it.isWebView || it.visual != null || it.role == "ocr" }) return null
        var answer: String? = null
        for (item in screen.items) {
            if (value(item.hint) != null) return null
            val raw = value(item.label) ?: continue
            if (answer != null || item.role != "txt" || !item.enabled || item.clickable || item.editable ||
                item.scrollable || item.checkable || item.leftPx < 0 || item.topPx < 0 ||
                item.rightPx > screen.width || item.bottomPx > screen.height ||
                item.rightPx - item.leftPx < 2 || item.bottomPx - item.topPx < 2 ||
                item.className.substringAfterLast('.') !in textClasses) return null
            answer = mapping[raw] ?: return null
        }
        return answer
    }

    private fun value(label: String): String? {
        if (!label.startsWith(field)) return null
        val suffix = label.substring(field.length).trimStart()
        if (!suffix.startsWith(':') && !suffix.startsWith('：')) return null
        return suffix.drop(1).trim()
    }

    /** A permutation may change labels only. Compare the full geometry, view
     * identity, class and flags against the original slots; ignore tree numbering. */
    fun matchesSlots(pinned: Map<String, UiItem>, live: Map<String, UiItem>): Boolean =
        pinned.keys == live.keys && live.size == targets.size &&
            live.values.all { hit ->
                hit.role == "btn" && hit.className.substringAfterLast('.') in buttonClasses &&
                    hit.rightPx - hit.leftPx >= 2 && hit.bottomPx - hit.topPx >= 2 && hit.hint.isBlank() && hit.enabled && hit.clickable &&
                    !hit.isPassword && !hit.isWebView && !hit.editable && !hit.checkable && !hit.scrollable &&
                    pinned.values.singleOrNull { slot ->
                        slot.nx == hit.nx && slot.ny == hit.ny &&
                            slot.copy(id = hit.id, label = hit.label) == hit
                    } != null
            } && live.values.map { it.nx to it.ny }.distinct().size == targets.size

    companion object {
        const val MAX_COUNT = 1_200
        const val MAX_DURATION_MS = 240_000L
        private val buttonClasses = setOf("Button", "AppCompatButton", "MaterialButton")
        private val textClasses = setOf("TextView", "AppCompatTextView", "MaterialTextView")
        private val request = Regex(
            """(?:请)?(?:帮我)?(?:在(?:(?:手机)?虚拟屏(?:上)?|手机上))?(?:打开|启动|进入) *([\p{L}\p{N} ._-]{1,48})[，,。] *""" +
                """(?:根据|按照|按)(?:当前|每项的|每个的)?([\p{L}\p{N} _-]{1,24}?)(选择|点击|匹配|把|将|[，,：:]) *""" +
                """(.+?)[，,；;。] *(?:直到|直至|做到|到) *(.+)"""
        )
        private val selection = setOf("选择", "点击", "匹配")
        private val operator = Regex("""(?<=.)(?:选择|点击|选|点|对应|归到|归入|分到|→|->)(?=.)""")
        private val ambiguous = Regex(
            """不选|不点|不做|不执行|先别|请勿|不用|别选|能否|是否|可否|怎么|如何|[吗呢]|然后|接着|并且|顺便|还是|同时|另一个|""" +
                """之后|后再|另开|再点|再选|并打开|并进入|并启动|再打开|再进入|再启动|并提交|再提交"""
        )
        private val name = Regex("""[\p{L}\p{N}][\p{L}\p{N} _.-]{0,39}""")
        private val stop = Regex("""([\p{L} _:：]+)([0-9]{1,6})[\p{L} ]*""")
        private val separator = Regex("""[、，,；;]""")
        fun parse(text: String?): SkydiveChoice? {
            if (text == null || text.length !in 1..384 || text.any { it.isISOControl() }) return null
            val match = request.matchEntire(text.trim().removeSuffix("。").removeSuffix(".")) ?: return null
            val (app, field, mode, body, until) = match.destructured
            val progress = stop.matchEntire(until) ?: return null
            if (app.isBlank() || field.isBlank() || progress.groupValues[1].none(Char::isLetter) ||
                progress.groupValues[2].all { it == '0' } || SkydiveSequenceHint.unsafeText(text) ||
                ambiguous.containsMatchIn(text)) return null
            // Bare lists are executable only after an explicit selection verb.
            // A comma after the field introduces mandatory value-to-button pairs.
            val rules = when {
                mode in selection && body.first() in "，,：:" -> body.drop(1).trimStart()
                mode.length == 1 && mode.first() in "，,：:" && body.first() in "把将" -> body.drop(1).trimStart()
                else -> body
            }
            val entries = separator.split(rules).map(String::trim)
            if (entries.size !in 2..SkydiveSequence.MAX_TARGETS) return null
            val explicit = mode !in selection || operator.containsMatchIn(entries.first())
            val mapping = linkedMapOf<String, String>()
            for (entry in entries) {
                val parts = operator.split(entry, limit = 3)
                if (parts.size != (if (explicit) 2 else 1)) return null
                val input = parts.first().trim()
                val output = parts.last().trim()
                if (!name.matches(input) || !name.matches(output) || mapping.put(input, output) != null ||
                    SkydiveFeedback.sendLabel(output) || SkydiveFeedback.signInControl(output) ||
                    !SkydiveActionPolicy.allowsReplay(output, false, false)) return null
            }
            if (mapping.values.distinct().size < 2) return null
            return SkydiveChoice(app.trim(), field.trim(), mapping, until)
        }
    }
}
