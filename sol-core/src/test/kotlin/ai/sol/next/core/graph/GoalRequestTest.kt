package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class GoalRequestTest {
    @Test fun shortFollowUpsNeedNoSpecialPrefix() {
        for(text in listOf("查","整理一下","继续查","换成明天","这个也要","this too","Продолжи")) {
            val b = requireNotNull(GoalRequest.parse(" $text "))
            assertEquals(text,b.desired)
            assertEquals(" $text ",b.original)
        }
        assertTrue("明天" in GoalRequest.parse("换成明天")!!.clues)
        assertTrue("这个" in GoalRequest.parse("这个也要")!!.clues)
    }
    @Test fun exclusionsAndLimits() {
        for(text in listOf("","你好！","What is AI?","什么是汇总？","Что такое ИИ?","/goal test","例句：请整理一下","查".repeat(201)))
            assertNull(text,GoalRequest.parse(text))
        assertNotNull(GoalRequest.parse("查".repeat(200)))
    }
    @Test fun negatedActionsAndTimingArePreserved() {
        val b = GoalRequest.parse("每周五整理票据，不要发送，只保留原件")!!
        assertFalse(b.external)
        assertTrue(b.recurring)
        assertTrue("每周五" in b.clues)
        assertEquals(listOf("不要发送","只保留原件"),b.constraints)
        assertTrue(GoalRequest.parse("Send the weekly summary")!!.external)
        assertFalse(GoalRequest.parse("Организуй фото, не удаляй оригиналы")!!.external)
    }
}
