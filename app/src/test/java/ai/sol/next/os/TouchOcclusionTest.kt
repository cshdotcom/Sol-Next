package ai.sol.next.os
import org.junit.Assert.*
import org.junit.Test
class TouchOcclusionTest {
    private val app=TouchOcclusion.Window(1,10,"target",true,true)
    @Test fun unfocusedSystemPromptBlocksOnlyItsTouchableRegion() {
        val prompt=TouchOcclusion.Window(2,30,"com.android.systemui",false,true,title="ImmersiveModeConfirmation")
        assertEquals(prompt,TouchOcclusion.blocker(listOf(app,prompt),"target",1))
        assertNull(TouchOcclusion.blocker(listOf(app,prompt.copy(containsPoint=false)),"target",1))
    }
    @Test fun fullScreenUntouchableVisualWindowDoesNotBlock() {
        assertNull(TouchOcclusion.blocker(listOf(app,TouchOcclusion.Window(2,100,"decoration",false,false)),"target",1))
    }
    @Test fun ownAccessibilityOverlayIsIgnoredButOtherOverlayIsNot() {
        val overlay=TouchOcclusion.Window(2,100,"sol",false,true,true)
        assertNull(TouchOcclusion.blocker(listOf(app,overlay),"target",1))
        assertEquals(overlay.copy(ownOverlay=false),TouchOcclusion.blocker(listOf(app,overlay.copy(ownOverlay=false)),"target",1))
    }
    @Test fun targetDialogItselfCanBeClicked() {
        val dialog=TouchOcclusion.Window(2,40,"target",true,true)
        assertNull(TouchOcclusion.blocker(listOf(app,dialog),"target",2))
        assertEquals(dialog,TouchOcclusion.blocker(listOf(app,dialog),"target",1))
    }
    @Test fun backgroundWindowsCannotBlockForegroundTarget() {
        assertNull(TouchOcclusion.blocker(listOf(app,TouchOcclusion.Window(2,5,"other",true,true)),"target",1))
    }
    @Test fun cancellationAndNestedFailureAreNotAccepted() {
        for(text in listOf("手势分发被系统取消","长按被取消或未派发，请核对画面","已通过视觉编号点击 -> 手势分发被系统取消",
            "⚡自动清弹窗并直击：执行失败：目标被覆盖","执行失败：控件未受理","无操作"))assertFalse(text,TouchOcclusion.acceptedReply(text))
    }
    @Test fun acceptedReceiptDoesNotBecomeCompletion() {
        for(text in listOf("已通过系统控件树直接点击「按钮」","点击已受理，结果待核验。请先读取最新画面，不要重复点击。",
            "已通过系统控件树直接点击「执行失败的记录」"))assertTrue(text,TouchOcclusion.acceptedReply(text))
    }

    private fun probe(windows: List<TouchOcclusion.Window>, target: Int?, read: (Int) -> Unit = {}) =
        TouchOcclusion.probe(
            windows, "target", target, id = { it.id }, layer = { it.layer },
            application = { it.application }, contains = { it.containsPoint },
        ) { window, inside ->
            read(window.id)
            window.takeUnless { it.title == "passive" }?.copy(containsPoint = inside)
        }

    @Test fun onlyPotentialBlockersRequireLiveRootsAndEachProbeIsFresh() {
        val system = TouchOcclusion.Window(2, 20, "os", false, false)
        val background = app.copy(id = 3, layer = 2, pkg = "other")
        val reads = mutableListOf<Int>()
        val windows = listOf(app, system, background, system.copy(id = 4, layer = 21))
        assertNull(probe(windows, app.id) { reads.add(it) })
        assertEquals(emptyList<Int>(), reads)
        val popup = system.copy(id = 5, containsPoint = true)
        assertEquals(popup, probe(windows + popup, app.id) { reads.add(it) })
        assertEquals(listOf(5), reads)
        assertNull(probe(windows, app.id) { reads.add(it) })
        assertEquals(listOf(5), reads)
    }

    @Test fun lazyAndEagerChecksAgreeForUnknownOwnerModalDuplicateIdAndTiedLayers() {
        val random = kotlin.random.Random(20261230)
        repeat(5_000) {
            val windows = List(random.nextInt(12)) {
                val application = random.nextBoolean()
                TouchOcclusion.Window(
                    random.nextInt(6), random.nextInt(-3, 4),
                    if (random.nextBoolean()) "target" else "other", application, random.nextBoolean(),
                    !application && random.nextBoolean(), if (!application && random.nextInt(5) == 0) "passive" else "panel",
                )
            }
            val target = random.nextInt(-2, 8).takeUnless { it == -2 }
            val all = windows.filterNot { it.title == "passive" }
            assertEquals(TouchOcclusion.blocker(all, "target", target), probe(windows, target))
        }
    }
}
