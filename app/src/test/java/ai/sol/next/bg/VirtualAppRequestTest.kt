// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VirtualAppRequestTest {
    private fun parse(goal: String) =
        VirtualAppRequest.parse(goal, listOf("淘宝", "设置", "日历", "微信", "支付宝", "京东"))

    @Test fun explicitUnknownAppNeverMeansUseCurrentPage() {
        for (suffix in listOf("，读取当前页面", "，搜索淘宝", "搜索设置", "，点击确定", "，然后打开微信")) {
            assertEquals(suffix, VirtualAppRequest("未安装样例甲", false), parse("打开未安装样例甲$suffix"))
        }
        assertEquals(VirtualAppRequest("样例甲", false), parse("在样例甲里搜索微信"))
        assertNull(parse("读取当前页面"))
        assertNull(parse("在当前页面查找版本号"))
    }

    @Test fun pageActionsMustNotOpenAButtonLabelOrSearchTextAsAnApp() {
        for (text in listOf("点击设置", "搜索微信", "帮我选择京东", "在当前页面查找淘宝", "please tap Settings", "输入「支付宝」")) {
            assertNull(text, parse(text))
            org.junit.Assert.assertTrue(text, VirtualAppRequest.onCurrentPage(text))
        }
        for (text in listOf("打开设置", "进入淘宝，然后点击设置", "在淘宝上搜索微信", "帮我用微信搜索京东")) {
            org.junit.Assert.assertFalse(text, VirtualAppRequest.onCurrentPage(text))
        }
    }

    @Test fun simpleLaunchRetainsExactIdentityWithNaturalPunctuation() {
        for (goal in listOf("帮我打开日历", "麻烦打开日历", "麻烦你帮我打开一下日历。", "请你替我打开日历", "先打开日历",
            "帮我把日历打开", "麻烦将日历启动一下。")) {
            assertEquals(goal, VirtualAppRequest("日历", true), parse(goal))
        }
        for (goal in listOf("请帮我进入设置。", "打开一下「设置」！", "启动设置应用，待命。", "在手机上打开设置", "打开设置APP")) {
            assertEquals(goal, VirtualAppRequest("设置", true), parse(goal))
        }
        assertEquals(VirtualAppRequest("WhatsApp", true), parse("please open WhatsApp."))
        assertEquals(VirtualAppRequest("com.android.settings", true), parse("launch com.android.settings"))
        assertEquals(VirtualAppRequest("支付宝", true), parse("打开支付宝"))
        assertEquals(VirtualAppRequest("淘宝特价版", true), parse("打开淘宝特价版"))
        assertEquals(VirtualAppRequest("饿了么", true), parse("打开饿了么"))
        assertEquals(VirtualAppRequest("我的售后", true), parse("打开我的售后"))
    }

    @Test fun questionsAndNegationsBlockBothLaunchAndFallbackPackageInference() {
        for (goal in listOf("你能打开日历吗", "怎么打开日历", "不要打开微信", "麻烦不要打开设置",
            "请问如何打开淘宝？", "打开淘宝？", "打开微信吗。", "暂时别启动日历", "如果打开支付宝",
            "Can you open WhatsApp?", "Do not open Settings", "打开一下")) {
            assertEquals(goal, VirtualAppRequest("", false), parse(goal))
        }
        assertNull(parse("输入打开微信"))
        assertNull(parse("搜索怎么打开日历"))
        assertNull(parse("输入你能打开日历吗？"))
    }

    @Test fun theFirstAppIsRetainedForRealFollowUpWork() {
        for (goal in listOf("打开日历后查周末安排", "麻烦打开日历后搜索开会", "打开日历后，查看明天", "帮我把日历打开后查下周",
            "打开日历后再打开设置", "打开日历后打开设置", "帮我打开日历之后点击今天", "打开日历然后查看页面")) {
            assertEquals(goal, VirtualAppRequest("日历", false), parse(goal))
        }
        assertEquals(VirtualAppRequest("样例甲", false), parse("打开样例甲后查微信"))
        assertEquals(VirtualAppRequest("淘宝", false), parse("打开淘宝搜索售后查看"))
        assertEquals(VirtualAppRequest("淘宝", false), parse("打开淘宝搜索怎么打开微信"))
    }

    @Test fun launchesAndQueriesCannotCompleteByMerelyOpeningAnApp() {
        for (goal in listOf("打开淘宝搜索京东", "打开淘宝，读取页面", "打开淘宝然后打开设置", "打开淘宝帮我比价", "在淘宝上搜索微信")) {
            assertEquals(goal, VirtualAppRequest("淘宝", false), parse(goal))
        }
    }
}
