package ai.sol.next.superapp

import org.junit.Assert.*
import org.junit.Test

class ReceiptReviewTest {
    private fun row(id:String="a")=ReceiptReview.Row(id=id,fileId="file-$id",source="receipt.png",sha256="hash-$id")
    @Test fun candidatesNeverApproveAndAmbiguityStaysBlank() {
        val r=ReceiptReview.candidates(row(),"合计 ￥123.40\n2026年12月13日\n发票号码 12345678")
        assertEquals("123.40",r.amount);assertEquals("CNY",r.currency);assertEquals("2026-12-13",r.date)
        assertEquals("12345678",r.invoice);assertFalse(r.reviewed)
        assertEquals("",ReceiptReview.candidates(row(),"Total 10.00 USD\nTotal 20.00 USD").amount)
    }
    @Test fun amountTokensAreNotTruncatedAtThousandsOrParsedFromSubtotals() {
        fun read(line:String)=ReceiptReview.candidates(row(),line).amount
        assertEquals("1234.56",read("TOTAL USD 1,234.56"))
        assertEquals("1234.56",read("Total 1.234,56 EUR"))
        assertEquals("1234.56",read("Итого 1\u202f234,56 RUB"))
        assertEquals("",read("Total 1,234"))
        assertEquals("",read("Total 123,4,5.67"))
        assertEquals("55.30",read("Subtotal USD 44.35\nTotal USD 55.30"))
    }
    @Test fun invalidOrUnreviewedRowsCannotExport() {
        assertThrows(IllegalArgumentException::class.java){ReceiptReview.csv(listOf(row()))}
        assertFalse(ReceiptReview.valid(row().copy(amount="1.00",currency="USD",date="2026-02-30")))
    }
    @Test fun duplicatesRequireExplicitExclusion() {
        val a=row().copy(amount="12.30",currency="USD",date="2026-12-13",invoice="INV1",reviewed=true)
        val b=a.copy(id="b",fileId="b")
        assertEquals(setOf("a","b"),ReceiptReview.duplicates(listOf(a,b)))
        assertThrows(IllegalArgumentException::class.java){ReceiptReview.csv(listOf(a,b))}
        val csv=ReceiptReview.csv(listOf(a,b.copy(excluded=true)))
        assertEquals("12.30",ExpenseCsvAudit.audit(csv).totals["USD"])
        assertTrue(ReceiptReview.evidence(listOf(a,b.copy(excluded=true))).contains("excluded=true"))
    }
    @Test fun negativeRefundRemainsNumericAndSourceFormulaIsEscaped() {
        val a=row().copy(source="=malicious()",amount="-5.00",currency="EUR",date="2026-12-13",reviewed=true)
        val csv=ReceiptReview.csv(listOf(a))
        assertTrue(csv.contains("'=malicious()"));assertEquals("-5.00",ExpenseCsvAudit.audit(csv).totals["EUR"])
    }
}
