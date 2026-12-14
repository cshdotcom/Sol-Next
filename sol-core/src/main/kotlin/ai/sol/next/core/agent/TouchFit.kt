package ai.sol.next.core.agent

import kotlinx.serialization.Serializable
import kotlin.math.*

/** Pixel-space calibration of an observed/input point to its intended target. */
object TouchFit {
    @Serializable data class Sample(val x:Float,val y:Float,val targetX:Float,val targetY:Float)
    @Serializable data class Node(val x:Float,val y:Float,val dx:Float,val dy:Float,val weight:Float=1f)
    @Serializable data class Report(
        val accepted:Boolean,val before:Double,val after:Double,val count:Int,val reason:String,
        val density:Float=1f,val mode:String="identity",val trainingCount:Int=0,val validationCount:Int=0,
        val maxBefore:Double=0.0,val maxAfter:Double=0.0,val candidateError:Double=0.0,
        val discarded:Int=0,val centerX:Float=0f,val centerY:Float=0f,val scale:Float=1f,
        val minX:Float=0f,val maxX:Float=0f,val minY:Float=0f,val maxY:Float=0f,
        val shiftLimit:Float=0f,val xCoefficients:List<Float> = emptyList(),val yCoefficients:List<Float> = emptyList(),
        val bandwidth:Float=1f,val nodes:List<Node> = emptyList(),
    )
    private const val MAX_SAMPLES=512
    private const val MAX_SAMPLE_DP=23f
    private const val MAX_SHIFT_DP=12f
    private const val MAX_TPS_KNOTS=64
    private const val TPS_LAMBDA=0.015
    private data class Basis(val cx:Double,val cy:Double,val scale:Double,val minX:Float,val maxX:Float,val minY:Float,val maxY:Float)
    private data class Model(val x:DoubleArray,val y:DoubleArray,val basis:Basis,val mode:String,val nodes:List<Node> = emptyList(),val bandwidth:Double=1.0)
    private fun median(v:List<Double>):Double {
        val a=v.sorted();if(a.isEmpty())return 0.0
        return if(a.size%2==1)a[a.size/2] else (a[a.size/2-1]+a[a.size/2])/2
    }
    private fun finite(s:Sample)=s.x.isFinite() && s.y.isFinite() && s.targetX.isFinite() && s.targetY.isFinite() &&
        s.x>=0 && s.y>=0 && s.targetX>=0 && s.targetY>=0
    private fun error(s:Sample,p:Pair<Float,Float>)=hypot((p.first-s.targetX).toDouble(),(p.second-s.targetY).toDouble())
    private fun rms(errors:List<Double>)=sqrt(errors.sumOf{it*it}/errors.size.coerceAtLeast(1))
    private fun basis(samples:List<Sample>,density:Float):Basis {
        val minX=samples.minOf{it.x};val maxX=samples.maxOf{it.x};val minY=samples.minOf{it.y};val maxY=samples.maxOf{it.y}
        return Basis((minX.toDouble()+maxX)/2,(minY.toDouble()+maxY)/2,max(maxX-minX,maxY-minY).toDouble().coerceAtLeast(24.0*density),minX,maxX,minY,maxY)
    }
    private fun row(s:Sample,b:Basis)=doubleArrayOf(1.0,(s.x-b.cx)/b.scale,(s.y-b.cy)/b.scale)
    private fun dot(a:DoubleArray,b:DoubleArray)=a.indices.sumOf{a[it]*b[it]}
    private fun solve(matrix:Array<DoubleArray>,rhs:DoubleArray):DoubleArray? {
        val a=Array(3){i->DoubleArray(4){j->if(j<3)matrix[i][j] else rhs[i]}}
        for(i in 0..2) {
            val pivot=(i..2).maxByOrNull{abs(a[it][i])} ?: return null
            if(abs(a[pivot][i])<1e-10)return null
            val swap=a[i];a[i]=a[pivot];a[pivot]=swap
            val divide=a[i][i];for(j in i..3)a[i][j]/=divide
            for(k in 0..2)if(k!=i) {val factor=a[k][i];for(j in i..3)a[k][j]-=factor*a[i][j]}
        }
        return DoubleArray(3){a[it][3]}.takeIf{it.all(Double::isFinite)}
    }
    private fun tpsKernel(r2:Double):Double = if(r2>1e-12) 0.5*r2*ln(r2) else 0.0
    private fun solveLinearPair(matrix:Array<DoubleArray>,rhsX:DoubleArray,rhsY:DoubleArray):Pair<DoubleArray,DoubleArray>? {
        val n=matrix.size
        val a=Array(n){i->DoubleArray(n+2){j->when{j<n->matrix[i][j];j==n->rhsX[i];else->rhsY[i]}}}
        for(i in 0 until n) {
            var pivot=i;var best=abs(a[i][i])
            for(r in i+1 until n){val v=abs(a[r][i]);if(v>best){best=v;pivot=r}}
            if(best<1e-10)return null
            if(pivot!=i){val swap=a[i];a[i]=a[pivot];a[pivot]=swap}
            val div=a[i][i]
            for(j in i until n+2)a[i][j]/=div
            for(k in 0 until n)if(k!=i) {
                val factor=a[k][i]
                if(factor!=0.0)for(j in i until n+2)a[k][j]-=factor*a[i][j]
            }
        }
        val x=DoubleArray(n){a[it][n]};val y=DoubleArray(n){a[it][n+1]}
        return if(x.all(Double::isFinite) && y.all(Double::isFinite)) x to y else null
    }
    private fun trainTps(samples:List<Sample>,b:Basis,weights:DoubleArray,fallbackX:DoubleArray,fallbackY:DoubleArray):Model {
        val inliers=samples.indices.filter{weights[it]>=0.35}.ifEmpty{samples.indices.toList()}
        val chosen=if(inliers.size<=MAX_TPS_KNOTS) inliers else List(MAX_TPS_KNOTS){i->inliers[(i*inliers.size)/MAX_TPS_KNOTS]}
        val m=chosen.size
        if(m<6)return Model(fallbackX,fallbackY,b,"affine")
        val invS=1.0/b.scale
        val ux=DoubleArray(m){(samples[chosen[it]].x-b.cx)*invS}
        val uy=DoubleArray(m){(samples[chosen[it]].y-b.cy)*invS}
        val dim=m+3
        val mat=Array(dim){DoubleArray(dim)}
        val rhsX=DoubleArray(dim);val rhsY=DoubleArray(dim)
        for(i in 0 until m) {
            val s=samples[chosen[i]]
            rhsX[i]=(s.targetX-s.x).toDouble();rhsY[i]=(s.targetY-s.y).toDouble()
            val w=weights[chosen[i]].coerceIn(0.1,1.0)
            mat[i][i]=TPS_LAMBDA/w
            for(j in i+1 until m) {
                val du=ux[i]-ux[j];val dv=uy[i]-uy[j]
                val k=tpsKernel(du*du+dv*dv)
                mat[i][j]=k;mat[j][i]=k
            }
            mat[i][m]=1.0;mat[i][m+1]=ux[i];mat[i][m+2]=uy[i]
            mat[m][i]=1.0;mat[m+1][i]=ux[i];mat[m+2][i]=uy[i]
        }
        mat[m+1][m+1]=1e-6;mat[m+2][m+2]=1e-6
        val solved=solveLinearPair(mat,rhsX,rhsY) ?: return Model(fallbackX,fallbackY,b,"affine")
        val (solX,solY)=solved
        val cx=doubleArrayOf(solX[m],solX[m+1],solX[m+2])
        val cy=doubleArrayOf(solY[m],solY[m+1],solY[m+2])
        val nodes=List(m){i->
            val s=samples[chosen[i]]
            Node(s.x,s.y,solX[i].toFloat(),solY[i].toFloat(),weights[chosen[i]].toFloat())
        }
        return Model(cx,cy,b,"tps",nodes,b.scale)
    }
    private fun train(samples:List<Sample>,density:Float,mode:String):Model {
        val b=basis(samples,density)
        val dx=samples.map{(it.targetX-it.x).toDouble()};val dy=samples.map{(it.targetY-it.y).toDouble()}
        var cx=doubleArrayOf(median(dx),0.0,0.0);var cy=doubleArrayOf(median(dy),0.0,0.0)
        val rows=samples.map{row(it,b)}
        var weights=DoubleArray(samples.size){1.0}
        repeat(6) {
            val residuals=rows.indices.map{hypot(dx[it]-dot(cx,rows[it]),dy[it]-dot(cy,rows[it]))}
            val cutoff=max(.3*density,median(residuals)*1.5)
            weights=DoubleArray(samples.size){i->min(1.0,cutoff/max(residuals[i],1e-9))}
            if(mode=="translation") {
                val sum=weights.sum()
                cx=doubleArrayOf(dx.indices.sumOf{dx[it]*weights[it]}/sum,0.0,0.0)
                cy=doubleArrayOf(dy.indices.sumOf{dy[it]*weights[it]}/sum,0.0,0.0)
            } else {
                val normal=Array(3){DoubleArray(3)};val rx=DoubleArray(3);val ry=DoubleArray(3)
                for(i in rows.indices)for(j in 0..2) {
                    rx[j]+=weights[i]*rows[i][j]*dx[i];ry[j]+=weights[i]*rows[i][j]*dy[i]
                    for(k in 0..2)normal[j][k]+=weights[i]*rows[i][j]*rows[i][k]
                }
                normal[1][1]+=.006*samples.size;normal[2][2]+=.006*samples.size
                cx=solve(normal,rx) ?: cx;cy=solve(normal,ry) ?: cy
                // Bound the derivative so sparse samples cannot warp the touch surface.
                for(j in 1..2){cx[j]=cx[j].coerceIn(-.03*b.scale,.03*b.scale);cy[j]=cy[j].coerceIn(-.03*b.scale,.03*b.scale)}
            }
        }
        if(mode=="tps")return trainTps(samples,b,weights,cx,cy)
        val nodes=if(mode=="local")samples.indices.map{i->Node(samples[i].x,samples[i].y,
            (dx[i]-dot(cx,rows[i])).toFloat(),(dy[i]-dot(cy,rows[i])).toFloat(),weights[i].toFloat())} else emptyList()
        return Model(cx,cy,b,mode,nodes,max(48.0*density,b.scale*.32))
    }
    private fun report(model:Model,density:Float)=Report(true,0.0,0.0,0,"",density=density,mode=model.mode,
        centerX=model.basis.cx.toFloat(),centerY=model.basis.cy.toFloat(),scale=model.basis.scale.toFloat(),
        minX=model.basis.minX,maxX=model.basis.maxX,minY=model.basis.minY,maxY=model.basis.maxY,
        shiftLimit=MAX_SHIFT_DP*density,xCoefficients=model.x.map{it.toFloat()},yCoefficients=model.y.map{it.toFloat()},
        bandwidth=model.bandwidth.toFloat(),nodes=model.nodes)
    private fun crossValidate(samples:List<Sample>,density:Float,mode:String):Double {
        val errors=if(mode=="tps" && samples.size>24) {
            val folds=5
            val out=ArrayList<Double>(samples.size)
            for(fold in 0 until folds) {
                val others=samples.filterIndexed{j,_->j%folds!=fold}
                val r=report(train(others,density,mode),density)
                for(j in samples.indices)if(j%folds==fold) {
                    out+=error(samples[j],correct(r,samples[j].x,samples[j].y))
                }
            }
            out.sorted()
        } else {
            samples.indices.map{i->
                val others=samples.filterIndexed{j,_->i!=j}
                val r=report(train(others,density,mode),density)
                error(samples[i],correct(r,samples[i].x,samples[i].y))
            }.sorted()
        }
        // A few accidental training taps must not pick the regression model.
        return rms(errors.take(max(1,(errors.size*.8).toInt())))
    }

