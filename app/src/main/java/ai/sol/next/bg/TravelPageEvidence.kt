/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.bg

import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.SolTeamJournal

/** Keep unknown editable values out of model input and out of proofs of a fare or a booking. */
internal object TravelPageEvidence {
    private val privateField = Regex("password|passwd|verification_code|sms_code|phone_number|验证码|手机号|密码", RegexOption.IGNORE_CASE)
    private val access = Regex("访问被拒绝|操作过于频繁|安全验证|访问受限|访问频繁")
    private val network = Regex("网络不佳|网络异常|网络连接失败|网络开小差|无法连接网络")
    private val login = Regex("请先登录|登录后才能|登录后查看|登录以继续|登录后使用|登录后可查看|请输入验证码|验证码登录")
    private val consent = Regex("隐私政策|隐私保护指引|个人信息保护|用户协议")
    private val permission = Regex("需要.{0,12}权限|请.{0,8}开启.{0,8}权限|请授权.{0,10}后继续")
    private val loading = Regex("^(?:正在)?(?:加载中?|查询中|搜索中|请稍候|请稍等|loading)[.。… ]*$", RegexOption.IGNORE_CASE)

    fun label(item: UiElement) = if (item.editable) item.hint.trim().ifBlank { "输入框" }
        else item.label.trim()

    fun visible(page: UiSnapshot) = page.elements.asSequence().filter {
        it.enabled && it.bounds.isValid && !privateField.containsMatchIn(it.resourceId) &&
            !(it.editable && (privateField.containsMatchIn(it.hint) || privateField.containsMatchIn(it.label) ||
                page.focusedInput?.isPassword == true)) &&
            SolTeamJournal.clean(label(it), 140).isNotBlank()
    }.take(96).toList()

    /** Editable route endpoints may corroborate direction locally, never prices, hotels or train results. */
    fun screenText(items: List<UiElement>, endpoints: Pair<String, String>?): String =
        items.mapNotNull { item ->
            if (!item.editable) label(item)
            else item.value.trim().takeIf { it.isNotBlank() && endpoints != null &&
                (it == endpoints.first || it == endpoints.second) && SolTeamJournal.clean(it, 140) == it }
        }.joinToString("\n")

    fun looksEmpty(items: List<UiElement>) = items.isEmpty() ||
        (items.size <= 6 && items.any { loading.matches(label(it)) })

    fun accessRestricted(text: String) = access.containsMatchIn(text)
    fun networkError(text: String) = network.containsMatchIn(text)
    fun manualReason(text: String, password: Boolean = false): String? = when {
        password || login.containsMatchIn(text) -> "需要登录"
        consent.containsMatchIn(text) && Regex("同意|拒绝|仅使用基本功能").containsMatchIn(text) -> "首次使用条款待处理"
        permission.containsMatchIn(text) -> "权限提示待处理"
        else -> null
    }

    fun sameWindow(a: UiSnapshot, b: UiSnapshot) = a.displayId == b.displayId && a.pkg == b.pkg &&
        a.activity == b.activity && a.widthPx == b.widthPx && a.heightPx == b.heightPx

    fun relocate(target: UiElement, items: List<UiElement>): UiElement? {
        fun matches(item: UiElement) = item.enabled && item.bounds.isValid &&
            item.resourceId == target.resourceId && item.role == target.role &&
            item.editable == target.editable && item.checkable == target.checkable &&
            item.selected == target.selected && item.checked == target.checked &&
            label(item) == label(target) && item.bounds.centerDistanceTo(target.bounds) < 24
        val live = items.singleOrNull(::matches) ?: return null
        // Without a stable resource an ordinal change must go back through model selection.
        return live.takeIf { it.id == target.id || target.resourceId.isNotBlank() }
    }

    /** Changing OCR ordinals or an animated banner cannot acknowledge an earlier tap. */
    class PendingTap(page: UiSnapshot, target: UiElement) {
        private val pkg = page.pkg
        private val activity = page.activity
        private val display = page.displayId
        private val width = page.widthPx
        private val height = page.heightPx
        private val name = label(target)
        private val bounds = target.bounds
        private val selected = target.selected
        private val checked = target.checked
        private val focused = target.focused
        fun unresolved(page: UiSnapshot, items: List<UiElement>): Boolean {
            if (page.pkg != pkg || page.displayId != display || looksEmpty(items)) return true
            if (activity.isNotBlank() && page.activity.isNotBlank() && activity != page.activity) return false
            if (width != page.widthPx || height != page.heightPx) return true
            return items.any { item ->
                name == label(item) && bounds.centerDistanceTo(item.bounds) < 24 &&
                    item.selected == selected && item.checked == checked && item.focused == focused
            }
        }
    }
}
