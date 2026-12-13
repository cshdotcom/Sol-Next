package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class ObservedChecklistTest {
    @Test fun clausesMustCiteIndependentObservations() {
        val c=ObservedChecklist.start("1. 读取当前运力\n2. 查询城际票价",true)!!
        c.bind("1: 读取当前运力\n2: 查询城际票价")
        assertTrue("0/2" in c.missing().orEmpty())
        c.observe("当前运力 12 辆")
        c.bind("1: 当前运力12辆\n2: 当前运力12辆")
        assertTrue("1/2" in c.missing().orEmpty())
        c.bind("2: 票价 65 元")
        assertNotNull(c.missing())
        c.observe("城际票价 65 元")
        c.bind("2: 票价 65 元")
        assertNull(c.missing())
    }
    @Test fun ordinaryRequestsDoNotAllocateEvidenceBuffers(){
        assertNull(ObservedChecklist.start("打开设置，读取页面",true))
        assertNull(ObservedChecklist.start("1. 介绍甲\n2. 介绍乙",false))
    }
}
