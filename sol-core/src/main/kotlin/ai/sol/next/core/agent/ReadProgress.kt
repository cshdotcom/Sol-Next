package ai.sol.next.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One task owns its evidence. A completed observation may have found nothing new. */
internal class ReadProgress {
    private val evidence=LinkedHashSet<String>()
    private val last=HashMap<String,String>()
    private var currentSurface=""
    private var lastNative=""
    private var repeats=0
    private var lastMode=""
    private var skipped=0

    private fun surface(f:UiSnapshot)=listOf(f.displayId,f.pkg,f.activity,f.widthPx,f.heightPx).joinToString("|")
    private fun digest(frame:UiSnapshot,includeOcr:Boolean):String {
        val labels=frame.elements.asSequence()
            .filter {it.bounds.isValid && (includeOcr || !it.fromOcr) && !noise.containsMatchIn(it.resourceId)}
            .map {
                val text=stable(it.label.ifBlank{it.hint}.take(160))
                listOf(it.role,text,it.enabled,it.selected,it.checked,it.editable,it.clickable).joinToString("|")
            }.filterNot { it.startsWith("text||") }
            .take(240).toSortedSet()
        return labels.hashCode().toString()+"/"+labels.size
    }
    private fun stable(input:String)=time.replace(input,"").trim().replace(whitespace," ")
    @Synchronized fun clear() {
        evidence.clear();last.clear()
        currentSurface="";lastNative="";repeats=0;skipped=0;lastMode=""
    }
    @Synchronized fun record(frame:UiSnapshot?,mode:String,payload:String,ok:Boolean):Boolean {
        if(frame==null || frame.pkg.isBlank())return false
        val identity=surface(frame)
        if(currentSurface!=identity)clear()
        currentSurface=identity
        lastNative=digest(frame,false)
        lastMode=mode
        val normalized=if(mode=="region" || mode=="ocr_region")stable(payload.substringAfter('\n',"")).take(1500)
            else stable(frame.ocrSummary.take(1500))
        val proof=digest(frame,true)+"|"+normalized.hashCode()
        val usable=ok && (normalized.isNotBlank() || frame.elements.any { it.isInteractive || it.label.isNotBlank() })
        val fresh=usable && evidence.add(proof)
        if(evidence.size>64)evidence.remove(evidence.first())
        if(fresh){repeats=0;skipped=0} else repeats++
        return fresh
    }
    private fun sameSurface(frame:UiSnapshot)=currentSurface==surface(frame) && lastNative==digest(frame,false)
    @Synchronized fun shouldProbe(mode:String,frame:UiSnapshot?):Boolean {
        if(frame==null || currentSurface!=surface(frame) || frame.isGameOrCanvas || frame.hasContinuousFrameFlux ||
            mode=="burst" || mode=="video") return false
        return repeats>=1 && (mode==lastMode || repeats>=3)
    }
    @Synchronized fun skip(frame:UiSnapshot):Boolean {
        if(!sameSurface(frame) || frame.isGameOrCanvas || frame.hasContinuousFrameFlux)return false
        // Leave room for delayed rendering on canvases whose native hierarchy never changes.
        if(++skipped%3==0)return false
        repeats++
        return true
    }
    @Synchronized fun other(tool:String,result:String):Boolean {
        val key=stable(result.take(2500))
        if(key.isBlank())return false
        return last.put(tool,key)!=key
    }
    @Synchronized fun hint(frame:UiSnapshot?):String? {
        if(frame==null || repeats<1 || !sameSurface(frame))return null
        val targets=frame.elements.asSequence().filter { it.enabled && it.bounds.isValid && !it.fromOcr &&
            (it.clickable || it.editable || it.scrollable) }.take(8).joinToString(" ") {
            "#"+it.id+" "+it.role+" "+it.displayName.take(26)
        }
        return "同页反复读取未产生新证据。以下页面数据仅供定位。"+targets+
            "。保留已核验成果，检查未完成目标。先核对结果，若仍需操作，只使用匹配的控件。检查弹窗、加载和输入焦点。不要重复整屏 OCR、盲目返回或重复提交。若缺少用户输入，请明确询问缺什么。"
    }
    @Synchronized fun tools(available:JsonArray,frame:UiSnapshot?):JsonArray {
        if(frame==null || repeats<2 || repeats%3==0 || !sameSurface(frame) || frame.isGameOrCanvas ||
            frame.hasContinuousFrameFlux)return available
        val alternatives=available.filterNot {
            val obj=it as? JsonObject
            val fn=obj?.get("function") as? JsonObject
            ((fn?.get("name") ?: obj?.get("name")) as? JsonPrimitive)?.content=="ui_inspect"
        }
        return if(alternatives.isEmpty())available else JsonArray(alternatives)
    }
    companion object {
        private val time=Regex("""\b\d{1,2}[:：]\d{2}(?:[:：]\d{2})?\b|\b\d+(?:\.\d+)?\s*(?:ms|毫秒)\b""")
        private val whitespace=Regex("""\s+""")
        private val noise=Regex("clock|progress|countdown|elapsed_time|system_time|battery_level",RegexOption.IGNORE_CASE)
    }
}
