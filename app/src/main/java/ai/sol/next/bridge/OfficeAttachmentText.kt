// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/** Bounded local OOXML preview. Never open links, evaluate formulas or extract files. */
internal object OfficeAttachmentText {
    private const val MAX_FILE = 5 * 1024 * 1024
    private const val MAX_EXPANDED = 12 * 1024 * 1024
    private const val MAX_CHARS = 50_000
    private const val TRUNCATED = "\n[内容过长，已截断]"
    private val sheet = Regex("xl/worksheets/sheet([0-9]{1,7})\\.xml")
    private val slide = Regex("ppt/slides/slide([0-9]{1,7})\\.xml")

    fun read(data: ByteArray, extension: String): String? {
        if (data.size !in 1..MAX_FILE || extension !in setOf("docx", "xlsx", "pptx")) return null
        val out = Preview()
        return try {
            val parts = parts(data, extension)
            when (extension) {
                "docx" -> paragraphs(parts["word/document.xml"] ?: return null, out, word = true)
                "pptx" -> ordered(parts, excel = false).forEach { paragraphs(it, out, word = false) }
                "xlsx" -> {
                    val shared = sharedStrings(parts["xl/sharedStrings.xml"])
                    ordered(parts, excel = true).forEach { worksheet(it, shared, out) }
                }
            }
            out.finish(truncated = false)
        } catch (_: Preview.Full) {
            out.finish(truncated = true)
        } catch (_: Exception) {
            null
        }
    }

    private class Preview {
        class Full : SAXException("Preview character limit reached")
        private val text = StringBuilder()
        private var separator = ""

        fun line() { separator = "\n" }
        fun cell() { separator = "\t" }
        fun add(value: String) {
            if (value.isEmpty()) return
            if (text.isNotEmpty()) text.append(separator)
            separator = ""
            val count = (MAX_CHARS - text.length).coerceAtLeast(0).coerceAtMost(value.length)
            text.append(value, 0, count)
            if (count < value.length) throw Full()
        }

        fun finish(truncated: Boolean): String? {
            if (truncated) {
                text.setLength(MAX_CHARS - TRUNCATED.length)
                if (text.last().isHighSurrogate()) text.setLength(text.length - 1)
            }
            val value = text.toString().trim().ifEmpty { return null }
            return if (truncated) value + TRUNCATED else value
        }
    }

