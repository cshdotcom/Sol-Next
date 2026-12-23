// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeAttachmentTextTest {
    private fun archive(vararg entries: Pair<String, String>, charset: java.nio.charset.Charset = Charsets.UTF_8): ByteArray =
        ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                for ((path, xml) in entries) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(xml.toByteArray(charset))
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun document(contents: String) = "word/document.xml" to
        """<w:document xmlns:w="urn:word"><w:body>$contents</w:body></w:document>"""

    private fun slide(text: String, extra: String = "") =
        """<p:sld xmlns:p="urn:ppt" xmlns:a="urn:drawing" $extra><p:cSld><p:sp>
            <a:p><a:r><a:t>$text</a:t></a:r></a:p></p:sp></p:cSld></p:sld>"""

    private fun sheet(cells: String) =
        """<worksheet><sheetData><row>$cells</row></sheetData></worksheet>"""

    @Test fun wordKeepsRunSpacingAndLineBreaksWithoutDeletedHiddenOrOtherParts() {
        val file = archive(
            "word/comments.xml" to "<comments><t>private</t></comments>",
            document("""
                <w:p><w:r><w:t>甲 &amp; </w:t></w:r><w:r><w:t>乙</w:t><w:tab/><w:t>丙</w:t></w:r>
                <w:del><w:r><w:t>deleted</w:t></w:r></w:del>
                <w:r><w:rPr><w:vanish/></w:rPr><w:t>hidden</w:t></w:r></w:p>
                <w:p><w:r><w:instrText>command</w:instrText><w:t>丁</w:t><w:br/><w:t>戊</w:t></w:r></w:p>
            """)
        )
        assertEquals("甲 & 乙\t丙\n丁\n戊", OfficeAttachmentText.read(file, "docx"))
    }

    @Test fun presentationUsesRelationshipOrderAndSkipsHiddenOrUnlistedSlides() {
        val file = archive(
            "ppt/slides/slide1.xml" to slide("一"),
            "ppt/slides/slide2.xml" to slide("二"),
            "ppt/slides/slide3.xml" to slide("三", """show="0""""),
            "ppt/slides/slide4.xml" to slide("unlisted"),
            "ppt/presentation.xml" to """<presentation xmlns:r="urn:rels"><sldIdLst>
                <sldId id="789" r:id="x"/><sldId id="456" r:id="z"/><sldId id="123" r:id="y"/>
                </sldIdLst></presentation>""",
            "ppt/_rels/presentation.xml.rels" to """<Relationships>
                <Relationship Id="y" Target="/ppt/slides/slide1.xml"/>
                <Relationship Id="z" Target="slides/slide3.xml"/>
                <Relationship Id="x" Target="slides/slide2.xml"/></Relationships>"""
        )
        assertEquals("二\n一", OfficeAttachmentText.read(file, "pptx"))
    }

    @Test fun slideNumbersAreNumericWhenNoPresentationIndexExists() {
        val file = archive(
            "ppt/slides/slide10.xml" to slide("十"),
            "ppt/slides/slide2.xml" to slide("二"),
            "ppt/notesSlides/notesSlide2.xml" to slide("private")
        )
        assertEquals("二\n十", OfficeAttachmentText.read(file, "pptx"))
    }

    @Test fun hiddenShapesDoNotHideSiblingsOrLeakTheirText() {
        val file = archive("ppt/slides/slide1.xml" to """
            <sld><cSld><spTree>
                <sp><nvSpPr><cNvPr hidden="1"/></nvSpPr><p><t>hidden</t></p></sp>
                <sp><p><t>visible</t></p></sp>
            </spTree></cSld></sld>
        """.trimIndent())
        assertEquals("visible", OfficeAttachmentText.read(file, "pptx"))
    }

    @Test fun workbookResolvesSharedRichAndInlineTextAndUsesOnlyCachedValueOfFormula() {
        val file = archive(
            "xl/workbook.xml" to """<workbook xmlns:r="urn:r"><sheets>
                <sheet state="veryHidden" r:id="h"/><sheet r:id="a"/><sheet r:id="b"/>
                <sheet r:id="c"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships>
                <Relationship Id="a" Target="worksheets/sheet3.xml"/>
                <Relationship Id="b" Target="/xl/worksheets/sheet1.xml"/>
                <Relationship Id="h" Target="worksheets/sheet2.xml"/>
                <Relationship Id="c" TargetMode="External" Target="worksheets/sheet4.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to """<sst><si/><si><r><t>订</t></r><rPh><t>phonetic</t></rPh>
                <r><t>单</t></r></si><si><t>unused</t></si></sst>""",
            "xl/worksheets/sheet1.xml" to sheet("<c><f>SUM(B2:C2)</f><v>42</v></c>"),
            "xl/worksheets/sheet2.xml" to sheet("<c><v>hidden</v></c>"),
            "xl/worksheets/sheet4.xml" to sheet("<c><v>external</v></c>"),
            "xl/worksheets/sheet3.xml" to """<worksheet><cols><col min="2" max="3" hidden="1"/></cols>
                <sheetData><row hidden="true"><c><v>private</v></c></row>
                <row><c r="A2" t="s"><v>1</v></c><c><v>hidden</v></c><c r="C2"><v>hidden</v></c>
                <c r="D2" t="inlineStr"><is><t>已</t><r><t>付</t></r></is></c>
                <c t="b"><v>1</v></c></row></sheetData></worksheet>"""
        )
        assertEquals("订单\t已付\tTRUE\n42", OfficeAttachmentText.read(file, "xlsx"))
    }

    @Test fun unsupportedCorruptBlankOrUnresolvedContentYieldsNoText() {
        val valid = archive(document("<w:p><w:t>ok</w:t></w:p>"))
        assertNull(OfficeAttachmentText.read(valid, "doc"))
        assertNull(OfficeAttachmentText.read(valid, "pptx"))
        assertNull(OfficeAttachmentText.read(byteArrayOf(1, 2, 3), "xlsx"))
        assertNull(OfficeAttachmentText.read(archive(document("<w:p><w:t>broken")), "docx"))
        assertNull(OfficeAttachmentText.read(archive(document("<w:t>  </w:t>")), "docx"))
        val missing = archive("xl/worksheets/sheet1.xml" to sheet("""<c t="s"><v>7</v></c>"""))
        assertNull(OfficeAttachmentText.read(missing, "xlsx"))
        val emptyBoolean = archive("xl/worksheets/sheet1.xml" to sheet("""<c t="b"/>"""))
        assertNull(OfficeAttachmentText.read(emptyBoolean, "xlsx"))
    }

    @Test fun xmlWithDoctypeNamedEntityOrExcessiveDepthIsRejected() {
        val body = document("<w:t>ok</w:t>").second
        val dtd = """<!DOCTYPE document [<!ENTITY x SYSTEM "https://example.invalid/ignored">]>"""
        for (unsafe in listOf(dtd + body, "<!ENTITY x 'injected'>" + body, "\u0000" + body)) {
            assertNull(OfficeAttachmentText.read(archive("word/document.xml" to unsafe), "docx"))
        }
        val deep = archive(document("<w:p>".repeat(130) + "<w:t>ok</w:t>" + "</w:p>".repeat(130)))
        assertNull(OfficeAttachmentText.read(deep, "docx"))
        val attrs = (1..129).joinToString(" ") { "a$it='1'" }
        assertNull(OfficeAttachmentText.read(archive(document("<w:t $attrs>ok</w:t>")), "docx"))
    }

    @Test fun utf16UsesSameValidationAsUtf8() {
        val word = document("<w:t>你好 🚀</w:t>")
        val valid = archive(word, charset = Charsets.UTF_16)
        assertEquals("你好 🚀", OfficeAttachmentText.read(valid, "docx"))
        val blocked = archive(word.first to "<!DOCTYPE document>${word.second}", charset = Charsets.UTF_16)
        assertNull(OfficeAttachmentText.read(blocked, "docx"))
    }

    @Test fun inputAndActualCumulativeExpansionAreLimitedEvenForIgnoredParts() {
        val valid = archive(document("<w:t>ok</w:t>"))
        assertNull(OfficeAttachmentText.read(valid.copyOf(5 * 1024 * 1024 + 1), "docx"))
        val ignored = "a".repeat(6 * 1024 * 1024)
        val over = archive(document("<w:t>ok</w:t>"), "media/a" to ignored, "media/b" to ignored)
        assertTrue(over.size < 100_000)
        assertNull(OfficeAttachmentText.read(over, "docx"))
    }

    @Test fun exactLimitKeptAndLongerTextMarkedInsideLimitWithoutSplittingEmoji() {
        fun preview(value: String) = OfficeAttachmentText.read(
            archive(document("<w:p><w:t>$value</w:t></w:p>")), "docx"
        )!!
        val exact = "甲".repeat(50_000)
        assertEquals(exact, preview(exact))
        val marker = "\n[内容过长，已截断]"
        val long = preview("甲".repeat(50_000 - marker.length - 1) + "🚀".repeat(20))
        assertTrue(long.length <= 50_000)
        assertTrue(long.endsWith(marker))
        assertFalse(long.removeSuffix(marker).last().isHighSurrogate())
    }

    @Test fun repeatedSharedStringsCannotExpandTheOutputPastItsBudget() {
        val file = archive(
            "xl/sharedStrings.xml" to "<sst><si><t>${"A".repeat(25_000)}</t></si></sst>",
            "xl/worksheets/sheet1.xml" to sheet("""<c t="s"><v>0</v></c>""".repeat(5000))
        )
        val value = OfficeAttachmentText.read(file, "xlsx")!!
        assertEquals(50_000, value.length)
        assertTrue(value.endsWith("[内容过长，已截断]"))
    }
}
