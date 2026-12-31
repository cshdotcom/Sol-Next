// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway.PROTO_OPENAI as CHAT
import ai.sol.next.core.net.SolProviderGateway.PROTO_OPENAI_RESPONSES as RESPONSES
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerifiedRelayRoutesTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "owner-account-123"
    private val route = PrimaryRouteSnapshot(
        "https://relay.test/Case/v1", "fixture-key-567", "ywd/z-ai/glm-5.3-flash", "newapi",
    )
    private var now = 42L
    private fun cache(folder: File) = VerifiedRelayRoutes(folder) { now }

    // A different directory forces the next instance to use only the persisted bytes.
    private fun coldCopy(folder: File): VerifiedRelayRoutes {
        val copy = temp.newFolder()
        val file = folder.listFiles()!!.single()
        file.copyTo(File(copy, file.name))
        return cache(copy)
    }

    @Test fun privateDiskRecordSurvivesRestartAndIsBoundToEveryPartOfTheRoute() {
        val dir = temp.newFolder()
        val live = cache(dir)
        live.remember(owner, route, CHAT)
        val bytes = dir.listFiles()!!.single().readBytes().toString(Charsets.ISO_8859_1)
        for (s in listOf(owner, route.baseUrl, route.apiKey, route.model, route.protocol, CHAT))
            assertFalse(bytes.contains(s))
        val restored = coldCopy(dir)
        assertEquals(CHAT, restored.preference(owner, route.copy(protocol = "new_api")))
        assertNull(restored.preference("", route))
        for (other in listOf(
            route.copy(baseUrl = "https://relay.test/case/v1"),
            route.copy(baseUrl = route.baseUrl + "/more"),
            route.copy(apiKey = "different"),
            route.copy(model = "z-ai/glm-5.3-flash"),
            route.copy(protocol = "auto"),
            route.copy(model = route.model + "f", apiKey = route.apiKey.drop(1)),
        )) assertNull(restored.preference(owner, other))
    }

    @Test fun staleFailuresAndInvalidWiresCannotOverwriteTheLastValidSelection() {
        val dir = temp.newFolder()
        val one = cache(dir)
        val two = cache(dir)
        val local = route.copy(apiKey = "", allowKeylessLocal = true)
        one.remember("", local, CHAT)
        assertEquals(CHAT, two.preference("", local))
        two.remember("", local, RESPONSES)
        one.forget("", local, CHAT)
        one.remember("", local, "auto")
        assertEquals(RESPONSES, one.preference("", local))
        assertEquals(RESPONSES, coldCopy(dir).preference("", local))
        one.forget("", local, RESPONSES)
        assertNull(two.preference("", local))
        assertNull(coldCopy(dir).preference("", local))
    }

    @Test fun aDayOfAgeOrClockRollbackExpiresEvenOnColdRead() {
        val dir = temp.newFolder()
        val live = cache(dir)
        live.remember(owner, route, CHAT)
        now += TimeUnit.DAYS.toMillis(1) - 1
        assertEquals(CHAT, live.preference(owner, route))
        now++
        assertNull(live.preference(owner, route))
        assertNull(coldCopy(dir).preference(owner, route))
        live.remember(owner, route, RESPONSES)
        now--
        assertNull(coldCopy(dir).preference(owner, route))
        assertNull(live.preference(owner, route))
    }

    @Test fun unavailableStorageKeepsLiveHintAndCorruptBytesBecomeACacheMiss() {
        val dir = temp.newFile()
        val one = cache(dir)
        one.remember(owner, route, CHAT)
        assertEquals(CHAT, cache(dir).preference(owner, route))
        assertTrue(dir.delete())
        one.remember(owner, route, CHAT)
        assertEquals(CHAT, coldCopy(dir).preference(owner, route))
        val file = dir.listFiles()!!.single()
        file.writeBytes(file.readBytes().apply { this[lastIndex] = 2 })
        assertNull(coldCopy(dir).preference(owner, route))
        file.writeBytes(ByteArray(1_000_000))
        assertNull(coldCopy(dir).preference(owner, route))
    }

    @Test fun concurrentSessionsKeepDistinctAccountsWithinABoundedIndex() {
        val dir = temp.newFolder()
        val worker = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        try {
            val jobs = (0 until 64).map { id ->
                worker.submit {
                    val client = cache(dir)
                    start.await()
                    client.remember("owner-$id", route, CHAT)
                }
            }
            start.countDown()
            jobs.forEach { it.get(20, TimeUnit.SECONDS) }
        } finally {
            worker.shutdownNow()
        }
        val reload = coldCopy(dir)
        repeat(64) { assertEquals(CHAT, reload.preference("owner-$it", route)) }
        val size = dir.listFiles()!!.single().length()
        assertTrue(size < 4096L)
        cache(dir).remember("new", route, RESPONSES)
        val bounded = coldCopy(dir)
        assertEquals(RESPONSES, bounded.preference("new", route))
        assertEquals(63, (0 until 64).count { bounded.preference("owner-$it", route) != null })
        assertEquals(size, dir.listFiles()!!.single().length())
    }
}
