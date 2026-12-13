package ai.sol.next.superapp

import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResultOfficeReaderTest {
    private fun readDocument(file:java.io.File,docx:Boolean,sheet:Int=0)=ResultOfficeReader.read(file,docx,sheet){
        org.kxml2.io.KXmlParser().apply { setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES,true) }
    }
    @get:Rule val folder=TemporaryFolder()
    private fun archive(vararg parts:Pair<String,String>)=folder.newFile().apply {
        ZipOutputStream(outputStream()).use {zip->for((name,text) in parts) {
            zip.putNextEntry(ZipEntry(name));zip.write(text.toByteArray());zip.closeEntry()
        }}
    }
    @Test fun readsRealParagraphsAndRuns() {
        val doc=archive("word/document.xml" to """<w:document xmlns:w="urn:word"><w:body><w:p><w:r><w:t>第一</w:t><w:t>段</w:t></w:r></w:p>
            <w:p><w:r><w:t>Second</w:t><w:br/><w:t>line</w:t></w:r></w:p></w:body></w:document>""")
        assertEquals(listOf("第一段","Second\nline"),readDocument(doc,true).paragraphs)
    }
    @Test fun preservesSparseCellsAndSheetOrderButNeverEvaluatesFormulas() {
        val book=archive(
            "xl/workbook.xml" to """<workbook xmlns:r="urn:rels"><sheets><sheet name="Costs" r:id="r2"/><sheet name="Итого" r:id="r1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="r1" Target="worksheets/sheet1.xml"/><Relationship Id="r2" Target="worksheets/sheet2.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to "<sst><si><t>Name</t></si></sst>",
            "xl/worksheets/sheet2.xml" to """<worksheet><row r="1"><c r="A1" t="s"><v>0</v></c><c r="C1"><f>2+3</f><v>5</v></c></row></worksheet>""",
            "xl/worksheets/sheet1.xml" to """<worksheet><row r="2"><c r="B2" t="inlineStr"><is><t>two</t></is></c></row></worksheet>""")
        val first=readDocument(book,false)
        assertEquals("Costs",first.sheets.first().name)
        assertEquals(listOf("Name","","=2+3"),first.grid.single())
        assertEquals("two",readDocument(book,false,1).grid[1][1])
        assertTrue("'=2+3" in ResultOfficeReader.csv(first.grid))
        assertEquals("BL",ResultOfficeReader.column(63))
    }
    @Test fun neutralizesSpreadsheetPrefixes() {
        val csv=ResultOfficeReader.csv(listOf(listOf("\t+cmd","-4.30","@user","a,\"b")))
        assertEquals("\uFEFF\"'\t+cmd\",\"-4.30\",\"'@user\",\"a,\"\"b\"",csv)
    }
    @Test fun rejectsDtdAndAvoidsExtremeGridAllocation() {
        val bad=archive("word/document.xml" to """<!DOCTYPE test><p><t>hello</t></p>""")
        assertThrows(IllegalArgumentException::class.java){readDocument(bad,true)}
        val sparse=archive("xl/worksheets/sheet1.xml" to """<worksheet><row><c r="XFD1048576"><v>1</v></c></row></worksheet>""")
        val result=readDocument(sparse,false)
        assertTrue(result.limited && result.grid.isEmpty())
    }
}
