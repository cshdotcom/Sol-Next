package ai.sol.next.core.agent

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

/** Online logistic ranker. Only features of visible, matching targets are scored.
 * No exploration on a user's screen. Outcomes never train on raw screen pixels or field values. */
class LocalActionRanker(private val changed: () -> Unit = {}) {
    @Serializable data class Weight(val value:Double,val sumSquares:Double)
    @Serializable data class State(val weights:Map<String,Weight> = emptyMap(),val observations:Long=0)
    data class Choice(val element:UiElement,val score:Double,internal val features:List<String>)

    private val weights=LinkedHashMap<String,Weight>(256,.75f,true)
    private var observations=0L
    @Synchronized fun export()=State(LinkedHashMap(weights),observations)
    @Synchronized fun restore(s:State) {
        weights.clear()
        for ((k,w) in s.weights.entries.toList().takeLast(2048))
            if(w.value.isFinite() && w.sumSquares.isFinite() && w.sumSquares>=0) weights[k]=w
        observations=s.observations.coerceAtLeast(0)
    }
    private fun digest(s:String):String {
        val hash=MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash.copyOf(12))
    }
    @Synchronized fun candidates(frame:UiSnapshot, target:String):List<Choice> {
        val key=normalize(target)
        if (key.isEmpty()) return emptyList()
        return frame.elements.asSequence().filter { it.enabled && it.bounds.isValid && !it.editable && !it.checkable }
            .mapNotNull { elt ->
                val label=normalize(elt.label.ifBlank { elt.hint })
                if(label.isEmpty()) return@mapNotNull null
                val score=when {
                    label==key -> 5.0
                    key.length>=2 && label.startsWith(key) && label.length<=key.length+12 -> 2.8
                    key.length>=3 && key in label && label.length<=key.length+18 -> 1.7
                    else -> return@mapNotNull null
                }
                val base=score+(if(elt.clickable).55 else 0.0)-(if(elt.fromOcr).48 else 0.0)
                val anchor=elt.resourceId.ifBlank { elt.role+"@"+elt.bounds.centerX/150+"/"+elt.bounds.centerY/150 }
                val specific=digest(frame.pkg+"|"+frame.activity+"|"+key+"|"+anchor)
                val role=digest(frame.pkg+"|"+elt.role+"|"+elt.clickable)
                val delta=(weights[specific]?.value ?: 0.0)+.18*(weights[role]?.value ?: 0.0)
                Choice(elt,base+delta.coerceIn(-1.0,1.0),listOf(specific,role))
            }.sortedByDescending { it.score }.toList()
    }
    fun choose(frame:UiSnapshot,target:String):Choice? = chooseRanked(candidates(frame,target))

    internal fun chooseRanked(ordered: List<Choice>): Choice? {
        val best=ordered.firstOrNull() ?: return null
        val runner=ordered.asSequence().drop(1).firstOrNull { it.element.bounds.centerDistanceTo(best.element.bounds)>28 }
        return best.takeIf { it.score>=2.65 && (runner==null || best.score-runner.score>=.40) }
    }

    /** Per-feature AdaGrad. Never let a learned association authorize a new action. */
    fun feedback(candidate:Choice, success:Boolean) {
        synchronized(this) {
            val x=candidate.features
            val logit=(weights[x[0]]?.value ?: 0.0)+.18*(weights[x[1]]?.value ?: 0.0)
            val residual=(if(success)1.0 else 0.0) - 1.0/(1.0+exp(-logit))
            for ((i,k) in x.withIndex()) {
                val w=weights[k] ?: Weight(0.0,0.0)
                val g=residual*(if(i==0)1.0 else .18)
                val sq=w.sumSquares+g*g
                weights[k]=Weight((.998*w.value+.6*g/sqrt(sq+.01)).coerceIn(-1.0,1.0),sq)
            }
            while(weights.size>2048) weights.remove(weights.keys.first())
            observations++
        }
        changed()
    }
    companion object {
        private val separators=Regex("""[\s\p{Z}\u200b\u200c\u200d]+""")
        fun normalize(s:String): String {
            // Common already-canonical labels avoid the Unicode normalizer and regex.
            // Compatibility characters, combining marks, capitals and spaces use NFKC.
            if (s.all { it in '\u4e00'..'\u9fff' || it in 'a'..'z' || it in '0'..'9' }) return s
            return Normalizer.normalize(s.trim(), Normalizer.Form.NFKC)
                .lowercase(Locale.ROOT).replace(separators, "")
        }
    }
}