    private fun parts(data: ByteArray, extension: String): Map<String, ByteArray> {
        val found = mutableMapOf<String, ByteArray>()
        val names = mutableSetOf<String>()
        var remaining = MAX_EXPANDED
        val buffer = ByteArray(8192)
        ZipInputStream(data.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                require(names.size < 4096 && names.add(name) && entry.size <= remaining)
                val keep = when (extension) {
                    "docx" -> name == "word/document.xml"
                    "pptx" -> name == "ppt/presentation.xml" || name == "ppt/_rels/presentation.xml.rels" ||
                        slide.matches(name)
                    else -> name == "xl/workbook.xml" || name == "xl/_rels/workbook.xml.rels" ||
                        name == "xl/sharedStrings.xml" || sheet.matches(name)
                }
                val saved = if (keep) ByteArrayOutputStream() else null
                // Even ignored media and entries with unknown sizes must count toward the budget.
                while (true) {
                    val count = zip.read(buffer, 0, minOf(buffer.size, remaining + 1))
                    if (count < 0) break
                    require(count in 1..remaining)
                    remaining -= count
                    saved?.write(buffer, 0, count)
                }
                if (saved != null) found[name] = saved.toByteArray()
            }
        }
        return found
    }

    private fun scan(bytes: ByteArray, root: String, tag: (PartReader, Boolean) -> Unit) {
        // Parse precisely the checked characters. A declared encoding cannot reinterpret the input.
        val xml = if (bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))) {
            Charsets.UTF_16.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } else {
            bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        }
        require('\u0000' !in xml && !xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true))
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        factory.newSAXParser().parse(InputSource(StringReader(xml)), PartReader(root, tag))
    }

    /** SAX delivers long text in chunks, so a single cell cannot allocate an unbounded token. */
    private class PartReader(val root: String, val tag: (PartReader, Boolean) -> Unit) : DefaultHandler() {
        private var attributes: Attributes? = null
        private var elements = 0
        private var inText = false
        private val content = StringBuilder()
        var depth = 0
            private set
        var name = ""
            private set
        val text: String get() = content.toString()

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw SAXException("External entities are not allowed")

        override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
            require(!inText && ++elements <= 500_000 && ++depth <= 128 && attrs.length <= 128)
            require(depth != 1 || localName == root)
            name = localName
            attributes = attrs
            inText = name == "t" || name == "v"
            if (inText) content.clear()
            tag(this, true)
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inText && content.length <= MAX_CHARS) {
                content.append(ch, start, minOf(length, MAX_CHARS + 1 - content.length))
            }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            name = localName
            attributes = null
            tag(this, false)
            inText = false
            depth--
        }

        fun attr(key: String, qualified: Boolean = false): String? {
            val attrs = attributes ?: return null
            for (i in 0 until attrs.length) {
                if (attrs.getLocalName(i) == key && (!qualified || !attrs.getURI(i).isNullOrEmpty())) {
                    return attrs.getValue(i)
                }
            }
            return null
        }
    }

    private fun String?.enabled() = this == "1" || this == "true" || this == "on"
    private fun String?.disabled() = this == "0" || this == "false" || this == "off"

    /** Respect the author's order. Only local, known part names may be resolved. */
    private fun ordered(parts: Map<String, ByteArray>, excel: Boolean): List<ByteArray> {
        val pattern = if (excel) sheet else slide
        val folder = if (excel) "xl" else "ppt"
        val root = if (excel) "workbook" else "presentation"
        val manifest = parts["$folder/$root.xml"] ?: return parts.keys.filter(pattern::matches)
            .sortedBy { pattern.matchEntire(it)!!.groupValues[1].toInt() }.map(parts::getValue)
        val relationships = parts["$folder/_rels/$root.xml.rels"]
        val byId = mutableMapOf<String, String>()
        if (relationships != null) scan(relationships, "Relationships") { p, open ->
            if (open && p.name == "Relationship" && (p.attr("TargetMode") ?: "Internal") == "Internal") {
                val id = p.attr("Id") ?: return@scan
                val path = p.attr("Target") ?: return@scan
                val key = if (path.startsWith('/')) path.drop(1) else "$folder/${path.removePrefix("./")}"
                if (pattern.matches(key) && key in parts) {
                    require(byId.size < 4096 && byId.put(id, key) == null)
                }
            }
        }
        val paths = linkedSetOf<String>()
        scan(manifest, root) { p, open ->
            if (!open || p.name != (if (excel) "sheet" else "sldId")) return@scan
            if (excel && (p.attr("state") ?: "visible") != "visible") return@scan
            val id = p.attr("id", qualified = true) ?: p.attr("id")
            val path = if (relationships != null) byId[id] else {
                val index = if (excel) p.attr("sheetId") else id?.removePrefix("rId")
                if (excel) "xl/worksheets/sheet$index.xml" else "ppt/slides/slide$index.xml"
            }
            if (path != null && path in parts && pattern.matches(path)) paths += path
        }
        return paths.map(parts::getValue)
    }

    private fun paragraphs(bytes: ByteArray, out: Preview, word: Boolean) {
        var inBody = !word
        var skip = 0
        scan(bytes, if (word) "document" else "sld") { p, open ->
            if (skip != 0) {
                if (!open && p.depth == skip) skip = 0
                return@scan
            }
            when {
                word && p.name == "body" -> inBody = open
                !inBody -> Unit
                !open && p.name == "t" -> out.add(p.text)
                !open -> if (p.name == "p" || p.name == "tr") out.line()
                !word && p.depth == 1 && p.attr("show").disabled() -> skip = 1
                p.name == "del" || p.name == "moveFrom" || p.name == "Fallback" || p.name == "tabs" ||
                    p.name == "extLst" -> skip = p.depth
                (p.name == "vanish" && !p.attr("val").disabled()) ||
                    (p.name == "cNvPr" && p.attr("hidden").enabled()) -> skip = maxOf(1, p.depth - 2)
                p.name == "tab" -> out.add("\t")
                p.name == "br" || p.name == "cr" -> out.add("\n")
            }
        }
        out.line()
    }

    private fun sharedStrings(bytes: ByteArray?): List<String> {
        if (bytes == null) return emptyList()
        val values = mutableListOf<String>()
        val value = StringBuilder()
        var phonetic = false
        scan(bytes, "sst") { p, open ->
            when {
                p.name == "rPh" -> phonetic = open
                !open && p.name == "t" && !phonetic && value.length <= MAX_CHARS -> value.append(p.text)
                !open && p.name == "si" -> {
                    require(values.size < 200_000)
                    values += value.toString()
                    value.clear()
                }
            }
        }
        return values
    }

    private fun worksheet(bytes: ByteArray, shared: List<String>, out: Preview) {
        // Difference array keeps even overlapping hidden-column ranges linear in the XML size.
        val hidden = IntArray(16_386)
        var columnsReady = false
        var column = 0
        var rowVisible = false
        var kind: String? = null
        var phonetic = false
        val value = StringBuilder()
        scan(bytes, "worksheet") { p, open ->
            when {
                open && p.name == "col" && !columnsReady && p.attr("hidden").enabled() -> {
                    val first = requireNotNull(p.attr("min")?.toIntOrNull())
                    val last = requireNotNull(p.attr("max")?.toIntOrNull())
                    require(first in 1..16_384 && last in first..16_384)
                    hidden[first]++
                    hidden[last + 1]--
                }
                p.name == "row" -> {
                    if (!columnsReady) {
                        for (i in 1..16_384) hidden[i] += hidden[i - 1]
                        columnsReady = true
                    }
                    column = 0
                    rowVisible = open && !p.attr("hidden").enabled()
                    if (!open) out.line()
                }
                !rowVisible -> Unit
                open && p.name == "c" -> {
                    val address = p.attr("r")
                    column = if (address == null) column + 1 else address.take(4).takeWhile { it in 'A'..'Z' }
                        .fold(0) { n, c -> n * 26 + (c - 'A') + 1 }
                    require(column in 1..16_384)
                    kind = if (hidden[column] == 0) p.attr("t").orEmpty() else null
                    value.clear()
                }
                kind == null -> Unit
                p.name == "rPh" -> phonetic = open
                !open && (p.name == "v" || (kind == "inlineStr" && p.name == "t" && !phonetic)) &&
                    value.length <= MAX_CHARS -> value.append(p.text)
                !open && p.name == "c" -> {
                    val raw = value.toString()
                    val text = when (kind) {
                        "s" -> raw.trim().toIntOrNull()?.let(shared::getOrNull).orEmpty()
                        "b" -> when {
                            raw.trim().enabled() -> "TRUE"
                            raw.trim().disabled() -> "FALSE"
                            else -> ""
                        }
                        else -> raw
                    }
                    if (text.isNotEmpty()) {
                        out.add(text)
                        out.cell()
                    }
                    kind = null
                }
            }
        }
        out.line()
    }
}
