/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * **Sol Ergonomic UI Pacing & Accessibility Timing Helper (`SolHumanAntiRiskEngine`)**
 *
 * Provides deterministic, smooth, responsive UI gesture timing and settling windows tailored to
 * Android app rendering complexity (lightweight utility apps vs rich media/scroll views vs complex
 * dynamic pages) so accessibility taps and swipes wait cleanly for animations to settle without
 * unnecessary fixed sleeps.
 *
 * Policy: ZERO anti-bot evasion, ZERO coordinate jitter/spoofing, ZERO CAPTCHA bypass logic.
 * All public types and method signatures are preserved for full binary/source compatibility.
 */
object SolHumanAntiRiskEngine {

    enum class RiskTier(val labelZh: String) {
        LOW_UTILITY("轻量工具"),
        MODERATE_SOCIAL("常规渲染"),
        STRICT_ANTI_BOT("复杂动态页"),
    }

    data class HumanGestureProfile(
        val riskTier: RiskTier,
        val tapDurationMs: Long,
        val postActionPacingMs: Long,
        val preSubmitDwellMs: Long,
        val swipeArcRatio: Float,
    )

    private val COMPLEX_UI_PKGS: Set<String> = setOf(
        "com.taobao.taobao",
        "com.taobao.litetao",
        "com.tmall.wireless",
        "com.taobao.idlefish",
        "com.xunmeng.pinduoduo",
        "com.jingdong.app.mall",
        "com.achievo.vipshop",
        "com.fanli.android.fans",
        "com.sankuai.meituan",
        "com.sankuai.meituan.takeoutnew",
        "me.ele",
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.xingin.xhs",
        "com.tencent.mm",
        "com.eg.android.AlipayGphone",
        "com.chinamworld.main",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.hexin.plat.android",
        "com.chinatelecom.bestpayclient",
        "com.tmri.app.main",
        "com.MobileTicket",
        "com.sdu.didi.psnger",
        "ctrip.android.view",
        "com.tongcheng.android",
        "com.sina.weibo",
        "com.dianping.v1",
        "com.alibaba.wireless",
    )

    private val MODERATE_PKGS: Set<String> = setOf(
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "com.zhihu.android",
        "com.smile.gifmaker",
        "com.kuaishou.nebula",
        "com.dragon.read",
        "com.phoenix.read",
        "com.ss.android.article.news",
        "com.qiyi.video",
        "com.tencent.qqlive",
        "com.hunantv.imgo.activity",
        "com.hunantv.imgo.samsung",
        "air.tv.douyu.android",
        "com.duowan.kiwi",
        "com.ximalaya.ting.android",
        "com.wuba",
        "com.baidu.searchbox",
        "com.quark.browser",
        "com.UCMobile",
        "com.tencent.mobileqq",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.tencent.wework",
        "com.netease.cloudmusic",
        "com.tencent.qqmusic",
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
    )

    /** Classifies an Android package by UI animation/rendering settling tier in O(1). */
    fun classifyRiskTier(pkg: String): RiskTier {
        val clean = pkg.trim()
        if (clean.isEmpty()) return RiskTier.MODERATE_SOCIAL
        if (clean in COMPLEX_UI_PKGS) return RiskTier.STRICT_ANTI_BOT
        if (clean in MODERATE_PKGS) return RiskTier.MODERATE_SOCIAL
        val low = clean.lowercase()
        return when {
            low.contains("bank") || low.contains("pay") || low.contains("wallet") || low.contains("shop") || low.contains("mall") ->
                RiskTier.STRICT_ANTI_BOT
            low.startsWith("com.android.") || low.startsWith("com.google.android.deskclock") ||
                low.startsWith("com.samsung.android.app.notes") || low.contains("settings") || low.contains("calculator") ->
                RiskTier.LOW_UTILITY
            else -> RiskTier.MODERATE_SOCIAL
        }
    }

