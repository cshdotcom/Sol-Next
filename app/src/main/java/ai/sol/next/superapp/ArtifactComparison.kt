package ai.sol.next.superapp

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Instant

internal fun diffLabel(lang:String,zh:String,en:String,ru:String)=when(lang){"en"->en;"ru"->ru;else->zh}

internal class ArtifactComparison private constructor(
    val a:ArtifactHistory.Revision, val b:ArtifactHistory.Revision,
    val mode:Mode, val edits:List<Edit> = emptyList(), val total:Int=0,
    val positional:Boolean=false,
) {
    enum class Mode { SAME, TEXT, CSV, BINARY, LARGE, INVALID }
    data class Edit(val oldRow:Int?,val newRow:Int?,val column:Int?,val before:String?,val after:String?) {
        val marker get()=when {before==null->"+";after==null->"−";else->"Δ"}
        fun location():String = buildString {
            append(marker)
            fun side(name:String,r:Int?) {
                if(r==null)return
                append("  ").append(name).append(" · ").append(r)
                if(column!=null)append(" [").append(column).append("]")
            }
            side("A",oldRow);side("B",newRow)
        }
    }
    fun summary(lang:String):String {
        fun tr(z:String,e:String,r:String)=diffLabel(lang,z,e,r)
        return when(mode) {
            Mode.SAME->tr("两个版本内容完全相同","Identical file contents","Содержимое файлов совпадает")
            Mode.BINARY->tr("格式不同或为二进制，仅核对文件信息","Binary or mixed formats. Metadata only.","Разные форматы или двоичные данные. Только сведения о файлах.")
            Mode.LARGE->tr("超出对照上限，仅核对文件信息","Comparison limit exceeded. Metadata only.","Превышен предел сравнения. Только сведения о файлах.")
            Mode.INVALID->tr("无法解析 UTF-8 或 CSV，仅核对文件信息","Invalid UTF-8 or CSV. Metadata only.","Некорректный UTF-8 или CSV. Только сведения о файлах.")
            Mode.CSV,Mode.TEXT->buildString {
                append(if(mode==Mode.CSV)tr("CSV 记录 [列]","CSV record [column]","Запись CSV [столбец]") else tr("文本行","Text lines","Строки текста"))
                append("  ·  ").append(tr("变化 $total 项","Changes — $total","Изменений — $total"))
                if(total==0)appendLine("\n"+tr("内容值一致，文件编码标记、换行或格式有差异。","Values match. Encoding marks, line endings or formatting differ.","Значения совпадают. Отличается форматирование, BOM или переносы строк."))
                if(total>edits.size)append("\n"+tr("仅列出前 ${edits.size} 项。","First ${edits.size} changes shown.","Первые ${edits.size} изменений."))
                if(positional)append("\n"+tr("差异较大，按位置对照。","Large change, compared by position.","Большой объём изменений. Сравнение по позиции."))
            }
        }
    }
    fun privacy(lang:String)=diffLabel(lang,
        "报告仅含版本编号、时间、字节数、指纹和变动位置，不含文件名、备注及正文。",
        "Report includes only revision IDs, times, byte counts, hashes and change locations. Names, notes and values are omitted.",
        "В отчете только номера версий, время, размер, хеши и позиции изменений. Имена, заметки и содержимое исключены.")
    fun redactedReport(lang:String)=buildString {
        appendLine(diffLabel(lang,"版本对照","Version comparison","Сравнение версий"))
        appendLine(privacy(lang))
        for((key,r) in listOf("A" to a,"B" to b)){
            appendLine("\n$key  ${r.id}  ·  ${Instant.ofEpochMilli(r.at)}  ·  ${r.size} B")
            appendLine("SHA-256  ${r.sha256}")
        }
        appendLine("\n"+summary(lang))
        edits.forEach {appendLine(it.location())}
    }
    companion object {
        private const val MAX_BYTES=512*1024L
        private const val MAX_ROWS=10000
        private const val MAX_DETAILS=250
        private fun format(r:ArtifactHistory.Revision)=when(r.name.substringAfterLast('.',"").lowercase()) {
            "csv"->Mode.CSV
            "txt","md","markdown"->Mode.TEXT
            else->Mode.BINARY
        }
        internal fun build(a:ArtifactHistory.Revision,b:ArtifactHistory.Revision,read:(ArtifactHistory.Revision)->ByteArray):ArtifactComparison {
            if(a.sha256==b.sha256)return ArtifactComparison(a,b,Mode.SAME)
            val mode=format(a)
            if(mode!=format(b) || mode==Mode.BINARY)return ArtifactComparison(a,b,Mode.BINARY)
            if(maxOf(a.size,b.size)>MAX_BYTES)return ArtifactComparison(a,b,Mode.LARGE)
            fun rows(rev:ArtifactHistory.Revision):List<List<String>> {
                val raw=Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(read(rev))).toString().removePrefix("\uFEFF")
                require('\u0000' !in raw)
                if(raw.count { it=='\n' }>MAX_ROWS || raw.count { it=='\r' }>MAX_ROWS)throw TooLarge()
                val rows=if(mode==Mode.CSV) ExpenseCsvAudit.parse(raw,forComparison=true) else raw.lines().map {listOf(it)}
                if(rows.size>MAX_ROWS)throw TooLarge()
                return rows
            }
            val left:List<List<String>>
            val right:List<List<String>>
            try {left=rows(a);right=rows(b)}
            catch(_:TooLarge){return ArtifactComparison(a,b,Mode.LARGE)}
            catch(_:CharacterCodingException){return ArtifactComparison(a,b,Mode.INVALID)}
            catch(_:IllegalArgumentException){return ArtifactComparison(a,b,Mode.INVALID)}

            var total=0
            val edits=mutableListOf<Edit>()
            fun row(i:Int?,j:Int?) {
                val x=i?.let {left[it]};val y=j?.let {right[it]}
                for(k in 0 until maxOf(x?.size ?: 0,y?.size ?: 0)){
                    val old=x?.getOrNull(k);val new=y?.getOrNull(k)
                    if(old==new)continue
                    total++
                    if(edits.size<MAX_DETAILS)edits+=Edit(i?.plus(1),j?.plus(1),if(mode==Mode.CSV)k+1 else null,old,new)
                }
            }
            // Trim common ends first. Intern complete rows before LCS to bound work even on long lines.
            var start=0;var endA=left.size;var endB=right.size
            while(start<minOf(endA,endB) && left[start]==right[start])start++
            while(endA>start && endB>start && left[endA-1]==right[endB-1]){endA--;endB--}
            val n=endA-start;val m=endB-start
            var i=start;var j=start
            fun span(x:Int,y:Int) {
                while(i<x || j<y)row(if(i<x)i++ else null,if(j<y)j++ else null)
            }
            val positional=n.toLong()*m>1_000_000
            if(!positional && n>0 && m>0) {
                val ids=HashMap<List<String>,Int>()
                val aa=IntArray(n){ids.getOrPut(left[start+it]){ids.size}}
                val bb=IntArray(m){ids.getOrPut(right[start+it]){ids.size}}
                val dp=Array(n+1){IntArray(m+1)}
                for(x in n-1 downTo 0)for(y in m-1 downTo 0)
                    dp[x][y]=if(aa[x]==bb[y])dp[x+1][y+1]+1 else maxOf(dp[x+1][y],dp[x][y+1])
                var x=0;var y=0
                while(x<n && y<m) {
                    if(aa[x]==bb[y]){span(start+x,start+y);i++;j++;x++;y++}
                    else if(dp[x+1][y]>=dp[x][y+1])x++ else y++
                }
            }
            span(endA,endB)
            return ArtifactComparison(a,b,mode,edits,total,positional)
        }
        private class TooLarge:Exception()
    }
}
