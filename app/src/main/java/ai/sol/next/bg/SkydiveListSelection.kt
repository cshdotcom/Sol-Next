// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/**
 * A bounded, non-submitting selection in an already visible native file list.
 * This verifier never launches an app, enters a directory or dispatches input.
 * The caller pins the original user turn, window and display, and owns input.
 */
internal class SkydiveListSelection private constructor(
    val app: String,
    val folder: String,
    val suffix: String?,
    val prefix: String?,
    val count: Int,
    private val currentOnly: Boolean,
    private val fromStart: Boolean,
) {
    sealed interface Step {
        data class Tap(val item: UiItem, val longPress: Boolean, val label: String) : Step
        data object Scroll : Step
        data object Done : Step
        data class Stop(val reason: String) : Step
    }
    enum class Receipt { WAIT, STOP, COMMITTED }

    companion object {
        const val MAX_COUNT = 1200
        private val systemFiles = setOf("com.android.documentsui", "com.google.android.documentsui")
        private val downloads = setOf("Downloads", "Download", "下载", "下载内容")
        private val fileSize = Regex("""(?:^|[,，\s])[0-9]+(?:[.,][0-9]+)?[\s\u00A0\u202F]*(?:[kmgt]?i?B|字节)(?:$|[,，\s])""", RegexOption.IGNORE_CASE)
        private val counter = Regex("""(?:([1-9][0-9]{0,3}) +(?:items? +)?selected|已选(?:择|中)? *([1-9][0-9]{0,3}) *(?:个文件|个项目|项|个)?|([1-9][0-9]{0,3}) *(?:项|个)?已选(?:择|中)?)""", RegexOption.IGNORE_CASE)
        private val request = Regex(
            """(?:请)?(?:帮我)?(?:在(?:手机)?虚拟屏(?:上)?)?(?:打开|进入|在) *(文件管理器|系统文件管理器|系统文件|文件|Files)""" +
                """(?:[，,] *在?|(?:里|中)的?| +|(?=当前(?:已)?打开的)) *(当前(?:已)?打开的)? *([「“]?[\p{L}\p{N}_. -]{1,64}?[」”]?) *(?:文件夹|目录)(?:中|里|下)?""" +
                """[，,]? *(?:按(?:当前|显示)?顺序)?(?:只)?(?:选中|勾选|选择) *(前)? *([1-9][0-9]{0,3}) *个 *""" +
                """(.+?) *[，,] *(?:不提交|不要提交|不确认|不发送|仅选中|只选中)"""
        )
        private val extension = Regex(
            """(?:(?:扩展名|后缀)(?:为|是) *)?[「“]?(\.[a-zA-Z0-9]{1,12})[」”]? *(?:的)?文件"""
        )
        private val starts = Regex(
            """(?:文件名|名称)?以 *[「“]?([\p{L}\p{N}_.-]{1,48})[」”]? *开头的文件"""
        )
        private val forbidden = Regex(
            """全选|全部|所有|提交|删除|移除|上传|发送|分享|复制|移动|粘贴|重命名|新建|保存|剪切|打开|进入|执行|安装|授权|启动|允许|付款|支付|取消|不选|不要|然后|再选|并且|同时|或者"""
        )

        fun parse(text: String?): SkydiveListSelection? {
            if (text == null || text.length !in 1..256 || text.any { it.isISOControl() }) return null
            val match = request.matchEntire(text.trim().removeSuffix("。").removeSuffix(".")) ?: return null
            val (app, current, directory, first, number, selector) = match.destructured
            val raw = directory.trim()
            val folder = when {
                raw.startsWith('「') && raw.endsWith('」') || raw.startsWith('“') && raw.endsWith('”') ->
                    raw.substring(1, raw.length - 1).takeIf { it == it.trim() } ?: return null
                raw.any { it in "「」“”" } -> return null
                else -> raw
            }
            val count = number.toIntOrNull()?.takeIf { it in 1..MAX_COUNT } ?: return null
            if (folder.isBlank() || folder.startsWith('.') || ".." in folder ||
                forbidden.containsMatchIn(folder) || forbidden.containsMatchIn(selector)) return null
            val suffix = extension.matchEntire(selector)?.groupValues?.get(1)
            val prefix = starts.matchEntire(selector)?.groupValues?.get(1)
            if ((suffix == null) == (prefix == null) || prefix?.startsWith('.') == true) return null
            return SkydiveListSelection(app, folder, suffix, prefix, count, current.isNotEmpty(), first.isNotEmpty())
        }
    }

    fun isSupportedPackage(pkg: String): Boolean = pkg in systemFiles

    fun start(read: ScreenRead, expectedPackage: String): Session? {
        if (!native(read, expectedPackage) || fromStart && !atStart(read)) return null
        return Session(read).takeIf { it.ready }
    }

    private fun native(read: ScreenRead, expectedPackage: String): Boolean =
        read.displayId > 0 && read.width > 1 && read.height > 1 && read.pkg == expectedPackage &&
            expectedPackage in systemFiles && (read.shellWindowId == null || read.shellWindowId >= 0) &&
            !read.hasCanvasSurface && !read.hasWebView && !read.translatedRoot && read.items.isNotEmpty() &&
            read.items.none { it.editable || it.isWebView || it.isPassword || it.role == "ocr" || it.visual != null }

    private fun UiItem.contains(child: UiItem): Boolean =
        leftPx <= child.leftPx && topPx <= child.topPx && rightPx >= child.rightPx && bottomPx >= child.bottomPx

    private fun UiItem.tappable(read: ScreenRead): Boolean {
        if (!enabled || !clickable || checkable || scrollable || leftPx < 0 || topPx < 0 ||
            rightPx > read.width || bottomPx > read.height || rightPx - leftPx < 12 || bottomPx - topPx < 12 ||
            nx !in 0..999 || ny !in 0..999) return false
        val x = nx * (read.width - 1L) / 999
        val y = ny * (read.height - 1L) / 999
        if (kotlin.math.abs(2 * x - leftPx - rightPx) > 10 || kotlin.math.abs(2 * y - topPx - bottomPx) > 10) return false
        return read.items.none { other ->
            other !== this && (other.clickable || other.checkable || other.resId == "action_bar_title") &&
                x >= other.leftPx && x < other.rightPx && y >= other.topPx && y < other.bottomPx
        }
    }

    private fun UiItem.title(): Boolean =
        className.endsWith("TextView") && enabled && !clickable && !scrollable && !checkable &&
            label.isNotBlank() && label.length < 96 && hint.isBlank() && leftPx < rightPx && topPx < bottomPx

    /** Breadcrumbs collapse during scrolling. A native toolbar title remains behind action mode. */
    private fun inDirectory(read: ScreenRead, name: String): Boolean {
        val crumbs = read.items.filter { it.resId == "breadcrumb_text" }
        if (crumbs.isNotEmpty() && crumbs.last().label != name) return false
        val title = read.items.singleOrNull {
            it.resId.isEmpty() && it.title() && it.label == name && it.topPx < read.height / 3
        }
        return title != null || crumbs.lastOrNull()?.let { it.title() && it.label == name } == true
    }

    /** The list extends under the app bar even on the first page. An expanded breadcrumb,
     * complete list header and unobscured first row must agree. Never assume the restored
     * viewport is the start merely because the right toolbar title is still on screen. */
    private fun atStart(read: ScreenRead): Boolean {
        val crumb = read.items.lastOrNull { it.resId == "breadcrumb_text" } ?: return false
        val header = read.items.singleOrNull { it.resId == "header_title" } ?: return false
        val first = read.items.filter { it.resId == "item_root" }.minByOrNull { it.topPx } ?: return false
        if (crumb.label != folder || !crumb.title() || !header.title() ||
            crumb.topPx < 0 || crumb.bottomPx > header.topPx || header.bottomPx > first.topPx ||
            first.topPx - header.bottomPx > first.bottomPx - first.topPx) return false
        return read.items.any { it.resId == "title" && first.contains(it) && it.title() }
    }

    /** The only navigation supported is a unique, compact folder inside Downloads.
     * Normal document cards have a thumbnail and/or size metadata, never this shape. */
    fun folderTarget(read: ScreenRead, expectedPackage: String): UiItem? {
        if (currentOnly || !native(read, expectedPackage) || folder in downloads ||
            read.items.any { it.resId == "action_bar_title" || it.resId == "action_mode_close_button" }) return null
        val parent = read.items.lastOrNull { it.resId == "breadcrumb_text" }?.label ?: return null
        if (parent !in downloads || !inDirectory(read, parent) ||
            read.items.count { it.resId == "breadcrumb_text" } != 1) return null
        val title = read.items.singleOrNull { it.resId == "title" && it.label.equals(folder, ignoreCase = true) }
            ?.takeIf { it.title() && it.label == folder && !it.selected } ?: return null
        val root = read.items.singleOrNull { it.resId == "item_root" && it.contains(title) } ?: return null
        val h = root.bottomPx - root.topPx
        if (!root.tappable(read) || root.selected || root.className.substringAfterLast('.') !in setOf("CardView", "LinearLayout") ||
            root.rightPx - root.leftPx < h * 2 || kotlin.math.abs(title.topPx + title.bottomPx - root.topPx - root.bottomPx) > h / 4 ||
            read.items.any { it !== title && root.contains(it) && it.resId in setOf("title", "details", "metadata", "date") }) return null
        return root
    }

    private data class Row(val name: String, val item: UiItem, val titleSelected: Boolean, val file: Boolean) {
        val key = name.lowercase()
        val mixed get() = titleSelected != item.selected
    }

    private data class Page(val list: UiItem?, val rows: List<Row>, val total: Int) {
        fun sameLayout(other: Page): Boolean {
            if (rows.size != other.rows.size || list?.copy(id = other.list?.id ?: -1) != other.list) return false
            return rows.indices.all {
                val a = rows[it]
                val b = other.rows[it]
                a.name == b.name && a.file == b.file &&
                    a.item.copy(id = b.item.id, selected = b.item.selected) == b.item
            }
        }
        fun sameState(other: Page): Boolean = total == other.total && sameLayout(other) &&
            rows.indices.all { i -> rows[i].item.selected == other.rows[i].item.selected &&
                rows[i].titleSelected == other.rows[i].titleSelected }
    }

    /** Read unmerged nodes. An expired RecyclerView id or a global count alone is never evidence. */
    private fun page(read: ScreenRead): Page? {
        if (!inDirectory(read, folder)) return null
        // A short list is not scrollable. Android can omit its passive container from the
        // projected tree. In that case require a complete top page with all targets present.
        val lists = read.items.filter { it.resId == "dir_list" }
        if (lists.size > 1) return null
        val list = lists.singleOrNull()
        if (list != null && (!list.enabled || list.className.substringAfterLast('.') !in setOf("GridView", "ListView", "RecyclerView") ||
            list.leftPx < 0 || list.topPx < 0 || list.rightPx > read.width || list.bottomPx > read.height ||
            list.rightPx <= list.leftPx || list.bottomPx <= list.topPx)) return null
        val scrollable = list?.scrollable == true
        if (!scrollable && (!atStart(read) || read.items.any { it.scrollable && it !== list && it.resId != "breadcrumb" && it.resId != "horizontal_breadcrumb" })) return null
        val counters = read.items.filter { it.resId == "action_bar_title" }
        val total = when (counters.size) {
            0 -> if (read.items.any { it.resId == "action_mode_close_button" }) return null else 0
            1 -> {
                val label = counters.single().takeIf { it.title() } ?: return null
                counter.matchEntire(label.label)?.groupValues?.drop(1)?.singleOrNull { it.isNotEmpty() }
                    ?.toIntOrNull() ?: return null
            }
            else -> return null
        }
        val roots = read.items.filter { it.resId == "item_root" }.sortedWith(compareBy({ it.topPx }, { it.leftPx }))
        val titles = read.items.filter { it.resId == "title" }
        val details = read.items.filter { it.resId == "metadata" || it.resId == "details" }
        val rows = ArrayList<Row>(roots.size)
        val keys = HashSet<String>()
        for ((i, root) in roots.withIndex()) {
            if (list?.contains(root) == false || root.leftPx < 0 || root.topPx < 0 ||
                root.rightPx > read.width || root.bottomPx > read.height ||
                !root.enabled || !root.clickable || root.checkable || root.scrollable ||
                root.className.substringAfterLast('.') !in setOf("LinearLayout", "CardView")) return null
            val inside = titles.filter { root.contains(it) }
            // Partial rows at the edge may expose no filename at all. Never use their coordinates.
            if (inside.isEmpty() && list != null && scrollable &&
                (root.topPx <= list.topPx + 1 || root.bottomPx >= list.bottomPx - 1)) continue
            val title = inside.singleOrNull()?.takeIf { it.title() } ?: return null
            if (!keys.add(title.label.lowercase()) || title.label.any { it.isISOControl() || it == '/' || it == '\\' } ||
                title.label.contains('…') || title.label.contains("...")) return null
            val detail = details.singleOrNull { root.contains(it) }
            val file = detail != null && detail.title() && fileSize.containsMatchIn(detail.label)
            // Preserve partially visible names as scroll anchors, but do not click without evidence of a file.
            if (!scrollable && (!file || root.bottomPx >= (list?.bottomPx ?: read.height) - 1 || !root.tappable(read))) return null
            if (!file && matches(title.label) && list != null &&
                root.bottomPx < list.bottomPx - 1 && root.topPx > list.topPx + 1) return null
            if (i > 0 && roots[i - 1].let { it.bottomPx > root.topPx && it.rightPx > root.leftPx && it.leftPx < root.rightPx }) return null
            rows += Row(title.label, root, title.selected, file)
        }
        if (rows.isEmpty() || rows.size != titles.size ||
            !scrollable && rows.count { matches(it.name) && it.file } < count) return null
        return Page(list, rows, total)
    }

    private fun matches(label: String): Boolean =
        suffix?.let { label.endsWith(it) && label.length > it.length } ?: label.startsWith(requireNotNull(prefix))

    inner class Session internal constructor(private val initial: ScreenRead) {
        private var anchor = page(initial)
        private val committed = HashSet<String>()
        private val visited = anchor?.rows?.mapTo(HashSet()) { it.key } ?: hashSetOf()
        private var lastTap: UiItem? = null
        private var scrolled = false
        private var waiting = false
        private var pending: Step? = null
        private var moved: Page? = null
        private var failed = false
        internal val ready = anchor?.let { it.total == 0 && it.rows.none { row -> row.mixed || row.item.selected } } == true
        val verified: Int get() = committed.size
        // Scrolling from a grid gutter can clear Android's action mode. Start inside
        // a verified row and retain a full row as an anchor on the next page.
        fun scrollPath(read: ScreenRead): IntArray? {
            if (pending != Step.Scroll || waiting || failed || !valid(read)) return null
            // Check hit occlusion against objects from this exact preflight tree.
            val view = page(read) ?: return null
            if (anchor?.sameState(view) != true) return null
            val area = view.list ?: return null
            val candidates = view.rows.filter { row ->
                row.file && row.item.nb < area.nb && row.item.nt > area.nt &&
                    row.item.tappable(read) && row.item.ny - area.nt >= 280
            }
            val bottom = candidates.maxOfOrNull { it.item.nb } ?: return null
            val row = candidates.filter { it.item.nb == bottom }.maxByOrNull {
                kotlin.math.abs(it.item.nx - (lastTap?.nx ?: area.nx))
            }?.item ?: return null
            val start = minOf(area.nb - 30, row.nb - (row.nb - row.nt) / 6)
            val stop = maxOf(area.nt + 55, start - minOf(610, (area.nb - area.nt) * 7 / 10))
            if (start - stop < 180 || start !in row.nt + 1 until row.nb || stop !in 0..999 ||
                start !in 0..999 || row.nx !in 0..999) return null
            return intArrayOf(row.nx, start, row.nx, stop)
        }

        // Android GestureDetector may treat a nearby DOWN as a second tap, even
        // when the new gesture subsequently moves. Only fence close neighbours.
        fun nearLastTap(nx: Int, ny: Int, slop: Int): Boolean {
            val last = lastTap ?: return false
            val dx = (nx - last.nx) * (initial.width - 1.0) / 999
            val dy = (ny - last.ny) * (initial.height - 1.0) / 999
            val radius = slop.toDouble() + 4
            return dx * dx + dy * dy <= radius * radius
        }

        private fun valid(read: ScreenRead) = native(read, initial.pkg) &&
            read.displayId == initial.displayId && read.width == initial.width && read.height == initial.height &&
            read.shellWindowId == initial.shellWindowId

        private fun stop(reason: String): Step.Stop {
            failed = true
            return Step.Stop(reason)
        }

        private fun reject(): Receipt {
            failed = true
            return Receipt.STOP
        }

        /** May be called twice for a fresh preflight under the input lock. Once a tap is sent,
         * only accept() is legal until it commits. Never recover by repeating an uncertain input. */
        fun next(read: ScreenRead): Step {
            if (failed || !ready || waiting || !valid(read)) return stop("文件选择环境已变化")
            val view = page(read) ?: return stop("无法确认目录和文件列表")
            if (view.total != verified || anchor?.sameState(view) != true) return stop("选择状态或列表位置已变化")
            if (verified == 0 && fromStart && !scrolled && !atStart(read))
                return stop("无法核对目录起始位置")
            if (verified == count) return Step.Done
            val row = view.rows.firstOrNull { matches(it.name) && !it.item.selected }
            val toolbarBottom = read.items.maxOfOrNull {
                if (it.resId == "action_mode_close_button" || it.resId == "action_bar_title" ||
                    it.resId == "header_title") it.bottomPx else 0
            } ?: 0
            val next = when {
                row == null -> if (view.list?.scrollable == true) Step.Scroll else return stop("当前页面没有足够的文件")
                !row.file && view.list?.scrollable == true && row.item.bottomPx >= view.list.bottomPx - 1 -> Step.Scroll
                !row.file || row.key in committed || (row.item.topPx + row.item.bottomPx) / 2 <= toolbarBottom ||
                    !row.item.tappable(read) -> return stop("无法唯一确认文件行")
                else -> Step.Tap(row.item, verified == 0, row.name)
            }
            pending = next
            return next
        }

        fun accept(before: ScreenRead, after: ScreenRead): Receipt {
            if (failed || !ready || !valid(before) || !valid(after)) return reject()
            val old = anchor ?: return reject()
            val prior = page(before) ?: return reject()
            if (!old.sameState(prior)) return reject()
            val op = pending ?: return reject()
            waiting = true
            val now = page(after) ?: return reject()
            when (op) {
                is Step.Tap -> {
                    if (now.total !in verified..verified + 1 || !old.sameLayout(now)) return reject()
                    val changed = now.rows.singleOrNull { it.name == op.label } ?: return reject()
                    if (changed.key in committed || now.rows.any { row ->
                        row !== changed && (row.mixed || row.item.selected != (row.key in committed))
                    }) return reject()
                    if (now.total == verified || changed.mixed || !changed.item.selected) return Receipt.WAIT
                    if (!committed.add(changed.key)) return reject()
                    lastTap = op.item
                }
                Step.Scroll -> {
                    if (now.total != verified || now.rows.any { it.mixed || it.item.selected != (it.key in committed) }) return reject()
                    if (old.sameState(now)) {
                        moved = null
                        return Receipt.WAIT
                    }
                    // Wait out inertial motion. Newly exposed names must follow the prior suffix.
                    if (moved?.sameState(now) != true) {
                        moved = now
                        return Receipt.WAIT
                    }
                    val overlap = old.rows.indexOfFirst { it.name == now.rows.first().name }
                    if (overlap < 0) return reject()
                    val kept = old.rows.drop(overlap)
                    if (kept.size > now.rows.size || kept.indices.any { kept[it].name != now.rows[it].name }) return reject()
                    if (kept.size == now.rows.size && !kept.indices.any { !kept[it].file && now.rows[it].file }) return reject()
                    for (row in now.rows.drop(kept.size)) if (!visited.add(row.key)) return reject()
                    scrolled = true
                    lastTap = null
                }
                else -> return reject()
            }
            anchor = now
            pending = null
            moved = null
            waiting = false
            return Receipt.COMMITTED
        }
    }
}
