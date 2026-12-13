package ai.sol.next.voice

import ai.sol.next.voice.SolLiveVoiceEngine.UtteranceRoute
import ai.sol.next.voice.VoiceTaskMode.Choice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTaskModeTest {
    @Test fun oneApprovalNeverAuthorizesTheNextVoiceRequest() = runBlocking {
        for (route in listOf(UtteranceRoute.DEVICE_TASK, UtteranceRoute.ADD_TASK, UtteranceRoute.STEER_TASK)) {
            val modes = VoiceTaskMode()
            val answer = CompletableDeferred<Choice>()
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                modes.authorize(route, { true }) { answer.await() }
            }
            assertFalse(result.isCompleted)
            assertFalse(modes.enabled)
            answer.complete(Choice.EXECUTE)
            assertEquals(route, result.await())
            assertFalse(modes.enabled)
            assertEquals(UtteranceRoute.CHAT, modes.authorize(route, { true }) { Choice.CHAT })
            assertFalse(modes.enabled)
            assertNull(modes.authorize(route, { true }) { Choice.CANCEL })
            assertEquals(route, modes.authorize(route, { true }) { Choice.EXECUTE })
            assertFalse(modes.enabled)
        }
    }

    @Test fun manualTaskModeRemainsActiveUntilTheUserChangesIt() = runBlocking {
        val modes = VoiceTaskMode()
        modes.select(true)
        for (route in listOf(UtteranceRoute.DEVICE_TASK, UtteranceRoute.ADD_TASK, UtteranceRoute.STEER_TASK)) {
            assertEquals(route, modes.authorize(route, { true }) { error("Manual Task mode is selected") })
            assertTrue(modes.enabled)
        }
        modes.select(false)
        assertNull(modes.authorize(UtteranceRoute.DEVICE_TASK, { true }) { Choice.CANCEL })
        assertFalse(modes.enabled)
    }

    @Test fun manualSelectionWhileWaitingCannotApproveAnEarlierTranscript() = runBlocking {
        val modes = VoiceTaskMode()
        assertNull(modes.authorize(UtteranceRoute.DEVICE_TASK, { true }) {
            modes.select(true)
            Choice.EXECUTE
        })
        assertTrue(modes.enabled)
    }

    @Test fun onlyBoundOptionsCanApproveAndAChatReplyCannotRunAnAction() = runBlocking {
        val modes = VoiceTaskMode()
        for (language in listOf("zh-CN", "en", "ru")) {
            val prompt = modes.prompt(language)
            assertEquals(3, prompt.options.distinct().size)
            assertEquals(Choice.EXECUTE, prompt.answer(prompt.options.first(), cancelled = false))
            assertEquals(Choice.CANCEL, prompt.answer(prompt.options.first(), cancelled = true))
            for (answer in listOf("", "ok", "确认", prompt.options.last())) {
                assertEquals(Choice.CANCEL, prompt.answer(answer, cancelled = false))
            }
            assertEquals(UtteranceRoute.CHAT, modes.authorize(UtteranceRoute.DEVICE_TASK, { true }) {
                prompt.answer(prompt.options[1], cancelled = false)
            })
            assertNull(modes.authorize(UtteranceRoute.ADD_TASK, { true }) { Choice.CANCEL })
            assertFalse(modes.enabled)
        }
    }

    @Test fun staleAndCancelledPromptsCannotChangeTheMode() = runBlocking {
        val modes = VoiceTaskMode()
        var current = true
        assertNull(modes.authorize(UtteranceRoute.DEVICE_TASK, { current }) {
            current = false
            Choice.EXECUTE
        })
        assertNull(modes.authorize(UtteranceRoute.ADD_TASK, { false }) { error("Already expired") })
        val answer = CompletableDeferred<Choice>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            modes.authorize(UtteranceRoute.DEVICE_TASK, { true }) { answer.await() }
        }
        pending.cancelAndJoin()
        answer.complete(Choice.EXECUTE)
        assertFalse(modes.enabled)
    }

    @Test fun explicitTaskBypassesLengthDependentRoutingAndKeepsQuestionsConversational() {
        val target = "根据以下资料处理。" + "按顺序核对每一项。".repeat(210) +
            "打开手机上的设置，查看当前屏幕亮度。" + "按原顺序列出结果。".repeat(100)
        assertEquals(UtteranceRoute.DEVICE_TASK,
            SolLiveVoiceEngine.classifyUtterance(target, taskRunning = false))
        assertEquals(UtteranceRoute.ADD_TASK,
            SolLiveVoiceEngine.classifyUtterance(target, taskRunning = true))
        assertEquals(UtteranceRoute.DEVICE_TASK,
            SolLiveVoiceEngine.classifyUtterance(target, taskRunning = false, explicitTask = true))
        for (text in listOf("怎么打开设置？", "请不要打开微信", "How do I use maps?", "Как открыть настройки?")) {
            assertEquals(text, UtteranceRoute.CHAT,
                SolLiveVoiceEngine.classifyUtterance(text, taskRunning = false, explicitTask = true))
        }
    }

    @Test fun ongoingWorkDoesNotCaptureUnrelatedSpeechOrResumeAnUnpausedTask() {
        assertEquals(UtteranceRoute.CHAT, SolLiveVoiceEngine.classifyUtterance("今天阳光很好", taskRunning = true))
        assertEquals(UtteranceRoute.STEER_TASK,
            SolLiveVoiceEngine.classifyUtterance("改成蓝色", taskRunning = true))
        assertEquals(UtteranceRoute.ADD_TASK,
            SolLiveVoiceEngine.classifyUtterance("另外打开地图", taskRunning = true))
        assertEquals(UtteranceRoute.DEVICE_TASK,
            SolLiveVoiceEngine.classifyUtterance("帮我记一下下午开会", taskRunning = false))
        assertEquals(UtteranceRoute.STEER_TASK,
            SolLiveVoiceEngine.classifyUtterance("继续", taskRunning = true))
        assertEquals(UtteranceRoute.RESUME_TASK,
            SolLiveVoiceEngine.classifyUtterance("继续", taskRunning = true, taskPaused = true))
    }

    @Test fun emergencyControlsAndProgressDoNotWaitForTaskMode() = runBlocking {
        val modes = VoiceTaskMode()
        for ((text, expected) in listOf(
            "停" to UtteranceRoute.STOP_TASK, "停止执行" to UtteranceRoute.STOP_TASK,
            "暂停" to UtteranceRoute.PAUSE_TASK, "pause" to UtteranceRoute.PAUSE_TASK,
            "пауза" to UtteranceRoute.PAUSE_TASK, "进度如何" to UtteranceRoute.PROGRESS,
        )) {
            val route = SolLiveVoiceEngine.classifyUtterance(text, taskRunning = true)
            assertEquals(text, expected, route)
            assertEquals(route, modes.authorize(route, { true }) { error("Control must be immediate") })
        }
        assertFalse(modes.enabled)
    }
}
