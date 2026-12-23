/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualWechatTest {
    private val cloneType = "android.os.usertype.profile.CLONE"
    private fun profile(id: Int, parent: Int = 0, type: String = cloneType, enabled: Boolean = true) =
        VirtualWechat.Profile(id, parent, type, enabled)

    @Test fun explicitCloneLabelsInEitherOrder() {
        for (name in listOf(
            "微信分身", "微信的分身", "微信双开", "微信副本", "微信副应用", "微信克隆",
            "微信（分身）", "分身微信", "双开的微信", "第二个微信", "第二套微信", "副微信",
            "WeChat clone", "Clone WeChat", "DUAL wechat", "WeChat (duplicate)",
        )) {
            assertTrue(name, VirtualWechat.wantsClone(name))
            assertFalse(name, VirtualWechat.wantsPrimary(name))
            assertFalse(name, VirtualWechat.ambiguous(name))
        }
    }

    @Test fun plainLabelsAndOtherAppsDoNotRequestAClone() {
        for (name in listOf(
            "", "微信", "打开微信", "WeChat", "com.tencent.mm", "微信聊天记录",
            "双开微信读书", "分身微信支付", "微信读书分身", "微信支付", "企业微信", "双开浏览器",
            "第二个联系人", "支付宝分身", "系统的应用分身设置", "clone", "dual messenger",
        )) {
            assertFalse(name, VirtualWechat.wantsClone(name))
            assertFalse(name, VirtualWechat.ambiguous(name))
        }
    }

    @Test fun explicitPrimaryIsNeverAClone() {
        for (name in listOf("主微信", "微信主应用", "微信本体", "微信原版", "原版微信", "微信主号", "Primary WeChat")) {
            assertTrue(name, VirtualWechat.wantsPrimary(name))
            assertFalse(name, VirtualWechat.wantsClone(name))
            assertFalse(name, VirtualWechat.ambiguous(name))
            assertEquals(name, "微信", VirtualWechat.normalized(name))
        }
    }

    @Test fun simultaneousPrimaryAndCloneIsAmbiguousInAnyOrder() {
        for (text in listOf(
            "打开主微信和微信分身", "打开微信分身，再打开主微信", "微信与微信分身",
            "微信、微信双开", "先打开原版微信，再打开双开微信", "Primary WeChat and WeChat clone",
        )) assertTrue(text, VirtualWechat.ambiguous(text))
    }

    @Test fun normalizationPreservesTaskDetailsAndUnaffectedNames() {
        assertEquals("打开微信，查看未读消息", VirtualWechat.normalized("打开微信分身，查看未读消息"))
        assertEquals("在微信里搜索天气", VirtualWechat.normalized("在第二个微信里搜索天气"))
        assertEquals("打开微信后返回", VirtualWechat.normalized("打开微信本体后返回"))
        assertEquals("微信读书", VirtualWechat.normalized("微信读书"))
        assertEquals("", VirtualWechat.normalized(""))
    }

    @Test fun noGuessBasedOnProfileIdLabelOrSimilarType() {
        assertNull(VirtualWechat.select(0, emptyList()))
        for (type in listOf(
            "", "CLONE", "微信分身", "android.os.usertype.profile.MANAGED",
            "android.os.usertype.profile.PRIVATE", "android.os.usertype.full.SECONDARY",
            "android.os.usertype.profile.CLONE.extra", "android.os.usertype.profile.clone",
        )) {
            assertNull(type, VirtualWechat.select(0, listOf(profile(999, type = type))))
        }
    }

    @Test fun onlyEnabledCloneOfCurrentUserIsEligible() {
        val profiles = listOf(
            profile(8, 7), profile(10, 7, enabled = false), profile(12, 0),
            profile(11, 7, type = "android.os.usertype.profile.MANAGED"),
        )
        assertEquals(8, VirtualWechat.select(7, profiles))
        assertEquals(12, VirtualWechat.select(0, profiles))
        assertNull(VirtualWechat.select(99, profiles))
        assertNull(VirtualWechat.select(7, profiles.drop(1)))
    }

    @Test fun rejectsSelfSystemUserAndNegativeProfileIds() {
        assertNull(VirtualWechat.select(0, listOf(profile(0), profile(-1))))
        assertNull(VirtualWechat.select(12, listOf(profile(12, 12), profile(0, 12), profile(-20, 12))))
    }

    @Test fun multipleDistinctClonesAreAmbiguousEvenWhenOrderingChanges() {
        val first = profile(10)
        val second = profile(999)
        assertNull(VirtualWechat.select(0, listOf(first, second)))
        assertNull(VirtualWechat.select(0, listOf(second, first, first)))
        assertEquals(10, VirtualWechat.select(0, listOf(first, first)))
    }

    @Test fun verifiesBothDisplayAndUserForTheExactWeChatPackage() {
        val pkg = "com.tencent.mm"
        assertTrue(VirtualWechat.validTop(2, 2, 0, 0, pkg))
        assertTrue(VirtualWechat.validTop(3, 3, 12, 12, pkg))
        assertFalse(VirtualWechat.validTop(3, 3, 12, 0, pkg))
        assertFalse(VirtualWechat.validTop(3, 3, 0, 12, pkg))
        assertFalse(VirtualWechat.validTop(3, 3, 12, 13, pkg))
        assertFalse(VirtualWechat.validTop(3, 3, -1, -1, pkg))
        assertFalse(VirtualWechat.validTop(3, 4, 12, 12, pkg))
        assertFalse(VirtualWechat.validTop(3, 0, 12, 12, pkg))
        assertFalse(VirtualWechat.validTop(0, 0, 12, 12, pkg))
        assertFalse(VirtualWechat.validTop(-1, -1, 12, 12, pkg))
    }

    @Test fun unknownOrSimilarForegroundPackageCannotAuthorizeAnAction() {
        for (pkg in listOf(null, "", "com.tencent.wework", "COM.TENCENT.MM", "com.tencent.mm.extra", "com.tencent.mm ")) {
            assertFalse(VirtualWechat.validTop(8, 8, 12, 12, pkg))
        }
    }

    @Test fun failureExplicitlyReportsNoPrimaryFallback() {
        assertTrue(VirtualWechat.UNAVAILABLE.contains("分身"))
        assertTrue(VirtualWechat.UNAVAILABLE.contains("未改用主微信"))
    }

    @Test fun bracketedNamesAreFullyNormalizedAndOrdinalsDoNotStealOtherTargets() {
        assertEquals("打开微信", VirtualWechat.normalized("打开微信（分身）"))
        assertEquals("微信", VirtualWechat.normalized("WeChat (clone)"))
        assertFalse(VirtualWechat.wantsClone("打开微信第二个聊天"))
        assertFalse(VirtualWechat.wantsClone("企业微信分身"))
        assertFalse(VirtualWechat.wantsClone("wechatty clone"))
        assertTrue(VirtualWechat.ambiguous("打开微信和分身"))
        assertTrue(VirtualWechat.ambiguous("微信分身和微信"))
    }

    @Test fun onlyTheRequestedLaunchTargetCanSelectAClone() {
        assertTrue(VirtualWechat.cloneTarget("微信分身", null))
        assertTrue(VirtualWechat.cloneTarget("打开微信分身，查找联系人", "微信"))
        assertTrue(VirtualWechat.cloneTarget("open WeChat clone", "微信"))
        assertFalse(VirtualWechat.cloneTarget("打开微信分身", ""))
        assertFalse(VirtualWechat.cloneTarget("打开相册，搜索微信分身", "相册"))
        assertFalse(VirtualWechat.cloneTarget("打开浏览器搜索微信分身", "微信"))
        assertFalse(VirtualWechat.cloneTarget("搜索第二个微信", null))
        assertFalse(VirtualWechat.cloneTarget("不要打开微信分身", "微信"))
        assertFalse(VirtualWechat.cloneTarget("打开微信，搜索微信分身", "微信"))
        assertFalse(VirtualWechat.cloneTarget("打开主微信及分身微信", "微信"))
        assertFalse(VirtualWechat.cloneLabel("搜索微信分身"))
    }

    @Test fun rejectsUnknownOwnerOrContradictoryProfileData() {
        assertNull(VirtualWechat.select(-1, listOf(profile(12, -1))))
        assertNull(VirtualWechat.select(0, listOf(profile(12), profile(12, 9))))
        assertNull(VirtualWechat.select(0, listOf(profile(12), profile(12, enabled = false))))
    }

    @Test fun bindingCheckRequiresAnExactAuthenticatedResult() {
        assertNull(VirtualWechat.binding(null))
        assertNull(VirtualWechat.binding(1 to "CLONE"))
        assertNull(VirtualWechat.binding(0 to "CLONE_OTHER"))
        assertNull(VirtualWechat.binding(0 to "PRIMARY "))
        val primary = VirtualWechat.binding(0 to "PRIMARY")
        val clone = VirtualWechat.binding(0 to "CLONE")
        val unbound = VirtualWechat.binding(0 to "NONE")
        assertTrue(VirtualWechat.matches(primary, false))
        assertTrue(VirtualWechat.matches(clone, true))
        assertFalse(VirtualWechat.matches(primary, true))
        assertFalse(VirtualWechat.matches(clone, false))
        assertFalse(VirtualWechat.matches(unbound, false))
        assertFalse(VirtualWechat.matches(null, true))
    }
}
