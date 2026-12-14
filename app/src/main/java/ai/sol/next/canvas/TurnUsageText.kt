package ai.sol.next.canvas

import ai.sol.next.core.net.LiveStats
import java.math.BigDecimal
import java.math.RoundingMode

/** Shared presentation for the conversation, planner and native floating window.
 * All counts and ratios come from the same turn. A missing measurement never becomes zero. */
internal class TurnUsageText(language:String) {
    private val lang=language.substringBefore('-')
    private fun tr(zh:String,en:String,ru:String)=when(lang){"ru"->ru;"en"->en;else->zh}
    private fun number(value:Long?)=value?.takeIf {it>=0}?.toString() ?: "—"
    private fun decimal(value:Double?,places:Int):String {
        if(value==null || !value.isFinite() || value<0)return "—"
        val rounded=BigDecimal.valueOf(value).setScale(places,RoundingMode.HALF_UP)
        val result=if(value>0 && rounded.signum()==0)"<"+BigDecimal.ONE.movePointLeft(places).toPlainString()
            else rounded.stripTrailingZeros().toPlainString()
        return if(lang=="ru")result.replace('.',',') else result
    }
    private fun percent(value:Double?,places:Int=2)=
        if(value!=null && value.isFinite() && value>=0.0)decimal(value,places)+"%" else "—"
    private fun speed(s:LiveStats):Double? = s.tokensPerSecond?.takeIf {
        it.isFinite() && it>=0 && s.active==0 && !s.incomplete && s.output!=null && s.requests>0 && s.reported==s.requests
    }
    val expand get()=tr("展开本轮用量","Show turn usage","Показать расход за ответ")
    val collapse get()=tr("收起本轮用量","Hide turn usage","Скрыть расход за ответ")
    private val missing get()=tr("未提供","Not reported","Нет данных")
    private val saved get()=tr("少发送","Saved","Экономия")
    private val cached get()=tr("缓存命中","Cache hits","Из кеша")
    private val partial get()=tr("未齐","Partial","Частично")
    private val tokenRate get()=tr("Token/s","tokens/s","токенов/с")
    private val tokenUnit get()=tr("Token","tokens","токенов")

    fun cells(s:LiveStats):List<Pair<String,String>> {
        val rate=speed(s)
        val rateValue=when {
            s.requests==0 -> "—"
            rate!=null -> decimal(rate,1)+" "+tokenRate
            else -> decimal(s.bytesPerSecond,1)+" B/s"
        }
        val savedRate=if(s.savedPercent!=null)" · "+percent(s.savedPercent,1) else ""
        val readRate=if(s.cachePercent!=null)percent(s.cachePercent,1) else "—"
        val readCount=if(s.cacheRead!=null)" · "+number(s.cacheRead) else ""
        return listOf(
            tr("吞吐","Speed","Темп") to rateValue,
            tr("缓存命中","Cache","Кеш") to readRate+readCount,
            tr("本轮处理","Processed","Обработано") to number(s.total),
            tr("少发 Token","Saved","Экономия") to number(s.savedTokens)+savedRate
        )
    }

    fun primary(s:LiveStats):String {
        val rate=speed(s)
        val throughput=if(rate!=null)decimal(rate,1)+" "+tokenRate else decimal(s.bytesPerSecond,1)+" B/s"
        val status=if(s.incomplete)"  ·  $partial" else ""
        val label=tr("本轮","Turn","За ответ")
        return "$throughput  ·  $label ${number(s.total)} $tokenUnit$status"
    }
    fun secondary(s:LiveStats):String {
        val ratio=if(s.cachePercent!=null)" (${percent(s.cachePercent,1)})" else ""
        val fraction=if(s.savedPercent!=null)" ("+percent(s.savedPercent,1)+")" else ""
        return "$saved ${number(s.savedTokens)}$fraction  ·  $cached ${number(s.cacheRead)}$ratio"
    }
    internal fun uncachedInput(s:LiveStats):Long? {
        val input=s.input ?: return null
        val read=s.cacheRead ?: return null
        if(s.incomplete || s.active>0 || s.requests==0 || s.requests!=s.reported || read !in 0L..input)return null
        return input-read
    }

