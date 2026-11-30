/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.ui

import kotlinx.serialization.Serializable

/**
 * Android 17 "Generative UI" Native Structured Card Specification.
 *
 * Allows ANY cloud LLM (DeepSeek, GPT-5, Claude, Gemini, Qwen, GLM, Kimi) or 0-token local OS engine
 * to dynamically synthesize rich, native 120Hz Jetpack Compose interactive cards (KPI tiles,
 * checkable task lists, structured comparisons, and 1-tap follow-up OS actions) directly inside
 * the conversation — zero WebView lag, zero boilerplate, zero learning curve!
 */
@Serializable
data class SolGenerativeUiSpec(
    val title: String,
    val subtitle: String = "",
    val badge: String = "Generative UI",
    val metrics: List<GenMetric> = emptyList(),
    val items: List<GenCheckItem> = emptyList(),
    val actions: List<GenAction> = emptyList(),
) {
    @Serializable
    data class GenMetric(
        val label: String,
        val value: String,
        val tone: String = "accent", // accent | ok | warn | bad
    )

    @Serializable
    data class GenCheckItem(
        val text: String,
        val detail: String = "",
        val checked: Boolean = false,
    )

    @Serializable
    data class GenAction(
        val label: String,
        val prompt: String,
    )

    companion object {
        /** Builds an instant 0-token Android 17 Generative UI card from native System API telemetry text. */
        fun fromSystemApiSummary(title: String, summary: String): SolGenerativeUiSpec? {
            val metrics = mutableListOf<GenMetric>()
            Regex("""电量[：:\s]*(\d+%)""").find(summary)?.let { m ->
                val pct = m.groupValues[1].removeSuffix("%").toIntOrNull() ?: 80
                metrics += GenMetric("当前电量", m.groupValues[1], tone = if (pct <= 20) "bad" else if (pct <= 45) "warn" else "ok")
            }
            Regex("""(?:剩余存储|可用存储|可用空间|剩余空间)[：:\s]*([0-9.]+\s*[GMK]B)""", RegexOption.IGNORE_CASE).find(summary)?.let { m ->
                metrics += GenMetric("可用存储", m.groupValues[1].replace(" ", ""), tone = "accent")
            }
            Regex("""(?:可用内存|剩余内存|内存)[：:\s]*([0-9.]+\s*[GMK]B(?:\s*/\s*[0-9.]+\s*[GMK]B)?)""", RegexOption.IGNORE_CASE).find(summary)?.let { m ->
                metrics += GenMetric("运行内存", m.groupValues[1].replace(" ", ""), tone = "ok")
            }
            Regex("""(?:Wi-?Fi|网络)[：:\s]*([^\n，,。|]{2,18})""", RegexOption.IGNORE_CASE).find(summary)?.let { m ->
                metrics += GenMetric("网络状态", m.groupValues[1].trim(), tone = "accent")
            }
            if (metrics.isEmpty()) return null
            return SolGenerativeUiSpec(
                title = title.ifBlank { "设备实时仪表盘" },
                subtitle = "本机实时采集 · 无需联网",
                badge = "实时直读",
                metrics = metrics.take(4),
                actions = listOf(
                    GenAction("显示设置", "打开系统设置进入显示页面"),
                    GenAction("电池详情", "打开系统设置查看电池使用情况"),
                    GenAction("存储空间", "打开系统设置查看存储空间"),
                ),
            )
        }
    }
}
