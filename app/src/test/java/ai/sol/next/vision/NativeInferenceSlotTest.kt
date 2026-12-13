package ai.sol.next.vision

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NativeInferenceSlotTest {
    @Test fun callerMayLeaveButItsDetectorCannotOverlapNextFrame()=runBlocking {
        val gate=NativeInferenceSlot()
        var releases=0
        lateinit var complete:(String?)->Unit
        val a=launch(start=CoroutineStart.UNDISPATCHED) { gate.run<String>({true},{releases++}) {complete=it} }
        a.cancelAndJoin()
        var started=false
        val b=async(start=CoroutineStart.UNDISPATCHED) {
            gate.run<String>({true},{releases++}) {started=true;it("next")}
        }
        assertFalse(started)
        assertEquals(0,releases)
        complete("stale")
        complete("second callback")
        assertEquals("next",withTimeout(2_000){b.await()})
        assertEquals(2,releases)
    }
    @Test fun cancelledQueueNeverStartsOrRetains()=runBlocking {
        val gate=NativeInferenceSlot()
        lateinit var complete:(String?)->Unit
        val first=async(start=CoroutineStart.UNDISPATCHED) {gate.run<String>({true},{}) {complete=it}}
        var count=0
        val second=launch(start=CoroutineStart.UNDISPATCHED) {
            gate.run<String>({count++;true},{count++}) { count++ }
        }
        second.cancelAndJoin()
        complete(null)
        assertNull(first.await())
        assertEquals(0,count)
    }
    @Test fun submissionFailureAndReleasedInputReturnPermitExactlyOnce()=runBlocking {
        val gate=NativeInferenceSlot()
        var releases=0
        assertNull(gate.run<Int>({false},{releases++}) {fail("invalid input")})
        val failed=runCatching {gate.run<Int>({true},{releases++}) {error("failed to start")}}
        assertTrue(failed.isFailure)
        assertEquals(1,releases)
        assertEquals(7,withTimeout(2_000){gate.run<Int>({true},{releases++}){it(7)}})
        assertEquals(2,releases)
    }
}