    /** Returns a clean, deterministic accessibility tap contact duration in milliseconds. */
    fun sampleTapDurationMs(pkg: String = "", @Suppress("UNUSED_PARAMETER") rng: Random = Random): Long =
        when (classifyRiskTier(pkg)) {
            RiskTier.LOW_UTILITY -> 48L
            RiskTier.MODERATE_SOCIAL -> 54L
            RiskTier.STRICT_ANTI_BOT -> 60L
        }

    /** Returns a bounded, deterministic UI settling interval between consecutive accessibility actions. */
    fun sampleInterActionDelayMs(
        pkg: String,
        isGameMode: Boolean = false,
        afterTextInput: Boolean = false,
        @Suppress("UNUSED_PARAMETER") rng: Random = Random,
    ): Long {
        val tier = classifyRiskTier(pkg)
        if (afterTextInput) {
            return when (tier) {
                RiskTier.STRICT_ANTI_BOT -> 160L
                RiskTier.MODERATE_SOCIAL -> 115L
                RiskTier.LOW_UTILITY -> 70L
            }
        }
        if (isGameMode) return 120L
        return when (tier) {
            RiskTier.LOW_UTILITY -> 70L
            RiskTier.MODERATE_SOCIAL -> 110L
            RiskTier.STRICT_ANTI_BOT -> 150L
        }
    }

    /** Returns the exact geometric center of the target widget bounds (zero randomized jitter). */
    fun sampleBoundedPointPx(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        @Suppress("UNUSED_PARAMETER") rng: Random = Random,
    ): Pair<Float, Float> {
        val w = (right - left).coerceAtLeast(2)
        val h = (bottom - top).coerceAtLeast(2)
        return (left + w * 0.5f) to (top + h * 0.5f)
    }

    /** Clamps normalized coordinates safely inside the visible viewport (`6..994`) with zero jitter. */
    fun sampleJitteredNormPoint(
        xNorm: Int,
        yNorm: Int,
        @Suppress("UNUSED_PARAMETER") radius: Int = 4,
        @Suppress("UNUSED_PARAMETER") rng: Random = Random,
    ): Pair<Int, Int> = xNorm.coerceIn(6, 994) to yNorm.coerceIn(6, 994)

    /** Returns a smooth, deterministic Fitts-scaled swipe duration and straight-line arc (`0f`). */
    fun sampleSwipeDynamics(
        distancePx: Float,
        requestedDurationMs: Long,
        pkg: String = "",
        @Suppress("UNUSED_PARAMETER") rng: Random = Random,
    ): Pair<Long, Float> {
        val tier = classifyRiskTier(pkg)
        val safeDist = max(distancePx, 40f)
        val fittsBase = 135.0 + 36.0 * (ln(safeDist / 40.0 + 1.0) / ln(2.0))
        val targetMean = if (requestedDurationMs in 150L..900L) {
            (requestedDurationMs * 0.6 + fittsBase * 0.4)
        } else {
            fittsBase
        }
        val tierScale = if (tier == RiskTier.STRICT_ANTI_BOT) 1.05 else 1.0
        val dur = (targetMean * tierScale).roundToInt().toLong().coerceIn(165L, 950L)
        return dur to 0f
    }

    /** Builds a deterministic ergonomic gesture timing profile for the foreground package. */
    fun profileFor(pkg: String, isGameMode: Boolean = false, rng: Random = Random): HumanGestureProfile {
        val tier = classifyRiskTier(pkg)
        val (_, arc) = sampleSwipeDynamics(600f, 260L, pkg, rng)
        return HumanGestureProfile(
            riskTier = tier,
            tapDurationMs = sampleTapDurationMs(pkg, rng),
            postActionPacingMs = sampleInterActionDelayMs(pkg, isGameMode = isGameMode, afterTextInput = false, rng = rng),
            preSubmitDwellMs = sampleInterActionDelayMs(pkg, isGameMode = false, afterTextInput = true, rng = rng),
            swipeArcRatio = arc,
        )
    }
}
