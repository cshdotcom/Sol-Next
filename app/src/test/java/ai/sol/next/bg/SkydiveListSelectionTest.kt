// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveListSelection.Receipt
import ai.sol.next.bg.SkydiveListSelection.Step
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveListSelectionTest {
    private val pkg = "com.google.android.documentsui"
    private val order = "打开文件，在 release-notes 文件夹按顺序选中前 2 个 .md 文件，不提交。"
    private val task = requireNotNull(SkydiveListSelection.parse(order))
    private fun node(id: String, text: String, y: Int, height: Int = 30, cls: String = "TextView",
                     selected: Boolean = false, clickable: Boolean = false, left: Int = 0, right: Int = 999) =
        UiItem(y, if (clickable) "item" else "txt", text, "", id, "android.widget.$cls",
            left, y, right, y + height, (left + right) / 2, y + height / 2, left, y, right, y + height,
            clickable, false, false, false, id == "dir_list", false, false, false, selected = selected)

    private fun screen(names: List<String> = listOf("a.md","b.md","c.txt"), chosen: Set<String> = emptySet(),
                       total: Int = chosen.size, grid: Boolean = false, showCrumb: Boolean = true): ScreenRead {
        val items = buildList {
            add(node("", "release-notes", 20))
            if (showCrumb) add(node("breadcrumb_text", "release-notes", 90))
            add(node("header_title", "Files in release-notes", 145))
            if (total > 0) add(node("action_bar_title", "$total selected", 20))
            add(node("dir_list", "", 140, 850, "GridView"))
            for ((i,name) in names.withIndex()) {
                val top = 200 + (if (grid) i / 2 else i) * 200
                val left = if (grid && i % 2 == 1) 500 else 0
                val right = if (grid) left + 480 else 999
                val marked = name in chosen
                add(node("item_root", "", top, 190, if (grid) "CardView" else "LinearLayout", marked, true, left, right))
                add(node("title", name, top + 40, selected = marked, left = left, right = right))
                add(node(if (grid) "details" else "metadata", "8.10 kB", top + 110, selected = marked, left = left, right = right))
            }
        }
        return ScreenRead(3, pkg, 1000, 1000, items, hasWebView = false, sparse = false, formattedTree = "", shellWindowId = 8)
    }

    private fun ScreenRead.edit(id: String, transform: (UiItem) -> UiItem) =
        copy(items = items.map { if (it.resId == id) transform(it) else it })

    @Test fun acceptsOnlyExplicitBoundedFileSelection() {
        assertEquals("文件", task.app)
        assertEquals("release-notes", task.folder)
        assertEquals(".md", task.suffix)
        assertEquals(210, SkydiveListSelection.parse(order.replace(" 2 ", " 210 "))?.count)
        val byName = requireNotNull(SkydiveListSelection.parse(
            "在文件管理器当前打开的 release-notes 目录，按顺序选中前 2 个文件名以 v 开头的文件，不提交"))
        assertEquals("v", byName.prefix)
        assertNull(byName.suffix)
        val view = screen(listOf("note.md", "v001.txt", "v002.txt"))
        assertEquals("v001.txt", (byName.start(view,pkg)?.next(view) as Step.Tap).label)
        for (bad in listOf("不要$order", order+"然后删除", order.replace("不提交","并发送"),
            order.replace("文件，在","相册，在"), order.replace("选中前","全选"), order.replace(" 2 "," 0 "),
            order.replace(" 2 "," 1201 "), order.replace(" 2 "," 全部 "), order.replace("不提交。",""),
            order.replace(".md","*"), order.replace(".md",".md 或 .txt"), order.replace("文件夹","文件夹，先复制"),
            order.replace("release-notes","../notes"),order.replace("release-notes","x，然后删除"),
            order.replace(" 2 "," 2\n "))) assertNull(bad, SkydiveListSelection.parse(bad))
    }

    @Test fun firstNRequiresVisibleTopOfTheRequestedDirectory() {
        val a = screen()
        assertNotNull(task.start(a,pkg))
        assertNull(task.start(screen(showCrumb=false),pkg))
        val session = requireNotNull(task.start(a,pkg))
        assertTrue(session.next(screen(showCrumb=false)) is Step.Stop)
        assertNull(task.start(a.copy(items=a.items.filterNot { it.resId=="header_title" }),pkg))
        assertNull(task.start(a.edit("header_title") { it.copy(bottomPx=210) },pkg))
        assertNull(task.start(a.edit("breadcrumb_text") { it.copy(bottomPx=155) },pkg))
        assertNull(task.start(a.copy(shellWindowId=-1),pkg))
        assertNull(task.start(a.copy(pkg=" $pkg "),pkg))
        assertNull(task.start(a.copy(items=listOf(node("item_root","",141,30,"LinearLayout",clickable=true))+a.items),pkg))
    }

    @Test fun chineseDirectoryNamesStayLiteralAndCurrentDirectoryDoesNotNavigate() {
        val goal = "在文件管理器当前打开的「旅行 记录」目录，按当前顺序选中前 2 个 .md 文件，不提交。"
        val local = requireNotNull(SkydiveListSelection.parse(goal))
        assertEquals("旅行 记录", local.folder)
        assertEquals("当前资料", SkydiveListSelection.parse(order.replace("release-notes","当前资料"))?.folder)
        assertNull(SkydiveListSelection.parse(order.replace("文件，在 ", "文件助手")))
        val read = screen().edit("") { it.copy(label="旅行 记录") }
            .edit("breadcrumb_text") { it.copy(label="旅行 记录") }
            .edit("header_title") { it.copy(label="旅行 记录中的文件") }
        assertNotNull(local.start(read,pkg))
        assertNull(local.start(read.edit("breadcrumb_text") { it.copy(label="旅行记录") },pkg))
        assertNull(SkydiveListSelection.parse(goal.replace("」","”")))
        assertNull(SkydiveListSelection.parse(goal.replace("「旅","「 旅")))
        val folder = node("item_root","",350,100,"CardView",clickable=true,left=50,right=450)
        val title = node("title","旅行 记录",390,20,left=150,right=390)
        val downloads = read.copy(items=listOf(node("breadcrumb_text","下载",60),title,folder))
        assertNull(local.folderTarget(downloads,pkg))
    }

    @Test fun onlyAnUnambiguousFolderInDownloadsMayBeEntered() {
        val title = node("title", "release-notes", 390, 20, left = 150, right = 390)
        val folder = node("item_root", "", 350, 100, "CardView", clickable = true, left = 50, right = 450)
        val root = screen().copy(items = listOf(node("breadcrumb_text", "Downloads", 60), title, folder))
        assertEquals(folder, task.folderTarget(root,pkg))
        assertNull(task.folderTarget(root.copy(items = root.items+title),pkg))
        assertNull(task.folderTarget(root.copy(items = root.items+node("details","3 kB",410,20,left=200,right=300)),pkg))
        assertNull(task.folderTarget(root.edit("breadcrumb_text") { it.copy(label = "Home") },pkg))
        assertNull(task.folderTarget(root,pkg+".other"))
    }

    @Test fun shortListsRequireFullVisibleEvidenceAndNeverScroll() {
        val full = screen()
        fun short(view: ScreenRead, omitted: Boolean): ScreenRead = if (omitted) {
            view.copy(items=view.items.filterNot { it.resId=="dir_list" })
        } else view.edit("dir_list") { it.copy(scrollable=false) }
        for (omitted in listOf(false,true)) {
            val a = short(full,omitted)
            val b = short(screen(chosen=setOf("a.md")),omitted)
            val c = short(screen(chosen=setOf("a.md","b.md")),omitted)
            val s = requireNotNull(task.start(a,pkg))
            assertEquals("a.md",(s.next(a) as Step.Tap).label)
            assertEquals(Receipt.COMMITTED,s.accept(a,b))
            assertEquals("b.md",(s.next(b) as Step.Tap).label)
            assertEquals(Receipt.COMMITTED,s.accept(b,c))
            assertEquals(Step.Done,s.next(c))
            assertNull(task.start(short(screen(listOf("a.md","b.txt")),omitted),pkg))
            assertNull(task.start(short(screen(showCrumb=false),omitted),pkg))
            assertNull(task.start(a.edit("metadata"){it.copy(label="")},pkg))
            assertNull(task.start(a.edit("item_root"){it.copy(bottomPx=1000)},pkg))
        }
    }

    @Test fun bindsDisplayWindowFolderAndNativeRows() {
        val a = screen()
        assertNull(task.start(a,pkg+".fake"))
        for ((index,bad) in listOf(a.copy(displayId=0),a.copy(pkg="bad.app"),a.copy(hasWebView=true),a.copy(hasCanvasSurface=true),
            a.copy(translatedRoot=true),a.copy(items=a.items+node("title","a.md",240)),
            a.edit("breadcrumb_text") { it.copy(label="different") },
            a.edit("item_root") { it.copy(enabled=false) },
            a.edit("metadata") { it.copy(label="Folder") },
            a.edit("title") { it.copy(isPassword=true) },screen(listOf("a.md","A.md")),
            screen(chosen=setOf("a.md"))).withIndex()) assertNull("case $index", task.start(bad,bad.pkg))
        val s = requireNotNull(task.start(a,pkg))
        val tap = s.next(a) as Step.Tap
        assertEquals("a.md",tap.label)
        assertTrue(tap.longPress)
        assertTrue(s.next(a.copy(shellWindowId=10)) is Step.Stop)
        assertTrue(s.next(a) is Step.Stop)
        assertEquals(0,s.verified)
    }

    @Test fun oneReceiptPerFileForRowsAndCards() {
        for (grid in listOf(false,true)) {
            val a = screen(grid=grid)
            val b = screen(chosen=setOf("a.md"),grid=grid)
            val c = screen(chosen=setOf("a.md","b.md"),grid=grid)
                .edit("action_bar_title") { it.copy(label="已选择 2 项") }
            val s = requireNotNull(task.start(a,pkg))
            assertEquals("a.md",(s.next(a) as Step.Tap).label)
            assertEquals(Receipt.WAIT,s.accept(a,a))
            assertEquals(Receipt.WAIT,s.accept(a,screen(total=1,grid=grid)))
            assertEquals(0,s.verified)
            assertEquals(Receipt.COMMITTED,s.accept(a,b))
            val tap = s.next(b) as Step.Tap
            assertEquals("b.md",tap.label)
            assertFalse(tap.longPress)
            assertEquals(Receipt.COMMITTED,s.accept(b,c))
            assertEquals(2,s.verified)
            assertEquals(Step.Done,s.next(c))
        }
    }

    @Test fun neverRetriesOrCountsWrongOrUnsupportedSelection() {
        val a = screen()
        val b = screen(chosen=setOf("a.md"))
        for (wrong in listOf(b.copy(displayId=9),b.copy(pkg="bad.app"),b.copy(shellWindowId=10),b.copy(width=1100),
            screen(chosen=setOf("b.md")),screen(chosen=setOf("a.md","b.md")),screen(chosen=setOf("a.md","b.md"),total=1),
            b.copy(items=b.items+node("action_bar_title","1 selected",20)),b.edit("title"){it.copy(label="b.md")},
            b.edit("action_bar_title"){it.copy(label="1 of 10")}, b.edit("item_root"){it.copy(nx=10)})) {
            val s = requireNotNull(task.start(a,pkg))
            assertTrue(s.next(a) is Step.Tap)
            assertEquals(Receipt.STOP,s.accept(a,wrong))
            assertTrue(s.next(a) is Step.Stop)
            assertEquals(0,s.verified)
        }
        for (incomplete in listOf(screen(total=1),b.edit("title"){it.copy(selected=false)},a)) {
            val s = requireNotNull(task.start(a,pkg))
            s.next(a)
            assertEquals(Receipt.WAIT,s.accept(a,incomplete))
            assertTrue(s.next(a) is Step.Stop)
            assertEquals(0,s.verified)
        }
    }

    @Test fun scrollingDoesNotCountAndNeedsStableForwardOverlap() {
        val a = screen(listOf("a.md","b.txt","c.txt"))
        val b = screen(listOf("a.md","b.txt","c.txt"),setOf("a.md"))
        val c = screen(listOf("c.txt","d.md","e.md"),total=1,showCrumb=false)
        fun begin(): SkydiveListSelection.Session {
            val s = requireNotNull(task.start(a,pkg))
            s.next(a)
            assertEquals(Receipt.COMMITTED,s.accept(a,b))
            assertEquals(Step.Scroll,s.next(b))
            return s
        }
        val s = begin()
        assertEquals(Receipt.WAIT,s.accept(b,c))
        assertEquals(Receipt.COMMITTED,s.accept(b,c))
        assertEquals(1,s.verified)
        assertEquals("d.md",(s.next(c) as Step.Tap).label)
        for (lost in listOf(screen(listOf("x.txt","y.md","z.md"),total=1),
            screen(listOf("c.txt","b.txt","d.md"),total=1))) {
            val rejected = begin()
            assertEquals(Receipt.WAIT,rejected.accept(b,lost))
            assertEquals(Receipt.STOP,rejected.accept(b,lost))
            assertEquals(1,rejected.verified)
        }
    }

    @Test fun scrollStartsInsideAFileCardAndNeverInGridGutter() {
        val names = listOf("a.md", "b.txt", "c.txt", "d.txt", "e.txt", "f.txt")
        val before = screen(names, grid = true)
        val selected = screen(names, setOf("a.md"), grid = true)
        val session = requireNotNull(task.start(before, pkg))
        assertNull(session.scrollPath(before))
        assertTrue(session.next(before) is Step.Tap)
        assertEquals(Receipt.COMMITTED, session.accept(before, selected))
        assertEquals(Step.Scroll, session.next(selected))
        assertNull(session.scrollPath(selected.copy(displayId = 8)))
        val fresh = selected.copy(items = selected.items.map { it.copy() })
        val path = requireNotNull(session.scrollPath(fresh))
        assertEquals(path[0], path[2])
        assertTrue(session.nearLastTap(240, 300, 200))
        assertTrue(session.nearLastTap(437, 295, 200))
        assertFalse(session.nearLastTap(path[0], path[1], 200))
        assertFalse(session.nearLastTap(480, 295, 200))
        assertTrue(path[1] > path[3])
        assertTrue(selected.items.any {
            it.resId == "item_root" && path[0] in it.nl + 1 until it.nr && path[1] in it.nt + 1 until it.nb
        })
        assertEquals(Receipt.WAIT, session.accept(selected, selected))
        assertNull(session.scrollPath(selected))
    }
}