    /** Every fourth original sample is held out, including when other samples are discarded. */
    fun fit(samples:List<Sample>,density:Float):Report {
        if(!density.isFinite() || density<=0f || density>16f)return Report(false,0.0,0.0,0,"像素密度无效")
        if(samples.size>MAX_SAMPLES)return Report(false,0.0,0.0,0,"采样数量超过单次校正范围",density=density)
        val valid=samples.withIndex().filter{finite(it.value) && hypot(it.value.targetX-it.value.x,it.value.targetY-it.value.y)<=MAX_SAMPLE_DP*density}
        val training=valid.filter{(it.index+1)%4!=0}.map{it.value}
        val validation=valid.filter{(it.index+1)%4==0}.map{it.value}
        val rawErrors=validation.map{error(it,it.x to it.y)}
        val before=rms(rawErrors);val maxBefore=rawErrors.maxOrNull() ?: 0.0
        val rejected=Report(false,before,before,valid.size,"采样不足，保持原坐标",density=density,
            trainingCount=training.size,validationCount=validation.size,maxBefore=maxBefore,maxAfter=maxBefore,discarded=samples.size-valid.size)
        if(valid.size<20 || training.size<15 || validation.size<5)return rejected
        val domain=basis(training,density)
        if(domain.maxX-domain.minX<48*density || domain.maxY-domain.minY<48*density)return rejected.copy(reason="采样覆盖范围不足，保持原坐标")
        var mode="translation"
        var score=crossValidate(training,density,mode)
        for(candidate in listOf("affine","local","tps")) {
            val alternative=crossValidate(training,density,candidate)
            if(score-alternative>max(.12*density,score*.12)){mode=candidate;score=alternative}
        }
        val proposal=report(train(training,density,mode),density)
        val signal=median(training.map{val p=correct(proposal,it.x,it.y);hypot((p.first-it.x).toDouble(),(p.second-it.y).toDouble())})
        val noise=median(training.map{error(it,correct(proposal,it.x,it.y))})
        if(signal<max(.25*density,2.5*noise/sqrt(training.size.toDouble())))return rejected.copy(reason="未发现稳定偏移，保持原坐标")
        val errors=validation.map{error(it,correct(proposal,it.x,it.y))}
        val after=rms(errors);val maxAfter=errors.maxOrNull() ?: 0.0
        val accepted=before-after>=max(.2*density,before*.12) && maxAfter<=maxBefore+1e-5
        if(!accepted)return rejected.copy(reason="独立验证未改善或最大误差增大，保持原坐标",candidateError=after)
        return proposal.copy(accepted=true,before=before,after=after,count=valid.size,reason="独立验证通过",
            trainingCount=training.size,validationCount=validation.size,maxBefore=maxBefore,maxAfter=maxAfter,
            candidateError=after,discarded=samples.size-valid.size)
    }

