package ai.sol.next.core.agent

import ai.sol.next.core.privacy.SolPrivacyRedactor

/** Bounded geometry facts for text-only execution. No semantic parent or z-order is inferred. */
object UiSpatialFacts {
    private const val LIMIT=160
    private val privateField=Regex("password|passwd|passcode|\\bpin\\b|\\botp\\b|secret|验证码|密码|口令|密钥",RegexOption.IGNORE_CASE)
    private val price=Regex("""[¥￥$€£₽₹]\s*\d|\d[\d., ]*\s*(?:元|USD|EUR|RUB|JPY|CNY|руб|円|원)""",RegexOption.IGNORE_CASE)
    private fun sensitive(snapshot:UiSnapshot,e:UiElement)=snapshot.focusedInput?.let {it.isPassword && it.elementId==e.id}==true ||
        privateField.containsMatchIn((e.resourceId+" "+e.role+" "+e.hint+" "+e.label).take(512))
    fun redactedText(snapshot:UiSnapshot,text:String):String {
        var safe=text
        val secrets=snapshot.elements.asSequence().take(LIMIT).filter { sensitive(snapshot,it) }.map {it.value}.filter {it.isNotBlank()}.toList()+
            listOfNotNull(snapshot.focusedInput?.takeIf {it.isPassword}?.text?.takeIf {it.isNotBlank()})
        for(secret in secrets.distinct()) safe=safe.replace(secret,"[private]")
        return SolPrivacyRedactor.redactStrict(safe)
    }
    fun sanitizedElements(snapshot:UiSnapshot):List<UiElement> = snapshot.elements.map { e ->
        if(sensitive(snapshot,e)) e.copy(label="[private]",hint="",value="",resourceId="private_field")
        else e.copy(label=redactedText(snapshot,e.label),hint=redactedText(snapshot,e.hint),value=redactedText(snapshot,e.value))
    }
    private fun contains(a:UiBounds,b:UiBounds)=a.left<=b.left && a.top<=b.top && a.right>=b.right && a.bottom>=b.bottom
    fun describe(snapshot:UiSnapshot,maxChars:Int=480):String {
        if(maxChars<80 || snapshot.elements.size<4)return ""
        val seen=HashSet<String>();val duplicateIds=snapshot.elements.take(LIMIT).groupingBy {it.id}.eachCount().filterValues {it>1}.keys
        val nodes=snapshot.elements.asSequence().take(LIMIT).filter { it.id !in duplicateIds && !it.editable && !sensitive(snapshot,it) && it.bounds.isValid }
            .filter { e ->seen.add(e.label.trim()+"/"+e.bounds.compactString()) }.toList()
        val containers=nodes.filter { (it.clickable || it.role in setOf("card","row","item","container","list_item")) &&
            it.bounds.height in 75..500 && it.bounds.width>=180 && it.bounds.area<650000 }.take(12)
        val members=mutableMapOf<Int,MutableList<UiElement>>()
        val ambiguous=mutableListOf<Int>()
        for(e in nodes) {
            val candidates=containers.filter {it.id!=e.id && contains(it.bounds,e.bounds)}
            val smallest=candidates.minByOrNull {it.bounds.area} ?: continue
            if(candidates.any {it.id!=smallest.id && !contains(it.bounds,smallest.bounds)}) {ambiguous+=e.id;continue}
            members.getOrPut(smallest.id){mutableListOf()}.add(e)
        }
        val lines=mutableListOf<String>()
        for((id,inside) in members) {
            val money=inside.filter {price.containsMatchIn(it.label.take(160))}.take(4)
            val buttons=inside.filter {it.clickable || it.longClickable}.take(4)
            if(money.isNotEmpty() && buttons.isNotEmpty()) lines+="box#$id contains price="+money.joinToString{ "#${it.id}" }+" controls="+buttons.joinToString {"#${it.id}"}
        }
        val rows=Array(42){mutableListOf<UiElement>()}
        nodes.filter {it.bounds.height<=100 && it.label.isNotBlank()}.forEach {e->val row=rows[(e.bounds.centerY/24).coerceIn(0,41)];if(row.size<8)row+=e}
        for(row in rows) if(row.size in 2..5) {
            val sorted=row.sortedBy {it.bounds.left}
            if(sorted.maxOf {it.bounds.centerY}-sorted.minOf {it.bounds.centerY}<=16 &&
                sorted.zipWithNext().all {(a,b)->b.bounds.left-a.bounds.right in 0..90})
                lines+="aligned-row "+sorted.joinToString {"#${it.id}"}
        }
        val selected=nodes.filter {it.selected || it.checkable && it.checked}.take(6)
        if(selected.isNotEmpty())lines+="selected="+selected.joinToString {"#${it.id}"}
        val disabled=nodes.filter {!it.enabled}.take(6)
        if(disabled.isNotEmpty())lines+="disabled="+disabled.joinToString {"#${it.id}"}
        if(snapshot.imeVisible) {
            val covered=nodes.filter {it.isInteractive && it.bounds.bottom>snapshot.imeTopNorm}.take(6)
            if(covered.isNotEmpty())lines+="IME-overlap="+covered.joinToString {"#${it.id}"}
        }
        if(ambiguous.isNotEmpty())lines+="ambiguous-box="+ambiguous.distinct().take(6).joinToString {"#$it"}
        if(lines.isEmpty())return ""
        val out=StringBuilder("SPATIAL d=${snapshot.displayId} snapshot=${snapshot.snapshotId} geometry-only")
        for(line in lines.distinct())if(out.length+line.length+1<=maxChars)out.append('\n').append(line)
        return out.toString().take(maxChars)
    }
}
