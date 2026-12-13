package ai.sol.next.core.net

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean

/** Null denotes an absent measurement, including for a cache miss without an explicit count. */
data class LiveStats(
    val requests:Int,val active:Int,val reported:Int,val incomplete:Boolean,
    val input:Long?,val output:Long?,val total:Long?,
    val cacheRead:Long?,val cacheWrite:Long?,val cachePercent:Double?,
    val bytes:Long,val bytesPerSecond:Double?,val tokensPerSecond:Double?,
    val savedTokens:Long?,val savedPercent:Double?,
    val savedCharacters:Long?=null, val referenceSavedTokens:Long?=null,
    val cacheSampleRequests:Int=if(cacheRead!=null && input!=null) requests else 0,
    val cacheSampleInput:Long?=if(cacheRead!=null) input else null,
    val cacheSampleRead:Long?=cacheRead, val cacheSamplePercent:Double?=cachePercent,
    val reportedTotal:Long?=total, val totalSampleRequests:Int=if(total!=null) reported else 0,
    val cacheEligibleRequests:Int=if(cacheSampleRequests==1 && (cacheSampleInput?:0)>0) 1 else 0,
    val cacheHitRequests:Int=if(cacheEligibleRequests==1 && (cacheSampleRead?:0)>0) 1 else 0,
) {
    val cacheRequestPercent:Double? get()=if(cacheEligibleRequests>0 && cacheHitRequests in 0..cacheEligibleRequests)
        cacheHitRequests*100.0/cacheEligibleRequests else null
    val uncachedInput:Long? get() {
        val n=input ?: return null
        val hits=cacheRead ?: return null
        if(incomplete || active>0 || requests==0 || reported!=requests || hits !in 0L..n)return null
        return n-hits
    }
    val uncachedInputAndOutput:Long? get() {
        val full=total ?: return null
        if(add(input,output)!=full)return null
        return add(uncachedInput,output)
    }
}

private class UsageOwner(val id:String):AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<UsageOwner>
}

/** No response text, input text, keys or model credentials are stored in this registry. */
object LiveUsage {
    private val book=UsageBook { System.nanoTime() }
    private val pump=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private val running=AtomicBoolean()
    val snapshots:StateFlow<Map<String,LiveStats>> = book.flow
    /** A rewritten message keeps its UI id. Do not carry the superseded run into it. */
    fun resetForEdit(turnId:String)=book.reset(turnId)
    fun scope(turnId:String):CoroutineContext.Element=UsageOwner(turnId)
    suspend fun capture():CoroutineContext=currentCoroutineContext()[UsageOwner] ?: EmptyCoroutineContext
    suspend fun begin(modelId:String="",messages:List<SolMeshClient.ChatMessage> = emptyList()):LiveRequest? =
        begin(modelId,messages,UsageProtocol.AUTO)
    internal suspend fun begin(modelId:String,messages:List<SolMeshClient.ChatMessage>,protocol:UsageProtocol):LiveRequest? {
        val id=currentCoroutineContext()[UsageOwner]?.id?.takeIf {it.isNotBlank()} ?: return null
        val request=book.begin(id,protocol)
        tick()
        TextEconomy.plan(modelId,messages)?.let { measurement ->
            pump.launch { request.recordReduction(measurement()) }
        }
        return request
    }
    private fun tick() {
        if (!running.compareAndSet(false,true))return
        pump.launch {
            try {
                do { delay(200) } while(book.publish())
            } finally {
                running.set(false)
                if(book.hasRunning()) tick()
            }
        }
    }
}

private fun JsonObject.obj(key:String)=get(key) as? JsonObject
private fun JsonObject.count(key:String)=(get(key) as? JsonPrimitive)?.longOrNull?.takeIf { it>=0 }
private fun add(left:Long?,right:Long?):Long? =
    if(left!=null && right!=null && left<=Long.MAX_VALUE-right) left+right else null

internal enum class UsageProtocol { AUTO, OPENAI, ANTHROPIC, GEMINI }

/** One cumulative receipt for one physical request. A repeated SSE usage snapshot replaces itself. */
internal class Receipt(private val protocol:UsageProtocol=UsageProtocol.AUTO) {
    var prompt:Long?=null
    var generated:Long?=null
    var all:Long?=null
    var read:Long?=null
    var written:Long?=null
    var anthropic=protocol==UsageProtocol.ANTHROPIC
    var gemini=protocol==UsageProtocol.GEMINI
    var thoughts:Long?=null
    var tools:Long?=null
    var finished=false
    var successful=false
    var save:Long?=null
    var original:Long?=null
    var reduction:TextEconomy.Reduction?=null
    private var emittedTotal=false
    private var explicitPrompt=false
    private var inclusivePrompt=protocol==UsageProtocol.OPENAI

