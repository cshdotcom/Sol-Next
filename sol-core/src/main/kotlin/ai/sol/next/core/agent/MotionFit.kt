package ai.sol.next.core.agent

import kotlinx.serialization.Serializable
import kotlin.math.*

/** Calibration candidates require a separate real A/B replay before being enabled on a device. */
object MotionFit {
    @Serializable data class Point(val id:Int,val atMs:Long,val x:Float,val y:Float,val action:String="MOVE",val receivedAtMs:Long?=null)
    @Serializable data class Trial(val expected:List<Point>,val received:List<Point>,val displayId:Int=0)
    @Serializable data class Report(
        val accepted:Boolean=false,val before:Double=0.0,val after:Double=0.0,
        val maxBefore:Double=0.0,val maxAfter:Double=0.0,val count:Int=0,
        val trainingCount:Int=0,val validationCount:Int=0,val latencyMs:Double=0.0,val jitterMs:Double=0.0,
        val driftPx:Double=0.0,val scaleX:Double=1.0,val scaleY:Double=1.0,
        val missingPointers:Int=0,val durationViolations:Int=0,val orderViolations:Int=0,
        val reason:String="未取得校正证据",val density:Float=1f,val spatial:TouchFit.Report?=null,
        val expectedEvents:Int=0,val receivedEvents:Int=0,val sampleCount:Int=0,val eventLagMs:Double=0.0,
    )
    @Serializable data class Comparison(
        val accepted:Boolean,val before:Double,val after:Double,val maxBefore:Double,val maxAfter:Double,
        val reason:String,val baselineLatencyMs:Double=0.0,val candidateLatencyMs:Double=0.0,
    )
    private data class Key(val id:Int,val ordinal:Int)
    private data class Stroke(val key:Key,val points:List<Point>,val terminalIndex:Int) {
        val start get()=points.first()
        val end get()=points.last()
        val duration get()=end.atMs-start.atMs
        fun at(time:Long):Pair<Float,Float> {
            if(time<=start.atMs)return start.x to start.y
            if(time>=end.atMs)return end.x to end.y
            var lo=0;var hi=points.lastIndex
            while(lo+1<hi){val mid=(lo+hi)/2;if(points[mid].atMs<=time)lo=mid else hi=mid}
            val a=points[lo];val b=points[hi]
            if(a.atMs==b.atMs)return b.x to b.y
            val u=(time-a.atMs).toDouble()/(b.atMs-a.atMs)
            return (a.x+(b.x-a.x)*u).toFloat() to (a.y+(b.y-a.y)*u).toFloat()
        }
    }
    private data class Parsed(val strokes:List<Stroke>,val issues:Int)
    private data class Observed(
        val pairs:List<TouchFit.Sample>,val anchors:List<TouchFit.Sample>,val latency:List<Double>,val lag:List<Double>,val drift:List<Double>,
        val missing:Int,val timing:Int,val order:Int,val durations:List<Pair<Long,Long>>,
    ) {val valid get()=missing==0 && timing==0 && order==0}
    private fun valid(p:Point)=p.id in 0..31 && p.atMs>=0 && p.x.isFinite() && p.y.isFinite() &&
        p.x in 0f..65535f && p.y in 0f..65535f && (p.receivedAtMs==null || p.receivedAtMs>=p.atMs-1)
    private fun parse(points:List<Point>):Parsed {
        if(points.isEmpty() || points.size>20000)return Parsed(emptyList(),1)
        val active=linkedMapOf<Int,MutableList<Point>>();val ordinals=mutableMapOf<Int,Int>();val strokes=mutableListOf<Stroke>()
        var issues=0
        points.forEachIndexed {index,p->
            if(!valid(p)){issues++;return@forEachIndexed}
            val track=active[p.id]
            when(p.action) {
                "DOWN"->{if(track!=null || active.size>=5)issues++ else active[p.id]=mutableListOf(p)}
                "MOVE","UP","CANCEL"->{
                    if(track==null || p.atMs<track.last().atMs)issues++ else {
                        track+=p
                        if(p.action!="MOVE") {
                            val ordinal=ordinals[p.id] ?: 0
                            strokes+=Stroke(Key(p.id,ordinal),track.toList(),index)
                            ordinals[p.id]=ordinal+1;active.remove(p.id)
                        }
                    }
                }
                else->issues++
            }
        }
        return Parsed(strokes,issues+active.size)
    }
    private fun median(values:List<Double>):Double {
        if(values.isEmpty())return 0.0
        val v=values.sorted();return if(v.size%2==1)v[v.size/2] else (v[v.size/2-1]+v[v.size/2])/2
    }
    private fun distance(x:Float,y:Float,a:Float,b:Float)=hypot(x.toDouble()-a,y.toDouble()-b)
    private fun analyse(trial:Trial,density:Float):Observed {
        val planned=parse(trial.expected);val seen=parse(trial.received)
        val actual=seen.strokes.associateBy{it.key};val expected=planned.strokes.associateBy{it.key}
        var missing=planned.issues+seen.issues+(expected.keys-actual.keys).size+(actual.keys-expected.keys).size
        var timing=0;var order=0
        val pairs=mutableListOf<TouchFit.Sample>();val anchors=mutableListOf<TouchFit.Sample>()
        val delays=mutableListOf<Double>();val lag=mutableListOf<Double>();val drift=mutableListOf<Double>()
        val durations=mutableListOf<Pair<Long,Long>>()
        for(plan in planned.strokes) {
            val observed=actual[plan.key] ?: continue
            if(plan.end.action!=observed.end.action){missing++;continue}
            val delta=observed.start.atMs-plan.start.atMs
            lag+=delta.toDouble()
            delays+=((observed.start.receivedAtMs ?: observed.start.atMs)-plan.start.atMs).toDouble()
            durations+=plan.duration to observed.duration
            if(delta < -1 || observed.duration+1<plan.duration)timing++
            val moveRequired=plan.points.zipWithNext().any{(a,b)->distance(a.x,a.y,b.x,b.y)>.5*density}
            if(moveRequired && observed.points.none{it.action=="MOVE"})missing++
            for(p in observed.points) {
                val target=when(p.action) {
                    "DOWN"->plan.start.x to plan.start.y
                    "UP","CANCEL"->plan.end.x to plan.end.y
                    else->plan.at((p.atMs-delta).coerceAtLeast(0))
                }
                val sample=TouchFit.Sample(p.x,p.y,target.first,target.second)
                pairs+=sample
                if(p.action!="MOVE")anchors+=sample
            }
            val first=anchors[anchors.size-2];val last=anchors.last()
            drift+=hypot((last.x-last.targetX-first.x+first.targetX).toDouble(),
                (last.y-last.targetY-first.y+first.targetY).toDouble())
            // A stationary section is a requested hold. It cannot become early motion while
            // keeping the same final UP timestamp. Only real observed points are inspected.
            var start:Int?=null
            for(i in 1..plan.points.size) {
                val flat=i<plan.points.size && plan.points[i].x==plan.points[i-1].x && plan.points[i].y==plan.points[i-1].y
                if(flat && start==null)start=i-1
                if(!flat && start!=null) {
                    val a=plan.points[start];val b=plan.points[i-1]
                    if(b.atMs-a.atMs>=16) {
                        val from=a.atMs+delta;val until=b.atMs+delta
                        val initial=observed.at(from)
                        if(observed.points.any{it.atMs in from until (until-1) &&
                            distance(it.x,it.y,initial.first,initial.second)>max(1.0,.5*density)})timing++
                    }
                    start=null
                }
            }
        }
        // Equal-time releases may arrive in any pointer-index order. Later groups must
        // follow all earlier groups; sorting avoids quadratic work for repeated tap contacts.
        var lastTerminal=-1
        for(group in planned.strokes.groupBy{it.end.atMs}.toSortedMap().values) {
            val indices=group.mapNotNull{actual[it.key]?.terminalIndex}
            order+=indices.count{it<lastTerminal}
            lastTerminal=max(lastTerminal,indices.maxOrNull() ?: lastTerminal)
        }

        return Observed(pairs,anchors,delays,lag,drift,missing,timing,order,durations)
    }
    private fun score(trials:List<Observed>,fit:TouchFit.Report?=null):Pair<Double,Double> {
        if(trials.isEmpty() || trials.any{it.pairs.isEmpty()})return 0.0 to 0.0
        var maximum=0.0
        val mean=trials.sumOf { trial->
            trial.pairs.sumOf {p->
                val q=if(fit==null)p.x to p.y else TouchFit.correct(fit,p.x,p.y)
                val e=distance(q.first,q.second,p.targetX,p.targetY)
                maximum=max(maximum,e);e*e
            }/trial.pairs.size
        }/trials.size
        return sqrt(mean) to maximum
    }
    private fun solve(a:Array<DoubleArray>,b:DoubleArray):DoubleArray? {
        val rows=Array(3){i->DoubleArray(4){j->if(j==3)b[i] else a[i][j]}}
        for(i in 0..2) {
            val pivot=(i..2).maxByOrNull{abs(rows[it][i])} ?: return null
            if(abs(rows[pivot][i])<1e-9)return null
            val temp=rows[i];rows[i]=rows[pivot];rows[pivot]=temp
            val factor=rows[i][i];for(j in i..3)rows[i][j]/=factor
            for(k in 0..2)if(k!=i){val q=rows[k][i];for(j in i..3)rows[k][j]-=q*rows[i][j]}
        }
        return DoubleArray(3){rows[it][3]}.takeIf{it.all(Double::isFinite)}
    }
    private fun spatial(groups:List<Observed>,density:Float,affine:Boolean):TouchFit.Report? {
        val points=groups.flatMap{it.anchors}
        if(points.size<8)return null
        val minX=points.minOf{it.x};val maxX=points.maxOf{it.x};val minY=points.minOf{it.y};val maxY=points.maxOf{it.y}
        if(maxX-minX<24*density || maxY-minY<24*density)return null
        val cx=(minX.toDouble()+maxX)/2;val cy=(minY.toDouble()+maxY)/2
        val scale=max(maxX-minX,maxY-minY).toDouble().coerceAtLeast(24.0*density)
        val rows=points.map{doubleArrayOf(1.0,(it.x-cx)/scale,(it.y-cy)/scale)}
        val dx=points.map{(it.targetX-it.x).toDouble()};val dy=points.map{(it.targetY-it.y).toDouble()}
        var bx=doubleArrayOf(median(groups.map{g->median(g.anchors.map{(it.targetX-it.x).toDouble()})}),0.0,0.0)
        var by=doubleArrayOf(median(groups.map{g->median(g.anchors.map{(it.targetY-it.y).toDouble()})}),0.0,0.0)
        fun dot(a:DoubleArray,b:DoubleArray)=a.indices.sumOf{a[it]*b[it]}
        // Give each trial equal initial weight even if one contains five pointers.
        val base=groups.flatMap{g->List(g.anchors.size){1.0/g.anchors.size}}
        repeat(7) {
            val errors=points.indices.map{hypot(dx[it]-dot(bx,rows[it]),dy[it]-dot(by,rows[it]))}
            var cursor=0
            val groupErrors=groups.map {g->median(errors.subList(cursor,cursor+g.anchors.size)).also {cursor+=g.anchors.size}}
            val cutoff=max(.3*density,median(groupErrors)*1.5)
            val weights=DoubleArray(points.size){i->base[i]*min(1.0,cutoff/max(errors[i],1e-9))}
            if(!affine) {
                val sum=weights.sum()
                bx=doubleArrayOf(dx.indices.sumOf{dx[it]*weights[it]}/sum,0.0,0.0)
                by=doubleArrayOf(dy.indices.sumOf{dy[it]*weights[it]}/sum,0.0,0.0)
            } else {
                val normal=Array(3){DoubleArray(3)};val x=DoubleArray(3);val y=DoubleArray(3)
                for(i in rows.indices)for(j in 0..2) {
                    x[j]+=weights[i]*rows[i][j]*dx[i];y[j]+=weights[i]*rows[i][j]*dy[i]
                    for(k in 0..2)normal[j][k]+=weights[i]*rows[i][j]*rows[i][k]
                }
                normal[1][1]+=.003*groups.size;normal[2][2]+=.003*groups.size
                bx=solve(normal,x) ?: bx;by=solve(normal,y) ?: by
                for(j in 1..2){bx[j]=bx[j].coerceIn(-.03*scale,.03*scale);by[j]=by[j].coerceIn(-.03*scale,.03*scale)}
            }
        }
        return TouchFit.Report(true,0.0,0.0,points.size,"动态轨迹空间候选",density=density,mode=if(affine)"motion-affine" else "motion-translation",
            centerX=cx.toFloat(),centerY=cy.toFloat(),scale=scale.toFloat(),minX=minX,maxX=maxX,minY=minY,maxY=maxY,
            shiftLimit=12*density,xCoefficients=bx.map{it.toFloat()},yCoefficients=by.map{it.toFloat()})
    }
    private fun cv(groups:List<Observed>,density:Float,affine:Boolean):Double {
        val scores=groups.indices.map {i->
            val fit=spatial(groups.filterIndexed{j,_->j!=i},density,affine) ?: return Double.POSITIVE_INFINITY
            score(listOf(groups[i]),fit).first
        }.sorted()
        return scores.take(max(1,(scores.size*.8).toInt())).average()
    }
    fun fit(trials:List<Trial>,density:Float):Report {
        if(!density.isFinite() || density<=0 || density>16)return Report(reason="像素密度无效")
        if(trials.size>128)return Report(reason="校正轨迹数量超过单次范围",density=density)
        if(trials.map{it.displayId}.distinct().size>1)return Report(reason="不同显示的轨迹不能混合拟合",density=density)
        val observed=trials.map{analyse(it,density)}
        val training=observed.filterIndexed{i,_->(i+1)%4!=0};val validation=observed.filterIndexed{i,_->(i+1)%4==0}
        val initial=score(validation)
        val latencies=observed.flatMap{it.latency};val latency=median(latencies)
        val base=Report(before=initial.first,after=initial.first,maxBefore=initial.second,maxAfter=initial.second,count=trials.size,
            trainingCount=training.size,validationCount=validation.size,latencyMs=latency,
            jitterMs=1.4826*median(latencies.map{abs(it-latency)}),driftPx=median(observed.flatMap{it.drift}),
            missingPointers=observed.sumOf{it.missing},durationViolations=observed.sumOf{it.timing},orderViolations=observed.sumOf{it.order},
            density=density,expectedEvents=trials.sumOf{it.expected.size},receivedEvents=trials.sumOf{it.received.size},
            sampleCount=observed.sumOf{it.pairs.size},eventLagMs=median(observed.flatMap{it.lag}))
        if(observed.any{!it.valid})return base.copy(reason="轨迹存在掉指、提前抬起、保持阶段移动或抬起顺序变化")
        if(trials.size<8 || training.flatMap{it.anchors}.size<12 || validation.size<2)return base.copy(reason="至少需要8条完整轨迹与12个训练锚点")
        if(observed.any{o->o.anchors.any{distance(it.x,it.y,it.targetX,it.targetY)>23*density}})
            return base.copy(reason="锚点偏差超过23dp，先核对屏幕与坐标")
        val simple=cv(training,density,false);val richer=cv(training,density,true)
        val useAffine=simple-richer>max(.15*density,simple*.15)
        val proposed=spatial(training,density,useAffine) ?: return base.copy(reason="采样没有覆盖足够的二维位置")
        val result=score(validation,proposed)
        if(initial.first-result.first<max(.2*density,initial.first*.12) || result.second>initial.second+1e-5)
            return base.copy(reason="整条独立留出轨迹未改善，保持原动作")
        return base.copy(accepted=true,after=result.first,maxAfter=result.second,spatial=proposed,
            scaleX=1+proposed.xCoefficients[1]/proposed.scale.toDouble(),scaleY=1+proposed.yCoefficients[2]/proposed.scale.toDouble(),
            reason="候选通过独立轨迹验证，启用前还需真实A/B重放")
    }
    fun correct(report:Report,x:Float,y:Float):Pair<Float,Float> =
        if(report.accepted && report.spatial!=null)TouchFit.correct(report.spatial,x,y) else x to y
    /** IDs, event kinds and every requested timestamp are copied without any timing adjustment. */
    fun apply(report:Report,expected:List<Point>):List<Point> = if(!report.accepted)expected else expected.map {p->
        val (x,y)=correct(report,p.x,p.y);p.copy(x=x,y=y)
    }
    fun compare(baseline:List<Trial>,candidate:List<Trial>,density:Float):Boolean=comparison(baseline,candidate,density).accepted
    fun comparison(baseline:List<Trial>,candidate:List<Trial>,density:Float):Comparison {
        fun invalid(reason:String)=Comparison(false,0.0,0.0,0.0,0.0,reason)
        if(!density.isFinite() || density<=0 || baseline.size<2 || baseline.size!=candidate.size || baseline.size>128)
            return invalid("需要同组至少两条真实A/B轨迹")
        if(baseline.indices.any{baseline[it].expected!=candidate[it].expected || baseline[it].displayId!=candidate[it].displayId})
            return invalid("A/B的原始目标、时刻或显示不一致")
        val a=baseline.map{analyse(it,density)};val b=candidate.map{analyse(it,density)}
        if(a.any{!it.valid} || b.any{!it.valid})return invalid("有指针、保持时长或抬起顺序未核验")
        val before=score(a);val after=score(b)
        val al=median(a.flatMap{it.latency});val bl=median(b.flatMap{it.latency})
        val result=Comparison(false,before.first,after.first,before.second,after.second,"A/B未取得足够改善",al,bl)
        if(baseline.indices.any{i->a[i].durations.zip(b[i].durations).any{(old,new)->
            abs(new.second-new.first)>abs(old.second-old.first)+max(2.0,new.first*.02)
        }})return result.copy(reason="实收轨迹时长比基线更偏离请求")
        val jitter=median(a.flatMap{it.latency}.map{abs(it-al)})
        if(bl>al+max(2.0,2*jitter))return result.copy(reason="实际接收延迟增加，保留原动作")
        val improved=before.first-after.first>=max(.2*density,before.first*.12) && after.second<=before.second+1e-5
        return result.copy(accepted=improved,reason=if(improved)"真实A/B验证通过" else result.reason)
    }
}
