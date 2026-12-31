// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/** A literal user-requested page, never a second action inferred from the UI.
 * A matching tab or list entry is a candidate only. The caller verifies the
 * display lease, window, fresh native tree and the resulting page separately. */
internal class SkydiveReadNavigation private constructor(
    val app: String,
    private val labels: Set<String>,
    val receipt: String? = null,
    private val implied: Boolean = false,
) {
    val launchOnly get() = labels.isEmpty()

    fun installedTarget(installed: List<Pair<String, String>>): Pair<String, String>? {
        // An explicit package is exact. For launcher names, a localized
        // collision is ambiguous even when one of them uses the user's locale.
        val names = launchNames.singleOrNull { app.lowercase() in it } ?: setOf(app.lowercase())
        // No default host if the short feature name could denote a standalone app.
        if (implied && installed.any { (_, label) -> matches(label) }) return null
        return installed.singleOrNull { (pkg, label) ->
            pkg.isNotBlank() && (pkg == app || label.trim().lowercase() in names)
        }
    }

    private fun matches(text: String) = text.trim().lowercase() in labels

    private fun valid(read: ScreenRead): Boolean =
        read.displayId > 0 && read.pkg.isNotBlank() && !read.hasCanvasSurface && !read.hasWebView &&
            !read.translatedRoot && read.items.isNotEmpty() && read.items.none {
                it.isPassword || it.isWebView || it.role == "ocr" || it.visual != null || it.editable && it.focused
            } && !SkydiveFeedback.offsetControls(read.items) && !SkydiveFeedback.clippedLaunch(read.items)

    private fun UiItem.caption() = !clickable && !scrollable && !editable && !checkable &&
        enabled && role in setOf("txt", "view") && label.isNotBlank()

    private fun UiItem.contains(child: UiItem) =
        child.leftPx >= leftPx && child.rightPx <= rightPx && child.topPx >= topPx && child.bottomPx <= bottomPx

    // A tab can retain an unclickable caption after selection. A button left
    // visible in its old state or a body mention alone cannot certify arrival.
    fun arrived(read: ScreenRead): Boolean {
        if (!valid(read)) return false
        val title = read.items.singleOrNull { it.caption() && it.ny < 260 && matches(it.label) } ?: return false
        return read.items.none { item ->
            item.clickable && (matches(item.label.substringBefore(" · ")) ||
                read.items.any { it.caption() && matches(it.label) && item.contains(it) })
        } && read.items.any { it !== title && it.ny > title.ny && it.label.isNotBlank() && !matches(it.label) }
    }

    /** Inspect unmerged nodes. Duplicate labels are allowed only for the
     * passive caption contained by the single matching native button itself.
     * A wrapper can also contain a numeric status such as a percentage. */
    fun target(read: ScreenRead): UiItem? {
        if (!valid(read)) return null
        val mentions = read.items.filter { matches(it.label.substringBefore(" · ")) }
        if (mentions.isEmpty()) return null
        val item = read.items.singleOrNull { node ->
            node.clickable && mentions.all { it === node || it.caption() && node.contains(it) }
        } ?: return null
        if (item.role !in setOf("btn", "item", "link") || !item.enabled || item.selected || item.checkable || item.checked ||
            item.editable || item.scrollable || item.hint.isNotBlank() || item.leftPx < 0 || item.topPx < 0 ||
            item.rightPx > read.width || item.bottomPx > read.height || item.bottomPx - item.topPx > read.height / 3 ||
            item.className.substringAfterLast('.') !in controls || unsafe.containsMatchIn(item.resId)) return null
        val captions = read.items.filter { it !== item && item.contains(it) && it.label.isNotBlank() }
        if (captions.any { !it.caption() || it.selected || it.hint.isNotBlank() || unsafe.containsMatchIn(it.resId) } ||
            captions.count { matches(it.label) } > 1 || captions.any { !matches(it.label) && !status.matches(it.label) }) return null
        val label = if (item.label.isBlank()) captions.singleOrNull { matches(it.label) }?.label ?: return null
            else item.label.trim()
        if (!matches(label.substringBefore(" · ")) ||
            " · " in label && !status.matches(label.substringAfter(" · "))) return null
        // A nested toggle or another touch target can consume even a correctly
        // identified row. Never press a row just because its prefix matches.
        if (read.items.any { it !== item && (it.clickable || it.editable || it.checkable ||
                it.scrollable && !it.contains(item)) && it.leftPx < item.rightPx && it.rightPx > item.leftPx &&
                it.topPx < item.bottomPx && it.bottomPx > item.topPx }) return null
        val candidate = item.copy(label = label)
        val controls = read.items.filter { it !== item && it !in captions } + candidate
        return SkydiveVirtualCore.exactTextTap(controls, label)
    }

    companion object {
        private val controls = setOf("Button", "MaterialButton", "AppCompatButton", "TextView", "View",
            "LinearLayout", "FrameLayout", "RelativeLayout", "ConstraintLayout", "TabView")
        private val status = Regex("""(?:100|[1-9]?\d) *[%％]""")
        private val unsafe = Regex("""toggle|switch|checkbox|action_|submit|start_|stop_|play_|delete|add_|login|sign_in|enable|disable|reset|confirm|permission|allow|grant|purchase|send|save|edit""", RegexOption.IGNORE_CASE)
        // Page names, not applications or package identifiers. Match entire
        // captions in either language. Do not translate arbitrary user data.
        private val launchNames = listOf(
            "时钟|時鐘|clock", "设置|設定|設置|settings", "日历|日曆|calendar",
            "计算器|計算機|calculator", "天气|天氣|weather", "相册|相簿|gallery",
            "照片|photos", "文件|檔案|files", "通讯录|聯絡人|contacts",
        ).map { it.split('|').toSet() }
        private val pages = listOf(
            "秒表|碼錶|stopwatch", "电池|電池|battery", "电量|電量|battery level",
            "计时器|計時器|timer", "闹钟|鬧鐘|alarm|alarms", "时钟|時鐘|clock",
            "存储|存储空间|儲存空間|storage", "显示|顯示|display", "通知|notifications",
            "关于手机|關於手機|about phone", "关于|關於|about", "概览|概覽|overview",
            "周视图|週視圖|week|week view", "月视图|月視圖|month|month view", "日视图|日視圖|day|day view",
            "日历|日曆|calendar", "收藏|收藏夹|收藏夾|favorites|favourites", "历史记录|歷史記錄|history",
            "统计|統計|statistics", "详情|詳情|details", "首页|首頁|home", "设置|設定|settings",
        ).map { it.split('|').toSet() }
        private val open = Regex("""(?:(?:请)?(?:帮我)?(?:在(?:手机|虚拟屏|手机虚拟屏)上)?(?:打开|进入|启动) *|(?:please +)?(?:open|launch) +)([\p{L}\p{N}][\p{L}\p{N} ._-]{0,47})""", RegexOption.IGNORE_CASE)
        private val invalidApp = Regex("""打开|进入|启动|不要|以及|然后|并|或|和|与|切换|查看|\b(?:and|or|then|open|launch|switch|not)\b""", RegexOption.IGNORE_CASE)
        private val navigate = Regex("""(?:切换到|切到|看看|看下|查看|点进|进入|转到|(?:switch to|go to|view|show|inspect) +(?:the +)?)(.+)""", RegexOption.IGNORE_CASE)
        private val suffix = Regex("""(?:详情页面|详情页|页面|页签|标签页|视图|选项卡|页| (?:tab|page|screen|view))$""", RegexOption.IGNORE_CASE)
        private val readOnly = Regex("""(?:仅|只)(?:查看|看|读)|read[ -]only|view only""", RegexOption.IGNORE_CASE)
        private val restriction = Regex("""(?:不要|不|别|勿)(?:启动计时|开始计时|播放音乐|播放|操作|改设置|更改设置|修改设置|修改|点击其他按钮)|(?:don't|do not) (?:start (?:the )?timer|change (?:any )?settings|play music)""", RegexOption.IGNORE_CASE)
        private val question = Regex("""(?:告诉我|读出|读取|报告|显示|看看|请告诉我|(?:tell me|read|report|show me) +)[\p{L}\p{N} %％]{1,64}""", RegexOption.IGNORE_CASE)
        private val extra = Regex("""打开|进入|启动|点击|操作|播放|关闭|修改|更改|设置为|切换|发送|删除|授权|提交|同意|支付|安装|退出|然后|并|不要|禁止|\b(?:open|launch|switch|set|change|tap|click|start|play|send|delete|confirm|then|never|not)\b""", RegexOption.IGNORE_CASE)
        private val separator = Regex(""" *[，,。；;] *|\. +| +and +(?=switch to |go to |view |tell me |report |read )""", RegexOption.IGNORE_CASE)

        // A bare page request needs no command syntax or mode switch. Only complete
        // page names are eligible. Leave every unrecognized clause to the ordinary CLI.
        private val joinedPage = Regex("""^((?:请)?(?:帮我)?(?:在手机上)?打开[\p{L}\p{N}._-]{1,40}?)(切换到|切到|点进|进入|转到|查看|里的|的)([\p{L}\p{N}]{1,24})$""")
        private val simpleReading = Regex("""(?:告诉我|读出|看看|看下|显示|报告)(?:当前|现在的?)?(?:读数|电量|电量百分比|剩余空间|可用空间|亮度|有哪些选项|页面内容|版本号|时间|日期)|(?:tell me|read|report|show me) (?:the )?(?:reading|time|level|percentage|version|options)""",RegexOption.IGNORE_CASE)

        // Offline language aliases only. Neither package names nor input coordinates
        // come from this dictionary. An unknown phrase stays with the full CLI.
        private val features = mapOf("秒表" to "时钟", "计时器" to "时钟", "闹钟" to "时钟",
            "电池" to "设置", "存储空间" to "设置", "关于手机" to "设置")
        private val shortPage = Regex("""(?:请)?(?:帮我)?(?:在(?:手机|虚拟屏|手机虚拟屏)上)?打开 *(?:一个|个)? *([\p{L}]{2,12})""")
        private val explicitApp = Regex("""(?:请)?(?:帮我)?在(?:手机|虚拟屏|手机虚拟屏)上(?:打开|启动) *([\p{L}\p{N}][\p{L}\p{N} ._-]{0,47})""")
        private val unrelated = Regex("""搜索|看看|读取|告诉我|切到|转到|的|点击|支付|付款|发给|下单|开始|先|再|取消|禁止|关闭|停止|允许|授权|执行|安装|删除|登录|截图|上传|下载|打开|启动|进入|修改|发送|[一]?个|\b(?:run|send|show|search|click|start|stop|buy)\b""", RegexOption.IGNORE_CASE)

        private fun singleTarget(text: String): SkydiveReadNavigation? {
            val feature = shortPage.matchEntire(text)?.groupValues?.get(1)
            val host = features[feature]
            if (host != null && feature != null) {
                val labels = pages.single { feature in it }
                return SkydiveReadNavigation(host, labels, "已打开$feature。", implied = true)
            }
            // Arbitrary app labels require an explicit phone request. A desktop file
            // or project command must not become an Android launch.
            val name = explicitApp.matchEntire(text)?.groupValues?.get(1)?.trim()
                ?: open.matchEntire(text)?.groupValues?.get(1)?.trim()?.takeIf { label ->
                    text.contains("打开") && launchNames.any { label.lowercase() in it }
                } ?: return null
            if (invalidApp.containsMatchIn(name) || unrelated.containsMatchIn(name) || name.endsWith(".")) return null
            return SkydiveReadNavigation(name, emptySet(), "已打开$name。")
        }

        fun parse(text: String?): SkydiveReadNavigation? {
            val clean = text?.trim()?.trimEnd('。', '.', '!', '！') ?: return null
            if (clean.length !in 3..384 || clean.any(Char::isISOControl)) return null
            val segments = clean.split(separator)
            val joined = joinedPage.matchEntire(segments.first())
            val parts = if (joined == null) segments else
                listOf(joined.groupValues[1], "查看" + joined.groupValues[3]) + segments.drop(1)
            if (parts.size == 1) return singleTarget(clean)
            if (parts.size !in 2..5) return null
            val app = open.matchEntire(parts[0])?.groupValues?.get(1)?.trim() ?: return null
            if (invalidApp.containsMatchIn(app)) return null
            val page = navigate.matchEntire(parts[1])?.groupValues?.get(1)?.trim()?.lowercase() ?: return null
            val labels = pages.singleOrNull { page in it } ?: pages.singleOrNull { page.replace(suffix, "") in it } ?: return null
            val rest = parts.drop(2)
            if (rest.isEmpty() && clean.contains("打开") && !parts[1].startsWith("查看") &&
                !parts[1].startsWith("看看") && !parts[1].startsWith("看下"))
                return SkydiveReadNavigation(app, labels, "已打开$app，已进入$page。")
            if (rest.isEmpty() || rest.size == 1 && simpleReading.matches(rest.single()))
                return SkydiveReadNavigation(app, labels)
            if (rest.count(readOnly::matches) != 1 || rest.count(restriction::matches) > 1 ||
                rest.count(question::matches) > 1 || !rest.all {
                    readOnly.matches(it) || restriction.matches(it) || question.matches(it) && !extra.containsMatchIn(it)
                }) return null
            return SkydiveReadNavigation(app, labels)
        }
    }
}