    fun update(event:JsonObject) {
        val kind=(event["type"] as? JsonPrimitive)?.contentOrNull
        val g=event.obj("usageMetadata")
        val u=g ?: event.obj("usage") ?: event.obj("message")?.obj("usage") ?:
            event.obj("response")?.obj("usage") ?: event.obj("result")?.obj("usage") ?: event
        if(g!=null || "promptTokenCount" in u || "candidatesTokenCount" in u) {
            gemini=true
            u.count("promptTokenCount")?.let{prompt=it}
            u.count("toolUsePromptTokenCount")?.let{tools=it}
            u.count("candidatesTokenCount")?.let{generated=it}
            u.count("thoughtsTokenCount")?.let{thoughts=it}
            u.count("totalTokenCount")?.let{all=it;emittedTotal=true}
            u.count("cachedContentTokenCount")?.let{read=it}
        } else {
            // Cache extensions also occur in OpenAI-compatible gateways. Their prompt count
            // already includes cache reads; only a native Messages envelope changes that meaning.
            if(protocol==UsageProtocol.AUTO && kind in setOf("message_start","message_delta","message") &&
                "prompt_tokens" !in u && "completion_tokens" !in u) anthropic=true
            if("prompt_tokens" in u || "completion_tokens" in u || "input_tokens_details" in u ||
                kind?.startsWith("response.")==true)inclusivePrompt=true
            val details=u.obj("prompt_tokens_details") ?: u.obj("input_tokens_details")
            (u.count("prompt_tokens") ?: u.count("input_tokens"))?.let {prompt=it;explicitPrompt=true}
            (u.count("completion_tokens") ?: u.count("output_tokens"))?.let {generated=it}
            (u.count("cache_read_input_tokens") ?: u.count("prompt_cache_hit_tokens") ?:
                u.count("cached_input_tokens") ?: details?.count("cached_tokens"))?.let {read=it}
            (u.count("cache_creation_input_tokens") ?: details?.count("cache_write_tokens"))?.let {written=it}
            u.count("total_tokens")?.let {all=it;emittedTotal=true}
            val hit=u.count("prompt_cache_hit_tokens")
            val miss=u.count("prompt_cache_miss_tokens")
            if(!explicitPrompt && hit!=null && miss!=null) prompt=add(hit,miss)
        }
    }
    val input:Long? get()=when {
        anthropic && !inclusivePrompt->add(add(prompt,read?:0L),written?:0L)
        gemini->add(prompt,tools?:0L)
        else->prompt
    }
    val output:Long? get()=if(gemini) add(generated,thoughts?:0L) else generated
    val total:Long? get()=if(emittedTotal)all else add(input,output)
    val reported:Boolean get()=prompt!=null || generated!=null || all!=null
}

class LiveRequest internal constructor(private val book:UsageBook,private val turn:UsageTurn,protocol:UsageProtocol=UsageProtocol.AUTO) {
    internal val receipt=Receipt(protocol)
    fun observe(json:JsonObject) = book.change(turn) {
        if(!receipt.finished) receipt.update(json)
    }
    fun output(delta:String) {
        if(delta.isEmpty())return
        val count=delta.toByteArray(Charsets.UTF_8).size.toLong()
        book.change(turn) { now -> if(!receipt.finished)turn.append(now,count) }
    }
    fun finish(success:Boolean) = book.change(turn,true) { now->
        if(!receipt.finished) {
            receipt.successful=success
            receipt.finished=true
            turn.close(receipt,now)
        }
    }
    internal fun measured(original:Long,actual:Long) {
        if(original>=actual && actual>=0)recordReduction(TextEconomy.Reduction(original to actual,null,null))
    }

    internal fun recordReduction(result:TextEconomy.Reduction) = book.change(turn,true) {
        if(receipt.reduction==null) {
            receipt.reduction=result
            result.tokens?.let { (before,after) ->
                receipt.save=before-after
                receipt.original=before
            }
            if(receipt.finished && receipt.successful) turn.savings(receipt)
        }
    }
}

/** Sum per-request fields only when known. Missing receipts never become zero. */
private class UsageSum {
    var input:Long?=0L
    var output:Long?=0L
    var total:Long?=0L
    var read:Long?=0L
    var written:Long?=0L
    var reported=0
    var partial=false
    var sampleCount=0
    var eligible=0
    var hitRequests=0
    var sampleRead:Long?=0L
    var sampleInput:Long?=0L
    var totalCount=0
    var knownTotal:Long?=0L
    fun include(r:Receipt) {
        val hits=r.read
        val prompt=r.input
        if(hits!=null && prompt!=null && hits in 0L..prompt) {
            sampleCount++
            if(prompt>0) { eligible++; if(hits>0)hitRequests++ }
            sampleRead=add(sampleRead,hits)
            sampleInput=add(sampleInput,prompt)
        }
        r.total?.let { knownTotal=add(knownTotal,it);totalCount++ }
        if(r.reported) reported++
        if(!r.finished || !r.successful || r.total==null || r.input==null || r.output==null) partial=true
        input=add(input,r.input)
        output=add(output,r.output)
        total=add(total,r.total)
        read=add(read,r.read?.takeIf {v->r.input?.let{v<=it}!=false})
        written=add(written,r.written?.takeIf {v->r.input?.let{v<=it}!=false})
    }
    fun fork()=UsageSum().also {
        it.input=input;it.output=output;it.total=total;it.read=read;it.written=written
        it.reported=reported;it.partial=partial
        it.sampleCount=sampleCount;it.sampleRead=sampleRead;it.sampleInput=sampleInput
        it.totalCount=totalCount;it.knownTotal=knownTotal
        it.eligible=eligible;it.hitRequests=hitRequests
    }
}

