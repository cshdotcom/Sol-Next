package ai.sol.next

import ai.sol.next.pet.PetApprovalRisk
import ai.sol.next.pet.PetGoalCategory
import ai.sol.next.pet.PetGoalStatus
import ai.sol.next.pet.PetMessageRole
import ai.sol.next.pet.PetPermissions
import ai.sol.next.pet.SolStarPetCommandParser
import ai.sol.next.pet.SolStarPetStore
import ai.sol.next.pet.StarPetAccessory
import ai.sol.next.pet.StarPetMood
import ai.sol.next.pet.StarPetSkin
import ai.sol.next.pet.StarPetState
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolMusePetTest {

    @Test
    fun mascotSkinsDefaultToSpiritFoxAndMigrateAllLegacyIdsCleanly() {
        assertEquals(4, StarPetSkin.entries.size)
        assertEquals(
            listOf(
                StarPetSkin.SPIRIT_FOX,
                StarPetSkin.CLOUD_CAPYBARA,
                StarPetSkin.OBSIDIAN_CAT,
                StarPetSkin.LUMINA_JELLY,
            ),
            StarPetSkin.FEATURED_SKINS,
        )
        assertEquals(StarPetSkin.SPIRIT_FOX, StarPetState().skin)
        assertEquals("灵狐 · 朔", StarPetState().name)
        assertEquals("cloud_capybara", StarPetSkin.CLOUD_CAPYBARA.id)
        assertEquals("云豚 · 悠", StarPetSkin.CLOUD_CAPYBARA.labelZh)
        assertEquals("3D 软绒云水豚 · 治愈松弛感", StarPetSkin.CLOUD_CAPYBARA.taglineZh)

        // All 4 featured 3D studio companions round-trip cleanly by id and enum name
        for (skin in StarPetSkin.FEATURED_SKINS) {
            assertEquals(skin, StarPetSkin.fromId(skin.id))
            assertEquals(skin, StarPetSkin.fromId(skin.name))
            assertTrue(skin.labelZh.isNotBlank())
            assertTrue(skin.speciesZh.isNotBlank())
            assertTrue(skin.taglineZh.isNotBlank())
        }

        // Cloud Capybara aliases & legacy blind-box skin IDs migrate gracefully
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, StarPetSkin.fromId("capybara"))
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, StarPetSkin.fromId("云豚"))
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, StarPetSkin.fromId("水豚"))
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, StarPetSkin.fromId("卡皮巴拉"))
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, StarPetSkin.ORIGAMI_PHOENIX)
        assertEquals(StarPetSkin.SPIRIT_FOX, StarPetSkin.fromId("cream_gold"))
        assertEquals(StarPetSkin.SPIRIT_FOX, StarPetSkin.fromId("mint_milk"))
        assertEquals(StarPetSkin.LUMINA_JELLY, StarPetSkin.fromId("aurora_violet"))
        assertEquals(StarPetSkin.LUMINA_JELLY, StarPetSkin.fromId("deep_cosmos"))
        assertEquals(StarPetSkin.OBSIDIAN_CAT, StarPetSkin.fromId("midnight_meteor"))
        assertEquals(StarPetSkin.ORIGAMI_PHOENIX, StarPetSkin.fromId("origami_phoenix"))
        assertEquals(StarPetSkin.ORIGAMI_PHOENIX, StarPetSkin.fromId("peach_berry"))
        assertEquals(StarPetSkin.SPIRIT_FOX, StarPetSkin.fromId(null))
        assertEquals(StarPetSkin.SPIRIT_FOX, StarPetSkin.fromId("unknown_legacy_skin"))

        // Legacy companion aliases preserve source & command parser compatibility
        assertEquals(StarPetSkin.LUMINA_JELLY, StarPetSkin.AURORA_VIOLET)
        assertEquals(
            SolStarPetCommandParser.PetCommand.ChangeSkin(StarPetSkin.AURORA_VIOLET),
            SolStarPetCommandParser.parse("把小星人换成极光紫"),
        )
        assertEquals(
            SolStarPetCommandParser.PetCommand.ChangeSkin(StarPetSkin.CLOUD_CAPYBARA),
            SolStarPetCommandParser.parse("把灵狐换成云豚"),
        )
        assertEquals(
            SolStarPetCommandParser.PetCommand.ChangeSkin(StarPetSkin.CLOUD_CAPYBARA),
            SolStarPetCommandParser.parse("把灵宠换成水豚"),
        )
        assertEquals(
            SolStarPetCommandParser.PetCommand.ChangeSkin(StarPetSkin.OBSIDIAN_CAT),
            SolStarPetCommandParser.parse("把灵狐换成玄猫"),
        )
        assertEquals(
            SolStarPetCommandParser.PetCommand.ChangeSkin(StarPetSkin.ORIGAMI_PHOENIX),
            SolStarPetCommandParser.parse("把灵宠换成赤鸢"),
        )
        assertEquals(
            SolStarPetCommandParser.PetCommand.ChangeAccessory(StarPetAccessory.GEEK_HEADSET),
            SolStarPetCommandParser.parse("给灵狐戴上耳机"),
        )
        assertNull(SolStarPetCommandParser.parse("帮我买个黑色手机壳"))

        // Persisting mascot selection (including CLOUD_CAPYBARA) & custom name across store restarts
        val prefs = InMemorySharedPreferences()
        val store = SolStarPetStore(prefs)
        assertEquals(StarPetSkin.SPIRIT_FOX, store.state.value.skin)
        store.setSkin(StarPetSkin.CLOUD_CAPYBARA)
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, store.state.value.skin)
        assertEquals("云豚 · 悠", store.state.value.name)

        store.setSkin(StarPetSkin.OBSIDIAN_CAT)
        assertEquals(StarPetSkin.OBSIDIAN_CAT, store.state.value.skin)
        assertEquals("玄猫 · 墨", store.state.value.name)

        store.rename("阿墨")
        store.setSkin(StarPetSkin.ORIGAMI_PHOENIX)
        // Custom user name is preserved after switching mascot
        assertEquals("阿墨", store.state.value.name)

        val reloaded = SolStarPetStore(prefs)
        assertEquals(StarPetSkin.CLOUD_CAPYBARA, reloaded.state.value.skin)
        assertEquals(StarPetSkin.ORIGAMI_PHOENIX, reloaded.state.value.skin)
        assertEquals("阿墨", reloaded.state.value.name)
    }

    @Test
    fun asrEmotionTokensDrivePetMoodAndEmpatheticBubbles() {
        val prefs = InMemorySharedPreferences()
        val store = SolStarPetStore(prefs)

        // HAPPY -> HAPPY mood + upbeat proactive bubble
        val happyBubble = store.petEmotionFromAsr("HAPPY")
        assertNotNull(happyBubble)
        assertEquals(StarPetMood.HAPPY, store.state.value.mood)
        assertEquals(happyBubble, store.state.value.proactiveBubble)

        // SenseVoice wrapped token <|Laughter|> -> CELEBRATING mood
        val laughBubble = store.petEmotionFromAsr("<|Laughter|>")
        assertNotNull(laughBubble)
        assertEquals(StarPetMood.CELEBRATING, store.state.value.mood)
        assertEquals(laughBubble, store.state.value.statusLine)

        // SAD -> gentle warm comforting proactive bubble
        val sadBubble = store.petEmotionFromAsr("<|SAD|>")
        assertEquals("我在呢，慢慢说，随时陪着你", sadBubble)
        assertEquals("我在呢，慢慢说，随时陪着你", store.state.value.proactiveBubble)
        assertEquals("我在呢，慢慢说，随时陪着你", store.state.value.statusLine)

        // ANGRY -> calm breathing proactive bubble
        val angryBubble = store.petEmotionFromAsr("ANGRY")
        assertEquals("深呼吸，交给我来帮你搞定", angryBubble)
        assertEquals("深呼吸，交给我来帮你搞定", store.state.value.proactiveBubble)
        assertEquals("深呼吸，交给我来帮你搞定", store.state.value.statusLine)

        // NEUTRAL / unknown / blank -> no-op returning null
        val beforeNeutral = store.state.value
        assertNull(store.petEmotionFromAsr("NEUTRAL"))
        assertNull(store.petEmotionFromAsr("<|EMO_UNKNOWN|>"))
        assertNull(store.petEmotionFromAsr("   "))
        assertEquals(beforeNeutral.mood, store.state.value.mood)
        assertEquals(beforeNeutral.proactiveBubble, store.state.value.proactiveBubble)

        // Safety guardrail: pending approval keeps NEEDS_APPROVAL mood even on <|HAPPY|>
        store.requestApproval(
            actionTitle = "发送外部会议通知",
            detail = "需要用户确认后外发",
        )
        assertEquals(StarPetMood.NEEDS_APPROVAL, store.state.value.mood)
        val guardedBubble = store.petEmotionFromAsr("<|HAPPY|>")
        assertNotNull(guardedBubble)
        assertEquals(StarPetMood.NEEDS_APPROVAL, store.state.value.mood)
    }

    @Test
    fun goalsLifecycleStepsPresetsAndPersistenceWorkCleanly() {
        val prefs = InMemorySharedPreferences()
        val store = SolStarPetStore(prefs)

        // Fresh install seeds initial starter goals
        assertTrue(store.state.value.goals.size >= 2)

        val created = store.addGoal(
            title = "撰写架构评审文档",
            category = PetGoalCategory.WORK,
            steps = listOf("整理系统边界图", "补充性能指标"),
            linkedSchedule = "每周五 16:00",
        )
        assertEquals(PetGoalStatus.ACTIVE, created.status)
        assertEquals(0f, created.progress, 0.001f)
        assertEquals(2, created.steps.size)

        // Model remains in flight while both steps are completed manually.
        // A store with no executor returns a real configuration failure immediately.
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        store.setLlmExecutor { _,_ ->
            started.countDown()
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.countDown() }
        }
        store.triggerGoalRun(created.id)
        assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(PetGoalStatus.RUNNING, store.state.value.goals.first { it.id == created.id }.status)
        assertEquals(StarPetMood.WORKING, store.state.value.mood)

        // Toggle step 1 -> 50% progress
        val afterFirst = store.toggleGoalStep(created.id, created.steps[0].id)
        assertNotNull(afterFirst)
        assertEquals(0.5f, afterFirst!!.progress, 0.001f)
        assertEquals(PetGoalStatus.RUNNING, afterFirst.status)

        // Toggle final step -> auto-completes goal, celebrates & emits proactive bubble
        val tasksBefore = store.state.value.tasksCompletedToday
        val afterFinal = store.toggleGoalStep(created.id, created.steps[1].id)
        assertNotNull(afterFinal)
        assertTrue(cancelled.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1f, store.state.value.goals.first { it.id == created.id }.progress, 0.001f)
        assertEquals(1f, afterFinal!!.progress, 0.001f)
        assertEquals(PetGoalStatus.COMPLETED, afterFinal.status)
        assertEquals(StarPetMood.CELEBRATING, store.state.value.mood)
        assertEquals(tasksBefore + 1, store.state.value.tasksCompletedToday)
        assertTrue(store.state.value.proactiveBubble.contains("撰写架构评审文档"))

        // Preset goal creation & persistence across reload
        val preset = store.addPresetGoal("daily_brief")
        assertNotNull(preset)
        assertEquals("每日早报整理", preset!!.title)

        val reloaded = SolStarPetStore(prefs)
        val persistedCreated = reloaded.state.value.goals.firstOrNull { it.id == created.id }
        assertNotNull(persistedCreated)
        assertEquals(PetGoalStatus.COMPLETED, persistedCreated!!.status)
        assertEquals(1f, persistedCreated.progress, 0.001f)
        assertTrue(reloaded.state.value.goals.any { it.id == preset.id })
    }

    @Test
    fun approvalGuardrailTransitionsMoodAndControlsGoalExecution() {
        val prefs = InMemorySharedPreferences()
        val store = SolStarPetStore(prefs)

        // Default payment-only policy does not nag on non-payment external actions; opting in enforces approval
        assertFalse(store.state.value.permissions.requireApprovalForExternalActions)
        store.updatePermissions { it.copy(requireApprovalForExternalActions = true) }
        assertTrue(store.state.value.permissions.requireApprovalForExternalActions)

        val extGoal = store.addPresetGoal("meeting_archive")
        assertNotNull(extGoal)
        assertTrue(extGoal!!.requiresExternalAction)

        // Running an external-action goal queues approval instead of silently executing
        store.triggerGoalRun(extGoal.id)
        assertEquals(StarPetMood.NEEDS_APPROVAL, store.state.value.mood)
        assertEquals(1, store.state.value.pendingApprovals.size)
        val pending = store.state.value.pendingApprovals.first()
        assertEquals(extGoal.id, pending.sourceGoalId)
        assertEquals(PetApprovalRisk.HIGH, pending.riskLevel)

        // Reload preserves pending approvals & NEEDS_APPROVAL mood
        val reloaded = SolStarPetStore(prefs)
        assertEquals(1, reloaded.state.value.pendingApprovals.size)
        assertEquals(StarPetMood.NEEDS_APPROVAL, reloaded.state.value.mood)

        // Approving releases goal into RUNNING + WORKING mood
        val approved = reloaded.approveAction(pending.id)
        assertNotNull(approved)
        assertTrue(reloaded.state.value.pendingApprovals.isEmpty())
        assertEquals(PetGoalStatus.RUNNING, reloaded.state.value.goals.first { it.id == extGoal.id }.status)
        assertEquals(StarPetMood.WORKING, reloaded.state.value.mood)

        // Explicit requestApproval -> rejectAction pauses linked goal safely
        val second = reloaded.requestApproval(
            actionTitle = "向外部日历发送会议邀请",
            detail = "将向 4 位参会人发送日程邀请邮件",
            riskLevel = PetApprovalRisk.MEDIUM,
            sourceGoalId = extGoal.id,
        )
        assertEquals(StarPetMood.NEEDS_APPROVAL, reloaded.state.value.mood)
        val rejected = reloaded.rejectAction(second.id, reason = "暂不外发")
        assertNotNull(rejected)
        assertTrue(reloaded.state.value.pendingApprovals.isEmpty())
        assertEquals(PetGoalStatus.PAUSED, reloaded.state.value.goals.first { it.id == extGoal.id }.status)
        assertTrue(reloaded.state.value.mood != StarPetMood.NEEDS_APPROVAL)
    }

    @Test
    fun granularPermissionsEnforceGuardrailsAndPersistAcrossReload() {
        val prefs = InMemorySharedPreferences()
        val store = SolStarPetStore(prefs)

        val defaults = store.state.value.permissions
        assertEquals(PetPermissions(), defaults)
        assertTrue(defaults.allowBackgroundTasks)
        assertTrue(defaults.allowProactiveNudges)
        assertFalse(defaults.allowCalendarContext)
        assertFalse(defaults.allowFileWorkspace)
        assertFalse(defaults.allowScreenAwareness)
        assertFalse(defaults.requireApprovalForExternalActions)

        // Disabling background tasks blocks triggerGoalRun cleanly
        val goal = store.addGoal("静默日报汇总", PetGoalCategory.WORK)
        store.updatePermissions { it.copy(allowBackgroundTasks = false) }
        val blockedMsg = store.triggerGoalRun(goal.id)
        assertTrue(blockedMsg.contains("已关闭"))
        assertEquals(PetGoalStatus.ACTIVE, store.state.value.goals.first { it.id == goal.id }.status)

        // Enabling all workspace permissions & toggling external approval persists cleanly
        store.setPermissions(
            PetPermissions(
                allowBackgroundTasks = true,
                allowProactiveNudges = false,
                allowCalendarContext = true,
                allowFileWorkspace = true,
                allowScreenAwareness = true,
                requireApprovalForExternalActions = false,
            ),
        )
        val reloaded = SolStarPetStore(prefs)
        val p = reloaded.state.value.permissions
        assertTrue(p.allowBackgroundTasks)
        assertFalse(p.allowProactiveNudges)
        assertTrue(p.allowCalendarContext)
        assertTrue(p.allowFileWorkspace)
        assertTrue(p.allowScreenAwareness)
        assertFalse(p.requireApprovalForExternalActions)

        // With requireApprovalForExternalActions = false, external goal runs directly without approval gate
        val extGoal = reloaded.addPresetGoal("calendar_watch")!!
        reloaded.triggerGoalRun(extGoal.id)
        assertTrue(reloaded.state.value.pendingApprovals.isEmpty())
        assertEquals(PetGoalStatus.RUNNING, reloaded.state.value.goals.first { it.id == extGoal.id }.status)
    }

    @Test
    fun focusTimerVoiceRmsAndQuickPromptFeedWorkEndToEnd() {
        val prefs = InMemorySharedPreferences()
        val store = SolStarPetStore(prefs)

        // Focus Timer start & live remaining seconds
        store.startFocus(25)
        val activeState = store.state.value
        assertEquals(StarPetMood.FOCUSING, activeState.mood)
        assertTrue(activeState.isFocusActive)
        assertEquals(25, activeState.focusDurationMin)
        assertTrue(activeState.focusRemainingSeconds() in 1400..1505)

        // Focus completion updates daily minutes, completed tasks, and mood
        val minutesBefore = activeState.focusMinutesToday
        store.stopFocus(completed = true)
        assertFalse(store.state.value.isFocusActive)
        assertEquals(minutesBefore + 25, store.state.value.focusMinutesToday)
        assertEquals(StarPetMood.CELEBRATING, store.state.value.mood)

        // Real-time Voice RMS amplitude clamping
        store.updateVoiceAmplitude(1.8f)
        assertEquals(1f, store.state.value.voiceAmplitude, 0.0001f)
        store.updateVoiceAmplitude(-0.4f)
        assertEquals(0f, store.state.value.voiceAmplitude, 0.0001f)
        store.updateVoiceAmplitude(0.62f)
        assertEquals(0.62f, store.state.value.voiceAmplitude, 0.0001f)

        // Quick inline prompt creates goal & persists conversation feed
        val reply = store.submitQuickPrompt("新建目标 整理季度规划")
        assertEquals(PetMessageRole.COMPANION, reply.role)
        assertTrue(store.state.value.goals.any { it.title == "整理季度规划" })
        assertTrue(store.state.value.quickMessages.any { it.role == PetMessageRole.USER && it.text == "新建目标 整理季度规划" })

        val reloaded = SolStarPetStore(prefs)
        assertTrue(reloaded.state.value.quickMessages.any { it.text == "新建目标 整理季度规划" })
        assertTrue(reloaded.state.value.goals.any { it.title == "整理季度规划" })
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }
}