    fun correct(report:Report,x:Float,y:Float):Pair<Float,Float> {
        if(!report.accepted || !x.isFinite() || !y.isFinite() || x<0 || y<0 ||
            report.xCoefficients.size!=3 || report.yCoefficients.size!=3 ||
            !report.density.isFinite() || report.density<=0 || !report.scale.isFinite() || report.scale<=0 ||
            !report.shiftLimit.isFinite() || report.shiftLimit<=0)return x to y
        val nx=(x-report.centerX)/report.scale;val ny=(y-report.centerY)/report.scale
        var dx=report.xCoefficients[0]+report.xCoefficients[1]*nx+report.xCoefficients[2]*ny
        var dy=report.yCoefficients[0]+report.yCoefficients[1]*nx+report.yCoefficients[2]*ny
        if(report.mode=="tps" && report.nodes.isNotEmpty() && report.nodes.size<=MAX_SAMPLES) {
            val invS=1.0/report.scale.toDouble()
            val ux=(x-report.centerX)*invS;val uy=(y-report.centerY)*invS
            var sx=0.0;var sy=0.0
            for(node in report.nodes) {
                val du=ux-(node.x-report.centerX)*invS
                val dv=uy-(node.y-report.centerY)*invS
                val u=tpsKernel(du*du+dv*dv)
                sx+=node.dx*u;sy+=node.dy*u
            }
            dx+=sx.toFloat();dy+=sy.toFloat()
        } else if(report.nodes.isNotEmpty() && report.nodes.size<=MAX_SAMPLES && report.bandwidth.isFinite() && report.bandwidth>0) {
            var wx=0.0;var wy=0.0;var sum=2.0
            val divisor=2.0*report.bandwidth*report.bandwidth
            for(node in report.nodes) {
                val distance=(x-node.x).toDouble().pow(2)+(y-node.y).toDouble().pow(2)
                val weight=exp(-distance/divisor)*node.weight.coerceIn(0f,1f)
                wx+=weight*node.dx;wy+=weight*node.dy;sum+=weight
            }
            dx+=(.6*wx/sum).toFloat();dy+=(.6*wy/sum).toFloat()
        }
        if(!dx.isFinite() || !dy.isFinite())return x to y
        val outside=max(max(report.minX-x,x-report.maxX),max(report.minY-y,y-report.maxY)).coerceAtLeast(0f)
        val margin=max(64f*report.density,report.scale*.5f)
        val taper=(2-outside/margin).coerceIn(0f,1f)
        val distance=hypot(dx,dy)
        val limit=min(report.shiftLimit,MAX_SHIFT_DP*report.density)
        val shrink=if(distance>limit)limit/distance else 1f
        return max(0f,x+dx*shrink*taper) to max(0f,y+dy*shrink*taper)
    }

    /** Use when the selected control bounds are known. An unaccepted fit stays exactly identity. */
    fun correctWithin(report:Report,x:Float,y:Float,left:Float,top:Float,right:Float,bottom:Float):Pair<Float,Float> {
        if(!report.accepted || !listOf(left,top,right,bottom).all{it.isFinite()} ||
            right<=left || bottom<=top || x !in left..right || y !in top..bottom)return x to y
        val result=correct(report,x,y)
        if(result.first==x && result.second==y)return result
        val insetX=min(.5f*report.density,(right-left)*.1f)
        val insetY=min(.5f*report.density,(bottom-top)*.1f)
        return result.first.coerceIn(left+insetX,right-insetX) to result.second.coerceIn(top+insetY,bottom-insetY)
    }
}
