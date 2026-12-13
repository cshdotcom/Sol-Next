package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class UniversalAssignmentsTest {
    private val apps=mapOf("星砂图鉴" to "probe.a","雾海谱库" to "probe.b","星砂图鉴Pro" to "probe.pro","CloudGlyph" to "probe.c")
    @Test fun installedNamesAndNewReadOnlyOperationsNeedNoIndustryCatalogue() {
        val p=UniversalAssignments.plan("只读地在星砂图鉴和雾海谱库里辨析Q-7纹理；全局条件：保留原始单位和2027型号，不要修改数据",apps)!!
        assertEquals(listOf("probe.a","probe.b"),p.tasks.map { it.pkg })
        assertTrue(p.tasks.all { "辨析Q-7纹理" in it.goal && "保留原始单位和2027型号" in it.goal && "不要修改数据" in it.goal })
        assertTrue(p.tasks.all { it.dependsOn.isEmpty() })
    }
    @Test fun heterogeneousQueriesFeedAThirdApplicationAndKeepConditions() {
        val p=UniversalAssignments.plan("打开星砂图鉴读取页面，同时打开雾海谱库读取页面，然后用CloudGlyph根据以上结果分析差异；条件：仅用离线数据",apps)!!
        assertEquals(listOf("probe.a","probe.b","probe.c"),p.tasks.map { it.pkg })
        assertEquals(emptyList<Int>(),p.tasks[1].dependsOn)
        assertEquals(listOf(0,1),p.tasks[2].dependsOn)
        assertTrue(p.tasks.all { "仅用离线数据" in it.goal })
    }
    @Test fun numberedDependenciesAndRepeatedAppsKeepSourceOrder() {
        val input="1. 在星砂图鉴读取A7\n2. 在雾海谱库分析B8\n3. 在星砂图鉴根据第2项结果比较C9"
        val p=UniversalAssignments.plan(input,apps)!!
        assertEquals(listOf(0,1),p.tasks[2].dependsOn)
        assertEquals(emptyList<Int>(),p.tasks[1].dependsOn)
    }
    @Test fun longestInstalledAliasAndEnglishQueriesAreResolvedPrecisely() {
        val p=UniversalAssignments.plan("read from 星砂图鉴Pro meanwhile inspect CloudGlyph then analyze above results in 星砂图鉴",apps)!!
        assertEquals(listOf("probe.pro","probe.c","probe.a"),p.tasks.map { it.pkg })
        assertEquals(listOf(0,1),p.tasks[2].dependsOn)
    }
    @Test fun ambiguityUnknownAppsWritesAndUnmappedStepsKeepTheOriginalRequestIntact() {
        for(input in listOf("在星砂图鉴和未知引擎里读取数据","打开星砂图鉴读取，然后删除雾海谱库","在星砂图鉴和雾海谱库里部署版本","读取星砂图鉴，然后整理桌上的物料","1. 在星砂图鉴根据第2项结果读取\n2. 在雾海谱库分析")) assertNull(input,UniversalAssignments.plan(input,apps))
        assertNull(UniversalAssignments.plan("read CloudGlyph meanwhile inspect 星砂图鉴",apps+mapOf("cloudglyph" to "probe.other")))
    }

    @Test fun allExplicitSharedAppConjunctionsAreCandidates() {
        for(join in listOf("和","与","及","跟","、","，",",")) {
            val request="在星砂图鉴${join}雾海谱库里查验Q7"
            assertTrue(request,UniversalAssignments.candidate(request))
            assertEquals(2,UniversalAssignments.plan(request,apps)!!.tasks.size)
        }
    }
}
