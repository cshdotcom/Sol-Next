package ai.sol.next.canvas

import ai.sol.next.bg.SolDisplayGeometry
import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SolPipLayoutAndPhysicsTest {
    @Test fun repeatedStationarySamplesDoNotInvalidateTheTouchOverlay() {
        val state = SolMultiTouchFeedbackState()
        val anchor = Offset(10f, 8f)
        state.onFingerDown(0, anchor)
        val start = state.revision
        repeat(144) { state.onFingerMove(0, anchor) }
        assertEquals(start, state.revision)
        state.onFingerMove(0, Offset(10.1f, 8f))
        assertEquals(start + 1L, state.revision)
        assertEquals(Offset(10.1f, 8f), state.activeFingers.getValue(0).pos)
        assertEquals(1, state.activeFingers.getValue(0).trail.size)
        state.onFingerMove(0, Offset(15f, 8f))
        assertEquals(2, state.activeFingers.getValue(0).trail.size)
    }

    @Test
    fun nearSquareInputKeepsItsBottomRightTargetWhenTheKeyboardResizesTheCard() {
        for ((w, h) in listOf(389f to 862f, 389f to 297f, 360f to 400f)) {
            val fit = SolPipSizing.computeContentFitRect(720f, 800f, w, h)
            val touch = requireNotNull(SolPipSizing.mapViewportTouchToFraction(
                fit.offsetX + fit.drawnW * .93f, fit.offsetY + fit.drawnH * .96f, 720f, 800f, w, h, true))
            assertEquals(.93f, touch.first, .00001f)
            assertEquals(.96f, touch.second, .00001f)
            if (fit.offsetY > 1f) assertNull(SolPipSizing.mapViewportTouchToFraction(
                w / 2, h - 1f, 720f, 800f, w, h, true))
            if (fit.offsetX > 1f) assertNull(SolPipSizing.mapViewportTouchToFraction(
                w - 1f, h / 2, 720f, 800f, w, h, true))
        }
    }

    @Test
    fun narrowWindowsKeepBackAndHandoffOutsideTheScrollingActions() {
        for (width in listOf(188f, 212f, 284f, 344f, 480f)) {
            for (fontScale in listOf(1f, 1.3f, 2f)) {
                for (handoff in listOf(true, false)) {
                    val controls = SolPipSizing.controls(width, handoff, fontScale)
                    val fixed = 19 + 2 * 30 + 4 + (if (handoff) 32 + 42 * fontScale else 0f)
                    val extra = (if (controls.showRefresh) 34 else 0) + (if (controls.showZoom) 96 else 0)
                    if (extra > 0) assertTrue(fixed + extra <= width)
                    if (controls.showZoom) assertTrue(controls.showRefresh)
                }
            }
        }
        assertEquals(SolPipSizing.Controls(false, false), SolPipSizing.controls(188f, true, 1f))
        assertEquals(SolPipSizing.Controls(true, true), SolPipSizing.controls(344f, true, 1f))
    }

    @Test
    fun chatPreviewKeepsTheRealComposerClearInPortraitLandscapeAndWithTheKeyboard() {
        // Coordinates in logical pixels. The 94px case still has an actionable thumbnail.
        val windows = listOf(
            listOf(400f, 860f, 24f, 20f, 0f, 50f, 230f),
            listOf(860f, 400f, 24f, 16f, 0f, 50f, 135f),
            listOf(400f, 860f, 24f, 20f, 320f, 50f, 140f),
            listOf(860f, 400f, 24f, 16f, 162f, 50f, 70f),
        )
        for (window in windows) {
            val (width, height, top, nav, keyboard) = window
            val header = window[5]
            val composer = window[6]
            val stage = SolPipSizing.chatStage(height, top, nav, keyboard, header, composer, 184f)
            val room = height - stage.top - stage.bottom
            assertEquals(maxOf(keyboard, nav) + composer, stage.bottom, 0.001f)
            assertEquals(top + header, stage.top, 0.001f)
            assertEquals(room >= 184f, stage.canExpand)
            assertTrue(room >= 94f)
            for (aspect in listOf(0.45f, 1f, 2.22f)) {
                val size = SolPipSizing.computeWindowSize(
                    320f, aspect, width - 20f, room - 20f,
                    if (stage.canExpand) 12f else 7f, if (stage.canExpand) 72f else 0f, 48f,
                )
                val bounds = SolPipPhysics.Bounds(width, height, size.width, size.height, 10f, stage.top, stage.bottom)
                val (x, y) = bounds.clamp(1000f, 1000f)
                assertTrue(x + size.width <= width - 9f)
                assertTrue(y >= top + header)
                assertTrue(y + size.height <= height - maxOf(keyboard, nav) - composer)
            }
        }
    }

    @Test
    fun onlyAnActiveChatDisplayHasNoBlockingNotice() {
        for (state in DisplayContentState.entries) {
            val label = SolPipSizing.chatFrameStatus(state)
            if (state == DisplayContentState.ACTIVE) assertNull(label)
            else assertTrue(!label.isNullOrBlank())
        }
    }

    @Test
    fun reopeningAStaticPreviewWaitsForTheFinalTextureSizeAndThenResizesInPlace() {
        fun admit(expanded: Boolean, mounted: Boolean, width: Float, height: Float, inset: Float) =
            SolPipSizing.admitDirectPreview(expanded, mounted, width.dp, height.dp, inset.dp,
                284.dp, 702.dp, 6.dp)
        assertTrue(!admit(true, false, 96f, 205f, 3.5f))
        assertTrue(!admit(true, false, 283f, 702f, 6f))
        assertTrue(!admit(true, false, 284f, 701f, 6f))
        assertTrue(!admit(true, false, 284f, 702f, 5.9f))
        assertTrue(admit(true, false, 284f, 702f, 6f))
        assertTrue(admit(true, true, 253f, 610f, 6f))
        assertTrue(!admit(false, true, 284f, 702f, 6f))
        assertTrue(!admit(true, false, 96f, 205f, 3.5f))
    }

    @Test
    fun directRotationSupersedesTheLastPortraitBitmapForBothRenderingAndTouch() {
        val vp = SolDisplayGeometry(720, 1600, 1)
            .resolveRenderAndInputViewport(alreadyRotatedByContent = true, sdkInt = 36)
        val rendered = requireNotNull(SolPipSizing.previewGeometry(360, 800, vp, true, false))
        assertEquals(1600, rendered.width)
        assertEquals(720, rendered.height)
        val rect = SolPipSizing.computeContentFitRect(rendered.width.toFloat(), rendered.height.toFloat(), 270f, 600f)
        fun touch(y: Float, down: Boolean) = SolPipSizing.mapViewportTouchToFraction(
            135f, y, rendered.inputWidth.toFloat(), rendered.inputHeight.toFloat(), 270f, 600f, down,
        )
        assertEquals(121.5f, rect.drawnH, 0.001f)
        assertEquals(0f, touch(rect.offsetY, true)!!.second, 0.001f)
        assertNull(touch(rect.offsetY - 1f, true))
        assertEquals(0f, touch(rect.offsetY - 1f, false)!!.second, 0.001f)
        assertEquals(1f, touch(rect.offsetY + rect.drawnH, true)!!.second, 0.001f)
        assertEquals(rendered, SolPipSizing.previewGeometry(0, 0, vp, true, false))
    }

    @Test
    fun uprightLetterboxedBufferUsesInnerInputSizeAndNeverRotatesTheImageTwice() {
        val vp = SolDisplayGeometry(720, 1600, 3)
            .resolveRenderAndInputViewport(alreadyRotatedByContent = false, sdkInt = 36)
        for (direct in listOf(true, false)) {
            val p = requireNotNull(SolPipSizing.previewGeometry(360, 800, vp, direct, false))
            assertTrue(p.width < p.height)
            assertEquals(1600, p.inputWidth)
            assertEquals(720, p.inputHeight)
            assertNull(SolPipSizing.mapViewportTouchToFraction(135f, 30f, p.inputWidth.toFloat(),
                p.inputHeight.toFloat(), 270f, 600f, true))
        }
    }

    @Test
    fun directPreviewNeedsTheCurrentSurfaceFirstFrameAndRevealsCpuAfterLoss() {
        val old = Any()
        val current = Any()
        assertTrue(!SolPipSizing.directFrameVisible(true, current, null))
        assertTrue(!SolPipSizing.directFrameVisible(true, current, old))
        assertTrue(!SolPipSizing.directFrameVisible(true, null, null))
        assertTrue(SolPipSizing.directFrameVisible(true, current, current))
        assertTrue(!SolPipSizing.directFrameVisible(false, current, current))
        val vp = SolDisplayGeometry(720, 1600, 1)
            .resolveRenderAndInputViewport(alreadyRotatedByContent = true, sdkInt = 36)
        val cpu = requireNotNull(SolPipSizing.previewGeometry(800, 360, vp, false, false))
        assertEquals(800, cpu.width)
        assertEquals(360, cpu.height)
        assertNull(SolPipSizing.previewGeometry(0, 0, vp, false, false))
        assertNull(SolPipSizing.previewGeometry(800, 360, vp, true, true))
    }

    @Test
    fun squareDisplayRotationInvalidatesGesturesEvenWhenTheSizeDoesNotChange() {
        val p = (0..3).map { rotation ->
            val vp = SolDisplayGeometry(1800, 1800, rotation)
                .resolveRenderAndInputViewport(alreadyRotatedByContent = true, sdkInt = 36)
            requireNotNull(SolPipSizing.previewGeometry(400, 400, vp, true, false))
        }
        assertEquals(4, p.distinct().size)
        assertTrue(p.all { it.width == 1800 && it.height == 1800 })
    }

    @Test
    fun classifyFrameAndAspectCoverPortraitLandscapeAndFoldableSquare() {
        assertEquals(SolPipSizing.FrameKind.Portrait, SolPipSizing.classifyFrame(720, 1600))
        assertEquals(SolPipSizing.FrameKind.Portrait, SolPipSizing.classifyFrame(1080, 2400))
        assertEquals(SolPipSizing.FrameKind.Landscape, SolPipSizing.classifyFrame(1600, 720))
        assertEquals(SolPipSizing.FrameKind.Landscape, SolPipSizing.classifyFrame(2400, 1080))
        assertEquals(SolPipSizing.FrameKind.Square, SolPipSizing.classifyFrame(1800, 1800))
        assertEquals(SolPipSizing.FrameKind.Square, SolPipSizing.classifyFrame(2152, 2076))
        assertEquals(SolPipSizing.FrameKind.Portrait, SolPipSizing.classifyFrame(0, 0))

        assertEquals(1600f / 720f, SolPipSizing.frameAspect(720, 1600), 1e-4f)
        assertEquals(720f / 1600f, SolPipSizing.frameAspect(1600, 720), 1e-4f)
        assertEquals(1.0f, SolPipSizing.frameAspect(1800, 1800), 1e-4f)
        assertEquals(SolPipSizing.DEFAULT_ASPECT, SolPipSizing.frameAspect(-1, 0, Float.NaN), 1e-4f)
    }

    @Test
    fun fitAndFittedFramePreserveExactAspectWithoutOverflowOrStretch() {
        val specs = listOf(
            720 to 1600,   // Standard portrait
            1600 to 720,   // Standard landscape (games / video)
            1800 to 1800,  // Foldable square
            2152 to 2076,  // Foldable inner landscape-ish
            1840 to 2208,  // Foldable inner portrait-ish
        )
        val hostBoxes = listOf(
            390f to 640f,  // Portrait phone
            840f to 280f,  // Landscape phone
            520f to 520f,  // Unfolded foldable
            220f to 160f,  // Cramped split-screen / IME open
        )

        for ((fw, fh) in specs) {
            val aspect = SolPipSizing.frameAspect(fw, fh)
            val expectedWhRatio = fw.toFloat() / fh.toFloat()
            for ((availW, availH) in hostBoxes) {
                val inset = 12f
                val fitted = SolPipSizing.fit(
                    baseWidth = 280f,
                    aspect = aspect,
                    availableWidth = availW,
                    availableHeight = availH,
                    inset = inset,
                )
                assertTrue("fit width overflow: $fitted > $availW", fitted.width <= availW + 1e-3f)
                assertTrue("fit height overflow: $fitted > $availH", fitted.height <= availH + 1e-3f)
                val innerW = fitted.width - inset
                val innerH = fitted.height - inset
                assertTrue(innerW > 0f && innerH > 0f)
                assertEquals(aspect, innerH / innerW, 1e-3f)

                val win = SolPipSizing.computeWindowSize(
                    requestedWidth = 280f,
                    aspect = aspect,
                    availableWidth = availW,
                    availableHeight = availH,
                    inset = inset,
                    chromeHeight = 86f,
                    minWidth = 220f,
                )
                assertTrue("window width overflow: ${win.width} > $availW", win.width <= availW + 1e-3f)
                assertTrue("window height overflow: ${win.height} > $availH", win.height <= availH + 1e-3f)

                val viewportW = (win.width - inset).coerceAtLeast(1f)
                val viewportH = (win.height - 86f - inset).coerceAtLeast(1f)
                val (dpW, dpH) = SolPipSizing.fittedFrameSize(fw, fh, viewportW.dp, viewportH.dp)
                assertTrue("fitted dpW overflow: $dpW > ${viewportW.dp}", dpW <= viewportW.dp)
                assertTrue("fitted dpH overflow: $dpH > ${viewportH.dp}", dpH <= viewportH.dp)
                assertEquals(expectedWhRatio, dpW.value / dpH.value, 1e-3f)
            }
        }
    }

    @Test
    fun scaleAndSizingGuardNonFiniteAndDegenerateInputs() {
        assertEquals(SolPipSizing.MIN_SCALE, SolPipSizing.scale(0.1f), 1e-5f)
        assertEquals(SolPipSizing.MAX_SCALE, SolPipSizing.scale(4.5f), 1e-5f)
        assertEquals(1f, SolPipSizing.scale(Float.NaN), 1e-5f)
        assertEquals(1f, SolPipSizing.scale(Float.POSITIVE_INFINITY), 1e-5f)

        val nanFit = SolPipSizing.fit(Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN)
        assertTrue(nanFit.width.isFinite() && nanFit.height.isFinite())
        assertTrue(nanFit.width <= 1f + 1e-4f && nanFit.height <= 1f + 1e-4f)

        val zeroDp = SolPipSizing.fittedFrameSize(1080, 2400, 0.dp, 200.dp)
        assertEquals(0.dp, zeroDp.first)
        assertEquals(0.dp, zeroDp.second)
    }

    @Test
    fun boundsClampingCenteringAndRestingInsetsPreventUiOcclusionAndOverflow() {
        val (topCollapsed, botCollapsed) = SolPipPhysics.restingInsets(
            collapsedTop = 180f,
            collapsedBottom = 420f,
            safeTop = 72f,
            safeBottom = 48f,
            collapsedShare = 1f,
        )
        assertEquals(180f, topCollapsed, 1e-4f)
        assertEquals(420f, botCollapsed, 1e-4f)

        val (topExpanded, botExpanded) = SolPipPhysics.restingInsets(
            collapsedTop = 180f,
            collapsedBottom = 420f,
            safeTop = 72f,
            safeBottom = 48f,
            collapsedShare = 0f,
        )
        assertEquals(72f, topExpanded, 1e-4f)
        assertEquals(48f, botExpanded, 1e-4f)

        val bounds = SolPipPhysics.Bounds(
            width = 1080f,
            height = 2400f,
            pipWidth = 288f,
            pipHeight = 620f,
            margin = 30f,
            top = topCollapsed,
            bottom = botCollapsed,
        )
        assertEquals(SolPipPhysics.Corner.BottomEnd, SolPipPhysics.DEFAULT_CORNER)
        assertEquals(30f to 210f, bounds.position(SolPipPhysics.Corner.TopStart))
        assertEquals(762f to 210f, bounds.position(SolPipPhysics.Corner.TopEnd))
        assertEquals(30f to 1330f, bounds.position(SolPipPhysics.Corner.BottomStart))
        assertEquals(762f to 1330f, bounds.position(SolPipPhysics.DEFAULT_CORNER))

        // Dragging far past edges clamps cleanly with zero off-screen overflow
        assertEquals(30f to 210f, bounds.clamp(-500f, -200f))
        assertEquals(762f to 1330f, bounds.clamp(5_000f, 9_000f))
        assertEquals(30f to 210f, bounds.clamp(Float.NaN, Float.POSITIVE_INFINITY))

        // Centering stays inside safe bounds even when PiP is taller than available height
        val tightBounds = SolPipPhysics.Bounds(
            width = 800f,
            height = 400f,
            pipWidth = 300f,
            pipHeight = 380f,
            margin = 20f,
            top = 40f,
            bottom = 40f,
        )
        val (cx, cy) = tightBounds.centeredPosition()
        assertEquals(250f, cx, 1e-3f)
        assertEquals(60f, cy, 1e-3f) // Clamped safely to upper = top + margin
    }

    @Test
    fun snapCornerAndCriticallyDampedSpringSettleSmoothlyAcrossRefreshRates() {
        val bounds = SolPipPhysics.Bounds(
            width = 1080f,
            height = 2400f,
            pipWidth = 280f,
            pipHeight = 580f,
            margin = 24f,
            top = 140f,
            bottom = 360f,
        )
        // Stationary release near bottom-end snaps to BottomEnd
        assertEquals(
            SolPipPhysics.Corner.BottomEnd,
            SolPipPhysics.snapCorner(720f, 1380f, 0f, 0f, bounds),
        )
        // Fast upward-left flick from bottom-end projects across screen to TopStart
        assertEquals(
            SolPipPhysics.Corner.TopStart,
            SolPipPhysics.snapCorner(720f, 1380f, -2400f, -3200f, bounds),
        )
        // NaN velocity is safely ignored rather than poisoning hypot
        assertEquals(
            SolPipPhysics.Corner.TopEnd,
            SolPipPhysics.snapCorner(760f, 180f, Float.NaN, Float.NEGATIVE_INFINITY, bounds),
        )

        // Critically-damped spring converges monotonically without overshoot at 120Hz, 60Hz, and 30Hz
        for (dt in listOf(1f / 120f, 1f / 60f, 1f / 30f)) {
            val spring = SolPipPhysics.Spring(response = 0.4f, dampingRatio = 1f)
            var m = SolPipPhysics.Motion(position = 0f, velocity = 0f)
            val target = 756f
            var steps = 0
            while (!spring.settled(m, target) && steps < 400) {
                val next = spring.step(m, target, dt)
                assertTrue("Critically-damped spring must not overshoot from rest: ${next.position}", next.position <= target + 0.5f)
                assertTrue("Spring must advance monotonically from rest", next.position >= m.position - 1e-3f)
                m = next
                steps++
            }
            assertTrue("Spring failed to settle at dt=$dt: $m", spring.settled(m, target))
            assertTrue(abs(m.position - target) < 0.5f)
        }
    }

    @Test
    fun touchNormalizationMapsExactSubPixelCoordinatesAndClampsEdges() {
        // Portrait 1:1 fitted box (e.g. 268 x 595.55)
        val center = SolPipSizing.normalizeTouch(134f, 297.775f, 268f, 595.55f)
        assertNotNull(center)
        assertEquals(0.5f, center!!.first, 1e-4f)
        assertEquals(0.5f, center.second, 1e-4f)

        // Landscape 1:1 fitted box (e.g. 408 x 183.6)
        val quarter = SolPipSizing.normalizeTouch(102f, 137.7f, 408f, 183.6f)
        assertNotNull(quarter)
        assertEquals(0.25f, quarter!!.first, 1e-4f)
        assertEquals(0.75f, quarter.second, 1e-4f)

        // Swipe ending outside fitted frame box clamps cleanly to [0f, 1f]
        val clamped = SolPipSizing.normalizeTouch(-42f, 999f, 300f, 300f)
        assertNotNull(clamped)
        assertEquals(0f, clamped!!.first, 1e-5f)
        assertEquals(1f, clamped.second, 1e-5f)

        // Degenerate or non-finite box rejects touch cleanly
        assertNull(SolPipSizing.normalizeTouch(10f, 10f, 0f, 300f))
        assertNull(SolPipSizing.normalizeTouch(Float.NaN, 10f, 300f, 300f))
    }

    @Test
    fun imeSafePipLayoutLiftsCollapsedAndExpandedPipAboveKeyboardAndLeavesComposerUncovered() {
        // Portrait phone (2400px tall) with IME closed -> collapsed PiP rests cleanly above composer
        val closed = computeImeSafePipLayout(
            areaHeight = 2400f,
            safeTop = 96f,
            navBottom = 64f,
            imeBottom = 0f,
            topChromePx = 160f,
            bottomChromePx = 330f,
            minStagePx = 220f,
            expanded = false,
        )
        assertEquals(394f, closed.collapsedBottom, 1e-3f)
        assertEquals(256f, closed.collapsedTop, 1e-3f)
        assertEquals(394f, closed.scrimBottomClearancePx, 1e-3f)

        // User taps input box after finishing a task -> IME opens (820px) -> collapsed PiP lifts cleanly above IME+composer!
        val openCollapsed = computeImeSafePipLayout(
            areaHeight = 2400f,
            safeTop = 96f,
            navBottom = 64f,
            imeBottom = 820f,
            topChromePx = 160f,
            bottomChromePx = 330f,
            minStagePx = 220f,
            expanded = false,
        )
        assertEquals(1150f, openCollapsed.collapsedBottom, 1e-3f)
        assertTrue("Collapsed PiP must have ample stage height above IME+composer", 2400f - openCollapsed.collapsedTop - openCollapsed.collapsedBottom >= 900f)

        // User taps input box while PiP is expanded -> dim scrim clears bottom composer and expanded PiP rises above IME!
        val openExpanded = computeImeSafePipLayout(
            areaHeight = 2400f,
            safeTop = 96f,
            navBottom = 64f,
            imeBottom = 820f,
            topChromePx = 160f,
            bottomChromePx = 330f,
            minStagePx = 220f,
            expanded = true,
        )
        assertEquals(1150f, openExpanded.expandedSafeBottom, 1e-3f)
        assertEquals(1150f, openExpanded.scrimBottomClearancePx, 1e-3f)
    }
}
