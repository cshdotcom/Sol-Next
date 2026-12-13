package ai.sol.next.core.graph
import org.junit.Assert.*
import org.junit.Test
class SolPlanRoutingTest {
    @Test fun naturalRoutesKeepDeviceWorkAndQuestionsSeparate() {
        assertEquals(CodexCapability.Lane.PHONE,CodexCapability.route("帮我去两个 App 查价格，用虚拟屏"))
        assertEquals(CodexCapability.Lane.CODE,CodexCapability.route("帮我修这个项目的测试"))
        assertEquals(CodexCapability.Lane.EXTENSION,CodexCapability.route("帮我整理 Gmail 里今天的邮件"))
        assertEquals(CodexCapability.Lane.CHAT,CodexCapability.route("如何运行单元测试"))
        assertEquals(CodexCapability.Lane.PHONE,CodexCapability.route("在手机上打开 GitHub 查看项目"))
        assertEquals(CodexCapability.Lane.CODE,CodexCapability.route("исправь этот тест"))
    }
    @Test fun namesAndIntent() {
        val available=listOf("canva","gmail","figma","google-drive","game-studio","github")
        assertEquals("figma",CodexCapability.suggest("用 Figma 制作海报",available))
        assertEquals("google-drive",CodexCapability.suggest("分析谷歌云端硬盘",available))
        assertEquals("github",CodexCapability.suggest("看GitHub仓库",available))
        assertEquals("canva",CodexCapability.suggest("создай презентацию",available))
        assertNull(CodexCapability.suggest("figmaother",available))
        assertNull(CodexCapability.explicit("打开应用"))
        assertEquals("GitHub",CodexCapability.explicit("/plugin GitHub"))
    }
    @Test fun draftIsOrderedAndKeepsIntentionalRepeatedSteps() {
        assertEquals(listOf("A","A","B"),SolPlanText.draft("1. A\n2. A\n- B"))
        assertTrue(SolPlanText.draft("a\n".repeat(49)).isEmpty())
        assertTrue(SolPlanText.draft("~~~\ncommand").isEmpty())
        assertEquals(true to "查天气",SolPlanText.request("Codex 规划 查天气"))
        assertEquals(false to "расскажи",SolPlanText.request("codex чат расскажи"))
        assertNull(SolPlanText.request("tell me about codex"))
    }
}
