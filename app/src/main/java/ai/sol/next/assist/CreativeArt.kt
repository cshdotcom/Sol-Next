package ai.sol.next.assist

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.*
import kotlin.random.Random

internal data class SketchLine(val points:List<Pair<Float,Float>>,val color:Int,val brush:Float)

internal object CreativeArt {
    fun sketch(lines:List<SketchLine>,style:Int):Bitmap {
        require(lines.isNotEmpty())
        val w=1200;val h=900
        val image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val night=style==1
        paint.shader=LinearGradient(0f,0f,w.toFloat(),h.toFloat(),
            if(night)0xff101632.toInt() else 0xfffff5df.toInt(),
            if(night)0xff211344.toInt() else 0xffe4edf4.toInt(),Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        paint.shader=null
        paint.style=Paint.Style.STROKE;paint.strokeCap=Paint.Cap.ROUND;paint.strokeJoin=Paint.Join.ROUND
        val random=Random(712)
        for(line in lines) {
            if(line.points.isEmpty())continue
            val path=Path()
            var x=line.points.first().first*w;var y=line.points.first().second*h
            path.moveTo(x,y)
            for(i in 1 until line.points.size) {
                val next=line.points[i]
                val nx=next.first*w;val ny=next.second*h
                path.quadTo(x,y,(x+nx)*.5f,(y+ny)*.5f)
                x=nx;y=ny
            }
            path.lineTo(x+.1f,y)
            val color=line.color
            val tone=if(!night)color else Color.rgb(
                (Color.red(color)+70).coerceAtMost(255),
                (Color.green(color)+70).coerceAtMost(255),
                (Color.blue(color)+70).coerceAtMost(255))
            fun ink(width:Float,alpha:Int,blur:Float,shade:Int=tone) {
                paint.color=shade;paint.alpha=alpha;paint.strokeWidth=width
                paint.maskFilter=if(blur>0)BlurMaskFilter(blur,BlurMaskFilter.Blur.NORMAL) else null
                canvas.drawPath(path,paint)
            }
            val b=line.brush
            if(night) {
                ink(b*2.5f,190,22f);ink(b,250,2.5f);ink(b*.28f,230,0f,Color.WHITE)
            } else {
                ink(b*3,65,16f);ink(b*1.6f,110,6f)
                repeat(5) {
                    canvas.save()
                    canvas.translate((random.nextFloat()-.5f)*b,(random.nextFloat()-.5f)*b)
                    ink(b*(.44f+random.nextFloat()*.6f),if(style==2)160 else 84,0f)
                    canvas.restore()
                }
                ink(b*.16f,100,0f)
            }
        }
        if(style==2) {
            val pixels=IntArray(w*h)
            image.getPixels(pixels,0,w,0,0,w,h)
            image.setPixels(CreativePixels.oil(pixels,w,h),0,w,0,0,w,h)
        }
        return image
    }

    /** Procedural landscape. Keywords choose the palette and the exact prompt seeds the composition. */
    fun wallpaper(prompt:String,aspect:Float):Bitmap {
        require(prompt.isNotBlank())
        val h=1920;val w=(h*aspect.coerceIn(.4f,1f)).roundToInt()
        val random=Random(prompt.hashCode())
        val palette=when {
            Regex("海|湖|蓝|ocean|water|blue|озер|мор|син",RegexOption.IGNORE_CASE).containsMatchIn(prompt)->
                intArrayOf(0xff082f58.toInt(),0xff66a9c8.toInt(),0xffdceaca.toInt(),0xff0e3756.toInt())
            Regex("夕|日落|橙|粉|sunset|pink|закат|розов",RegexOption.IGNORE_CASE).containsMatchIn(prompt)->
                intArrayOf(0xff432955.toInt(),0xffd47785.toInt(),0xffffd197.toInt(),0xff241f45.toInt())
            Regex("林|绿|forest|green|лес|зел",RegexOption.IGNORE_CASE).containsMatchIn(prompt)->
                intArrayOf(0xff143e43.toInt(),0xff7aa89d.toInt(),0xfff8ddaf.toInt(),0xff102a34.toInt())
            else->intArrayOf(0xff08152f.toInt(),0xff41549b.toInt(),0xfff2b59a.toInt(),0xff0f142d.toInt())
        }
        val image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        val p=Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader=LinearGradient(0f,0f,0f,h*.80f,palette,floatArrayOf(0f,.49f,.8f,1f),Shader.TileMode.CLAMP)
        canvas.drawPaint(p);p.shader=null
        repeat(145) {
            p.color=Color.WHITE;p.alpha=random.nextInt(60,205)
            canvas.drawCircle(random.nextFloat()*w,random.nextFloat()*h*.45f,random.nextFloat()*1.6f+.75f,p)
        }
        val cx=(.25f+random.nextFloat()*.5f)*w
        val cy=(.33f+random.nextFloat()*.17f)*h
        val r=w*(.075f+random.nextFloat()*.065f)
        p.alpha=255
        p.shader=RadialGradient(cx,cy,r*3.7f,0x85ffeeae.toInt(),0x00ffefbf,Shader.TileMode.CLAMP)
        canvas.drawCircle(cx,cy,r*3.7f,p);p.shader=null
        p.color=0xffffebc6.toInt();canvas.drawCircle(cx,cy,r,p)
        for(layer in 0..7) {
            val base=(.55f+layer*.057f)*h
            val shift=random.nextDouble()*6.28
            val hills=Path().apply {
                moveTo(0f,h.toFloat())
                for(x in 0..w step 3) {
                    val u=x.toDouble()/w
                    val altitude=sin(5*u+shift)*.047+cos(11*u+layer)*.022+sin(20*u+shift)*.013+
                        sin(59*u+shift)*.004+random.nextDouble()*.002
                    lineTo(x.toFloat(),base+(altitude*h).toFloat())
                }
                lineTo(w.toFloat(),h.toFloat());close()
            }
            val top=androidx.core.graphics.ColorUtils.blendARGB(palette[2],palette[3],.38f+layer*.081f)
            p.shader=LinearGradient(0f,base-h*.09f,0f,base+h*.17f,top,palette[3],Shader.TileMode.CLAMP)
            canvas.drawPath(hills,p)
        }
        return image
    }
}
