package ai.sol.next.i18n

import org.junit.Assert.*
import org.junit.Test

class SolProductLocalizerTest {
    @Test fun newScreensHaveNativeRussianAndEnglishLabels() {
        assertEquals("Центр результатов",SolProductLocalizer.tr(SolLanguage.RU,"成果中心"))
        assertEquals("Центр результатов",SolProductLocalizer.tr(SolLanguage.RU,"Results center"))
        assertEquals("Restore as a new file",SolProductLocalizer.tr(SolLanguage.EN,"恢复为新文件"))
        assertEquals("Выберите способ выполнения",SolProductLocalizer.tr(SolLanguage.RU,"选择执行方式"))
        assertEquals("Быстрое подключение",SolProductLocalizer.tr(SolLanguage.RU,"快速配对"))
    }
    @Test fun templatesPreserveOpaqueNamesAmountsUrlsAndReplacementCharacters() {
        val name="账单{1}\\"+'$'+"未确认.csv"
        assertEquals("Восстановлено в новый файл $name",SolProductLocalizer.tr(SolLanguage.RU,"已恢复为新文件 $name"))
        assertEquals("Сохранено $name",SolProductLocalizer.format(SolLanguage.RU,"已保存 {0}",name))
        assertEquals("Частично выполнено · проверено 1/3",SolProductLocalizer.tr(SolLanguage.RU,"部分完成 · 已核验 1/3 项"))
        assertEquals("  Saved 文件\n",SolProductLocalizer.tr(SolLanguage.EN,"  已保存 文件\n"))
        assertEquals("Итого CNY · 1234.50",SolProductLocalizer.tr(SolLanguage.RU,"CNY 合计 1234.50"))
    }
    @Test fun unknownUserDataIsNotRewrittenOrCachedAsTranslation() {
        for(text in listOf("我的文件取消会议.txt","https://example.test/已保存","支付密码是我自己的事情","package:com.example","x".repeat(10000))) {
            assertNull(SolProductLocalizer.tr(SolLanguage.RU,text))
            assertEquals(text,SolProductLocalizer.normalizeCommand(SolLanguage.RU,text))
        }
    }
    @Test fun commandsKeepArgumentsExactAndRespectLanguage() {
        assertEquals("查看我的偏好",SolProductLocalizer.normalizeCommand(SolLanguage.RU,"Покажи мои предпочтения"))
        assertEquals("添加待办： Оплатить ACME / A-51",SolProductLocalizer.normalizeCommand(SolLanguage.RU,"Добавь задачу: Оплатить ACME / A-51"))
        assertEquals("30分钟后提醒我Позвонить маме",SolProductLocalizer.normalizeCommand(SolLanguage.RU,"Напомни мне через 30 минут Позвонить маме"))
        assertEquals("记住7天：budget 300 yuan",SolProductLocalizer.normalizeCommand(SolLanguage.EN,"Remember for 7 days: budget 300 yuan"))
        assertEquals("记住工作出行记忆7天：Бюджет 300 CNY",SolProductLocalizer.normalizeCommand(SolLanguage.RU,"Запомни рабочие поездки на 7 дней: Бюджет 300 CNY"))
        assertEquals("参考工作出行记忆，查酒店",SolProductLocalizer.normalizeCommand(SolLanguage.EN,"Use work travel memory, 查酒店"))
        assertEquals("Show reminders",SolProductLocalizer.normalizeCommand(SolLanguage.ZH_CN,"Show reminders"))
        assertEquals("延后提醒：m_abc-def；30分钟",SolProductLocalizer.normalizeCommand(SolLanguage.RU,"Отложи напоминание: m_abc-def; 30 минут"))
        assertTrue(SolProductLocalizer.containsSensitiveTerm("мой пароль 123"))
        assertTrue(SolProductLocalizer.containsSensitiveTerm("код подтверждения"))
        assertFalse(SolProductLocalizer.containsSensitiveTerm("гостиница у вокзала"))
    }
    @Test fun repeatedStaticLookupDoesNotNeedNetworkOrRepeatedPatternCompilation() {
        val start=System.nanoTime()
        repeat(100000) { assertEquals("Центр задач",SolProductLocalizer.tr(SolLanguage.RU,"任务中心")) }
        println("Product copy lookup 100000 calls ms="+(System.nanoTime()-start)/1000000)
    }
}
