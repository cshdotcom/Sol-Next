package ai.sol.next.superapp

import java.math.BigDecimal
import java.time.Instant

/** Local deterministic comparison. No network, model calls or currency conversion. */
internal object WebPageComparison {
    data class Page(val source:String,val title:String,val at:Long,val text:String)
    data class Result(val common:List<String>,val onlyA:List<String>,val onlyB:List<String>,val numbers:List<String>)
    private val number=Regex("""^([^\d]{2,80}?)\s*[:：]?\s*(-?\d+(?:\.\d+)?)\s*([^\d]{0,16})$""")
    fun compare(a:Page,b:Page):Result {
        fun lines(p:Page)=p.text.lines().map {it.trim().replace(Regex("[ \\t]+")," ")}.filter {it.isNotEmpty()}.take(600).distinct()
        val left=lines(a);val right=lines(b);val ls=left.toSet();val rs=right.toSet()
        fun numeric(rows:List<String>)=rows.mapNotNull {line->number.matchEntire(line)?.let {
            Triple(it.groupValues[1].trim().trimEnd(':','：'),it.groupValues[3].trim(),it.groupValues[2].toBigDecimal())
        }}.groupBy {it.first to it.second}.filterValues {it.size==1}.mapValues {it.value.single().third}
        val na=numeric(left);val nb=numeric(right)
        val changes=na.mapNotNull {(key,value)->nb[key]?.takeIf {it.compareTo(value)!=0}?.let {next->
            "${key.first} · ${value.toPlainString()} → ${next.toPlainString()} ${key.second} · Δ ${(next-value).stripTrailingZeros().toPlainString()}"
        }}
        return Result(left.filter {it in rs},left.filter {it !in rs},right.filter {it !in ls},changes)
    }
    fun report(a:Page,b:Page,lang:String):String {
        fun tr(zh:String,en:String,ru:String)=when(lang){"ru"->ru;"en"->en;else->zh}
        val r=compare(a,b)
        return buildString {
            appendLine(tr("网页比较","Web page comparison","Сравнение страниц"))
            listOf("A" to a,"B" to b).forEach {(id,p)->appendLine("$id · ${p.title}\n${p.source}\n${Instant.ofEpochMilli(p.at)}\n")}
            appendLine(tr("仅比较手动采集的可见正文片段，最多 600 行。数值仅按唯一同名字段和相同单位匹配，不代表商品或报价完全相同。",
                "Compares manually captured visible excerpts, up to 600 lines. Numbers match only unique field names and identical units; products or offers may differ.",
                "Сравниваются вручную собранные видимые фрагменты, до 600 строк. Числа сопоставляются только по уникальным названиям и одинаковым единицам. Товары и предложения могут отличаться."))
            listOf(tr("共有内容","Common content","Общее") to r.common,tr("仅 A","Only A","Только A") to r.onlyA,
                tr("仅 B","Only B","Только B") to r.onlyB,tr("数值变化 B − A","Numeric changes B − A","Изменения чисел B − A") to r.numbers).forEach {(title,rows)->
                appendLine("\n$title · ${rows.size}");rows.forEach {appendLine("• $it")}
            }
        }
    }
    data class Failure(val source:String,val title:String,val at:Long,val reason:String)
    data class Research(val pages:List<Page>,val failures:List<Failure>)
    fun researchReport(research:Research,lang:String):String {
        fun tr(zh:String,en:String,ru:String)=when(lang){"ru"->ru;"en"->en;else->zh}
        val pages=research.pages.take(12)
        fun rows(p:Page)=p.text.lines().map {it.trim()}.filter(String::isNotEmpty).take(600).distinct()
        val all=pages.map(::rows)
        val common=if(all.size>1)all.first().filter {line->all.drop(1).all {line in it}} else emptyList()
        val field=Regex("""^([^:：]{2,80})[:：]\s*(.{1,220})$""")
        val maps=all.map {lines->lines.mapNotNull {line->field.matchEntire(line)?.let {it.groupValues[1].trim() to it.groupValues[2].trim()}}
            .groupBy {it.first}.filterValues {it.size==1}.mapValues {it.value.single().second}}
        val keys=maps.flatMap {it.keys}.distinct().filter {key->maps.count {key in it}>1 && maps.mapNotNull {it[key]}.distinct().size>1}.take(60)
        return buildString {
            appendLine(tr("多页面研究报告","Multi-page research report","Исследование нескольких страниц"))
            appendLine(tr("已采集 ${pages.size} 页；未采集 ${research.failures.size} 页。","Captured ${pages.size}; unavailable ${research.failures.size}.","Собрано ${pages.size}; недоступно ${research.failures.size}."))
            appendLine(tr("本机对照，不调用模型。仅比较实际摘录；相同字段不等于相同商品，缺项不等于不存在。","Local comparison, without a model. Excerpts only; matching labels do not establish identical products. Missing data is unknown.","Локальное сравнение без модели. Только собранные фрагменты. Одинаковые поля не гарантируют одинаковый товар; отсутствие данных означает неизвестность."))
            if(pages.size<2)appendLine(tr("有效页面不足两页，尚不能跨页比较。","Fewer than two valid pages; cross-page comparison is unavailable.","Меньше двух доступных страниц: сравнение пока невозможно."))
            appendLine("\n"+tr("来源与采集时间","Sources and capture times","Источники и время сбора"))
            pages.forEachIndexed {i,p->appendLine("P${i+1} · ${p.title}\n${p.source}\n${Instant.ofEpochMilli(p.at)}")}
            appendLine("\n"+tr("共同摘录","Common excerpts","Общие фрагменты"));common.take(40).forEach {appendLine("• $it")}
            appendLine("\n"+tr("同名唯一字段差异","Differences in unique matching fields","Различия уникальных совпадающих полей"))
            keys.forEach {key->appendLine(key+" · "+maps.mapIndexed {i,m->"P${i+1}: ${m[key] ?: "—"}"}.joinToString(" | "))}
            pages.indices.drop(1).forEach {i->
                val numeric=compare(pages.first(),pages[i]).numbers.take(40)
                if(numeric.isNotEmpty()){appendLine("P1 → P${i+1}");numeric.forEach {appendLine(it)}}
            }
            pages.forEachIndexed {i,p->
                appendLine("\nP${i+1} · "+tr("独有摘录","Unique excerpts","Уникальные фрагменты"))
                all[i].filter {line->all.filterIndexed {j,_->j!=i}.none {line in it}}.take(30).forEach {appendLine("• $it")}
                appendLine(tr("采集证据片段","Captured evidence excerpt","Собранный фрагмент"));appendLine(p.text.take(6000))
            }
            if(research.failures.isNotEmpty())appendLine("\n"+tr("未完成项（其他页面仍保留）","Unavailable pages (other results retained)","Недоступные страницы (остальные результаты сохранены)"))
            research.failures.forEach {failure->appendLine("${failure.title} · ${failure.source} · ${Instant.ofEpochMilli(failure.at)} · "+
                tr("未能核验页面来源或正文，请加载完成后重试。","Page source or text could not be verified. Retry after loading.","Источник или текст не подтвержден. Повторите после загрузки.")+" [${failure.reason}]")}
        }
    }

}
