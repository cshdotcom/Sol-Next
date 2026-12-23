// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.MobileQqLevel
import ai.sol.next.core.agent.FeedBrowse
import ai.sol.next.core.agent.HostedGameEntry
import ai.sol.next.core.agent.LocalScreenAgent

/** A null request may use the current screen. A named but unavailable app must never do so. */
internal data class VirtualAppRequest(val name: String, val openOnly: Boolean) {
    companion object {
        private val prefix = Regex("""^(?:请你?|麻烦你?|你|please\s+)?\s*(?:帮我|帮忙|给我|替我)?\s*(?:先\s*)?(?:在(?:手机|虚拟屏)(?:里|上|中)?\s*)?""", RegexOption.IGNORE_CASE)
        private val open = Regex("""(?:打开|启动|进入|^进(?!行|一步)|\b(?:open|launch)\s+)\s*(?:一下)?\s*""", RegexOption.IGNORE_CASE)
        // A null result permits package inference from any app mentioned in the
        // text. An unresolved request instead stops before touching a display.
        private val unresolved = VirtualAppRequest("", false)
        private val appSuffix = Regex("""(?i)(?<=[\u4e00-\u9fff\s])app$""")
        private val end = Regex("""(?:[\s，,。！!.；;]*(?:应用|软件|待命|即可|就行|一下)|[\s，,。！!.；;]+)$""")
        private val inApp = Regex("""^(?:在|用)(.{1,36}?)(?:里|中|上)?\s*(?:搜索|搜一下|检索|查找|查询|读取|查看|打开|点击|播放|刷视频|下单|发送)""")
        private val boundary = Regex("""[，,。；;、\n]|然后|接着|之后|再(?=打开|点击|查看)|\s+(?:and|then)\s+|→""", RegexOption.IGNORE_CASE)
        private val follow = Regex("""^(?:里|中|上)?(?:并|再|搜|查|找|点|刷|看|领|发|买|抢|订|比价|调研|检索|签到|播放|登录|关注|点赞|评论|加购|下单|支付|回复|输入|写|帮|读取|读屏|确认|检查|返回|滑动|浏览|进入|切换|定位|选择|识别|提取|search\b|read\b|tap\b)""", RegexOption.IGNORE_CASE)

        private val pageAction = Regex(
            """^(?:在(?:当前页面|当前应用|当前界面|这个页面|这个应用|这里|屏幕|页面)(?:上|里|中)?\s*)?(?:点击|点按|点开|选择|查找|找到|定位|搜索|搜一下|检索|输入|填写|读取|查看当前|检查是否有|确认显示|返回|上滑|下滑|(?:tap|click|find|search|read|type|select|scroll)\s+)""",
            RegexOption.IGNORE_CASE,
        )

        // Button labels and search text can be app names. They are not launch instructions.
        fun onCurrentPage(goal: String): Boolean {
            if (pageAction.containsMatchIn(prefix.replaceFirst(goal.trim(), ""))) return true
            val first = LocalScreenAgent.parse(goal)?.steps?.firstOrNull() ?: return false
            return first.verb != LocalScreenAgent.Verb.OPEN
        }

        private fun clean(label: String): String {
            var text = label.trim()
            while (true) {
                val shorter = text.replace(end, "").trim()
                if (shorter == text) break
                text = shorter
            }
            // Keep names such as WhatsApp intact.
            return text.replace(appSuffix, "")
                .trim().trim('「', '」', '“', '”', '"', '\'').trim()
        }

        fun parse(goal: String, aliases: List<String>): VirtualAppRequest? {
            val text = prefix.replaceFirst(goal.trim(), "")
            val verb = open.find(text)
            if (verb != null && verb.range.first != 0 && pageAction.containsMatchIn(text)) return null
            if (verb != null) when (text.trimEnd('。', '！', '!', '.', ' ').lastOrNull()) {
                '吗', '呢', '?', '？' -> return unresolved
            }
            if (MobileQqLevel.targetsApp(text)) return VirtualAppRequest("QQ", false)
            HostedGameEntry.parse(goal)?.host?.takeIf { it.isNotBlank() }?.let { return VirtualAppRequest(it, false) }
            FeedBrowse.parse(goal)?.app?.takeIf { it.isNotBlank() }?.let { return VirtualAppRequest(it, false) }
            if (verb == null || verb.range.first != 0) {
                // In 把日历打开 the object precedes the verb. Keep any remaining
                // instructions for the worker instead of marking the launch final.
                if (verb != null && verb.range.first > 1 && (text.startsWith('把') || text.startsWith('将'))) {
                    val name = clean(text.substring(1, verb.range.first))
                    if (name.isBlank()) return unresolved
                    return VirtualAppRequest(name, clean(text.substring(verb.range.last + 1)).isEmpty())
                }
                val label = inApp.find(text)?.groupValues?.get(1)
                    ?: return if (verb != null) unresolved else null
                if (label in setOf("当前页面", "当前应用", "这个页面", "这个应用", "当前界面", "这里", "屏幕", "页面", "应用", "虚拟屏", "手机")) return null
                return VirtualAppRequest(clean(label), false)
            }
            val rest = text.substring(verb.range.last + 1)
            val body = clean(rest)
            if (body.isBlank()) return unresolved
            val clause = boundary.find(body)
            val first = LocalScreenAgent.parse(text)?.steps?.takeIf { it.size > 1 }?.first()
                ?.takeIf { it.verb == LocalScreenAgent.Verb.OPEN }
            val label = clean(first?.target ?: body.substring(0, clause?.range?.first ?: body.length))
            // Only consume an alias at the beginning followed by an action. A name mentioned
            // inside a search query cannot replace an absent target.
            val app = aliases.firstOrNull { alias ->
                label.startsWith(alias, true) && follow.containsMatchIn(label.substring(alias.length).trimStart())
            }
            if (app != null) return VirtualAppRequest(app, false)
            // LocalScreenAgent can include 后 in the first target of 打开日历后搜索….
            // Split only before a real action and never inside a later search query.
            val after = body.indexOf('后', startIndex = 1)
            if (after in 1 until (clause?.range?.first ?: body.length) && (first == null || label.endsWith('后'))) {
                val tail = body.substring(after + 1).trimStart(' ', '，', ',', '、')
                if (follow.containsMatchIn(tail) || open.find(tail)?.range?.first == 0)
                    return VirtualAppRequest(clean(body.substring(0, after)), false)
            }
            return VirtualAppRequest(label, first == null && clause == null)
        }
    }
}
