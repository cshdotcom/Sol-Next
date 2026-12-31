package ai.sol.next.os

import org.junit.Assert.*
import org.junit.Test

class SolOsAccessibilityServiceClickTest {
    private data class Node(val window: Int, val id: Int)
    private val leaf = Node(1, 3)

    @Test fun twoClickableAncestorsAreDistinctFromAnEqualSizeCoverAndAnotherWindow() {
        fun check(cover: Node?, expected: Boolean) {
            val released = mutableListOf<Int>()
            val actual = MainScreenClickGuard.ancestor(leaf, cover, {
                if (it.id > 1) Node(1, it.id - 1) else null
            }) { released.add(it.id) }
            assertEquals(expected, actual)
            assertEquals(when (cover) {
                null, leaf -> emptyList()
                Node(1, 2) -> listOf(2)
                else -> listOf(2, 1)
            }, released)
        }
        check(Node(1, 2), true)
        check(Node(1, 1), true)
        check(Node(1, 4), false)
        check(Node(2, 1), false)
        check(null, false)
        check(leaf, false)
    }

    @Test fun boundedTraversalReleasesOnlyBorrowedParents() {
        var calls = 0
        val released = mutableListOf<Node>()
        assertFalse(MainScreenClickGuard.ancestor(leaf, Node(1, 99), {
            calls++
            Node(1, it.id + 1)
        }) { released.add(it) })
        assertEquals(48, calls)
        assertEquals(calls, released.distinct().size)
        assertFalse(MainScreenClickGuard.ancestor(leaf, Node(1, 9), { it }) { fail("owned node") })
    }

    @Test fun unknownBinderReceiptConsumesMainClickWithoutChangingSecondaryFallbacks() {
        assertEquals(MainScreenClickGuard.UNCERTAIN, MainScreenClickGuard.unconfirmed(0, false))
        assertEquals(MainScreenClickGuard.UNCERTAIN, MainScreenClickGuard.unconfirmed(0, true))
        assertEquals("cli_click_uncertain", MainScreenClickGuard.unconfirmed(5, true))
        assertNull(MainScreenClickGuard.unconfirmed(5, false))
    }

    @Test fun boundedWalkDoesNotFetchNodesOutsideItsVisitBudget() {
        fun walk(bounded: Boolean, limit: Int, width: Int, missing: Boolean): Pair<List<Int>, Int> {
            val queue = ArrayDeque<Int>()
            val seen = mutableListOf<Int>()
            var reads = 0
            queue.addLast(0)
            while (queue.isNotEmpty() && seen.size < limit) {
                val parent = queue.removeFirst()
                seen.add(parent)
                fun read(i: Int): Int? {
                    reads++
                    return if (missing && i % 3 == 1) null else parent * width + i + 1
                }
                if (bounded) {
                    enqueueBfsChildren(width, limit - seen.size - queue.size, ::read, queue::addLast)
                } else {
                    for (i in 0 until width) read(i)?.let(queue::addLast)
                }
            }
            return seen to reads
        }
        val before = walk(false, 1_200, 4, false)
        val after = walk(true, 1_200, 4, false)
        assertEquals(before.first, after.first)
        assertEquals(4_800, before.second)
        assertEquals(1_199, after.second)
        for (limit in listOf(1, 10, 28, 220, 400, 650, 720, 1_200)) {
            for (width in listOf(1, 3, 18)) {
                val old = walk(false, limit, width, true)
                val fresh = walk(true, limit, width, true)
                assertEquals(old.first, fresh.first)
                assertTrue(fresh.second <= old.second)
            }
        }
    }
}
