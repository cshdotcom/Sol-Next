/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.assist

import java.util.Locale
import kotlin.math.roundToInt

/** An extractive recap: every sentence is taken verbatim from the user's draft. */
internal object SpokenText {
    private val action=Regex("""(?:需要|负责|安排|下周|明天|前完成|请在|待办|跟进|截止|必须|交付|負責|\b(?:todo|action|must|deadline|send|please|will|follow up|deliver|надо|нужно|завтра|срок|отправить|поручено)\b)""",RegexOption.IGNORE_CASE)
    private val decision=Regex("""(?:决定|确定|达成|签署|通过|同意|決定|確認|\b(?:agreed|approved|decided|decision|confirmed|решили|согласовано|утвердили|подтверждено)\b)""",RegexOption.IGNORE_CASE)
    private val split=Regex("""(?<=[。！？.!?])\s*|[\r\n]+""")
    private val clock=Regex("""^\[\d{1,4}:\d{2}(?::\d{2})?]\s*""")
    private val word=Regex("""[\p{L}\p{N}]{3,}""")
    fun stamp(seconds:Long):String = if(seconds>=3600)String.format(Locale.ROOT,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60)
        else String.format(Locale.ROOT,"%02d:%02d",seconds/60,seconds%60)

    fun chunks(input:String,limit:Int=1500):List<String> {
        require(limit>=4)
        val result=mutableListOf<String>()
        var start=0
        while(start<input.length) {
            var end=minOf(start+limit,input.length)
            if(end<input.length) {
                val space=input.lastIndexOfAny(charArrayOf('。','！','？','.', '!', '?','\n',' '),end-1)
                if(space-start>=limit/2)end=space+1
                if(input[end-1].isHighSurrogate() && input[end].isLowSurrogate())end--
            }
            result+=input.substring(start,end);start=end
        }
        return result
    }

    data class Recap(val summary:List<String>,val decisions:List<String>,val actions:List<String>)
    fun recap(text:String):Recap {
        val lines=text.lineSequence().flatMap { line->split.splitToSequence(line.trim().replace(clock,"")) }
            .map {it.trim()}.filter { it.isNotBlank() }.distinct().toList()
        if(lines.size<2) return Recap(lines,lines.filter {decision.containsMatchIn(it)},lines.filter {action.containsMatchIn(it)})
        val tokens=lines.map { l ->
            val lower=l.lowercase(Locale.ROOT)
            val han=lower.filter {it.code in 0x3400..0x9fff}
            (word.findAll(lower).map { it.value }.toList()+han.windowed(2)).distinct().take(64)
        }
        val frequency=tokens.flatten().groupingBy {it}.eachCount()
        val decisions=lines.filter { decision.containsMatchIn(it) }
        val actions=lines.filter {action.containsMatchIn(it)}
        val keep=lines.indices.sortedByDescending { i->
            tokens[i].sumOf { (frequency[it] ?: 1).coerceAtMost(7)-1 } / kotlin.math.sqrt(tokens[i].size.coerceAtLeast(1).toDouble()) +
                (if(i==0)2.0 else 0.0)+(if(decision.containsMatchIn(lines[i]))3.0 else 0.0)
        }.take(minOf(5,(lines.size+1)/2)).sorted().map {lines[it]}
        return Recap(keep,decisions.take(8),actions.take(12))
    }
    fun translationKey(original:String,from:String,to:String) = Triple(original,from,to)
    fun canUseLocalAsr(tag:String)=tag.substringBefore('-') in setOf("zh","en","ja","ko","yue")
}

/** Continuous phase across codec buffers, 16 kHz mono PCM16 out. */
internal class SpokenResampler(private val inputHz:Int) {
    init { require(inputHz in 8000..192000) }
    private var count=0L
    private var next=0L
    private var last=0
    fun sample(mono:Int,emit:(Short)->Unit) {
        val at=count*16000L
        if(count==0L)last=mono
        while(next<=at) {
            val v=last+(mono-last)*((next-at+16000L)/16000.0)
            emit(v.roundToInt().coerceIn(-32768,32767).toShort())
            next+=inputHz
        }
        last=mono;count++
    }
    fun finish(emit:(Short)->Unit) {
        while(next<count*16000L) {
            emit(last.coerceIn(-32768,32767).toShort())
            next+=inputHz
        }
    }
}
