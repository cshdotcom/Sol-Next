package ai.sol.next.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class SolVirtualDisplayStabilityTest {

    @Test
    fun hiddenDisplaySignatureSamplingIsDemandDriven() {
        val idle = SolVirtualDisplay.shouldComputeFrameSignature(
            reflex = false, preview = false, interactive = false,
            activeWatchers = 0, lastRequestedMs = 0L, nowMs = 10_000L,
        )
        assertFalse("An idle hidden display must not hash every producer frame", idle)

        assertTrue(SolVirtualDisplay.shouldComputeFrameSignature(
            reflex = false, preview = false, interactive = false,
            activeWatchers = 1, lastRequestedMs = 0L, nowMs = 10_000L,
        ))
        assertTrue(SolVirtualDisplay.shouldComputeFrameSignature(
            reflex = false, preview = false, interactive = false,
            activeWatchers = 0, lastRequestedMs = 9_900L, nowMs = 10_000L,
        ))
        assertFalse(SolVirtualDisplay.shouldComputeFrameSignature(
            reflex = false, preview = false, interactive = false,
            activeWatchers = 0, lastRequestedMs = 8_499L, nowMs = 10_000L,
        ))
        assertFalse(SolVirtualDisplay.shouldComputeFrameSignature(
            reflex = true, preview = true, interactive = true,
            activeWatchers = 5, lastRequestedMs = 9_999L, nowMs = 10_000L,
        ))
        assertTrue(SolVirtualDisplay.shouldComputeFrameSignature(
            reflex = false, preview = true, interactive = false,
            activeWatchers = 0, lastRequestedMs = 0L, nowMs = 10_000L,
        ))
    }

    @Test
    fun optimalVirtualDisplaySpecPreservesAspectLogicalDpAnd8PxAlignment() {
        // 1080x2400 @ 420dpi stays EXACT 1:1 1080x2400 @ 420dpi (zero giant-font scaling bug!)
        assertEquals(
            Triple(1080, 2400, 420),
            SolDisplayGeometry.computeOptimalVirtualDisplaySpec(1080, 2400, 420),
        )
        // 2K flagship 1440x3200 @ 560dpi -> crisp native 1080x2400 @ 420dpi (identical 411.4dp logical width!)
        assertEquals(
            Triple(1080, 2400, 420),
            SolDisplayGeometry.computeOptimalVirtualDisplaySpec(1440, 3200, 560),
        )
        // Landscape startup (2400x1080 @ 420dpi) -> exact 2400x1080 @ 420dpi (never distorted!)
        assertEquals(
            Triple(2400, 1080, 420),
            SolDisplayGeometry.computeOptimalVirtualDisplaySpec(2400, 1080, 420),
        )
        // Rounding precision: 1200x2400 @ 450dpi -> 1080x2160 @ 405dpi (identical 426.6dp logical width!)
        assertEquals(
            Triple(1080, 2160, 405),
            SolDisplayGeometry.computeOptimalVirtualDisplaySpec(1200, 2400, 450),
        )
        // Xiaomi 1.5K 1220x2712 @ 480dpi -> 8-pixel aligned 1080x2400, anti-giant-font DPI <= 454 (logical width >= 380dp)
        val (xw, xh, xdpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(1220, 2712, 480)
        assertEquals(0, xw % 8)
        assertEquals(0, xh % 8)
        assertEquals(1080, xw)
        assertEquals(2400, xh)
        assertTrue("Expected crisp native DPI in 415..440, got $xdpi", xdpi in 415..440)

        // Anti-giant-font guard: oversized physical DPI (e.g. 1080x2400 @ 560dpi) clamps DPI so logical width >= 380dp!
        val (gw, _, gdpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(1080, 2400, 560)
        val logicalDp = gw * 160f / gdpi.toFloat()
        assertTrue("Anti-giant-font guard must preserve >= 380dp logical width, got $logicalDp", logicalDp >= 379.5f)

        // Already <= 1080 short side stays native (720x1600 @ 320dpi -> 360dp logical width)
        assertEquals(
            Triple(720, 1600, 320),
            SolDisplayGeometry.computeOptimalVirtualDisplaySpec(720, 1600, 320),
        )
        // Extreme clamping stays 8-pixel aligned within [320, 4096]
        val (minW, minH, _) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(120, 200, 100)
        assertEquals(320, minW)
        assertEquals(320, minH)
        assertEquals(0, minW % 8)
        assertEquals(0, minH % 8)
    }

    @Test
    fun displayGeometryRotationMatrixAndTouchInverseAreExactAcrossAll4Orientations() {
        val w = 720
        val h = 1600

        // ROTATION_90 (1): 90 deg CCW — physical top-right (W, 0) becomes logical top-left (0, 0)
        val rot90 = SolDisplayGeometry(w, h, rotation = 1)
        assertEquals(1600, rot90.width)
        assertEquals(720, rot90.height)
        assertEquals(0f to 0f, rot90.mapBufferPointToUpright(w.toFloat(), 0f))
        assertEquals(0f to w.toFloat(), rot90.mapBufferPointToUpright(0f, 0f))
        assertEquals(h.toFloat() to 0f, rot90.mapBufferPointToUpright(w.toFloat(), h.toFloat()))
        assertEquals(h.toFloat() to w.toFloat(), rot90.mapBufferPointToUpright(0f, h.toFloat()))

        // ROTATION_270 (3): 90 deg CW — physical bottom-left (0, H) becomes logical top-left (0, 0)
        val rot270 = SolDisplayGeometry(w, h, rotation = 3)
        assertEquals(1600, rot270.width)
        assertEquals(720, rot270.height)
        assertEquals(0f to 0f, rot270.mapBufferPointToUpright(0f, h.toFloat()))
        assertEquals(h.toFloat() to 0f, rot270.mapBufferPointToUpright(0f, 0f))
        assertEquals(0f to w.toFloat(), rot270.mapBufferPointToUpright(w.toFloat(), h.toFloat()))
        assertEquals(h.toFloat() to w.toFloat(), rot270.mapBufferPointToUpright(w.toFloat(), 0f))

        // ROTATION_180 (2): upside-down flip
        val rot180 = SolDisplayGeometry(w, h, rotation = 2)
        assertEquals(720, rot180.width)
        assertEquals(1600, rot180.height)
        assertEquals(0f to 0f, rot180.mapBufferPointToUpright(w.toFloat(), h.toFloat()))
        assertEquals(w.toFloat() to h.toFloat(), rot180.mapBufferPointToUpright(0f, 0f))

        // Out-of-range rotation values normalize cleanly to 0..3
        assertEquals(3, SolDisplayGeometry(w, h, rotation = -1).normalizedRotation)
        assertEquals(1, SolDisplayGeometry(w, h, rotation = 5).normalizedRotation)

        // Bijective round-trip for every rotation: rendered pixel <-> touch coordinate 1:1 exact!
        for (rot in 0..3) {
            val g = SolDisplayGeometry(w, h, rotation = rot)
            val samplePts = listOf(123f to 456f, 0f to 0f, (g.width - 1).toFloat() to (g.height - 1).toFloat(), 350f to 210f)
            for ((ux, uy) in samplePts) {
                val (bx, by) = g.mapUprightPointToBuffer(ux, uy)
                val (ux2, uy2) = g.mapBufferPointToUpright(bx, by)
                assertEquals("Rotation $rot x round-trip mismatch", ux, ux2, 1e-4f)
                assertEquals("Rotation $rot y round-trip mismatch", uy, uy2, 1e-4f)
            }
        }
    }

    @Test
    fun pureBlackRgbaBufferProbeDetectsBlackTransparentAndNonBlackWithoutMutatingPosition() {
        val w = 24
        val h = 24
        val rowStride = w * 4 + 16 // padded stride
        val buf = ByteBuffer.allocate(rowStride * h + 32)
        // Put non-zero header offset to verify buffer.position() is respected & preserved!
        buf.position(16)
        buf.limit(16 + rowStride * h)

        // 1. All zeros (transparent black) -> pure black
        assertTrue(SolDisplayGeometry.isPureBlackRgbaBuffer(buf, w, h, rowStride, pixelStride = 4))
        assertEquals(16, buf.position())

        // 2. Opaque pure black (RGBA = 0,0,0,255) + near-black noise (4,4,4,255) -> still pure black
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = 16 + y * rowStride + x * 4
                buf.put(off, 4.toByte())
                buf.put(off + 1, 3.toByte())
                buf.put(off + 2, 2.toByte())
                buf.put(off + 3, 255.toByte())
            }
        }
        assertTrue(SolDisplayGeometry.isPureBlackRgbaBuffer(buf, w, h, rowStride, pixelStride = 4))
        assertEquals(16, buf.position())

        // 3. Bright pixel with alpha=0 (fully transparent) -> still treated as blank/black
        val centerOff = 16 + (h / 2) * rowStride + (w / 2) * 4
        buf.put(centerOff, 240.toByte())
        buf.put(centerOff + 1, 240.toByte())
        buf.put(centerOff + 2, 240.toByte())
        buf.put(centerOff + 3, 0.toByte())
        assertTrue(SolDisplayGeometry.isPureBlackRgbaBuffer(buf, w, h, rowStride, pixelStride = 4))

        // 4. Visible opaque pixel at center sample -> NOT pure black!
        buf.put(centerOff + 3, 255.toByte())
        assertFalse(SolDisplayGeometry.isPureBlackRgbaBuffer(buf, w, h, rowStride, pixelStride = 4))
        assertEquals(16, buf.position())

        // 5. Undersized/truncated buffer safely returns true without throwing
        val tiny = ByteBuffer.allocate(32)
        assertTrue(SolDisplayGeometry.isPureBlackRgbaBuffer(tiny, w, h, rowStride, pixelStride = 4))
    }

    @Test
    fun rgbaPlaneReaderTrimsExtraTrailingBytesWithoutMutatingSource() {
        val reader = SolRgbaPlaneReader()
        val src = ByteBuffer.allocate(64)
        for (i in 0 until 16) src.put(i, (i + 1).toByte())
        src.position(0)
        src.limit(64)

        val tight = reader.pixels(src, width = 2, height = 2, rowStride = 8, pixelStride = 4)
        assertNotNull(tight)
        assertEquals(16, tight!!.remaining())
        assertEquals(0, src.position())
        assertEquals(64, src.limit())
    }

    @Test
    fun rotationTrackerTracksPortraitReturnAndResistsStaleOemDmZero() {
        // Case A: AOSP/Pixel where DisplayManager reports live transitions (0 -> 1 -> 0)
        val aospTracker = SolVirtualDisplay.RotationTracker(pollIntervalMs = 1_000L)
        var shellCalls = 0
        assertEquals(0, aospTracker.resolve(dmRotation = 0, nowMs = 0L, forceShellPoll = true) { shellCalls++; 0 })
        assertEquals(1, shellCalls)
        // Landscape transition via DisplayManager immediately takes effect without needing shell IPC
        assertEquals(1, aospTracker.resolve(dmRotation = 1, nowMs = 100L, forceShellPoll = false) { shellCalls++; 1 })
        assertEquals(1, shellCalls)
        // Portrait return (1 -> 0) immediately returns 0 — never latches stale landscape!
        assertEquals(0, aospTracker.resolve(dmRotation = 0, nowMs = 200L, forceShellPoll = false) { shellCalls++; 0 })
        assertEquals(1, shellCalls)

        // Case B: OEM ROM where app-side DisplayManager stays stuck at 0 while shell reports ROTATION_90
        val oemTracker = SolVirtualDisplay.RotationTracker(pollIntervalMs = 1_000L)
        assertEquals(0, oemTracker.resolve(dmRotation = 0, nowMs = 0L, forceShellPoll = true) { 0 })
        // Launch landscape game -> forceShellPoll picks up ROTATION_90 (1)
        assertEquals(1, oemTracker.resolve(dmRotation = 0, nowMs = 200L, forceShellPoll = true) { 1 })
        // Subsequent frames at t=250ms with unchanged stale dmRotation=0 MUST NOT clobber cached=1 back to 0!
        assertEquals(1, oemTracker.resolve(dmRotation = 0, nowMs = 250L, forceShellPoll = false) { 1 })
        // After invalidation (e.g. Back/Home or app exit), shell poll immediately updates back to portrait (0)
        oemTracker.invalidateShellPoll()
        assertEquals(0, oemTracker.resolve(dmRotation = 0, nowMs = 300L, forceShellPoll = false) { 0 })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun awaitSignatureSettledReturnsFalseImmediatelyWhenDestroyed() = runTest {
        val seq = MutableStateFlow(1L)
        val t0 = currentTime
        val settled = SolVirtualDisplay.awaitSignatureSettled(
            previousSignature = "sigA",
            maxWaitMs = 700L,
            frameSequence = seq,
            signatureProvider = { "sigB" },
            isDestroyed = { true },
            nowMs = { currentTime },
        )
        assertFalse(settled)
        assertEquals(0L, currentTime - t0)
    }

    @Test
    fun flagLadderAndAndroid11To16FlagsMatchExactApiIntroductionLevels() {
        // HyperOS/HarmonyOS starts without OWN_DISPLAY_GROUP, keeping OWN_FOCUS & STEAL_TOP_FOCUS_DISABLED
        val hyperLadder = SolBgShellService.selectDisplayFlagLadder(isHyperOrHarmony = true)
        assertEquals(5, hyperLadder.size)
        assertEquals(SolBgShellService.Companion.DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED, hyperLadder.first())
        assertEquals(SolBgShellService.Companion.DisplayFlagTier.UNTRUSTED_FALLBACK, hyperLadder.last())

        val standardLadder = SolBgShellService.selectDisplayFlagLadder(isHyperOrHarmony = false)
        assertEquals(5, standardLadder.size)
        assertEquals(SolBgShellService.Companion.DisplayFlagTier.FULL_A16, standardLadder.first())
        assertEquals(SolBgShellService.Companion.DisplayFlagTier.UNTRUSTED_FALLBACK, standardLadder.last())

        // Android 11 (API 30): FLAG_TRUSTED allowed, NO API 31+/34+/35+ flags
        val api30 = SolBgShellService.buildDisplayFlagsForTier(30, SolBgShellService.Companion.DisplayFlagTier.FULL_A16)
        assertTrue((api30 and SolBgShellService.FLAG_TRUSTED) != 0)
        assertEquals(0, api30 and SolBgShellService.FLAG_OWN_DISPLAY_GROUP)
        assertEquals(0, api30 and SolBgShellService.FLAG_ALWAYS_UNLOCKED)
        assertEquals(0, api30 and SolBgShellService.FLAG_TOUCH_FEEDBACK_DISABLED)
        assertEquals(0, api30 and SolBgShellService.FLAG_OWN_FOCUS)
        assertEquals(0, api30 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)

        // Android 12 (API 31): adds OWN_DISPLAY_GROUP + ALWAYS_UNLOCKED + TOUCH_FEEDBACK_DISABLED
        val api31 = SolBgShellService.buildDisplayFlagsForTier(31, SolBgShellService.Companion.DisplayFlagTier.FULL_A16)
        assertTrue((api31 and SolBgShellService.FLAG_TRUSTED) != 0)
        assertTrue((api31 and SolBgShellService.FLAG_OWN_DISPLAY_GROUP) != 0)
        assertTrue((api31 and SolBgShellService.FLAG_ALWAYS_UNLOCKED) != 0)
        assertTrue((api31 and SolBgShellService.FLAG_TOUCH_FEEDBACK_DISABLED) != 0)
        assertEquals(0, api31 and SolBgShellService.FLAG_OWN_FOCUS)
        assertEquals(0, api31 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)

        // Android 14 (API 34): adds FLAG_OWN_FOCUS, MUST NOT set API 35's FLAG_STEAL_TOP_FOCUS_DISABLED
        val api34 = SolBgShellService.buildDisplayFlagsForTier(34, SolBgShellService.Companion.DisplayFlagTier.FULL_A16)
        assertTrue((api34 and SolBgShellService.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, api34 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)

        // Android 15/16 (API 35/36): HYPEROS_NO_STEAL_TRUSTED has OWN_FOCUS, omits STEAL_TOP_FOCUS_DISABLED (AOSP landscape rotation bug) & OWN_DISPLAY_GROUP
        val hyper35 = SolBgShellService.buildDisplayFlagsForTier(35, SolBgShellService.Companion.DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED)
        assertTrue((hyper35 and SolBgShellService.FLAG_TRUSTED) != 0)
        assertTrue((hyper35 and SolBgShellService.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, hyper35 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)
        assertEquals(0, hyper35 and SolBgShellService.FLAG_OWN_DISPLAY_GROUP)
    }

    @Test
    fun anEmptyLastDisplayDoesNotInheritTheFocusedActivityFromAndroid17() {
        val dump = """
            Display #0 (activities from top to bottom):
                topResumedActivity=ActivityRecord{aa u0 ai.sol.next/.canvas.SolCanvasActivity t16}
                Resumed: ActivityRecord{aa u0 ai.sol.next/.canvas.SolCanvasActivity t16}
            Display #7 (activities from top to bottom):

              ResumedActivity: ActivityRecord{aa u0 ai.sol.next/.canvas.SolCanvasActivity t16}

            ActivityTaskSupervisor state:
              topResumedActivity=ActivityRecord{aa u0 ai.sol.next/.canvas.SolCanvasActivity t16}
        """.trimIndent()
        assertEquals(true to "ai.sol.next", SolBgShellService.parseTopPackageFromDumpsys(dump, 0))
        assertEquals(true to null, SolBgShellService.parseTopPackageFromDumpsys(dump, 7))
        assertEquals(false to null, SolBgShellService.parseTopPackageFromDumpsys(dump, 1))
        val older = "Display #7:\n  ResumedActivity: ActivityRecord{bb u0 com.android.settings/.Settings t32}"
        assertEquals(true to "com.android.settings", SolBgShellService.parseTopPackageFromDumpsys(older, 7))
        val nested = dump.replace("  ResumedActivity:", "    ResumedActivity:").replace("aa u0 ai.sol.next", "cc u0 com.example")
        assertEquals(true to "com.example", SolBgShellService.parseTopPackageFromDumpsys(nested, 7))
    }

    @Test
    fun dumpsysParserIsolatesTargetDisplayAcrossAndroid11To16Formats() {
        val dumpsysA16 = """
            Display #0 (activities from top to bottom):
              topResumedActivity=ActivityRecord{abc u0 com.android.launcher/.Launcher t1}
            Display #20 (activities from top to bottom):
              topResumedActivity=ActivityRecord{def u0 com.wrong.app/.Main t2}
            Display #2 (activities from top to bottom):
              topResumedActivity=ActivityRecord{ghi u0 com.taobao.taobao/com.taobao.tao.TBMainActivity t9}
        """.trimIndent()
        assertEquals(true to "com.taobao.taobao", SolBgShellService.parseTopPackageFromDumpsys(dumpsysA16, 2))
        assertEquals(true to "com.wrong.app", SolBgShellService.parseTopPackageFromDumpsys(dumpsysA16, 20))
        assertEquals(false to null, SolBgShellService.parseTopPackageFromDumpsys(dumpsysA16, 7))

        // Android 11–13 `mResumedActivity:` format + empty display section
        val dumpsysA12 = """
            Display #0:
              mResumedActivity: ActivityRecord{111 u0 ai.sol.next/.canvas.SolCanvasActivity t4}
            Display #3:
              mResumedActivity: ActivityRecord{222 u0 com.tencent.mm/.ui.LauncherUI t8}
            Display #4
              (no activities)
        """.trimIndent()
        assertEquals(true to "com.tencent.mm", SolBgShellService.parseTopPackageFromDumpsys(dumpsysA12, 3))
        assertEquals(true to null, SolBgShellService.parseTopPackageFromDumpsys(dumpsysA12, 4))
    }

    @Test
    fun shellUiTreeClipsBoundsMasksPasswordInputTypesFiltersImesAndPrioritizesModals() {
        // Off-screen right ViewPager item must be rejected (area=0, visibleInViewport=false)
        val offRight = SolShellUiTree.clipBoundsToViewport(720, 400, 1440, 600, 720, 1600)
        assertFalse(offRight.visibleInViewport)
        assertEquals(0, offRight.area)
        assertEquals(-1, offRight.cx)
        assertEquals(-1, offRight.cy)

        // Off-screen top item must be rejected
        val offTop = SolShellUiTree.clipBoundsToViewport(0, -300, 720, 0, 720, 1600)
        assertFalse(offTop.visibleInViewport)
        assertEquals(0, offTop.area)

        // Partially scrolled top card [-400..120] clips to [0..120], visible center y=60 -> ~37 (NOT clamped 0!)
        val partialTop = SolShellUiTree.clipBoundsToViewport(20, -400, 700, 120, 720, 1600)
        assertTrue(partialTop.visibleInViewport)
        assertEquals(680 * 120, partialTop.area)
        assertEquals(500, partialTop.cx)
        assertTrue("Expected clipped visible centerY in 35..40, got ${partialTop.cy}", partialTop.cy in 35..40)

        // Normal on-screen button
        val normal = SolShellUiTree.clipBoundsToViewport(180, 800, 540, 1000, 720, 1600)
        assertTrue(normal.visibleInViewport)
        assertEquals(360 * 200, normal.area)
        assertEquals(500, normal.cx)
        assertEquals(562, normal.cy)

        // Password InputType detection catches all 4 Android password variations without false positives
        assertTrue(SolShellUiTree.isPasswordInputType(0x00000081)) // CLASS_TEXT | VARIATION_PASSWORD
        assertTrue(SolShellUiTree.isPasswordInputType(0x00000091)) // CLASS_TEXT | VARIATION_VISIBLE_PASSWORD
        assertTrue(SolShellUiTree.isPasswordInputType(0x000000E1)) // CLASS_TEXT | VARIATION_WEB_PASSWORD
        assertTrue(SolShellUiTree.isPasswordInputType(0x00000012)) // CLASS_NUMBER | VARIATION_PASSWORD
        assertFalse(SolShellUiTree.isPasswordInputType(0x00000001)) // plain text
        assertFalse(SolShellUiTree.isPasswordInputType(0x00000021)) // email address
        assertFalse(SolShellUiTree.isPasswordInputType(0x00000002)) // plain number

        // IME filter includes domestic keyboards (iFlytek, Baidu, WeType, Sogou, Gboard)
        assertTrue(SolShellUiTree.isImePackage("com.iflytek.inputmethod"))
        assertTrue(SolShellUiTree.isImePackage("com.iflytek.inputmethod.miui"))
        assertTrue(SolShellUiTree.isImePackage("com.baidu.input"))
        assertTrue(SolShellUiTree.isImePackage("com.tencent.wetype"))
        assertTrue(SolShellUiTree.isImePackage("com.sohu.inputmethod.sogou"))
        assertTrue(SolShellUiTree.isImePackage("com.oem.keyboard.ime"))
        assertFalse(SolShellUiTree.isImePackage("com.tencent.mm"))
        assertFalse(SolShellUiTree.isImePackage("com.android.settings"))

        // Multi-window priority ranks focused modal dialog ahead of unfocused base activity
        val modalScore = SolShellUiTree.computeWindowPriority(isFocused = true, isActive = true, isApplication = true, layer = 22)
        val baseScore = SolShellUiTree.computeWindowPriority(isFocused = false, isActive = false, isApplication = true, layer = 21)
        assertTrue(modalScore > baseScore)

        // TSV field sanitization strips tabs, newlines, and carriage returns
        assertEquals("a b c", SolShellUiTree.sanitizeTsvField("  a\tb\nc\r  "))
    }

    @Test
    fun wirelessAdbPairingParserHandlesOemSpacingAndDisambiguation() {
        val spaced = SolWirelessAdb.extractPairingScreen(
            listOf("使用配对码配对设备", "WLAN 配对码：604 829", "IP 地址和端口", "192.168.31.18 : 42155"),
        )
        assertEquals("604829", spaced.code)
        assertEquals(42155, spaced.port)
        assertEquals("192.168.31.18", spaced.host)
        assertEquals(listOf(42155), spaced.candidatePorts)
    }

    @Test
    fun android13ImeAntiStealFocusRestoreAndTypingYieldAreStrictlyScoped() {
        // Focus snapback activates ONLY on API <= 33 + secondary display + valid Display-0 taskId + Display-0 IME open!
        assertTrue(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 33, displayId = 5, d0TaskId = 42, display0ImeVisible = true))
        assertTrue(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 31, displayId = 2, d0TaskId = 1, display0ImeVisible = true))
        // Never rip focus away from a virtual display game (《问道》) when Display 0 has no keyboard open!
        assertFalse(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 33, displayId = 5, d0TaskId = 42, display0ImeVisible = false))
        assertFalse(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 34, displayId = 5, d0TaskId = 42, display0ImeVisible = true))
        assertFalse(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 35, displayId = 5, d0TaskId = 42, display0ImeVisible = true))
        assertFalse(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 33, displayId = 0, d0TaskId = 42, display0ImeVisible = true))
        assertFalse(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 33, displayId = 5, d0TaskId = null, display0ImeVisible = true))
        assertFalse(SolBgShellService.shouldRestoreDefaultDisplayFocusAfterVdOp(sdkInt = 33, displayId = 5, d0TaskId = 0, display0ImeVisible = true))

        // Display-0 user-input grace window protects opening IME during active VirtualDisplay tasks across Android 10-17
        assertFalse(SolBgShellService.withinDisplay0UserInputGrace(nowMs = 5_000L, lastRequestMs = 0L))
        assertTrue(SolBgShellService.withinDisplay0UserInputGrace(nowMs = 5_000L, lastRequestMs = 5_000L))
        assertTrue(SolBgShellService.withinDisplay0UserInputGrace(nowMs = 7_999L, lastRequestMs = 5_000L))
        assertTrue(SolBgShellService.withinDisplay0UserInputGrace(nowMs = 8_000L, lastRequestMs = 5_000L))
        assertFalse(SolBgShellService.withinDisplay0UserInputGrace(nowMs = 8_001L, lastRequestMs = 5_000L))
        assertFalse(SolBgShellService.withinDisplay0UserInputGrace(nowMs = 4_999L, lastRequestMs = 5_000L))

        // WebView composer hit-test reliably distinguishes bottom composer taps from chat transcript taps
        val measured = ai.sol.next.canvas.ComposerSpace.measured(0f, 1f, 0.08f, 0.80f, available = true)
        assertTrue(ai.sol.next.canvas.isWebTouchInComposerZone(touchY = 850f, viewHeight = 1000, space = measured))
        assertTrue(ai.sol.next.canvas.isWebTouchInComposerZone(touchY = 780f, viewHeight = 1000, space = measured))
        assertFalse(ai.sol.next.canvas.isWebTouchInComposerZone(touchY = 400f, viewHeight = 1000, space = measured))
        val unavailable = ai.sol.next.canvas.ComposerSpace(available = false)
        assertTrue(ai.sol.next.canvas.isWebTouchInComposerZone(touchY = 820f, viewHeight = 1000, space = unavailable))
        assertFalse(ai.sol.next.canvas.isWebTouchInComposerZone(touchY = 500f, viewHeight = 1000, space = unavailable))
        assertFalse(ai.sol.next.canvas.isWebTouchInComposerZone(touchY = 800f, viewHeight = 0, space = measured))

        // Active-typing yield pauses ONLY on API <= 33 when Display-0 IME is open in a 3rd-party app & user typed recently
        assertEquals(
            SolDualDisplayDriver.LEGACY_TYPING_YIELD_SLICE_MS,
            SolDualDisplayDriver.computeLegacyTypingYieldMs(
                sdkInt = 33,
                targetDisplayId = 4,
                imeVisibleOnDisplay0 = true,
                thirdPartyOnDisplay0 = true,
                msSinceLastTyping = 250L,
                elapsedYieldMs = 0L,
            ),
        )
        // Clamps final slice cleanly to LEGACY_TYPING_YIELD_MAX_MS
        assertEquals(
            40L,
            SolDualDisplayDriver.computeLegacyTypingYieldMs(
                sdkInt = 33,
                targetDisplayId = 4,
                imeVisibleOnDisplay0 = true,
                thirdPartyOnDisplay0 = true,
                msSinceLastTyping = 100L,
                elapsedYieldMs = SolDualDisplayDriver.LEGACY_TYPING_YIELD_MAX_MS - 40L,
            ),
        )
        // Never stalls once user pauses typing past active window, closes IME, stays in Sol Next, or runs Android 14+
        assertEquals(
            0L,
            SolDualDisplayDriver.computeLegacyTypingYieldMs(
                sdkInt = 33,
                targetDisplayId = 4,
                imeVisibleOnDisplay0 = true,
                thirdPartyOnDisplay0 = true,
                msSinceLastTyping = SolDualDisplayDriver.LEGACY_TYPING_ACTIVE_WINDOW_MS + 1L,
                elapsedYieldMs = 0L,
            ),
        )
        assertEquals(
            0L,
            SolDualDisplayDriver.computeLegacyTypingYieldMs(
                sdkInt = 33,
                targetDisplayId = 4,
                imeVisibleOnDisplay0 = false,
                thirdPartyOnDisplay0 = true,
                msSinceLastTyping = 100L,
                elapsedYieldMs = 0L,
            ),
        )
        assertEquals(
            0L,
            SolDualDisplayDriver.computeLegacyTypingYieldMs(
                sdkInt = 33,
                targetDisplayId = 4,
                imeVisibleOnDisplay0 = true,
                thirdPartyOnDisplay0 = false,
                msSinceLastTyping = 100L,
                elapsedYieldMs = 0L,
            ),
        )
        assertEquals(
            0L,
            SolDualDisplayDriver.computeLegacyTypingYieldMs(
                sdkInt = 34,
                targetDisplayId = 4,
                imeVisibleOnDisplay0 = true,
                thirdPartyOnDisplay0 = true,
                msSinceLastTyping = 100L,
                elapsedYieldMs = 0L,
            ),
        )

        // Android <= 13 avoidMoveToFront: ONLY when Display 0 IME is actively open so games like 《问道》
        // on an empty VirtualDisplay receive top-resumed window focus & active GL render loops!
        assertFalse(SolBgShellService.shouldUseAvoidMoveToFrontOnLegacy(sdkInt = 33, hasExistingOtherTaskOnVd = false, display0ImeVisible = false))
        assertTrue(SolBgShellService.shouldUseAvoidMoveToFrontOnLegacy(sdkInt = 33, hasExistingOtherTaskOnVd = true, display0ImeVisible = true))
        assertTrue(SolBgShellService.shouldUseAvoidMoveToFrontOnLegacy(sdkInt = 33, hasExistingOtherTaskOnVd = false, display0ImeVisible = true))
        assertFalse(SolBgShellService.shouldUseAvoidMoveToFrontOnLegacy(sdkInt = 33, hasExistingOtherTaskOnVd = true, display0ImeVisible = false))
        assertFalse(SolBgShellService.shouldUseAvoidMoveToFrontOnLegacy(sdkInt = 34, hasExistingOtherTaskOnVd = false, display0ImeVisible = true))

        // Verify landscape game (《问道》) on portrait physical buffer (1080x2400) with FLAG_ROTATES_WITH_CONTENT
        // counter-rotates sideways buffer into upright 2400x1080 with 100% identical logical & input geometry!
        val landscapeGameVp = SolDisplayGeometry(1080, 2400, android.view.Surface.ROTATION_90)
            .resolveRenderAndInputViewport(1080, 2400, alreadyRotatedByContent = true)
        assertFalse(landscapeGameVp.skipRotation)
        assertEquals(2400, landscapeGameVp.logicalWidth)
        assertEquals(1080, landscapeGameVp.logicalHeight)
        assertEquals(2400, landscapeGameVp.inputWidth)
        assertEquals(1080, landscapeGameVp.inputHeight)

        // Fallback tier without FLAG_ROTATES_WITH_CONTENT keeps SurfaceFlinger orientation=0 -> skipRotation = true
        val fallbackTierVp = SolDisplayGeometry(1080, 2400, android.view.Surface.ROTATION_90)
            .resolveRenderAndInputViewport(1080, 2400, alreadyRotatedByContent = false)
        assertTrue(fallbackTierVp.skipRotation)
        assertEquals(1080, fallbackTierVp.logicalWidth)
        assertEquals(2400, fallbackTierVp.logicalHeight)

        // Matching-orientation landscape buffer skips redundant counter-rotation
        val alreadyLandscapeBufVp = SolDisplayGeometry(1080, 2400, android.view.Surface.ROTATION_90)
            .resolveRenderAndInputViewport(2400, 1080, alreadyRotatedByContent = true)
        assertTrue(alreadyLandscapeBufVp.skipRotation)
        assertEquals(2400, alreadyLandscapeBufVp.logicalWidth)
        assertEquals(1080, alreadyLandscapeBufVp.logicalHeight)

        // Directed multi-screen compound command must NOT be hijacked as open_app, and supports 拼多多 / B站 aliases
        val compoundCmd = SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("在1打开淘宝买手机")
        assertNotNull(compoundCmd)
        assertEquals(1, compoundCmd!!.screenNumber)
        assertEquals("run", compoundCmd.actionKind)
        val openPdd = SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("在2打开拼多多")
        assertNotNull(openPdd)
        assertEquals("open_app", openPdd!!.actionKind)
        assertEquals("拼多多", openPdd.commandBody)

        assertEquals(
            SolDualDisplayDriver.LEGACY_TYPING_YIELD_SLICE_MS,
            SolDualDisplayDriver.computeAndroid13ImeShieldYieldMs(
                sdkInt = 33,
                targetDisplayId = 6,
                imeVisibleOnDisplay0 = true,
                msSinceLastTyping = 400L,
                elapsedYieldMs = 0L,
            ),
        )
        assertEquals(
            0L,
            SolDualDisplayDriver.computeAndroid13ImeShieldYieldMs(
                sdkInt = 34,
                targetDisplayId = 6,
                imeVisibleOnDisplay0 = true,
                msSinceLastTyping = 100L,
                elapsedYieldMs = 0L,
            ),
        )
    }

    @Test
    fun android17Api37DisplayFlagsAndCompatGatesAreExact() {
        // Android 17 (API 37 / Cinnamon Bun): FULL_A16 preserves full trusted + own-focus + no-steal + own-display-group flags
        val full37 = SolBgShellService.buildDisplayFlagsForTier(
            ai.sol.next.os.SolAndroid17Compat.ANDROID_17_API,
            SolBgShellService.Companion.DisplayFlagTier.FULL_A16,
        )
        assertTrue((full37 and SolBgShellService.FLAG_TRUSTED) != 0)
        assertTrue((full37 and SolBgShellService.FLAG_OWN_DISPLAY_GROUP) != 0)
        assertTrue((full37 and SolBgShellService.FLAG_ALWAYS_UNLOCKED) != 0)
        assertTrue((full37 and SolBgShellService.FLAG_TOUCH_FEEDBACK_DISABLED) != 0)
        assertTrue((full37 and SolBgShellService.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, full37 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)
        assertTrue((full37 and SolBgShellService.FLAG_ALLOWS_CONTENT_MODE_SWITCH) != 0)

        // Android 17 HYPEROS_NO_STEAL_TRUSTED omits OWN_DISPLAY_GROUP & STEAL_TOP_FOCUS_DISABLED while keeping OWN_FOCUS
        val hyper37 = SolBgShellService.buildDisplayFlagsForTier(
            37,
            SolBgShellService.Companion.DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED,
        )
        assertTrue((hyper37 and SolBgShellService.FLAG_TRUSTED) != 0)
        assertTrue((hyper37 and SolBgShellService.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, hyper37 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)
        assertEquals(0, hyper37 and SolBgShellService.FLAG_OWN_DISPLAY_GROUP)

        // Android 17 UNTRUSTED_FALLBACK strips ALL privileged flags cleanly
        val untrusted37 = SolBgShellService.buildDisplayFlagsForTier(
            37,
            SolBgShellService.Companion.DisplayFlagTier.UNTRUSTED_FALLBACK,
        )
        assertEquals(0, untrusted37 and SolBgShellService.FLAG_TRUSTED)
        assertEquals(0, untrusted37 and SolBgShellService.FLAG_OWN_DISPLAY_GROUP)
        assertEquals(0, untrusted37 and SolBgShellService.FLAG_OWN_FOCUS)
        assertEquals(0, untrusted37 and SolBgShellService.FLAG_STEAL_TOP_FOCUS_DISABLED)
        assertTrue((untrusted37 and SolBgShellService.FLAG_PUBLIC) != 0)
        assertTrue((untrusted37 and SolBgShellService.FLAG_OWN_CONTENT_ONLY) != 0)

        // SolAndroid17Compat constants & API-37 runtime policy predicates
        assertEquals(37, ai.sol.next.os.SolAndroid17Compat.ANDROID_17_API)
        assertEquals(
            "android.permission.ACCESS_LOCAL_NETWORK",
            ai.sol.next.os.SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK,
        )
        assertFalse(ai.sol.next.os.SolAndroid17Compat.isAndroid17OrAbove(36))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.isAndroid17OrAbove(37))
        assertFalse(ai.sol.next.os.SolAndroid17Compat.requiresLocalNetworkPermission(36))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.requiresLocalNetworkPermission(37))
        assertFalse(ai.sol.next.os.SolAndroid17Compat.shouldDeferBootForegroundService(36))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldDeferBootForegroundService(37))

        // Wireless ADB runtime permission list adds ACCESS_LOCAL_NETWORK strictly on API 37+
        assertFalse(
            ai.sol.next.os.SolPermissionBootstrap.wirelessAdbRuntimePermissions(36)
                .contains(ai.sol.next.os.SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK),
        )
        assertTrue(
            ai.sol.next.os.SolPermissionBootstrap.wirelessAdbRuntimePermissions(37)
                .contains(ai.sol.next.os.SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK),
        )

        // Dynamic ADPF display refresh-rate work duration budget (60..240Hz)
        assertEquals(16_666_666L, ai.sol.next.os.SolAndroid17Compat.computeTargetWorkDurationNs(60))
        assertEquals(8_333_333L, ai.sol.next.os.SolAndroid17Compat.computeTargetWorkDurationNs(120))
        assertEquals(6_944_444L, ai.sol.next.os.SolAndroid17Compat.computeTargetWorkDurationNs(144))
        assertEquals(4_166_666L, ai.sol.next.os.SolAndroid17Compat.computeTargetWorkDurationNs(240))
        assertEquals(4_166_666L, ai.sol.next.os.SolAndroid17Compat.computeTargetWorkDurationNs(360))
        assertEquals(16_666_666L, ai.sol.next.os.SolAndroid17Compat.computeTargetWorkDurationNs(30))

        // Android 17 MemoryLimiter:AnonSwap trim thresholds
        assertFalse(ai.sol.next.os.SolAndroid17Compat.shouldTrimTransientCaches(5))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldTrimTransientCaches(10))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldTrimTransientCaches(80))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldTrimIdleVirtualScreens(10))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldTrimIdleVirtualScreens(15))
        assertFalse(ai.sol.next.os.SolAndroid17Compat.shouldTrimIdleVirtualScreens(20)) // UI_HIDDEN
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldTrimIdleVirtualScreens(40))
        assertTrue(ai.sol.next.os.SolAndroid17Compat.shouldTrimIdleVirtualScreens(80))
    }

    @Test
    fun zeroAnimGlobalGameVetoPolicyProtectsGamesWhileKeepingUiTurbo() {
        // 1. Turbo disabled or zero UI leases -> always RESTORED
        assertEquals(
            SolDualDisplayDriver.ZeroAnimScaleMode.RESTORED,
            SolDualDisplayDriver.resolveDesiredZeroAnimMode(
                turboEnabled = false,
                activeUiLeaseCount = 1,
                activeGameVetoCount = 0,
            ),
        )
        assertEquals(
            SolDualDisplayDriver.ZeroAnimScaleMode.RESTORED,
            SolDualDisplayDriver.resolveDesiredZeroAnimMode(
                turboEnabled = true,
                activeUiLeaseCount = 0,
                activeGameVetoCount = 1,
            ),
        )

        // 2. Pure UI task with zero active games -> FULL_ZERO (all 3 scales = 0)
        assertEquals(
            SolDualDisplayDriver.ZeroAnimScaleMode.FULL_ZERO,
            SolDualDisplayDriver.resolveDesiredZeroAnimMode(
                turboEnabled = true,
                activeUiLeaseCount = 1,
                activeGameVetoCount = 0,
            ),
        )

        // 3. Parallel UI task + ANY active native/mini-game -> NEVER FULL_ZERO!
        //    Hybrid mode keeps animator_duration_scale alive (GAME_SAFE_TRANSITION_ONLY); strict mode restores all.
        assertEquals(
            SolDualDisplayDriver.ZeroAnimScaleMode.GAME_SAFE_TRANSITION_ONLY,
            SolDualDisplayDriver.resolveDesiredZeroAnimMode(
                turboEnabled = true,
                activeUiLeaseCount = 2,
                activeGameVetoCount = 1,
                allowHybridTransitionOnlyDuringParallelGame = true,
            ),
        )
        assertEquals(
            SolDualDisplayDriver.ZeroAnimScaleMode.RESTORED,
            SolDualDisplayDriver.resolveDesiredZeroAnimMode(
                turboEnabled = true,
                activeUiLeaseCount = 2,
                activeGameVetoCount = 1,
                allowHybridTransitionOnlyDuringParallelGame = false,
            ),
        )
    }

    @Test
    fun universalGameRuntimeClassifierDetectsNativeEngineLibsAndMiniGames() {
        val testDisplayId = 9091
        SolGameRuntimeClassifier.clearDisplay(testDisplayId)
        try {
            // Layer 1: Native engine .so matching across Unity / Unreal / Cocos / Godot / Laya
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("libunity.so"))
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("libil2cpp.so"))
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("libUE4.so"))
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("libUnreal.so"))
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("libcocos2dlua.so"))
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("libgodot_android.so"))
            assertTrue(SolGameRuntimeClassifier.matchesEngineNativeLibName("liblaya.so"))
            assertFalse(SolGameRuntimeClassifier.matchesEngineNativeLibName("libsqlite.so"))
            assertFalse(SolGameRuntimeClassifier.matchesEngineNativeLibName("libmmkv.so"))

            // Layer 1: Package-name heuristic (never misclassifies super-apps statically)
            assertTrue(SolGameRuntimeClassifier.isStaticGamePackageByNameOnly("com.gbits.atm"))
            assertTrue(SolGameRuntimeClassifier.isStaticGamePackageByNameOnly("com.tencent.tmgp.sgame"))
            assertTrue(SolGameRuntimeClassifier.isStaticGamePackageByNameOnly("com.miHoYo.Yuanshen"))
            assertFalse(SolGameRuntimeClassifier.isStaticGamePackageByNameOnly("com.tencent.mm"))
            assertFalse(SolGameRuntimeClassifier.isStaticGamePackageByNameOnly("com.ss.android.ugc.aweme"))
            assertFalse(SolGameRuntimeClassifier.isStaticGamePackageByNameOnly("com.taobao.taobao"))

            // Layer 2: Activity class signatures
            assertTrue(SolGameRuntimeClassifier.isGameActivityClass("com.unity3d.player.UnityPlayerActivity"))
            assertTrue(SolGameRuntimeClassifier.isGameActivityClass("com.tencent.mm.plugin.appbrand.ui.WAGameActivity"))
            assertTrue(SolGameRuntimeClassifier.isGameActivityClass("com.bytedance.minigame.MiniGameActivity"))
            assertFalse(SolGameRuntimeClassifier.isGameActivityClass("com.tencent.mm.ui.LauncherUI"))

            // Layer 3: WeChat mini-game dynamic signal + sticky hysteresis + clean release back to LauncherUI
            assertTrue(
                SolGameRuntimeClassifier.updateDynamicDisplaySignal(
                    displayId = testDisplayId,
                    pkg = "com.tencent.mm",
                    activityClass = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
                    hasFullscreenCanvasSurface = true,
                    sparseClickableTextNodes = 2,
                    isLandscape = false,
                    isContinuousRenderSurface = true,
                    nowMs = 1_000L,
                ),
            )
            assertTrue(SolGameRuntimeClassifier.hasDynamicGameOnDisplay(testDisplayId))
            // Exiting mini-game back to WeChat main chat list (LauncherUI, non-canvas) clears dynamic veto cleanly
            assertFalse(
                SolGameRuntimeClassifier.updateDynamicDisplaySignal(
                    displayId = testDisplayId,
                    pkg = "com.tencent.mm",
                    activityClass = "com.tencent.mm.ui.LauncherUI",
                    hasFullscreenCanvasSurface = false,
                    sparseClickableTextNodes = 40,
                    isLandscape = false,
                    isContinuousRenderSurface = false,
                    nowMs = 2_000L,
                ),
            )
            assertFalse(SolGameRuntimeClassifier.hasDynamicGameOnDisplay(testDisplayId))

            // Goal text heuristic
            assertTrue(SolGameRuntimeClassifier.isLikelyGameGoal("帮我在王者荣耀里领每日奖励"))
            assertTrue(SolGameRuntimeClassifier.isLikelyGameGoal("打开微信小游戏玩羊了个羊"))
            assertFalse(SolGameRuntimeClassifier.isLikelyGameGoal("去淘宝搜蓝牙耳机并按销量排序"))
        } finally {
            SolGameRuntimeClassifier.clearDisplay(testDisplayId)
        }
    }

    @Test
    fun naturalLaunchQueueRetainsShortLabelsAndOverflowBeyondScreenCapacity() {
        assertNull(SolMultiVirtualScreenPool.parseParallelRequestStatic("请打开两个虚拟屏"))
        assertNull(SolMultiVirtualScreenPool.parseParallelRequestStatic("Open two virtual screens for work"))
        assertNull(SolMultiVirtualScreenPool.parseParallelRequestStatic("不要同时打开设置、打开时钟"))
        assertNull(SolMultiVirtualScreenPool.parseParallelRequestStatic("如何同时打开设置、打开时钟？"))
        val two = "同时打开设置、打开时钟"
        assertEquals(listOf("打开设置","打开时钟"), SolMultiVirtualScreenPool.parseParallelRequestStatic(two))
        assertNull(SolMultiVirtualScreenPool.parseParallelRequestStatic(two, shellConnected = false))
        val launches = listOf("打开行程样例","打开晴朗样例","打开时钟","打开通讯录","打开设置")
        assertEquals(launches, SolMultiVirtualScreenPool.parseParallelRequestStatic("同时" + launches.joinToString("、")))
        val searches = listOf("查高德路线","美团评分","看京东价格","看淘宝价格","搜百度地图")
        assertEquals(searches, SolMultiVirtualScreenPool.parseParallelRequestStatic("同时" + searches.joinToString("、")))
    }

    @Test
    fun naturalParallelMultiScreenFanOutSplitsIndependentAndGuardsDependencies() {
        // 1. Natural 3-app parallel fan-out when Shell VD is connected
        val threeApps = SolMultiVirtualScreenPool.parseParallelRequestStatic(
            task = "同时查高德路线、美团评分、帮我回复微信",
            shellConnected = true,
        )
        assertNotNull(threeApps)
        assertEquals(3, threeApps!!.size)

        // Natural implicit fan-out requires live Shell VD connection so non-ADB mode stays single-threaded
        assertNull(
            SolMultiVirtualScreenPool.parseParallelRequestStatic(
                task = "同时查高德路线、美团评分、帮我回复微信",
                shellConnected = false,
            ),
        )

        // 2. Bilingual / "一边...一边..." comparison fan-out
        val compare = SolMultiVirtualScreenPool.parseParallelRequestStatic(
            task = "一边在京东搜蓝牙耳机，一边在拼多多搜蓝牙耳机",
            shellConnected = true,
        )
        assertNotNull(compare)
        assertEquals(2, compare!!.size)

        // 3. Same-package coalescing prevents Android singleTask thrashing across sibling VDs
        assertNull(
            SolMultiVirtualScreenPool.parseParallelRequestStatic(
                task = "同时在淘宝搜耳机、在淘宝看购物车",
                shellConnected = true,
            ),
        )

        // 4. Data-dependent sequential chains MUST NOT be split in parallel!
        assertNull(
            SolMultiVirtualScreenPool.parseParallelRequestStatic(
                task = "查完京东价格把结果发给微信里的张三",
                shellConnected = true,
            ),
        )

        // 5. Explicit multi-screen command works regardless of shellConnected
        val explicit = SolMultiVirtualScreenPool.parseParallelRequestStatic(
            task = "打开两个虚拟屏，一个打开淘宝，一个打开京东",
            shellConnected = false,
        )
        assertNotNull(explicit)
        assertEquals(2, explicit!!.size)
    }

    @Test
    fun pipFitRectEffectiveMaxScaleAndFourSidedCutoutBoundsAreExact() {
        // 1. ContentScale.Fit rect for 16:9 landscape game inside 1000x1000 viewport
        val rect = ai.sol.next.canvas.SolPipSizing.computeContentFitRect(
            contentW = 1600f,
            contentH = 900f,
            containerW = 1000f,
            containerH = 1000f,
        )
        assertEquals(0f, rect.offsetX, 1e-3f)
        assertEquals(1000f, rect.drawnW, 1e-3f)
        assertEquals(562.5f, rect.drawnH, 1e-3f)
        assertEquals(218.75f, rect.offsetY, 1e-3f)

        // 2. Letterbox DOWN rejected (requireInside=true), active joystick MOVE clamped cleanly (requireInside=false)
        assertNull(
            ai.sol.next.canvas.SolPipSizing.mapViewportTouchToFraction(
                x = 500f,
                y = 50f,
                contentW = 1600f,
                contentH = 900f,
                containerW = 1000f,
                containerH = 1000f,
                requireInside = true,
            ),
        )
        val center = ai.sol.next.canvas.SolPipSizing.mapViewportTouchToFraction(
            x = 500f,
            y = 500f,
            contentW = 1600f,
            contentH = 900f,
            containerW = 1000f,
            containerH = 1000f,
            requireInside = true,
        )
        assertNotNull(center)
        assertEquals(0.5f, center!!.first, 1e-3f)
        assertEquals(0.5f, center.second, 1e-3f)

        val clampedEdge = ai.sol.next.canvas.SolPipSizing.mapViewportTouchToFraction(
            x = -60f,
            y = 999f,
            contentW = 1600f,
            contentH = 900f,
            containerW = 1000f,
            containerH = 1000f,
            requireInside = false,
        )
        assertNotNull(clampedEdge)
        assertEquals(0f, clampedEdge!!.first, 1e-3f)
        assertEquals(1f, clampedEdge.second, 1e-3f)

        // 3. computeEffectiveMaxScale eliminates zoom dead-zone hysteresis
        val baseW = 480f
        val aspect = 0.45f
        val availW = 1040f
        val availH = 620f
        val inset = 24f
        val chrome = 144f
        val effMax = ai.sol.next.canvas.SolPipSizing.computeEffectiveMaxScale(
            baseWidthPx = baseW,
            aspect = aspect,
            availableWidth = availW,
            availableHeight = availH,
            inset = inset,
            chromeHeight = chrome,
        )
        val atEffMax = ai.sol.next.canvas.SolPipSizing.computeWindowSize(
            requestedWidth = baseW * effMax,
            aspect = aspect,
            availableWidth = availW,
            availableHeight = availH,
            inset = inset,
            chromeHeight = chrome,
            minWidth = 200f,
        )
        val atHardMax = ai.sol.next.canvas.SolPipSizing.computeWindowSize(
            requestedWidth = baseW * ai.sol.next.canvas.SolPipSizing.MAX_SCALE,
            aspect = aspect,
            availableWidth = availW,
            availableHeight = availH,
            inset = inset,
            chromeHeight = chrome,
            minWidth = 200f,
        )
        assertEquals(atHardMax.width, atEffMax.width, 1.5f)
        assertEquals(atHardMax.height, atEffMax.height, 1.5f)

        // 4. 4-sided landscape display cutout & nav-bar safe bounds
        val b = ai.sol.next.canvas.SolPipPhysics.Bounds(
            width = 2400f,
            height = 1080f,
            pipWidth = 600f,
            pipHeight = 360f,
            margin = 20f,
            top = 40f,
            bottom = 48f,
            left = 120f,
            right = 80f,
        )
        assertEquals(140f to 60f, b.position(ai.sol.next.canvas.SolPipPhysics.Corner.TopStart))
        assertEquals(1700f to 60f, b.position(ai.sol.next.canvas.SolPipPhysics.Corner.TopEnd))
        assertEquals(140f to 652f, b.position(ai.sol.next.canvas.SolPipPhysics.Corner.BottomStart))
        assertEquals(1700f to 652f, b.position(ai.sol.next.canvas.SolPipPhysics.Corner.BottomEnd))
        val (cx, cy) = b.centeredPosition()
        assertEquals(120f + ((2400f - 120f - 80f) - 600f) / 2f, cx, 1e-3f)
        assertEquals(40f + ((1080f - 40f - 48f) - 360f) / 2f, cy, 1e-3f)
    }

    @Test
    fun surfaceCadenceClassifierRequiresSustainedMotionAndDecaysToStaticWhenIdle() {
        val c = SolVirtualDisplay.SurfaceCadenceClassifier()
        // Single short scroll burst (~1.3s at ~10 FPS) must NOT latch continuous mode permanently!
        var t = 1_000L
        repeat(13) {
            c.onBufferArrived(t)
            t += 105L
        }
        assertFalse("Single transition burst must not latch continuous mode", c.isContinuousSurface)

        // Second consecutive sustained >=8 FPS window (~1.3s) DOES enter continuous mode (e.g. video / game)
        repeat(13) {
            c.onBufferArrived(t)
            t += 105L
        }
        assertTrue("Sustained high-FPS stream must enter continuous mode", c.isContinuousSurface)

        // Once the screen goes static for >2.5s, decayIfIdle MUST clear continuous mode so Anti-Freeze stops thrashing!
        c.decayIfIdle(t + 3_000L)
        assertFalse("Idle static page must decay back to non-continuous mode", c.isContinuousSurface)
    }

    @Test
    fun secondaryVirtualScreenSupportsCoinFarmingBudgetAndPrunedShellTsv() {
        assertTrue(SolMultiVirtualScreenPool.isContinuousRewardTaskGoal("在抖音极速版撸金币看广告"))
        assertTrue(SolMultiVirtualScreenPool.isContinuousRewardTaskGoal("快手极速版刷视频签到领红包"))
        assertEquals(60, SolMultiVirtualScreenPool.computeSlotStepBudget("打开抖音极速版撸金币"))
        assertEquals(24, SolMultiVirtualScreenPool.computeSlotStepBudget("打开美团查看附近咖啡评分"))

        val rawTsv = buildString {
            appendLine("#PKG=com.ss.android.ugc.aweme.lite")
            // Invisible wrapper (col 11 == 0) -> must be pruned
            appendLine("android.widget.FrameLayout\t\t\t\t\t0\t0\t0\t0\t0\t0\t0\t0\t500\t500\t999000")
            // Visible empty container -> must be pruned
            appendLine("android.view.ViewGroup\t\t\t\t\t0\t0\t0\t0\t0\t0\t1\t0\t500\t500\t500000")
            // Real clickable reward button at bottom of screen -> must be preserved with exact coords!
            appendLine("android.widget.TextView\t去领金币\t\t\t\t1\t0\t0\t0\t0\t0\t1\t0\t820\t890\t12000")
        }
        val pruned = SolMultiVirtualScreenPool.formatPrunedShellTsvForPrompt(rawTsv)
        assertTrue("Expected real button preserved: $pruned", pruned.contains("去领金币"))
        assertTrue("Expected exact coords preserved: $pruned", pruned.contains("@(820,890)"))
        assertFalse("Empty FrameLayout wrapper must be pruned", pruned.contains("FrameLayout"))
        assertFalse("Empty ViewGroup wrapper must be pruned", pruned.contains("ViewGroup"))
    }
}
