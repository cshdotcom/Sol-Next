package ai.sol.next.bg

import ai.sol.next.bg.WirelessActivityProfile.Mode
import org.junit.Assert.*
import org.junit.Test

class WirelessActivityProfileTest {
    private var saved = Mode.AUTO
    private var value = "1"
    private val writes = mutableListOf<String>()
    private val profile = WirelessActivityProfile(saved) { saved = it; true }
    private fun shell(command: String): Pair<Int, String> {
        if (command == "settings get global always_finish_activities") return 0 to value
        assertTrue(command.startsWith("settings put global always_finish_activities "))
        assertTrue(saved == Mode.SAVED || saved == Mode.RESTORE)
        value = command.takeLast(1)
        writes += value
        return 0 to ""
    }

    @Test fun freshPairAdjustsOnceAndRestoreSurvivesReconnect() {
        profile.reconcile(freshPairing = true, run = ::shell)
        profile.reconcile(run = ::shell)
        assertEquals(Mode.APPLIED, saved)
        profile.reconcile(enable = false)
        assertEquals(Mode.RESTORE, saved)
        WirelessActivityProfile(saved) { saved = it; true }.reconcile(run = ::shell)
        assertEquals(Mode.OFF, saved)
        assertEquals(listOf("0", "1"), writes)
    }

    @Test fun neverOverridesUserChangeOrReenablesOnReconnection() {
        profile.reconcile(freshPairing = true, run = ::shell)
        value = "1"
        profile.reconcile(run = ::shell)
        profile.reconcile(freshPairing = true, run = ::shell)
        assertEquals(Mode.USER, saved)
        profile.reconcile(enable = false, run = ::shell)
        assertEquals(listOf("0"), writes)
    }

    @Test fun archivedPairingsAndUnknownOrHealthyValuesDoNotWrite() {
        profile.reconcile(run = ::shell)
        assertEquals(Mode.USER, saved)
        for (item in listOf("0", "null", "unknown", "Exception")) {
            value = item
            profile.reconcile(enable = true, run = ::shell)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun storageFailureOrLostShellNeverClaimsSuccess() {
        WirelessActivityProfile(Mode.AUTO) { false }.reconcile(freshPairing = true, run = ::shell)
        assertTrue(writes.isEmpty())
        profile.reconcile(freshPairing = true) { if (it.contains(" put ")) null else shell(it) }
        assertTrue(profile.failure.value)
        assertNotEquals(Mode.APPLIED, saved)
    }
}
