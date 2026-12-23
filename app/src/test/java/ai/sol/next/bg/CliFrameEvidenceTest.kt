// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import org.junit.Assert.*
import org.junit.Test

class CliFrameEvidenceTest {
    private fun node(label: String) = UiElement(1, "text", label, bounds = UiBounds(20, 20, 310, 100))
    private fun check(goal: String, quote: String, row: String = quote, expected: Boolean = true) {
        val verdict = CliFrameEvidence.evaluate(goal, node(quote), quote, row, null)
        assertEquals("$goal / $quote / $row -> $verdict", expected, verdict.verified)
    }
    private fun reject(goal: String, quote: String, row: String = quote) = check(goal, quote, row, false)

    @Test fun clockInThreeLanguagesAndNamedCities() {
        check("请帮我用虚拟屏打开时钟，告诉我现在是几点了？", "09:32")
        check("在虚拟屏 2 上查看当前时间", "18:24:07")
        check("請在虛擬螢幕上打開時鐘，幫我看看現在幾點了？", "下午 3 點 05 分")
        check("What time is it now?", "9:20 PM")
        check("On virtual screen 1, open Clock and tell me the current time.", "10:25")
        check("请问东京现在几点？", "09:32", "东京 09:32")
        check("What time is it in New York?", "08:09", "New York 08:09")
        check("北京现在几点几分？", "北京时间 03：12")
        check("麻煩幫我查一下現在幾點鐘了嗎？", "10：02")
    }

    @Test fun androidMajorRequiresAnExactSameRowVersionLabel() {
        check("请在虚拟屏上打开设置，查看这台手机的 Android 版本号是多少？", "16", "Android 版本 16")
        check("使用虚拟屏，查一下当前安卓版本，只读，不要修改任何设置。", "安卓版本：15")
        check("請幫我查詢手機的 Android 版本號", "16", "Android 版本號 16")
        check("Check the Android version on my phone", "14", "14 Android version")
        check("What is the Android version?", "Android version: 13")
        check("请用虚拟屏打开手机设置，只查看这台手机上的安卓系统版本，只读不要修改任何设置。", "16", "Android 版本 16")
        check("On virtual screen #2, open Settings and check Android version, do not change anything.", "16", "Android version 16")
        for (row in listOf("16", "版本号 16", "Android SDK 16", "Android 16", "One UI 版本 16",
            "iOS 版本 16", "型号 Android 版本 16", "Android 安全补丁版本 16", "Android 版本 16 17",
            "Android 版本 16.1", "Android 版本 16 GB", "Android 版本 16 新版本可用", "Android 版本 16 广告",
            "Android 版本 16%")) reject("查看 Android 版本", "16", row)
        reject("查看 Android 版本", "99", "Android 版本 99")
        reject("查看 Android 版本", "3.2.1", "Android 版本 3.2.1")
        reject("查看版本号", "16", "Android 版本 16")
    }

    @Test fun dottedVersionBindsTheActualProductAndLabel() {
        check("检查版本号", "版本号 3.2.1")
        check("在虚拟屏上读取 Sol Next 的版本号", "0.3.8", "Sol Next 版本号 0.3.8")
        check("查一下微信版本号是多少？", "8.0.43", "微信 版本 8.0.43")
        check("Check the version of MyApp", "v2.1.0", "MyApp version v2.1.0")
        reject("查看微信版本号", "8.0.43", "企业微信 版本 8.0.43")
        reject("查看微信版本号", "8.0.43", "支付宝 版本 8.0.43")
        reject("查看版本号", "192.168.0.1", "IP 192.168.0.1")
        reject("查看版本号", "3.2", "版本 3.2 4.1")
        reject("查看版本号", "3.2", "3.2")
        reject("打开微信，查看版本号", "版本 3.2")
    }

