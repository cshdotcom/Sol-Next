package ai.sol.next.core.graph

import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TravelWorkflowTest {
    private val firstDay=LocalDate.of(2026,12,13)
    private fun plan()=ItineraryPlan(listOf(
        TravelLeg("苏州","杭州",firstDay,1,"灵隐寺"),
        TravelLeg("杭州","苏州",firstDay.plusDays(1),0,""),
        TravelLeg("苏州","合肥",firstDay.plusDays(1),1,""),
        TravelLeg("合肥","苏州",firstDay.plusDays(2),0,""),
        TravelLeg("苏州","扬州",firstDay.plusDays(2),1,"瘦西湖"),
        TravelLeg("扬州","苏州",firstDay.plusDays(3),0,""),
        TravelLeg("苏州","宁波",firstDay.plusDays(3),1,"天一阁"),
        TravelLeg("宁波","苏州",firstDay.plusDays(4),0,"")),
        true,"去哪儿","高德",true,true)

    private data class Observation(val fields:List<String>,val screen:String,val selected:String)
    private fun observation(w:TravelWorkflow,t:TravelWorkflow.Task):Observation {
        val leg=w.plan.legs[t.index]
        val fields=when(t.kind) {
            TravelWorkflow.Kind.TICKET -> listOf(leg.from+"站",leg.to+"站","G${100+t.index}",
                if(t.deps.isEmpty())"08:00" else "12:00",if(t.deps.isEmpty())"10:00" else "14:00","￥388")
            TravelWorkflow.Kind.HOTEL -> listOf(leg.to+"旅店","￥300")
            TravelWorkflow.Kind.EAT -> listOf(leg.to+"面馆","￥30")
            TravelWorkflow.Kind.ROUTE, TravelWorkflow.Kind.CHANGE -> listOf("公交8路","20")
        }
        val selected=fields.joinToString(" ")+(if(t.kind in setOf(TravelWorkflow.Kind.ROUTE,TravelWorkflow.Kind.CHANGE))"分钟" else "")
        val dates="${leg.day} ${leg.day.plusDays(leg.nights.toLong())}"
        val endpoints=w.endpoints(t)?.let { it.first+" 到 "+it.second }.orEmpty()
        return Observation(fields,"${leg.to} $dates\n$endpoints\n$selected",selected)
    }

    @Test fun completeAllEightLegsFourStaysThreeTransfersAndReturnToOrigin() = runTest {
        val w=TravelWorkflow(plan())
        assertEquals(8,w.tasks.count { it.kind==TravelWorkflow.Kind.TICKET })
        assertEquals(4,w.tasks.count { it.kind==TravelWorkflow.Kind.HOTEL })
        assertEquals(setOf("C3","C5","C7"),w.tasks.filter { it.kind==TravelWorkflow.Kind.CHANGE }.map { it.id }.toSet())
        assertEquals(12,w.tasks.count { it.kind==TravelWorkflow.Kind.EAT })
        assertEquals(41,w.tasks.size)
        assertEquals(setOf("去哪儿","高德"),w.lanes.toSet())
        val visited=mutableListOf<String>()
        w.lanes.map { lane -> async {
            while(true) {
                val node=w.graph.take(lane) ?: break
                val task=w.byId.getValue(node.id)
                assertTrue(task.deps.all { w.graph.row(it).state==WorkGraph.State.DONE })
                assertTrue(w.instructions(task).contains("仅在${task.lane}内查看"))
                val o=observation(w,task)
                assertNull("${task.id} ${o.fields}",w.validate(task,o.fields,o.screen,o.selected))
                w.graph.finish(task.id,o.fields)
                visited+=task.id
                yield()
            }
        } }.awaitAll()
        assertEquals(w.tasks.size,visited.distinct().size)
        assertTrue(w.graph.snapshot().values.all { it.state==WorkGraph.State.DONE })
        assertEquals("苏州站" to "苏州站",w.endpoints(w.byId.getValue("C3")))
        assertEquals("杭州站" to "杭州旅店",w.endpoints(w.byId.getValue("A1")))
        assertEquals("杭州旅店" to "灵隐寺",w.endpoints(w.byId.getValue("P1")))
        assertEquals("灵隐寺" to "杭州旅店",w.endpoints(w.byId.getValue("R1")))
        assertEquals("杭州旅店" to "杭州站",w.endpoints(w.byId.getValue("B1")))
        assertTrue("41/41" in w.report())
        assertTrue("8 段 · 4 晚" in w.report())
        assertTrue("宁波 → 苏州" in w.report())
        println("TRAVEL_GRAPH legs=8 stays=4 transfers=3 meals=12 nodes=41 completed=41 lanes=2")
    }

    @Test fun unavailableTransportBlocksItsDependantsAndPreservesOtherResearch() = runTest {
        val w=TravelWorkflow(plan())
        assertEquals("T1",w.graph.take("去哪儿")?.id)
        val task=w.byId.getValue("T1")
        val o=observation(w,task)
        val sold=o.selected+" 暂无余票"
        assertNotNull(w.validate(task,o.fields,o.screen+"\n"+sold,sold))
        w.graph.block("T1","暂无余票")
        assertEquals(WorkGraph.State.BLOCKED,w.graph.row("A1").state)
        assertEquals(WorkGraph.State.READY,w.graph.row("H1").state)
        assertEquals(WorkGraph.State.READY,w.graph.row("T3").state)
        assertTrue("待核验" in w.report())
        assertFalse("41/41" in w.report())
    }

    @Test fun ticketsRejectWrongDatesPricesDirectionServiceAndOvernightArrival() {
        val w=TravelWorkflow(plan());val task=w.byId.getValue("T1");val o=observation(w,task)
        assertNull(w.validate(task,o.fields,o.screen,o.selected))
        assertNotNull(w.validate(task,o.fields,o.screen.replace("2026-12-13","2025-12-13"),o.selected))
        assertNotNull(w.validate(task,o.fields,o.screen.replace("2026-12-13","2026-12-14"),o.selected))
        assertNotNull(w.validate(task,o.fields.dropLast(1)+"￥38",o.screen,o.selected))
        assertNotNull(w.validate(task,o.fields.dropLast(1)+"388",o.screen,o.selected))
        val reverse=o.fields.toMutableList().apply { this[0]="杭州站";this[1]="苏州站" }
        assertNotNull(w.validate(task,reverse,o.screen,o.selected))
        val overnight=o.fields.toMutableList().apply { this[3]="23:00";this[4]="06:00" }
        val selected=overnight.joinToString(" ")+" 次日"
        assertNotNull(w.validate(task,overnight,"2026-12-13\n$selected",selected))
        val noTrain=o.fields.toMutableList().apply { this[2]="待查询" }
        val noTrainRow=noTrain.joinToString(" ")
        assertNotNull(w.validate(task,noTrain,"2026-12-13\n$noTrainRow",noTrainRow))
        assertNotNull(w.validate(task,o.fields,o.screen.replace("G100","G1000"),o.selected.replace("G100","G1000")))
        assertNotNull(w.validate(task,o.fields,o.screen,o.selected+"\n不存在的行"))
    }

    @Test fun transferChecksBothStationsAndRealTimeBetweenLegs() = runTest {
        val w=TravelWorkflow(plan())
        while(w.graph.row("T3").state!=WorkGraph.State.DONE) {
            val t=w.byId.getValue(w.graph.take("去哪儿")!!.id)
            val o=observation(w,t)
            w.graph.finish(t.id,o.fields)
        }
        val t=w.byId.getValue("C3");val o=observation(w,t)
        assertTrue(w.connectionFits(t,60))
        assertFalse(w.connectionFits(t,61))
        assertNull(w.validate(t,o.fields,o.screen,o.selected))
        assertNotNull(w.validate(t,listOf("公交8路","70"),o.screen+"\n公交8路 70分钟","公交8路 70分钟"))
        assertNotNull(w.validate(t,listOf("公交8路","20"),o.screen.replace("20分钟","1小时20分钟"),"公交8路 1小时20分钟"))
    }

    @Test fun hotelsRequireBothDatesAndEveryNight() {
        val w=TravelWorkflow(plan());val t=w.byId.getValue("H1");val o=observation(w,t)
        assertTrue("2026-12-13" in w.instructions(t) && "2026-12-14" in w.instructions(t))
        assertNull(w.validate(t,o.fields,o.screen,o.selected))
        assertNotNull(w.validate(t,o.fields,o.screen.replace("2026-12-14","2026-12-13"),o.selected))
        assertNotNull(w.validate(t,o.fields,o.screen.replace("杭州","合肥"),o.selected.replace("杭州","合肥")))
        val long=TravelWorkflow(plan().copy(legs=listOf(TravelLeg("苏州","杭州",firstDay,3,"灵隐寺"))))
        assertEquals(9,long.tasks.count { it.kind==TravelWorkflow.Kind.EAT })
        assertTrue("2026-12-16" in long.instructions(long.byId.getValue("H1")))
    }

    @Test fun ticketCannotBorrowACheaperPriceFromAnotherVisibleTrain() {
        val w=TravelWorkflow(plan());val task=w.byId.getValue("T1")
        val row1="苏州站 杭州站 G100 08:00 10:00 ￥388"
        val row2="苏州站 杭州站 G200 14:00 16:00 ￥138"
        val fields=listOf("苏州站","杭州站","G100","08:00","10:00","￥138")
        val selected=row1+"\n"+row2
        assertNotNull("A quote must belong to the selected service",w.validate(task,fields,"2026-12-13\n"+selected,selected))
    }

    @Test fun outboundDepartureCannotPrecedePreviousArrivalOnTheSameDay() = runTest {
        val w=TravelWorkflow(plan())
        while(w.graph.row("T2").state!=WorkGraph.State.DONE) {
            val t=w.byId.getValue(w.graph.take("去哪儿")!!.id)
            w.graph.finish(t.id,observation(w,t).fields)
        }
        val t=w.byId.getValue("T3")
        val fields=listOf("苏州站","合肥站","G102","09:00","11:00","￥188")
        val selected=fields.joinToString(" ")
        assertNotNull(w.validate(t,fields,"2026-12-14\n"+selected,selected))
        assertNull(w.endpoints(w.byId.getValue("C3")))
    }

    @Test fun originalChineseRequestKeepsEveryReturnAndBothAppRestrictions() {
        val raw="明天从苏州出发去杭州，去杭州灵隐寺玩，然后在那住一晚，然后从杭州回苏州，然后再从苏州去合肥，然后再从合肥回到苏州，然后再从苏州去扬州，然后再从扬州回到苏州，然后再从苏州到宁波，然后再从宁波再到苏州，每个城市住一晚，然后玩的话，扬州到瘦西湖，宁波到天一阁。请规划大交通、小交通、住宿和用餐，小交通用高德 App，大交通用去哪儿 App，只用 App 规划\n类似复杂任务的执行速度和能力，以及准确度提升"
        assertTrue(TravelWorkflow.matches(raw))
        val actual=ItineraryPlanner.parse(raw,LocalDate.of(2026,12,12))
        assertNotNull(actual)
        actual!!
        assertEquals(plan().legs,actual.legs)
        assertTrue(actual.appOnly)
        assertEquals("去哪儿",actual.intercityApp)
        assertEquals("高德",actual.localApp)
        assertTrue(actual.needsHotel && actual.needsMeals)
        assertEquals(41,TravelWorkflow(actual).tasks.size)
    }

    @Test fun whitespaceCannotJoinDifferentAmountsButMaySeparateCurrencyAndDigits() {
        val w=TravelWorkflow(plan());val task=w.byId.getValue("T1")
        val fields=listOf("苏州站","杭州站","G100","08:00","10:00","￥388")
        val split="苏州站 杭州站 G100 08:00 10:00 ￥38 8"
        assertNotNull(w.validate(task,fields,"2026-12-13\n$split",split))
        val price1388=fields.dropLast(1)+"￥1388"
        val spaced="苏州站 杭州站 G100 08:00 10:00 ￥ 1388"
        assertNull(w.validate(task,price1388,"2026-12-13\n$spaced",spaced))
    }

    @Test fun repeatedServiceAcrossTwoResultsAndNumericTrainMixesAreRejected() {
        val w=TravelWorkflow(plan());val task=w.byId.getValue("T1")
        val fields=listOf("苏州站","杭州站","G100","08:00","10:00","￥138")
        val repeated="苏州站 杭州站 G100 08:00 10:00 ￥388\n苏州站 杭州站 G100 18:00 20:00 ￥138"
        assertNotNull(w.validate(task,fields,"2026-12-13\n$repeated",repeated))
        val numeric="苏州站 杭州站 1461 08:00 10:00 ￥388\n苏州站 杭州站 1462 18:00 20:00 ￥138"
        assertNotNull(w.validate(task,fields.toMutableList().apply { this[2]="1461" },"2026-12-13\n$numeric",numeric))
    }

    @Test fun trailingCityStayCannotBeAssignedToTheFinalReturnHome() {
        val raw="明天从苏州去广州，然后从广州回苏州。住宿安排，广州住两晚。大交通用去哪儿App，小交通用高德App，只用App规划吃饭和住宿"
        val parsed=ItineraryPlanner.parse(raw,LocalDate.of(2026,12,12))!!
        assertEquals(listOf(2,0),parsed.legs.map { it.nights })
        assertEquals(LocalDate.of(2026,12,15),parsed.legs.last().day)
        val home=ItineraryPlanner.parse(raw.replace("广州住两晚","苏州住两晚"),LocalDate.of(2026,12,12))!!
        assertEquals(listOf(0,2),home.legs.map { it.nights })
        val unknown=ItineraryPlanner.parse(raw.replace("广州住两晚","厦门住两晚"),LocalDate.of(2026,12,12))!!
        assertEquals(listOf(0,0),unknown.legs.map { it.nights })
        assertTrue(unknown.clarifications.isNotEmpty())
    }

    @Test fun numericAirlinePrefixesAndWrongDatesInsideACardRemainIsolated() {
        val w=TravelWorkflow(plan());val task=w.byId.getValue("T1")
        val f=listOf("苏州站","杭州站","3U8888","08:00","10:00","￥388")
        val row=f.joinToString(" ")
        assertNull(w.validate(task,f,"2026-12-13\n$row",row))
        val other="苏州站 杭州站 3U8889 12:00 14:00 ￥138"
        val selected=row+"\n"+other
        assertNotNull(w.validate(task,f.dropLast(1)+"￥138","2026-12-13\n$selected",selected))
        val wrongDay="2026-12-14 "+row
        assertNotNull(w.validate(task,f,"目标日期 2026-12-13\n$wrongDay",wrongDay))
    }
}
