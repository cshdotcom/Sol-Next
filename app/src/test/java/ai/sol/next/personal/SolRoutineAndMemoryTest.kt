package ai.sol.next.personal

import ai.sol.next.session.SolSessionHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Calendar
import java.util.TimeZone

class SolRoutineAndMemoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun routineStoreEncryptsAtRestSupportsCrudAndRejectsHighRiskPrompts() {
        val file = File(tmp.root, "personal/routines_v1.enc")
        val store = SolRoutineStore(file, cipherAlias = "test-routines-aes")

        // Ships with 5 disabled starter templates (incl. multi-year creator goals) and writes ciphertext to disk
        assertEquals(5, store.routines.value.size)
        assertTrue(store.routines.value.all { !it.enabled })
        assertTrue(file.isFile)
        val rawDisk = file.readText(Charsets.ISO_8859_1)
        assertFalse("Encrypted routine store must not expose plaintext titles", rawDisk.contains("金铲铲"))

        // Verify pure multi-year watchdog missed-run detector
        val activeGoal = SolRoutine(
            id = "goal_1",
            title = "长期目标",
            prompt = "每日整理科技动态",
            hour = 9,
            minute = 0,
            repeatDaily = true,
            enabled = true,
            lastRunMs = 1_000_000L,
            mode = SolRoutine.MODE_GOAL,
            targetDays = 0,
        )
        assertFalse(SolRoutineScheduler.isMissed(activeGoal, nowMs = 1_000_000L + 12L * 3_600_000L))
        assertTrue(SolRoutineScheduler.isMissed(activeGoal, nowMs = 1_000_000L + 36L * 3_600_000L))

        // Payment-only confirmation policy: rejects autonomous financial/payment prompts at creation,
        // while non-payment routines are allowed to execute directly without nagging.
        val blockedPrompts = listOf(
            "每天早上8点帮我自动支付水电费",
            "定时帮我转账1000元给张三",
            "每天定时给我充100元话费并立即付款",
            "定时提现余额到银行卡",
            "每天自动下单购买咖啡并结账",
        )
        for (bad in blockedPrompts) {
            val res = store.upsert(
                SolRoutine(id = "", title = "危险任务", prompt = bad, hour = 9, minute = 0, repeatDaily = true, enabled = true),
            )
            assertTrue("Expected rejection for: $bad", res is SolRoutineStore.UpsertResult.Rejected)
        }
        assertEquals(5, store.routines.value.size)

        // Safe creation + toggle + markRan + persistence across reload + delete
        val created = store.upsert(
            SolRoutine(
                id = "",
                title = "早间电量巡检",
                prompt = "帮我查一下当前电量和剩余存储空间",
                hour = 8,
                minute = 15,
                repeatDaily = true,
                enabled = true,
            ),
        )
        assertTrue(created is SolRoutineStore.UpsertResult.Saved)
        val saved = (created as SolRoutineStore.UpsertResult.Saved).routine
        assertEquals("08:15", saved.formattedTime())
        assertTrue(saved.enabled)

        val toggled = store.toggle(saved.id, false)
        assertNotNull(toggled)
        assertFalse(toggled!!.enabled)

        val ran = store.markRan(saved.id, "电量 88%，存储充足", ranAtMs = 1_750_000_000_000L)
        assertNotNull(ran)
        assertEquals("电量 88%，存储充足", ran!!.lastSummary)
        assertEquals(1_750_000_000_000L, ran.lastRunMs)

        // Reload from encrypted file verifies round-trip persistence
        val reloaded = SolRoutineStore(file, cipherAlias = "test-routines-aes")
        assertEquals(6, reloaded.routines.value.size)
        val reloadedItem = reloaded.getById(saved.id)
        assertNotNull(reloadedItem)
        assertEquals("早间电量巡检", reloadedItem!!.title)
        assertEquals("电量 88%，存储充足", reloadedItem.lastSummary)
        assertFalse(reloadedItem.enabled)