    fun details(s:LiveStats):List<Pair<String,String>> {
        fun measured(value:Long?)=if(value==null)missing else number(value)
        val responses=tr("已回报 / 请求","Reported / requests","Отчётов / запросов")
        return listOf(
            responses to "${s.reported} / ${s.requests}",
            tr("进行中","Active","В работе") to s.active.toString(),
            tr("输入（含缓存）","Input incl. cache","Ввод с кешем") to measured(s.input),
            tr("输出","Output","Вывод") to measured(s.output),
            tr("本轮处理总量","Turn total","Всего за ответ") to measured(s.total),
            tr("未命中缓存的输入","Uncached input","Ввод без кеша") to measured(uncachedInput(s)),
            saved to measured(s.savedTokens),
            tr("少发送比例","Input saved","Доля экономии") to percent(s.savedPercent),
            cached to measured(s.cacheRead),
            tr("缓存命中率","Cache hit rate","Доля из кеша") to percent(s.cachePercent),
            tr("缓存写入","Cache writes","Запись в кеш") to measured(s.cacheWrite),
            tr("收到的增量字节","Incremental bytes","Получено байт") to (number(s.bytes)+" B"),
            (if(s.active>0)tr("近一秒","Last second","За секунду") else tr("平均字节速度","Mean byte rate","Средний поток")) to (decimal(s.bytesPerSecond,2)+" B/s"),
            tr("平均输出速度","Mean output rate","Скорость вывода") to (decimal(speed(s),2)+" "+tokenRate),
        )
    }
    fun explanation(s:LiveStats):String=buildString {
        appendLine(tr("本轮合计包含多次请求和复用的上下文。缓存命中已经包含在输入中，费用以服务商账单为准。",
            "Turn totals include repeated context across requests. Cached tokens are part of the input. Check provider billing for actual charges.",
            "Итог включает контекст всех запросов. Кеш уже входит во ввод. Стоимость указана в счёте поставщика."))
        if(s.incomplete)appendLine(tr("部分请求尚无用量，破折号表示未提供。","Some requests lack usage. A dash means unavailable.",
            "Часть данных ещё не получена. Прочерк означает отсутствие данных."))
        appendLine(tr("仅统计本轮及可归属的子请求。CLI 单次执行计一份回执。少发送是已核验的历史文本精简前后差额，仅统计已匹配分词器的片段，非账单减免。少发送比例以这些片段精简前的原始量为分母。缓存命中率为缓存读取量除以全部输入，命中仍可能计费。",
            "Only requests attributed to this turn are counted. One CLI run counts as one receipt. Saved tokens are verified reductions in history excerpts with a matching tokenizer, not billing discounts. The percentage uses their original token count. Cache hits are cache reads divided by all input and may still be billed.",
            "Только запросы этого ответа. Один запуск CLI — один отчёт. Экономия означает сокращение истории только для фрагментов с подходящим токенизатором и не означает скидку. Процент рассчитан от их исходного объёма. Доля кеша — чтение из кеша от всего ввода. Оно может тарифицироваться."))
        append(tr("B/s 只计收到的模型增量 UTF-8 字节，运行中取近一秒，结束后取活跃期平均值。全部结束且输出计数齐全后，Token/s 为输出总数除以请求活跃时长，重叠时间只算一次。",
            "B/s counts UTF-8 model updates only, over the last second while running and averaged over active time when done. After all requests finish with output counts, tokens/s divides total output by active request time, counting overlap once.",
            "B/s — байты UTF-8 новых фрагментов модели за последнюю секунду, после завершения — среднее за активное время. Когда все запросы завершены и известен объём вывода, скорость равна общему выводу за активное время. Пересечения учитываются один раз."))
    }
}