internal class UsageTurn(val id:String) {
    private val closed=UsageSum()
    private val open=mutableSetOf<Receipt>()
    private val samples=ArrayDeque<Pair<Long,Long>>()
    private var count=0
    private var bytes=0L
    private var rolling=0L
    private var activeSince=0L
    private var activeNanos=0L
    private var saved:Long?=null
    private var baseline:Long?=null
    private var characters:Long?=null
    private var reference:Long?=null
    val active get()=open.isNotEmpty()
    var settled:LiveStats?=null
    fun start(receipt:Receipt,now:Long) {
        settled=null
        if(open.isEmpty())activeSince=now
        open.add(receipt);count++
    }
    fun savings(receipt:Receipt) {
        val reduction=receipt.reduction ?:return
        settled=null
        reduction.characters?.let {characters=add(characters?:0L,it)}
        reduction.reference?.let {reference=add(reference?:0L,it)}
        val delta=receipt.save ?:return
        saved=add(saved?:0L,delta)
        baseline=add(baseline?:0L,receipt.original)
    }
    fun close(r:Receipt,now:Long) {
        if(!open.remove(r))return
        closed.include(r)
        if(r.successful)savings(r)
        if(!active) {
            activeNanos+=(now-activeSince).coerceAtLeast(0L)
            samples.clear();rolling=0L
        }
    }
    fun append(now:Long,n:Long) {
        bytes+=n;rolling+=n
        samples.addLast(now to n)
        expire(now)
    }
    private fun expire(now:Long) {
        while(samples.isNotEmpty()&&now-samples.first().first>=1_000_000_000L)
            rolling-=samples.removeFirst().second
    }
    fun snapshot(now:Long):LiveStats {
        settled?.let{return it}
        expire(now)
        val totals=if(active)closed.fork().also {s->open.forEach{s.include(it)}} else closed
        val nanos=activeNanos+if(active)(now-activeSince).coerceAtLeast(0L) else 0L
        fun average(n:Long?)=if(n!=null && nanos>0)n*1e9/nanos else null
        fun ratio(v:Long?,den:Long?)=if(v!=null && den!=null && den>0 && v<=den) v*100.0/den else null
        return LiveStats(count,open.size,totals.reported,totals.partial,totals.input,totals.output,
            totals.total,totals.read,totals.written,ratio(totals.read,totals.input),
            bytes,if(active)rolling.toDouble() else average(bytes),
            if(active || totals.partial)null else average(totals.output),
            saved,ratio(saved,baseline),characters,reference,
            totals.sampleCount,totals.sampleInput.takeIf { totals.sampleCount>0 },
            totals.sampleRead.takeIf { totals.sampleCount>0 },ratio(totals.sampleRead,totals.sampleInput),
            totals.knownTotal.takeIf { totals.totalCount>0 },totals.totalCount,totals.eligible,totals.hitRequests
        ).also { if(!active) settled=it }
    }
}

internal class UsageBook(private val clock:()->Long) {
    private val turns=LinkedHashMap<String,UsageTurn>(32,0.75f,true)
    private val visible=MutableStateFlow<Map<String,LiveStats>>(emptyMap())
    val flow=visible.asStateFlow()
    @Synchronized fun reset(id:String) {
        if(turns.remove(id)!=null)publish()
    }
    @Synchronized fun begin(id:String):LiveRequest=begin(id,UsageProtocol.AUTO)
    @Synchronized fun begin(id:String,protocol:UsageProtocol):LiveRequest {
        val t=turns.getOrPut(id){UsageTurn(id)}
        val request=LiveRequest(this,t,protocol)
        t.start(request.receipt,clock())
        while(turns.size>96){
            val old=turns.entries.firstOrNull{!it.value.active} ?: break
            turns.remove(old.key)
        }
        publish()
        return request
    }
    @Synchronized fun change(t:UsageTurn,flush:Boolean=false,update:(Long)->Unit) {
        update(clock())
        if(flush && turns[t.id]===t)publish()
    }
    @Synchronized fun hasRunning()=turns.values.any{it.active}
    @Synchronized fun publish():Boolean {
        val now=clock()
        visible.value=turns.mapValues { (_,t)->t.snapshot(now) }
        return hasRunning()
    }
}
