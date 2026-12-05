/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.vision.SolPaddleOcrEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock

/**
 * JVM regression guards for multi-virtual-screen crash hardening:
 *  - Shared EGLDisplay teardown safety (no `eglTerminate` in `SolGpuVirtualDisplayTee.kt`)
 *  - 720p multi-screen memory cap & `maxImages >= 4` producer buffer depth
 *  - `SolPaddleOcrEngine.close()` mutual exclusion under `inferenceLock`
 *  - `SolNextApp` `"slot_"` interaction turnId isolation guard
 *  - `SolBgShellService` unique virtual display naming compatible with `isSolInternalVirtualDisplayName`
 */
class SolMultiScreenCrashRegressionTest {

    private fun resolveAppSource(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        assertTrue("Expected source file to exist at $relativePath or ${fromRoot.path}", fromRoot.exists())
        return fromRoot
    }

    private fun stripKotlinComments(source: String): String {
        val withoutBlock = source.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        return withoutBlock.replace(Regex("""//[^\n]*"""), "")
    }

    @Test
    fun gpuVirtualDisplayTeeNeverCallsEglTerminate() {
        val teeFile = resolveAppSource("src/main/java/ai/sol/next/bg/SolGpuVirtualDisplayTee.kt")
        val codeOnly = stripKotlinComments(teeFile.readText(Charsets.UTF_8))
        val eglTerminateCall = Regex("""\beglTerminate\s*\(""")
        assertFalse(
            "SolGpuVirtualDisplayTee.kt must NEVER call eglTerminate(...) on process-shared EGL_DEFAULT_DISPLAY",
            eglTerminateCall.containsMatchIn(codeOnly),
        )
    }

    @Test
    fun multiScreenPoolEnforces720pPortraitCapAndAtLeastFourImageReaderBuffers() {
        assertTrue(
            "Multi-screen pool short side must be capped at <= 720px",
            SolMultiVirtualScreenPool.POOL_MAX_SHORT_SIDE <= 720,
        )
        assertTrue(
            "Multi-screen pool ImageReader maxImages must be >= 4 to prevent EGL producer starvation",
            SolMultiVirtualScreenPool.POOL_IMAGE_READER_MAX_IMAGES >= 4,
        )

        // Standard 1080x2400 @ 420dpi -> exact 720x1600 @ 280dpi (56% RAM cut, identical 411.4dp width & 20:9 aspect)
        val (w1080, h1080, dpi1080) = SolMultiVirtualScreenPool.computePoolPortraitDisplaySpec(1080, 2400, 420)
        assertEquals(720, w1080)
        assertEquals(1600, h1080)
        assertEquals(280, dpi1080)
        assertEquals(0, w1080 % 8)
        assertEquals(0, h1080 % 8)

        // 2K flagship 1440x3200 @ 560dpi -> capped at 720x1600 @ 280dpi
        val (w2k, h2k, dpi2k) = SolMultiVirtualScreenPool.computePoolPortraitDisplaySpec(1440, 3200, 560)
        assertTrue("2K flagship short side must be capped <= 720, got $w2k", w2k <= 720)
        assertEquals(720, w2k)
        assertEquals(1600, h2k)
        assertEquals(280, dpi2k)

        // 1.5K 1220x2712 @ 480dpi -> capped <= 720 and 8px aligned with safe logical dp
        val (w15k, h15k, dpi15k) = SolMultiVirtualScreenPool.computePoolPortraitDisplaySpec(1220, 2712, 480)
        assertTrue("1.5K short side must be <= 720, got $w15k", w15k <= 720)
        assertEquals(0, w15k % 8)
        assertEquals(0, h15k % 8)
        assertTrue("Logical dp width must remain >= 360dp, got ${w15k * 160f / dpi15k}", w15k * 160f / dpi15k >= 359.5f)

        // Landscape raw dimensions normalize to portrait <= 720 short side
        val (wLand, hLand, _) = SolMultiVirtualScreenPool.computePoolPortraitDisplaySpec(2400, 1080, 420)
        assertEquals(720, wLand)
        assertEquals(1600, hLand)
    }

