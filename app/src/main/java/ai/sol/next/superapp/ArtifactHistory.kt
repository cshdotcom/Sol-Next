package ai.sol.next.superapp

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** App-owned immutable file revisions. The directory is outside the published asset folders. */
class ArtifactHistory(private val managedRoot:File,private val historyRoot:File) {
    data class Revision(val id:String,val fileId:String,val name:String,val folder:String,val mime:String,
        val at:Long,val size:Long,val sha256:String,val source:String,val accepted:Boolean=false)
    data class Issue(val id:String,val reason:String)
    @Volatile var issues:List<Issue> = emptyList()
        private set
    private val limit=64L*1024*1024
    private fun directory()=historyRoot.apply { check(mkdirs() || isDirectory) }
    private fun owned(file:File):File {
        val root=managedRoot.canonicalFile
        val actual=file.canonicalFile
        require(actual.path.startsWith(root.path+File.separator) && actual.isFile) { "文件不在 Sol 成果目录内" }
        return actual
    }
    private fun path(id:String,ext:String):File {
        require(id.matches(Regex("[a-f0-9-]{36}")))
        val file=File(directory(),"$id.$ext")
        require(file.canonicalFile.parentFile==directory().canonicalFile)
        return file
    }
    fun hash(file:File):String = file.inputStream().use { stream ->
        val digest=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(65536)
        while(true) { val n=stream.read(buffer);if(n<0)break;digest.update(buffer,0,n) }
        digest.digest().joinToString(""){"%02x".format(it)}
    }
    @Synchronized fun save(fileId:String,file:File,folder:String,mime:String,source:String):Revision {
        val actual=owned(file)
        require(actual.length() in 0..limit) { "单个版本最多 64 MiB" }
        val bytes=directory().listFiles().orEmpty().filter { it.extension=="bin" }.sumOf { it.length() }
        require(bytes+actual.length()<=512L*1024*1024) { "版本空间已达 512 MiB，请先删除不需要的历史版本" }
        val id=UUID.randomUUID().toString();val target=path(id,"bin")
        try {
            val before=hash(actual)
            actual.inputStream().use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.flush()
                    // Commit content before durable metadata can refer to this revision.
                    output.fd.sync()
                }
            }
            val checksum=hash(target)
            check(checksum==before && hash(actual)==before) { "文件在保存期间改变，请重试" }
            val revision=Revision(id,fileId,actual.name,folder,mime,System.currentTimeMillis(),target.length(),checksum,source.take(360))
            write(revision)
            return revision
        } catch(t:Throwable) { target.delete();throw t }
    }
    private fun write(r:Revision) {
        val tmp=path(r.id,"tmp")
        FileOutputStream(tmp).use { stream ->
            DataOutputStream(stream).apply {
                writeInt(1);listOf(r.id,r.fileId,r.name,r.folder,r.mime).forEach(::writeUTF)
                writeLong(r.at);writeLong(r.size);writeUTF(r.sha256);writeUTF(r.source);writeBoolean(r.accepted);flush()
            }
            stream.fd.sync()
        }
        Files.move(tmp.toPath(),path(r.id,"meta").toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)
    }
    private fun read(file:File)=DataInputStream(file.inputStream()).use { d ->
        check(d.readInt()==1) { "不支持的版本记录" }
        Revision(d.readUTF(),d.readUTF(),d.readUTF(),d.readUTF(),d.readUTF(),d.readLong(),d.readLong(),d.readUTF(),d.readUTF(),d.readBoolean())
    }
    @Synchronized fun list(fileId:String?=null):List<Revision> {
        val failures=mutableListOf<Issue>()
        val valid=mutableListOf<Revision>()
        for(meta in directory().listFiles().orEmpty().filter { it.extension=="meta" }) {
            val id=meta.nameWithoutExtension
            try {
                val entry=read(path(id,"meta"))
                check(entry.id==id && entry.size in 0..limit) { "版本记录格式损坏" }
                if(fileId!=null && entry.fileId!=fileId) continue
                val content=path(id,"bin")
                check(content.isFile && content.length()==entry.size) { "版本内容缺失或长度异常" }
                valid+=entry
            } catch(e:Exception) {
                failures+=Issue(id,e.message?.take(160) ?: "版本记录不可读取")
            }
        }
        directory().listFiles().orEmpty().filter { it.extension=="bin" && !File(directory(),it.nameWithoutExtension+".meta").exists() }
            .forEach { failures+=Issue(it.nameWithoutExtension,"快照未完成登记，可清理残留内容") }
        issues=failures.toList()
        return valid.sortedByDescending { it.at }
    }
    /** Legacy versions have no owner field. New account archives live outside the legacy listing. */
    internal fun forAccount(uid:String?):ArtifactHistory {
        val scope=if(uid.isNullOrBlank()) "guest" else "uid/$uid"
        val key=MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString(""){"%02x".format(it)}
        return ArtifactHistory(managedRoot,File(historyRoot,"accounts/$key"))
    }
    @Synchronized fun verify(id:String):Revision {
        val r=read(path(id,"meta"))
        val file=path(id,"bin")
        check(r.id==id && r.size in 0..limit && file.isFile && file.length()==r.size &&
            !Files.isSymbolicLink(file.toPath()) && hash(file)==r.sha256) { "版本内容校验失败，未恢复" }
        return r
    }
    @Synchronized fun bytes(id:String):Pair<Revision,ByteArray> {
        val r=verify(id)
        return r to path(id,"bin").readBytes()
    }
    @Synchronized fun accept(id:String):Revision {
        val r=verify(id).copy(accepted=true);write(r);return r
    }
    @Synchronized internal fun compare(first:String,second:String):ArtifactComparison {
        require(first!=second)
        val a=verify(first)
        val b=verify(second)
        return ArtifactComparison.build(a,b) { revision ->
            // No binary or oversized file is materialized. Check the exact bytes used by the diff.
            val data=ByteArray(revision.size.toInt())
            DataInputStream(path(revision.id,"bin").inputStream()).use { it.readFully(data);check(it.read()==-1) }
            check(MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)}==revision.sha256)
            data
        }
    }
    /** Publish a new, fully written copy only after validation. Never replace a current document. */
    private fun publish(folder:String,prefix:String,ext:String,allowed:()->Boolean,write:(File)->Unit):File {
        require(folder in setOf("docs","images","videos","downloads","sandbox"))
        val dir=File(managedRoot,folder)
        check(dir.canonicalFile.parentFile==managedRoot.canonicalFile && (dir.isDirectory || dir.mkdirs()))
        val stage=File.createTempFile(".sol-", ".part",dir)
        try {
            write(stage)
            val target=File(dir,prefix+"_"+UUID.randomUUID()+".$ext")
            check(allowed())
            Files.move(stage.toPath(),target.toPath())
            return target
        } finally { stage.delete() }
    }
    @Synchronized internal fun restoreCopy(id:String,allowed:()->Boolean):File {
        check(allowed())
        val r=verify(id)
        val ext=r.name.substringAfterLast('.',"bin").lowercase().takeIf{it.matches(Regex("[a-z0-9]{1,10}"))} ?: "bin"
        return publish(r.folder,"Restored_"+r.id.take(8),ext,allowed) { tmp->
            path(id,"bin").inputStream().use { input-> tmp.outputStream().use { input.copyTo(it) } }
            check(tmp.length()==r.size && hash(tmp)==r.sha256)
        }
    }
    @Synchronized internal fun exportComparison(diff:ArtifactComparison,lang:String,allowed:()->Boolean):File {
        check(allowed() && verify(diff.a.id)==diff.a && verify(diff.b.id)==diff.b)
        return publish("docs","Comparison_"+diff.a.id.take(8)+"_"+diff.b.id.take(8),"txt",allowed) {
            it.writeText(diff.redactedReport(lang))
        }
    }
    @Synchronized fun remove(id:String):Boolean {
        // Address only this revision by its validated filename. Even unreadable metadata
        // or a previously deleted content file must be removable without touching other rows.
        val metadata=path(id,"meta");val content=path(id,"bin")
        check(metadata.exists() || content.exists()) { "该版本已经不存在" }
        val contentRemoved=!content.exists() || content.delete()
        val metadataRemoved=!metadata.exists() || metadata.delete()
        check(contentRemoved && metadataRemoved) { "版本未完全删除，请重试" }
        path(id,"tmp").delete()
        issues=issues.filterNot { it.id==id }
        return true
    }
}

