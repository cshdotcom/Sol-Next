// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.personal.LoginRecoveryFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileMatchReceiptsTest {
    @get:Rule val dir = TemporaryFolder()
    private val login = "tester@123"
    private val thread = "current-thread"
    private val detail = "离线对局暂停。已核对 0 个半回合，已送出 1 次单击。\n记录 "

    @Test fun coldStartScopeAndFirstNativeOutcomeArePreserved() = runBlocking {
        val receipts = MobileMatchReceipts({ dir.root })
        receipts.record(login, thread, "turn-1", false, detail)
        receipts.record(login, thread, "turn-1", true, "成功")
        val restored = MobileMatchReceipts({ dir.root })
        val entry = requireNotNull(restored.latest(login, thread))
        assertFalse(entry.finished)
        assertEquals(detail, entry.detail)
        assertNull(restored.latest(login, "different"))
        assertNull(restored.latest("tester@124", thread))
        assertNull(restored.latest("another@123", thread))
        assertNull(restored.latest(login, "/"))
        val blob = dir.root.walkTopDown().single { it.extension == "enc" }.readBytes().decodeToString()
        for (secret in listOf(login, thread, detail)) assertFalse(blob.contains(secret))
        restored.record(login, thread, "turn-2", true, "对局结束")
        assertTrue(requireNotNull(restored.latest(login, thread)).finished)
    }

    @Test fun invalidProvenanceAndExpiredRecordsDoNotSurface() = runBlocking {
        var clock = 100L
        val receipts = MobileMatchReceipts({ dir.root }) { clock }
        receipts.record("", thread, "turn-1", false, detail)
        receipts.record(login, "/", "turn-1", false, detail)
        receipts.record(login, thread, "", false, detail)
        receipts.record(login, thread, "turn-1", false, "")
        assertEquals(0L, receipts.revision.value)
        receipts.record(login, thread, "turn-1", false, detail)
        assertNotNull(receipts.latest(login, thread))
        clock += LoginRecoveryFile.RETENTION + 1
        assertNull(receipts.latest(login, thread))
    }

    @Test fun diskErrorsKeepTheCurrentNativeReceiptAndNeverReplayAnAction() = runBlocking {
        val receipts = MobileMatchReceipts({ error("disk unavailable") })
        receipts.record(login, thread, "turn-1", false, detail)
        assertEquals(1L, receipts.revision.value)
        assertEquals(detail, receipts.latest(login, thread)?.detail)
        assertNull(receipts.latest(login, "elsewhere"))
    }
}
