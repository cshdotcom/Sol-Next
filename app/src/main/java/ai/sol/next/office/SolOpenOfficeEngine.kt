/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Zero-Bloat Self-Developed Office Suite)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.office

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.Period
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

data class SlideItem(
    val title: String,
    val bullets: List<String>,
    val notes: String = "",
)

enum class PptThemeStyle(
    val id: String,
    val labelZh: String,
    val bgHex: String,
    val accentHex: String,
    val titleHex: String,
    val bodyHex: String,
) {
    BUSINESS_BLUE(
        id = "business_blue",
        labelZh = "曜蓝商务",
        bgHex = "F8FAFC",
        accentHex = "1A73E8",
        titleHex = "0F172A",
        bodyHex = "334155",
    ),
    ACADEMIC_INK(
        id = "academic_ink",
        labelZh = "松烟学术",
        bgHex = "F4F6F4",
        accentHex = "2D5A4A",
        titleHex = "142620",
        bodyHex = "374B44",
    ),
    WARM_PAPER(
        id = "warm_paper",
        labelZh = "晨曦暖纸",
        bgHex = "FFFBF2",
        accentHex = "D97706",
        titleHex = "292524",
        bodyHex = "57534E",
    ),
    MIDNIGHT_TECH(
        id = "midnight_tech",
        labelZh = "极夜科技",
        bgHex = "0B1120",
        accentHex = "38BDF8",
        titleHex = "F8FAFC",
        bodyHex = "CBD5E1",
    ),
    CELADON_MINIMAL(
        id = "celadon_minimal",
        labelZh = "青瓷极简",
        bgHex = "F2F8F7",
        accentHex = "0F766E",
        titleHex = "134E4A",
        bodyHex = "3F6260",
    ),
    ;

    val isDarkCanvas: Boolean
        get() = this == MIDNIGHT_TECH

    val footerHex: String
        get() = if (isDarkCanvas) "94A3B8" else "64748B"

    companion object {
        fun fromId(id: String): PptThemeStyle =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) } ?: BUSINESS_BLUE
    }
}

data class WpsStatus(
    val installed: Boolean,
    val packageName: String,
    val labelZh: String,
)

