// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.i18n

import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.*
import org.junit.Test

class MobileLanguagePackTest {
    private val keys = linkedSetOf("当前会话", "查看各屏", "任务报告")
    private fun pack(code: String = "ja", cache: Map<String, *> = emptyMap<String, String>()) =
        MobileLanguagePack(code, keys, cache)

    @Test fun firstCompositionKeepsItsSnapshotWhileTheLanguagePackIsPublished() {
        val selection = MobileLanguageSelection()
        assertNull(selection.value)
        selection.initialize()
        val first = Snapshot.takeMutableSnapshot()
        try {
            first.enter { assertNull(selection.value) }
            val ready = pack(cache = mapOf("当前会话" to "現在の会話"))
            selection.value = ready
            selection.initialize()
            first.enter { assertNull(selection.value) }
            assertSame(ready, selection.value)
            assertEquals("現在の会話", selection.value?.lookup("ja", "当前会话"))
        } finally {
            first.dispose()
        }
    }

    @Test fun coldLookupFromACompositionCanObserveTheEmptySelection() {
        SolLanguagePacks.initialize()
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            val reads = mutableSetOf<Any>()
            snapshot.enter {
                Snapshot.observe({ reads.add(it) }, null) {
                    assertNull(SolLanguagePacks.lookup("en", "当前会话"))
                }
            }
            assertEquals(1, reads.size)
        } finally {
            snapshot.dispose()
        }
    }

    @Test fun unrelatedTranslationDoesNotInvalidateObservedLabel() {
        val table = pack()
        val reads = mutableSetOf<Any>()
        val writes = mutableSetOf<Any>()
        Snapshot.observe({ reads.add(it) }, null) {
            assertNull(table.lookup("ja", "当前会话"))
        }
        assertEquals(1, reads.size)
        Snapshot.observe(null, { writes.add(it) }) {
            table.publish(mapOf("查看各屏" to "各画面を表示"))
        }
        assertEquals(1, writes.size)
        assertTrue(reads.intersect(writes).isEmpty())
        writes.clear()
        Snapshot.observe(null, { writes.add(it) }) {
            table.publish(mapOf("当前会话" to "現在の会話"))
        }
        assertEquals(reads, writes)
        assertEquals("現在の会話", table.lookup("ja", "当前会话"))
    }

    @Test fun cachedEntriesAreAvailableBeforeModelDownloadAndCountedOnlyOnce() {
        val cache = mutableMapOf("当前会话" to "現在の会話", "查看各屏" to " ")
        val table = pack(cache = cache)
        cache.clear()
        assertEquals("現在の会話", table.lookup("ja", "当前会话"))
        assertTrue(table.work.tryReceive().isFailure)
        assertEquals(1, table.count)
        table.publish(mapOf("当前会话" to "会話", "任务报告" to "タスクレポート"))
        assertEquals("会話", table.lookup("ja", "当前会话"))
        assertEquals(2, table.count)
    }

    @Test fun unknownAndDynamicTextCannotEnterTheQueueOrCache() {
        val table = pack(cache = mapOf("任意动态文字" to "obsolete", "查看各屏" to 4))
        val reads = mutableSetOf<Any>()
        Snapshot.observe({ reads.add(it) }, null) {
            assertNull(table.lookup("ja", "任意动态文字"))
            repeat(500) { assertNull(table.lookup("ja", "当前会话 $it")) }
            assertNull(table.lookup("ja", "文".repeat(321)))
            assertNull(table.lookup("fr", "当前会话"))
        }
        assertTrue(reads.isEmpty())
        table.publish(mapOf("未知" to "unknown", "当前会话" to "当前会话"))
        assertEquals(0, table.count)
        assertTrue(table.work.tryReceive().isFailure)
    }

    @Test fun repeatedReadsCoalesceAndFailedKeysCanRetry() {
        val table = pack()
        repeat(20) { assertNull(table.lookup("ja", "当前会话")) }
        assertEquals("当前会话", table.work.tryReceive().getOrThrow())
        assertTrue(table.work.tryReceive().isFailure)
        table.retryLater("当前会话")
        table.lookup("ja", "当前会话")
        assertEquals("当前会话", table.work.tryReceive().getOrThrow())
        table.publish(mapOf("当前会话" to "現在の会話"))
        assertEquals("現在の会話", table.lookup("ja", "当前会话"))
        assertTrue(table.work.tryReceive().isFailure)
    }

    @Test fun languageSwitchAndRetryOwnSeparateCellsAndRequests() {
        val old = pack()
        val french = pack("fr")
        val retry = pack()
        old.lookup("ja", "当前会话")
        french.lookup("fr", "任务报告")
        retry.lookup("ja", "查看各屏")
        old.publish(mapOf("当前会话" to "旧"))
        assertEquals("任务报告", french.work.tryReceive().getOrThrow())
        assertEquals("查看各屏", retry.work.tryReceive().getOrThrow())
        assertNull(retry.lookup("ja", "当前会话"))
        assertEquals(0, french.count)
        assertEquals(0, retry.count)
    }

    @Test fun basicLabelsResolveWithoutObservingOrActivatingDownloads() {
        val reads = mutableSetOf<Any>()
        Snapshot.observe({ reads.add(it) }, null) {
            assertEquals("タスク管理", SolLanguagePacks.lookup("ja", "任务中心"))
            assertEquals("Ajustes", SolLanguagePacks.lookup("es", "设置"))
            assertEquals("إرسال", SolLanguagePacks.lookup("ar", "发送"))
            assertNull(SolLanguagePacks.lookup("zh-CN", "任务中心"))
        }
        assertTrue(reads.isEmpty())
    }
}
