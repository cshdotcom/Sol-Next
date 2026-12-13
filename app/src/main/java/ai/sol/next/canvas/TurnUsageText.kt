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
    private fun percent(value:Double?,places:Int=2):String {
        if(value==null || value !in 0.0..100.0)return "—"
        val shown=decimal(value,places)
        // A near-perfect hit rate must not round up to a perfect one.
        return if(value<100 && shown=="100")">"+decimal(100-BigDecimal.ONE.movePointLeft(places).toDouble(),places)+"%"
        else "$shown%"
    }
    private fun speed(s:LiveStats):Double? = s.tokensPerSecond?.takeIf {
        it.isFinite() && it>=0 && s.active==0 && !s.incomplete && s.output!=null && s.requests>0 && s.reported==s.requests
    }
    val expand get()=tr("展开本轮用量","Show turn usage","Показать расход за ответ")
    val collapse get()=tr("收起本轮用量","Hide turn usage","Скрыть расход за ответ")
    private val missing get()=tr("未报告","Not reported","Нет данных")
    private val noBaseline get()=tr("无压缩对照","No compression baseline","Нет данных до сжатия")
    private val saved get()=tr("压缩少发","Sent less","Сокращено")
    private val estimate get()=tr("估算少发","Estimated reduction","Оценка сокращения")
    private val cached get()=tr("缓存命中","Cache hits","Из кеша")
    private val fresh get()=tr("未缓存输入 + 输出","Uncached input + output","Ввод без кеша + вывод")
    private val total get()=tr("总量","Total","Всего")
    private val reportedTotal get()=tr("已回报","Reported","Получено")
    private val tokenRate get()=tr("Token/s","tokens/s","токенов/с")
    private val tokenUnit get()=tr("Token","tokens","токенов")
    private val charUnit get()=tr("字符","characters","симв.")
    private fun coverage(count:Int,requests:Int)=tr("覆盖 $count/$requests","$count/$requests requests","$count/$requests запросов")

    /** Only the core may derive a whole-turn uncached count from complete, consistent receipts. */
    fun primary(s:LiveStats):String {
        val net=s.uncachedInputAndOutput
        val whole=s.total
        val measured=s.reportedTotal
        return when {
            net!=null && whole!=null -> "$fresh $net $tokenUnit  ·  $total $whole"
            whole!=null -> "$total $whole $tokenUnit"
            measured!=null && s.totalSampleRequests in 1..s.requests ->
                "$reportedTotal $measured $tokenUnit · "+coverage(s.totalSampleRequests,s.requests)
            s.active>0 || s.requests==0 -> tr("等待用量回报","Waiting for usage","Ожидание данных")
            else -> "$total · $missing"
        }
    }

    fun cacheSummary(s:LiveStats):String {
        val partial=s.cacheSampleRequests in 1 until s.requests
        val input=if(partial) s.cacheSampleInput else s.input
        val read=if(partial) s.cacheSampleRead else s.cacheRead
        val ratio=if(partial) s.cacheSamplePercent else s.cachePercent
        if(read==null || read<0L || (input!=null && read>input))return "$cached · $missing"
        return buildString {
            append(cached).append(" · ")
            if(input!=null && input>0 && ratio!=null && ratio in 0.0..100.0) {
                append(tokenUnit).append(' ').append(percent(ratio,1)).append(" (").append(read).append(')')
            } else append(read).append(' ').append(tokenUnit)
            val hit=s.cacheHitRequests
            val eligible=s.cacheEligibleRequests
            val requestRatio=s.cacheRequestPercent
            if(eligible in 1..s.requests && hit in 0..eligible && requestRatio!=null && requestRatio in 0.0..100.0) {
                append(" · ").append(tr("请求","Requests","Запросы")).append(' ')
                append(percent(requestRatio,1)).append(" ($hit/$eligible)")
            }
            if(partial)append(" · ").append(coverage(s.cacheSampleRequests,s.requests))
        }
    }

    private fun savingSummary(s:LiveStats):String {
        val tokens=s.savedTokens
        val reference=s.referenceSavedTokens
        val chars=s.savedCharacters
        return when {
            tokens!=null && reference!=null -> "$saved $tokens $tokenUnit  ·  $estimate ≈$reference $tokenUnit"
            tokens!=null -> "$saved $tokens $tokenUnit"
            reference!=null -> "$estimate ≈$reference $tokenUnit"
            chars!=null -> "$saved $chars $charUnit"
            else -> noBaseline
        }
    }

    fun secondary(s:LiveStats):String = buildString {
        append(savingSummary(s))
        val rate=speed(s)
        if(s.requests>0) {
            when {
                rate!=null -> append("  ·  ").append(decimal(rate,1)).append(' ').append(tokenRate)
                s.bytesPerSecond!=null -> append("  ·  ").append(decimal(s.bytesPerSecond,1)).append(" B/s")
            }
        }
    }

    fun footer(s:LiveStats):String = buildString {
        when {
            s.active>0 -> append(tr("进行中","In progress","В работе")).append("  ·  ")
            s.requests>0 && s.incomplete -> append(tr("回报未齐","Partial usage","Неполные данные")).append("  ·  ")
        }
        append(tr("费用以服务商账单为准","See provider bill for charges","Стоимость — по счёту поставщика"))
    }

    fun details(s:LiveStats):List<Pair<String,String>> = buildList {
        fun measured(value:Long?)=if(value==null)missing else number(value)
        add(tr("已回报 / 请求","Reported / requests","Отчётов / запросов") to "${s.reported} / ${s.requests}")
        add(tr("进行中","Active","В работе") to s.active.toString())
        add(tr("输入（含缓存）","Input incl. cache","Ввод с кешем") to measured(s.input))
        add(tr("输出","Output","Вывод") to measured(s.output))
        add(tr("本轮处理总量","Turn total","Всего за ответ") to measured(s.total))
        if(s.total==null && s.reportedTotal!=null && s.totalSampleRequests in 1..s.requests) {
            add("$reportedTotal · "+coverage(s.totalSampleRequests,s.requests) to number(s.reportedTotal))
        }
        add(tr("未命中缓存的输入","Uncached input","Ввод без кеша") to measured(s.uncachedInput))
        add(fresh to measured(s.uncachedInputAndOutput))
        add("$saved $tokenUnit" to measured(s.savedTokens))
        if(s.referenceSavedTokens!=null) add("$estimate $tokenUnit" to "≈${s.referenceSavedTokens}")
        if(s.savedCharacters!=null) add("$saved $charUnit" to number(s.savedCharacters))
        add(tr("少发 Token 比例","Token reduction","Сокращение токенов") to percent(s.savedPercent))
        if(s.cacheSampleRequests in 1 until s.requests) {
            add(tr("缓存回报覆盖","Cache coverage","Данные о кеше") to coverage(s.cacheSampleRequests,s.requests))
            add(tr("已回报样本输入","Sample input","Ввод в выборке") to measured(s.cacheSampleInput))
            add(tr("样本缓存命中","Sample cache hits","Из кеша в выборке") to measured(s.cacheSampleRead))
            add(tr("样本 Token 命中率","Sample token hit rate","Доля токенов из кеша в выборке") to percent(s.cacheSamplePercent))
        } else {
            add(cached to measured(s.cacheRead))
            add(tr("Token 命中率","Token hit rate","Доля токенов из кеша") to percent(s.cachePercent))
        }
        val eligible=s.cacheEligibleRequests
        val hit=s.cacheHitRequests
        val requestRate=if(eligible in 1..s.requests && hit in 0..eligible && s.cacheRequestPercent!=null)
            percent(s.cacheRequestPercent)+" ($hit/$eligible)" else missing
        add(tr("请求命中率","Request hit rate","Доля запросов с кешем") to requestRate)
        add(tr("缓存写入","Cache writes","Запись в кеш") to measured(s.cacheWrite))
        add(tr("收到的增量字节","Incremental bytes","Получено байт") to (number(s.bytes)+" B"))
        add((if(s.active>0)tr("近一秒","Last second","За секунду") else tr("平均字节速度","Mean byte rate","Средний поток")) to (decimal(s.bytesPerSecond,2)+" B/s"))
        add(tr("平均输出速度","Mean output rate","Скорость вывода") to (decimal(speed(s),2)+" "+tokenRate))
    }

    fun explanation(s:LiveStats):String=buildString {
        appendLine(tr("总量来自本轮及子请求的服务商回执，包含缓存读取。仅当回执齐全且一致时，才显示未缓存输入加输出。缓存命中仍可能计费。CLI 每次执行计一份回执。",
            "Totals use provider receipts for this turn and its subrequests, including cached input. Uncached input plus output requires complete, consistent receipts. Cache reads may be billed. Each CLI run counts once.",
            "Итог по отчётам поставщика включает подзапросы и кеш. Ввод без кеша и вывод суммируются только при полных и согласованных данных. Чтение кеша может тарифицироваться. Один запуск CLI даёт один отчёт."))
        if(s.incomplete || s.cacheSampleRequests in 1 until s.requests || s.totalSampleRequests in 1 until s.requests) {
            appendLine(tr("覆盖数表示提供该项数据的请求数占本轮请求数。缺失项不按零计算。",
                "Coverage shows requests reporting each metric out of all requests. Missing data is excluded.",
                "Охват показывает долю запросов с данными по показателю. Пропуски не считаются нулями."))
        }
        appendLine(tr("Token 命中率按缓存读取量除以对应输入量计算。请求命中率只看有输入且明确回报缓存的请求，其中读过缓存的算命中。",
            "Token hit rate divides cache reads by the corresponding input. Request hit rate counts requests with any cache read among requests reporting cache usage and positive input.",
            "Доля токенов из кеша считается от соответствующего ввода. Доля запросов с чтением кеша считается среди запросов с ненулевым вводом и известными данными о кеше."))
        appendLine(tr("压缩少发量按本地历史文本精简前后的差值计算。精确 Token 和比例只统计分词器匹配的片段，比例以这些片段的原始 Token 量为分母。字符数和缓存复用分开统计。",
            "Local history compression compares text before and after shortening. Exact token savings and percentages use only excerpts with matching tokenizers and their original counts. Characters and cache reuse are tracked separately.",
            "Сжатие истории измеряется локально до и после сокращения. Точные токены и проценты учитывают только фрагменты с подходящим токенизатором и их исходный объём. Символы и кеш учитываются отдельно."))
        if(s.referenceSavedTokens!=null)appendLine(tr("估算少发只针对分词器未知的片段，用 o200k_base 比较同一文本精简前后的 Token 数。估算值与精确值分列，实际用量以服务商回执为准。",
            "Where the model tokenizer is unknown, o200k_base compares the same text before and after compression. This estimate stays separate from exact counts. Provider receipts determine actual usage.",
            "При неизвестном токенизаторе o200k_base сравнивает тот же текст до и после сжатия. Оценка указана отдельно от точных данных. Фактический расход указан в отчёте поставщика."))
        append(tr("B/s 只计收到的模型增量 UTF-8 字节，运行中取近一秒，结束后取活跃期平均值。全部结束且输出计数齐全后，Token/s 为输出总数除以请求活跃时长，重叠时间只算一次。",
            "B/s counts UTF-8 model updates only, over the last second while running and averaged over active time when done. After all requests finish with output counts, tokens/s divides total output by active request time, counting overlap once.",
            "B/s — байты UTF-8 новых фрагментов модели за последнюю секунду, после завершения — среднее за активное время. Когда все запросы завершены и известен объём вывода, скорость равна общему выводу за активное время. Пересечения учитываются один раз."))
    }
}
