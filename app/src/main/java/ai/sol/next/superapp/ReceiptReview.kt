package ai.sol.next.superapp

import java.time.LocalDate
import java.util.UUID

/** OCR values are candidates only. Every included row needs explicit user review. */
internal object ReceiptReview {
    data class Row(val id:String=UUID.randomUUID().toString(),val fileId:String="",val source:String,
        val sha256:String="",val page:Int=1,val pages:Int=1,val raw:String="",val amount:String="",val currency:String="",
        val date:String="",val invoice:String="",val reviewed:Boolean=false,val excluded:Boolean=false,val error:String="")
    private val amountPattern=Regex("""(?:价税合计|小写|实付|合计|总计|(?<![A-Za-z])total|amount due|итого|сумма)[^0-9\n-]{0,20}(-?[0-9]+(?:[., '\u00a0\u202f][0-9]+)*)(?![.,][0-9])""",RegexOption.IGNORE_CASE)
    private fun normalizeAmount(input:String):String? {
        val number=input.removePrefix("-")
        val at=number.indexOfLast{it=='.'||it==','}
        val hasFraction=at>=0 && number.length-at in 2..3
        val whole=if(hasFraction)number.take(at) else number
        val fraction=if(hasFraction)number.drop(at+1) else ""
        if(!fraction.all { it.isDigit() })return null
        val group=whole.firstOrNull{!it.isDigit()}
        if(group!=null) {
            if(hasFraction && group==number[at])return null
            if(!hasFraction && (group==','||group=='.') && whole.count{it==group}==1)return null
            val parts=whole.split(group)
            if(parts.first().length !in 1..3 || parts.drop(1).any{it.length!=3} || parts.any{!it.all(Char::isDigit)})return null
        }
        val digits=whole.filter(Char::isDigit)
        if(digits.length !in 1..12)return null
        return (if(input.startsWith("-"))"-" else "")+digits+if(hasFraction)".$fraction" else ""
    }
    fun candidates(source:Row,text:String):Row {
        val amounts=amountPattern.findAll(text).map {normalizeAmount(it.groupValues[1])}.distinct().toList()
        val dates=Regex("(20[0-9]{2})[-年/.]([0-9]{1,2})[-月/.]([0-9]{1,2})日?").findAll(text).mapNotNull {
            runCatching{LocalDate.of(it.groupValues[1].toInt(),it.groupValues[2].toInt(),it.groupValues[3].toInt()).toString()}.getOrNull()
        }.distinct().toList()
        val ids=Regex("(?i)(?:发票号码|发票号|票据号|invoice\\s*(?:number|no\\.?|id)|receipt\\s*(?:no\\.?|id)|номер\\s*(?:чека|сч[её]та))[ :：#]*([A-Z0-9-]{4,40})").findAll(text).map {it.groupValues[1]}.distinct().toList()
        val units=listOf("CNY","USD","EUR","RUB","JPY","GBP").filter {Regex("\\b$it\\b",RegexOption.IGNORE_CASE).containsMatchIn(text)}.toMutableList()
        if(Regex("人民币|RMB|￥").containsMatchIn(text))units+="CNY"
        return source.copy(raw=text.take(32000),amount=amounts.singleOrNull().orEmpty(),date=dates.singleOrNull().orEmpty(),
            invoice=ids.singleOrNull().orEmpty(),currency=units.distinct().singleOrNull().orEmpty(),reviewed=false)
    }
    fun valid(r:Row)=Regex("-?[0-9]{1,12}(\\.[0-9]{1,2})?").matches(r.amount.trim()) &&
        Regex("[A-Z]{3}").matches(r.currency.trim()) && runCatching {LocalDate.parse(r.date.trim())}.isSuccess
    fun duplicates(rows:List<Row>):Set<String> {
        val active=rows.filterNot {it.excluded};val found=mutableSetOf<String>()
        listOf(active.filter {it.sha256.isNotBlank()}.groupBy {it.sha256+"/"+it.page},
            active.filter {it.invoice.isNotBlank()}.groupBy {it.invoice.trim().uppercase(java.util.Locale.ROOT)}).forEach {groups->
            groups.values.filter {it.size>1}.forEach {group->found+=group.map {it.id}}
        }
        return found
    }
    private fun cell(value:String):String {
        val safe=if(value.firstOrNull() in listOf('=','+','@','-'))"'$value" else value
        return "\""+safe.replace("\"","\"\"")+"\""
    }
    fun csv(rows:List<Row>):String {
        val keep=rows.filterNot {it.excluded}
        require(keep.isNotEmpty() && keep.all {it.reviewed && valid(it)} && duplicates(rows).isEmpty())
        return "\uFEFFamount,currency,date,invoice,source,sha256,page\r\n"+keep.joinToString("\r\n") {
            // Amount is validated numeric syntax, so a refund stays numeric for the audit.
            listOf(it.amount.trim(),cell(it.currency.trim()),cell(it.date.trim()),cell(it.invoice.trim()),cell(it.source),cell(it.sha256),it.page.toString()).joinToString(",")
        }+"\r\n"
    }
    fun evidence(rows:List<Row>)=rows.joinToString("\n\n---\n\n") {
        "${it.source}\nfile=${it.fileId}\nSHA-256=${it.sha256}\npage=${it.page}/${it.pages}\nreviewed=${it.reviewed}; excluded=${it.excluded}\n"+
            "amount=${it.amount}; currency=${it.currency}; date=${it.date}; invoice=${it.invoice}\nerror=${it.error}\n\nOCR candidate text\n${it.raw}"
    }
}