    @Test
    fun paddleOcrCloseBlocksUntilInferenceLockIsReleased() {
        val closeStarted = CountDownLatch(1)
        val closeFinished = CountDownLatch(1)
        val closedWhileLocked = AtomicBoolean(false)
        val closeFailure = AtomicReference<Throwable?>(null)

        val closerThread = Thread({
            closeStarted.countDown()
            try {
                SolPaddleOcrEngine.close()
                closeFinished.countDown()
            } catch (t: Throwable) {
                closeFailure.set(t)
                closeFinished.countDown()
            }
        }, "test-paddle-close-race")

        SolPaddleOcrEngine.inferenceLock.withLock {
            closerThread.start()
            assertTrue("Closer thread did not start in time", closeStarted.await(2, TimeUnit.SECONDS))
            // While inference holds inferenceLock, close() MUST block and NEVER free OrtSession* concurrently.
            closedWhileLocked.set(closeFinished.await(80, TimeUnit.MILLISECONDS))
        }

        assertFalse("SolPaddleOcrEngine.close() bypassed inferenceLock while inference was active!", closedWhileLocked.get())
        assertTrue("SolPaddleOcrEngine.close() did not finish after inferenceLock release", closeFinished.await(2, TimeUnit.SECONDS))
        assertEquals(null, closeFailure.get())

        // Concurrent repeated closes under contention must remain deadlock-free and exception-free.
        val workers = List(4) { idx ->
            Thread({
                repeat(20) {
                    SolPaddleOcrEngine.close()
                }
            }, "test-paddle-close-$idx").apply { start() }
        }
        workers.forEach { it.join(2_000L) }
        workers.forEach { assertFalse("Worker thread ${it.name} hung during concurrent close()", it.isAlive) }
    }

    @Test
    fun solNextAppSlotTurnIdGuardProtectsMainSessionFromVirtualScreenStopRequests() {
        assertFalse(SolNextApp.shouldStopMainSessionForInteractionTurn("slot_1"))
        assertFalse(SolNextApp.shouldStopMainSessionForInteractionTurn("slot_vs_42"))
        assertFalse(SolNextApp.shouldStopMainSessionForInteractionTurn("wb_board_1"))
        assertFalse(SolNextApp.shouldStopMainSessionForInteractionTurn("takeover_99"))
        assertTrue(SolNextApp.shouldStopMainSessionForInteractionTurn("turn_main_1"))
        assertTrue(SolNextApp.shouldStopMainSessionForInteractionTurn("main_session_7"))
        assertTrue(SolNextApp.shouldStopMainSessionForInteractionTurn(""))
    }

    @Test
    fun bgShellServiceUniqueDisplayNamesMatchInternalVirtualDisplayFilter() {
        val names = (1..8).map { seq -> SolBgShellService.formatVirtualDisplayName(seq) }
        assertEquals("Every created VirtualDisplay must get a unique display name", 8, names.toSet().size)
        for (name in names) {
            assertTrue("Expected sol-next-bg-* prefix, got $name", name.startsWith("${SolBgShellService.VIRTUAL_DISPLAY_NAME}-"))
            assertTrue(
                "Unique name '$name' must match SolBgShellService.isSolInternalVirtualDisplayName",
                SolBgShellService.isSolInternalVirtualDisplayName(name),
            )
        }
        assertTrue(SolBgShellService.isSolInternalVirtualDisplayName(SolBgShellService.VIRTUAL_DISPLAY_NAME))
        assertFalse(SolBgShellService.isSolInternalVirtualDisplayName("HDMI-1"))
        assertFalse(SolBgShellService.isSolInternalVirtualDisplayName("CarPlayDisplay"))
    }
}