        // Delete removes cleanly and persists
        assertTrue(reloaded.delete(saved.id))
        assertNull(reloaded.getById(saved.id))
        assertEquals(5, SolRoutineStore(file, cipherAlias = "test-routines-aes").routines.value.size)
    }

    @Test
    fun simulateThreeYearsAcrossLeapDayAndStoreRestarts() {
        val file=File(tmp.root,"marathon.enc")
        var store=SolRoutineStore(file,cipherAlias="marathon")
        val goal=SolRoutine("long","长时任务","每天汇总学习进展",10,0,
            mode=SolRoutine.MODE_GOAL,targetDays=1095)
        assertTrue(store.upsert(goal) is SolRoutineStore.UpsertResult.Saved)
        val start=java.time.LocalDate.of(2027,1,1)
        repeat(1095) { day ->
            if(day%30==0) store=SolRoutineStore(file,cipherAlias="marathon")
            val tick=start.plusDays(day.toLong()).atTime(10,0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val item=store.markRan("long","summary $day",tick)!!
            assertEquals(day+1,item.completedDays)
            assertTrue(item.checkpointMemory.length<=420)
            assertEquals(day<1094,item.enabled)
        }
        val end=SolRoutineStore(file,cipherAlias="marathon").getById("long")!!
        assertFalse(end.enabled)
        assertEquals(1095,end.completedDays)
    }

    @Test
    fun multipleSuccessesInOneDayDoNotConsumeMultipleDays() {
        val file=File(tmp.root,"goal.enc")
        val store=SolRoutineStore(file,cipherAlias="calendar")
        val g=SolRoutine("lifetime","长期目标","每天汇总学习进展",9,0,
            mode=SolRoutine.MODE_GOAL,targetDays=2,intervalMinutes=120)
        assertTrue(store.upsert(g) is SolRoutineStore.UpsertResult.Saved)
        val noon=java.time.LocalDate.of(2028,2,29).atTime(12,0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        repeat(12) { store.markRan(g.id,"ok",noon+it*60000) }
        val copy=SolRoutineStore(file,cipherAlias="calendar")
        assertEquals(12,copy.getById(g.id)?.completedRuns)
        assertEquals(1,copy.getById(g.id)?.completedDays)
        assertTrue(copy.getById(g.id)!!.enabled)
        assertFalse(copy.markRan(g.id,"ok",noon+86400000L)!!.enabled)
    }

    @Test
    fun routineSchedulerComputesExactNextTriggerAcrossSameDayAndNextDay() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val nowCal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.MAY, 10, 9, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nowMs = nowCal.timeInMillis

        // Later today (21:30) stays on 2026-05-10
        val sameDayMs = SolRoutineScheduler.computeNextTriggerAtMs(21, 30, nowMs = nowMs, timeZone = tz)
        val sameDayCal = Calendar.getInstance(tz).apply { timeInMillis = sameDayMs }
        assertEquals(10, sameDayCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(21, sameDayCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, sameDayCal.get(Calendar.MINUTE))
        assertEquals(0, sameDayCal.get(Calendar.SECOND))

        // Earlier today (08:00) rolls cleanly to tomorrow 2026-05-11 08:00
        val nextDayMs = SolRoutineScheduler.computeNextTriggerAtMs(8, 0, nowMs = nowMs, timeZone = tz)
        val nextDayCal = Calendar.getInstance(tz).apply { timeInMillis = nextDayMs }
        assertEquals(11, nextDayCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(8, nextDayCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, nextDayCal.get(Calendar.MINUTE))

        // Exact current minute (09:30) also advances to tomorrow so it never re-fires in the past
        val exactNowMs = SolRoutineScheduler.computeNextTriggerAtMs(9, 30, nowMs = nowMs, timeZone = tz)
        val exactNowCal = Calendar.getInstance(tz).apply { timeInMillis = exactNowMs }
        assertEquals(11, exactNowCal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun naturalChineseScheduleParserExtractsTimeFrequencyAndPrompt() {
        val r1 = SolRoutineStore.parseNaturalScheduleRequest("每天早上8点帮我查电量")
        assertNotNull(r1)
        assertEquals(8, r1!!.hour)
        assertEquals(0, r1.minute)
        assertTrue(r1.repeatDaily)
        assertTrue(r1.prompt.contains("查电量"))

        val r2 = SolRoutineStore.parseNaturalScheduleRequest("每天21点30分提醒我打开金铲铲")
        assertNotNull(r2)
        assertEquals(21, r2!!.hour)
        assertEquals(30, r2.minute)
        assertTrue(r2.repeatDaily)
        assertTrue(r2.prompt.contains("打开金铲铲"))

        val r3 = SolRoutineStore.parseNaturalScheduleRequest("每天晚上九点半帮我检查存储空间")
        assertNotNull(r3)
        assertEquals(21, r3!!.hour)
        assertEquals(30, r3.minute)

        // Plain clock alarm must NOT be hijacked by routine parser
        assertNull(SolRoutineStore.parseNaturalScheduleRequest("帮我设一个明天8点的闹钟"))
    }

    @Test
    fun personalFactsStoreCrudScrubsPiiAndPersistsEncrypted() {
        val file = File(tmp.root, "personal/facts_v1.enc")
        val store = SolPersonalFactsStore(file, cipherAlias = "test-facts-aes")
        assertTrue(store.facts.value.isEmpty())

        // PII scrubbing: ID card + API key + explicit password are redacted BEFORE persistence!
        val added = store.addUserFact(
            category = "preference",
            key = "出行偏好",
            value = "喜欢靠窗座位，身份证 110101199001011234，密钥 sk-abcdefghijklmnopqrstuvwxyz1234，密码: MySecret99",
        )
        assertEquals("偏好", added.category)
        assertTrue(added.fact.contains("喜欢靠窗座位"))
        assertFalse("National ID must be scrubbed", added.fact.contains("110101199001011234"))
        assertFalse("API key must be scrubbed", added.fact.contains("sk-abcdef"))
        assertFalse("Password must be scrubbed", added.fact.contains("MySecret99"))
        assertTrue(added.fact.contains("[身份证号已本机脱敏]"))
        assertTrue(added.fact.contains("[API密钥已本机脱敏]"))
        assertTrue(added.fact.contains("[敏感凭据已本机脱敏]"))

        // Disk ciphertext must NOT contain plaintext either
        val rawDisk = file.readText(Charsets.ISO_8859_1)
        assertFalse(rawDisk.contains("靠窗座位"))

        val habit = store.addUserFact("habit", "作息", "每天 23 点睡觉")
        assertEquals("习惯", habit.category)
        assertEquals(2, store.facts.value.size)

        // Reload verifies encrypted persistence
        val reloaded = SolPersonalFactsStore(file, cipherAlias = "test-facts-aes")
        assertEquals(2, reloaded.facts.value.size)

        // Delete single fact
        assertTrue(reloaded.deleteFact(added.id))
        assertEquals(1, reloaded.facts.value.size)
        assertEquals(habit.id, reloaded.facts.value.first().id)

        // Clear all facts
        reloaded.clearAllFacts()
        assertTrue(reloaded.facts.value.isEmpty())
        assertTrue(SolPersonalFactsStore(file, cipherAlias = "test-facts-aes").facts.value.isEmpty())
    }

    @Test
    fun genUiLocalSolActionsAndScreenTranslateIntentParseCleanly() {
        val copy = SolSessionHub.parseLocalGenUiAction("sol://copy", fallbackContent = "双语译文内容")
        assertTrue(copy is SolSessionHub.LocalGenUiAction.Copy)
        assertEquals("双语译文内容", (copy as SolSessionHub.LocalGenUiAction.Copy).payload)

        val speak = SolSessionHub.parseLocalGenUiAction("sol://speak?text=%E4%BD%A0%E5%A5%BD%E4%B8%96%E7%95%8C")
        assertTrue(speak is SolSessionHub.LocalGenUiAction.Speak)
        assertEquals("你好世界", (speak as SolSessionHub.LocalGenUiAction.Speak).payload)

        val save = SolSessionHub.parseLocalGenUiAction(
            "sol://save_fact?category=%E6%97%A5%E7%A8%8B&key=%E4%BC%9A%E8%AE%AE",
            fallbackContent = "周五下午三点产品评审",
        )
        assertTrue(save is SolSessionHub.LocalGenUiAction.SaveFact)
        val sf = save as SolSessionHub.LocalGenUiAction.SaveFact
        assertEquals("日程", sf.category)
        assertEquals("会议", sf.key)
        assertEquals("周五下午三点产品评审", sf.value)

        // Normal LLM prompt returns null (not intercepted locally)
        assertNull(SolSessionHub.parseLocalGenUiAction("打开系统设置查看电池"))

        // Voice intent detection for One-Tap Screen Translator & Summary
        assertEquals(true, SolSessionHub.detectScreenTranslateIntent("翻译当前屏幕"))
        assertEquals(true, SolSessionHub.detectScreenTranslateIntent("读屏翻译"))
        assertEquals(false, SolSessionHub.detectScreenTranslateIntent("总结当前页面"))
        assertNull(SolSessionHub.detectScreenTranslateIntent("帮我打开微信"))

        // Structured GenUI response parsing emits 2x2 metrics + 3 local sol:// actions
        val (reply, spec) = SolSessionHub.parseTranslateSummaryResponse(
            rawResponse = """{"source_lang":"英文","summary":"页面展示了一封航班确认邮件。","items":[{"title":"航班号 CA981","detail":"Flight CA981 · 10:30 起飞"},{"title":"登机口 B12","detail":"Gate B12"}]}""",
            ocrLines = listOf("Flight CA981", "Gate B12", "Departure 10:30"),
            translate = true,
            elapsedMs = 1_400L,
            targetAppLabel = "Gmail",
            usedVision = false,
        )
        assertTrue(reply.contains("CA981"))
        assertEquals("译文·要点", spec.badge)
        assertEquals(4, spec.metrics.size)
        assertEquals("英文", spec.metrics[0].value)
        assertEquals("3 行", spec.metrics[1].value)
        assertEquals("2 条", spec.metrics[2].value)
        assertEquals("1.4s", spec.metrics[3].value)
        assertEquals(listOf("sol://copy", "sol://speak", "sol://save_fact"), spec.actions.map { it.prompt })
    }
}
