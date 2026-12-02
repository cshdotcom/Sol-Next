/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

/**
 * **Sol Next v9.5.2 — Verbal Reflexion Episodic Memory (Shinn et al., NeurIPS 2023)**
 *
 * Maintains structured, bounded, failure-derived lessons within a task execution (and across
 * auto-resume passes via [exportLessons] / [restoreLessons]) indexed by `(screenKey, milestoneIndex)`.
 *
 * Unlike transient `deadTargets` which can be evicted or scrolled past, Reflexion lessons survive
 * oscillation bounces (`A <-> B`) and context compaction, injecting compact actionable avoidance
 * rules into the tail observation digest WITHOUT mutating the immutable KV-cached system prefix
 * (`messages[0..1]`).
 */
class SolReflexionMemory(
    private val maxLessons: Int = 24,
) {
    data class Lesson(
        val screenKey: String,
        val milestoneIndex: Int,
        val failedAction: String,
        val cause: String,
        val alternativeHint: String,
        var hitCount: Int = 1,
    )

    private val lessons = ArrayList<Lesson>()

    @Synchronized
    fun recordFailure(
        screenKey: String,
        milestoneIndex: Int,
        failedAction: String,
        cause: String,
        alternativeHint: String = "",
    ) {
        val cleanKey = screenKey.trim().ifBlank { "global" }.take(64)
        val cleanAction = failedAction.trim().take(72)
        val cleanCause = cause.trim().take(96)
        if (cleanAction.isBlank() || cleanCause.isBlank()) return
        val hint = alternativeHint.trim().ifBlank { defaultHintFor(cleanCause) }.take(96)
        val existing = lessons.firstOrNull {
            it.screenKey == cleanKey &&
                it.milestoneIndex == milestoneIndex &&
                it.failedAction == cleanAction
        }
        if (existing != null) {
            existing.hitCount = (existing.hitCount + 1).coerceAtMost(99)
            return
        }
        if (lessons.size >= maxLessons) {
            lessons.removeAt(0)
        }
        lessons += Lesson(
            screenKey = cleanKey,
            milestoneIndex = milestoneIndex,
            failedAction = cleanAction,
            cause = cleanCause,
            alternativeHint = hint,
        )
    }

    @Synchronized
    fun queryRelevant(screenKey: String, milestoneIndex: Int, limit: Int = 4): List<Lesson> {
        val cleanKey = screenKey.trim().ifBlank { "global" }.take(64)
        return lessons
            .filter { it.screenKey == cleanKey || it.milestoneIndex == milestoneIndex }
            .sortedWith(
                compareByDescending<Lesson> { it.screenKey == cleanKey && it.milestoneIndex == milestoneIndex }
                    .thenByDescending { it.hitCount },
            )
            .take(limit.coerceIn(1, 8))
    }

    @Synchronized
    fun formatPromptBlock(screenKey: String, milestoneIndex: Int, limit: Int = 4): String {
        val rel = queryRelevant(screenKey, milestoneIndex, limit)
        if (rel.isEmpty()) return ""
        return buildString {
            appendLine("[🧠 反思避坑记忆 (Reflexion · 禁止重犯)]")
            rel.forEachIndexed { idx, l ->
                append("  ").append(idx + 1).append(". 避开 `").append(l.failedAction)
                append("` (失败×").append(l.hitCount).append(": ").append(l.cause)
                append(") → 改用：").append(l.alternativeHint).append('\n')
            }
        }.trimEnd()
    }

    @Synchronized
    fun exportLessons(): List<String> = lessons.map { l ->
        "${l.screenKey}\t${l.milestoneIndex}\t${l.failedAction}\t${l.cause}\t${l.alternativeHint}\t${l.hitCount}"
    }

    @Synchronized
    fun restoreLessons(serialized: List<String>) {
        serialized.forEach { line ->
            val p = line.split('\t')
            if (p.size >= 5) {
                recordFailure(
                    screenKey = p[0],
                    milestoneIndex = p[1].toIntOrNull() ?: 0,
                    failedAction = p[2],
                    cause = p[3],
                    alternativeHint = p[4],
                )
            }
        }
    }

    @Synchronized
    fun size(): Int = lessons.size

    private fun defaultHintFor(cause: String): String {
        val c = cause.lowercase()
        return when {
            c.contains("oscillat") || c.contains("往返") || c.contains("震荡") ->
                "停止在两个页面间来回切换，改用搜索框/Deep-Link或退回主页重新规划路径"
            c.contains("disabled") || c.contains("不可点击") ->
                "目标控件已禁用，请先补齐必填项/勾选协议或寻找相邻可点击控件"
            c.contains("invalid") || c.contains("越界") || c.contains("不存在") ->
                "仅从当前屏显 UI 列表选择真实存在的 #id，或先用 ui_inspect(mode=\"crop\") 重定位"
            c.contains("no_change") || c.contains("无变化") ->
                "改用滑动查找(ui_scroll)、搜索入口、或不同坐标/控件，勿重复点同一位置"
            else ->
                "切换替代入口（搜索 / 滚动 / Deep-Link / 局部放大）推进当前子目标"
        }
    }
}
