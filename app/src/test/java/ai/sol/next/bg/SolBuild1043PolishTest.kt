package ai.sol.next.bg

import ai.sol.next.os.TouchOcclusion
import ai.sol.next.vision.SolVisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolBuild1043PolishTest {

    @Test
    fun volatileCountdownDigitsNormalizeIdentically() {
        assertEquals(
            SolDualDisplayDriver.normalizeVolatileDigits("跳过 3s"),
            SolDualDisplayDriver.normalizeVolatileDigits("跳过 2s"),
        )
        assertEquals(
            SolDualDisplayDriver.normalizeVolatileDigits("跳过广告 5秒"),
            SolDualDisplayDriver.normalizeVolatileDigits("跳过广告 1秒"),
        )
    }

    @Test
    fun transientSystemDialogPackagesRecognizedWithoutMatchingNormalApps() {
        assertTrue(SolDualDisplayDriver.isTransientSystemDialogPkg("com.google.android.permissioncontroller"))
        assertTrue(SolDualDisplayDriver.isTransientSystemDialogPkg("com.android.packageinstaller"))
        assertTrue(SolDualDisplayDriver.isTransientSystemDialogPkg("com.android.systemui"))
        assertTrue(SolDualDisplayDriver.isTransientSystemDialogPkg("android"))
        assertTrue(SolDualDisplayDriver.isTransientSystemDialogPkg("com.miui.securitycenter"))
        assertFalse(SolDualDisplayDriver.isTransientSystemDialogPkg("com.taobao.taobao"))
        assertFalse(SolDualDisplayDriver.isTransientSystemDialogPkg("com.Qunar"))
        assertFalse(SolDualDisplayDriver.isTransientSystemDialogPkg("com.autonavi.minimap"))
    }

    @Test
    fun searchSubmitLabelsCoverMajorChineseSuperApps() {
        val labels = SolDualDisplayDriver.SEARCH_SUBMIT_LABELS
        assertTrue("搜索" in labels)
        assertTrue("搜一下" in labels)
        assertTrue("查询" in labels)
        assertTrue("查找" in labels)
        assertTrue("查票" in labels)
        assertTrue("查酒店" in labels)
        assertTrue("Search" in labels)
    }

    @Test
    fun screenshotMaxSideStaysFastAndSharp() {
        assertEquals(896, SolVisionEngine.computeOptimalScreenshotMaxSide(1080, 2400, isGameOrDense = false))
        assertEquals(1080, SolVisionEngine.computeOptimalScreenshotMaxSide(1080, 2400, isGameOrDense = true))
        assertEquals(1080, SolVisionEngine.computeOptimalScreenshotMaxSide(2400, 1080, isGameOrDense = false))
    }

    @Test
    fun ownSystemOverlayDoesNotSelfOccludeWhileThirdPartyModalStillBlocks() {
        val appWin = TouchOcclusion.Window(1, 10, "com.taobao.taobao", application = true, containsPoint = true)
        val ownFloatingCapsule = TouchOcclusion.Window(
            id = 2,
            layer = 80,
            pkg = "ai.sol.next",
            application = false,
            containsPoint = true,
            ownOverlay = true,
            title = "SolFloatingCapsule",
        )
        assertNull(TouchOcclusion.blocker(listOf(appWin, ownFloatingCapsule), "com.taobao.taobao", 1))

        val modalAlert = TouchOcclusion.Window(
            id = 3,
            layer = 60,
            pkg = "com.android.systemui",
            application = false,
            containsPoint = true,
            ownOverlay = false,
            title = "ImmersiveModeConfirmation",
        )
        assertNotNull(TouchOcclusion.blocker(listOf(appWin, ownFloatingCapsule, modalAlert), "com.taobao.taobao", 1))
    }
}