enum class OfficeDocKind(
    val ext: String,
    val labelZh: String,
    val mimeType: String,
) {
    DOCX("docx", "文档", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    XLSX("xlsx", "表格", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    PPTX("pptx", "演示", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    PDF("pdf", "PDF", "application/pdf"),
    CSV("csv", "CSV", "text/csv"),
    MARKDOWN("md", "Markdown", "text/markdown"),
    TEXT("txt", "文本", "text/plain"),
    ;

    companion object {
        fun fromFileName(name: String): OfficeDocKind {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return entries.firstOrNull { it.ext == ext } ?: TEXT
        }
    }
}

data class OfficeDocMeta(
    val file: File,
    val name: String,
    val kind: OfficeDocKind,
    val sizeBytes: Long,
    val lastModified: Long,
)

data class ExportedOfficeFile(
    val file: File,
    val kind: OfficeDocKind,
    val downloadsPath: String,
)

data class ImportedDocument(
    val file: File,
    val name: String,
    val kind: OfficeDocKind,
    val docTitle: String = "",
    val docText: String = "",
    val sheetGrid: List<List<String>>? = null,
    val slides: List<SlideItem>? = null,
)

data class ReloadedDocument(
    val file: File,
    val kind: OfficeDocKind,
    val updatedFromWps: Boolean,
    val docTitle: String = "",
    val docText: String = "",
    val sheetGrid: List<List<String>>? = null,
    val slides: List<SlideItem>? = null,
)

/**
 * True Directed Acyclic Graph (DAG) dependency engine for Sol Next Spreadsheets.
 *
 * - Extracts explicit cell (`A1`, `$B$2`) & range (`B2:D10`) references into `dependsOn` / `dependedBy`.
 * - Runs **Kahn's Topological Sort** to compute exact stack-safe evaluation order (`topoOrder`).
 * - Runs iterative **Kosaraju SCC** on Kahn's remainder to pinpoint exact circular reference cycles (`cycleCells`),
 *   then topologically orders downstream non-cycle nodes (`postCycleOrder`) so every cell resolves in linear time.
 */
class SolSpreadsheetDag(
    val dependsOn: Map<Pair<Int, Int>, Set<Pair<Int, Int>>>,
    val dependedBy: Map<Pair<Int, Int>, Set<Pair<Int, Int>>>,
    val formulaCells: Set<Pair<Int, Int>>,
    val topoOrder: List<Pair<Int, Int>>,
    val cycleCells: Set<Pair<Int, Int>>,
    val postCycleOrder: List<Pair<Int, Int>> = emptyList(),
) {
    val hasCycles: Boolean
        get() = cycleCells.isNotEmpty()

    val edgeCount: Int
        get() = dependsOn.values.sumOf { it.size }

    /**
     * Returns all transitive downstream formula dependents of `(row, col)` (including `(row, col)` itself
     * if it is a formula cell) sorted strictly in topological evaluation order.
     */
    fun transitiveDependents(row: Int, col: Int): List<Pair<Int, Int>> {
        val root = row to col
        val visited = LinkedHashSet<Pair<Int, Int>>()
        val queue = ArrayDeque<Pair<Int, Int>>()
        if (root in formulaCells) {
            visited.add(root)
        }
        dependedBy[root]?.forEach { dep ->
            if (dep in formulaCells && visited.add(dep)) {
                queue.addLast(dep)
            }
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            dependedBy[cur]?.forEach { next ->
                if (next in formulaCells && visited.add(next)) {
                    queue.addLast(next)
                }
            }
        }
        if (visited.isEmpty()) return emptyList()
        val rankMap = HashMap<Pair<Int, Int>, Int>(topoOrder.size + cycleCells.size + postCycleOrder.size)
        var rank = 0
        for (cell in topoOrder) rankMap[cell] = rank++
        for (cell in cycleCells) rankMap[cell] = rank++
        for (cell in postCycleOrder) rankMap[cell] = rank++
        return visited.sortedBy { rankMap[it] ?: Int.MAX_VALUE }
    }

    companion object {
        fun build(
            grid: List<List<String>>,
            dependencyExtractor: (String) -> Set<Pair<Int, Int>>,
        ): SolSpreadsheetDag {
            val formulaCells = LinkedHashSet<Pair<Int, Int>>()
            val dependsOn = LinkedHashMap<Pair<Int, Int>, Set<Pair<Int, Int>>>()
            val dependedByMutable = LinkedHashMap<Pair<Int, Int>, LinkedHashSet<Pair<Int, Int>>>()

            grid.forEachIndexed { rIdx, row ->
                row.forEachIndexed { cIdx, raw ->
                    val trimmed = raw.trim()
                    if (trimmed.startsWith("=")) {
                        val node = rIdx to cIdx
                        formulaCells.add(node)
                        val deps = dependencyExtractor(trimmed.substring(1))
                        dependsOn[node] = deps
                        for (dep in deps) {
                            dependedByMutable.getOrPut(dep) { LinkedHashSet() }.add(node)
                        }
                    }
                }
            }

            if (formulaCells.isEmpty()) {
                return SolSpreadsheetDag(
                    dependsOn = emptyMap(),
                    dependedBy = emptyMap(),
                    formulaCells = emptySet(),
                    topoOrder = emptyList(),
                    cycleCells = emptySet(),
                    postCycleOrder = emptyList(),
                )
            }

            // Stage 1: Kahn's Topological Sort over formula nodes (edge: dependency -> dependent)
            val inDegree = HashMap<Pair<Int, Int>, Int>(formulaCells.size)
            val queue = ArrayDeque<Pair<Int, Int>>()
            val orderedFormulas = formulaCells.sortedWith(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))
            for (node in orderedFormulas) {
                val deg = dependsOn[node]?.count { it in formulaCells } ?: 0
                inDegree[node] = deg
                if (deg == 0) {
                    queue.addLast(node)
                }
            }

            val topoOrder = ArrayList<Pair<Int, Int>>(formulaCells.size)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                topoOrder.add(cur)
                dependedByMutable[cur]?.forEach { dependent ->
                    if (dependent in formulaCells) {
                        val nextDeg = (inDegree[dependent] ?: 0) - 1
                        inDegree[dependent] = nextDeg
                        if (nextDeg == 0) {
                            queue.addLast(dependent)
                        }
                    }
                }
            }

            if (topoOrder.size == formulaCells.size) {
                return SolSpreadsheetDag(
                    dependsOn = dependsOn,
                    dependedBy = dependedByMutable,
                    formulaCells = formulaCells,
                    topoOrder = topoOrder,
                    cycleCells = emptySet(),
                    postCycleOrder = emptyList(),
                )
            }

            // Stage 2: Exact Circular Reference Cycle Isolation via Iterative Kosaraju SCC (stack-safe)
            val topoSet = topoOrder.toHashSet()
            val remaining = LinkedHashSet<Pair<Int, Int>>()
            for (node in orderedFormulas) {
                if (node !in topoSet) remaining.add(node)
            }

            // Pass 1 (iterative DFS on forward edges: dep -> dependent within remaining)
            val visited1 = HashSet<Pair<Int, Int>>(remaining.size)
            val finishOrder = ArrayList<Pair<Int, Int>>(remaining.size)
            val dfsStack = ArrayDeque<Pair<Pair<Int, Int>, Iterator<Pair<Int, Int>>>>()
            for (start in remaining) {
                if (!visited1.add(start)) continue
                val adj = dependedByMutable[start]?.filter { it in remaining }.orEmpty()
                dfsStack.addLast(start to adj.iterator())
                while (dfsStack.isNotEmpty()) {
                    val (cur, iter) = dfsStack.last()
                    if (iter.hasNext()) {
                        val next = iter.next()
                        if (visited1.add(next)) {
                            val nextAdj = dependedByMutable[next]?.filter { it in remaining }.orEmpty()
                            dfsStack.addLast(next to nextAdj.iterator())
                        }
                    } else {
                        dfsStack.removeLast()
                        finishOrder.add(cur)
                    }
                }
            }

            // Pass 2 (iterative DFS on reversed edges: node -> dependsOn within remaining)
            val visited2 = HashSet<Pair<Int, Int>>(remaining.size)
            val cycleCells = LinkedHashSet<Pair<Int, Int>>()
            val revStack = ArrayDeque<Pair<Int, Int>>()
            for (i in finishOrder.lastIndex downTo 0) {
                val root = finishOrder[i]
                if (!visited2.add(root)) continue
                val component = ArrayList<Pair<Int, Int>>()
                revStack.addLast(root)
                while (revStack.isNotEmpty()) {
                    val cur = revStack.removeLast()
                    component.add(cur)
                    dependsOn[cur]?.forEach { dep ->
                        if (dep in remaining && visited2.add(dep)) {
                            revStack.addLast(dep)
                        }
                    }
                }
                val isSelfLoop = component.size == 1 && component[0] in dependsOn[component[0]].orEmpty()
                if (component.size > 1 || isSelfLoop) {
                    cycleCells.addAll(component)
                }
            }

            // Stage 3: Kahn's Topological Sort for non-cycle cells downstream of cycles
            val nonCycleRemaining = remaining.filter { it !in cycleCells }
            val postCycleOrder = ArrayList<Pair<Int, Int>>(nonCycleRemaining.size)
            if (nonCycleRemaining.isNotEmpty()) {
                val nonCycleSet = nonCycleRemaining.toHashSet()
                val postInDeg = HashMap<Pair<Int, Int>, Int>(nonCycleRemaining.size)
                val postQueue = ArrayDeque<Pair<Int, Int>>()
                for (node in nonCycleRemaining) {
                    val deg = dependsOn[node]?.count { it in nonCycleSet } ?: 0
                    postInDeg[node] = deg
                    if (deg == 0) postQueue.addLast(node)
                }
                while (postQueue.isNotEmpty()) {
                    val cur = postQueue.removeFirst()
                    postCycleOrder.add(cur)
                    dependedByMutable[cur]?.forEach { dependent ->
                        if (dependent in nonCycleSet) {
                            val nextDeg = (postInDeg[dependent] ?: 0) - 1
                            postInDeg[dependent] = nextDeg
                            if (nextDeg == 0) postQueue.addLast(dependent)
                        }
                    }
                }
                // Defensive fallback for any node not added (should be empty after exact SCC removal)
                if (postCycleOrder.size < nonCycleRemaining.size) {
                    val added = postCycleOrder.toHashSet()
                    for (node in nonCycleRemaining) {
                        if (node !in added) cycleCells.add(node)
                    }
                }
            }

            return SolSpreadsheetDag(
                dependsOn = dependsOn,
                dependedBy = dependedByMutable,
                formulaCells = formulaCells,
                topoOrder = topoOrder,
                cycleCells = cycleCells,
                postCycleOrder = postCycleOrder,
            )
        }
    }
}

data class DagEvalResult(
    val values: List<List<String>>,
    val dag: SolSpreadsheetDag,
    val evaluatedCount: Int,
    val topoOrderCount: Int,
    val cycleCells: Set<Pair<Int, Int>>,
    val dirtyRecalculated: Set<Pair<Int, Int>> = emptySet(),
) {
    val hasCycles: Boolean
        get() = cycleCells.isNotEmpty()

    fun valueAt(row: Int, col: Int): String =
        values.getOrNull(row)?.getOrNull(col).orEmpty()
}

enum class PdfChartType(val labelZh: String) {
    BAR("柱状图"),
    LINE("折线图"),
}

data class PdfChartSeries(
    val name: String,
    val values: List<Double>,
)

data class PdfChartSpec(
    val title: String,
    val categories: List<String>,
    val series: List<PdfChartSeries>,
    val chartType: PdfChartType = PdfChartType.BAR,
)

/**
 * **Sol Next v9.5.0 — Zero-APK-Bloat Self-Developed Native Office Suite & Deep 2-Way WPS Interop Engine**
 *
 * Uses ONLY standard Android & JVM APIs (`java.util.zip`, `org.xmlpull.v1`, `android.graphics.pdf.PdfDocument`,
 * `androidx.core.content.FileProvider`, `MediaStore.Downloads`) — ZERO external Office jars!
 *
 * Capabilities:
 * 1. Real standards-compliant OOXML `.docx` Writer & Reader (headings, bullets, Markdown tables `<w:tbl>`,
 *    code blocks, blockquotes, inline bold/code, A4 page setup, full table round-trip).
 * 2. Real standards-compliant OOXML `.xlsx` + UTF-8 BOM `.csv` Writer & Reader + **Topological DAG
 *    Dependency-Graph Formula Engine (`SolSpreadsheetDag`)** with Kahn's sort, `#CIRC!` cycle isolation,
 *    incremental dirty-subgraph recalculation, and **47+ Excel/WPS functions** (`INDEX`, `MATCH`, `XLOOKUP`,
 *    `NPV`, `IRR`, `PERCENTILE`, `RANK`, `DAYS`, `DATEDIF`, `VLOOKUP`, `SUMIF`, `COUNTIF`, `PMT`, etc.).
 * 3. Real standards-compliant 16:9 OOXML `.pptx` Presentation Writer & Reader with 5 built-in visual themes
 *    (`PptThemeStyle`), SlideMaster, SlideLayout, Theme XML, clean typography, speaker notes round-trip.
 * 4. Native multi-page vector A4 `.pdf` exporter via `android.graphics.pdf.PdfDocument` + `StaticLayout`
 *    (Markdown vector tables, native vector bar/line charts, code blocks, blockquotes, optional watermark,
 *    running headers & `第 X / Y 页`).
 * 5. Deep 2-way WPS Office (`cn.wps.moffice_eng` / `cn.wps.moffice_i18n` / `com.kingsoft.moffice_pro` /
 *    `cn.wps.moffice_extra`) interop via manifest-authorized `FileProvider` (`${packageName}.updatefiles` ->
 *    `filesDir/office_docs/` & `cacheDir/office_docs/`) with read+write URI grants and automatic round-trip sync.
 */
class SolOpenOfficeEngine(context: Context) {

    private data class StagedSyncRecord(
        val canonicalFile: File,
        val stagedFile: File,
        val stagedMtimeAtLaunch: Long,
        val stagedSizeAtLaunch: Long,
    )

    private sealed class DocBlock {
        data object Blank : DocBlock()
        data object Divider : DocBlock()
        data class Heading(val level: Int, val text: String) : DocBlock()
        data class Bullet(val text: String) : DocBlock()
        data class Numbered(val text: String) : DocBlock()
        data class Blockquote(val lines: List<String>) : DocBlock()
        data class CodeBlock(val language: String, val lines: List<String>) : DocBlock()
        data class Table(val headers: List<String>, val rows: List<List<String>>) : DocBlock()
        data class Paragraph(val text: String) : DocBlock()
    }

    private val appContext: Context = context.applicationContext
    private val wpsSyncRecords = ConcurrentHashMap<String, StagedSyncRecord>()
    private val managedEditedXlsxPaths = ConcurrentHashMap.newKeySet<String>()
    private val managedEditedDocxPaths = ConcurrentHashMap.newKeySet<String>()
    private val managedEditedPptxPaths = ConcurrentHashMap.newKeySet<String>()
    private val dagLock = Any()
    private var lastDagGrid: List<List<String>>? = null
    private var lastDagResult: DagEvalResult? = null

    private val _savedDocs = MutableStateFlow<List<OfficeDocMeta>>(emptyList())
    val savedDocs: StateFlow<List<OfficeDocMeta>> = _savedDocs.asStateFlow()

    val docsDir: File
        get() = File(appContext.filesDir, "office_docs").apply { mkdirs() }

    /**
     * Matches `@xml/sol_ota_paths` (`<files-path name="office_docs" path="office_docs/" />` &
     * `<cache-path name="office_docs_cache" path="office_docs/" />`) declared on
     * `androidx.core.content.FileProvider` (`${applicationId}.updatefiles`), guaranteeing `FileProvider.getUriForFile`
     * ALWAYS succeeds with zero `IllegalArgumentException`.
     */
    private val providerShareDir: File
        get() = File(appContext.cacheDir, "office_docs").apply { mkdirs() }

    init {
        registerInstanceIfUnset(this)
        refreshSavedDocs()
    }

    // ============================================================================================
    // 1. OOXML .DOCX WRITER & READER (WITH MARKDOWN TABLES, CODE BLOCKS & BLOCKQUOTES)
    // ============================================================================================

    private fun parseMarkdownBlocks(bodyText: String): List<DocBlock> {
        val lines = bodyText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = mutableListOf<DocBlock>()
        var i = 0
        while (i < lines.size) {
            val rawLine = lines[i]
            val trimmed = rawLine.trim()
            when {
                trimmed.startsWith("```") -> {
                    val lang = trimmed.removePrefix("```").trim().take(24)
                    val codeLines = mutableListOf<String>()
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith("```")) {
                        codeLines.add(lines[i])
                        i++
                    }
                    if (i < lines.size) i++ // consume closing fence
                    blocks.add(DocBlock.CodeBlock(lang, codeLines.ifEmpty { listOf("") }))
                }
                trimmed.startsWith(">") -> {
                    val quoteLines = mutableListOf<String>()
                    while (i < lines.size && lines[i].trim().startsWith(">")) {
                        val stripped = lines[i].trim().removePrefix(">").let {
                            if (it.startsWith(" ")) it.substring(1) else it
                        }
                        quoteLines.add(stripped)
                        i++
                    }
                    blocks.add(DocBlock.Blockquote(quoteLines))
                }
                looksLikeMarkdownTableStart(lines, i) -> {
                    val rawTableLines = mutableListOf<String>()
                    while (i < lines.size) {
                        val t = lines[i].trim()
                        if (t.isEmpty() || !t.contains('|')) break
                        if (!isMarkdownTableSeparator(t) && splitMarkdownTableRow(t).size < 2 && !(t.startsWith("|") && t.endsWith("|"))) {
                            break
                        }
                        rawTableLines.add(t)
                        i++
                    }
                    val contentRows = rawTableLines
                        .filterNot { isMarkdownTableSeparator(it) }
                        .map { splitMarkdownTableRow(it) }
                        .filter { it.isNotEmpty() }
                    if (contentRows.isNotEmpty()) {
                        val colCount = (contentRows.maxOfOrNull { it.size } ?: 1).coerceIn(1, 12)
                        val headers = List(colCount) { idx -> contentRows.first().getOrElse(idx) { "" } }
                        val dataRows = contentRows.drop(1).map { row ->
                            List(colCount) { idx -> row.getOrElse(idx) { "" } }
                        }
                        blocks.add(DocBlock.Table(headers, dataRows))
                    }
                }
                trimmed.isEmpty() -> {
                    blocks.add(DocBlock.Blank)
                    i++
                }
                trimmed == "---" || trimmed == "***" || trimmed == "___" -> {
                    blocks.add(DocBlock.Divider)
                    i++
                }
                trimmed.startsWith("### ") -> {
                    blocks.add(DocBlock.Heading(3, trimmed.removePrefix("### ").trim()))
                    i++
                }
                trimmed.startsWith("## ") -> {
                    blocks.add(DocBlock.Heading(2, trimmed.removePrefix("## ").trim()))
                    i++
                }
                trimmed.startsWith("# ") -> {
                    blocks.add(DocBlock.Heading(1, trimmed.removePrefix("# ").trim()))
                    i++
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ") -> {
                    blocks.add(DocBlock.Bullet(trimmed.drop(2).trim()))
                    i++
                }
                NUMBERED_LIST_REGEX.matches(trimmed) -> {
                    blocks.add(DocBlock.Numbered(trimmed))
                    i++
                }
                else -> {
                    blocks.add(DocBlock.Paragraph(rawLine))
                    i++
                }
            }
        }
        return blocks
    }

    private fun looksLikeMarkdownTableStart(lines: List<String>, index: Int): Boolean {
        val cur = lines[index].trim()
        if (!cur.contains('|') || isMarkdownTableSeparator(cur)) return false
        val cells = splitMarkdownTableRow(cur)
        if (cells.size < 2) return false
        val next = lines.getOrNull(index + 1)?.trim().orEmpty()
        if (next.isEmpty() || !next.contains('|')) return false
        return isMarkdownTableSeparator(next) || splitMarkdownTableRow(next).size >= 2
    }

    private fun isMarkdownTableSeparator(line: String): Boolean {
        val stripped = line.replace("|", "").replace("-", "").replace(":", "").trim()
        return stripped.isEmpty() && line.contains('-')
    }

    private fun splitMarkdownTableRow(line: String): List<String> {
        val inner = line.trim().removePrefix("|").removeSuffix("|")
        return inner.split('|').map { it.trim() }
    }

    fun writeDocx(title: String, bodyText: String, outFile: File): File {
        outFile.parentFile?.mkdirs()
        val contentTypes = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
              <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
            </Types>
        """.trimIndent()

        val rootRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
            </Relationships>
        """.trimIndent()

        val docRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
            </Relationships>
        """.trimIndent()

        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:docDefaults>
                <w:rPrDefault>
                  <w:rPr>
                    <w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="微软雅黑" w:cs="Calibri"/>
                    <w:sz w:val="22"/>
                    <w:szCs w:val="22"/>
                    <w:color w:val="1F2937"/>
                  </w:rPr>
                </w:rPrDefault>
                <w:pPrDefault>
                  <w:pPr>
                    <w:spacing w:after="120" w:line="288" w:lineRule="auto"/>
                  </w:pPr>
                </w:pPrDefault>
              </w:docDefaults>
              <w:style w:type="paragraph" w:default="1" w:styleId="Normal">
                <w:name w:val="Normal"/>
              </w:style>
              <w:style w:type="paragraph" w:styleId="Title">
                <w:name w:val="Title"/>
                <w:basedOn w:val="Normal"/>
                <w:pPr><w:spacing w:before="60" w:after="200"/></w:pPr>
                <w:rPr><w:b/><w:color w:val="1A73E8"/><w:sz w:val="40"/><w:szCs w:val="40"/></w:rPr>
              </w:style>
              <w:style w:type="paragraph" w:styleId="Heading1">
                <w:name w:val="heading 1"/>
                <w:basedOn w:val="Normal"/>
                <w:pPr><w:spacing w:before="240" w:after="120"/><w:keepNext/></w:pPr>
                <w:rPr><w:b/><w:color w:val="0F172A"/><w:sz w:val="32"/><w:szCs w:val="32"/></w:rPr>
              </w:style>
              <w:style w:type="paragraph" w:styleId="Heading2">
                <w:name w:val="heading 2"/>
                <w:basedOn w:val="Normal"/>
                <w:pPr><w:spacing w:before="180" w:after="100"/><w:keepNext/></w:pPr>
                <w:rPr><w:b/><w:color w:val="1E3A8A"/><w:sz w:val="26"/><w:szCs w:val="26"/></w:rPr>
              </w:style>
              <w:style w:type="paragraph" w:styleId="Heading3">
                <w:name w:val="heading 3"/>
                <w:basedOn w:val="Normal"/>
                <w:pPr><w:spacing w:before="140" w:after="80"/><w:keepNext/></w:pPr>
                <w:rPr><w:b/><w:color w:val="334155"/><w:sz w:val="24"/><w:szCs w:val="24"/></w:rPr>
              </w:style>
            </w:styles>
        """.trimIndent()

        val blocks = parseMarkdownBlocks(bodyText)
        val bodyXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">""")
            append("<w:body>")
            val cleanTitle = title.trim()
            if (cleanTitle.isNotEmpty()) {
                append(
                    """<w:p><w:pPr><w:pStyle w:val="Title"/></w:pPr>""" +
                        """<w:r><w:rPr><w:b/><w:color w:val="1A73E8"/><w:sz w:val="40"/><w:szCs w:val="40"/></w:rPr>""" +
                        """<w:t xml:space="preserve">${xmlEscape(cleanTitle)}</w:t></w:r></w:p>""",
                )
            }
            for (block in blocks) {
                when (block) {
                    DocBlock.Blank -> {
                        append("""<w:p><w:pPr><w:spacing w:after="80"/></w:pPr></w:p>""")
                    }
                    DocBlock.Divider -> {
                        append(
                            """<w:p><w:pPr><w:pBdr><w:bottom w:val="single" w:sz="6" w:space="4" w:color="CBD5E1"/></w:pBdr></w:pPr></w:p>""",
                        )
                    }
                    is DocBlock.Heading -> {
                        val (styleId, colorHex, sz) = when (block.level) {
                            1 -> Triple("Heading1", "0F172A", "32")
                            2 -> Triple("Heading2", "1E3A8A", "26")
                            else -> Triple("Heading3", "334155", "24")
                        }
                        append(
                            """<w:p><w:pPr><w:pStyle w:val="$styleId"/></w:pPr>""" +
                                """<w:r><w:rPr><w:b/><w:color w:val="$colorHex"/><w:sz w:val="$sz"/><w:szCs w:val="$sz"/></w:rPr>""" +
                                """<w:t xml:space="preserve">${xmlEscape(stripInlineMarkdown(block.text))}</w:t></w:r></w:p>""",
                        )
                    }
                    is DocBlock.Bullet -> {
                        append("""<w:p><w:pPr><w:ind w:left="420" w:hanging="210"/></w:pPr>""")
                        append("""<w:r><w:rPr><w:b/><w:color w:val="1A73E8"/></w:rPr><w:t xml:space="preserve">• </w:t></w:r>""")
                        appendDocxInlineRuns(this, block.text)
                        append("</w:p>")
                    }
                    is DocBlock.Numbered -> {
                        append("""<w:p><w:pPr><w:ind w:left="360"/></w:pPr>""")
                        appendDocxInlineRuns(this, block.text)
                        append("</w:p>")
                    }
                    is DocBlock.Blockquote -> {
                        block.lines.forEachIndexed { idx, line ->
                            val before = if (idx == 0) "100" else "40"
                            val after = if (idx == block.lines.lastIndex) "120" else "40"
                            append(
                                """<w:p><w:pPr>""" +
                                    """<w:pBdr><w:left w:val="single" w:sz="24" w:space="10" w:color="1A73E8"/></w:pBdr>""" +
                                    """<w:shd w:val="clear" w:color="auto" w:fill="F8FAFC"/>""" +
                                    """<w:spacing w:before="$before" w:after="$after" w:line="276" w:lineRule="auto"/>""" +
                                    """<w:ind w:left="320" w:right="160"/>""" +
                                    """</w:pPr>""",
                            )
                            appendDocxInlineRuns(this, line, baseColorHex = "475569")
                            append("</w:p>")
                        }
                    }
                    is DocBlock.CodeBlock -> {
                        val headerSuffix = if (block.language.isNotBlank()) " [${block.language.uppercase(Locale.ROOT)}]" else ""
                        if (headerSuffix.isNotEmpty()) {
                            append(
                                """<w:p><w:pPr>""" +
                                    """<w:pBdr><w:top w:val="single" w:sz="4" w:space="4" w:color="CBD5E1"/><w:left w:val="single" w:sz="18" w:space="8" w:color="1A73E8"/><w:right w:val="single" w:sz="4" w:space="4" w:color="CBD5E1"/></w:pBdr>""" +
                                    """<w:shd w:val="clear" w:color="auto" w:fill="E2E8F0"/>""" +
                                    """<w:spacing w:before="100" w:after="20" w:line="240" w:lineRule="auto"/>""" +
                                    """<w:ind w:left="240" w:right="240"/>""" +
                                    """</w:pPr><w:r><w:rPr><w:rFonts w:ascii="Consolas" w:hAnsi="Consolas" w:eastAsia="微软雅黑" w:cs="Consolas"/><w:b/><w:color w:val="1E3A8A"/><w:sz w:val="17"/><w:szCs w:val="17"/></w:rPr>""" +
                                    """<w:t xml:space="preserve">${xmlEscape(block.language.uppercase(Locale.ROOT))}</w:t></w:r></w:p>""",
                            )
                        }
                        block.lines.forEachIndexed { idx, codeLine ->
                            val isFirst = idx == 0 && headerSuffix.isEmpty()
                            val isLast = idx == block.lines.lastIndex
                            val topBdr = if (isFirst) """<w:top w:val="single" w:sz="4" w:space="4" w:color="CBD5E1"/>""" else ""
                            val botBdr = if (isLast) """<w:bottom w:val="single" w:sz="4" w:space="4" w:color="CBD5E1"/>""" else ""
                            val before = if (isFirst) "100" else "0"
                            val after = if (isLast) "120" else "0"
                            append(
                                """<w:p><w:pPr>""" +
                                    """<w:pBdr>$topBdr<w:left w:val="single" w:sz="18" w:space="8" w:color="1A73E8"/>$botBdr<w:right w:val="single" w:sz="4" w:space="4" w:color="CBD5E1"/></w:pBdr>""" +
                                    """<w:shd w:val="clear" w:color="auto" w:fill="F1F5F9"/>""" +
                                    """<w:spacing w:before="$before" w:after="$after" w:line="250" w:lineRule="auto"/>""" +
                                    """<w:ind w:left="240" w:right="240"/>""" +
                                    """</w:pPr><w:r><w:rPr><w:rFonts w:ascii="Consolas" w:hAnsi="Consolas" w:eastAsia="微软雅黑" w:cs="Consolas"/><w:color w:val="0F172A"/><w:sz w:val="19"/><w:szCs w:val="19"/></w:rPr>""" +
                                    """<w:t xml:space="preserve">${xmlEscape(codeLine.ifEmpty { " " })}</w:t></w:r></w:p>""",
                            )
                        }
                    }
                    is DocBlock.Table -> {
                        appendDocxTable(this, block)
                    }
                    is DocBlock.Paragraph -> {
                        append("<w:p>")
                        appendDocxInlineRuns(this, block.text)
                        append("</w:p>")
                    }
                }
            }
            append(
                """<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708"/></w:sectPr>""",
            )
            append("</w:body></w:document>")
        }

        writeFileAtomically(outFile) { fos ->
            ZipOutputStream(fos).use { zos ->
                putZipText(zos, "[Content_Types].xml", contentTypes)
                putZipText(zos, "_rels/.rels", rootRels)
                putZipText(zos, "word/_rels/document.xml.rels", docRels)
                putZipText(zos, "word/styles.xml", stylesXml)
                putZipText(zos, "word/document.xml", bodyXml)
            }
        }
        return outFile
    }

    private fun appendDocxTable(sb: StringBuilder, table: DocBlock.Table) {
        val colCount = table.headers.size.coerceAtLeast(1)
        val totalWidthDxa = 9026
        val colWidthDxa = (totalWidthDxa / colCount).coerceAtLeast(720)
        sb.append("<w:tbl>")
        sb.append(
            """<w:tblPr>""" +
                """<w:tblW w:w="$totalWidthDxa" w:type="dxa"/>""" +
                """<w:tblBorders>""" +
                """<w:top w:val="single" w:sz="6" w:space="0" w:color="CBD5E1"/>""" +
                """<w:left w:val="single" w:sz="6" w:space="0" w:color="CBD5E1"/>""" +
                """<w:bottom w:val="single" w:sz="6" w:space="0" w:color="CBD5E1"/>""" +
                """<w:right w:val="single" w:sz="6" w:space="0" w:color="CBD5E1"/>""" +
                """<w:insideH w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>""" +
                """<w:insideV w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>""" +
                """</w:tblBorders>""" +
                """<w:tblCellMar><w:top w:w="90" w:type="dxa"/><w:left w:w="120" w:type="dxa"/><w:bottom w:w="90" w:type="dxa"/><w:right w:w="120" w:type="dxa"/></w:tblCellMar>""" +
                """</w:tblPr>""",
        )
        sb.append("<w:tblGrid>")
        repeat(colCount) { sb.append("""<w:gridCol w:w="$colWidthDxa"/>""") }
        sb.append("</w:tblGrid>")

        // Shaded Header Row
        sb.append("""<w:tr><w:trPr><w:tblHeader/></w:trPr>""")
        for (hCell in table.headers) {
            sb.append(
                """<w:tc><w:tcPr><w:tcW w:w="$colWidthDxa" w:type="dxa"/>""" +
                    """<w:shd w:val="clear" w:color="auto" w:fill="E8F0FE"/></w:tcPr>""" +
                    """<w:p><w:pPr><w:spacing w:before="20" w:after="20" w:line="250" w:lineRule="auto"/></w:pPr>""" +
                    """<w:r><w:rPr><w:b/><w:color w:val="0F172A"/><w:sz w:val="20"/><w:szCs w:val="20"/></w:rPr>""" +
                    """<w:t xml:space="preserve">${xmlEscape(stripInlineMarkdown(hCell))}</w:t></w:r></w:p></w:tc>""",
            )
        }
        sb.append("</w:tr>")

        // Body Rows with subtle zebra shading
        table.rows.forEachIndexed { rIdx, row ->
            val fillHex = if (rIdx % 2 == 1) "F8FAFC" else "FFFFFF"
            sb.append("<w:tr>")
            for (cIdx in 0 until colCount) {
                val cellText = row.getOrElse(cIdx) { "" }
                sb.append(
                    """<w:tc><w:tcPr><w:tcW w:w="$colWidthDxa" w:type="dxa"/>""" +
                        """<w:shd w:val="clear" w:color="auto" w:fill="$fillHex"/></w:tcPr>""" +
                        """<w:p><w:pPr><w:spacing w:before="20" w:after="20" w:line="250" w:lineRule="auto"/></w:pPr>""",
                )
                appendDocxInlineRuns(sb, cellText)
                sb.append("</w:p></w:tc>")
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        sb.append("""<w:p><w:pPr><w:spacing w:after="80"/></w:pPr></w:p>""")
    }

    private fun appendDocxInlineRuns(sb: StringBuilder, text: String, baseColorHex: String? = null) {
        if (text.isEmpty()) return
        val colorTag = baseColorHex?.let { """<w:color w:val="$it"/>""" }.orEmpty()
        if (!text.contains("**") && !text.contains('`')) {
            val rPr = if (colorTag.isNotEmpty()) "<w:rPr>$colorTag</w:rPr>" else ""
            sb.append("""<w:r>$rPr<w:t xml:space="preserve">${xmlEscape(text)}</w:t></w:r>""")
            return
        }
        val plainBuf = StringBuilder()
        fun flushPlain() {
            if (plainBuf.isNotEmpty()) {
                val rPr = if (colorTag.isNotEmpty()) "<w:rPr>$colorTag</w:rPr>" else ""
                sb.append("""<w:r>$rPr<w:t xml:space="preserve">${xmlEscape(plainBuf.toString())}</w:t></w:r>""")
                plainBuf.setLength(0)
            }
        }
        var idx = 0
        while (idx < text.length) {
            if (text.startsWith("**", idx)) {
                val closeIdx = text.indexOf("**", idx + 2)
                if (closeIdx > idx + 2) {
                    flushPlain()
                    val seg = text.substring(idx + 2, closeIdx)
                    sb.append("""<w:r><w:rPr><w:b/>$colorTag</w:rPr><w:t xml:space="preserve">${xmlEscape(seg)}</w:t></w:r>""")
                    idx = closeIdx + 2
                    continue
                }
            } else if (text[idx] == '`') {
                val closeIdx = text.indexOf('`', idx + 1)
                if (closeIdx > idx + 1) {
                    flushPlain()
                    val seg = text.substring(idx + 1, closeIdx)
                    sb.append(
                        """<w:r><w:rPr><w:rFonts w:ascii="Consolas" w:hAnsi="Consolas" w:eastAsia="微软雅黑" w:cs="Consolas"/>""" +
                            """<w:color w:val="0F172A"/><w:shd w:val="clear" w:color="auto" w:fill="F1F5F9"/></w:rPr>""" +
                            """<w:t xml:space="preserve">${xmlEscape(seg)}</w:t></w:r>""",
                    )
                    idx = closeIdx + 1
                    continue
                }
            }
            plainBuf.append(text[idx])
            idx++
        }
        flushPlain()
    }

    fun readDocx(inputStream: InputStream): String {
        val entries = readZipEntriesBounded(inputStream) { name ->
            name.equals("word/document.xml", ignoreCase = true)
        }
        val docBytes = entries.entries.firstOrNull { it.key.equals("word/document.xml", ignoreCase = true) }?.value
            ?: return ""

        val paragraphs = mutableListOf<String>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(docBytes), "UTF-8")

        var inParagraph = false
        var inTable = false
        var inTableRow = false
        var inTableCell = false
        var currentStyle = ""
        val currentPara = StringBuilder()
        val currentCellBuf = StringBuilder()
        val currentRowCells = mutableListOf<String>()
        val currentTableRows = mutableListOf<List<String>>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = localTag(parser.name)
                    when (tag) {
                        "tbl" -> {
                            inTable = true
                            currentTableRows.clear()
                        }
                        "tr" -> {
                            inTableRow = true
                            currentRowCells.clear()
                        }
                        "tc" -> {
                            inTableCell = true
                            currentCellBuf.setLength(0)
                        }
                        "p" -> {
                            inParagraph = true
                            currentStyle = ""
                            currentPara.setLength(0)
                        }
                        "pStyle" -> {
                            if (inParagraph) {
                                currentStyle = attrByLocalName(parser, "val").orEmpty()
                            }
                        }
                        "t" -> {
                            if (inParagraph) {
                                currentPara.append(parser.nextText())
                            }
                        }
                        "tab" -> if (inParagraph) currentPara.append('\t')
                        "br", "cr" -> if (inParagraph) currentPara.append('\n')
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = localTag(parser.name)
                    when (tag) {
                        "p" -> {
                            if (inParagraph) {
                                val raw = currentPara.toString()
                                val formatted = formatReadDocxParagraph(currentStyle, raw)
                                if (inTableRow && inTableCell) {
                                    val cellPart = formatted.trim()
                                    if (cellPart.isNotEmpty()) {
                                        if (currentCellBuf.isNotEmpty()) currentCellBuf.append(' ')
                                        currentCellBuf.append(cellPart)
                                    }
                                } else {
                                    paragraphs.add(formatted)
                                }
                                inParagraph = false
                                currentStyle = ""
                                currentPara.setLength(0)
                            }
                        }
                        "tc" -> {
                            if (inTableRow && inTableCell) {
                                currentRowCells.add(currentCellBuf.toString().trim())
                            }
                            currentCellBuf.setLength(0)
                            inTableCell = false
                        }
                        "tr" -> {
                            if (inTableRow && currentRowCells.any { it.isNotEmpty() }) {
                                if (inTable) {
                                    currentTableRows.add(currentRowCells.toList())
                                } else {
                                    paragraphs.add(currentRowCells.joinToString(" | "))
                                }
                            }
                            currentRowCells.clear()
                            inTableRow = false
                        }
                        "tbl" -> {
                            if (inTable && currentTableRows.isNotEmpty()) {
                                val cols = (currentTableRows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
                                val firstRow = List(cols) { c -> currentTableRows.first().getOrElse(c) { "" } }
                                paragraphs.add("| " + firstRow.joinToString(" | ") + " |")
                                if (currentTableRows.size >= 2) {
                                    paragraphs.add("| " + List(cols) { "---" }.joinToString(" | ") + " |")
                                    for (r in 1 until currentTableRows.size) {
                                        val row = List(cols) { c -> currentTableRows[r].getOrElse(c) { "" } }
                                        paragraphs.add("| " + row.joinToString(" | ") + " |")
                                    }
                                }
                            }
                            currentTableRows.clear()
                            inTable = false
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return paragraphs.joinToString("\n").trim()
    }

    private fun formatReadDocxParagraph(style: String, text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val s = style.lowercase(Locale.ROOT)
        return when {
            s == "heading1" || s == "1" -> if (trimmed.startsWith("# ")) trimmed else "# $trimmed"
            s == "heading2" || s == "2" -> if (trimmed.startsWith("## ")) trimmed else "## $trimmed"
            s == "heading3" || s == "3" -> if (trimmed.startsWith("### ")) trimmed else "### $trimmed"
            else -> text
        }
    }

    // ============================================================================================
    // 2. LIVE SPREADSHEET FORMULA ENGINE + OOXML .XLSX & .CSV WRITER/READER
    // ============================================================================================

    fun colIndexToLetters(col: Int): String {
        var n = col.coerceAtLeast(0)
        val sb = StringBuilder()
        while (true) {
            sb.append(('A'.code + (n % 26)).toChar())
            n = n / 26 - 1
            if (n < 0) break
        }
        return sb.reverse().toString()
    }

    fun lettersToColIndex(letters: String): Int {
        var result = 0
        for (ch in letters.uppercase(Locale.ROOT)) {
            if (ch in 'A'..'Z') {
                result = result * 26 + (ch.code - 'A'.code + 1)
            }
        }
        return (result - 1).coerceAtLeast(0)
    }

    fun cellRef(row: Int, col: Int): String = "${colIndexToLetters(col)}${row + 1}"

    fun parseCellRef(ref: String): Pair<Int, Int>? {
        val clean = ref.trim().replace("$", "").uppercase(Locale.ROOT)
        val match = CELL_REF_REGEX.matchEntire(clean) ?: return null
        val col = lettersToColIndex(match.groupValues[1])
        val row = match.groupValues[2].toIntOrNull()?.minus(1) ?: return null
        if (row < 0 || col < 0) return null
        return row to col
    }

    /**
     * Extracts explicit cell (`A1`, `$B$2`) and range (`B2:D10`) dependencies from a formula body
     * (without leading `=`), skipping quoted string literals and function names followed by `(`.
     */
    fun extractFormulaDependencies(expr: String): Set<Pair<Int, Int>> {
        val deps = LinkedHashSet<Pair<Int, Int>>()
        var i = 0
        val n = expr.length
        while (i < n) {
            val ch = expr[i]
            if (ch == '"' || ch == '\'') {
                val q = ch
                i++
                while (i < n) {
                    if (expr[i] == q) {
                        i++
                        if (i < n && expr[i] == q) {
                            i++
                        } else {
                            break
                        }
                    } else {
                        i++
                    }
                }
                continue
            }
            if (ch.isLetter() || ch == '$') {
                val start = i
                while (i < n && (expr[i].isLetterOrDigit() || expr[i] == '$' || expr[i] == '_' || expr[i] == '.')) {
                    i++
                }
                val token1 = expr.substring(start, i)
                var peek = i
                while (peek < n && expr[peek].isWhitespace()) peek++
                // Function call identifier (e.g., SUM(, STDEV.S(, LOG10() -> never a cell ref
                if (peek < n && expr[peek] == '(') {
                    continue
                }
                // Optional range syntax: A1:D10
                if (peek < n && expr[peek] == ':') {
                    var j = peek + 1
                    while (j < n && expr[j].isWhitespace()) j++
                    val start2 = j
                    while (j < n && (expr[j].isLetterOrDigit() || expr[j] == '$')) {
                        j++
                    }
                    val token2 = expr.substring(start2, j)
                    val c1 = parseCellRef(token1)
                    val c2 = parseCellRef(token2)
                    if (c1 != null && c2 != null) {
                        val rMin = min(c1.first, c2.first)
                        val rMax = max(c1.first, c2.first).coerceAtMost(rMin + MAX_RANGE_SPAN)
                        val colMin = min(c1.second, c2.second)
                        val colMax = max(c1.second, c2.second).coerceAtMost(colMin + MAX_RANGE_SPAN)
                        for (r in rMin..rMax) {
                            for (c in colMin..colMax) {
                                deps.add(r to c)
                            }
                        }
                        i = j
                        continue
                    }
                }
                val single = parseCellRef(token1)
                if (single != null) {
                    deps.add(single)
                }
                continue
            }
            i++
        }
        return deps
    }

    /**
     * Builds a real Directed Acyclic Graph (`SolSpreadsheetDag`) from every formula cell in [grid],
     * running Kahn's Topological Sort and iterative Kosaraju SCC cycle isolation.
     */
    fun buildSpreadsheetDag(grid: List<List<String>>): SolSpreadsheetDag =
        SolSpreadsheetDag.build(grid) { expr -> extractFormulaDependencies(expr) }

    /**
     * Evaluates an entire spreadsheet using our True Topological DAG Dependency-Graph Engine:
     * 1. Extracts all explicit cell & range dependencies into `SolSpreadsheetDag`.
     * 2. Evaluates acyclic formula cells in Kahn's topological order with O(1) upstream cache hits.
     * 3. Marks exact circular reference cycle members as `#CIRC!` without blowing the call stack.
     * 4. Evaluates downstream post-cycle cells in topological order so `#CIRC!` propagates cleanly.
     */
    fun evaluateSheetDag(grid: List<List<String>>): DagEvalResult {
        val dag = buildSpreadsheetDag(grid)
        val evalCache = HashMap<Pair<Int, Int>, String>()
        grid.forEachIndexed { rIdx, row ->
            row.forEachIndexed { cIdx, raw ->
                val trimmed = raw.trim()
                if (!trimmed.startsWith("=")) {
                    evalCache[rIdx to cIdx] = trimmed
                }
            }
        }

        var evaluatedCount = 0
        for (cell in dag.topoOrder) {
            evalCache[cell] = evaluateSheetCellInternal(grid, cell.first, cell.second, emptySet(), 0, evalCache)
            evaluatedCount++
        }
        for (cell in dag.cycleCells) {
            evalCache[cell] = "#CIRC!"
            evaluatedCount++
        }
        for (cell in dag.postCycleOrder) {
            evalCache[cell] = evaluateSheetCellInternal(grid, cell.first, cell.second, emptySet(), 0, evalCache)
            evaluatedCount++
        }

        val values = grid.mapIndexed { rIdx, row ->
            List(row.size) { cIdx -> evalCache[rIdx to cIdx].orEmpty() }
        }
        val result = DagEvalResult(
            values = values,
            dag = dag,
            evaluatedCount = evaluatedCount,
            topoOrderCount = dag.topoOrder.size,
            cycleCells = dag.cycleCells,
            dirtyRecalculated = dag.formulaCells,
        )
        synchronized(dagLock) {
            lastDagGrid = grid
            lastDagResult = result
        }
        return result
    }

    /**
     * Incremental DAG recalculation helper: given a modified cell `(changedRow, changedCol)`,
     * ONLY recalculates its transitive downstream dependents in topological order!
     *
     * Automatically leverages [previousResult] (or the engine's last evaluated DAG snapshot if the grid
     * differs only at `(changedRow, changedCol)`), falling back cleanly to full DAG evaluation on cold start
     * or grid dimension resize.
     */
    fun recalculateDirty(
        grid: List<List<String>>,
        changedRow: Int,
        changedCol: Int,
        previousResult: DagEvalResult? = null,
    ): DagEvalResult {
        val basePrev: DagEvalResult? = previousResult ?: synchronized(dagLock) {
            val prevGrid = lastDagGrid
            val prevRes = lastDagResult
            if (prevGrid != null && prevRes != null && gridsMatchExceptCell(prevGrid, grid, changedRow, changedCol)) {
                prevRes
            } else {
                null
            }
        }

        if (basePrev == null || !sameGridShape(basePrev.values, grid)) {
            val full = evaluateSheetDag(grid)
            val dirty = full.dag.transitiveDependents(changedRow, changedCol).toSet()
            return full.copy(dirtyRecalculated = dirty)
        }

        val changedKey = changedRow to changedCol
        val newRaw = grid.getOrNull(changedRow)?.getOrNull(changedCol)?.trim().orEmpty()
        val oldIsFormula = changedKey in basePrev.dag.formulaCells
        val newIsFormula = newRaw.startsWith("=")
        val oldDeps = basePrev.dag.dependsOn[changedKey].orEmpty()
        val newDeps = if (newIsFormula) extractFormulaDependencies(newRaw.substring(1)) else emptySet()

        val evalCache = HashMap<Pair<Int, Int>, String>()
        basePrev.values.forEachIndexed { rIdx, row ->
            row.forEachIndexed { cIdx, v ->
                evalCache[rIdx to cIdx] = v
            }
        }
        if (!newIsFormula && changedRow in grid.indices && changedCol in grid[changedRow].indices) {
            evalCache[changedKey] = newRaw
        }

        // Fast path: topology & dependency edges unchanged -> ZERO graph rebuild!
        if (oldIsFormula == newIsFormula && oldDeps == newDeps) {
            val dag = basePrev.dag
            val dirtyOrdered = dag.transitiveDependents(changedRow, changedCol)
            val recalculated = LinkedHashSet<Pair<Int, Int>>(dirtyOrdered.size)
            for (cell in dirtyOrdered) {
                if (cell in dag.cycleCells) {
                    evalCache[cell] = "#CIRC!"
                } else {
                    evalCache[cell] = evaluateSheetCellInternal(grid, cell.first, cell.second, emptySet(), 0, evalCache)
                }
                recalculated.add(cell)
            }
            val values = grid.mapIndexed { rIdx, row ->
                List(row.size) { cIdx -> evalCache[rIdx to cIdx].orEmpty() }
            }
            val updated = DagEvalResult(
                values = values,
                dag = dag,
                evaluatedCount = recalculated.size,
                topoOrderCount = dag.topoOrder.size,
                cycleCells = dag.cycleCells,
                dirtyRecalculated = recalculated,
            )
            synchronized(dagLock) {
                lastDagGrid = grid
                lastDagResult = updated
            }
            return updated
        }

        // Topology-changing path: rebuild lightweight DAG and recalculate ONLY the affected transitive subgraph
        val newDag = buildSpreadsheetDag(grid)
        val dirtyTargets = LinkedHashSet<Pair<Int, Int>>()
        dirtyTargets.addAll(newDag.transitiveDependents(changedRow, changedCol))
        for (oldDep in basePrev.dag.transitiveDependents(changedRow, changedCol)) {
            if (oldDep in newDag.formulaCells) dirtyTargets.add(oldDep)
        }
        for (oldCycle in basePrev.cycleCells) {
            if (oldCycle in newDag.formulaCells) {
                dirtyTargets.add(oldCycle)
                dirtyTargets.addAll(newDag.transitiveDependents(oldCycle.first, oldCycle.second))
            }
        }
        for (newCycle in newDag.cycleCells) {
            dirtyTargets.add(newCycle)
            dirtyTargets.addAll(newDag.transitiveDependents(newCycle.first, newCycle.second))
        }

        val recalculated = LinkedHashSet<Pair<Int, Int>>(dirtyTargets.size)
        for (cell in newDag.topoOrder) {
            if (cell in dirtyTargets) {
                evalCache[cell] = evaluateSheetCellInternal(grid, cell.first, cell.second, emptySet(), 0, evalCache)
                recalculated.add(cell)
            }
        }
        for (cell in newDag.cycleCells) {
            evalCache[cell] = "#CIRC!"
            if (cell in dirtyTargets) recalculated.add(cell)
        }
        for (cell in newDag.postCycleOrder) {
            if (cell in dirtyTargets) {
                evalCache[cell] = evaluateSheetCellInternal(grid, cell.first, cell.second, emptySet(), 0, evalCache)
                recalculated.add(cell)
            }
        }

        val values = grid.mapIndexed { rIdx, row ->
            List(row.size) { cIdx -> evalCache[rIdx to cIdx].orEmpty() }
        }
        val updated = DagEvalResult(
            values = values,
            dag = newDag,
            evaluatedCount = recalculated.size,
            topoOrderCount = newDag.topoOrder.size,
            cycleCells = newDag.cycleCells,
            dirtyRecalculated = recalculated,
        )
        synchronized(dagLock) {
            lastDagGrid = grid
            lastDagResult = updated
        }
        return updated
    }

    private fun sameGridShape(a: List<List<String>>, b: List<List<String>>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i].size != b[i].size) return false
        }
        return true
    }

    private fun gridsMatchExceptCell(
        a: List<List<String>>,
        b: List<List<String>>,
        skipRow: Int,
        skipCol: Int,
    ): Boolean {
        if (!sameGridShape(a, b)) return false
        for (r in a.indices) {
            val ra = a[r]
            val rb = b[r]
            for (c in ra.indices) {
                if (r == skipRow && c == skipCol) continue
                if (ra[c] != rb[c]) return false
            }
        }
        return true
    }

    /**
     * Evaluates a spreadsheet cell safely with `#CIRC!` cycle detection & DAG cache acceleration.
     * Supports 47+ production Excel/WPS functions across Math/Stats (`SUM`, `AVG`/`AVERAGE`, `MIN`, `MAX`,
     * `COUNT`, `COUNTA`, `MEDIAN`, `STDEV`/`STDEV.S`, `STDEVP`/`STDEV.P`, `PERCENTILE`/`PERCENTILE.INC`,
     * `RANK`/`RANK.EQ`, `ROUND`, `ROUNDUP`, `ROUNDDOWN`, `ABS`, `SQRT`, `POWER`, `MOD`, `INT`, `CEILING`,
     * `FLOOR`, `PI`), Conditional/Lookup (`IF`, `IFERROR`, `AND`, `OR`, `NOT`, `SUMIF`, `COUNTIF`, `VLOOKUP`,
     * `INDEX`, `MATCH`, `XLOOKUP`), and Text/Finance/Date (`CONCAT`/`CONCATENATE`, `LEN`, `LEFT`, `RIGHT`,
     * `MID`, `UPPER`, `LOWER`, `TRIM`, `PMT`, `NPV`, `IRR`, `TODAY`, `NOW`, `DAYS`, `DATEDIF`), plus cell refs,
     * ranges, comparison operators, `&` string concat, percentages, and parentheses.
     */
    fun evaluateSheetCell(grid: List<List<String>>, row: Int, col: Int): String {
        val cachedHit = synchronized(dagLock) {
            if (lastDagGrid === grid) lastDagResult?.valueAt(row, col) else null
        }
        if (cachedHit != null) return cachedHit
        return evaluateSheetCellInternal(grid, row, col, emptySet(), 0, null)
    }

    private class FormulaEvalError(val code: String) : RuntimeException(code)

    private data class RangeBounds(
        val rMin: Int,
        val rMax: Int,
        val cMin: Int,
        val cMax: Int,
    )

    private fun evaluateSheetCellInternal(
        grid: List<List<String>>,
        row: Int,
        col: Int,
        visited: Set<Pair<Int, Int>>,
        depth: Int,
        evalCache: MutableMap<Pair<Int, Int>, String>? = null,
    ): String {
        if (row !in grid.indices) return ""
        val rowCells = grid[row]
        if (col !in rowCells.indices) return ""
        val raw = rowCells[col].trim()
        if (!raw.startsWith("=")) return raw
        val key = row to col
        if (depth > MAX_FORMULA_DEPTH || key in visited) return "#CIRC!"
        val expr = raw.substring(1).trim()
        if (expr.isEmpty()) return ""
        return try {
            val parser = FormulaParser(
                input = expr,
                grid = grid,
                visited = visited + key,
                depth = depth + 1,
                exprDepth = 0,
                evalCache = evalCache,
            )
            val result = parser.parseTopLevel()
            result.toDisplayString()
        } catch (err: FormulaEvalError) {
            err.code
        } catch (_: Throwable) {
            "#ERROR!"
        }
    }

    private sealed class FormulaValue {
        data object Empty : FormulaValue()
        data class Num(val value: Double) : FormulaValue()
        data class Bool(val value: Boolean) : FormulaValue()
        data class Str(val value: String) : FormulaValue()

        fun asDouble(): Double = when (this) {
            Empty -> 0.0
            is Num -> value
            is Bool -> if (value) 1.0 else 0.0
            is Str -> {
                val t = value.trim().replace(",", "")
                when {
                    t.isEmpty() -> 0.0
                    t.equals("TRUE", ignoreCase = true) -> 1.0
                    t.equals("FALSE", ignoreCase = true) -> 0.0
                    else -> t.removeSuffix("%").toDoubleOrNull()?.let { n ->
                        if (t.endsWith("%")) n / 100.0 else n
                    } ?: throw FormulaEvalError("#VALUE!")
                }
            }
        }

        fun asBoolean(): Boolean = when (this) {
            Empty -> false
            is Bool -> value
            is Num -> abs(value) > 1e-12
            is Str -> {
                val t = value.trim()
                when {
                    t.isEmpty() -> false
                    t.equals("TRUE", ignoreCase = true) -> true
                    t.equals("FALSE", ignoreCase = true) -> false
                    else -> {
                        val n = t.removeSuffix("%").replace(",", "").toDoubleOrNull()
                            ?: throw FormulaEvalError("#VALUE!")
                        abs(n) > 1e-12
                    }
                }
            }
        }

        fun toDisplayString(): String = when (this) {
            Empty -> ""
            is Str -> value
            is Bool -> if (value) "TRUE" else "FALSE"
            is Num -> {
                if (value.isNaN() || value.isInfinite()) "#NUM!"
                else {
                    val clean = if (abs(value) < 1e-12) 0.0 else value
                    val rounded = round(clean)
                    if (abs(clean - rounded) < 1e-9 && abs(clean) < 1e15) {
                        rounded.toLong().toString()
                    } else {
                        String.format(Locale.US, "%.4f", clean).trimEnd('0').trimEnd('.')
                    }
                }
            }
        }
    }

    private inner class FormulaParser(
        private val input: String,
        private val grid: List<List<String>>,
        private val visited: Set<Pair<Int, Int>>,
        private val depth: Int,
        private val exprDepth: Int = 0,
        private val evalCache: MutableMap<Pair<Int, Int>, String>? = null,
    ) {
        private var pos = 0

        private fun lookupEvaluatedCell(r: Int, c: Int): String {
            evalCache?.get(r to c)?.let { return it }
            return evaluateSheetCellInternal(grid, r, c, visited, depth, evalCache)
        }

        fun parseTopLevel(): FormulaValue {
            if (exprDepth > MAX_EXPR_DEPTH) throw FormulaEvalError("#ERROR!")
            val v = parseExpression()
            skipWhitespace()
            if (pos < input.length) throw FormulaEvalError("#PARSE!")
            return v
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }

        private fun peek(): Char? {
            skipWhitespace()
            return if (pos < input.length) input[pos] else null
        }

        private fun parseExpression(): FormulaValue = parseComparison()

        private fun parseComparison(): FormulaValue {
            var left = parseConcat()
            while (true) {
                skipWhitespace()
                val op = matchComparisonOp() ?: break
                val right = parseConcat()
                left = FormulaValue.Bool(compareFormulaValues(left, right, op))
            }
            return left
        }

        private fun matchComparisonOp(): String? {
            if (pos >= input.length) return null
            val twoChar = if (pos + 1 < input.length) input.substring(pos, pos + 2) else ""
            if (twoChar == ">=" || twoChar == "<=" || twoChar == "<>" || twoChar == "!=") {
                pos += 2
                return twoChar
            }
            val c = input[pos]
            if (c == '=' || c == '>' || c == '<') {
                pos++
                return c.toString()
            }
            return null
        }

        private fun parseConcat(): FormulaValue {
            var left = parseAddSub()
            while (peek() == '&') {
                pos++
                val right = parseAddSub()
                left = FormulaValue.Str(left.toDisplayString() + right.toDisplayString())
            }
            return left
        }

        private fun parseAddSub(): FormulaValue {
            var left = parseMulDiv()
            while (true) {
                val ch = peek()
                if (ch == '+' || ch == '-') {
                    pos++
                    val right = parseMulDiv()
                    val l = left.asDouble()
                    val r = right.asDouble()
                    left = FormulaValue.Num(if (ch == '+') l + r else l - r)
                } else {
                    break
                }
            }
            return left
        }

        private fun parseMulDiv(): FormulaValue {
            var left = parsePower()
            while (true) {
                val ch = peek()
                if (ch == '*' || ch == '/') {
                    pos++
                    val right = parsePower()
                    val l = left.asDouble()
                    val r = right.asDouble()
                    if (ch == '/') {
                        if (abs(r) < 1e-15) throw FormulaEvalError("#DIV/0!")
                        left = FormulaValue.Num(l / r)
                    } else {
                        left = FormulaValue.Num(l * r)
                    }
                } else {
                    break
                }
            }
            return left
        }

        private fun parsePower(): FormulaValue {
            var base = parseUnary()
            if (peek() == '^') {
                pos++
                val exp = parsePower()
                val res = base.asDouble().pow(exp.asDouble())
                if (!res.isFinite()) throw FormulaEvalError("#NUM!")
                base = FormulaValue.Num(res)
            }
            return base
        }

        private fun parseUnary(): FormulaValue {
            val ch = peek()
            if (ch == '+') {
                pos++
                return FormulaValue.Num(parseUnary().asDouble())
            }
            if (ch == '-') {
                pos++
                return FormulaValue.Num(-parseUnary().asDouble())
            }
            var value = parsePrimary()
            if (peek() == '%') {
                pos++
                value = FormulaValue.Num(value.asDouble() / 100.0)
            }
            return value
        }

        private fun parsePrimary(): FormulaValue {
            skipWhitespace()
            if (pos >= input.length) throw FormulaEvalError("#PARSE!")
            val ch = input[pos]
            if (ch == '(') {
                pos++
                val v = parseExpression()
                if (peek() != ')') throw FormulaEvalError("#PARSE!")
                pos++
                return v
            }
            if (ch == '"' || ch == '\'') {
                return FormulaValue.Str(readQuotedString(ch))
            }
            if (ch.isDigit() || ch == '.') {
                return FormulaValue.Num(readNumber())
            }
            if (ch.isLetter() || ch == '$') {
                val ident = readIdentifier()
                if (peek() == '(') {
                    pos++ // consume '('
                    return evaluateFunction(ident.uppercase(Locale.ROOT))
                }
                val coords = parseCellRef(ident) ?: when (ident.uppercase(Locale.ROOT)) {
                    "TRUE" -> return FormulaValue.Bool(true)
                    "FALSE" -> return FormulaValue.Bool(false)
                    "PI" -> return FormulaValue.Num(Math.PI)
                    else -> throw FormulaEvalError("#NAME?")
                }
                return resolveSingleCellValue(coords.first, coords.second)
            }
            throw FormulaEvalError("#PARSE!")
        }

        private fun readQuotedString(quote: Char): String {
            pos++ // skip opening quote
            val sb = StringBuilder()
            while (pos < input.length) {
                val c = input[pos++]
                if (c == quote) {
                    if (pos < input.length && input[pos] == quote) {
                        sb.append(quote)
                        pos++
                    } else {
                        return sb.toString()
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun readNumber(): Double {
            val start = pos
            var hasDot = false
            while (pos < input.length) {
                val c = input[pos]
                if (c.isDigit()) {
                    pos++
                } else if (c == '.' && !hasDot) {
                    hasDot = true
                    pos++
                } else {
                    break
                }
            }
            // Optional scientific notation e.g. 1e5
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                val saved = pos
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                val expStart = pos
                while (pos < input.length && input[pos].isDigit()) pos++
                if (pos == expStart) pos = saved
            }
            return input.substring(start, pos).toDoubleOrNull() ?: throw FormulaEvalError("#NUM!")
        }

        private fun readIdentifier(): String {
            val start = pos
            while (pos < input.length) {
                val c = input[pos]
                if (c.isLetterOrDigit() || c == '$' || c == '_') {
                    pos++
                } else if (c == '.' && pos + 1 < input.length && input[pos + 1].isLetter()) {
                    // Support dotted Excel function names like STDEV.S / STDEV.P
                    pos++
                } else {
                    break
                }
            }
            return input.substring(start, pos)
        }

        private fun resolveSingleCellValue(r: Int, c: Int): FormulaValue {
            val evaluated = lookupEvaluatedCell(r, c)
            if (evaluated.startsWith("#")) throw FormulaEvalError(evaluated)
            val trimmed = evaluated.trim()
            if (trimmed.isEmpty()) return FormulaValue.Empty
            if (trimmed.equals("TRUE", ignoreCase = true)) return FormulaValue.Bool(true)
            if (trimmed.equals("FALSE", ignoreCase = true)) return FormulaValue.Bool(false)
            val parsedNum = parseCellNumber(trimmed)
            return if (parsedNum != null) FormulaValue.Num(parsedNum) else FormulaValue.Str(trimmed)
        }

        private fun evaluateFunction(name: String): FormulaValue {
            // Lazy control-flow functions evaluated before full arg expansion
            if (name == "IF") return evaluateIfFunction()
            if (name == "IFERROR") return evaluateIfErrorFunction()

            val rawArgs = collectFunctionRawArgs()
            return when (name) {
                // ---------------- Math & Statistics ----------------
                "SUM" -> FormulaValue.Num(expandNumericArgs(rawArgs).sum())
                "AVG", "AVERAGE" -> {
                    val nums = expandNumericArgs(rawArgs)
                    if (nums.isEmpty()) throw FormulaEvalError("#DIV/0!")
                    FormulaValue.Num(nums.sum() / nums.size.toDouble())
                }
                "MIN" -> FormulaValue.Num(expandNumericArgs(rawArgs).minOrNull() ?: 0.0)
                "MAX" -> FormulaValue.Num(expandNumericArgs(rawArgs).maxOrNull() ?: 0.0)
                "COUNT" -> FormulaValue.Num(expandNumericArgs(rawArgs).size.toDouble())
                "COUNTA" -> FormulaValue.Num(countNonEmptyArgs(rawArgs).toDouble())
                "MEDIAN" -> {
                    val nums = expandNumericArgs(rawArgs).sorted()
                    if (nums.isEmpty()) throw FormulaEvalError("#NUM!")
                    val mid = nums.size / 2
                    val median = if (nums.size % 2 == 1) nums[mid] else (nums[mid - 1] + nums[mid]) / 2.0
                    FormulaValue.Num(median)
                }
                "STDEV", "STDEV.S" -> {
                    val nums = expandNumericArgs(rawArgs)
                    if (nums.size < 2) throw FormulaEvalError("#DIV/0!")
                    val mean = nums.sum() / nums.size.toDouble()
                    val variance = nums.sumOf { (it - mean).pow(2) } / (nums.size - 1).toDouble()
                    FormulaValue.Num(sqrt(variance))
                }
                "STDEVP", "STDEV.P" -> {
                    val nums = expandNumericArgs(rawArgs)
                    if (nums.isEmpty()) throw FormulaEvalError("#DIV/0!")
                    val mean = nums.sum() / nums.size.toDouble()
                    val variance = nums.sumOf { (it - mean).pow(2) } / nums.size.toDouble()
                    FormulaValue.Num(sqrt(variance))
                }
                "PERCENTILE", "PERCENTILE.INC" -> evaluatePercentile(rawArgs)
                "RANK", "RANK.EQ" -> evaluateRank(rawArgs)
                "ROUND" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val v = evalSubExpression(rawArgs[0]).asDouble()
                    val digits = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 0
                    val factor = 10.0.pow(digits.coerceIn(-8, 10))
                    val r = floor(abs(v) * factor + 0.5 + 1e-12) / factor
                    FormulaValue.Num(if (v < 0.0) -r else r)
                }
                "ROUNDUP" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val v = evalSubExpression(rawArgs[0]).asDouble()
                    if (abs(v) < 1e-15) return FormulaValue.Num(0.0)
                    val digits = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 0
                    val factor = 10.0.pow(digits.coerceIn(-8, 10))
                    val r = ceil(abs(v) * factor - 1e-12) / factor
                    FormulaValue.Num(if (v < 0.0) -r else r)
                }
                "ROUNDDOWN" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val v = evalSubExpression(rawArgs[0]).asDouble()
                    val digits = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 0
                    val factor = 10.0.pow(digits.coerceIn(-8, 10))
                    val r = floor(abs(v) * factor + 1e-12) / factor
                    FormulaValue.Num(if (v < 0.0) -r else r)
                }
                "ABS" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Num(abs(evalSubExpression(rawArgs[0]).asDouble()))
                }
                "SQRT" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val v = evalSubExpression(rawArgs[0]).asDouble()
                    if (v < 0.0) throw FormulaEvalError("#NUM!")
                    FormulaValue.Num(sqrt(v))
                }
                "POWER" -> {
                    if (rawArgs.size < 2) throw FormulaEvalError("#VALUE!")
                    val base = evalSubExpression(rawArgs[0]).asDouble()
                    val exp = evalSubExpression(rawArgs[1]).asDouble()
                    val res = base.pow(exp)
                    if (!res.isFinite()) throw FormulaEvalError("#NUM!")
                    FormulaValue.Num(res)
                }
                "MOD" -> {
                    if (rawArgs.size < 2) throw FormulaEvalError("#VALUE!")
                    val n = evalSubExpression(rawArgs[0]).asDouble()
                    val d = evalSubExpression(rawArgs[1]).asDouble()
                    if (abs(d) < 1e-15) throw FormulaEvalError("#DIV/0!")
                    FormulaValue.Num(n - d * floor(n / d))
                }
                "INT" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Num(floor(evalSubExpression(rawArgs[0]).asDouble()))
                }
                "CEILING" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val v = evalSubExpression(rawArgs[0]).asDouble()
                    val sig = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble() } ?: 1.0
                    if (abs(sig) < 1e-15) return FormulaValue.Num(0.0)
                    if (v > 0.0 && sig < 0.0) throw FormulaEvalError("#NUM!")
                    FormulaValue.Num(ceil((v / sig) - 1e-12) * sig)
                }
                "FLOOR" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val v = evalSubExpression(rawArgs[0]).asDouble()
                    val sig = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble() } ?: 1.0
                    if (abs(sig) < 1e-15) throw FormulaEvalError("#DIV/0!")
                    if (v > 0.0 && sig < 0.0) throw FormulaEvalError("#NUM!")
                    FormulaValue.Num(floor((v / sig) + 1e-12) * sig)
                }
                "PI" -> FormulaValue.Num(Math.PI)

                // ---------------- Conditional & Lookup ----------------
                "AND" -> {
                    val bools = expandBooleanArgs(rawArgs)
                    if (bools.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Bool(bools.all { it })
                }
                "OR" -> {
                    val bools = expandBooleanArgs(rawArgs)
                    if (bools.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Bool(bools.any { it })
                }
                "NOT" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Bool(!evalSubExpression(rawArgs[0]).asBoolean())
                }
                "SUMIF" -> evaluateSumIf(rawArgs)
                "COUNTIF" -> evaluateCountIf(rawArgs)
                "VLOOKUP" -> evaluateVLookup(rawArgs)
                "INDEX" -> evaluateIndex(rawArgs)
                "MATCH" -> evaluateMatch(rawArgs)
                "XLOOKUP" -> evaluateXLookup(rawArgs)

                // ---------------- Text, Finance & Date ----------------
                "CONCAT", "CONCATENATE" -> {
                    val sb = StringBuilder()
                    for (arg in rawArgs) {
                        if (arg.isBlank()) continue
                        val rangeMatch = RANGE_REF_REGEX.matchEntire(arg.trim())
                        if (rangeMatch != null) {
                            val b = parseRangeBounds(arg)
                            for (r in b.rMin..b.rMax) {
                                for (c in b.cMin..b.cMax) {
                                    val cellStr = lookupEvaluatedCell(r, c)
                                    if (cellStr.startsWith("#")) throw FormulaEvalError(cellStr)
                                    sb.append(cellStr)
                                }
                            }
                        } else {
                            sb.append(evalSubExpression(arg).toDisplayString())
                        }
                    }
                    FormulaValue.Str(sb.toString())
                }
                "LEN" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Num(evalSubExpression(rawArgs[0]).toDisplayString().length.toDouble())
                }
                "LEFT" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val s = evalSubExpression(rawArgs[0]).toDisplayString()
                    val n = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 1
                    if (n < 0) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(s.take(n))
                }
                "RIGHT" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    val s = evalSubExpression(rawArgs[0]).toDisplayString()
                    val n = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 1
                    if (n < 0) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(s.takeLast(n))
                }
                "MID" -> {
                    if (rawArgs.size < 3) throw FormulaEvalError("#VALUE!")
                    val s = evalSubExpression(rawArgs[0]).toDisplayString()
                    val start = evalSubExpression(rawArgs[1]).asDouble().toInt()
                    val count = evalSubExpression(rawArgs[2]).asDouble().toInt()
                    if (start < 1 || count < 0) throw FormulaEvalError("#VALUE!")
                    val idx = start - 1
                    FormulaValue.Str(if (idx >= s.length || count == 0) "" else s.substring(idx, min(s.length, idx + count)))
                }
                "UPPER" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(evalSubExpression(rawArgs[0]).toDisplayString().uppercase(Locale.ROOT))
                }
                "LOWER" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(evalSubExpression(rawArgs[0]).toDisplayString().lowercase(Locale.ROOT))
                }
                "TRIM" -> {
                    if (rawArgs.isEmpty()) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(evalSubExpression(rawArgs[0]).toDisplayString().trim().replace(MULTI_SPACE_REGEX, " "))
                }
                "PMT" -> {
                    if (rawArgs.size < 3) throw FormulaEvalError("#VALUE!")
                    val rate = evalSubExpression(rawArgs[0]).asDouble()
                    val nper = evalSubExpression(rawArgs[1]).asDouble()
                    val pv = evalSubExpression(rawArgs[2]).asDouble()
                    val fv = rawArgs.getOrNull(3)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble() } ?: 0.0
                    val type = rawArgs.getOrNull(4)?.takeIf { it.isNotBlank() }?.let {
                        if (abs(evalSubExpression(it).asDouble()) > 1e-12) 1.0 else 0.0
                    } ?: 0.0
                    if (abs(nper) < 1e-12) throw FormulaEvalError("#DIV/0!")
                    val pmt = if (abs(rate) < 1e-12) {
                        -(pv + fv) / nper
                    } else {
                        val pvif = (1.0 + rate).pow(nper)
                        if (!pvif.isFinite() || abs(pvif - 1.0) < 1e-15) throw FormulaEvalError("#NUM!")
                        -rate * (pv * pvif + fv) / ((pvif - 1.0) * (1.0 + rate * type))
                    }
                    if (!pmt.isFinite()) throw FormulaEvalError("#NUM!")
                    FormulaValue.Num(pmt)
                }
                "NPV" -> evaluateNpv(rawArgs)
                "IRR" -> evaluateIrr(rawArgs)
                "TODAY" -> {
                    if (rawArgs.any { it.isNotBlank() }) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()))
                }
                "NOW" -> {
                    if (rawArgs.any { it.isNotBlank() }) throw FormulaEvalError("#VALUE!")
                    FormulaValue.Str(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()))
                }
                "DAYS" -> evaluateDays(rawArgs)
                "DATEDIF" -> evaluateDateDif(rawArgs)
                else -> throw FormulaEvalError("#NAME?")
            }
        }

        private fun evaluateIfFunction(): FormulaValue {
            val args = collectFunctionRawArgs()
            if (args.size < 2) throw FormulaEvalError("#VALUE!")
            val condPassed = evalSubExpression(args[0]).asBoolean()
            val chosen = if (condPassed) args[1] else args.getOrElse(2) { "FALSE" }
            return evalSubExpression(chosen)
        }

        private fun evaluateIfErrorFunction(): FormulaValue {
            val args = collectFunctionRawArgs()
            if (args.size < 2) throw FormulaEvalError("#VALUE!")
            return try {
                val primary = evalSubExpression(args[0])
                val isErrVal = when (primary) {
                    is FormulaValue.Num -> !primary.value.isFinite()
                    is FormulaValue.Str -> primary.value.startsWith("#")
                    else -> false
                }
                if (isErrVal) evalSubExpression(args[1]) else primary
            } catch (err: FormulaEvalError) {
                if (err.code == "#CIRC!" || err.code == "#CYCLE!") throw err
                evalSubExpression(args[1])
            } catch (_: Throwable) {
                evalSubExpression(args[1])
            }
        }

        private fun evaluateIndex(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 2..3) throw FormulaEvalError("#VALUE!")
            val bounds = parseRangeBounds(rawArgs[0])
            val rowCount = bounds.rMax - bounds.rMin + 1
            val colCount = bounds.cMax - bounds.cMin + 1
            val arg1 = evalSubExpression(rawArgs[1]).asDouble().toInt()
            val arg2 = rawArgs.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() }
            val (rowIdx, colIdx) = if (arg2 == null) {
                if (rowCount == 1 && colCount > 1) 1 to arg1 else arg1 to 1
            } else {
                arg1 to arg2
            }
            if (rowIdx < 1 || colIdx < 1) throw FormulaEvalError("#VALUE!")
            if (rowIdx > rowCount || colIdx > colCount) throw FormulaEvalError("#REF!")
            return resolveSingleCellValue(bounds.rMin + rowIdx - 1, bounds.cMin + colIdx - 1)
        }

        private fun evaluateMatch(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 2..3) throw FormulaEvalError("#VALUE!")
            val lookupVal = evalSubExpression(rawArgs[0])
            val bounds = parseRangeBounds(rawArgs[1])
            val rowCount = bounds.rMax - bounds.rMin + 1
            val colCount = bounds.cMax - bounds.cMin + 1
            if (rowCount > 1 && colCount > 1) throw FormulaEvalError("#N/A")
            val matchType = rawArgs.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 1

            val coords = if (colCount == 1) {
                (bounds.rMin..bounds.rMax).map { r -> r to bounds.cMin }
            } else {
                (bounds.cMin..bounds.cMax).map { c -> bounds.rMin to c }
            }

            val lookupNum = (lookupVal as? FormulaValue.Num)?.value ?: parseCellNumber(lookupVal.toDisplayString())
            val lookupStr = lookupVal.toDisplayString()

            if (matchType == 0) {
                coords.forEachIndexed { idx, (r, c) ->
                    val keyStr = lookupEvaluatedCell(r, c)
                    if (keyStr.startsWith("#")) return@forEachIndexed
                    val keyNum = parseCellNumber(keyStr)
                    val matched = when {
                        lookupVal is FormulaValue.Bool -> keyStr.trim().equals(if (lookupVal.value) "TRUE" else "FALSE", ignoreCase = true)
                        lookupNum != null && keyNum != null -> abs(lookupNum - keyNum) <= 1e-12
                        lookupStr.contains('*') || lookupStr.contains('?') -> wildcardMatch(keyStr.trim(), lookupStr.trim())
                        else -> keyStr.trim().equals(lookupStr.trim(), ignoreCase = true)
                    }
                    if (matched) return FormulaValue.Num((idx + 1).toDouble())
                }
                throw FormulaEvalError("#N/A")
            }

            var bestPos = -1
            for (idx in coords.indices) {
                val (r, c) = coords[idx]
                val keyStr = lookupEvaluatedCell(r, c)
                if (keyStr.isBlank() || keyStr.startsWith("#")) continue
                val keyNum = parseCellNumber(keyStr)
                val cmp = if (lookupNum != null && keyNum != null) {
                    when {
                        abs(keyNum - lookupNum) <= 1e-12 -> 0
                        keyNum < lookupNum -> -1
                        else -> 1
                    }
                } else {
                    keyStr.trim().compareTo(lookupStr.trim(), ignoreCase = true)
                }
                if (matchType > 0) {
                    if (cmp <= 0) bestPos = idx + 1 else break
                } else {
                    if (cmp >= 0) bestPos = idx + 1 else break
                }
            }
            if (bestPos < 0) throw FormulaEvalError("#N/A")
            return FormulaValue.Num(bestPos.toDouble())
        }

        private fun evaluateXLookup(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 3..6) throw FormulaEvalError("#VALUE!")
            val lookupVal = evalSubExpression(rawArgs[0])
            val lookupBounds = parseRangeBounds(rawArgs[1])
            val returnBounds = parseRangeBounds(rawArgs[2])

            val lookupRows = lookupBounds.rMax - lookupBounds.rMin + 1
            val lookupCols = lookupBounds.cMax - lookupBounds.cMin + 1
            val returnRows = returnBounds.rMax - returnBounds.rMin + 1
            val returnCols = returnBounds.cMax - returnBounds.cMin + 1

            val isVertical = lookupCols == 1
            val isHorizontal = lookupRows == 1
            if (!isVertical && !isHorizontal) throw FormulaEvalError("#VALUE!")

            val len = if (isVertical) lookupRows else lookupCols
            if (isVertical && returnRows != len) throw FormulaEvalError("#VALUE!")
            if (!isVertical && returnCols != len) throw FormulaEvalError("#VALUE!")

            val matchMode = rawArgs.getOrNull(4)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 0
            val searchMode = rawArgs.getOrNull(5)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 1
            val indices = if (searchMode < 0) (len - 1 downTo 0).toList() else (0 until len).toList()

            val lookupNum = (lookupVal as? FormulaValue.Num)?.value ?: parseCellNumber(lookupVal.toDisplayString())
            val lookupStr = lookupVal.toDisplayString().trim()

            fun lookupStrAt(k: Int): String {
                val r = if (isVertical) lookupBounds.rMin + k else lookupBounds.rMin
                val c = if (isVertical) lookupBounds.cMin else lookupBounds.cMin + k
                return lookupEvaluatedCell(r, c)
            }

            fun returnAt(k: Int): FormulaValue {
                val r = if (isVertical) returnBounds.rMin + k else returnBounds.rMin
                val c = if (isVertical) returnBounds.cMin else returnBounds.cMin + k
                return resolveSingleCellValue(r, c)
            }

            fun cmpToLookup(keyStr: String): Int {
                val keyNum = parseCellNumber(keyStr)
                return if (lookupNum != null && keyNum != null) {
                    when {
                        abs(keyNum - lookupNum) <= 1e-12 -> 0
                        keyNum < lookupNum -> -1
                        else -> 1
                    }
                } else {
                    keyStr.trim().compareTo(lookupStr, ignoreCase = true)
                }
            }

            var matchedIdx = -1
            when (matchMode) {
                0, 2 -> {
                    for (k in indices) {
                        val keyStr = lookupStrAt(k)
                        if (keyStr.startsWith("#")) continue
                        val keyNum = parseCellNumber(keyStr)
                        val hit = when {
                            lookupVal is FormulaValue.Bool -> keyStr.trim().equals(if (lookupVal.value) "TRUE" else "FALSE", ignoreCase = true)
                            matchMode == 2 && (lookupStr.contains('*') || lookupStr.contains('?')) -> wildcardMatch(keyStr.trim(), lookupStr)
                            lookupNum != null && keyNum != null -> abs(lookupNum - keyNum) <= 1e-12
                            else -> keyStr.trim().equals(lookupStr, ignoreCase = true)
                        }
                        if (hit) {
                            matchedIdx = k
                            break
                        }
                    }
                }
                -1 -> {
                    // Exact match or next smaller item
                    var bestSmallerIdx = -1
                    var bestSmallerStr = ""
                    var bestSmallerNum: Double? = null
                    for (k in indices) {
                        val keyStr = lookupStrAt(k)
                        if (keyStr.isBlank() || keyStr.startsWith("#")) continue
                        val cmp = cmpToLookup(keyStr)
                        if (cmp == 0) {
                            matchedIdx = k
                            break
                        }
                        if (cmp < 0) {
                            val keyNum = parseCellNumber(keyStr)
                            val isCloser = if (bestSmallerIdx < 0) {
                                true
                            } else if (keyNum != null && bestSmallerNum != null) {
                                keyNum > bestSmallerNum
                            } else {
                                keyStr.trim().compareTo(bestSmallerStr, ignoreCase = true) > 0
                            }
                            if (isCloser) {
                                bestSmallerIdx = k
                                bestSmallerStr = keyStr.trim()
                                bestSmallerNum = keyNum
                            }
                        }
                    }
                    if (matchedIdx < 0) matchedIdx = bestSmallerIdx
                }
                1 -> {
                    // Exact match or next larger item
                    var bestLargerIdx = -1
                    var bestLargerStr = ""
                    var bestLargerNum: Double? = null
                    for (k in indices) {
                        val keyStr = lookupStrAt(k)
                        if (keyStr.isBlank() || keyStr.startsWith("#")) continue
                        val cmp = cmpToLookup(keyStr)
                        if (cmp == 0) {
                            matchedIdx = k
                            break
                        }
                        if (cmp > 0) {
                            val keyNum = parseCellNumber(keyStr)
                            val isCloser = if (bestLargerIdx < 0) {
                                true
                            } else if (keyNum != null && bestLargerNum != null) {
                                keyNum < bestLargerNum
                            } else {
                                keyStr.trim().compareTo(bestLargerStr, ignoreCase = true) < 0
                            }
                            if (isCloser) {
                                bestLargerIdx = k
                                bestLargerStr = keyStr.trim()
                                bestLargerNum = keyNum
                            }
                        }
                    }
                    if (matchedIdx < 0) matchedIdx = bestLargerIdx
                }
                else -> throw FormulaEvalError("#VALUE!")
            }

            if (matchedIdx >= 0) return returnAt(matchedIdx)
            val fallbackRaw = rawArgs.getOrNull(3)
            if (fallbackRaw != null && fallbackRaw.isNotBlank()) {
                return evalSubExpression(fallbackRaw)
            }
            throw FormulaEvalError("#N/A")
        }

        private fun evaluateNpv(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size < 2) throw FormulaEvalError("#VALUE!")
            val rate = evalSubExpression(rawArgs[0]).asDouble()
            if (abs(1.0 + rate) < 1e-15) throw FormulaEvalError("#DIV/0!")
            val cashFlows = expandNumericArgs(rawArgs.drop(1))
            if (cashFlows.isEmpty()) throw FormulaEvalError("#VALUE!")
            var npv = 0.0
            var denom = 1.0 + rate
            for (cf in cashFlows) {
                if (!denom.isFinite() || abs(denom) < 1e-15) throw FormulaEvalError("#NUM!")
                npv += cf / denom
                denom *= (1.0 + rate)
            }
            if (!npv.isFinite()) throw FormulaEvalError("#NUM!")
            return FormulaValue.Num(npv)
        }

        private fun evaluateIrr(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 1..2) throw FormulaEvalError("#VALUE!")
            val cashFlows = expandNumericArgs(listOf(rawArgs[0]))
            if (cashFlows.size < 2) throw FormulaEvalError("#NUM!")
            val hasPos = cashFlows.any { it > 1e-12 }
            val hasNeg = cashFlows.any { it < -1e-12 }
            if (!hasPos || !hasNeg) throw FormulaEvalError("#NUM!")
            val initialGuess = rawArgs.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble() } ?: 0.1

            fun npvAt(r: Double): Double {
                val base = 1.0 + r
                if (base <= 1e-9) return Double.NaN
                var acc = 0.0
                var pow = 1.0
                for (cf in cashFlows) {
                    acc += cf / pow
                    pow *= base
                    if (!acc.isFinite() || !pow.isFinite()) return Double.NaN
                }
                return acc
            }

            fun dNpvAt(r: Double): Double {
                val base = 1.0 + r
                if (base <= 1e-9) return Double.NaN
                var acc = 0.0
                var pow = base
                for (t in 1 until cashFlows.size) {
                    pow *= base
                    acc -= (t.toDouble() * cashFlows[t]) / pow
                    if (!acc.isFinite() || !pow.isFinite()) return Double.NaN
                }
                return acc
            }

            fun solveNewton(startGuess: Double): Double? {
                var r = startGuess.coerceAtLeast(-0.95)
                for (iter in 0 until 100) {
                    val f = npvAt(r)
                    if (!f.isFinite()) return null
                    if (abs(f) < 1e-9) return r
                    val df = dNpvAt(r)
                    if (!df.isFinite() || abs(df) < 1e-15) return null
                    var nextR = r - f / df
                    if (nextR <= -0.999) {
                        nextR = (r - 0.99) / 2.0
                    }
                    if (!nextR.isFinite()) return null
                    if (abs(nextR - r) < 1e-9) {
                        return if (abs(npvAt(nextR)) < 1e-5) nextR else null
                    }
                    r = nextR
                }
                return if (abs(npvAt(r)) < 1e-5) r else null
            }

            val guesses = listOf(initialGuess, 0.1, 0.0, 0.25, -0.1, 0.5, -0.5, 1.0)
            for (g in guesses) {
                val solved = solveNewton(g)
                if (solved != null && solved.isFinite()) {
                    return FormulaValue.Num(solved)
                }
            }

            // Fallback safeguarded bisection across [-0.95, 5.0]
            val gridPts = listOf(-0.95, -0.75, -0.5, -0.25, -0.1, 0.0, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0)
            for (i in 0 until gridPts.lastIndex) {
                var lo = gridPts[i]
                var hi = gridPts[i + 1]
                var fLo = npvAt(lo)
                val fHi = npvAt(hi)
                if (!fLo.isFinite() || !fHi.isFinite()) continue
                if (fLo * fHi <= 0.0) {
                    repeat(80) {
                        val mid = (lo + hi) * 0.5
                        val fMid = npvAt(mid)
                        if (!fMid.isFinite()) return@repeat
                        if (abs(fMid) < 1e-9 || abs(hi - lo) < 1e-10) {
                            return FormulaValue.Num(mid)
                        }
                        if (fLo * fMid <= 0.0) {
                            hi = mid
                        } else {
                            lo = mid
                            fLo = fMid
                        }
                    }
                    return FormulaValue.Num((lo + hi) * 0.5)
                }
            }
            throw FormulaEvalError("#NUM!")
        }

        private fun evaluatePercentile(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size != 2) throw FormulaEvalError("#VALUE!")
            val nums = expandNumericArgs(listOf(rawArgs[0])).sorted()
            if (nums.isEmpty()) throw FormulaEvalError("#NUM!")
            val k = evalSubExpression(rawArgs[1]).asDouble()
            if (k < 0.0 || k > 1.0) throw FormulaEvalError("#NUM!")
            val idx = k * (nums.size - 1).toDouble()
            val lo = floor(idx).toInt().coerceIn(0, nums.lastIndex)
            val hi = ceil(idx).toInt().coerceIn(0, nums.lastIndex)
            val frac = idx - lo.toDouble()
            return FormulaValue.Num(nums[lo] + frac * (nums[hi] - nums[lo]))
        }

        private fun evaluateRank(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 2..3) throw FormulaEvalError("#VALUE!")
            val target = evalSubExpression(rawArgs[0]).asDouble()
            val nums = expandNumericArgs(listOf(rawArgs[1]))
            if (nums.isEmpty()) throw FormulaEvalError("#N/A")
            val exists = nums.any { abs(it - target) <= 1e-12 }
            if (!exists) throw FormulaEvalError("#N/A")
            val order = rawArgs.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asDouble().toInt() } ?: 0
            val rank = if (order == 0) {
                1 + nums.count { it > target + 1e-12 }
            } else {
                1 + nums.count { it < target - 1e-12 }
            }
            return FormulaValue.Num(rank.toDouble())
        }

        private fun evaluateDays(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size != 2) throw FormulaEvalError("#VALUE!")
            val endDate = parseFormulaDate(evalSubExpression(rawArgs[0])) ?: throw FormulaEvalError("#VALUE!")
            val startDate = parseFormulaDate(evalSubExpression(rawArgs[1])) ?: throw FormulaEvalError("#VALUE!")
            return FormulaValue.Num(ChronoUnit.DAYS.between(startDate, endDate).toDouble())
        }

        private fun evaluateDateDif(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size != 3) throw FormulaEvalError("#VALUE!")
            val startDate = parseFormulaDate(evalSubExpression(rawArgs[0])) ?: throw FormulaEvalError("#VALUE!")
            val endDate = parseFormulaDate(evalSubExpression(rawArgs[1])) ?: throw FormulaEvalError("#VALUE!")
            if (startDate.isAfter(endDate)) throw FormulaEvalError("#NUM!")
            val unit = evalSubExpression(rawArgs[2]).toDisplayString().trim().uppercase(Locale.ROOT)
            val value: Long = when (unit) {
                "D" -> ChronoUnit.DAYS.between(startDate, endDate)
                "M" -> ChronoUnit.MONTHS.between(startDate, endDate)
                "Y" -> ChronoUnit.YEARS.between(startDate, endDate)
                "YM" -> Period.between(startDate, endDate).months.toLong()
                "MD" -> Period.between(startDate, endDate).days.toLong()
                "YD" -> {
                    val shifted = runCatching {
                        startDate.withYear(endDate.year)
                    }.getOrElse {
                        LocalDate.of(endDate.year, startDate.monthValue, min(startDate.dayOfMonth, 28))
                    }
                    val base = if (shifted.isAfter(endDate)) {
                        runCatching {
                            startDate.withYear(endDate.year - 1)
                        }.getOrElse {
                            LocalDate.of(endDate.year - 1, startDate.monthValue, min(startDate.dayOfMonth, 28))
                        }
                    } else {
                        shifted
                    }
                    ChronoUnit.DAYS.between(base, endDate)
                }
                else -> throw FormulaEvalError("#NUM!")
            }
            return FormulaValue.Num(value.toDouble())
        }

        private fun parseFormulaDate(v: FormulaValue): LocalDate? = when (v) {
            is FormulaValue.Num -> {
                val serial = floor(v.value).toLong()
                if (serial in 1L..2_958_465L) {
                    runCatching { LocalDate.of(1899, 12, 30).plusDays(serial) }.getOrNull()
                } else {
                    null
                }
            }
            is FormulaValue.Str -> {
                val raw = v.value.trim()
                val datePart = raw.substringBefore(' ').substringBefore('T').trim()
                val ymd = DATE_YMD_REGEX.matchEntire(datePart)
                if (ymd != null) {
                    runCatching {
                        LocalDate.of(
                            ymd.groupValues[1].toInt(),
                            ymd.groupValues[2].toInt(),
                            ymd.groupValues[3].toInt(),
                        )
                    }.getOrNull()
                } else {
                    val cn = DATE_CN_REGEX.matchEntire(datePart)
                    if (cn != null) {
                        runCatching {
                            LocalDate.of(
                                cn.groupValues[1].toInt(),
                                cn.groupValues[2].toInt(),
                                cn.groupValues[3].toInt(),
                            )
                        }.getOrNull()
                    } else {
                        raw.toDoubleOrNull()?.let { n ->
                            val serial = floor(n).toLong()
                            if (serial in 1L..2_958_465L) {
                                runCatching { LocalDate.of(1899, 12, 30).plusDays(serial) }.getOrNull()
                            } else {
                                null
                            }
                        }
                    }
                }
            }
            else -> null
        }

        private fun evaluateSumIf(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 2..3) throw FormulaEvalError("#VALUE!")
            val criteriaBounds = parseRangeBounds(rawArgs[0])
            val criteriaVal = evalSubExpression(rawArgs[1])
            val sumBounds = if (rawArgs.size == 3 && rawArgs[2].isNotBlank()) {
                parseRangeBounds(rawArgs[2])
            } else {
                criteriaBounds
            }
            var total = 0.0
            val rowSpan = criteriaBounds.rMax - criteriaBounds.rMin
            val colSpan = criteriaBounds.cMax - criteriaBounds.cMin
            for (dr in 0..rowSpan) {
                for (dc in 0..colSpan) {
                    val cellStr = lookupEvaluatedCell(criteriaBounds.rMin + dr, criteriaBounds.cMin + dc)
                    if (cellStr.startsWith("#")) continue
                    if (matchesCriteria(cellStr, criteriaVal)) {
                        val targetStr = lookupEvaluatedCell(sumBounds.rMin + dr, sumBounds.cMin + dc)
                        if (targetStr.startsWith("#")) throw FormulaEvalError(targetStr)
                        val num = parseCellNumber(targetStr)
                        if (num != null) total += num
                    }
                }
            }
            return FormulaValue.Num(total)
        }

        private fun evaluateCountIf(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size != 2) throw FormulaEvalError("#VALUE!")
            val bounds = parseRangeBounds(rawArgs[0])
            val criteriaVal = evalSubExpression(rawArgs[1])
            var count = 0
            for (r in bounds.rMin..bounds.rMax) {
                for (c in bounds.cMin..bounds.cMax) {
                    val cellStr = lookupEvaluatedCell(r, c)
                    if (matchesCriteria(cellStr, criteriaVal)) count++
                }
            }
            return FormulaValue.Num(count.toDouble())
        }

        private fun evaluateVLookup(rawArgs: List<String>): FormulaValue {
            if (rawArgs.size !in 3..4) throw FormulaEvalError("#VALUE!")
            val lookupVal = evalSubExpression(rawArgs[0])
            val bounds = parseRangeBounds(rawArgs[1])
            val colIndex = evalSubExpression(rawArgs[2]).asDouble().toInt()
            val width = bounds.cMax - bounds.cMin + 1
            if (colIndex < 1) throw FormulaEvalError("#VALUE!")
            if (colIndex > width) throw FormulaEvalError("#REF!")
            val approximate = rawArgs.getOrNull(3)?.takeIf { it.isNotBlank() }?.let { evalSubExpression(it).asBoolean() } ?: true

            val lookupNum = (lookupVal as? FormulaValue.Num)?.value ?: parseCellNumber(lookupVal.toDisplayString())
            val lookupStr = lookupVal.toDisplayString()
            val targetCol = bounds.cMin + colIndex - 1

            if (!approximate) {
                for (r in bounds.rMin..bounds.rMax) {
                    val keyStr = lookupEvaluatedCell(r, bounds.cMin)
                    if (keyStr.startsWith("#")) continue
                    val keyNum = parseCellNumber(keyStr)
                    val matched = when {
                        lookupVal is FormulaValue.Bool -> keyStr.trim().equals(if (lookupVal.value) "TRUE" else "FALSE", ignoreCase = true)
                        lookupNum != null && keyNum != null -> abs(lookupNum - keyNum) <= 1e-12
                        lookupStr.contains('*') || lookupStr.contains('?') -> wildcardMatch(keyStr.trim(), lookupStr.trim())
                        else -> keyStr.trim().equals(lookupStr.trim(), ignoreCase = true)
                    }
                    if (matched) return resolveSingleCellValue(r, targetCol)
                }
                throw FormulaEvalError("#N/A")
            }

            // Approximate match (ascending sorted first column)
            var bestRow = -1
            for (r in bounds.rMin..bounds.rMax) {
                val keyStr = lookupEvaluatedCell(r, bounds.cMin)
                if (keyStr.isBlank() || keyStr.startsWith("#")) continue
                val keyNum = parseCellNumber(keyStr)
                val cmp = if (lookupNum != null && keyNum != null) {
                    when {
                        abs(keyNum - lookupNum) <= 1e-12 -> 0
                        keyNum < lookupNum -> -1
                        else -> 1
                    }
                } else {
                    keyStr.trim().compareTo(lookupStr.trim(), ignoreCase = true)
                }
                if (cmp <= 0) {
                    bestRow = r
                } else {
                    break
                }
            }
            if (bestRow < 0) throw FormulaEvalError("#N/A")
            return resolveSingleCellValue(bestRow, targetCol)
        }

        private fun compareFormulaValues(left: FormulaValue, right: FormulaValue, op: String): Boolean {
            if ((left is FormulaValue.Empty && right is FormulaValue.Str) ||
                (left is FormulaValue.Str && right is FormulaValue.Empty)
            ) {
                return compareStrings(left.toDisplayString(), right.toDisplayString(), op)
            }
            if (left is FormulaValue.Bool && right is FormulaValue.Bool) {
                val cmp = left.value.compareTo(right.value)
                return when (op) {
                    "=" -> cmp == 0
                    "<>", "!=" -> cmp != 0
                    ">" -> cmp > 0
                    "<" -> cmp < 0
                    ">=" -> cmp >= 0
                    "<=" -> cmp <= 0
                    else -> false
                }
            }
            val lNum = when (left) {
                is FormulaValue.Num -> left.value
                FormulaValue.Empty -> 0.0
                is FormulaValue.Bool -> if (left.value) 1.0 else 0.0
                is FormulaValue.Str -> parseCellNumber(left.value)
            }
            val rNum = when (right) {
                is FormulaValue.Num -> right.value
                FormulaValue.Empty -> 0.0
                is FormulaValue.Bool -> if (right.value) 1.0 else 0.0
                is FormulaValue.Str -> parseCellNumber(right.value)
            }
            if (lNum != null && rNum != null) {
                return when (op) {
                    ">=" -> lNum >= rNum - 1e-12
                    "<=" -> lNum <= rNum + 1e-12
                    "<>", "!=" -> abs(lNum - rNum) > 1e-12
                    "=" -> abs(lNum - rNum) <= 1e-12
                    ">" -> lNum > rNum + 1e-12
                    "<" -> lNum < rNum - 1e-12
                    else -> false
                }
            }
            return compareStrings(left.toDisplayString(), right.toDisplayString(), op)
        }

        private fun compareStrings(ls: String, rs: String, op: String): Boolean = when (op) {
            "=" -> ls.equals(rs, ignoreCase = true)
            "<>", "!=" -> !ls.equals(rs, ignoreCase = true)
            else -> ls.compareTo(rs, ignoreCase = true).let { cmp ->
                when (op) {
                    ">" -> cmp > 0
                    "<" -> cmp < 0
                    ">=" -> cmp >= 0
                    "<=" -> cmp <= 0
                    else -> false
                }
            }
        }

        private fun matchesCriteria(cellStr: String, criteria: FormulaValue): Boolean {
            val cellTrim = cellStr.trim()
            val cellNum = parseCellNumber(cellTrim)
            return when (criteria) {
                FormulaValue.Empty -> cellTrim.isEmpty()
                is FormulaValue.Num -> cellNum != null && abs(cellNum - criteria.value) <= 1e-12
                is FormulaValue.Bool -> cellTrim.equals(if (criteria.value) "TRUE" else "FALSE", ignoreCase = true)
                is FormulaValue.Str -> {
                    val raw = criteria.value
                    val op = listOf(">=", "<=", "<>", "!=", ">", "<", "=").firstOrNull { raw.startsWith(it) }
                    val rhs = if (op != null) raw.substring(op.length) else raw
                    val effectiveOp = op ?: "="
                    val rhsNum = parseCellNumber(rhs)
                    when (effectiveOp) {
                        ">", ">=", "<", "<=" -> {
                            if (rhsNum != null) {
                                if (cellNum == null) false
                                else when (effectiveOp) {
                                    ">" -> cellNum > rhsNum + 1e-12
                                    ">=" -> cellNum >= rhsNum - 1e-12
                                    "<" -> cellNum < rhsNum - 1e-12
                                    "<=" -> cellNum <= rhsNum + 1e-12
                                    else -> false
                                }
                            } else {
                                if (cellTrim.isEmpty()) false
                                else compareStrings(cellTrim, rhs.trim(), effectiveOp)
                            }
                        }
                        "=" -> matchCriteriaEquality(cellTrim, cellNum, rhs, rhsNum)
                        "<>", "!=" -> !matchCriteriaEquality(cellTrim, cellNum, rhs, rhsNum)
                        else -> false
                    }
                }
            }
        }

        private fun matchCriteriaEquality(
            cellTrim: String,
            cellNum: Double?,
            rhs: String,
            rhsNum: Double?,
        ): Boolean {
            val rhsTrim = rhs.trim()
            if (rhsTrim.isEmpty()) return cellTrim.isEmpty()
            if (rhsTrim.contains('*') || rhsTrim.contains('?')) {
                return wildcardMatch(cellTrim, rhsTrim)
            }
            if (cellNum != null && rhsNum != null) {
                return abs(cellNum - rhsNum) <= 1e-12
            }
            return cellTrim.equals(rhsTrim, ignoreCase = true)
        }

        private fun wildcardMatch(text: String, pattern: String): Boolean {
            val regexStr = buildString {
                append("^")
                for (c in pattern) {
                    when (c) {
                        '*' -> append(".*")
                        '?' -> append(".")
                        else -> append(Regex.escape(c.toString()))
                    }
                }
                append("$")
            }
            return Regex(regexStr, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).matches(text)
        }

        private fun parseRangeBounds(rawRef: String): RangeBounds {
            val trimmed = rawRef.trim()
            val rangeMatch = RANGE_REF_REGEX.matchEntire(trimmed)
            if (rangeMatch != null) {
                val startRef = parseCellRef(rangeMatch.groupValues[1]) ?: throw FormulaEvalError("#REF!")
                val endRef = parseCellRef(rangeMatch.groupValues[2]) ?: throw FormulaEvalError("#REF!")
                val rMin = min(startRef.first, endRef.first)
                val rMax = max(startRef.first, endRef.first).coerceAtMost(rMin + MAX_RANGE_SPAN)
                val cMin = min(startRef.second, endRef.second)
                val cMax = max(startRef.second, endRef.second).coerceAtMost(cMin + MAX_RANGE_SPAN)
                return RangeBounds(rMin, rMax, cMin, cMax)
            }
            val single = parseCellRef(trimmed) ?: throw FormulaEvalError("#REF!")
            return RangeBounds(single.first, single.first, single.second, single.second)
        }

        private fun collectFunctionRawArgs(): List<String> {
            val args = mutableListOf<String>()
            skipWhitespace()
            if (pos < input.length && input[pos] == ')') {
                pos++
                return args
            }
            var depthParen = 0
            var inQuote: Char? = null
            var argStart = pos
            while (pos < input.length) {
                val c = input[pos]
                if (inQuote != null) {
                    if (c == inQuote) inQuote = null
                    pos++
                } else {
                    when (c) {
                        '"', '\'' -> {
                            inQuote = c
                            pos++
                        }
                        '(' -> {
                            depthParen++
                            pos++
                        }
                        ')' -> {
                            if (depthParen == 0) {
                                args.add(input.substring(argStart, pos).trim())
                                pos++ // consume ')'
                                return args
                            }
                            depthParen--
                            pos++
                        }
                        ',' -> {
                            if (depthParen == 0) {
                                args.add(input.substring(argStart, pos).trim())
                                pos++
                                argStart = pos
                            } else {
                                pos++
                            }
                        }
                        else -> pos++
                    }
                }
            }
            throw FormulaEvalError("#PARSE!")
        }

        private fun expandNumericArgs(rawArgs: List<String>): List<Double> {
            val out = mutableListOf<Double>()
            for (arg in rawArgs) {
                if (arg.isBlank()) continue
                val rangeMatch = RANGE_REF_REGEX.matchEntire(arg.trim())
                if (rangeMatch != null) {
                    val b = parseRangeBounds(arg)
                    for (r in b.rMin..b.rMax) {
                        for (c in b.cMin..b.cMax) {
                            val cellStr = lookupEvaluatedCell(r, c)
                            if (cellStr.startsWith("#")) throw FormulaEvalError(cellStr)
                            val num = parseCellNumber(cellStr)
                            if (num != null) out.add(num)
                        }
                    }
                } else {
                    val singleRef = parseCellRef(arg.trim())
                    if (singleRef != null) {
                        val cellStr = lookupEvaluatedCell(singleRef.first, singleRef.second)
                        if (cellStr.startsWith("#")) throw FormulaEvalError(cellStr)
                        val num = parseCellNumber(cellStr)
                        if (num != null) out.add(num)
                    } else {
                        out.add(evalSubExpression(arg).asDouble())
                    }
                }
            }
            return out
        }

        private fun expandBooleanArgs(rawArgs: List<String>): List<Boolean> {
            val out = mutableListOf<Boolean>()
            for (arg in rawArgs) {
                if (arg.isBlank()) continue
                val rangeMatch = RANGE_REF_REGEX.matchEntire(arg.trim())
                if (rangeMatch != null) {
                    val b = parseRangeBounds(arg)
                    for (r in b.rMin..b.rMax) {
                        for (c in b.cMin..b.cMax) {
                            val cellStr = lookupEvaluatedCell(r, c)
                            if (cellStr.startsWith("#")) throw FormulaEvalError(cellStr)
                            val t = cellStr.trim()
                            when {
                                t.equals("TRUE", ignoreCase = true) -> out.add(true)
                                t.equals("FALSE", ignoreCase = true) -> out.add(false)
                                else -> parseCellNumber(t)?.let { out.add(abs(it) > 1e-12) }
                            }
                        }
                    }
                } else {
                    out.add(evalSubExpression(arg).asBoolean())
                }
            }
            return out
        }

        private fun countNonEmptyArgs(rawArgs: List<String>): Int {
            var count = 0
            for (arg in rawArgs) {
                if (arg.isBlank()) continue
                val rangeMatch = RANGE_REF_REGEX.matchEntire(arg.trim())
                if (rangeMatch != null) {
                    val b = parseRangeBounds(arg)
                    for (r in b.rMin..b.rMax) {
                        for (c in b.cMin..b.cMax) {
                            val cellStr = lookupEvaluatedCell(r, c)
                            if (cellStr.isNotBlank()) count++
                        }
                    }
                } else {
                    val v = evalSubExpression(arg).toDisplayString()
                    if (v.isNotBlank()) count++
                }
            }
            return count
        }

        private fun evalSubExpression(sub: String): FormulaValue {
            val trimmed = sub.trim()
            if (trimmed.isEmpty()) return FormulaValue.Empty
            return FormulaParser(trimmed, grid, visited, depth, exprDepth + 1, evalCache).parseTopLevel()
        }
    }

    private fun parseCellNumber(raw: String): Double? {
        val t = raw.trim().replace(",", "")
        if (t.isEmpty()) return null
        if (t.endsWith("%")) {
            val base = t.dropLast(1).toDoubleOrNull() ?: return null
            return if (base.isFinite()) base / 100.0 else null
        }
        val d = t.toDoubleOrNull() ?: return null
        return if (d.isFinite()) d else null
    }

    private data class XlsxWorkbookSummary(
        val worksheetEntries: List<String>,
        val primarySheetEntry: String?,
        val hasMultipleSheets: Boolean,
        val hasExtraWorkbookParts: Boolean,
        val primarySheetHasRels: Boolean,
    )

    private fun resolvePrimaryWorksheetEntry(entryNames: Collection<String>): String? {
        return entryNames.firstOrNull { it.equals("xl/worksheets/sheet1.xml", ignoreCase = true) }
            ?: entryNames
                .filter { XLSX_WORKSHEET_ENTRY_REGEX.matches(it) }
                .minByOrNull { extractTrailingIndex(it) }
    }

    private fun inspectXlsxWorkbook(file: File): XlsxWorkbookSummary? {
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            val entries = ArrayList<String>(16)
            ZipFile(file).use { zip ->
                var entryCount = 0
                val enumEntries = zip.entries()
                while (enumEntries.hasMoreElements()) {
                    val entry = enumEntries.nextElement()
                    if (++entryCount > MAX_ZIP_ENTRIES) {
                        throw java.io.IOException("ZIP archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                    }
                    if (!entry.isDirectory) {
                        val norm = entry.name.replace('\\', '/').trimStart('/')
                        if (norm.isNotEmpty()) entries.add(norm)
                    }
                }
            }
            val worksheets = entries.filter { XLSX_WORKSHEET_ENTRY_REGEX.matches(it) }
            val primary = resolvePrimaryWorksheetEntry(worksheets)
            val primaryFileName = primary?.substringAfterLast('/')
            val expectedRels = primaryFileName?.let { "xl/worksheets/_rels/$it.rels" }
            val primaryHasRels = expectedRels != null && entries.any { it.equals(expectedRels, ignoreCase = true) }
            val hasExtraParts = entries.any { name ->
                name.lowercase(Locale.ROOT) !in SOL_MINIMAL_XLSX_ENTRIES
            }
            XlsxWorkbookSummary(
                worksheetEntries = worksheets,
                primarySheetEntry = primary,
                hasMultipleSheets = worksheets.size > 1,
                hasExtraWorkbookParts = hasExtraParts,
                primarySheetHasRels = primaryHasRels,
            )
        }.getOrNull()
    }

    private fun buildXlsxWorksheetXml(grid: List<List<String>>, includeCellStyles: Boolean): String {
        val maxCols = (grid.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
        val maxRows = grid.size.coerceAtLeast(1)
        val dimRef = "A1:${cellRef(maxRows - 1, maxCols - 1)}"
        val dagEval = evaluateSheetDag(grid)

        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
            append("""<dimension ref="$dimRef"/>""")
            append("""<sheetViews><sheetView tabSelected="1" workbookViewId="0"/></sheetViews>""")
            append("""<cols><col min="1" max="$maxCols" width="16" customWidth="1"/></cols>""")
            append("<sheetData>")
            grid.forEachIndexed { rIdx, rowCells ->
                val rowNum = rIdx + 1
                val styleAttr = if (includeCellStyles) """ s="${if (rIdx == 0) 1 else 0}"""" else ""
                append("""<row r="$rowNum">""")
                rowCells.forEachIndexed { cIdx, rawValue ->
                    val trimmed = rawValue.trim()
                    if (trimmed.isNotEmpty()) {
                        val ref = cellRef(rIdx, cIdx)
                        when {
                            trimmed.startsWith("=") -> {
                                // Normalize =AVG(...) -> AVERAGE(...) for full Excel/WPS Spreadsheet compatibility
                                val excelFormula = normalizeFormulaForExcel(trimmed.substring(1).trim())
                                val cached = dagEval.valueAt(rIdx, cIdx)
                                val cachedNum = cached.toDoubleOrNull()?.takeIf { it.isFinite() }
                                if (cachedNum != null) {
                                    append("""<c r="$ref"$styleAttr><f>${xmlEscape(excelFormula)}</f><v>$cachedNum</v></c>""")
                                } else if (cached.equals("TRUE", ignoreCase = true) || cached.equals("FALSE", ignoreCase = true)) {
                                    val bVal = if (cached.equals("TRUE", ignoreCase = true)) "1" else "0"
                                    append("""<c r="$ref" t="b"$styleAttr><f>${xmlEscape(excelFormula)}</f><v>$bVal</v></c>""")
                                } else if (cached.startsWith("#")) {
                                    append("""<c r="$ref"$styleAttr><f>${xmlEscape(excelFormula)}</f></c>""")
                                } else {
                                    append("""<c r="$ref" t="str"$styleAttr><f>${xmlEscape(excelFormula)}</f><v>${xmlEscape(cached)}</v></c>""")
                                }
                            }
                            isStrictPlainNumber(trimmed) -> {
                                append("""<c r="$ref"$styleAttr><v>$trimmed</v></c>""")
                            }
                            else -> {
                                append("""<c r="$ref" t="inlineStr"$styleAttr><is><t xml:space="preserve">${xmlEscape(rawValue)}</t></is></c>""")
                            }
                        }
                    }
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }
    }

    private data class ParsedSheetCell(
        val rawXml: String,
        val styleAttr: String?,
    )

    private data class ParsedSheetRow(
        var openTag: String,
        val cells: TreeMap<Int, ParsedSheetCell>,
    )

    /**
     * Parses all decoded cell values from an OOXML worksheet XML without capping at the 200×50 UI window,
     * used for surgical diffing during round-trip patching so untouched cells remain byte-for-byte intact.
     */
    private fun parseXlsxCellsMap(
        sheetBytes: ByteArray,
        sharedStrings: List<String>,
        maxRowLimit: Int = Int.MAX_VALUE,
        maxColLimit: Int = Int.MAX_VALUE,
    ): Map<Pair<Int, Int>, String> {
        val cellsMap = LinkedHashMap<Pair<Int, Int>, String>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(sheetBytes), "UTF-8")

        var currentRowIdx = -1
        var nextColIdx = 0
        var cellRow = 0
        var cellCol = 0
        var cellType = ""
        var inCell = false
        var inInlineStr = false
        var inlineRPhDepth = 0
        var formulaText: String? = null
        var valueText: String? = null
        val inlineStrBuf = StringBuilder()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (localTag(parser.name)) {
                        "row" -> {
                            val rAttr = attrByLocalName(parser, "r")?.toIntOrNull()
                            currentRowIdx = if (rAttr != null) (rAttr - 1).coerceAtLeast(0) else currentRowIdx + 1
                            nextColIdx = 0
                        }
                        "c" -> {
                            inCell = true
                            inInlineStr = false
                            inlineRPhDepth = 0
                            formulaText = null
                            valueText = null
                            inlineStrBuf.setLength(0)
                            cellType = attrByLocalName(parser, "t").orEmpty()
                            val refAttr = attrByLocalName(parser, "r")
                            val parsed = refAttr?.let { parseCellRef(it) }
                            if (parsed != null) {
                                cellRow = parsed.first
                                cellCol = parsed.second
                                nextColIdx = cellCol + 1
                            } else {
                                cellRow = currentRowIdx.coerceAtLeast(0)
                                cellCol = nextColIdx++
                            }
                        }
                        "is" -> if (inCell) {
                            inInlineStr = true
                            inlineRPhDepth = 0
                        }
                        "rPh" -> if (inCell && inInlineStr) inlineRPhDepth++
                        "t" -> if (inCell && inInlineStr && inlineRPhDepth == 0) inlineStrBuf.append(parser.nextText())
                        "f" -> if (inCell) {
                            val f = parser.nextText().trim()
                            if (f.isNotEmpty()) formulaText = f
                        }
                        "v" -> if (inCell) valueText = parser.nextText()
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (localTag(parser.name)) {
                        "rPh" -> if (inlineRPhDepth > 0) inlineRPhDepth--
                        "is" -> {
                            inInlineStr = false
                            inlineRPhDepth = 0
                        }
                        "c" -> {
                            if (inCell && cellRow < maxRowLimit && cellCol < maxColLimit) {
                                val resolved = when {
                                    !formulaText.isNullOrBlank() -> "=$formulaText"
                                    cellType == "s" -> {
                                        val idx = valueText?.trim()?.toIntOrNull()
                                        if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                                    }
                                    cellType == "inlineStr" -> inlineStrBuf.toString()
                                    cellType == "b" -> if (valueText == "1") "TRUE" else "FALSE"
                                    else -> valueText.orEmpty()
                                }
                                if (resolved.isNotEmpty()) {
                                    cellsMap[cellRow to cellCol] = resolved
                                }
                            }
                            inCell = false
                            inInlineStr = false
                            inlineRPhDepth = 0
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return cellsMap
    }

    /** Finds the closing `>` of an XML start tag starting at [tagStart], respecting quoted attribute values. */
    private fun findXmlTagEnd(xml: String, tagStart: Int): Int {
        var i = tagStart
        var quoteChar = '\u0000'
        while (i < xml.length) {
            val ch = xml[i]
            if (quoteChar != '\u0000') {
                if (ch == quoteChar) quoteChar = '\u0000'
            } else {
                when (ch) {
                    '"', '\'' -> quoteChar = ch
                    '>' -> return i
                }
            }
            i++
        }
        return -1
    }

    /** Extracts an XML attribute value (e.g. `r` or `s`) from an opening tag snippet cleanly. */
    private fun extractXmlAttr(openTag: String, attrName: String): String? {
        val len = openTag.length
        var i = 0
        while (i < len && openTag[i] != ' ' && openTag[i] != '\t' && openTag[i] != '\r' && openTag[i] != '\n') i++
        while (i < len) {
            while (i < len && (openTag[i] <= ' ' || openTag[i] == '/' || openTag[i] == '>')) i++
            if (i >= len) break
            val nameStart = i
            while (i < len && openTag[i] != '=' && openTag[i] > ' ' && openTag[i] != '/' && openTag[i] != '>') i++
            val rawName = openTag.substring(nameStart, i)
            while (i < len && openTag[i] <= ' ') i++
            if (i >= len || openTag[i] != '=') continue
            i++ // skip '='
            while (i < len && openTag[i] <= ' ') i++
            if (i >= len) break
            val quote = openTag[i]
            if (quote != '"' && quote != '\'') continue
            val valStart = ++i
            while (i < len && openTag[i] != quote) i++
            val value = openTag.substring(valStart, i.coerceAtMost(len))
            if (i < len) i++
            if (rawName == attrName || rawName.substringAfter(':') == attrName) {
                return value
            }
        }
        return null
    }

    private fun buildPatchedCellXml(
        tagPrefix: String,
        rIdx: Int,
        cIdx: Int,
        rawValue: String,
        styleAttr: String?,
        dagEval: DagEvalResult,
    ): String {
        val ref = cellRef(rIdx, cIdx)
        val stylePart = if (!styleAttr.isNullOrBlank()) """ s="${xmlEscape(styleAttr)}"""" else ""
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            return if (stylePart.isNotEmpty()) """<${tagPrefix}c r="$ref"$stylePart/>""" else ""
        }
        return when {
            trimmed.startsWith("=") -> {
                val excelFormula = normalizeFormulaForExcel(trimmed.substring(1).trim())
                val cached = dagEval.valueAt(rIdx, cIdx)
                val cachedNum = cached.toDoubleOrNull()?.takeIf { it.isFinite() }
                when {
                    cachedNum != null ->
                        """<${tagPrefix}c r="$ref"$stylePart><${tagPrefix}f>${xmlEscape(excelFormula)}</${tagPrefix}f><${tagPrefix}v>$cachedNum</${tagPrefix}v></${tagPrefix}c>"""
                    cached.equals("TRUE", ignoreCase = true) || cached.equals("FALSE", ignoreCase = true) -> {
                        val bVal = if (cached.equals("TRUE", ignoreCase = true)) "1" else "0"
                        """<${tagPrefix}c r="$ref" t="b"$stylePart><${tagPrefix}f>${xmlEscape(excelFormula)}</${tagPrefix}f><${tagPrefix}v>$bVal</${tagPrefix}v></${tagPrefix}c>"""
                    }
                    cached.startsWith("#") ->
                        """<${tagPrefix}c r="$ref"$stylePart><${tagPrefix}f>${xmlEscape(excelFormula)}</${tagPrefix}f></${tagPrefix}c>"""
                    else ->
                        """<${tagPrefix}c r="$ref" t="str"$stylePart><${tagPrefix}f>${xmlEscape(excelFormula)}</${tagPrefix}f><${tagPrefix}v>${xmlEscape(cached)}</${tagPrefix}v></${tagPrefix}c>"""
                }
            }
            isStrictPlainNumber(trimmed) ->
                """<${tagPrefix}c r="$ref"$stylePart><${tagPrefix}v>$trimmed</${tagPrefix}v></${tagPrefix}c>"""
            else ->
                """<${tagPrefix}c r="$ref" t="inlineStr"$stylePart><${tagPrefix}is><${tagPrefix}t xml:space="preserve">${xmlEscape(rawValue)}</${tagPrefix}t></${tagPrefix}is></${tagPrefix}c>"""
        }
    }

    /**
     * Surgically patches ONLY edited `<c>` cells inside the existing primary worksheet XML:
     * - Preserves `<cols>`, `<sheetViews>`, `<mergeCells>`, `<drawing>`, `<tableParts>`, `<autoFilter>`,
     *   `<conditionalFormatting>`, sheet rels, and all cell `s="..."` style attributes verbatim.
     * - Preserves ALL rows and cells outside the UI's edited window (e.g. rows > 200 or cols > 50) verbatim.
     * - Preserves untouched `<c>` cells inside the window byte-for-byte (shared strings, rich text, shared formulas).
     */
    private fun patchXlsxWorksheetXml(
        origSheetBytes: ByteArray,
        sharedStrings: List<String>,
        grid: List<List<String>>,
    ): String? {
        val origXml = String(origSheetBytes, Charsets.UTF_8)
        val openMatch = XLSX_SHEETDATA_OPEN_REGEX.find(origXml) ?: return null
        val sheetDataStart = openMatch.range.first
        val tagPrefix = openMatch.groupValues[1]
        val openTagEnd = findXmlTagEnd(origXml, sheetDataStart)
        if (openTagEnd < 0) return null

        val isSelfClosingSheetData = origXml[openTagEnd - 1] == '/'
        val sheetDataCloseTag = "</${tagPrefix}sheetData>"
        val sheetDataOpenTag: String
        val innerXml: String
        val sheetDataEndExclusive: Int

        if (isSelfClosingSheetData) {
            sheetDataOpenTag = origXml.substring(sheetDataStart, openTagEnd - 1).trimEnd() + ">"
            innerXml = ""
            sheetDataEndExclusive = openTagEnd + 1
        } else {
            val closeIdx = origXml.indexOf(sheetDataCloseTag, openTagEnd + 1)
            if (closeIdx < 0) return null
            sheetDataOpenTag = origXml.substring(sheetDataStart, openTagEnd + 1)
            innerXml = origXml.substring(openTagEnd + 1, closeIdx)
            sheetDataEndExclusive = closeIdx + sheetDataCloseTag.length
        }

        val origDecodedCells = runCatching {
            parseXlsxCellsMap(origSheetBytes, sharedStrings)
        }.getOrNull() ?: return null

        // Parse existing <row> and <c> blocks inside <sheetData> using a strict linear scanner.
        val rowsMap = TreeMap<Int, ParsedSheetRow>()
        val rowStartToken = "<${tagPrefix}row"
        val rowEndToken = "</${tagPrefix}row>"
        val cellStartToken = "<${tagPrefix}c"
        val cellEndToken = "</${tagPrefix}c>"

        var pos = 0
        var lastRowIdx = -1
        while (pos < innerXml.length) {
            val rStart = innerXml.indexOf(rowStartToken, pos)
            if (rStart < 0) break
            val afterRowName = rStart + rowStartToken.length
            if (afterRowName < innerXml.length && innerXml[afterRowName].let { it != ' ' && it != '\t' && it != '\r' && it != '\n' && it != '/' && it != '>' }) {
                pos = afterRowName
                continue
            }
            val rOpenEnd = findXmlTagEnd(innerXml, rStart)
            if (rOpenEnd < 0) return null
            val rowSelfClosing = innerXml[rOpenEnd - 1] == '/'
            val rowOpenTag = if (rowSelfClosing) {
                innerXml.substring(rStart, rOpenEnd - 1).trimEnd() + ">"
            } else {
                innerXml.substring(rStart, rOpenEnd + 1)
            }
            val rAttr = extractXmlAttr(rowOpenTag, "r")?.toIntOrNull()
            val rowIdx = if (rAttr != null) (rAttr - 1).coerceAtLeast(0) else lastRowIdx + 1
            lastRowIdx = rowIdx

            val cellsTree = rowsMap[rowIdx]?.cells ?: TreeMap()
            val rowBody: String
            if (rowSelfClosing) {
                rowBody = ""
                pos = rOpenEnd + 1
            } else {
                val rClose = innerXml.indexOf(rowEndToken, rOpenEnd + 1)
                if (rClose < 0) return null
                rowBody = innerXml.substring(rOpenEnd + 1, rClose)
                pos = rClose + rowEndToken.length
            }

            // Scan <c ...> nodes inside rowBody linearly
            var cPos = 0
            var nextColIdx = 0
            while (cPos < rowBody.length) {
                val cStart = rowBody.indexOf(cellStartToken, cPos)
                if (cStart < 0) break
                val afterCellName = cStart + cellStartToken.length
                if (afterCellName < rowBody.length && rowBody[afterCellName].let { it != ' ' && it != '\t' && it != '\r' && it != '\n' && it != '/' && it != '>' }) {
                    cPos = afterCellName
                    continue
                }
                val cOpenEnd = findXmlTagEnd(rowBody, cStart)
                if (cOpenEnd < 0) return null
                val cSelfClosing = rowBody[cOpenEnd - 1] == '/'
                val cOpenTag = rowBody.substring(cStart, cOpenEnd + 1)
                val cEndExclusive = if (cSelfClosing) {
                    cOpenEnd + 1
                } else {
                    val cClose = rowBody.indexOf(cellEndToken, cOpenEnd + 1)
                    if (cClose < 0) return null
                    cClose + cellEndToken.length
                }
                val rawCellXml = rowBody.substring(cStart, cEndExclusive)
                val refAttr = extractXmlAttr(cOpenTag, "r")
                val parsedRef = refAttr?.let { parseCellRef(it) }
                val colIdx = if (parsedRef != null) {
                    nextColIdx = parsedRef.second + 1
                    parsedRef.second
                } else {
                    nextColIdx++
                }
                val styleAttr = extractXmlAttr(cOpenTag, "s")
                cellsTree[colIdx] = ParsedSheetCell(rawXml = rawCellXml, styleAttr = styleAttr)
                cPos = cEndExclusive
            }

            rowsMap[rowIdx] = ParsedSheetRow(openTag = rowOpenTag, cells = cellsTree)
        }

        // Surgically apply ONLY edited cells within the UI grid window; leave all untouched & out-of-window cells intact!
        val dagEval = evaluateSheetDag(grid)
        val editRowCount = grid.size
        val editColCount = grid.maxOfOrNull { it.size } ?: 0
        var anyCellChanged = false
        val editedCoords = HashSet<Pair<Int, Int>>()

        for (rIdx in 0 until editRowCount) {
            val rowValues = grid[rIdx]
            for (cIdx in 0 until editColCount) {
                val newVal = rowValues.getOrElse(cIdx) { "" }
                val origVal = origDecodedCells[rIdx to cIdx].orEmpty()
                if (newVal == origVal) continue
                anyCellChanged = true
                editedCoords.add(rIdx to cIdx)

                val existingRow = rowsMap[rIdx]
                val prevStyle = existingRow?.cells?.get(cIdx)?.styleAttr
                val replacementXml = buildPatchedCellXml(
                    tagPrefix = tagPrefix,
                    rIdx = rIdx,
                    cIdx = cIdx,
                    rawValue = newVal,
                    styleAttr = prevStyle,
                    dagEval = dagEval,
                )

                if (replacementXml.isEmpty()) {
                    existingRow?.cells?.remove(cIdx)
                } else {
                    val targetRow = existingRow ?: ParsedSheetRow(
                        openTag = """<${tagPrefix}row r="${rIdx + 1}">""",
                        cells = TreeMap(),
                    ).also { rowsMap[rIdx] = it }
                    targetRow.openTag = targetRow.openTag.replace(XLSX_ROW_SPANS_ATTR_REGEX, "")
                    targetRow.cells[cIdx] = ParsedSheetCell(rawXml = replacementXml, styleAttr = prevStyle)
                }
            }
        }

        // Clear stale cached <v> values on any untouched formula cells whenever cell values changed
        // so dependent formulas (both inside and beyond the edited window) never render stale results.
        if (anyCellChanged) {
            for ((rIdx, parsedRow) in rowsMap) {
                for ((cIdx, cell) in parsedRow.cells) {
                    if ((rIdx to cIdx) in editedCoords) continue
                    if (XLSX_FORMULA_TAG_REGEX.containsMatchIn(cell.rawXml)) {
                        val stripped = stripCachedFormulaValue(cell.rawXml)
                        if (stripped != cell.rawXml) {
                            parsedRow.cells[cIdx] = cell.copy(rawXml = stripped)
                        }
                    }
                }
            }
        }

        // Reassemble <sheetData> in strict ascending row & column order
        val rebuiltData = StringBuilder(innerXml.length + 256)
        rebuiltData.append(sheetDataOpenTag)
        var maxWrittenRow = 0
        var maxWrittenCol = 0
        for ((rIdx, parsedRow) in rowsMap) {
            if (parsedRow.cells.isEmpty() && !parsedRow.openTag.contains("ht=") && !parsedRow.openTag.contains(" s=")) {
                continue
            }
            if (rIdx > maxWrittenRow) maxWrittenRow = rIdx
            rebuiltData.append(parsedRow.openTag)
            for ((cIdx, cell) in parsedRow.cells) {
                if (cIdx > maxWrittenCol) maxWrittenCol = cIdx
                rebuiltData.append(cell.rawXml)
            }
            rebuiltData.append(rowEndToken)
        }
        rebuiltData.append(sheetDataCloseTag)

        // Expand <dimension ref="..."/> if edits grew beyond the original bounding box
        var prefixXml = origXml.substring(0, sheetDataStart)
        val dimMatch = XLSX_DIMENSION_TAG_REGEX.find(prefixXml)
        if (dimMatch != null) {
            val oldRef = dimMatch.groupValues[1]
            val parts = oldRef.split(':')
            val oldEnd = parseCellRef(parts.lastOrNull().orEmpty())
            val finalMaxRow = max(oldEnd?.first ?: 0, maxWrittenRow)
            val finalMaxCol = max(oldEnd?.second ?: 0, maxWrittenCol)
            val startRef = parts.firstOrNull()?.takeIf { parseCellRef(it) != null } ?: "A1"
            val updatedRef = "$startRef:${cellRef(finalMaxRow, finalMaxCol)}"
            if (updatedRef != oldRef) {
                prefixXml = prefixXml.replaceRange(
                    dimMatch.groups[1]!!.range,
                    updatedRef,
                )
            }
        }
        val suffixXml = origXml.substring(sheetDataEndExclusive)
        return prefixXml + rebuiltData.toString() + suffixXml
    }

    /**
     * Surgically patches ONLY edited cells in [primarySheetEntry] inside an existing OOXML `.xlsx` archive
     * while preserving every other worksheet (`sheet2.xml`, `sheet3.xml`, ...), `sharedStrings.xml`,
     * `styles.xml`, sheet rels (`_rels/sheet1.xml.rels`), drawings, charts, tables, merged cells, column
     * widths, themes, and all cells beyond the UI editor window. Writes atomically via a temp file.
     */
    private fun patchXlsxPrimarySheet(
        sourceFile: File,
        outFile: File,
        primarySheetEntry: String,
        grid: List<List<String>>,
    ): Boolean {
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, "${outFile.name}.${System.nanoTime()}.tmp")
        var replacedPrimary = false
        val ok = runCatching {
            val preloaded = sourceFile.inputStream().use { input ->
                readZipEntriesBounded(input) { name ->
                    name.equals("xl/sharedStrings.xml", ignoreCase = true) ||
                        name.equals(primarySheetEntry, ignoreCase = true)
                }
            }
            val origSheetBytes = preloaded.entries
                .firstOrNull { it.key.equals(primarySheetEntry, ignoreCase = true) }
                ?.value
                ?: return@runCatching false
            val sharedStrings = preloaded.entries
                .firstOrNull { it.key.equals("xl/sharedStrings.xml", ignoreCase = true) }
                ?.value
                ?.let { parseXlsxSharedStrings(it) }
                .orEmpty()

            val patchedSheetXml = patchXlsxWorksheetXml(origSheetBytes, sharedStrings, grid)
                ?: return@runCatching false

            var totalCopiedBytes = 0L
            var entryCount = 0
            ZipFile(sourceFile).use { zip ->
                FileOutputStream(tmp).use { fos ->
                    ZipOutputStream(NonClosingOutputStream(fos)).use { zos ->
                        val buf = ByteArray(16 * 1024)
                        val enumEntries = zip.entries()
                        while (enumEntries.hasMoreElements()) {
                            val entry = enumEntries.nextElement()
                            if (++entryCount > MAX_ZIP_ENTRIES) {
                                throw java.io.IOException("ZIP archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                            }
                            val norm = entry.name.replace('\\', '/').trimStart('/')
                            if (entry.isDirectory || norm.isEmpty()) {
                                continue
                            }
                            when {
                                // Drop stale calcChain so Excel/spreadsheet apps recalculate edited formulas cleanly.
                                norm.equals("xl/calcChain.xml", ignoreCase = true) -> {
                                    // Intentionally omitted without decompressing; Override/Relationship entries stripped below.
                                }
                                norm.equals(primarySheetEntry, ignoreCase = true) -> {
                                    putZipText(zos, norm, patchedSheetXml)
                                    replacedPrimary = true
                                }
                                norm.equals("xl/workbook.xml", ignoreCase = true) -> {
                                    val raw = zip.getInputStream(entry).use { eis ->
                                        readBoundedEntryBytes(eis, buf, MAX_ZIP_TOTAL_BYTES - totalCopiedBytes)
                                    }
                                    totalCopiedBytes += raw.size
                                    val updated = ensureWorkbookFullCalcOnLoad(String(raw, Charsets.UTF_8))
                                    putZipText(zos, norm, updated)
                                }
                                norm.equals("[Content_Types].xml", ignoreCase = true) -> {
                                    val raw = zip.getInputStream(entry).use { eis ->
                                        readBoundedEntryBytes(eis, buf, MAX_ZIP_TOTAL_BYTES - totalCopiedBytes)
                                    }
                                    totalCopiedBytes += raw.size
                                    val cleaned = String(raw, Charsets.UTF_8)
                                        .replace(XLSX_CALC_CHAIN_OVERRIDE_REGEX, "")
                                        .replace(XLSX_CALC_CHAIN_TAG_REGEX, "")
                                    putZipText(zos, norm, cleaned)
                                }
                                norm.equals("xl/_rels/workbook.xml.rels", ignoreCase = true) -> {
                                    val raw = zip.getInputStream(entry).use { eis ->
                                        readBoundedEntryBytes(eis, buf, MAX_ZIP_TOTAL_BYTES - totalCopiedBytes)
                                    }
                                    totalCopiedBytes += raw.size
                                    val cleaned = String(raw, Charsets.UTF_8)
                                        .replace(XLSX_CALC_CHAIN_REL_REGEX, "")
                                    putZipText(zos, norm, cleaned)
                                }
                                else -> {
                                    if (entry.size > MAX_ZIP_ENTRY_BYTES) {
                                        throw java.io.IOException("工作簿部件超过安全上限")
                                    }
                                    zos.putNextEntry(ZipEntry(norm))
                                    var entryBytes = 0L
                                    zip.getInputStream(entry).use { eis ->
                                        while (true) {
                                            val n = eis.read(buf)
                                            if (n <= 0) break
                                            entryBytes += n
                                            totalCopiedBytes += n
                                            if (entryBytes > MAX_ZIP_ENTRY_BYTES || totalCopiedBytes > MAX_ZIP_TOTAL_BYTES) {
                                                throw java.io.IOException("工作簿体积超过安全上限")
                                            }
                                            zos.write(buf, 0, n)
                                        }
                                    }
                                    zos.closeEntry()
                                }
                            }
                        }
                    }
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }
            replacedPrimary
        }.getOrDefault(false)

        if (!ok || !replacedPrimary) {
            runCatching { tmp.delete() }
            return false
        }
        return moveTempFileAtomically(tmp, outFile)
    }

    /** Strips cached `<v>...</v>` / `<v/>` elements from a formula cell XML snippet so spreadsheets recalculate fresh results. */
    private fun stripCachedFormulaValue(cellXml: String): String =
        cellXml.replace(XLSX_CELL_VALUE_TAG_REGEX, "")

    /** Marks `fullCalcOnLoad="1"` on `<calcPr>` inside `xl/workbook.xml` and removes any stale `<calcChain>...</calcChain>` nodes. */
    private fun ensureWorkbookFullCalcOnLoad(workbookXml: String): String {
        val cleaned = workbookXml.replace(XLSX_CALC_CHAIN_TAG_REGEX, "")
        val calcPrMatch = XLSX_CALC_PR_OPEN_REGEX.find(cleaned)
        if (calcPrMatch != null) {
            val openTag = calcPrMatch.value
            val updatedOpenTag = if (XLSX_FULL_CALC_ATTR_REGEX.containsMatchIn(openTag)) {
                openTag.replace(XLSX_FULL_CALC_ATTR_REGEX, """fullCalcOnLoad="1"""")
            } else if (openTag.endsWith("/>")) {
                openTag.dropLast(2).trimEnd() + """ fullCalcOnLoad="1"/>"""
            } else {
                openTag.dropLast(1).trimEnd() + """ fullCalcOnLoad="1">"""
            }
            return cleaned.replaceRange(calcPrMatch.range, updatedOpenTag)
        }
        val closeWorkbookMatch = XLSX_WORKBOOK_CLOSE_REGEX.find(cleaned)
        if (closeWorkbookMatch != null) {
            val prefix = closeWorkbookMatch.groupValues[1]
            return cleaned.substring(0, closeWorkbookMatch.range.first) +
                """<${prefix}calcPr fullCalcOnLoad="1"/>""" +
                cleaned.substring(closeWorkbookMatch.range.first)
        }
        return cleaned
    }

    private class NonClosingOutputStream(private val delegate: FileOutputStream) : java.io.OutputStream() {
        override fun write(b: Int) = delegate.write(b)
        override fun write(b: ByteArray) = delegate.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
        override fun flush() = delegate.flush()
        override fun close() = delegate.flush()
    }

    /** Writes [outFile] atomically via a same-directory temp file + fsync + atomic rename so mid-write errors never corrupt existing files. */
    private fun writeFileAtomically(outFile: File, writer: (java.io.OutputStream) -> Unit): File {
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, ".${outFile.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                writer(NonClosingOutputStream(fos))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!moveTempFileAtomically(tmp, outFile)) {
                throw java.io.IOException("无法原子替换目标文档：${outFile.name}")
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
        return outFile
    }

    private fun moveTempFileAtomically(tmp: File, outFile: File): Boolean {
        if (tmp.renameTo(outFile)) return true
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val moved = runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    outFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.getOrDefault(false)
            if (moved) return true
        }
        val copied = runCatching {
            FileOutputStream(outFile).use { dst ->
                tmp.inputStream().use { src -> src.copyTo(dst) }
                dst.flush()
                runCatching { dst.fd.sync() }
            }
            true
        }.getOrDefault(false)
        runCatching { tmp.delete() }
        return copied
    }

    private fun hasRichDocxParts(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                val buf = ByteArray(8192)
                var entryCount = 0
                var totalReadBytes = 0L
                val enumEntries = zip.entries()
                while (enumEntries.hasMoreElements()) {
                    val entry = enumEntries.nextElement()
                    if (++entryCount > MAX_ZIP_ENTRIES) {
                        throw java.io.IOException("ZIP archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                    }
                    val norm = entry.name.replace('\\', '/').trimStart('/')
                    if (!entry.isDirectory && norm.isNotEmpty()) {
                        val lower = norm.lowercase(Locale.ROOT)
                        if (lower !in SOL_MINIMAL_DOCX_ENTRIES) {
                            return@runCatching true
                        }
                        if (lower == "word/_rels/document.xml.rels") {
                            val relsBytes = zip.getInputStream(entry).use { eis ->
                                readBoundedEntryBytes(eis, buf, MAX_ZIP_TOTAL_BYTES - totalReadBytes)
                            }
                            totalReadBytes += relsBytes.size
                            val relsXml = String(relsBytes, Charsets.UTF_8)
                            val targets = OOXML_REL_TARGET_REGEX.findAll(relsXml).map { it.groupValues[1].trim() }
                            if (targets.any { !it.equals("styles.xml", ignoreCase = true) }) {
                                return@runCatching true
                            }
                        }
                    }
                }
            }
            false
        }.getOrDefault(true)
    }

    private fun hasRichPptxParts(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                val buf = ByteArray(8192)
                var entryCount = 0
                var totalReadBytes = 0L
                val enumEntries = zip.entries()
                while (enumEntries.hasMoreElements()) {
                    val entry = enumEntries.nextElement()
                    if (++entryCount > MAX_ZIP_ENTRIES) {
                        throw java.io.IOException("ZIP archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                    }
                    val norm = entry.name.replace('\\', '/').trimStart('/')
                    if (!entry.isDirectory && norm.isNotEmpty()) {
                        val lower = norm.lowercase(Locale.ROOT)
                        val isMinimal = lower in SOL_MINIMAL_PPTX_ENTRIES ||
                            PPTX_SLIDE_ENTRY_REGEX.matches(lower) ||
                            PPTX_SLIDE_RELS_ENTRY_REGEX.matches(lower)
                        if (!isMinimal) {
                            return@runCatching true
                        }
                        if (PPTX_SLIDE_RELS_ENTRY_REGEX.matches(lower)) {
                            val relsBytes = zip.getInputStream(entry).use { eis ->
                                readBoundedEntryBytes(eis, buf, MAX_ZIP_TOTAL_BYTES - totalReadBytes)
                            }
                            totalReadBytes += relsBytes.size
                            val relsXml = String(relsBytes, Charsets.UTF_8)
                            val targets = OOXML_REL_TARGET_REGEX.findAll(relsXml).map { it.groupValues[1].trim() }
                            if (targets.any { !it.equals("../slideLayouts/slideLayout1.xml", ignoreCase = true) }) {
                                return@runCatching true
                            }
                        }
                    }
                }
            }
            false
        }.getOrDefault(true)
    }

    private fun readBoundedEntryBytes(
        stream: InputStream,
        buf: ByteArray,
        maxBytes: Long = MAX_ZIP_ENTRY_BYTES,
    ): ByteArray {
        val limit = min(maxBytes, MAX_ZIP_ENTRY_BYTES).coerceAtLeast(0L)
        val out = ByteArrayOutputStream()
        var entryBytes = 0L
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            entryBytes += n
            if (entryBytes > limit) throw java.io.IOException("OOXML 部件超出体积限制")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun writeXlsx(sheetName: String, grid: List<List<String>>, outFile: File): File {
        outFile.parentFile?.mkdirs()
        // If writing directly onto an existing workbook, ALWAYS attempt surgical cell-level XML patching
        // first so extra worksheets, styles, merged cells, sheet rels/drawings, and cells beyond 200x50 stay intact!
        if (outFile.isFile && outFile.length() > 0L) {
            val info = inspectXlsxWorkbook(outFile)
            if (info != null) {
                val requiresLosslessPatch = info.hasMultipleSheets || info.hasExtraWorkbookParts || info.primarySheetHasRels
                val patched = info.primarySheetEntry != null &&
                    patchXlsxPrimarySheet(outFile, outFile, info.primarySheetEntry, grid)
                if (patched) {
                    return outFile
                }
                if (requiresLosslessPatch) {
                    error("无法无损修补工作簿「${outFile.name}」，已中止覆写以保护原有工作表、图表与样式")
                }
            }
        }
        val safeSheetName = sheetName
            .replace(Regex("""[\[\]*?/\\:]"""), "")
            .trim()
            .take(31)
            .ifBlank { "Sheet1" }

        val contentTypes = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
              <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
              <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
            </Types>
        """.trimIndent()

        val rootRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
            </Relationships>
        """.trimIndent()

        val workbookXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheets>
                <sheet name="${xmlEscape(safeSheetName)}" sheetId="1" r:id="rId1"/>
              </sheets>
            </workbook>
        """.trimIndent()

        val workbookRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
            </Relationships>
        """.trimIndent()

        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <fonts count="2">
                <font><sz val="11"/><name val="Calibri"/></font>
                <font><b/><sz val="11"/><color rgb="FF0F172A"/><name val="Calibri"/></font>
              </fonts>
              <fills count="3">
                <fill><patternFill patternType="none"/></fill>
                <fill><patternFill patternType="gray125"/></fill>
                <fill><patternFill patternType="solid"><fgColor rgb="FFE8F0FE"/><bgColor indexed="64"/></patternFill></fill>
              </fills>
              <borders count="1">
                <border><left/><right/><top/><bottom/><diagonal/></border>
              </borders>
              <cellStyleXfs count="1">
                <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
              </cellStyleXfs>
              <cellXfs count="2">
                <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
                <xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/>
              </cellXfs>
            </styleSheet>
        """.trimIndent()

        val sheetXml = buildXlsxWorksheetXml(grid, includeCellStyles = true)

        return writeFileAtomically(outFile) { fos ->
            ZipOutputStream(fos).use { zos ->
                putZipText(zos, "[Content_Types].xml", contentTypes)
                putZipText(zos, "_rels/.rels", rootRels)
                putZipText(zos, "xl/workbook.xml", workbookXml)
                putZipText(zos, "xl/_rels/workbook.xml.rels", workbookRels)
                putZipText(zos, "xl/styles.xml", stylesXml)
                putZipText(zos, "xl/worksheets/sheet1.xml", sheetXml)
            }
        }
    }

    private fun normalizeFormulaForExcel(formulaBody: String): String =
        formulaBody.replace(Regex("""(?i)\bAVG\s*\("""), "AVERAGE(")

    private fun isStrictPlainNumber(s: String): Boolean {
        if (s.length > 15) return false
        if (s.length > 1 && s.startsWith("0") && !s.startsWith("0.")) return false
        if (s.length > 2 && s.startsWith("-0") && !s.startsWith("-0.")) return false
        return STRICT_NUMBER_REGEX.matches(s) && s.toDoubleOrNull()?.isFinite() == true
    }

    fun readXlsx(inputStream: InputStream): List<List<String>> {
        val entries = readZipEntriesBounded(inputStream) { name ->
            name.equals("xl/sharedStrings.xml", ignoreCase = true) ||
                (name.startsWith("xl/worksheets/sheet", ignoreCase = true) && name.endsWith(".xml", ignoreCase = true))
        }
        val sharedStrings = entries.entries
            .firstOrNull { it.key.equals("xl/sharedStrings.xml", ignoreCase = true) }
            ?.value
            ?.let { parseXlsxSharedStrings(it) }
            .orEmpty()

        val primaryName = resolvePrimaryWorksheetEntry(entries.keys) ?: return emptyList()
        val sheetEntry = entries.entries
            .firstOrNull { it.key.equals(primaryName, ignoreCase = true) }
            ?: return emptyList()

        val cellsMap = mutableMapOf<Pair<Int, Int>, String>()
        var maxRow = 0
        var maxCol = 0

        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(sheetEntry.value), "UTF-8")

        var currentRowIdx = -1
        var nextColIdx = 0
        var cellRow = 0
        var cellCol = 0
        var cellType = ""
        var inCell = false
        var inInlineStr = false
        var inlineRPhDepth = 0
        var formulaText: String? = null
        var valueText: String? = null
        val inlineStrBuf = StringBuilder()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (localTag(parser.name)) {
                        "row" -> {
                            val rAttr = attrByLocalName(parser, "r")?.toIntOrNull()
                            currentRowIdx = if (rAttr != null) (rAttr - 1).coerceAtLeast(0) else currentRowIdx + 1
                            nextColIdx = 0
                        }
                        "c" -> {
                            inCell = true
                            inInlineStr = false
                            inlineRPhDepth = 0
                            formulaText = null
                            valueText = null
                            inlineStrBuf.setLength(0)
                            cellType = attrByLocalName(parser, "t").orEmpty()
                            val refAttr = attrByLocalName(parser, "r")
                            val parsed = refAttr?.let { parseCellRef(it) }
                            if (parsed != null) {
                                cellRow = parsed.first
                                cellCol = parsed.second
                                nextColIdx = cellCol + 1
                            } else {
                                cellRow = currentRowIdx.coerceAtLeast(0)
                                cellCol = nextColIdx++
                            }
                        }
                        "is" -> if (inCell) {
                            inInlineStr = true
                            inlineRPhDepth = 0
                        }
                        "rPh" -> if (inCell && inInlineStr) inlineRPhDepth++
                        "t" -> if (inCell && inInlineStr && inlineRPhDepth == 0) inlineStrBuf.append(parser.nextText())
                        "f" -> if (inCell) {
                            val f = parser.nextText().trim()
                            if (f.isNotEmpty()) formulaText = f
                        }
                        "v" -> if (inCell) valueText = parser.nextText()
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (localTag(parser.name)) {
                        "rPh" -> if (inlineRPhDepth > 0) inlineRPhDepth--
                        "is" -> {
                            inInlineStr = false
                            inlineRPhDepth = 0
                        }
                        "c" -> {
                            if (inCell && cellRow < MAX_IMPORT_ROWS && cellCol < MAX_IMPORT_COLS) {
                                val resolved = when {
                                    !formulaText.isNullOrBlank() -> "=$formulaText"
                                    cellType == "s" -> {
                                        val idx = valueText?.trim()?.toIntOrNull()
                                        if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                                    }
                                    cellType == "inlineStr" -> inlineStrBuf.toString()
                                    cellType == "b" -> if (valueText == "1") "TRUE" else "FALSE"
                                    else -> valueText.orEmpty()
                                }
                                if (resolved.isNotEmpty()) {
                                    cellsMap[cellRow to cellCol] = resolved
                                    if (cellRow > maxRow) maxRow = cellRow
                                    if (cellCol > maxCol) maxCol = cellCol
                                }
                            }
                            inCell = false
                            inInlineStr = false
                            inlineRPhDepth = 0
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        if (cellsMap.isEmpty()) return emptyList()
        val rowCount = (maxRow + 1).coerceIn(1, MAX_IMPORT_ROWS)
        val colCount = (maxCol + 1).coerceIn(1, MAX_IMPORT_COLS)
        return List(rowCount) { r ->
            List(colCount) { c -> cellsMap[r to c].orEmpty() }
        }
    }

    private fun parseXlsxSharedStrings(bytes: ByteArray): List<String> {
        val result = mutableListOf<String>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        var inSi = false
        var rPhDepth = 0
        val current = StringBuilder()
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (localTag(parser.name)) {
                        "si" -> {
                            inSi = true
                            rPhDepth = 0
                            current.setLength(0)
                        }
                        // Skip phonetic/ruby runs (<rPh><t>...</t></rPh>) so CJK cells are never corrupted!
                        "rPh" -> if (inSi) rPhDepth++
                        "t" -> if (inSi && rPhDepth == 0) current.append(parser.nextText())
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (localTag(parser.name)) {
                        "rPh" -> if (rPhDepth > 0) rPhDepth--
                        "si" -> if (inSi) {
                            result.add(current.toString())
                            inSi = false
                            rPhDepth = 0
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return result
    }

    fun writeCsv(
        grid: List<List<String>>,
        outFile: File,
        evaluateFormulas: Boolean = true,
    ): File {
        val dagEval = if (evaluateFormulas) evaluateSheetDag(grid) else null
        val sb = StringBuilder()
        // UTF-8 BOM guarantees zero Chinese CJK mojibake in Excel & WPS!
        sb.append('\uFEFF')
        grid.forEachIndexed { rIdx, rowCells ->
            if (rIdx > 0) sb.append("\r\n")
            rowCells.forEachIndexed { cIdx, raw ->
                if (cIdx > 0) sb.append(',')
                val cellVal = if (evaluateFormulas && raw.trim().startsWith("=")) {
                    dagEval?.valueAt(rIdx, cIdx) ?: evaluateSheetCell(grid, rIdx, cIdx)
                } else {
                    raw
                }
                sb.append(escapeCsvCell(cellVal))
            }
        }
        return writeFileAtomically(outFile) { fos ->
            fos.write(sb.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Streams CSV via [BufferedReader] with strict size/row bounds (8 MB / 5,000 rows),
     * RFC-4180 mid-cell quote handling, and UTF-8 validation with automatic `GB18030` fallback
     * for legacy Chinese CSVs.
     */
    fun readCsv(inputStream: InputStream): List<List<String>> {
        val bis = BufferedInputStream(inputStream, CSV_CHARSET_PROBE_BYTES + 1024)
        bis.mark(CSV_CHARSET_PROBE_BYTES + 1024)
        val probe = ByteArray(CSV_CHARSET_PROBE_BYTES)
        var probeRead = 0
        while (probeRead < probe.size) {
            val n = bis.read(probe, probeRead, probe.size - probeRead)
            if (n <= 0) break
            probeRead += n
        }
        bis.reset()
        if (probeRead == 0) return emptyList()

        val detectedCharset = detectCsvCharset(probe, probeRead)
        val boundedInput = object : InputStream() {
            private var remaining = MAX_CSV_BYTES

            override fun read(): Int {
                if (remaining <= 0L) return -1
                val b = bis.read()
                if (b >= 0) remaining--
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0L) return -1
                val toRead = min(len.toLong(), remaining).toInt()
                val n = bis.read(b, off, toRead)
                if (n > 0) remaining -= n
                return n
            }

            override fun close() {
                bis.close()
            }
        }

        val rows = mutableListOf<MutableList<String>>()
        var currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var atFieldStart = true
        var pendingQuoteInQuoted = false
        var pendingCr = false
        var firstChar = true

        fun commitCell() {
            if (currentRow.size < MAX_IMPORT_COLS) {
                currentRow.add(cell.toString())
            }
            cell.setLength(0)
            atFieldStart = true
        }

        fun commitRow() {
            commitCell()
            if (rows.size < MAX_CSV_ROWS) {
                rows.add(currentRow)
            }
            currentRow = mutableListOf()
        }

        BufferedReader(InputStreamReader(boundedInput, detectedCharset), 16 * 1024).use { reader ->
            val buf = CharArray(8192)
            while (rows.size < MAX_CSV_ROWS) {
                val n = reader.read(buf)
                if (n <= 0) break
                for (idx in 0 until n) {
                    if (rows.size >= MAX_CSV_ROWS) break
                    val ch = buf[idx]
                    if (firstChar) {
                        firstChar = false
                        if (ch == '\uFEFF') continue
                    }
                    if (pendingCr) {
                        pendingCr = false
                        if (ch == '\n') continue
                    }
                    if (pendingQuoteInQuoted) {
                        pendingQuoteInQuoted = false
                        if (ch == '"') {
                            if (cell.length < MAX_CSV_CELL_CHARS) cell.append('"')
                            continue
                        } else {
                            inQuotes = false
                            // Fall through to handle delimiter / newline / trailing character outside quotes.
                        }
                    }
                    if (inQuotes) {
                        if (ch == '"') {
                            pendingQuoteInQuoted = true
                        } else if (cell.length < MAX_CSV_CELL_CHARS) {
                            cell.append(ch)
                        }
                    } else {
                        when (ch) {
                            '"' -> {
                                // RFC-4180: opening quote is ONLY recognized at the very start of a field;
                                // mid-cell quotes (e.g. 15" Monitor) are preserved literally.
                                if (atFieldStart) {
                                    inQuotes = true
                                    atFieldStart = false
                                } else if (cell.length < MAX_CSV_CELL_CHARS) {
                                    cell.append('"')
                                }
                            }
                            ',' -> commitCell()
                            '\r' -> {
                                commitRow()
                                pendingCr = true
                            }
                            '\n' -> commitRow()
                            else -> {
                                atFieldStart = false
                                if (cell.length < MAX_CSV_CELL_CHARS) cell.append(ch)
                            }
                        }
                    }
                }
            }
        }

        if (rows.size < MAX_CSV_ROWS && (cell.isNotEmpty() || currentRow.isNotEmpty())) {
            commitRow()
        }
        val maxCols = (rows.maxOfOrNull { it.size } ?: 0).coerceAtMost(MAX_IMPORT_COLS)
        if (maxCols == 0) return emptyList()
        return rows.map { row ->
            List(maxCols) { c -> row.getOrElse(c) { "" } }
        }
    }

    private fun detectCsvCharset(sample: ByteArray, length: Int): Charset {
        if (length >= 3 &&
            (sample[0].toInt() and 0xFF) == 0xEF &&
            (sample[1].toInt() and 0xFF) == 0xBB &&
            (sample[2].toInt() and 0xFF) == 0xBF
        ) {
            return Charsets.UTF_8
        }
        if (length >= 2) {
            val b0 = sample[0].toInt() and 0xFF
            val b1 = sample[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
        }
        // Trim up to 3 trailing bytes if the probe window split a multi-byte UTF-8 sequence at EOF.
        var validLen = length
        if (length == sample.size && validLen > 4) {
            var trim = 0
            while (trim < 3 && validLen > 0 && (sample[validLen - 1].toInt() and 0xC0) == 0x80) {
                validLen--
                trim++
            }
            if (validLen > 0 && (sample[validLen - 1].toInt() and 0x80) != 0) {
                validLen--
            }
        }
        val isValidUtf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(sample, 0, validLen))
            true
        }.getOrDefault(false)
        if (isValidUtf8) return Charsets.UTF_8
        return runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
    }

    private fun escapeCsvCell(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuotes) return value
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    // ============================================================================================
    // 3. OOXML .PPTX WRITER & READER (16:9 WIDESCREEN + 5 BUILT-IN VISUAL THEMES)
    // ============================================================================================

    fun writePptx(
        deckTitle: String,
        slides: List<SlideItem>,
        outFile: File,
        theme: PptThemeStyle = PptThemeStyle.BUSINESS_BLUE,
    ): File {
        outFile.parentFile?.mkdirs()
        val effectiveSlides = slides.ifEmpty {
            listOf(SlideItem(title = deckTitle.ifBlank { "Sol Next 演示文稿" }, bullets = listOf("由 Sol Next 自研原生办公引擎生成")))
        }
        val cleanDeck = deckTitle.trim().ifBlank { effectiveSlides.first().title.ifBlank { "Sol Next 演示文稿" } }

        val contentTypes = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
            append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
            append("""<Default Extension="xml" ContentType="application/xml"/>""")
            append("""<Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>""")
            append("""<Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/>""")
            append("""<Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/>""")
            append("""<Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>""")
            for (i in 1..effectiveSlides.size) {
                append("""<Override PartName="/ppt/slides/slide$i.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>""")
            }
            append("</Types>")
        }

        val rootRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/>
            </Relationships>
        """.trimIndent()

        val presentationXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">""")
            append("""<p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst>""")
            append("<p:sldIdLst>")
            for (i in effectiveSlides.indices) {
                append("""<p:sldId id="${256 + i}" r:id="rId${i + 2}"/>""")
            }
            append("</p:sldIdLst>")
            append("""<p:sldSz cx="12192000" cy="6858000" type="screen16x9"/>""")
            append("""<p:notesSz cx="6858000" cy="9144000"/>""")
            append("</p:presentation>")
        }

        val presentationRels = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
            append("""<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/>""")
            for (i in effectiveSlides.indices) {
                append("""<Relationship Id="rId${i + 2}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide${i + 1}.xml"/>""")
            }
            append("</Relationships>")
        }

        val themeXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="SolNext_${theme.id}">
              <a:themeElements>
                <a:clrScheme name="SolNext_${theme.id}">
                  <a:dk1><a:srgbClr val="${theme.titleHex}"/></a:dk1>
                  <a:lt1><a:srgbClr val="${theme.bgHex}"/></a:lt1>
                  <a:dk2><a:srgbClr val="${theme.bodyHex}"/></a:dk2>
                  <a:lt2><a:srgbClr val="${theme.bgHex}"/></a:lt2>
                  <a:accent1><a:srgbClr val="${theme.accentHex}"/></a:accent1>
                  <a:accent2><a:srgbClr val="7C3AED"/></a:accent2>
                  <a:accent3><a:srgbClr val="059669"/></a:accent3>
                  <a:accent4><a:srgbClr val="D97706"/></a:accent4>
                  <a:accent5><a:srgbClr val="DC2626"/></a:accent5>
                  <a:accent6><a:srgbClr val="0891B2"/></a:accent6>
                  <a:hlink><a:srgbClr val="${theme.accentHex}"/></a:hlink>
                  <a:folHlink><a:srgbClr val="6D28D9"/></a:folHlink>
                </a:clrScheme>
                <a:fontScheme name="SolNextFonts">
                  <a:majorFont>
                    <a:latin typeface="Calibri"/>
                    <a:ea typeface="微软雅黑"/>
                    <a:cs typeface="Calibri"/>
                  </a:majorFont>
                  <a:minorFont>
                    <a:latin typeface="Calibri"/>
                    <a:ea typeface="微软雅黑"/>
                    <a:cs typeface="Calibri"/>
                  </a:minorFont>
                </a:fontScheme>
                <a:fmtScheme name="SolNextFormat">
                  <a:fillStyleLst>
                    <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                    <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                    <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                  </a:fillStyleLst>
                  <a:lnStyleLst>
                    <a:ln w="9525"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln>
                    <a:ln w="19050"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln>
                    <a:ln w="28575"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln>
                  </a:lnStyleLst>
                  <a:effectStyleLst>
                    <a:effectStyle><a:effectLst/></a:effectStyle>
                    <a:effectStyle><a:effectLst/></a:effectStyle>
                    <a:effectStyle><a:effectLst/></a:effectStyle>
                  </a:effectStyleLst>
                  <a:bgFillStyleLst>
                    <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                    <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                    <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                  </a:bgFillStyleLst>
                </a:fmtScheme>
              </a:themeElements>
            </a:theme>
        """.trimIndent()

        val slideMasterXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <p:sldMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
              <p:cSld>
                <p:bg><p:bgPr><a:solidFill><a:srgbClr val="${theme.bgHex}"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>
                <p:spTree>
                  <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
                  <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
                </p:spTree>
              </p:cSld>
              <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
              <p:sldLayoutIdLst>
                <p:sldLayoutId id="2147483649" r:id="rId1"/>
              </p:sldLayoutIdLst>
              <p:txStyles>
                <p:titleStyle><a:lvl1pPr algn="l"><a:defRPr sz="3200" b="1"/></a:lvl1pPr></p:titleStyle>
                <p:bodyStyle><a:lvl1pPr algn="l"><a:defRPr sz="2000"/></a:lvl1pPr></p:bodyStyle>
                <p:otherStyle><a:lvl1pPr algn="l"><a:defRPr sz="1600"/></a:lvl1pPr></p:otherStyle>
              </p:txStyles>
            </p:sldMaster>
        """.trimIndent()

        val slideMasterRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
            </Relationships>
        """.trimIndent()

        val slideLayoutXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <p:sldLayout xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" type="blank" preserve="1">
              <p:cSld name="Blank">
                <p:spTree>
                  <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
                  <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
                </p:spTree>
              </p:cSld>
              <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
            </p:sldLayout>
        """.trimIndent()

        val slideLayoutRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
            </Relationships>
        """.trimIndent()

        val slideRels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
            </Relationships>
        """.trimIndent()

        writeFileAtomically(outFile) { fos ->
            ZipOutputStream(fos).use { zos ->
                putZipText(zos, "[Content_Types].xml", contentTypes)
                putZipText(zos, "_rels/.rels", rootRels)
                putZipText(zos, "ppt/presentation.xml", presentationXml)
                putZipText(zos, "ppt/_rels/presentation.xml.rels", presentationRels)
                putZipText(zos, "ppt/theme/theme1.xml", themeXml)
                putZipText(zos, "ppt/slideMasters/slideMaster1.xml", slideMasterXml)
                putZipText(zos, "ppt/slideMasters/_rels/slideMaster1.xml.rels", slideMasterRels)
                putZipText(zos, "ppt/slideLayouts/slideLayout1.xml", slideLayoutXml)
                putZipText(zos, "ppt/slideLayouts/_rels/slideLayout1.xml.rels", slideLayoutRels)

                effectiveSlides.forEachIndexed { idx, slide ->
                    val num = idx + 1
                    val slideXml = buildSlideXml(
                        slide = slide,
                        slideNumber = num,
                        totalSlides = effectiveSlides.size,
                        deckTitle = cleanDeck,
                        theme = theme,
                    )
                    putZipText(zos, "ppt/slides/slide$num.xml", slideXml)
                    putZipText(zos, "ppt/slides/_rels/slide$num.xml.rels", slideRels)
                }
            }
        }
        return outFile
    }

    private fun buildSlideXml(
        slide: SlideItem,
        slideNumber: Int,
        totalSlides: Int,
        deckTitle: String,
        theme: PptThemeStyle,
    ): String {
        val isCover = slideNumber == 1
        val titleText = slide.title.trim().ifBlank { "幻灯片 $slideNumber" }
        val bulletLines = slide.bullets.map { it.trim() }.filter { it.isNotEmpty() }
        val bgColor = theme.bgHex
        val accentColor = theme.accentHex
        val titleColor = theme.titleHex
        val bodyColor = theme.bodyHex
        val footerColor = theme.footerHex
        val titleSize = if (isCover) 3800 else 3000
        val titleY = if (isCover) 1350000 else 560000
        val bodyY = if (isCover) 2750000 else 1880000
        val bodyH = if (isCover) 3000000 else 4100000
        val contentX = if (isCover) 860000 else 720000
        val contentW = if (isCover) 10612000 else 10752000

        val bulletFontSz = when {
            bulletLines.size > 9 -> 1400
            bulletLines.size > 6 -> 1650
            bulletLines.size > 4 -> 1800
            else -> 2000
        }
        val bulletAfterPts = if (bulletLines.size > 5) 500 else 1000
        val bulletLinePct = if (bulletLines.size > 5) 118000 else 135000

        val bulletsXml = buildString {
            if (bulletLines.isEmpty()) {
                append("""<a:p><a:endParaRPr lang="zh-CN" sz="2000"/></a:p>""")
            } else {
                for (line in bulletLines) {
                    append("""<a:p><a:pPr marL="342900" indent="-228600"><a:lnSpc><a:spcPct val="$bulletLinePct"/></a:lnSpc><a:spcAft><a:spcPts val="$bulletAfterPts"/></a:spcAft><a:buClr><a:srgbClr val="$accentColor"/></a:buClr><a:buChar char="•"/></a:pPr>""")
                    append("""<a:r><a:rPr lang="zh-CN" sz="$bulletFontSz" dirty="0"><a:solidFill><a:srgbClr val="$bodyColor"/></a:solidFill><a:latin typeface="Calibri"/><a:ea typeface="微软雅黑"/></a:rPr>""")
                    append("""<a:t>${xmlEscape(line)}</a:t></a:r></a:p>""")
                }
            }
        }

        val notesComment = slide.notes.trim().takeIf { it.isNotEmpty() }?.let { note ->
            val safeNote = note.replace("--", "—").replace("-->", "—>")
            "<!-- sol-notes:$safeNote -->"
        }.orEmpty()

        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            if (notesComment.isNotEmpty()) append(notesComment)
            append("""<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">""")
            append("<p:cSld>")
            append("""<p:bg><p:bgPr><a:solidFill><a:srgbClr val="$bgColor"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>""")
            append("<p:spTree>")
            append("""<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>""")
            append("""<p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>""")

            // Top Brand Accent Strip
            append(
                """<p:sp><p:nvSpPr><p:cNvPr id="2" name="AccentBar"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>""" +
                    """<p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="12192000" cy="160000"/></a:xfrm>""" +
                    """<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="$accentColor"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>""",
            )

            // Cover Slide Left Vertical Accent Spine
            if (isCover) {
                append(
                    """<p:sp><p:nvSpPr><p:cNvPr id="6" name="CoverSpine"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>""" +
                        """<p:spPr><a:xfrm><a:off x="540000" y="1380000"/><a:ext cx="110000" cy="4100000"/></a:xfrm>""" +
                        """<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="$accentColor"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>""",
                )
            }

            // Slide Title TextBox
            append(
                """<p:sp><p:nvSpPr><p:cNvPr id="3" name="Title"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>""" +
                    """<p:spPr><a:xfrm><a:off x="$contentX" y="$titleY"/><a:ext cx="$contentW" cy="1150000"/></a:xfrm>""" +
                    """<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>""" +
                    """<p:txBody><a:bodyPr wrap="square" anchor="ctr"/><a:lstStyle/>""" +
                    """<a:p><a:r><a:rPr lang="zh-CN" sz="$titleSize" b="1" dirty="0"><a:solidFill><a:srgbClr val="$titleColor"/></a:solidFill><a:latin typeface="Calibri"/><a:ea typeface="微软雅黑"/></a:rPr>""" +
                    """<a:t>${xmlEscape(titleText)}</a:t></a:r></a:p></p:txBody></p:sp>""",
            )

            // Slide Bullets TextBox
            append(
                """<p:sp><p:nvSpPr><p:cNvPr id="4" name="Content"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>""" +
                    """<p:spPr><a:xfrm><a:off x="$contentX" y="$bodyY"/><a:ext cx="$contentW" cy="$bodyH"/></a:xfrm>""" +
                    """<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>""" +
                    """<p:txBody><a:bodyPr wrap="square" anchor="t"/><a:lstStyle/>$bulletsXml</p:txBody></p:sp>""",
            )

            // Footer TextBox
            val footerText = "$deckTitle  ·  $slideNumber / $totalSlides"
            append(
                """<p:sp><p:nvSpPr><p:cNvPr id="5" name="Footer"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>""" +
                    """<p:spPr><a:xfrm><a:off x="720000" y="6240000"/><a:ext cx="10752000" cy="360000"/></a:xfrm>""" +
                    """<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>""" +
                    """<p:txBody><a:bodyPr wrap="square"/><a:lstStyle/>""" +
                    """<a:p><a:pPr algn="r"/><a:r><a:rPr lang="zh-CN" sz="1100" dirty="0"><a:solidFill><a:srgbClr val="$footerColor"/></a:solidFill><a:latin typeface="Calibri"/><a:ea typeface="微软雅黑"/></a:rPr>""" +
                    """<a:t>${xmlEscape(footerText)}</a:t></a:r></a:p></p:txBody></p:sp>""",
            )

            append("</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>")
        }
    }

    fun readPptx(inputStream: InputStream): List<SlideItem> {
        val entries = readZipEntriesBounded(inputStream) { name ->
            PPTX_SLIDE_ENTRY_REGEX.matches(name)
        }
        val sortedSlides = entries.entries.sortedBy { extractTrailingIndex(it.key) }
        val slides = mutableListOf<SlideItem>()

        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        for ((index, entry) in sortedSlides.withIndex()) {
            val rawXml = entry.value.toString(Charsets.UTF_8)
            val notes = SOL_NOTES_COMMENT_REGEX.find(rawXml)?.groupValues?.getOrNull(1)?.trim().orEmpty()

            val shapeParagraphs = mutableListOf<Pair<String, List<String>>>()
            val parser = factory.newPullParser()
            parser.setInput(ByteArrayInputStream(entry.value), "UTF-8")

            var currentShapeName = ""
            var currentShapeLines = mutableListOf<String>()
            var inShape = false
            var inPara = false
            val paraBuf = StringBuilder()

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when (localTag(parser.name)) {
                            "sp" -> {
                                inShape = true
                                currentShapeName = ""
                                currentShapeLines = mutableListOf()
                            }
                            "cNvPr" -> {
                                if (inShape && currentShapeName.isEmpty()) {
                                    currentShapeName = attrByLocalName(parser, "name").orEmpty()
                                }
                            }
                            "p" -> {
                                if (inShape) {
                                    inPara = true
                                    paraBuf.setLength(0)
                                }
                            }
                            "t" -> if (inPara) paraBuf.append(parser.nextText())
                            "br" -> if (inPara) paraBuf.append('\n')
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (localTag(parser.name)) {
                            "p" -> {
                                if (inPara) {
                                    val line = paraBuf.toString().trim()
                                    if (line.isNotEmpty()) currentShapeLines.add(line)
                                    inPara = false
                                }
                            }
                            "sp" -> {
                                if (inShape && currentShapeLines.isNotEmpty()) {
                                    shapeParagraphs.add(currentShapeName to currentShapeLines)
                                }
                                inShape = false
                            }
                        }
                    }
                }
                eventType = parser.next()
            }

            // Exclude our auto-generated Footer shape from content bullets
            val contentShapes = shapeParagraphs.filterNot { (shapeName, _) ->
                shapeName.equals("Footer", ignoreCase = true)
            }
            val flatLines = contentShapes.flatMap { it.second }
            val slideTitle = flatLines.firstOrNull().orEmpty().ifBlank { "幻灯片 ${index + 1}" }
            val bullets = flatLines.drop(1).map { line ->
                line.removePrefix("•").removePrefix("-").removePrefix("*").trim()
            }.filter { it.isNotEmpty() }

            slides.add(SlideItem(title = slideTitle, bullets = bullets, notes = notes))
        }
        return slides
    }

    // ============================================================================================
    // 4. NATIVE MULTI-PAGE VECTOR A4 .PDF PRO EXPORT (TABLES, CODE, QUOTES, WATERMARK, 第 X / Y 页)
    // ============================================================================================

    fun writePdf(
        title: String,
        bodyText: String,
        outFile: File,
        watermark: String = "",
    ): File = writePdfInternal(
        title = title,
        bodyText = bodyText,
        outFile = outFile,
        watermark = watermark,
        chartSpec = null,
    )

    /**
     * Exports a Markdown summary / report to multi-page A4 vector PDF with an embedded native vector
     * bar or line chart rendered directly onto the Android PDF Canvas.
     */
    fun writePdfWithChart(
        title: String,
        bodyText: String,
        outFile: File,
        chartSpec: PdfChartSpec? = null,
        watermark: String = "",
    ): File = writePdfInternal(
        title = title,
        bodyText = bodyText,
        outFile = outFile,
        watermark = watermark,
        chartSpec = chartSpec,
    )

    /**
     * Exports a DAG-evaluated spreadsheet to A4 vector PDF, rendering both the structured data table
     * and an optional native vector bar/line chart directly onto the PDF Canvas.
     */
    fun writeSpreadsheetPdf(
        sheetName: String,
        grid: List<List<String>>,
        outFile: File,
        chartType: PdfChartType = PdfChartType.BAR,
        includeChart: Boolean = true,
        watermark: String = "",
    ): File {
        val dagEval = evaluateSheetDag(grid)
        val cleanName = sheetName.trim().ifBlank { "Sol Next 数据表" }
        val chartSpec = if (includeChart) extractPdfChartSpec(grid, title = "$cleanName · 数据图表", chartType = chartType, dagResult = dagEval) else null
        val tableMarkdown = buildString {
            appendLine("## 数据明细（DAG 拓扑引擎 · ${dagEval.topoOrderCount} 公式节点）")
            if (dagEval.values.isNotEmpty()) {
                val cols = (dagEval.values.maxOfOrNull { it.size } ?: 1).coerceIn(1, 10)
                val headerRow = List(cols) { c -> dagEval.values.first().getOrElse(c) { colIndexToLetters(c) }.ifBlank { colIndexToLetters(c) } }
                appendLine("| " + headerRow.joinToString(" | ") { it.replace("|", "｜") } + " |")
                appendLine("| " + List(cols) { "---" }.joinToString(" | ") + " |")
                for (r in 1 until dagEval.values.size) {
                    val row = List(cols) { c -> dagEval.values[r].getOrElse(c) { "" }.replace("|", "｜") }
                    appendLine("| " + row.joinToString(" | ") + " |")
                }
            }
            if (dagEval.hasCycles) {
                appendLine()
                appendLine("> 注意：检测到 ${dagEval.cycleCells.size} 处循环引用，已按 `#CIRC!` 安全隔离。")
            }
        }
        return writePdfInternal(
            title = cleanName,
            bodyText = tableMarkdown,
            outFile = outFile,
            watermark = watermark,
            chartSpec = chartSpec,
        )
    }

    /**
     * Extracts numeric series & category labels from a spreadsheet grid for vector PDF chart rendering.
     */
    fun extractPdfChartSpec(
        grid: List<List<String>>,
        title: String = "",
        chartType: PdfChartType = PdfChartType.BAR,
        dagResult: DagEvalResult? = null,
    ): PdfChartSpec? {
        if (grid.size < 2) return null
        val eval = dagResult ?: evaluateSheetDag(grid)
        val lastFirst = eval.valueAt(grid.lastIndex, 0).trim()
        val excludeSummary = grid.size >= 3 && (
            lastFirst.contains("总计") ||
                lastFirst.contains("合计") ||
                lastFirst.contains("汇总") ||
                lastFirst.equals("total", ignoreCase = true) ||
                lastFirst.equals("sum", ignoreCase = true)
            )
        val endExclusive = if (excludeSummary) grid.size - 1 else grid.size
        val rowIndices = (1 until endExclusive).take(12)
        if (rowIndices.isEmpty()) return null
        val colCount = (grid.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
        val categories = rowIndices.map { r ->
            eval.valueAt(r, 0).trim().ifBlank { "第${r + 1}行" }
        }
        val startCol = if (colCount > 1) 1 else 0
        val series = mutableListOf<PdfChartSeries>()
        for (c in startCol until colCount) {
            if (series.size >= 6) break
            var validCount = 0
            val vals = rowIndices.map { r ->
                val rawVal = eval.valueAt(r, c)
                val parsed = if (rawVal.startsWith("#")) null else parseCellNumber(rawVal)
                if (parsed != null) {
                    validCount++
                    parsed
                } else {
                    0.0
                }
            }
            if (validCount > 0) {
                val hdr = grid.firstOrNull()?.getOrNull(c)?.trim().orEmpty().ifBlank { "列 ${colIndexToLetters(c)}" }
                series.add(PdfChartSeries(name = hdr, values = vals))
            }
        }
        if (series.isEmpty()) return null
        return PdfChartSpec(
            title = title.ifBlank { "数据可视化图表" },
            categories = categories,
            series = series,
            chartType = chartType,
        )
    }

    /**
     * Draws a crisp native vector bar or line chart directly onto an Android PDF [Canvas].
     * All axes, gridlines, bars, polylines, data markers, and labels are pure vector primitives.
     */
    fun drawVectorChartOnPdfCanvas(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        spec: PdfChartSpec,
    ) {
        if (spec.categories.isEmpty() || spec.series.isEmpty() || width <= 40f || height <= 40f) return
        val seriesPalette = intArrayOf(
            Color.rgb(26, 115, 232),
            Color.rgb(5, 150, 105),
            Color.rgb(217, 119, 6),
            Color.rgb(124, 58, 237),
            Color.rgb(8, 145, 178),
            Color.rgb(225, 29, 72),
        )

        val cardRect = RectF(left, top, left + width, top + height)
        val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(250, 251, 253)
            style = Paint.Style.FILL
        }
        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(219, 226, 235)
            style = Paint.Style.STROKE
            strokeWidth = 0.75f
        }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 23, 42)
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val legendPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(71, 85, 105)
            textSize = 8.0f
            typeface = Typeface.SANS_SERIF
        }
        val axisLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(100, 116, 139)
            textSize = 7.6f
            typeface = Typeface.SANS_SERIF
        }
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(226, 232, 240)
            style = Paint.Style.STROKE
            strokeWidth = 0.6f
            pathEffect = DashPathEffect(floatArrayOf(3f, 3f), 0f)
        }
        val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(148, 163, 184)
            style = Paint.Style.STROKE
            strokeWidth = 0.9f
        }

        // Outer rounded card
        canvas.drawRoundRect(cardRect, 8f, 8f, cardBgPaint)
        canvas.drawRoundRect(cardRect, 8f, 8f, cardBorderPaint)

        // Header: title on left, compact legend on right
        val padX = 14f
        val titleY = top + 20f
        canvas.drawText(spec.title.take(32), left + padX, titleY, titlePaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        var legendCursorX = left + width - padX
        for (sIdx in spec.series.indices.reversed()) {
            val sName = spec.series[sIdx].name.take(10)
            val tw = legendPaint.measureText(sName)
            val itemW = tw + 11f
            if (legendCursorX - itemW < left + width * 0.44f) break
            legendCursorX -= tw
            canvas.drawText(sName, legendCursorX, titleY - 0.5f, legendPaint)
            legendCursorX -= 7f
            dotPaint.color = seriesPalette[sIdx % seriesPalette.size]
            canvas.drawCircle(legendCursorX, titleY - 3.2f, 2.8f, dotPaint)
            legendCursorX -= 10f
        }

        val plotLeft = left + 44f
        val plotRight = left + width - padX
        val plotTop = top + 34f
        val plotBottom = top + height - 26f
        val plotW = (plotRight - plotLeft).coerceAtLeast(30f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(30f)

        val allValues = spec.series.flatMap { it.values }
        val rawMax = allValues.maxOrNull() ?: 0.0
        val rawMin = allValues.minOrNull() ?: 0.0
        val chartMax = max(rawMax, 0.0).let { if (it <= 1e-9 && rawMin >= 0.0) 1.0 else it * 1.08 }
        val chartMin = min(rawMin, 0.0).let { if (it < 0.0) it * 1.08 else 0.0 }
        val span = (chartMax - chartMin).coerceAtLeast(1e-9)
        val zeroY = plotTop + plotH * (chartMax / span).toFloat()

        // Horizontal Y-axis gridlines & scale ticks
        val gridSteps = 4
        axisLabelPaint.textAlign = Paint.Align.RIGHT
        for (i in 0..gridSteps) {
            val frac = i.toFloat() / gridSteps.toFloat()
            val y = plotTop + plotH * frac
            val tickVal = chartMax - span * frac.toDouble()
            canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
            canvas.drawText(formatPdfCompactNumber(tickVal), plotLeft - 6f, y + 2.6f, axisLabelPaint)
        }
        canvas.drawLine(plotLeft, zeroY, plotRight, zeroY, baselinePaint)

        val catCount = spec.categories.size.coerceAtLeast(1)
        val slotW = plotW / catCount.toFloat()

        when (spec.chartType) {
            PdfChartType.BAR -> {
                val nSeries = spec.series.size.coerceAtLeast(1)
                val groupPad = (slotW * 0.16f).coerceIn(3f, 14f)
                val availW = (slotW - groupPad * 2f).coerceAtLeast(6f)
                val gap = if (nSeries > 1) 2.2f else 0f
                val barW = ((availW - gap * (nSeries - 1)) / nSeries.toFloat()).coerceIn(4f, 26f)
                val groupW = barW * nSeries + gap * (nSeries - 1)
                val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val valLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(51, 65, 85)
                    textSize = 7.0f
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.SANS_SERIF
                }

                for (catIdx in 0 until catCount) {
                    val startX = plotLeft + catIdx * slotW + (slotW - groupW) / 2f
                    spec.series.forEachIndexed { sIdx, ser ->
                        val v = ser.values.getOrElse(catIdx) { 0.0 }
                        val barY = plotTop + plotH * ((chartMax - v) / span).toFloat()
                        val rectTop = min(zeroY, barY)
                        val rectBot = max(zeroY, barY)
                        if (abs(v) > 1e-12 && rectBot - rectTop >= 0.5f) {
                            val x = startX + sIdx * (barW + gap)
                            barPaint.color = seriesPalette[sIdx % seriesPalette.size]
                            canvas.drawRoundRect(RectF(x, rectTop, x + barW, rectBot), 2.5f, 2.5f, barPaint)
                            if (nSeries == 1 && catCount <= 8) {
                                val labelY = if (v >= 0.0) (rectTop - 3f).coerceAtLeast(plotTop + 7f) else (rectBot + 8f).coerceAtMost(plotBottom)
                                canvas.drawText(formatPdfCompactNumber(v), x + barW / 2f, labelY, valLabelPaint)
                            }
                        }
                    }
                }
            }
            PdfChartType.LINE -> {
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.9f
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                }
                val nodeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.6f
                }

                spec.series.forEachIndexed { sIdx, ser ->
                    val sColor = seriesPalette[sIdx % seriesPalette.size]
                    val linePath = Path()
                    val areaPath = Path()
                    val pts = ArrayList<Pair<Float, Float>>(catCount)
                    for (catIdx in 0 until catCount) {
                        val v = ser.values.getOrElse(catIdx) { 0.0 }
                        val cx = plotLeft + catIdx * slotW + slotW / 2f
                        val cy = plotTop + plotH * ((chartMax - v) / span).toFloat()
                        pts.add(cx to cy)
                        if (catIdx == 0) {
                            linePath.moveTo(cx, cy)
                            areaPath.moveTo(cx, zeroY)
                            areaPath.lineTo(cx, cy)
                        } else {
                            linePath.lineTo(cx, cy)
                            areaPath.lineTo(cx, cy)
                        }
                    }
                    if (spec.series.size == 1 && pts.size >= 2) {
                        areaPath.lineTo(pts.last().first, zeroY)
                        areaPath.close()
                        areaPaint.color = Color.argb(26, Color.red(sColor), Color.green(sColor), Color.blue(sColor))
                        canvas.drawPath(areaPath, areaPaint)
                    }
                    strokePaint.color = sColor
                    canvas.drawPath(linePath, strokePaint)
                    nodeStrokePaint.color = sColor
                    for ((cx, cy) in pts) {
                        canvas.drawCircle(cx, cy, 3.0f, nodeFillPaint)
                        canvas.drawCircle(cx, cy, 3.0f, nodeStrokePaint)
                    }
                }
            }
        }

        // X-axis category labels
        axisLabelPaint.textAlign = Paint.Align.CENTER
        val maxChars = when {
            catCount <= 5 -> 8
            catCount <= 8 -> 6
            else -> 4
        }
        for (catIdx in 0 until catCount) {
            val rawLbl = spec.categories[catIdx]
            val lbl = if (rawLbl.length > maxChars) rawLbl.take(maxChars - 1) + "…" else rawLbl
            val cx = plotLeft + catIdx * slotW + slotW / 2f
            canvas.drawText(lbl, cx, plotBottom + 13f, axisLabelPaint)
        }
    }

    private fun formatPdfCompactNumber(v: Double): String {
        if (!v.isFinite()) return "0"
        val clean = if (abs(v) < 1e-12) 0.0 else v
        return when {
            abs(clean) >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", clean / 1_000_000.0)
            abs(clean) >= 10_000.0 -> String.format(Locale.US, "%.1fk", clean / 1_000.0)
            abs(clean - round(clean)) < 1e-6 -> round(clean).toLong().toString()
            else -> String.format(Locale.US, "%.1f", clean).trimEnd('0').trimEnd('.')
        }
    }

    private fun writePdfInternal(
        title: String,
        bodyText: String,
        outFile: File,
        watermark: String = "",
        chartSpec: PdfChartSpec? = null,
    ): File {
        outFile.parentFile?.mkdirs()
        val pageWidth = 595 // A4 width in PostScript points (210mm)
        val pageHeight = 842 // A4 height in PostScript points (297mm)
        val marginH = 48f
        val marginTopFirst = 52f
        val marginTopNext = 56f
        val marginBottom = 56f
        val contentWidth = (pageWidth - marginH * 2).toInt()
        val maxContentY = pageHeight - marginBottom

        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(26, 115, 232)
            style = Paint.Style.FILL
        }
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(226, 232, 240)
            strokeWidth = 0.9f
        }
        val tableHeaderBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(232, 240, 254)
            style = Paint.Style.FILL
        }
        val tableZebraBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(248, 250, 252)
            style = Paint.Style.FILL
        }
        val tableBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(203, 213, 225)
            style = Paint.Style.STROKE
            strokeWidth = 0.75f
        }
        val codeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(241, 245, 249)
            style = Paint.Style.FILL
        }
        val codeHeaderBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(226, 232, 240)
            style = Paint.Style.FILL
        }
        val quoteBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(248, 250, 252)
            style = Paint.Style.FILL
        }

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 23, 42)
            textSize = 20f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val h1Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 23, 42)
            textSize = 15f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val h2Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 58, 138)
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val h3Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(51, 65, 85)
            textSize = 11.8f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(31, 41, 55)
            textSize = 10.6f
            typeface = Typeface.SANS_SERIF
        }
        val quotePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(71, 85, 105)
            textSize = 10.2f
            typeface = Typeface.SANS_SERIF
        }
        val codePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 23, 42)
            textSize = 9.2f
            typeface = Typeface.MONOSPACE
        }
        val codeLangPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 58, 138)
            textSize = 8.4f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val tableHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 23, 42)
            textSize = 9.6f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val tableCellPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(31, 41, 55)
            textSize = 9.4f
            typeface = Typeface.SANS_SERIF
        }
        val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(100, 116, 139)
            textSize = 8.8f
            typeface = Typeface.SANS_SERIF
        }

        val cleanTitle = title.trim().ifBlank { "Sol Next 文档" }
        val cleanWatermark = watermark.trim()

        // Stage 1: Virtual pagination so we know exact total page count Y for `第 X / Y 页`
        val pages = mutableListOf<MutableList<(Canvas) -> Unit>>()
        var currentOps = mutableListOf<(Canvas) -> Unit>()
        pages.add(currentOps)
        var cursorY = marginTopFirst

        fun currentTopMargin(): Float = if (pages.size == 1) marginTopFirst else marginTopNext

        fun startNextPage() {
            currentOps = mutableListOf()
            pages.add(currentOps)
            cursorY = marginTopNext
        }

        fun buildStaticLayout(text: String, paint: TextPaint, width: Int, lineMult: Float = 1.25f): StaticLayout {
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(24))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2.2f, lineMult)
                .setIncludePad(false)
                .build()
        }

        fun emitWrappedBlock(
            text: String,
            paint: TextPaint,
            indentLeft: Float = 0f,
            spaceBefore: Float = 0f,
            spaceAfter: Float = 6f,
        ) {
            val width = (contentWidth - indentLeft.toInt()).coerceAtLeast(80)
            val layout = buildStaticLayout(text, paint, width)

            if (cursorY + spaceBefore + layout.height <= maxContentY) {
                cursorY += spaceBefore
                val drawY = cursorY
                currentOps.add { c ->
                    c.save()
                    c.translate(marginH + indentLeft, drawY)
                    layout.draw(c)
                    c.restore()
                }
                cursorY += layout.height + spaceAfter
                return
            }

            if (layout.height <= (maxContentY - marginTopNext)) {
                startNextPage()
                val drawY = cursorY
                currentOps.add { c ->
                    c.save()
                    c.translate(marginH + indentLeft, drawY)
                    layout.draw(c)
                    c.restore()
                }
                cursorY += layout.height + spaceAfter
            } else {
                for (lineIdx in 0 until layout.lineCount) {
                    val lineStart = layout.getLineStart(lineIdx)
                    val lineEnd = layout.getLineEnd(lineIdx)
                    val lineHeight = (layout.getLineBottom(lineIdx) - layout.getLineTop(lineIdx)).toFloat()
                    if (cursorY + lineHeight > maxContentY) {
                        startNextPage()
                    }
                    val lineText = text.substring(lineStart, lineEnd).trimEnd('\n', '\r')
                    val drawBaseline = cursorY - paint.fontMetrics.top
                    currentOps.add { c ->
                        c.drawText(lineText, marginH + indentLeft, drawBaseline, paint)
                    }
                    cursorY += lineHeight
                }
                cursorY += spaceAfter
            }
        }

        fun emitShadedLeftBorderBox(
            lines: List<String>,
            textPaint: TextPaint,
            bgPaint: Paint,
            headerTag: String = "",
            drawOuterBorder: Boolean = false,
            lineMult: Float = 1.22f,
        ) {
            val barWidth = 3.2f
            val padX = 10f
            val padY = 7f
            val innerWidth = (contentWidth - (barWidth + padX * 2f).toInt()).coerceAtLeast(80)
            val lineLayouts = lines.map { ln -> buildStaticLayout(ln.ifEmpty { " " }, textPaint, innerWidth, lineMult) }
            val headerH = if (headerTag.isNotEmpty()) 17f else 0f

            cursorY += 4f
            var idx = 0
            var firstChunk = true
            while (idx < lineLayouts.size) {
                val tagH = if (firstChunk) headerH else 0f
                val firstLineH = lineLayouts[idx].height.toFloat()
                if (cursorY + tagH + padY * 2f + firstLineH > maxContentY && cursorY > currentTopMargin() + 4f) {
                    startNextPage()
                }
                val chunkLayouts = mutableListOf<StaticLayout>()
                var chunkTextH = 0f
                while (idx < lineLayouts.size) {
                    val lh = lineLayouts[idx].height.toFloat()
                    val needed = tagH + padY * 2f + chunkTextH + lh
                    if (chunkLayouts.isNotEmpty() && cursorY + needed > maxContentY) break
                    chunkLayouts.add(lineLayouts[idx])
                    chunkTextH += lh
                    idx++
                }
                val boxTop = cursorY
                val boxHeight = tagH + padY * 2f + chunkTextH
                val boxBottom = boxTop + boxHeight
                val boxRight = marginH + contentWidth.toFloat()
                val showHeader = firstChunk && headerTag.isNotEmpty()
                val capturedLayouts = chunkLayouts.toList()

                currentOps.add { c ->
                    c.drawRect(marginH, boxTop, boxRight, boxBottom, bgPaint)
                    if (showHeader) {
                        c.drawRect(marginH, boxTop, boxRight, boxTop + tagH, codeHeaderBgPaint)
                        c.drawText(headerTag, marginH + barWidth + padX, boxTop + 12f, codeLangPaint)
                    }
                    if (drawOuterBorder) {
                        c.drawRect(marginH, boxTop, boxRight, boxBottom, tableBorderPaint)
                    }
                    c.drawRect(marginH, boxTop, marginH + barWidth, boxBottom, accentPaint)
                    var y = boxTop + tagH + padY
                    for (ly in capturedLayouts) {
                        c.save()
                        c.translate(marginH + barWidth + padX, y)
                        ly.draw(c)
                        c.restore()
                        y += ly.height.toFloat()
                    }
                }
                cursorY = boxBottom + if (idx < lineLayouts.size) 4f else 8f
                firstChunk = false
                if (idx < lineLayouts.size) startNextPage()
            }
        }

        fun emitPdfTable(table: DocBlock.Table) {
            val colCount = table.headers.size.coerceAtLeast(1)
            val colW = contentWidth.toFloat() / colCount.toFloat()
            val padX = 6f
            val padY = 5f
            val innerW = (colW - padX * 2f).toInt().coerceAtLeast(24)

            fun measureRow(cells: List<String>, paint: TextPaint): Pair<List<StaticLayout>, Float> {
                val layouts = List(colCount) { ci ->
                    val txt = stripInlineMarkdown(cells.getOrElse(ci) { "" })
                    buildStaticLayout(txt.ifEmpty { " " }, paint, innerW, lineMult = 1.15f)
                }
                val h = (layouts.maxOfOrNull { it.height } ?: 12).toFloat() + padY * 2f
                return layouts to h
            }

            fun drawMeasuredRow(layouts: List<StaticLayout>, rowH: Float, bgPaint: Paint?) {
                val topY = cursorY
                val botY = topY + rowH
                val rightX = marginH + contentWidth.toFloat()
                currentOps.add { c ->
                    if (bgPaint != null) {
                        c.drawRect(marginH, topY, rightX, botY, bgPaint)
                    }
                    c.drawRect(marginH, topY, rightX, botY, tableBorderPaint)
                    for (ci in 1 until colCount) {
                        val vx = marginH + ci * colW
                        c.drawLine(vx, topY, vx, botY, tableBorderPaint)
                    }
                    layouts.forEachIndexed { ci, ly ->
                        c.save()
                        c.translate(marginH + ci * colW + padX, topY + padY)
                        ly.draw(c)
                        c.restore()
                    }
                }
                cursorY = botY
            }

            cursorY += 4f
            val (hdrLayouts, hdrH) = measureRow(table.headers, tableHeaderPaint)
            val firstRowH = table.rows.firstOrNull()?.let { measureRow(it, tableCellPaint).second } ?: 0f
            if (cursorY + hdrH + min(firstRowH, 60f) > maxContentY && cursorY > currentTopMargin() + 4f) {
                startNextPage()
            }
            drawMeasuredRow(hdrLayouts, hdrH, tableHeaderBgPaint)

            table.rows.forEachIndexed { rIdx, row ->
                val (rowLayouts, rowH) = measureRow(row, tableCellPaint)
                if (cursorY + rowH > maxContentY && cursorY > currentTopMargin() + hdrH + 4f) {
                    startNextPage()
                    drawMeasuredRow(hdrLayouts, hdrH, tableHeaderBgPaint)
                }
                val bg = if (rIdx % 2 == 1) tableZebraBgPaint else null
                drawMeasuredRow(rowLayouts, rowH, bg)
            }
            cursorY += 8f
        }

        // Page 1 Title Banner
        emitWrappedBlock(cleanTitle, titlePaint, spaceBefore = 0f, spaceAfter = 5f)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        emitWrappedBlock("生成时间：$stamp  ·  Sol Next 自研办公引擎", metaPaint, spaceAfter = 8f)
        val titleRuleY = cursorY
        currentOps.add { c -> c.drawLine(marginH, titleRuleY, pageWidth - marginH, titleRuleY, rulePaint) }
        cursorY += 12f

        if (chartSpec != null && chartSpec.categories.isNotEmpty() && chartSpec.series.isNotEmpty()) {
            val chartHeight = 204f
            if (cursorY + chartHeight > maxContentY && cursorY > currentTopMargin() + 4f) {
                startNextPage()
            }
            val chartTop = cursorY
            currentOps.add { c ->
                drawVectorChartOnPdfCanvas(
                    canvas = c,
                    left = marginH,
                    top = chartTop,
                    width = contentWidth.toFloat(),
                    height = chartHeight,
                    spec = chartSpec,
                )
            }
            cursorY = chartTop + chartHeight + 14f
        }

        val blocks = parseMarkdownBlocks(bodyText)
        for (block in blocks) {
            when (block) {
                DocBlock.Blank -> {
                    cursorY += 8f
                    if (cursorY > maxContentY) startNextPage()
                }
                DocBlock.Divider -> {
                    cursorY += 4f
                    if (cursorY > maxContentY) startNextPage()
                    val y = cursorY
                    currentOps.add { c -> c.drawLine(marginH, y, pageWidth - marginH, y, rulePaint) }
                    cursorY += 10f
                }
                is DocBlock.Heading -> {
                    when (block.level) {
                        1 -> emitWrappedBlock(stripInlineMarkdown(block.text), h1Paint, spaceBefore = 12f, spaceAfter = 6f)
                        2 -> emitWrappedBlock(stripInlineMarkdown(block.text), h2Paint, spaceBefore = 10f, spaceAfter = 5f)
                        else -> emitWrappedBlock(stripInlineMarkdown(block.text), h3Paint, spaceBefore = 8f, spaceAfter = 4f)
                    }
                }
                is DocBlock.Bullet -> {
                    emitWrappedBlock("• " + stripInlineMarkdown(block.text), bodyPaint, indentLeft = 14f, spaceBefore = 1f, spaceAfter = 4f)
                }
                is DocBlock.Numbered -> {
                    emitWrappedBlock(stripInlineMarkdown(block.text), bodyPaint, indentLeft = 12f, spaceBefore = 1f, spaceAfter = 4f)
                }
                is DocBlock.Blockquote -> {
                    emitShadedLeftBorderBox(
                        lines = block.lines.map { stripInlineMarkdown(it) },
                        textPaint = quotePaint,
                        bgPaint = quoteBgPaint,
                        drawOuterBorder = false,
                    )
                }
                is DocBlock.CodeBlock -> {
                    emitShadedLeftBorderBox(
                        lines = block.lines,
                        textPaint = codePaint,
                        bgPaint = codeBgPaint,
                        headerTag = block.language.uppercase(Locale.ROOT),
                        drawOuterBorder = true,
                        lineMult = 1.15f,
                    )
                }
                is DocBlock.Table -> {
                    emitPdfTable(block)
                }
                is DocBlock.Paragraph -> {
                    emitWrappedBlock(stripInlineMarkdown(block.text), bodyPaint, spaceBefore = 1f, spaceAfter = 5f)
                }
            }
        }

        // Stage 2: Materialize vector PDF pages with crisp headers, `第 X / Y 页` footers & optional watermark
        while (pages.size > 1 && pages.last().isEmpty()) {
            pages.removeAt(pages.lastIndex)
        }
        val totalPages = pages.size.coerceAtLeast(1)
        val watermarkPaint = if (cleanWatermark.isNotEmpty()) {
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(28, 30, 58, 138)
                textSize = if (cleanWatermark.length <= 12) 34f else 24f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
        } else {
            null
        }

        val pdfDoc = PdfDocument()
        try {
            pages.forEachIndexed { pageIdx, drawOps ->
                val pageNo = pageIdx + 1
                val page = pdfDoc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNo).create())
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                // Top accent strip & running header on continuation pages
                if (pageNo == 1) {
                    canvas.drawRect(0f, 0f, pageWidth.toFloat(), 6f, accentPaint)
                } else {
                    canvas.drawRect(0f, 0f, pageWidth.toFloat(), 3f, accentPaint)
                    val headerTitle = if (cleanTitle.length > 36) cleanTitle.take(36) + "…" else cleanTitle
                    canvas.drawText(headerTitle, marginH, 27f, metaPaint)
                    val brandRight = "Sol Next"
                    val bw = metaPaint.measureText(brandRight)
                    canvas.drawText(brandRight, pageWidth - marginH - bw, 27f, metaPaint)
                    canvas.drawLine(marginH, 34f, pageWidth - marginH, 34f, rulePaint)
                }

                // Body vector elements
                drawOps.forEach { op -> op(canvas) }

                // Optional diagonal watermark
                if (watermarkPaint != null) {
                    val centersY = listOf(pageHeight * 0.28f, pageHeight * 0.54f, pageHeight * 0.78f)
                    for (cy in centersY) {
                        canvas.save()
                        canvas.rotate(-30f, pageWidth / 2f, cy)
                        canvas.drawText(cleanWatermark, pageWidth / 2f, cy, watermarkPaint)
                        canvas.restore()
                    }
                }

                // Clean Page Footer (`第 X / Y 页`)
                canvas.drawLine(marginH, pageHeight - 38f, pageWidth - marginH, pageHeight - 38f, rulePaint)
                canvas.drawText("Sol Next 自研办公引擎", marginH, pageHeight - 22f, metaPaint)
                val pageLabel = "第 $pageNo / $totalPages 页"
                val lw = metaPaint.measureText(pageLabel)
                canvas.drawText(pageLabel, pageWidth - marginH - lw, pageHeight - 22f, metaPaint)

                pdfDoc.finishPage(page)
            }

            writeFileAtomically(outFile) { fos ->
                pdfDoc.writeTo(fos)
            }
        } finally {
            pdfDoc.close()
        }
        return outFile
    }

    private fun stripInlineMarkdown(s: String): String =
        s.replace("**", "").replace("__", "").replace("`", "")

    // ============================================================================================
    // 5. DEEP 2-WAY WPS OFFICE INTEROP, FILEPROVIDER STAGING & DOWNLOADS COPY
    // ============================================================================================

    fun detectWpsOffice(): WpsStatus {
        val candidates = listOf(
            "cn.wps.moffice_eng" to "外部文档应用 (国内版)",
            "cn.wps.moffice_i18n" to "外部文档应用 (国际版)",
            "com.kingsoft.moffice_pro" to "外部文档应用 (专业版)",
            "cn.wps.moffice_extra" to "外部文档应用 (增强版)",
        )
        for ((pkg, label) in candidates) {
            if (isPackageInstalled(pkg)) {
                return WpsStatus(installed = true, packageName = pkg, labelZh = label)
            }
        }
        return WpsStatus(installed = false, packageName = "", labelZh = "未安装外部文档应用")
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        appContext.packageManager.getLaunchIntentForPackage(pkg) != null ||
            appContext.packageManager.getApplicationInfo(pkg, 0) != null
    }.getOrDefault(false)

    /**
     * Opens [file] directly in WPS Office with official 2-way read/write deep-link extras,
     * falling back cleanly to the Android system chooser when WPS is not installed.
     */
    fun openFileInWps(file: File, readOnly: Boolean = false): Result<String> = runCatching {
        require(file.exists() && file.length() > 0L) { "文档不存在或为空：${file.name}" }
        val (uri, stagedFile) = stageAndResolveShareUri(file)
        val kind = OfficeDocKind.fromFileName(file.name)
        val wps = detectWpsOffice()

        wpsSyncRecords[file.absolutePath] = StagedSyncRecord(
            canonicalFile = file,
            stagedFile = stagedFile,
            stagedMtimeAtLaunch = stagedFile.lastModified(),
            stagedSizeAtLaunch = stagedFile.length(),
        )

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, kind.mimeType)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            // Official WPS Office 2-way interop deep-link extras
            putExtra("OpenMode", if (readOnly) "ReadOnly" else "Normal")
            putExtra("SendSaveBroad", true)
            putExtra("SendCloseBroad", true)
            putExtra("ThirdPackage", appContext.packageName)
            putExtra("ClearTrace", false)
            putExtra("AutoJump", true)
            putExtra("EnterReviseMode", false)
        }

        if (wps.installed) {
            intent.setPackage(wps.packageName)
            runCatching {
                appContext.grantUriPermission(
                    wps.packageName,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            val directStarted = runCatching {
                appContext.startActivity(intent)
                true
            }.getOrDefault(false)
            if (directStarted) {
                return@runCatching "✓ 已拉起 ${wps.labelZh} 打开「${file.name}」（保存后可同步修改回流）"
            }
            // Fallback to system chooser if specific WPS build refuses explicit package target
            intent.setPackage(null)
        }

        val chooser = Intent.createChooser(intent, "打开办公文档：${file.name}").apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        appContext.startActivity(chooser)
        if (wps.installed) {
            "✓ 已通过系统文档选择器打开「${file.name}」"
        } else {
            "已调起系统文档应用打开「${file.name}」"
        }
    }

    fun shareFile(file: File): Result<String> = runCatching {
        require(file.exists() && file.length() > 0L) { "文件不存在：${file.name}" }
        val (uri, _) = stageAndResolveShareUri(file)
        val kind = OfficeDocKind.fromFileName(file.name)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = kind.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享办公文档：${file.name}").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(chooser)
        "✓ 已拉起系统分享面板（${file.name}）"
    }

    private fun stageAndResolveShareUri(file: File): Pair<Uri, File> {
        // Primary authority declared in AndroidManifest.xml: "${applicationId}.updatefiles" -> @xml/sol_ota_paths
        // Try canonical file directly first (`filesDir/office_docs/` is authorized via `<files-path name="office_docs" />`)
        // so WPS Office edits the canonical document directly in-place with true 2-way sync!
        val primaryAuthority = "${appContext.packageName}.updatefiles"
        val authorities = listOf(primaryAuthority, "${appContext.packageName}.fileprovider")

        var lastErr: Throwable? = null
        for (authority in authorities) {
            runCatching {
                return FileProvider.getUriForFile(appContext, authority, file) to file
            }.onFailure { lastErr = it }
        }

        // Fallback for any external/non-authorized path: stage inside `<cache-path name="office_docs_cache" />`
        val stagedDirs = listOf(
            providerShareDir,
            File(appContext.cacheDir, "exports").apply { mkdirs() },
        )
        for (dir in stagedDirs) {
            val stagedFile = File(dir, file.name)
            runCatching {
                if (stagedFile.canonicalPath != file.canonicalPath) {
                    file.copyTo(stagedFile, overwrite = true)
                }
                for (authority in authorities) {
                    runCatching {
                        return FileProvider.getUriForFile(appContext, authority, stagedFile) to stagedFile
                    }.onFailure { lastErr = it }
                }
            }.onFailure { lastErr = it }
        }
        throw IllegalStateException("FileProvider 无法分享文件 ${file.name}：${lastErr?.message}", lastErr)
    }

    /**
     * Copies any generated office file into public `Download/SolNext/` via zero-permission Android 10+ MediaStore.
     */
    fun saveToDownloadsCopy(file: File): Result<String> = runCatching {
        require(file.exists() && file.length() > 0L) { "源文件不存在：${file.name}" }
        val kind = OfficeDocKind.fromFileName(file.name)
        val resolver = appContext.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/SolNext"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, kind.mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("系统 MediaStore 创建下载文件失败")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input ->
                    input.copyTo(out)
                }
                out.flush()
            } ?: error("无法打开下载输出流")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "下载/SolNext/${file.name}"
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    // ============================================================================================
    // 6. HIGH-LEVEL EXPORT, IMPORT, RELOAD-FROM-WPS & LOCAL LIBRARY
    // ============================================================================================

    fun listSavedDocs(): List<OfficeDocMeta> {
        val list = docsDir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                OfficeDocMeta(
                    file = f,
                    name = f.name,
                    kind = OfficeDocKind.fromFileName(f.name),
                    sizeBytes = f.length(),
                    lastModified = f.lastModified(),
                )
            }
            .orEmpty()
        _savedDocs.value = list
        return list
    }

    fun refreshSavedDocs() {
        listSavedDocs()
    }

    fun deleteDoc(file: File): Boolean {
        wpsSyncRecords.remove(file.absolutePath)
        runCatching { file.canonicalPath }.getOrNull()?.let { canon ->
            managedEditedXlsxPaths.remove(canon)
            managedEditedDocxPaths.remove(canon)
            managedEditedPptxPaths.remove(canon)
        }
        runCatching { File(providerShareDir, file.name).delete() }
        val ok = runCatching { file.delete() }.getOrDefault(false)
        refreshSavedDocs()
        return ok
    }

    fun exportDocx(title: String, bodyText: String, existingFile: File? = null): Result<ExportedOfficeFile> = runCatching {
        val candidate = existingFile?.takeIf { it.parentFile?.canonicalPath == docsDir.canonicalPath && it.name.endsWith(".docx", true) }
        val target = if (candidate != null && candidate.isFile && candidate.length() > 0L) {
            val candCanon = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
            if (!managedEditedDocxPaths.contains(candCanon) && hasRichDocxParts(candidate)) {
                // Never destructively overwrite an imported rich .docx containing media/images/headers/charts/rels!
                val base = candidate.nameWithoutExtension
                    .removeSuffix("_edited")
                    .ifBlank { title.ifBlank { "SolNext_文档" } }
                resolveUniqueDestFile(docsDir, "${base}_edited.docx").also { out ->
                    managedEditedDocxPaths.add(runCatching { out.canonicalPath }.getOrDefault(out.absolutePath))
                }
            } else {
                candidate
            }
        } else {
            candidate ?: File(docsDir, buildSafeFileName(title.ifBlank { "SolNext_文档" }, "docx"))
        }
        writeDocx(title, bodyText, target)
        val dl = saveToDownloadsCopy(target).getOrDefault("应用内文档库/${target.name}")
        refreshSavedDocs()
        ExportedOfficeFile(target, OfficeDocKind.DOCX, dl)
    }

    fun exportPdf(
        title: String,
        bodyText: String,
        existingFile: File? = null,
        watermark: String = "",
    ): Result<ExportedOfficeFile> = runCatching {
        val target = existingFile?.takeIf { it.parentFile?.canonicalPath == docsDir.canonicalPath && it.name.endsWith(".pdf", true) }
            ?: File(docsDir, buildSafeFileName(title.ifBlank { "SolNext_文档" }, "pdf"))
        writePdf(title, bodyText, target, watermark = watermark)
        val dl = saveToDownloadsCopy(target).getOrDefault("应用内文档库/${target.name}")
        refreshSavedDocs()
        ExportedOfficeFile(target, OfficeDocKind.PDF, dl)
    }

    fun exportXlsx(sheetName: String, grid: List<List<String>>, existingFile: File? = null): Result<ExportedOfficeFile> = runCatching {
        val candidate = existingFile?.takeIf { it.parentFile?.canonicalPath == docsDir.canonicalPath && it.name.endsWith(".xlsx", true) }
        val target: File = if (candidate != null && candidate.isFile && candidate.length() > 0L) {
            val info = inspectXlsxWorkbook(candidate)
                ?: error("无法解析现有工作簿「${candidate.name}」，已中止覆写以保护原文件")
            val isComplexOrMultiSheet = info.hasMultipleSheets || info.hasExtraWorkbookParts || info.primarySheetHasRels
            if (isComplexOrMultiSheet) {
                val candCanon = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
                val alreadyEditedCopy = managedEditedXlsxPaths.contains(candCanon)
                val outFile = if (alreadyEditedCopy) {
                    candidate
                } else {
                    // Never destructively overwrite an imported multi-sheet or rich XLSX workbook!
                    val base = candidate.nameWithoutExtension
                        .removeSuffix("_edited")
                        .ifBlank { sheetName.ifBlank { "SolNext_表格" } }
                    resolveUniqueDestFile(docsDir, "${base}_edited.xlsx")
                }
                val patched = info.primarySheetEntry != null &&
                    patchXlsxPrimarySheet(candidate, outFile, info.primarySheetEntry, grid)
                if (!patched) {
                    // NEVER silently fall back to single-sheet writeXlsx() and destroy Sheet 2..N / drawings / styles!
                    error("无法无损修补工作簿「${candidate.name}」，已中止保存以保护其余工作表、图表与样式")
                }
                managedEditedXlsxPaths.add(runCatching { outFile.canonicalPath }.getOrDefault(outFile.absolutePath))
                outFile
            } else {
                // Even for single-sheet existing workbooks, prefer surgical cell-level XML patching to preserve
                // styles, column widths, merged cells, and cells beyond the 200×50 editor window.
                val patched = info.primarySheetEntry != null &&
                    patchXlsxPrimarySheet(candidate, candidate, info.primarySheetEntry, grid)
                if (!patched) {
                    error("无法无损修补工作表「${candidate.name}」，已中止覆写以防丢失样式或超范围数据")
                }
                candidate
            }
        } else {
            val fresh = candidate ?: File(docsDir, buildSafeFileName(sheetName.ifBlank { "SolNext_表格" }, "xlsx"))
            writeXlsx(sheetName, grid, fresh)
        }
        val dl = saveToDownloadsCopy(target).getOrDefault("应用内文档库/${target.name}")
        refreshSavedDocs()
        ExportedOfficeFile(target, OfficeDocKind.XLSX, dl)
    }

    fun exportCsv(sheetName: String, grid: List<List<String>>, existingFile: File? = null): Result<ExportedOfficeFile> = runCatching {
        val target = existingFile?.takeIf { it.parentFile?.canonicalPath == docsDir.canonicalPath && it.name.endsWith(".csv", true) }
            ?: File(docsDir, buildSafeFileName(sheetName.ifBlank { "SolNext_表格" }, "csv"))
        writeCsv(grid, target, evaluateFormulas = true)
        val dl = saveToDownloadsCopy(target).getOrDefault("应用内文档库/${target.name}")
        refreshSavedDocs()
        ExportedOfficeFile(target, OfficeDocKind.CSV, dl)
    }

    fun exportSpreadsheetPdf(
        sheetName: String,
        grid: List<List<String>>,
        existingFile: File? = null,
        chartType: PdfChartType = PdfChartType.BAR,
        includeChart: Boolean = true,
        watermark: String = "",
    ): Result<ExportedOfficeFile> = runCatching {
        val target = existingFile?.takeIf { it.parentFile?.canonicalPath == docsDir.canonicalPath && it.name.endsWith(".pdf", true) }
            ?: File(docsDir, buildSafeFileName(sheetName.ifBlank { "SolNext_表格报告" }, "pdf"))
        writeSpreadsheetPdf(
            sheetName = sheetName,
            grid = grid,
            outFile = target,
            chartType = chartType,
            includeChart = includeChart,
            watermark = watermark,
        )
        val dl = saveToDownloadsCopy(target).getOrDefault("应用内文档库/${target.name}")
        refreshSavedDocs()
        ExportedOfficeFile(target, OfficeDocKind.PDF, dl)
    }

    fun exportPptx(
        deckTitle: String,
        slides: List<SlideItem>,
        existingFile: File? = null,
        theme: PptThemeStyle = PptThemeStyle.BUSINESS_BLUE,
    ): Result<ExportedOfficeFile> = runCatching {
        val candidate = existingFile?.takeIf { it.parentFile?.canonicalPath == docsDir.canonicalPath && it.name.endsWith(".pptx", true) }
        val target = if (candidate != null && candidate.isFile && candidate.length() > 0L) {
            val candCanon = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
            if (!managedEditedPptxPaths.contains(candCanon) && hasRichPptxParts(candidate)) {
                // Never destructively overwrite an imported rich .pptx containing media/images/charts/notes/rels!
                val base = candidate.nameWithoutExtension
                    .removeSuffix("_edited")
                    .ifBlank { deckTitle.ifBlank { "SolNext_演示" } }
                resolveUniqueDestFile(docsDir, "${base}_edited.pptx").also { out ->
                    managedEditedPptxPaths.add(runCatching { out.canonicalPath }.getOrDefault(out.absolutePath))
                }
            } else {
                candidate
            }
        } else {
            candidate ?: File(docsDir, buildSafeFileName(deckTitle.ifBlank { "SolNext_演示" }, "pptx"))
        }
        writePptx(deckTitle, slides, target, theme = theme)
        val dl = saveToDownloadsCopy(target).getOrDefault("应用内文档库/${target.name}")
        refreshSavedDocs()
        ExportedOfficeFile(target, OfficeDocKind.PPTX, dl)
    }

    /**
     * Imports any supported `.docx`, `.xlsx`, `.pptx`, `.csv`, `.md`, `.txt`, or `.pdf` document from a system `Uri`
     * (strictly validated against allowed extensions & `<= 16 MB`) into `<filesDir>/office_docs/`.
     */
    fun importFromUri(uri: Uri): Result<ImportedDocument> = runCatching {
        val resolver = appContext.contentResolver
        val queriedName = queryDisplayName(uri)
        val mime = resolver.getType(uri).orEmpty()
        val resolvedName = sanitizeIncomingFileName(queriedName, mime)
        val ext = resolvedName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        require(ext in ALLOWED_IMPORT_EXTENSIONS) {
            "不支持导入 `.${ext.ifBlank { "未知" }}` 文件，仅支持 DOCX / XLSX / PPTX / PDF / CSV / MD / TXT 文档"
        }
        val reportedSize = queryDisplaySize(uri)
        if (reportedSize != null && reportedSize > MAX_IMPORT_FILE_BYTES) {
            error("导入文件超过 16MB 限制")
        }
        val destFile = resolveUniqueDestFile(docsDir, resolvedName)

        try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { fos ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_IMPORT_FILE_BYTES) {
                            error("导入文件超过 16MB 限制")
                        }
                        fos.write(buf, 0, n)
                    }
                    fos.flush()
                }
            } ?: error("无法读取所选文件内容")

            val parsed = parseFileToContent(destFile)
            refreshSavedDocs()
            ImportedDocument(
                file = destFile,
                name = destFile.name,
                kind = parsed.kind,
                docTitle = parsed.docTitle,
                docText = parsed.docText,
                sheetGrid = parsed.sheetGrid,
                slides = parsed.slides,
            )
        } catch (t: Throwable) {
            runCatching { if (destFile.exists()) destFile.delete() }
            refreshSavedDocs()
            throw t
        }
    }

    /**
     * Reloads [file] from disk AND detects any in-place or staged edits saved back by WPS Office via
     * `FileProvider` (`${packageName}.updatefiles`), syncing them back cleanly to Sol Next & Downloads!
     */
    fun reloadFileFromDisk(file: File): Result<ReloadedDocument> = runCatching {
        require(file.exists() || File(providerShareDir, file.name).exists()) {
            "本地文档不存在：${file.name}"
        }
        var updatedFromWps = false
        val record = wpsSyncRecords[file.absolutePath]
        val stagedCandidate = record?.stagedFile ?: File(providerShareDir, file.name)
        val samePhysicalFile = stagedCandidate.exists() && file.exists() &&
            stagedCandidate.canonicalPath == file.canonicalPath

        if (samePhysicalFile && record != null) {
            // WPS edited the canonical file inside `filesDir/office_docs/` directly in-place!
            if (file.lastModified() > record.stagedMtimeAtLaunch || file.length() != record.stagedSizeAtLaunch) {
                updatedFromWps = true
                wpsSyncRecords[file.absolutePath] = StagedSyncRecord(
                    canonicalFile = file,
                    stagedFile = file,
                    stagedMtimeAtLaunch = file.lastModified(),
                    stagedSizeAtLaunch = file.length(),
                )
                runCatching { saveToDownloadsCopy(file) }
            }
        } else if (stagedCandidate.exists() && stagedCandidate.length() > 0L && stagedCandidate.canonicalPath != file.canonicalPath) {
            val modifiedSinceLaunch = if (record != null) {
                stagedCandidate.lastModified() > record.stagedMtimeAtLaunch ||
                    stagedCandidate.length() != record.stagedSizeAtLaunch
            } else {
                !file.exists() || stagedCandidate.lastModified() > file.lastModified()
            }
            if (modifiedSinceLaunch) {
                stagedCandidate.copyTo(file, overwrite = true)
                updatedFromWps = true
                wpsSyncRecords[file.absolutePath] = StagedSyncRecord(
                    canonicalFile = file,
                    stagedFile = stagedCandidate,
                    stagedMtimeAtLaunch = stagedCandidate.lastModified(),
                    stagedSizeAtLaunch = stagedCandidate.length(),
                )
                runCatching { saveToDownloadsCopy(file) }
            }
        }
        refreshSavedDocs()
        val parsed = parseFileToContent(file)
        ReloadedDocument(
            file = file,
            kind = parsed.kind,
            updatedFromWps = updatedFromWps,
            docTitle = parsed.docTitle,
            docText = parsed.docText,
            sheetGrid = parsed.sheetGrid,
            slides = parsed.slides,
        )
    }

    private data class ParsedFileContent(
        val kind: OfficeDocKind,
        val docTitle: String = "",
        val docText: String = "",
        val sheetGrid: List<List<String>>? = null,
        val slides: List<SlideItem>? = null,
    )

    private fun parseFileToContent(file: File): ParsedFileContent {
        val kind = OfficeDocKind.fromFileName(file.name)
        val baseTitle = file.nameWithoutExtension
        return when (kind) {
            OfficeDocKind.DOCX -> {
                val text = file.inputStream().use { readDocx(it) }
                ParsedFileContent(kind = kind, docTitle = baseTitle, docText = text)
            }
            OfficeDocKind.XLSX -> {
                val grid = file.inputStream().use { readXlsx(it) }
                ParsedFileContent(kind = kind, docTitle = baseTitle, sheetGrid = grid)
            }
            OfficeDocKind.CSV -> {
                val grid = file.inputStream().use { readCsv(it) }
                ParsedFileContent(kind = kind, docTitle = baseTitle, sheetGrid = grid)
            }
            OfficeDocKind.PPTX -> {
                val slides = file.inputStream().use { readPptx(it) }
                ParsedFileContent(kind = kind, docTitle = baseTitle, slides = slides)
            }
            OfficeDocKind.MARKDOWN, OfficeDocKind.TEXT -> {
                val text = file.readText(Charsets.UTF_8)
                ParsedFileContent(kind = kind, docTitle = baseTitle, docText = text)
            }
            OfficeDocKind.PDF -> {
                ParsedFileContent(kind = kind, docTitle = baseTitle)
            }
        }
    }

    // ============================================================================================
    // 7. AGENT TOOL CALL HANDLER
    // ============================================================================================

    suspend fun handleAgentToolCall(
        op: String,
        title: String = "",
        content: String = "",
        format: String = "",
        openInWps: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val cleanOp = op.trim().lowercase(Locale.ROOT)
        val cleanFmt = format.trim().lowercase(Locale.ROOT)
        when (cleanOp) {
            "wps_status", "status" -> {
                val wps = detectWpsOffice()
                val docs = listSavedDocs()
                if (wps.installed) {
                    "✓ 已检测到 ${wps.labelZh} (${wps.packageName})，已开启双向文档联动；本地文档库共 ${docs.size} 份文件。"
                } else {
                    "使用 Sol 自研文档/表格/演示/PDF 引擎离线创作（也支持调用系统外部文档应用打开）；本地文档库共 ${docs.size} 份文件。"
                }
            }
            "list_docs", "list" -> {
                val docs = listSavedDocs()
                if (docs.isEmpty()) {
                    "本地办公文档库为空。可调用 create_doc / create_sheet / create_ppt / create_pdf 生成标准 OOXML 或 PDF 文档。"
                } else {
                    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                    buildString {
                        appendLine("本地办公文档库（共 ${docs.size} 份）：")
                        docs.take(20).forEach { doc ->
                            appendLine("• [${doc.kind.labelZh}] ${doc.name} (${formatFileSize(doc.sizeBytes)} · ${fmt.format(Date(doc.lastModified))})")
                        }
                    }.trim()
                }
            }
            "open_wps", "open" -> {
                val docs = listSavedDocs()
                val query = title.trim()
                val target = if (query.isBlank()) {
                    docs.firstOrNull()?.file
                } else {
                    docs.firstOrNull { it.name.contains(query, ignoreCase = true) }?.file
                } ?: return@withContext "未找到可打开的本地办公文档${if (query.isNotBlank()) "（关键词：$query）" else ""}。"
                openFileInWps(target, readOnly = false).fold(
                    onSuccess = { it },
                    onFailure = { "打开文档失败：${it.message}" },
                )
            }
            "create_pdf", "pdf" -> {
                val docTitle = title.trim().ifBlank { "SolNext_文档" }
                val res = exportPdf(docTitle, content)
                formatToolExportResult(res, openInWps)
            }
            "create_doc", "docx", "doc", "writer" -> {
                val docTitle = title.trim().ifBlank { "SolNext_文档" }
                when (cleanFmt) {
                    "pdf" -> formatToolExportResult(exportPdf(docTitle, content), openInWps)
                    "md", "markdown", "txt" -> {
                        val ext = if (cleanFmt == "txt") "txt" else "md"
                        val file = File(docsDir, buildSafeFileName(docTitle, ext))
                        file.writeText("# $docTitle\n\n$content", Charsets.UTF_8)
                        val dl = saveToDownloadsCopy(file).getOrDefault("应用内文档库/${file.name}")
                        refreshSavedDocs()
                        val wpsMsg = if (openInWps) "\n" + openFileInWps(file).getOrElse { "拉起外部文档应用失败：${it.message}" } else ""
                        "✓ 已生成 ${ext.uppercase(Locale.ROOT)} 文档「${file.name}」（$dl）$wpsMsg"
                    }
                    else -> formatToolExportResult(exportDocx(docTitle, content), openInWps)
                }
            }
            "create_sheet", "xlsx", "sheet", "csv", "spreadsheet" -> {
                val sheetTitle = title.trim().ifBlank { "SolNext_数据表" }
                val grid = parseFlexibleTableContent(content)
                val res = when {
                    cleanFmt == "csv" || cleanOp == "csv" -> exportCsv(sheetTitle, grid)
                    cleanFmt == "pdf" -> exportSpreadsheetPdf(sheetTitle, grid)
                    else -> exportXlsx(sheetTitle, grid)
                }
                formatToolExportResult(res, openInWps)
            }
            "create_ppt", "pptx", "ppt", "slides", "presentation" -> {
                val deckTitle = title.trim().ifBlank { "SolNext_演示文稿" }
                val slides = parseFlexibleSlidesContent(deckTitle, content)
                val res = exportPptx(deckTitle, slides)
                formatToolExportResult(res, openInWps)
            }
            else -> {
                when (cleanFmt) {
                    "xlsx" -> formatToolExportResult(exportXlsx(title.ifBlank { "SolNext_数据表" }, parseFlexibleTableContent(content)), openInWps)
                    "csv" -> formatToolExportResult(exportCsv(title.ifBlank { "SolNext_数据表" }, parseFlexibleTableContent(content)), openInWps)
                    "pptx" -> formatToolExportResult(exportPptx(title.ifBlank { "SolNext_演示文稿" }, parseFlexibleSlidesContent(title, content)), openInWps)
                    "pdf" -> formatToolExportResult(exportPdf(title.ifBlank { "SolNext_文档" }, content), openInWps)
                    "docx" -> formatToolExportResult(exportDocx(title.ifBlank { "SolNext_文档" }, content), openInWps)
                    else -> "不支持的办公操作 op=$op。支持：create_doc / create_sheet / create_ppt / create_pdf / open_wps / wps_status / list_docs。"
                }
            }
        }
    }

    private fun formatToolExportResult(result: Result<ExportedOfficeFile>, openInWps: Boolean): String {
        return result.fold(
            onSuccess = { exported ->
                val base = "✓ 已生成标准 ${exported.kind.ext.uppercase(Locale.ROOT)} 文档「${exported.file.name}」（${formatFileSize(exported.file.length())} · 已保存至 ${exported.downloadsPath}）"
                if (openInWps) {
                    val wpsRes = openFileInWps(exported.file, readOnly = false)
                    "$base\n${wpsRes.getOrElse { "拉起外部文档应用失败：${it.message}" }}"
                } else {
                    base
                }
            },
            onFailure = { "生成文档失败：${it.message}" },
        )
    }

    private fun parseFlexibleTableContent(content: String): List<List<String>> {
        val raw = content.trim()
        if (raw.isEmpty()) {
            return listOf(
                listOf("项目", "数值A", "数值B", "合计"),
                listOf("示例项1", "100", "200", "=B2+C2"),
                listOf("示例项2", "150", "250", "=B3+C3"),
                listOf("总计", "=SUM(B2:B3)", "=SUM(C2:C3)", "=SUM(D2:D3)"),
            )
        }
        val lines = raw.replace("\r\n", "\n").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        // Markdown pipe table detection
        val isMarkdownTable = lines.count { it.contains('|') } >= 2
        val parsedRows = if (isMarkdownTable) {
            lines.filterNot { line ->
                val stripped = line.replace("|", "").replace("-", "").replace(":", "").trim()
                stripped.isEmpty()
            }.map { line ->
                line.trim('|').split('|').map { it.trim() }
            }
        } else if (lines.first().contains('\t')) {
            lines.map { it.split('\t').map { cell -> cell.trim() } }
        } else {
            readCsv(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))
        }
        val maxCols = (parsedRows.maxOfOrNull { it.size } ?: 1).coerceIn(1, MAX_IMPORT_COLS)
        return parsedRows.take(MAX_IMPORT_ROWS).map { row ->
            List(maxCols) { idx -> row.getOrElse(idx) { "" } }
        }
    }

    private fun parseFlexibleSlidesContent(deckTitle: String, content: String): List<SlideItem> {
        val raw = content.trim()
        if (raw.isEmpty()) {
            return listOf(
                SlideItem(
                    title = deckTitle.ifBlank { "项目概览" },
                    bullets = listOf("核心目标与背景", "关键里程碑与成果", "下一步行动计划"),
                ),
            )
        }
        val normalized = raw.replace("\r\n", "\n")
        val blocks = if (normalized.contains("\n---")) {
            normalized.split(Regex("""\n-{3,}\s*\n?""")).map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            val acc = mutableListOf<StringBuilder>()
            for (line in normalized.split('\n')) {
                val t = line.trim()
                if ((t.startsWith("# ") || t.startsWith("## ")) && acc.isNotEmpty()) {
                    acc.add(StringBuilder(t))
                } else {
                    if (acc.isEmpty()) acc.add(StringBuilder())
                    if (acc.last().isNotEmpty()) acc.last().append('\n')
                    acc.last().append(line)
                }
            }
            acc.map { it.toString().trim() }.filter { it.isNotEmpty() }
        }
        return blocks.mapIndexed { idx, block ->
            val lines = block.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            val slideTitle = lines.firstOrNull()
                ?.removePrefix("### ")
                ?.removePrefix("## ")
                ?.removePrefix("# ")
                ?.trim()
                .orEmpty()
                .ifBlank { "第 ${idx + 1} 页" }
            val bullets = lines.drop(1).map { line ->
                line.removePrefix("- ").removePrefix("* ").removePrefix("• ").trim()
            }.filter { it.isNotEmpty() }
            SlideItem(title = slideTitle, bullets = bullets)
        }
    }

    // ============================================================================================
    // 8. SHARED XML / ZIP / FILE HELPERS
    // ============================================================================================

    private fun putZipText(zos: ZipOutputStream, entryName: String, xmlText: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(xmlText.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    /**
     * Drains an unread/skipped [ZipInputStream] entry strictly within [remainingBudget] bytes.
     * Throws [java.io.IOException] immediately WITHOUT calling `zis.closeEntry()` on overflow so
     * skipped zip-bomb entries can never trigger unbounded decompression.
     */
    private fun drainEntryBounded(
        zis: ZipInputStream,
        buf: ByteArray,
        remainingBudget: Long,
    ): Long {
        var drained = 0L
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            drained += n
            if (drained > remainingBudget || drained > MAX_ZIP_ENTRY_BYTES) {
                throw java.io.IOException("ZIP archive exceeds safe uncompressed size limit")
            }
        }
        return drained
    }

    private fun readZipEntriesBounded(
        inputStream: InputStream,
        predicate: (String) -> Boolean,
    ): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        var entryCount = 0
        ZipInputStream(inputStream).use { zis ->
            val buf = ByteArray(8192)
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw java.io.IOException("ZIP archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                }
                val name = entry.name.replace('\\', '/').trimStart('/')
                if (!entry.isDirectory && predicate(name)) {
                    if (entry.size > MAX_ZIP_ENTRY_BYTES) {
                        throw java.io.IOException("ZIP entry exceeds safe uncompressed size limit")
                    }
                    val out = ByteArrayOutputStream()
                    var entryBytes = 0L
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        entryBytes += n
                        totalBytes += n
                        if (entryBytes > MAX_ZIP_ENTRY_BYTES || totalBytes > MAX_ZIP_TOTAL_BYTES) {
                            // Abort outer loop immediately WITHOUT calling zis.closeEntry(), which would
                            // otherwise inflate and drain the remainder of a zip-bomb entry.
                            throw java.io.IOException("ZIP archive exceeds safe uncompressed size limit")
                        }
                        out.write(buf, 0, n)
                    }
                    result[name] = out.toByteArray()
                } else {
                    if (entry.size > MAX_ZIP_ENTRY_BYTES ||
                        (entry.size > 0L && totalBytes + entry.size > MAX_ZIP_TOTAL_BYTES)
                    ) {
                        throw java.io.IOException("ZIP archive exceeds safe uncompressed size limit")
                    }
                    totalBytes += drainEntryBounded(zis, buf, MAX_ZIP_TOTAL_BYTES - totalBytes)
                }
                zis.closeEntry()
            }
        }
        return result
    }

    private fun localTag(name: String?): String = name?.substringAfter(':').orEmpty()

    private fun attrByLocalName(parser: XmlPullParser, localName: String): String? {
        for (i in 0 until parser.attributeCount) {
            val attrName = parser.getAttributeName(i)
            if (attrName == localName || attrName.substringAfter(':') == localName) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun extractTrailingIndex(path: String): Int =
        Regex("""(\d+)\.xml$""", RegexOption.IGNORE_CASE).find(path)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private fun xmlEscape(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    val code = ch.code
                    // Strip XML 1.0 illegal control characters
                    if (code == 0x09 || code == 0x0A || code == 0x0D || code >= 0x20) {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun formatNumber(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "#NUM!"
        val clean = if (abs(value) < 1e-12) 0.0 else value
        val rounded = round(clean)
        if (abs(clean - rounded) < 1e-9 && abs(clean) < 1e15) {
            return rounded.toLong().toString()
        }
        return String.format(Locale.US, "%.4f", clean).trimEnd('0').trimEnd('.')
    }

    private fun buildSafeFileName(baseTitle: String, ext: String): String {
        val slug = baseTitle
            .trim()
            .replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), "_")
            .replace(Regex("""\s+"""), "_")
            .trim('_')
            .take(36)
            .ifBlank { "SolNext_Office" }
        val stamp = SimpleDateFormat("MMdd_HHmm", Locale.getDefault()).format(Date())
        return "${slug}_${stamp}.${ext.lowercase(Locale.ROOT)}"
    }

    private fun queryDisplaySize(uri: Uri): Long? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx)
                }
            }
        }
        return null
    }

    private fun queryDisplayName(uri: Uri): String? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun sanitizeIncomingFileName(rawName: String?, mimeType: String): String {
        val cleaned = rawName
            ?.trim()
            ?.replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), "_")
            ?.take(64)
            .orEmpty()
        if (cleaned.contains('.') && cleaned.substringAfterLast('.').length in 1..6) {
            return cleaned
        }
        val ext = when (mimeType.lowercase(Locale.ROOT)) {
            MIME_DOCX -> "docx"
            MIME_XLSX -> "xlsx"
            MIME_PPTX -> "pptx"
            MIME_PDF -> "pdf"
            MIME_CSV, "text/comma-separated-values" -> "csv"
            MIME_MD -> "md"
            else -> "txt"
        }
        val base = cleaned.ifBlank { "导入文档_${System.currentTimeMillis() % 100_000}" }
        return "$base.$ext"
    }

    private fun resolveUniqueDestFile(dir: File, name: String): File {
        val candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension
        var idx = 1
        while (idx < 1000) {
            val next = File(dir, if (ext.isNotEmpty()) "${base}_$idx.$ext" else "${base}_$idx")
            if (!next.exists()) return next
            idx++
        }
        return File(dir, "${base}_${System.currentTimeMillis()}.$ext")
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    companion object {
        const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        const val MIME_PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        const val MIME_PDF = "application/pdf"
        const val MIME_CSV = "text/csv"
        const val MIME_MD = "text/markdown"
        const val MIME_TXT = "text/plain"
        const val SUPPORTED_FORMULA_COUNT = 48

        private const val MAX_FORMULA_DEPTH = 64
        private const val MAX_EXPR_DEPTH = 32
        private const val MAX_RANGE_SPAN = 200
        private const val MAX_IMPORT_ROWS = 200
        private const val MAX_IMPORT_COLS = 50
        private const val MAX_CSV_ROWS = 5_000
        private const val MAX_CSV_BYTES = 8L * 1024L * 1024L
        private const val MAX_CSV_CELL_CHARS = 32_768
        private const val CSV_CHARSET_PROBE_BYTES = 64 * 1024
        private const val MAX_ZIP_ENTRY_BYTES = 12L * 1024L * 1024L
        private const val MAX_ZIP_TOTAL_BYTES = 32L * 1024L * 1024L
        private const val MAX_ZIP_ENTRIES = 2_000
        private const val MAX_IMPORT_FILE_BYTES = 16L * 1024L * 1024L

        private val ALLOWED_IMPORT_EXTENSIONS = setOf("docx", "xlsx", "pptx", "pdf", "csv", "md", "markdown", "txt")

        private val CELL_REF_REGEX = Regex("""^([A-Z]{1,3})(\d{1,5})$""")
        private val RANGE_REF_REGEX = Regex("""^(\$?[A-Za-z]{1,3}\$?\d{1,5}):(\$?[A-Za-z]{1,3}\$?\d{1,5})$""")
        private val DATE_YMD_REGEX = Regex("""^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})$""")
        private val DATE_CN_REGEX = Regex("""^(\d{4})年(\d{1,2})月(\d{1,2})日?$""")
        private val STRICT_NUMBER_REGEX = Regex("""^-?\d+(\.\d+)?$""")
        private val NUMBERED_LIST_REGEX = Regex("""^\d+[.)、]\s+.+""")
        private val MULTI_SPACE_REGEX = Regex(""" {2,}""")
        private val PPTX_SLIDE_ENTRY_REGEX = Regex("""^ppt/slides/slide\d+\.xml$""", RegexOption.IGNORE_CASE)
        private val PPTX_SLIDE_RELS_ENTRY_REGEX = Regex("""^ppt/slides/_rels/slide\d+\.xml\.rels$""", RegexOption.IGNORE_CASE)
        private val XLSX_WORKSHEET_ENTRY_REGEX = Regex("""^xl/worksheets/sheet\d+\.xml$""", RegexOption.IGNORE_CASE)
        private val XLSX_SHEETDATA_OPEN_REGEX = Regex("""<([a-zA-Z0-9_]+:)?sheetData(?:\s|/|>)""")
        private val XLSX_ROW_SPANS_ATTR_REGEX = Regex("""\s+spans\s*=\s*["'][^"']*["']""")
        private val XLSX_DIMENSION_TAG_REGEX = Regex("""<(?:[a-zA-Z0-9_]+:)?dimension\b[^>]*\bref\s*=\s*["']([^"']+)["']""")
        private val OOXML_REL_TARGET_REGEX = Regex("""\bTarget\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val XLSX_CALC_CHAIN_OVERRIDE_REGEX = Regex(
            """<(?:[a-zA-Z0-9_]+:)?Override\b[^>]*calcChain\.xml[^>]*(?:/\s*>|>[\s\S]*?</(?:[a-zA-Z0-9_]+:)?Override\s*>)""",
            RegexOption.IGNORE_CASE,
        )
        private val XLSX_CALC_CHAIN_REL_REGEX = Regex(
            """<(?:[a-zA-Z0-9_]+:)?Relationship\b[^>]*calcChain\.xml[^>]*(?:/\s*>|>[\s\S]*?</(?:[a-zA-Z0-9_]+:)?Relationship\s*>)""",
            RegexOption.IGNORE_CASE,
        )
        private val XLSX_CALC_CHAIN_TAG_REGEX = Regex(
            """<(?:[a-zA-Z0-9_]+:)?calcChain\b[^>]*(?:/\s*>|>[\s\S]*?</(?:[a-zA-Z0-9_]+:)?calcChain\s*>)""",
            RegexOption.IGNORE_CASE,
        )
        private val XLSX_FORMULA_TAG_REGEX = Regex("""<(?:[a-zA-Z0-9_]+:)?f(?:\s|>|/)""")
        private val XLSX_CELL_VALUE_TAG_REGEX = Regex(
            """<(?:[a-zA-Z0-9_]+:)?v(?:\s[^>]*)?(?:/\s*>|>[\s\S]*?</(?:[a-zA-Z0-9_]+:)?v\s*>)""",
        )
        private val XLSX_CALC_PR_OPEN_REGEX = Regex("""<(?:[a-zA-Z0-9_]+:)?calcPr\b[^>]*/?>""", RegexOption.IGNORE_CASE)
        private val XLSX_FULL_CALC_ATTR_REGEX = Regex("""\bfullCalcOnLoad\s*=\s*["'][^"']*["']""", RegexOption.IGNORE_CASE)
        private val XLSX_WORKBOOK_CLOSE_REGEX = Regex("""</([a-zA-Z0-9_]+:)?workbook\s*>""", RegexOption.IGNORE_CASE)
        private val SOL_MINIMAL_XLSX_ENTRIES = setOf(
            "[content_types].xml",
            "_rels/.rels",
            "xl/workbook.xml",
            "xl/_rels/workbook.xml.rels",
            "xl/styles.xml",
            "xl/worksheets/sheet1.xml",
        )
        private val SOL_MINIMAL_DOCX_ENTRIES = setOf(
            "[content_types].xml",
            "_rels/.rels",
            "word/_rels/document.xml.rels",
            "word/styles.xml",
            "word/document.xml",
        )
        private val SOL_MINIMAL_PPTX_ENTRIES = setOf(
            "[content_types].xml",
            "_rels/.rels",
            "ppt/presentation.xml",
            "ppt/_rels/presentation.xml.rels",
            "ppt/theme/theme1.xml",
            "ppt/slideMasters/slideMaster1.xml",
            "ppt/slideMasters/_rels/slideMaster1.xml.rels",
            "ppt/slideLayouts/slideLayout1.xml",
            "ppt/slideLayouts/_rels/slideLayout1.xml.rels",
        ).map { it.lowercase(Locale.ROOT) }.toSet()
        private val SOL_NOTES_COMMENT_REGEX = Regex("""<!--\s*sol-notes:(.*?)\s*-->""", RegexOption.DOT_MATCHES_ALL)

        @Volatile
        private var sharedInstance: SolOpenOfficeEngine? = null

        private fun registerInstanceIfUnset(engine: SolOpenOfficeEngine) {
            if (sharedInstance == null) {
                synchronized(this) {
                    if (sharedInstance == null) sharedInstance = engine
                }
            }
        }

        fun get(context: Context): SolOpenOfficeEngine {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: SolOpenOfficeEngine(context.applicationContext).also { sharedInstance = it }
            }
        }
    }
}
