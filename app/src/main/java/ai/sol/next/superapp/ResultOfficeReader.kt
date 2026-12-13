package ai.sol.next.superapp

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.util.zip.ZipFile
import java.util.Locale

/** Read only known OOXML parts. No archive extraction, macros, remote relationships or calculation. */
internal object ResultOfficeReader {
    data class Sheet(val path:String,val name:String)
    data class Content(val paragraphs:List<String> = emptyList(),val grid:List<List<String>> = emptyList(),
        val sheets:List<Sheet> = emptyList(),val limited:Boolean=false)
    private const val MAX_PART=4*1024*1024
    private const val MAX_CHARS=600000
    private val sheetPath=Regex("xl/worksheets/sheet[0-9]{1,7}\\.xml")
    private val ref=Regex("([A-Z]{1,3})([1-9][0-9]{0,6})")
    private fun XmlPullParser.attr(key:String):String?=(0 until attributeCount)
        .firstOrNull {getAttributeName(it)==key}?.let {getAttributeValue(it)}

    private fun ZipFile.scan(createParser:()->XmlPullParser,name:String,visit:(XmlPullParser,String,Boolean)->Unit) {
        val entry=getEntry(name) ?: return
        require(entry.size in 1..MAX_PART.toLong())
        val bytes=ByteArray(entry.size.toInt())
        getInputStream(entry).buffered().use {
            java.io.DataInputStream(it).readFully(bytes)
            require(it.read()==-1)
        }
        val text=Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        require(!text.contains("<!DOCTYPE",true) && !text.contains("<!ENTITY",true) && '\u0000' !in text)
        val parser=createParser()
        parser.setInput(StringReader(text))
        var count=0
        while(true) {
            val event=parser.next()
            if(event==XmlPullParser.END_DOCUMENT)break
            require(++count<=400000 && parser.depth<=100)
            if(event==XmlPullParser.START_TAG || event==XmlPullParser.END_TAG)
                visit(parser,parser.name,event==XmlPullParser.START_TAG)
        }
    }
    fun read(file:File,docx:Boolean,sheet:Int=0,createParser:()->XmlPullParser={
        XmlPullParserFactory.newInstance().apply {isNamespaceAware=true}.newPullParser()
    }):Content {
        require(file.isFile && file.length() in 1..20L*1024*1024)
        return ZipFile(file).use {zip->
            require(zip.size()<=4096)
            val entries=zip.entries().asSequence().map {it.name}.toList()
            require(entries.distinct().size==entries.size)
            if(docx) {
                val paragraphs=mutableListOf<String>()
                var p:StringBuilder?=null
                var total=0
                var limited=false
                zip.scan(createParser,"word/document.xml") {xml,tag,open->
                    when {
                        tag=="p" && open->p=StringBuilder()
                        tag=="p" && !open->{
                            val line=p?.toString().orEmpty()
                            if(line.isNotBlank()) {
                                total+=line.length
                                if(total<=MAX_CHARS && paragraphs.size<6000)paragraphs+=line else limited=true
                            }
                            p=null
                        }
                        tag=="t" && open->p?.append(xml.nextText())
                        tag=="tab" && open->p?.append('\t')
                        open && tag in setOf("br","cr")->p?.append('\n')
                    }
                }
                require(paragraphs.isNotEmpty())
                return@use Content(paragraphs=paragraphs,limited=limited)
            }
            val paths=entries.filter {sheetPath.matches(it)}.sortedBy {it.substringAfterLast("sheet").substringBefore('.').toInt()}
            require(paths.isNotEmpty())
            val rel=mutableMapOf<String,String>()
            zip.scan(createParser,"xl/_rels/workbook.xml.rels") {xml,tag,open->
                if(open && tag=="Relationship" && xml.attr("TargetMode")!="External"){
                    val raw=xml.attr("Target").orEmpty()
                    val path=if(raw.startsWith("/"))raw.drop(1) else "xl/$raw"
                    if(path in paths)rel[xml.attr("Id").orEmpty()]=path
                }
            }
            val sheets=mutableListOf<Sheet>()
            zip.scan(createParser,"xl/workbook.xml") {xml,tag,open->
                if(open && tag=="sheet")rel[xml.attr("id")]?.let {path->
                    if(xml.attr("state") !in setOf("hidden","veryHidden"))
                        sheets+=Sheet(path,xml.attr("name")?.take(80) ?: path.substringAfterLast('/'))
                }
            }
            if(rel.isEmpty())paths.forEach {sheets+=Sheet(it,it.substringAfterLast('/'))}
            require(sheet in sheets.indices && sheets.size<=64)
            val shared=mutableListOf<String>()
            var str=StringBuilder()
            var phonetic=false
            zip.scan(createParser,"xl/sharedStrings.xml") {xml,tag,open->
                when {
                    tag=="si" && open->str=StringBuilder()
                    tag=="rPh"->phonetic=open
                    tag=="t" && open && !phonetic->str.append(xml.nextText())
                    tag=="si" && !open->{require(shared.size<80000);shared+=str.toString()}
                }
            }
            val cells=mutableMapOf<Pair<Int,Int>,String>()
            var row=0;var column=0;var kind="";var formula:String?=null
            var inline=StringBuilder();var value="";var total=0;var limited=false
            var maxR=0;var maxC=0;var inCell=false
            zip.scan(createParser,sheets[sheet].path) {xml,tag,open->
                when {
                    open && tag=="row"->{row=xml.attr("r")?.toIntOrNull() ?: row+1;column=0}
                    open && tag=="c"->{
                        inCell=true;kind=xml.attr("t").orEmpty();inline=StringBuilder();value="";formula=null
                        val addr=xml.attr("r")
                        if(addr==null)column++ else {
                            val parts=requireNotNull(ref.matchEntire(addr.uppercase(Locale.ROOT)))
                            row=parts.groupValues[2].toInt()
                            column=parts.groupValues[1].fold(0){acc,ch->acc*26+(ch-'A'+1)}
                        }
                    }
                    inCell && open && tag=="f"->formula=xml.nextText()
                    inCell && open && tag=="v"->value=xml.nextText()
                    inCell && tag=="rPh"->phonetic=open
                    inCell && open && tag=="t" && !phonetic->inline.append(xml.nextText())
                    inCell && !open && tag=="c"->{
                        inCell=false
                        val text=when {
                            formula!=null->"="+formula.orEmpty().ifBlank {"ƒx"}
                            kind=="s"->shared[value.trim().toInt()]
                            kind=="inlineStr"->inline.toString()
                            kind=="b"->if(value=="1")"TRUE" else "FALSE"
                            else->value
                        }
                        if(text.isNotEmpty()) {
                            if(row !in 1..500 || column !in 1..64 || text.length>MAX_CHARS-total)limited=true
                            else {
                                total+=text.length
                                cells[row to column]=text
                                maxR=maxOf(maxR,row);maxC=maxOf(maxC,column)
                            }
                        }
                    }
                }
            }
            Content(grid=List(maxR){r->List(maxC){c->cells[(r+1) to (c+1)].orEmpty()}},sheets=sheets,limited=limited)
        }
    }

    fun column(index:Int):String {
        var n=index+1;var result=""
        while(n>0){n--;result=('A'+n%26)+result;n/=26}
        return result
    }
    private val number=Regex("-[0-9]{1,16}(\\.[0-9]+)?")
    fun csv(grid:List<List<String>>):String="\uFEFF"+grid.joinToString("\r\n") {row->
        row.joinToString(",") {raw->
            val visible=raw.dropWhile {it.isWhitespace() || it.isISOControl() || it.category==CharCategory.FORMAT}
            val escaped=if(visible.firstOrNull() in listOf('=','+','-','@','＝','＋','－','＠') && !number.matches(raw))"'$raw" else raw
            "\""+escaped.replace("\"","\"\"")+"\""
        }
    }
}
