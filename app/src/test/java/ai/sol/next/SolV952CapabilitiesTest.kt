/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next

import ai.sol.next.i18n.SolI18n
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.personal.SolRoutine
import ai.sol.next.personal.SolRoutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolV952CapabilitiesTest {

    @Test
    fun i18nSupportsAll67GlobalLanguagesWithSpeechLocalesRtlAndLlmDirectives() {
        val langs = SolLanguage.entries
        assertEquals("Sol Next must ship all 67 unified global languages (66 Codex locales + Hebrew)", 67, langs.size)
        val rtlCodes = langs.filter { it.isRtl }.map { it.code }.toSet()
        assertTrue(rtlCodes.containsAll(setOf("ar", "he", "fa", "ur")))
        for (lang in langs) {
            assertTrue("Missing speech locale tag for ${lang.code}", lang.speechLocaleTag.isNotBlank())
            assertTrue("Missing native name for ${lang.code}", lang.nativeName.isNotBlank())
            assertTrue("Missing native equality copy for ${lang.code}", ai.sol.next.i18n.SolGlobalEqualityCopy.hasNativeEqualityCopy(lang))
            val strings = SolI18n.stringsFor(lang)
            assertTrue("Blank save label for ${lang.code}", strings.save.isNotBlank())
            if (lang != SolLanguage.ZH_CN) {
                val perms = ai.sol.next.i18n.SolCodexLocalePacks.lookup(lang, "权限与设备")
                assertTrue("Missing offline UI pack entry '权限与设备' for ${lang.code}", !perms.isNullOrBlank())
            }
            val llmDir = SolI18n.llmLanguageDirective(lang)
            assertTrue("Missing LLM directive for ${lang.code}", llmDir.isNotBlank())
        }
        assertEquals(
            "ja-JP",
            SolLanguage.resolveEffectiveSystemCodexLocale(listOf(java.util.Locale("eo", "001"), java.util.Locale("ja", "JP"))),
        )
    }

    @Test
    fun routineSchedulerIsMissedDetectsFirstRunMissAndPreservesFailureTracking() {
        val now = 2_000_000_000L
        val missedFirstRun = SolRoutine(
            id = "rt_first",
            title = "每日简报",
            prompt = "整理今日科技资讯",
            hour = 8,
            minute = 0,
            repeatDaily = true,
            enabled = true,
            lastRunMs = 0L,
            lastSuccessMs = 0L,
            nextTriggerAtMs = now - 30L * 60_000L, // Triggered 30 min ago, never succeeded!
        )
        assertTrue("Brand-new routine that missed its first trigger must be detected", SolRoutineScheduler.isMissed(missedFirstRun, now))

        val futureRoutine = missedFirstRun.copy(
            nextTriggerAtMs = now + 4L * 60L * 60_000L,
            createdAtMs = now - 60_000L,
        )
        assertFalse("Routine scheduled 4h in the future must NOT be marked missed", SolRoutineScheduler.isMissed(futureRoutine, now))

        val intervalRoutineAfterFailure = SolRoutine(
            id = "rt_interval",
            title = "每2小时巡检",
            prompt = "检查监控指标",
            hour = 0,
            minute = 0,
            intervalMinutes = 120,
            enabled = true,
            lastRunMs = now - 4L * 60L * 60_000L,
            lastSuccessMs = now - 4L * 60L * 60_000L,
            lastAttemptMs = now - 5L * 60_000L, // Recent failed attempt did NOT clobber lastSuccessMs!
            consecutiveFailures = 1,
        )
        assertTrue("Interval routine with stale lastSuccessMs after failure must be flagged missed", SolRoutineScheduler.isMissed(intervalRoutineAfterFailure, now))
    }

    @Test
    fun multiVirtualScreenParserHandlesShortNumberDisplayIdAndNamedSlotCommands() {
        val c1 = ai.sol.next.bg.SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("在1打开抖音")
        assertEquals(1, c1?.screenNumber)
        assertEquals("open_app", c1?.actionKind)
        assertEquals("抖音", c1?.commandBody)

        val c2 = ai.sol.next.bg.SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("在11号屏搜北京美食")
        assertEquals(11, c2?.screenNumber)
        assertEquals("run", c2?.actionKind)
        assertEquals("搜北京美食", c2?.commandBody)

        val c3 = ai.sol.next.bg.SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("在虚拟屏1点返回")
        assertEquals(1, c3?.screenNumber)
        assertEquals("back", c3?.actionKind)

        val c4 = ai.sol.next.bg.SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("接管11号屏")
        assertEquals(11, c4?.screenNumber)
        assertEquals("takeover", c4?.actionKind)

        val c5 = ai.sol.next.bg.SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("关闭虚拟屏2")
        assertEquals(2, c5?.screenNumber)
        assertEquals("close", c5?.actionKind)
    }

    @Test
    fun socialMediaCreatePublishParserCoversXiaohongshuDouyinAndForegroundContext() {
        val r1 = ai.sol.next.superapp.SolSocialMediaPublishEngine.parseCreateRequestStatic(
            "生成一张赛博朋克咖啡馆图片发到小红书，标题写深夜灵感角落",
        )
        assertEquals("image", r1?.mediaKind)
        assertEquals("xiaohongshu", r1?.platform)
        assertEquals("深夜灵感角落", r1?.explicitTitle)
        assertTrue(r1?.visualPrompt?.contains("赛博朋克咖啡馆") == true)

        val r2 = ai.sol.next.superapp.SolSocialMediaPublishEngine.parseCreateRequestStatic(
            "在抖音生成视频发送：海边日落慢镜头 #海边日落 #治愈",
        )
        assertEquals("video", r2?.mediaKind)
        assertEquals("douyin", r2?.platform)
        assertEquals(listOf("#海边日落", "#治愈"), r2?.explicitTags)

        // Foreground-context auto-detection INSIDE Xiaohongshu & Douyin
        val r3 = ai.sol.next.superapp.SolSocialMediaPublishEngine.parseCreateRequestStatic(
            task = "生成一张极简桌面好物图片发送",
            foregroundPkg = "com.xingin.xhs",
        )
        assertEquals("image", r3?.mediaKind)
        assertEquals("xiaohongshu", r3?.platform)

        val r4 = ai.sol.next.superapp.SolSocialMediaPublishEngine.parseCreateRequestStatic(
            task = "生成一个橘猫写代码视频直接发布",
            foregroundPkg = "com.ss.android.ugc.aweme",
        )
        assertEquals("video", r4?.mediaKind)
        assertEquals("douyin", r4?.platform)
        assertTrue(r4?.autoPublishRequested == true)

        // Pure generation without platform
        val r5 = ai.sol.next.superapp.SolSocialMediaPublishEngine.parseCreateRequestStatic("画一张雪山日出")
        assertEquals("image", r5?.mediaKind)
        assertEquals("", r5?.platform)

        // Must NOT hijack video-watching comprehension commands
        assertEquals(null, ai.sol.next.superapp.SolSocialMediaPublishEngine.parseCreateRequestStatic("看看这个视频讲了什么"))
    }

    @Test
    fun mediaGenMultiProtocolParsersAndPlatformSizesWorkCleanly() {
        assertEquals("1024x1536", ai.sol.next.superapp.SolMediaGenEngine.resolveImageSize("1024x1024", "3:4"))
        assertEquals("1024x1792", ai.sol.next.superapp.SolMediaGenEngine.resolveImageSize("1024x1024", "9:16"))
        assertEquals("1024x1024", ai.sol.next.superapp.SolMediaGenEngine.resolveImageSize("1024x1024", "1:1"))
        assertTrue(ai.sol.next.superapp.SolMediaGenEngine.isGeminiEndpoint("https://generativelanguage.googleapis.com/v1beta/openai", "gemini", "openai"))
        assertTrue(ai.sol.next.superapp.SolMediaGenEngine.isDashScopeEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen"))

        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val zhipuObj = json.parseToJsonElement("""{"id":"task_zp_1","video_result":[{"url":"https://cdn.example/v.mp4"}]}""") as kotlinx.serialization.json.JsonObject
        assertEquals("task_zp_1", ai.sol.next.superapp.SolMediaGenEngine.extractTaskIdFromJson(zhipuObj))
        assertEquals("https://cdn.example/v.mp4", ai.sol.next.superapp.SolMediaGenEngine.extractVideoUrlFromJson(zhipuObj))

        val arkObj = json.parseToJsonElement("""{"id":"cgt_99","content":{"video_url":"https://ark.example/out.mp4"}}""") as kotlinx.serialization.json.JsonObject
        assertEquals("https://ark.example/out.mp4", ai.sol.next.superapp.SolMediaGenEngine.extractVideoUrlFromJson(arkObj))
    }
}
