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

    @Test fun pendingTapIsNotReissuedByAnotherWorkerOnRetry() {
        val original = TravelWorkflow(plan())
        val id = original.tasks.first().id
        original.graph.block(id, "上次点击尚未核验，未重复操作")
        val retry = original.retryPending().retryPending()
        assertEquals(WorkGraph.State.BLOCKED, retry.graph.row(id).state)
        assertTrue(retry.graph.row(id).reason.contains("未自动补点"))
    }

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
        val selected=fields.joinToString(" ")+when(t.kind) {
            TravelWorkflow.Kind.ROUTE, TravelWorkflow.Kind.CHANGE -> "分钟"
            TravelWorkflow.Kind.EAT -> " " + t.title.substringAfterLast(' ')
            else -> ""
        }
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

    private fun spoken() = TravelWorkflow(requireNotNull(ItineraryPlanner.parse(spokenRoundTrips, firstDay.minusDays(1))))

    private fun acceptFixture(flow:TravelWorkflow,id:String) {
        val task=flow.byId.getValue(id)
        val fixture=observation(flow,task)
        assertNull(id,flow.validate(task,fixture.fields,fixture.screen,fixture.selected))
        flow.graph.finish(id,fixture.fields)
    }

    @Test fun oneAndTwoScreensRunTheSameChecklistOnceWithRealDependencies() = runTest {
        for (workers in 1..2) {
            val w=spoken()
            assertEquals(41,w.tasks.size)
            assertEquals(12,w.tasks.count { it.lane=="去哪儿" })
            assertEquals(29,w.tasks.count { it.lane=="高德" })
            assertEquals(listOf("H3"),w.byId.getValue("F3-0午餐").deps)
            assertEquals(listOf("T2"),w.byId.getValue("T3").deps)
            assertEquals(listOf("T2","T3"),w.byId.getValue("C3").deps)
            val completed=mutableSetOf<String>()
            val groups = if (workers==1) listOf(w.lanes.toSet()) else w.lanes.map { setOf(it) }
            groups.map { lanes -> async {
                var last:String?=null
                while (true) {
                    val item=w.graph.takeReady(lanes,last) ?: break
                    assertNull(w.graph.claimReady(lanes))
                    assertTrue(completed.containsAll(item.requires))
                    yield()
                    acceptFixture(w,item.id)
                    assertTrue(completed.add(item.id))
                    last=item.lane
                }
            } }.awaitAll()
            assertEquals(w.byId.keys,completed)
            assertEquals("无锡旅店" to "太湖",w.endpoints(w.byId.getValue("P5")))
            assertEquals("南京旅店" to "南京站",w.endpoints(w.byId.getValue("B7")))
            assertTrue("上海旅店" in w.instructions(w.byId.getValue("F3-0午餐")))
            assertTrue("8 段 · 4 晚" in w.report())
        }
    }

    @Test fun partialDateOnTheCardAndTruncatedStationNamesCannotPass() {
        val w=spoken()
        val t=w.byId.getValue("T1")
        val f=listOf("南通西站","北京南站","G999","08:00","10:00","￥333.50")
        val row=f.joinToString(" ")
        assertNull(w.validate(t,f,"12月13日\n$row",row))
        for (wrong in listOf("12月14日","12-14","2025/12/13")) {
            assertNotNull(w.validate(t,f,"目标 12月13日\n$wrong $row","$wrong $row"))
        }
        for (short in listOf("南通","南通西")) {
            assertNotNull(w.validate(t,listOf(short)+f.drop(1),"12月13日\n$row",row))
        }
    }

    @Test fun routeRequiresRightCityDirectionAndExactUnambiguousDuration() {
        val w=spoken()
        val lane=setOf(w.plan.intercityApp)
        while(w.graph.row("T6").state!=WorkGraph.State.DONE) {
            val node=requireNotNull(w.graph.claimReady(lane))
            if (node.id=="H5") w.graph.finish(node.id,listOf("湖畔旅店","￥300"))
            else acceptFixture(w,node.id)
        }
        val t=w.byId.getValue("P5")
        assertTrue("无锡" in w.instructions(t))
        assertTrue("2026-12-15" in w.instructions(t))
        assertTrue("2026-12-16" in w.instructions(w.byId.getValue("B5")))
        fun check(field:String,shown:String,where:String="无锡 湖畔旅店 到 太湖"):String? {
            val row="公交8路 $shown"
            return w.validate(t,listOf("公交8路",field),"$where\n$row",row)
        }
        assertNull(check("1小时20分钟","1小时20分钟"))
        assertNull(check("80分钟","80分钟"))
        assertNull(check("80分钟","80分钟 12.5公里"))
        assertNotNull(check("20","1小时20分钟"))
        assertNotNull(check("80","1小时20分钟"))
        assertNotNull(check("20分钟","80分钟 步行20分钟"))
        assertNotNull(check("80分钟","80分钟","苏州 湖畔旅店 到 太湖"))
        assertNotNull(check("80分钟","80分钟","无锡 太湖 到 湖畔旅店"))
        assertNotNull(check("80分钟","80分钟","无锡 12月16日 湖畔旅店 到 太湖"))
    }

    @Test fun restaurantCardNeedsTheRequestedMealOrRelevantHours() {
        val w=spoken()
        fun check(meal:String,hours:String):String? {
            val t=w.byId.getValue(meal)
            val row="测试面馆 ￥30 $hours"
            return w.validate(t,listOf("测试面馆","￥30"),"北京 天安门\n$row",row)
        }
        assertNotNull(check("F1-0午餐",""))
        assertNotNull(check("F1-0晚餐","早餐 06:00-10:00"))
        assertNull(check("F1-0午餐","11:00-14:00"))
        assertNull(check("F1-0晚餐","17:00-01:00"))
        assertNull(check("F1-1早餐","早餐"))
    }

    @Test fun aShortConnectionCannotPassTheTicketStepAndGetReused() {
        val w=spoken()
        while(w.graph.row("T2").state!=WorkGraph.State.DONE) {
            val node=requireNotNull(w.graph.claimReady(setOf("去哪儿")))
            acceptFixture(w,node.id)
        }
        val ticket=w.byId.getValue("T3")
        fun next(time:String):String? {
            val fields=listOf("南通站","上海站","G888",time,"13:00","￥250")
            val row=fields.joinToString(" ")
            return w.validate(ticket,fields,"2026-12-14\n$row",row)
        }
        assertNotNull(next("10:10"))
        assertNotNull(next("10:59"))
        assertNull(next("11:00"))
    }

    @Test fun retryKeepsFreshSourcesButReplansADepartureWhenTheActualConnectionFails() {
        for (impossible in listOf(true,false)) {
            val original=spoken()
            while(true) {
                val item=original.graph.claimReady(original.lanes.toSet()) ?: break
                if (item.id=="C3") original.graph.block(item.id,if(impossible)"中转时间不足，需另选车次" else "应用访问受限")
                else acceptFixture(original,item.id)
            }
            val observed=original.graph.snapshot().values.maxOf { it.observedAtMs }
            val retry=original.retryPending(observed+10_000)
            val again=if(impossible) setOf("C3","T3","A3") else setOf("C3")
            assertEquals(again,retry.byId.keys-retry.reused)
            assertEquals(spokenRoundTrips,retry.plan.sourceRequest)
            assertEquals("去哪儿",retry.byId.getValue("T2").lane)
            for (id in retry.reused) assertEquals(original.graph.row(id),retry.graph.row(id))
            assertEquals(WorkGraph.State.BLOCKED,original.graph.row("C3").state)
            assertTrue(retry.retryPending(observed+300_001).reused.isEmpty())
            val executed=mutableSetOf<String>()
            while(true) {
                val item=retry.graph.claimReady(retry.lanes.toSet()) ?: break
                assertTrue(executed.add(item.id))
                if (item.id == "T3") {
                    val task=retry.byId.getValue(item.id)
                    val prior=observation(retry,task)
                    assertNotNull(retry.validate(task,prior.fields,prior.screen,prior.selected))
                    assertTrue("无法衔接" in retry.instructions(task))
                    val later=listOf("南通站","上海站","G888","15:00","16:00","￥288")
                    val row=later.joinToString(" ")
                    assertNull(retry.validate(task,later,"2026-12-14\n$row",row))
                    retry.graph.finish(item.id,later)
                } else acceptFixture(retry,item.id)
            }
            assertEquals(again,executed)
        }
    }
}