    @Test fun weatherRequiresItsLocationAndCorrectValueType() {
        check("请用虚拟屏打开天气，帮我看看北京今天的天气怎么样？", "北京 晴 24℃")
        check("今天臺北的天氣如何？", "多雲 25°C", "台北 多雲 25°C")
        check("幫我查一下香港現在的氣溫", "23°", "香港 氣溫 23°")
        check("What is the weather in New York today?", "Partly cloudy", "New York Partly cloudy")
        check("What's the weather like in Taipei?", "Clear", "Taipei Clear")
        check("How's the weather in York?", "York sunny 24°C")
        check("Check the temperature in London", "-2°C", "London -2°C")
        reject("北京现在几度？", "晴天", "北京 晴天")
        reject("北京天气几度？", "晴天", "北京 晴天")
        reject("What's the weather in York?", "sunny", "New York sunny")
        reject("查北京天气", "上海 23℃", "北京 上海 23℃")
        reject("查北京天气", "23℃", "北京路 23℃")
        reject("查北京天气", "23℃", "北京 23℃ 35℃")
        reject("查北京天气", "23℃", "北京 明天 23℃")
        reject("查天气", "温度 18")
        reject("查北京天气", "09:20", "北京 09:20")
        reject("查北京天气", "北京", "北京 25℃")
    }

    @Test fun refusesAmbiguousTimesRepeatedRowsAndUnrelatedObjects() {
        for (text in listOf("25:20", "24:00", "1:70", "02:61", "23:59:99", "15:34 PM", "123:45",
            "上次 09:32", "09:32 闹钟", "09:32 开始", "广告 09:32", "09:32 10:32", "计时器 09:32",
            "09:32 缓存", "暂无数据 09:32", "09:32 空状态", "09:32 示例", "09:32 正在加载",
            "last updated 09:32", "sponsored 09:32", "09:32 timer", "09:32 alarm")) reject("现在几点？", text)
        reject("查看北京的时间", "09:32", "东京 09:32")
        reject("查看北京的时间", "09:32", "北京 09:32 伦敦")
        reject("查看北京的时间", "09:32", "北京 19:32")
        reject("查看时间", "09:32", "09:32 09:32")
        reject("查看时间", "09:32", "09:32 旧提示")
        reject("查看时间", "09:32", "09:32 余额")
    }

    @Test fun neverTurnsNavigationWriteNegationOrMultipleDemandsIntoARead() {
        for (goal in listOf("查时间并设置提醒", "请不要查看时间", "如果有时间就显示", "请改时间", "设置时间",
            "修改时间后告诉我时间", "查时间，修改设置", "查看时间和天气", "在两个虚拟屏上查看时间",
            "查时间并截图", "先删除闹钟再看几点", "查看时间，发给小明", "支付后查看时间",
            "打开支付页面，查看时间", "打开天气，查看时间", "1. 查看时间\n2. 读取版本",
            "Read time and add an alarm", "Do not read the time", "Open Clock and change time",
            "Check the time, then send it", "Check the time or weather", "Check the time and save")) {
            reject(goal, "09:32")
        }
        for (goal in listOf("升级 Android 版本", "更改 Android 版本后查版本", "查 Android 版本，再安装更新",
            "仅读取，查 Android 版本并发给我", "Check Android version and update", "不要改版本，改系统设置")) {
            reject(goal, "16", "Android 版本 16")
        }
    }

    @Test fun disabledButtonsSecretsHintsAndExistingWritePolicyStayBlocked() {
        val clock = node("09:32")
        for (candidate in listOf(clock.copy(enabled = false), clock.copy(role = "button", clickable = true),
            clock.copy(label = "", hint = "09:32"), clock.copy(editable = true), clock.copy(checkable = true))) {
            assertFalse(CliFrameEvidence.evaluate("查看时间", candidate, "09:32", "09:32", null).verified)
        }
        for (secret in listOf("验证码 123456", "OTP 09:32", "密码 09:32", "已隐藏", "１２３４５６")) {
            val result = CliFrameEvidence.evaluate("查看时间", node(secret), secret, secret, null)
            assertFalse(result.verified)
            assertFalse(secret in result.summary)
        }
        reject("领取奖励", "领取成功")
        reject("查看版本号并收藏", "版本号 3.2")
        reject("查询积分", "积分 80", "广告 积分 80")
        reject("查看北京天气", "北京 25℃", "北京 25℃ 验证码")
    }
}
