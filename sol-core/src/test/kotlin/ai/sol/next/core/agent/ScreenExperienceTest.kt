package ai.sol.next.core.agent

import ai.sol.next.core.frontier.SolWorldModelEngine
import ai.sol.next.core.graph.OsDriverPort
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScreenExperienceTest {
    private val pkg = "private.calendar"
    private val tap = LocalScreenAgent.Step(LocalScreenAgent.Verb.PRESS, "日程")
    private val check = LocalScreenAgent.Step(LocalScreenAgent.Verb.CHECK, "已安排")
    private val back = LocalScreenAgent.Step(LocalScreenAgent.Verb.BACK)
    private val plan = LocalScreenAgent.parse("打开日历，点击日程，确认显示已安排")!!
    private val entry = UiElement(1, "tab", "日程", resourceId = "private/tab", clickable = true,
        bounds = UiBounds(30, 900, 330, 980))
    private val title = UiElement(2, "text", "本周", bounds = UiBounds(40, 70, 360, 140))
    private val home = UiSnapshot(1, 7, pkg = pkg, activity = "PrivateHome", elements = listOf(entry, title),
        ocrSummary = "private OCR contents", imageBase64 = "private image")
    private val detail = home.copy(snapshotId = 2, activity = "Detail",
        elements = listOf(entry.copy(selected = true), title.copy(label = "已安排")))
    private val model = SolWorldModelEngine()
    private val context = ScreenExperience(model, pkg, "1")

    @Test fun aColdStartAndAnUnseenStepNeverBorrowEvidenceFromAnotherPage() {
        assertTrue(context.preview(plan).isEmpty())
        repeat(3) { context.begin(home, tap, check)!!.observe(detail, true) }
        val another = home.copy(activity = "Another")
        context.begin(another, tap, check)!!.observe(another, false)
        val before = model.encode()
        val paths = context.preview(plan)
        assertEquals(2, paths.size)
        assertTrue(paths.first().complete)
        assertFalse(paths.last().complete)
        assertEquals("HIGH_CONFIDENCE", paths.first().steps.single().riskFlag)
        assertEquals(3, paths.first().steps.single().priorTrials)
        assertEquals(1, model.snapshot.value.skills)
        val longer = plan.copy(steps = plan.steps + back + tap)
        val unknown = context.preview(longer).first()
        assertFalse(unknown.complete)
        assertEquals(2, unknown.steps.size)
        assertEquals(0, unknown.steps.last().priorTrials)
        assertEquals(before, model.encode())
        context.begin(detail, back)!!.observe(home, true)
        val cyclic = context.preview(longer).first { it.cycle }
        assertFalse(cyclic.complete)
        assertEquals(2, cyclic.steps.size)
    }

    @Test fun accuracyIsMeasuredBeforeAnActionNotFittedToItsResult() {
        val first = context.begin(home, tap)!!
        val simultaneous = context.begin(home, tap)!!
        first.observe(detail, true)
        first.observe(home, false)
        simultaneous.observe(detail, true)
        assertEquals(2L, model.snapshot.value.totalTransitions)
        assertEquals(0L, model.snapshot.value.predictions)
        context.begin(home, tap)!!.observe(detail, true)
        assertEquals(1L, model.snapshot.value.hits)
        assertTrue(context.hints(home).contains("#1"))
        context.begin(home, tap)!!.observe(detail.copy(activity = "Elsewhere"), true)
        assertEquals(1L, model.snapshot.value.hits)
        assertEquals(2L, model.snapshot.value.predictions)
        context.begin(home, tap)!!.observe(home, false)
        assertEquals(3L, model.snapshot.value.predictions)
        assertEquals(0, model.snapshot.value.skills)
        assertEquals(80, model.snapshot.value.avgSuccessPct)
        assertEquals("", context.hints(home))
    }

    @Test fun rejectForeignFramesExpiredOrReplacedAppsAndRetiredCallbacks() {
        val trial = context.begin(home, tap, check)!!
        trial.observe(detail.copy(displayId = 0), true)
        trial.observe(detail.copy(pkg = "different"), true)
        trial.observe(detail.copy(focusedInput = FocusedInputSnapshot(isPassword = true)), true)
        trial.observe(null, false)
        assertEquals(0L, model.snapshot.value.totalTransitions)
        val switched = ScreenExperience(model, pkg, "1") { false }
        assertNull(switched.begin(home, tap))
        assertNull(context.begin(home.copy(elements = listOf(entry.copy(fromOcr = true))), tap))
        val time = longArrayOf(10)
        val timed = SolWorldModelEngine(now = { time[0] })
        val current = ScreenExperience(timed, pkg, "1")
        current.begin(home, tap, check)!!.observe(detail, true)
        assertTrue(ScreenExperience(timed, pkg, "2").preview(plan).isEmpty())
        assertEquals(1, current.begin(home, tap, check)!!.prediction.priorTrials)
        assertEquals(0, current.begin(home.copy(activity = "Revised"), tap, check)!!.prediction.priorTrials)
        time[0] += 31L * 86_400_000
        assertTrue(current.preview(plan).isEmpty())
        assertEquals(0, current.begin(home, tap, check)!!.prediction.priorTrials)
    }

    @Test fun encryptedOwnerCanPersistOpaqueBoundedDataAndDiscardInflightPredictions() {
        val search = LocalScreenAgent.Step(LocalScreenAgent.Verb.SEARCH, "private query")
        context.begin(home, search)!!.observe(detail, true)
        context.begin(home, tap, check)!!.observe(detail, true)
        val data = model.encode()
        for (text in listOf(pkg, "PrivateHome", "private", "日程", "已安排", "private/tab", "Detail"))
            assertFalse("Unexpected $text", data.contains(text))
        val restored = SolWorldModelEngine().also { it.restore(data) }
        val resumed = ScreenExperience(restored, pkg, "1")
        assertEquals(1, resumed.begin(home, search.copy(target = "other query"))!!.prediction.priorTrials)
        val fromOldRun = resumed.begin(home, tap)!!
        restored.setEnabled(false)
        assertNull(resumed.begin(home, tap))
        assertTrue(resumed.preview(plan).isEmpty())
        restored.setEnabled(true)
        fromOldRun.observe(detail, true)
        assertEquals(2L, restored.snapshot.value.totalTransitions)
        val beforeClear = resumed.begin(home, tap)!!
        restored.clear()
        beforeClear.observe(detail, true)
        assertEquals(0L, restored.snapshot.value.totalTransitions)
    }

    @Test fun migratesLegacyPrimaryAndBackupWithoutLeakingActionLabelsOrRestoringClearedData() {
        val dir = Files.createTempDirectory("experience").toFile()
        try {
            val file = dir.resolve("graph.json")
            val backup = dir.resolve("graph.json.bak")
            val old = """{"version":1,"edges":[{"fromState":"PrivateHome","actionSig":"click:secretTarget","toState":"PrivateDetails","successes":3,"lastSeenMs":${System.currentTimeMillis()}}]}"""
            file.writeText(old)
            backup.writeText(old)
            val migrated = SolWorldModelEngine(file)
            assertEquals(3, migrated.predictAction("PrivateHome", "click:secretTarget").priorTrials)
            assertFalse(backup.exists())
            assertFalse(file.readText().contains("Private"))
            assertFalse(file.readText().contains("secretTarget"))
            migrated.setEnabled(false)
            val disabled = SolWorldModelEngine(file)
            assertFalse(disabled.snapshot.value.enabled)
            assertEquals("", disabled.formatScreenPriors("PrivateHome"))
            assertEquals(0, disabled.predictAction("PrivateHome", "click:secretTarget").priorTrials)
            disabled.clear()
            assertEquals(0, SolWorldModelEngine(file).snapshot.value.uniqueEdges)
        } finally {
            dir.deleteRecursively()
        }
    }

    private inner class Port(val destination: UiSnapshot) : OsDriverPort {
        var presses = 0
        override fun isConnected() = true
        override fun currentForegroundPackage() = pkg
        override fun readUiGraphSummary() = ""
        override suspend fun tap(xNorm: Int, yNorm: Int): String = error("No coordinate fallback")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = error("No exploration")
        override suspend fun openApp(query: String): String = error("Already open")
        override suspend fun globalAction(action: String): String = error("No backtracking")
        override suspend fun awaitForegroundChange(timeoutMs: Long) {}
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean) =
            if (presses > 0) destination else home
        override suspend fun groundedClick(id: Int?, text: String?, xNorm: Int?, yNorm: Int?, longPress: Boolean,
                                           longPressDurationMs: Long): GroundedActionResult {
            assertEquals(1, id)
            presses++
            return GroundedActionResult(true, "Dispatched")
        }
    }

    @Test fun executionNeverTreatsStrongPriorsAsCompletionAndStopsRepeatingUnverifiedClicks() = runBlocking {
        var now = 500L
        val graph = SolWorldModelEngine(now = { now })
        val local = ScreenExperience(graph, pkg, "1")
        val memory = AppEntryMemory().context(pkg, "1", local)
        suspend fun execute(port: Port) = LocalScreenAgent.run(plan, port, LocalActionRanker(),
            SolSensitiveGuard.SensitivePolicy(), pkg, pinnedDisplay = 7, learning = memory)!!
        repeat(3) {
            val good = Port(detail)
            assertTrue(execute(good).verified)
            assertEquals(1, good.presses)
        }
        assertEquals(1, graph.snapshot.value.skills)
        repeat(2) {
            val stalled = Port(home.copy(snapshotId = 3))
            assertFalse(execute(stalled).verified)
            assertEquals(1, stalled.presses)
        }
        assertEquals(0, graph.snapshot.value.skills)
        val retry = Port(detail)
        assertFalse(execute(retry).verified)
        assertEquals(0, retry.presses)
        assertEquals(5L, graph.snapshot.value.totalTransitions)
        assertFalse(local.begin(home, tap, check.copy(target = "另一个结果"))!!.avoidRepeat)
        now += 301_000
        assertTrue(execute(retry).verified)
        assertEquals(1, retry.presses)
    }
}
