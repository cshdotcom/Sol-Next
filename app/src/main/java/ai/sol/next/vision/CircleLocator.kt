/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.vision

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.SolI18n
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.*
import kotlin.math.*

data class CircleCandidate(val bounds:Rect,val evidence:String,val suggested:Boolean)

/** Local only. All classifier calls use the shared native slot. No image or OCR text leaves the device. */
object CircleLocator {
    private suspend fun <T> bounded(ms:Long, action:suspend ()->T):T? = try {
        withTimeoutOrNull(ms) { action() }
    } catch (cancel:CancellationException) { throw cancel }
      catch (_:Exception) { null }
      catch (_:LinkageError) { null }
      catch (_:OutOfMemoryError) { null }

    private fun scaled(src:Bitmap,limit:Int):Bitmap? {
        val factor=min(1.0,limit.toDouble()/max(src.width,src.height))
        val w=(src.width*factor).roundToInt().coerceAtLeast(1)
        val h=(src.height*factor).roundToInt().coerceAtLeast(1)
        val small=Bitmap.createScaledBitmap(src,w,h,true)
        if(small.config==Bitmap.Config.ARGB_8888)return small
        return try { small.copy(Bitmap.Config.ARGB_8888,false) }
               finally { if(small!==src)small.recycle() }
    }

    suspend fun locate(context:Context,bitmap:Bitmap,query:String):List<CircleCandidate> = withContext(Dispatchers.Default) {
        if(bitmap.isRecycled || bitmap.width<8 || bitmap.height<8 || query.isBlank()) return@withContext emptyList()
        val width=bitmap.width
        val height=bitmap.height
        val request=CircleQuery.parse(query)
        val app=context.applicationContext as? SolNextApp
        val lang=SolI18n.resolveForContext(context,app?.settings?.appLanguage?.value).code.substringBefore('-')
        val input=try {scaled(bitmap,1100)} catch (_:Exception){null} catch(_:OutOfMemoryError){null}
            ?: return@withContext emptyList()
        try {
            coroutineScope {
            val raster=async {
                val small=scaled(input,448) ?: return@async null
                try {
                    val pixels=IntArray(small.width*small.height)
                    small.getPixels(pixels,0,small.width,0,0,small.width,small.height)
                    CircleRaster(small.width,small.height,pixels).also { r ->
                        if(!request.target.literal && request.target.category!="text")r.regions(request.target.color)
                        request.anchor?.let { anchor->if(!anchor.literal && anchor.category!="text")r.regions(anchor.color) }
                    }
                } finally {if(small!==input)small.recycle()}
            }
            val needsOcr=request.target.literal || request.target.words.isNotBlank() || request.target.category=="text" ||
                request.anchor?.words?.isNotBlank()==true
            val text=async {
                if(needsOcr) bounded(1250) {SolVisionEngine.analyzeOcrBoxes(input,maxSide=1100).first}.orEmpty()
                else emptyList()
            }
            val subjects=if(request.target.literal)null else bounded(1350) {
                SolOnDeviceVisionCortex.analyzeForSubjectCrop(input,1050)
            }
            val image=raster.await() ?: return@coroutineScope emptyList<CircleCandidate>()
            val w=image.width;val h=image.height
            fun norm(l:Int,t:Int,r:Int,b:Int)=CircleBox(l,t,r,b).project(999,999,w,h)
            val detected=buildList {
                subjects?.objects?.forEach { ob ->
                    val label=ob.category.takeUnless { it=="前景主体" }.orEmpty()
                    add(CircleObservation(norm(ob.left,ob.top,ob.right,ob.bottom),
                        CircleSource.OBJECT,label,if(label.isBlank())0 else ob.confidencePct))
                }
                subjects?.faces?.forEach { face ->
                    val b=face.headBox
                    if(b.size==4)add(CircleObservation(norm(b[0],b[1],b[2],b[3]),CircleSource.FACE,"person"))
                }
                text.await().forEach { box ->
                    add(CircleObservation(norm(box.leftNorm,box.topNorm,box.rightNorm,box.bottomNorm),CircleSource.TEXT,box.text))
                }
            }
            val initial=CircleMatcher.locate(image,request,detected)
            val crops=linkedMapOf<CircleBox,List<Pair<String,Int>>>()
            if(!request.target.literal && !request.target.generic) bounded(1450) {
                for(hit in initial.filter { it.source!=CircleSource.TEXT && !it.strong }.take(4)) {
                    currentCoroutineContext().ensureActive()
                    val b=hit.box.project(w,h,input.width,input.height)
                    if(min(b.w,b.h)<16)continue
                    val crop=Bitmap.createBitmap(input,b.left,b.top,b.w,b.h)
                    try {
                        val tags=bounded(530) { SolOnDeviceVisionCortex.candidateTags(crop,430) }
                        if(!tags.isNullOrEmpty()) crops[hit.box]=tags.map { it.labelEn to it.confidencePct }
                    } finally { if(crop!==input)crop.recycle() }
                }
            }
            val final=if(crops.isEmpty())initial else CircleMatcher.locate(image,request,detected,crops)
            final.mapNotNull { hit ->
                val b=hit.box.project(w,h,width,height)
                if(b.w<=0 || b.h<=0) null else CircleCandidate(Rect(b.left,b.top,b.right,b.bottom),evidence(hit,lang),hit.suggested)
            }
            }
        } finally { if(input!==bitmap && !input.isRecycled)input.recycle() }
    }

    private fun evidence(hit:CircleMatch,lang:String):String {
        fun label(zh:String,en:String,ru:String)=when(lang){"zh"->zh;"ru"->ru;else->en}
        return buildList {
            add(when(hit.source) {
                CircleSource.OBJECT->label("本机物体检测","Detected object","Объект на устройстве")
                CircleSource.FACE->label("人脸区域","Face region","Область лица")
                CircleSource.REGION->label("相连色块","Connected color region","Связная область цвета")
                CircleSource.FOREGROUND->label("前景轮廓","Foreground contrast","Контур объекта")
                CircleSource.TEXT->label("本机文字匹配","Local text match","Совпадение текста")
            })
            if(hit.color!=null && hit.source!=CircleSource.REGION) add(label("颜色相符","Color match","Цвет совпадает"))
            if(hit.supported && hit.source==CircleSource.REGION) add(label("裁片标签相符","Crop label match","Метка фрагмента совпадает"))
            if(hit.related) add(label("相对位置相符","Relative position","Расположение"))
            if(!hit.suggested) add(label("请确认","Check selection","Проверьте выбор"))
        }.joinToString(" · ")
    }
}