/** Decimal totals by currency, with explicit row-level issues. No exchange-rate assumptions. */
object ExpenseCsvAudit {
    data class Audit(val rows:Int,val totals:Map<String,String>,val issues:List<String>) {
        fun report()=buildString {
            appendLine("报销表核对");appendLine("数据行 $rows")
            totals.forEach { (currency,total)->appendLine("$currency 合计 $total") }
            appendLine("核对项 ${issues.size}");issues.forEach { appendLine("• $it") }
            append("合计包含可解析金额及重复记录，需人工核对重复项。未核验票据真实性、税务规则或报销政策。")
        }
    }
    fun parse(text:String,forComparison:Boolean=false):List<List<String>> {
        require(text.length<=2_000_000) { "CSV 超过 2 MB 文本限制" }
        val rows=mutableListOf<List<String>>();val row=mutableListOf<String>();val cell=StringBuilder()
        var quoted=false;var closed=false;var i=0
        var fields=0
        fun field(){
            if(forComparison)require(++fields<=50000 && row.size<256)
            row+=cell.toString();cell.setLength(0);closed=false
        }
        fun finish(){field();if(forComparison || row.any { it.isNotBlank() })rows+=row.toList();row.clear()}
        val raw=text.removePrefix("\uFEFF")
        var inHeaderQuote=false
        val counts=mutableMapOf(',' to 0,';' to 0,'\t' to 0)
        for(c in raw.take(4096)) {
            if(c=='"')inHeaderQuote=!inHeaderQuote
            if(!inHeaderQuote) {
                if(c=='\n' || c=='\r')break
                if(c in counts)counts[c]=counts.getValue(c)+1
            }
        }
        val delimiter=counts.maxByOrNull { it.value }?.key ?: ','
        while(i<raw.length) {
            val c=raw[i++]
            if(quoted) {
                if(c=='"') { if(i<raw.length && raw[i]=='"'){cell.append('"');i++}else{quoted=false;closed=true} }
                else cell.append(c)
            } else when(c) {
                '"' -> { require(cell.isEmpty() && !closed) { "CSV 引号格式错误" };quoted=true }
                delimiter -> field()
                '\n' -> finish()
                '\r' -> { if(i<raw.length && raw[i]=='\n')i++;finish() }
                else -> { require(!closed || c.isWhitespace()) { "CSV 引号后有多余内容" };if(!closed)cell.append(c) }
            }
            require(rows.size<=10000) { "最多核对 10000 行" }
        }
        require(!quoted) { "CSV 引号未闭合" }
        if(cell.isNotEmpty() || row.isNotEmpty() || closed)finish()
        return rows
    }
    fun audit(text:String):Audit {
        val all=parse(text);require(all.size>=2) { "需要表头与至少一条记录" }
        fun normalizedHeader(value:String)=java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC)
            .trim().lowercase(java.util.Locale.ROOT).replace(Regex("[\\s_-]+")," ")
        val aliases=mapOf(
            "amount" to listOf("金额","报销金额","amount","expense amount","сумма","сумма расходов","montant","betrag","importe","monto","valor","importo"),
            "currency" to listOf("币种","currency","валюта","devise","währung","waehrung","moneda","moeda","valuta"),
            "date" to listOf("日期","date","дата","datum","fecha","data"),
            "invoice" to listOf("票据号","发票号","invoice","invoice id","invoice number","receipt id","номер счёта","номер счета","номер чека","номер документа","numéro de facture","numero de facture","n° facture","rechnungsnummer","belegnummer","número de factura","numero de factura","numero fattura")
        ).flatMap { (canonical,names)->names.map { normalizedHeader(it) to canonical } }.toMap()
        val head=all.first().map { normalizedHeader(it).let { h->aliases[h] ?: h } }
        require(head.all { it.isNotBlank() } && head.distinct().size==head.size) { "表头存在空列或重复列，请先确认字段" }
        fun column(vararg names:String)=head.indexOfFirst { h->names.any { name -> (aliases[normalizedHeader(name)] ?: normalizedHeader(name))==h } }
        val amount=column("金额","amount","报销金额");require(amount>=0) { "需要 金额 或 amount 列" }
        val currency=column("币种","currency");val invoice=column("发票号","票据号","invoice","invoice_id")
        val date=column("日期","date");val totals=linkedMapOf<String,java.math.BigDecimal>();val issues=mutableListOf<String>();val ids=mutableMapOf<String,Int>()
        val exact=mutableMapOf<List<String>,Int>()
        all.drop(1).forEachIndexed { offset,row ->
            val n=offset+2
            if(row.size!=head.size) { issues+="第 $n 行列数不匹配，未计入";return@forEachIndexed }
            val previous=exact.putIfAbsent(row,n);if(previous!=null)issues+="第 $n 行与第 $previous 行完全重复"
            val id=row.getOrNull(invoice).orEmpty().trim()
            if(id.isNotEmpty()) { val prior=ids.putIfAbsent(id,n);if(prior!=null)issues+="第 $n 行票据号与第 $prior 行重复" }
            val rawAmount=row[amount].trim()
            val numeric=rawAmount.removePrefix("￥").removePrefix("¥").trim()
            val normalized=if(Regex("[+-]?[0-9]{1,3}(,[0-9]{3}){1,3}(\\.[0-9]{1,2})?").matches(numeric)) numeric.replace(",","") else if(Regex("[+-]?[0-9]{1,12},[0-9]{1,2}").matches(numeric)) numeric.replace(',','.') else numeric
            val number=normalized.takeIf { Regex("[+-]?[0-9]{1,12}(\\.[0-9]{1,2})?").matches(it) }?.toBigDecimalOrNull()
            val unit=row.getOrNull(currency)?.trim()?.uppercase(java.util.Locale.ROOT).orEmpty().ifBlank{"未指定币种"}
            val conflictingUnit=rawAmount.startsWith("￥") && unit !in setOf("未指定币种","CNY","RMB","人民币","元")
            if(number==null || conflictingUnit)issues+="第 $n 行金额格式无效、超过两位小数或币种不一致，未计入"
            else {totals[unit]=(totals[unit] ?: java.math.BigDecimal.ZERO)+number;if(number.signum()<0)issues+="第 $n 行金额为负数，请核对退款或冲销"}
            if(date>=0 && runCatching { java.time.LocalDate.parse(row[date].trim()) }.isFailure)issues+="第 $n 行日期需使用 YYYY-MM-DD 格式"
        }
        if(currency<0)issues+="缺少币种列，未作汇率换算"
        if(invoice<0)issues+="缺少票据号列，仅能检查完全重复行"
        return Audit(all.size-1,totals.mapValues{it.value.setScale(2).toPlainString()},issues)
    }
}
