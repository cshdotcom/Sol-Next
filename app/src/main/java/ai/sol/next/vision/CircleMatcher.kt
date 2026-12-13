/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.vision

import kotlin.math.*

internal enum class CircleSource { REGION, FOREGROUND, OBJECT, FACE, TEXT }
internal data class CircleObservation(
    val box:CircleBox, val source:CircleSource, val value:String="", val reported:Int=0,
)
internal data class CircleMatch(
    val box:CircleBox, val source:CircleSource, val color:CircleColor?, val supported:Boolean,
    val strong:Boolean, val suggested:Boolean=false, val related:Boolean=false, val uncertainty:Boolean=false,
    val matchingArea:Double=0.0,
)

/** Rank actual observations. A region's size and location may order choices but never prove an object class. */
internal object CircleMatcher {
    fun locate(
        raster:CircleRaster, query:CircleQuery, detected:List<CircleObservation>,
        cropTags:Map<CircleBox,List<Pair<String,Int>>> = emptyMap(),
    ):List<CircleMatch> {
        val w=raster.width;val h=raster.height
        val valid=detected.filter { it.box.run { left>=0 && top>=0 && right<=w && bottom<=h && this.w>=2 &&
            this.h>=2 && area < w*h*.96 } }
        fun candidates(subject:CircleSubject):List<CircleMatch> {
            val all=mutableListOf<CircleMatch>()
            val requested=subject.category
            val color=subject.color
            val seeds=mutableListOf<CircleObservation>()
            seeds+=valid
            if (!subject.literal && requested!="text") {
                val regions=raster.regions(color)
                for(region in regions) {
                    if(color==null && valid.any { it.source==CircleSource.OBJECT && it.box.similar(region.box) })continue
                    seeds+=CircleObservation(region.box,if(color==null) CircleSource.FOREGROUND else CircleSource.REGION)
                }
            }
            for(seed in seeds) {
                val b=seed.box
                val value=CircleQuery.normal(seed.value)
                if(seed.source==CircleSource.TEXT) {
                    val exact=subject.words.isNotEmpty() && value==subject.words
                    val partial=subject.words.length>=2 && value.contains(subject.words)
                    if(!exact && !partial && (requested!="text" || subject.words.isNotEmpty()))continue
                    val share=color?.let { raster.share(b,it) } ?: 1.0
                    if(share<.045)continue
                    all+=CircleMatch(b,seed.source,color,exact,exact && (color==null || share>=.12))
                    continue
                }
                if(subject.literal || requested=="text")continue
                if(seed.source==CircleSource.FACE && requested!="person")continue
                val fraction=color?.let {raster.share(b,it)} ?: 1.0
                if(color!=null && fraction<.075)continue
                val labels=cropTags[b].orEmpty()
                val name=CircleQuery.category(seed.value)
                val matchesClass=requested!=null && requested==name
                val verified=matchesClass && (seed.source==CircleSource.FACE || seed.reported>=75)
                val tag=labels.any { (label,confidence) -> confidence>=75 && when {
                    requested!=null -> CircleQuery.category(label)==requested
                    !subject.generic -> CircleQuery.normal(label)==subject.words
                    else -> false
                }}
                val hasEvidence=matchesClass || tag
                if(requested!=null && name!=null && !hasEvidence && seed.reported>=80)continue
                val enoughArea=b.area>=w*h*.002
                val coherent=color==null || fraction>=.25
                val meaningful=if(subject.generic) color!=null || seed.source==CircleSource.OBJECT
                    else requested!=null && subject.words.isBlank() && (verified || tag)
                val strong=meaningful && enoughArea && coherent && (seed.source!=CircleSource.REGION || fraction>=.30)
                all+=CircleMatch(b,seed.source,color,hasEvidence,strong,matchingArea=if(color==null)0.0 else b.area*fraction)
            }
            val result=mutableListOf<CircleMatch>()
            val ordered=all.sortedWith(compareByDescending<CircleMatch>{it.supported}.thenByDescending{it.strong}
                // Prefer the actual amount of the requested colour after semantic evidence.
                // An incidental small detected object must not hide a much larger matching region.
                .thenByDescending{it.matchingArea}
                .thenByDescending{it.source==CircleSource.OBJECT || it.source==CircleSource.FACE}
                .thenByDescending{it.box.area})
            for(hit in ordered) if(result.none { it.box.similar(hit.box) })result+=hit
            return result
        }
        val subject=query.target
        var options=candidates(subject)
        val anchors=query.anchor?.let(::candidates).orEmpty()
        val relation=query.relation
        val definiteAnchor=anchors.size==1 && anchors[0].strong && query.anchor?.ambiguous!=true
        if(relation!=null && anchors.isNotEmpty()) {
            options=options.filter { option -> anchors.any { anchor->
                val a=anchor.box;val t=option.box
                !a.similar(t) && when(relation) {
                    CircleSide.LEFT -> t.x<a.x-min(a.w,t.w)*.25
                    CircleSide.RIGHT -> t.x>a.x+min(a.w,t.w)*.25
                    CircleSide.ABOVE -> t.y<a.y-min(a.h,t.h)*.25
                    CircleSide.BELOW -> t.y>a.y+min(a.h,t.h)*.25
                    CircleSide.NEAR -> hypot((a.x-t.x)/w,(a.y-t.y)/h)<.45
                    else -> false
                }
            } }
        }
        options=options.filter { item ->
            val x=item.box.x/w;val y=item.box.y/h
            val xOK=when(query.horizontal) {
                CircleSide.LEFT -> x<.5
                CircleSide.RIGHT -> x>.5
                CircleSide.MIDDLE -> x in .32.. .68
                else -> true
            }
            xOK && when(query.vertical) {
                CircleSide.ABOVE -> y<.5
                CircleSide.BELOW -> y>.5
                else -> true
            }
        }
        if(query.largest!=null && options.size>1) {
            val ordered=if(query.largest)options.sortedByDescending{it.box.area} else options.sortedBy{it.box.area}
            val a=ordered.first().box.area
            options=ordered.filter {min(a,it.box.area)>=max(a,it.box.area)*.76}
        }
        val uncertain=subject.ambiguous || (relation!=null && !definiteAnchor)
        return options.take(4).map { hit ->
            hit.copy(suggested=hit.strong && options.size==1 && !uncertain,
                related=relation!=null && anchors.isNotEmpty(), uncertainty=uncertain)
        }
    }
}
