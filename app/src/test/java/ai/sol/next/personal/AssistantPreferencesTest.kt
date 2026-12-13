package ai.sol.next.personal

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class AssistantPreferencesTest {
    private class MemoryStore:AssistantPreferences.Store {
        override var locked=false
        var writable=true
        var rows=emptyList<AssistantPreferences.Fact>()
        var disk=emptyList<AssistantPreferences.Fact>()
        var writes=0
        override fun facts()=rows
        override fun add(text:String):AssistantPreferences.Fact {
            writes++
            val item=rows.firstOrNull { it.text==text } ?: AssistantPreferences.Fact("f_${rows.size+1}",text)
            rows=rows.filterNot { it.id==item.id }+item
            if(writable) disk=rows
            return item
        }
        override fun remove(id:String):Boolean {
            writes++
            val found=rows.any { it.id==id }
            rows=rows.filterNot { it.id==id }
            if(writable) disk=rows
            return found
        }
        override fun persisted()=disk
    }

    @Test fun explicitSaveIsVisibleDeduplicatedAndExplainsPersonalization() {
        val store=MemoryStore()
        val result=AssistantPreferences.execute("记住我的偏好：喜欢靠窗座位。",store)!!
        assertTrue("f_1" in result && "本次没有调用模型" in result)
        assertTrue("个性化上下文" in result)
        assertEquals("喜欢靠窗座位。",store.disk.single().text)
        AssistantPreferences.execute("记住我的偏好：喜欢靠窗座位。",store)
        assertEquals(1,store.rows.size)
        assertTrue("喜欢靠窗座位。" in AssistantPreferences.execute("查看我的偏好",store)!!)
    }

    @Test fun deletionUsesExactIdOrWholeTextAndLeavesSimilarFactsAlone() {
        val store=MemoryStore()
        AssistantPreferences.execute("记住我的偏好：喜欢红茶",store)
        AssistantPreferences.execute("记住我的偏好：喜欢绿茶",store)
        val before=store.rows
        AssistantPreferences.execute("忘记偏好：茶",store)
        assertEquals(before,store.rows)
        assertTrue("已删除指定偏好" in AssistantPreferences.execute("忘记偏好：[f_1]",store)!!)
        assertEquals(listOf("喜欢绿茶"),store.disk.map { it.text })
        AssistantPreferences.execute("忘记偏好：喜欢绿茶",store)
        assertTrue(store.disk.isEmpty())
    }

    @Test fun secretsAreNeverEchoedOrStored() {
        val store=MemoryStore()
        for(secret in listOf("密码是 VeryPrivate456","验证码 123456","sk-" + "abcdefghijklmnopqrstuvwxyz123456","电话 13912345678")) {
            val output=AssistantPreferences.execute("记住我的偏好：$secret",store)!!
            assertFalse(output.contains(secret))
        }
        assertEquals(0,store.writes)
        store.rows=listOf(AssistantPreferences.Fact("f_secret","密码是 VeryPrivate456"))
        val output=AssistantPreferences.execute("查看我的偏好",store)!!
        assertFalse(output.contains("VeryPrivate456"))
        assertTrue(output.contains("已隐藏"))
    }

    @Test fun failedPersistenceIsNotReportedAsSavedOrDeleted() {
        val store=MemoryStore().apply { writable=false }
        assertTrue("尚未确认" in AssistantPreferences.execute("记住我的偏好：不吃辣",store)!!)
        store.writable=true
        AssistantPreferences.execute("记住我的偏好：不吃辣",store)
        store.writable=false
        assertTrue("尚未确认" in AssistantPreferences.execute("忘记偏好：f_1",store)!!)
    }

    @Test fun ambiguousOrCompoundCommandsNeverDeleteMultipleFacts() {
        val store=MemoryStore()
        store.rows=listOf(AssistantPreferences.Fact("a","喜欢散步"),AssistantPreferences.Fact("b","喜欢散步"))
        AssistantPreferences.execute("忘记偏好：喜欢散步",store)
        assertEquals(0,store.writes)
        AssistantPreferences.execute("忘记偏好：a，然后删除所有偏好",store)
        assertEquals(0,store.writes)
        assertFalse(AssistantPreferences.matches("查看我的偏好，然后发送给别人"))
    }

    @Test fun lockedVaultAndLongValuesDoNotMutate() {
        val store=MemoryStore().apply { locked=true }
        assertTrue("没有修改" in AssistantPreferences.execute("记住我的偏好：不吃辣",store)!!)
        store.locked=false
        AssistantPreferences.execute("记住我的偏好："+"长".repeat(241),store)
        assertEquals(0,store.writes)
    }

    @Test fun recentHistoryKeepsCompletionEvidenceAndHidesSensitiveTitles() {
        val rows=listOf(
            AssistantPreferences.Activity("a","查询行程","done",1800000000000),
            AssistantPreferences.Activity("b","整理文件","incomplete",1800000000001),
            AssistantPreferences.Activity("c","密码是 VeryPrivate456","error",1800000000002),
        )
        val out=AssistantPreferences.history(rows,ZoneId.of("Asia/Shanghai"))
        assertTrue(out.lines().any { "查询行程" in it && "已完成" in it })
        assertTrue(out.lines().any { "整理文件" in it && "结果待核验" in it })
        assertFalse("VeryPrivate456" in out)
    }
}
