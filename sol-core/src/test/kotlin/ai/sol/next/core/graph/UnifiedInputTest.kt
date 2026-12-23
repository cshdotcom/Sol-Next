package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class UnifiedInputTest {
    @Test fun simultaneousAppLaunchesGoThroughTaskModeForBothTextAndVoice() {
        for (input in listOf("同时打开设置、打开时钟","帮我同时打开设置和时钟",
            "多屏并行，打开设置，同时打开时钟",
            "Simultaneously launch Settings and open Clock")) {
            assertEquals(input, UnifiedInput.Route.TASK, UnifiedInput.route(input))
            assertEquals(input, UnifiedInput.Route.ADD, UnifiedInput.route(input, running = true))
        }
        assertEquals(UnifiedInput.Route.CHAT, UnifiedInput.route("请解释如何同时打开设置和时钟"))
        assertEquals(UnifiedInput.Route.CHAT, UnifiedInput.route("不要同时打开设置和时钟"))
    }

    @Test fun oneBoxDistinguishesQuestionsFromCommands() {
        listOf("怎么打开手机上的设置？","如何在虚拟屏里查询价格","只解释如何点击，不要操作","what is a virtual screen?","Как открыть приложение?").forEach {
            assertEquals(it,UnifiedInput.Route.CHAT,UnifiedInput.route(it))
        }
        listOf("打开设置","帮我打开地图","去京东和淘宝询价","Open the calculator","Открой настройки").forEach {
            assertEquals(it,UnifiedInput.Route.TASK,UnifiedInput.route(it))
        }
    }
    @Test fun parallelAndCorrectionsHaveDifferentDestinations() {
        listOf("换成蓝色","预算300元以内","把日期改成周三","切回单屏","только с гарантией").forEach {
            assertEquals(it,UnifiedInput.Route.STEER,UnifiedInput.route(it,true))
        }
        listOf("另外打开京东","also open the calendar","Ещё одна задача").forEach {
            assertEquals(it,UnifiedInput.Route.ADD,UnifiedInput.route(it,true))
        }
        listOf("你好","Привет!","这是什么意思？","How do I compare those?").forEach {
            assertEquals(it,UnifiedInput.Route.CHAT,UnifiedInput.route(it,true))
        }
    }
    @Test fun inquiriesAreProgressOnlyDuringAnActiveRun() {
        for(text in listOf("进展如何","做到哪了？","汇报目前进展","What's the progress?","Какой прогресс?")){
            assertTrue(text,UnifiedInput.progress(text))
            assertEquals(UnifiedInput.Route.STEER,UnifiedInput.route(text,true))
        }
    }

    @Test fun universalEntryKeepsCommandsSeparateFromDescriptions() {
        val custom=setOf("星河远征","飞船记账","春风商城","地图助手")
        for(input in listOf("玩一把问道","你给我打开抖音，然后随机刷三条抖音","打开淘宝搜索5090",
            "打开微信玩一把斗地主","麻烦你用春风商城查一下相机","去飞船记账里添加一笔午餐",
            "玩两局星河远征","玩一下星河远征","在地图助手里找公交站","请给我拍张照",
            "打开一个从未见过的应用","请帮我在手机上打开设置","玩一局《斑斓旅行》",
            "可以帮我打开相机吗？","打开应用搜索摄影教程","Play one round of Moon Quest",
            "Joue une partie de Pixel Trail","Juega una partida de Luz","Настройкиを開いて")) {
            assertEquals(input, UnifiedInput.Route.TASK, UnifiedInput.route(input,installed=custom))
        }
        for(input in listOf("问道怎么玩？","介绍一下星河远征","如何打开微信玩一把斗地主？",
            "“打开淘宝搜索5090”是什么意思","帮我写一段刷视频的脚本","帮我翻译打开邮箱",
            "我刚才说打开应用，为什么会报错","不要打开相机","请不要打开微信","解释一下切换到相机的原理",
            "教我在微信里找小游戏","如果我打开相机会怎样","我昨天玩了一把问道","How do I open the calendar?",
            "Don't open the camera","Explain how to play a round of cards")) {
            assertEquals(input, UnifiedInput.Route.CHAT, UnifiedInput.route(input,installed=custom))
        }
        assertEquals(UnifiedInput.Route.STEER,UnifiedInput.route("只看带保修的",true))
        assertEquals(UnifiedInput.Route.ADD,UnifiedInput.route("再帮我查一下航班",true))
    }

    @Test fun longMultilineAndRepeatedPrefixesCannotExhaustTheStack() {
        for(q in listOf("请".repeat(5000)+"打开设置","please ".repeat(5000)+"open the calculator",
            "帮我"+" ".repeat(5000)+"打开地图","打开文件管理，"+"读取文件清单。\n".repeat(25000))) {
            assertEquals(UnifiedInput.Route.TASK,UnifiedInput.route(q))
            assertEquals(UnifiedInput.Route.ADD,UnifiedInput.route(q,true))
        }
        assertEquals(UnifiedInput.Route.CHAT,UnifiedInput.route("请解释一下，"+"如何使用手机？".repeat(50000)))
    }

    @Test fun creatingAnIndependentJobDoesNotSteerTheExistingJob() {
        for(input in listOf("继续整理文档，帮我再建个任务查航班","创建一个独立的任务，检查下载进度",
            "Start a new task to check the forecast")) {
            assertEquals(input,UnifiedInput.Route.ADD,UnifiedInput.route(input,true))
        }
        assertEquals(UnifiedInput.Route.ADD,UnifiedInput.route("别动第一份表格，另开一项查明天的天气",true))
        assertEquals(UnifiedInput.Route.STEER,UnifiedInput.route("不要新建任务，只处理这一项",true))
        assertEquals(UnifiedInput.Route.CHAT,UnifiedInput.route("怎样创建新的任务？",true))
    }
}
