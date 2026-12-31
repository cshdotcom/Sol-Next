// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Test

class OfflineUciTest {
    private val missing = File("nonexistent-offline-uci-test-engine")

    @Test fun variantNamesCannotCarryOptionsOrCommands() {
        for (value in listOf("", "name value", "../engine", "demo\nquit", "a\r", "demo\u0000", "a".repeat(49))) {
            assertThrows(IllegalArgumentException::class.java) { OfflineUci(missing, value) }
        }
    }

    @Test fun malformedMovesAreRejectedBeforeLookingUpLegalMoves() {
        OfflineUci(missing, "demo").use { engine ->
            for (command in listOf("", "0000", "a1a2 b2b3", "go perft 1", "a1a2\nquit", "a1a2\r", "a111a2", "a1a2\u0000")) {
                assertThrows(IllegalArgumentException::class.java) { engine.advance(command) }
            }
            // A valid coordinate must still be proved legal against a running engine.
            for (move in listOf("a2a4", "b3b10", "i10i9", "b7b8q", "P@e4")) {
                assertThrows(IllegalStateException::class.java) {
                    OfflineUci(missing, "demo").use { it.advance(move) }
                }
            }
        }
    }

    @Test fun unavailableEngineDoesNotInventAPositionOrKeepRunning() {
        OfflineUci(missing, "demo").use { engine ->
            assertThrows(IllegalStateException::class.java) { engine.start() }
            assertThrows(IllegalStateException::class.java) { engine.current() }
            assertThrows(IllegalStateException::class.java) { engine.legal() }
            assertThrows(IllegalStateException::class.java) { engine.best() }
        }
    }

    @Test fun closeIsIdempotentAndTerminal() {
        val engine = OfflineUci(missing, "demo")
        engine.close()
        engine.close()
        assertThrows(IllegalStateException::class.java) { engine.start() }
        assertThrows(IllegalStateException::class.java) { engine.advance("a1a2") }
    }
}
