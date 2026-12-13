package ai.sol.next.superapp

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class ArtifactHistoryTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun immutableVersionsRetainProvenanceAndAcceptanceAfterReload() {
        val root=temp.newFolder("files");val history=temp.newFolder("history")
        val file=File(root,"report.csv").apply { writeText("金额,币种\n12.10,CNY\n") }
        val store=ArtifactHistory(root,history)
        val first=store.save("f1",file,"docs","text/csv","用户选择的票据表")
        file.writeText("金额,币种\n22.20,CNY\n")
        val second=store.save("f1",file,"docs","text/csv","人工修订")
        store.accept(first.id)
        val reloaded=ArtifactHistory(root,history)
        assertEquals(2,reloaded.list("f1").size)
        assertTrue(reloaded.list("f1").single { it.id==first.id }.accepted)
        assertTrue(reloaded.bytes(first.id).second.decodeToString().contains("12.10"))
        assertTrue(reloaded.bytes(second.id).second.decodeToString().contains("22.20"))
        assertEquals("用户选择的票据表",reloaded.bytes(first.id).first.source)
        reloaded.remove(first.id)
        assertEquals(1,reloaded.list().size)
        assertTrue(file.readText().contains("22.20"))
    }
    @Test fun outsideFilesAndCorruptSnapshotsCannotBeRestoredOrAccepted() {
        val root=temp.newFolder("files");val archive=temp.newFolder("versions")
        val store=ArtifactHistory(root,archive)
        val outside=temp.newFile("outside.txt").apply{writeText("private")}
        assertThrows(IllegalArgumentException::class.java){store.save("outside",outside,"docs","text/plain","")}
        val file=File(root,"safe.txt").apply{writeText("safe")}
        val r=store.save("f",file,"docs","text/plain","")
        File(archive,r.id+".bin").writeText("evil")
        assertThrows(IllegalStateException::class.java){store.bytes(r.id)}
        assertThrows(IllegalStateException::class.java){store.accept(r.id)}
        assertThrows(IllegalArgumentException::class.java){store.bytes("../../outside.txt")}
        assertEquals("safe",file.readText())
    }
    @Test fun oneBrokenMetadataOrMissingContentDoesNotHideOtherFiles() {
        val root=temp.newFolder("files");val archive=temp.newFolder("versions")
        val store=ArtifactHistory(root,archive)
        val first=File(root,"a.txt").apply{writeText("first")}
        val second=File(root,"b.txt").apply{writeText("second")}
        val good=store.save("a",first,"docs","text/plain","first source")
        val bad=store.save("b",second,"docs","text/plain","second source")
        File(archive,bad.id+".meta").writeBytes(byteArrayOf(0))
        assertEquals(listOf(good.id),store.list("a").map{it.id})
        assertEquals(listOf(bad.id),store.issues.map{it.id})
        store.remove(bad.id)
        assertEquals(listOf(good.id),store.list().map{it.id})
        assertTrue(store.issues.isEmpty())
        val orphan=store.save("b",second,"docs","text/plain","")
        File(archive,orphan.id+".bin").delete()
        assertEquals(listOf(good.id),store.list().map{it.id})
        assertEquals(listOf(orphan.id),store.issues.map{it.id})
        store.remove(orphan.id)
        assertTrue(store.issues.isEmpty())
        val unfinished=java.util.UUID.randomUUID().toString()
        File(archive,unfinished+".bin").writeText("incomplete registration")
        assertEquals(listOf(good.id),store.list().map{it.id})
        assertEquals(listOf(unfinished),store.issues.map{it.id})
        store.remove(unfinished)
        assertEquals(listOf(good.id),store.list().map{it.id})
        assertTrue(store.issues.isEmpty())
        assertEquals("first",store.bytes(good.id).second.decodeToString())
        assertEquals("first",first.readText())
        assertEquals("second",second.readText())
    }

    @Test fun quotedCsvTotalsUseDecimalsSeparateCurrenciesAndReportDuplicates() {
        val text="票据号,日期,金额,币种,备注\r\nA,2026-12-01,0.10,CNY,\"出差,餐饮\"\r\nA,2026-12-01,0.20,CNY,重复\r\nB,wrong,4.50,USD,外币\r\nC,2026-12-01,1.234,CNY,错误"
        val audit=ExpenseCsvAudit.audit(text)
        assertEquals("0.30",audit.totals["CNY"])
        assertEquals("4.50",audit.totals["USD"])
        assertTrue(audit.issues.any{"票据号" in it})
        assertTrue(audit.issues.any{"日期" in it})
        assertTrue(audit.issues.any{"两位" in it})
        assertEquals(4,audit.rows)
    }
    @Test fun localizedHeadersResolveToUniqueCanonicalColumns() {
        for(header in listOf("сумма,валюта,дата,номер чека","montant,devise,date,numéro de facture","Betrag,Währung,Datum,Rechnungsnummer","importe,moneda,fecha,número de factura")) {
            val audit=ExpenseCsvAudit.audit(header+"\n12.50,EUR,2026-12-31,A")
            assertEquals(mapOf("EUR" to "12.50"),audit.totals)
            assertTrue(audit.issues.isEmpty())
        }
        assertEquals(mapOf("EUR" to "12.50"),ExpenseCsvAudit.audit("сумма;валюта;дата;номер чека\n12,50;EUR;2026-12-31;A").totals)
        assertThrows(IllegalArgumentException::class.java){ExpenseCsvAudit.audit("amount,сумма\n1,2")}
    }

    @Test fun malformedAndAmbiguousTablesDoNotProduceConfidentTotals() {
        assertThrows(IllegalArgumentException::class.java){ExpenseCsvAudit.audit("项目,内容\nA,B")}
        assertThrows(IllegalArgumentException::class.java){ExpenseCsvAudit.audit("金额,币种\n\"3.00,CNY")}
        assertThrows(IllegalArgumentException::class.java){ExpenseCsvAudit.audit("金额,金额\n1,2")}
        val scientific=ExpenseCsvAudit.audit("金额,币种\n1e999999,CNY\n￥10.00,USD\n\"1,000.01\",CNY")
        assertEquals(mapOf("CNY" to "1000.01"),scientific.totals)
        val r=ExpenseCsvAudit.audit("金额,币种\n1.00,CNY,多列\n3.10,CNY")
        assertEquals("3.10",r.totals["CNY"])
        assertTrue(r.issues.any{"列数" in it})
        assertEquals(listOf(listOf("a","b"),listOf("x\ny","a\"b")),ExpenseCsvAudit.parse("a,b\n\"x\ny\",\"a\"\"b\""))
    }
}
