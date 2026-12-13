/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Self-Developed Office Suite UI)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.office

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

private val DEFAULT_DOC_TITLE = "项目周报与行动计划"
private val DEFAULT_DOC_BODY = """
# 本周核心进展
- 完成 Sol 办公套件原生引擎升级，支持标准 DOCX、XLSX、PPTX 与多页矢量 PDF
- 表格引擎升级为 DAG 拓扑依赖计算内核，支持 46+ 生产函数与三类矢量图表

| 模块 | 核心能力 | 当前状态 |
| --- | --- | --- |
| 文档与 PDF | 纸感沉浸排版、原生表格、代码块与可选水印 | 已就绪 |
| 拓扑表格 | DAG 拓扑增量计算、#CIRC! 环检测与多图表可视化 | 已就绪 |
| 演示文稿 | 5 套 16:9 视觉主题与实时画布预览 | 已就绪 |

> 提示：支持标题、表格、引用与代码块语法，导出后可随时同步回流至文档工坊继续精修。
""".trimIndent()

private fun blankSpreadsheetGrid(rows: Int = 4, cols: Int = 4): List<List<String>> =
    List(rows.coerceAtLeast(1)) { List(cols.coerceAtLeast(1)) { "" } }

private fun blankSlides(): List<SlideItem> = listOf(
    SlideItem(title = "", bullets = emptyList(), notes = ""),
)

private fun defaultSpreadsheetGrid(): List<List<String>> = listOf(
    listOf("项目", "1月预算", "2月预算", "双月合计"),
    listOf("算力与API", "1200", "1450", "=B2+C2"),
    listOf("云存储备份", "360", "420", "=B3+C3"),
    listOf("设计素材", "580", "500", "=B4+C4"),
    listOf("测试设备", "900", "750", "=B5+C5"),
    listOf("总计", "=SUM(B2:B5)", "=SUM(C2:C5)", "=SUM(D2:D5)"),
)

private fun defaultSlides(): List<SlideItem> = listOf(
    SlideItem(
        title = "Sol 办公套件",
        bullets = listOf(
            "纯自研零体积原生引擎，离线构建标准 OOXML 与矢量 PDF",
            "DAG 拓扑公式内核支持 46+ 函数与柱状、折线、饼图实时可视化",
            "5 套 16:9 宽屏视觉主题，支持通用办公格式双向编辑回流",
        ),
        notes = "介绍自研原生架构与离线创作优势。",
    ),
    SlideItem(
        title = "核心能力一览",
        bullets = listOf(
            "文档：纸感沉浸写作、表格与代码块排版、可选斜向水印 PDF",
            "表格：Kahn 拓扑排序与增量重算，自动隔离循环引用 #CIRC!",
            "演示：所见即所得 16:9 画布预览与标准 PPTX 导出",
        ),
        notes = "演示各模块关键特性与真实文件互通。",
    ),
    SlideItem(
        title = "下一步与 AI 协同",
        bullets = listOf(
            "结合 Sol AI 润色文档内容、洞察数据规律与提炼汇报大纲",
            "自动双写应用内文档库与手机「下载/SolNext」目录",
            "隐私本地存储，随时离线高效创作",
        ),
        notes = "引导现场体验导入文档与 AI 协同。",
    ),
)

private enum class SheetChartType(val labelZh: String) {
    BAR("柱状图"),
    LINE("折线图"),
    PIE("饼图"),
}

private enum class OfficeIconKind {
    IMPORT,
    CHART,
    PLUS,
    CLOSE,
    BACK,
}

private data class FeedbackToast(
    val ok: Boolean,
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
)

private data class OfficeDraftSnapshot(
    val docTitle: String,
    val docBody: String,
    val pdfWatermarkEnabled: Boolean,
    val pdfWatermarkText: String,
    val sheetName: String,
    val sheetGrid: List<List<String>>,
    val deckTitle: String,
    val slides: List<SlideItem>,
    val pptTheme: PptThemeStyle,
)

private object SolOfficeDraftStore {
    private const val PREF_NAME = "sol_office_drafts"
    private const val KEY_HAS_DRAFT = "has_draft_v1"
    private const val KEY_DOC_TITLE = "doc_title"
    private const val KEY_DOC_BODY = "doc_body"
    private const val KEY_PDF_WM_ENABLED = "pdf_wm_enabled"
    private const val KEY_PDF_WM_TEXT = "pdf_wm_text"
    private const val KEY_SHEET_NAME = "sheet_name"
    private const val KEY_SHEET_GRID = "sheet_grid_json"
    private const val KEY_DECK_TITLE = "deck_title"
    private const val KEY_SLIDES = "slides_json"
    private const val KEY_PPT_THEME = "ppt_theme"

    fun load(context: Context): OfficeDraftSnapshot {
        val defaults = OfficeDraftSnapshot(
            docTitle = DEFAULT_DOC_TITLE,
            docBody = DEFAULT_DOC_BODY,
            pdfWatermarkEnabled = false,
            pdfWatermarkText = "Sol Next 内部机密",
            sheetName = "月度预算表",
            sheetGrid = defaultSpreadsheetGrid(),
            deckTitle = "Sol Next 项目汇报",
            slides = defaultSlides(),
            pptTheme = PptThemeStyle.BUSINESS_BLUE,
        )
        return runCatching {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_HAS_DRAFT, false)) return defaults
            val grid = decodeGrid(prefs.getString(KEY_SHEET_GRID, null)).takeIf { it.isNotEmpty() }
                ?: defaults.sheetGrid
            val slides = decodeSlides(prefs.getString(KEY_SLIDES, null)).takeIf { it.isNotEmpty() }
                ?: defaults.slides
            val themeName = prefs.getString(KEY_PPT_THEME, null).orEmpty()
            val theme = PptThemeStyle.entries.firstOrNull {
                it.name == themeName || it.id == themeName
            } ?: defaults.pptTheme
            OfficeDraftSnapshot(
                docTitle = prefs.getString(KEY_DOC_TITLE, defaults.docTitle) ?: defaults.docTitle,
                docBody = prefs.getString(KEY_DOC_BODY, defaults.docBody) ?: defaults.docBody,
                pdfWatermarkEnabled = prefs.getBoolean(KEY_PDF_WM_ENABLED, defaults.pdfWatermarkEnabled),
                pdfWatermarkText = prefs.getString(KEY_PDF_WM_TEXT, defaults.pdfWatermarkText) ?: defaults.pdfWatermarkText,
                sheetName = prefs.getString(KEY_SHEET_NAME, defaults.sheetName) ?: defaults.sheetName,
                sheetGrid = grid,
                deckTitle = prefs.getString(KEY_DECK_TITLE, defaults.deckTitle) ?: defaults.deckTitle,
                slides = slides,
                pptTheme = theme,
            )
        }.getOrDefault(defaults)
    }

    fun save(context: Context, draft: OfficeDraftSnapshot) {
        runCatching {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean(KEY_HAS_DRAFT, true)
                .putString(KEY_DOC_TITLE, draft.docTitle)
                .putString(KEY_DOC_BODY, draft.docBody)
                .putBoolean(KEY_PDF_WM_ENABLED, draft.pdfWatermarkEnabled)
                .putString(KEY_PDF_WM_TEXT, draft.pdfWatermarkText)
                .putString(KEY_SHEET_NAME, draft.sheetName)
                .putString(KEY_SHEET_GRID, encodeGrid(draft.sheetGrid))
                .putString(KEY_DECK_TITLE, draft.deckTitle)
                .putString(KEY_SLIDES, encodeSlides(draft.slides))
                .putString(KEY_PPT_THEME, draft.pptTheme.name)
                .apply()
        }
    }

    fun clear(context: Context) {
        runCatching {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }

    private fun encodeGrid(grid: List<List<String>>): String {
        val outer = JSONArray()
        grid.forEach { row ->
            val inner = JSONArray()
            row.forEach { cell -> inner.put(cell) }
            outer.put(inner)
        }
        return outer.toString()
    }

    private fun decodeGrid(raw: String?): List<List<String>> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val outer = JSONArray(raw)
            List(outer.length()) { r ->
                val inner = outer.optJSONArray(r) ?: JSONArray()
                List(inner.length()) { c -> inner.optString(c, "") }
            }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    private fun encodeSlides(slides: List<SlideItem>): String {
        val arr = JSONArray()
        slides.forEach { s ->
            val obj = JSONObject()
            obj.put("title", s.title)
            obj.put("notes", s.notes)
            val bullets = JSONArray()
            s.bullets.forEach { bullets.put(it) }
            obj.put("bullets", bullets)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeSlides(raw: String?): List<SlideItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.optJSONObject(i) ?: JSONObject()
                val bulletsArr = obj.optJSONArray("bullets") ?: JSONArray()
                val bullets = List(bulletsArr.length()) { j -> bulletsArr.optString(j, "") }
                SlideItem(
                    title = obj.optString("title", ""),
                    bullets = bullets,
                    notes = obj.optString("notes", ""),
                )
            }
        }.getOrDefault(emptyList())
    }
}

// Dedicated single-thread IO dispatcher serializing all PdfRenderer open/render/close off the Main thread.
private val pdfRendererDispatcher = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "sol-pdf-renderer").apply { isDaemon = true }
}.asCoroutineDispatcher()

private class SafePdfViewerHandle private constructor(
    private var pfd: ParcelFileDescriptor?,
    private var renderer: PdfRenderer?,
    val pageCount: Int,
    val openError: String?,
) {
    private val lock = Any()
    private var closed = false

    suspend fun renderPage(pageIndex: Int, targetWidthPx: Int = 1080): Bitmap? = withContext(pdfRendererDispatcher) {
        synchronized(lock) {
            if (closed) return@synchronized null
            val r = renderer ?: return@synchronized null
            if (pageIndex !in 0 until r.pageCount) return@synchronized null
            runCatching {
                val page = r.openPage(pageIndex)
                try {
                    val srcW = page.width.coerceAtLeast(1)
                    val srcH = page.height.coerceAtLeast(1)
                    val outW = targetWidthPx.coerceIn(360, 1440)
                    val outH = ((srcH.toFloat() / srcW.toFloat()) * outW).toInt().coerceIn(360, 2200)
                    val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    AndroidCanvas(bmp).drawColor(AndroidColor.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                } finally {
                    runCatching { page.close() }
                }
            }.getOrNull()
        }
    }

    suspend fun close() = withContext(NonCancellable + pdfRendererDispatcher) {
        closeOnWorkerThread()
    }

    fun closeOnWorkerThread() = synchronized(lock) {
        if (closed) return
        closed = true
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        renderer = null
        pfd = null
    }

    companion object {
        suspend fun open(file: File): SafePdfViewerHandle = withContext(pdfRendererDispatcher) {
            openOnWorkerThread(file)
        }

        fun openOnWorkerThread(file: File): SafePdfViewerHandle {
            var openedPfd: ParcelFileDescriptor? = null
            var openedRenderer: PdfRenderer? = null
            var err: String? = null
            try {
                openedPfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                openedRenderer = PdfRenderer(openedPfd)
            } catch (t: Throwable) {
                err = t.message ?: "无法打开 PDF 文件"
                runCatching { openedRenderer?.close() }
                runCatching { openedPfd?.close() }
                openedRenderer = null
                openedPfd = null
            }
            return SafePdfViewerHandle(
                pfd = openedPfd,
                renderer = openedRenderer,
                pageCount = openedRenderer?.pageCount ?: 0,
                openError = err,
            )
        }
    }
}

private fun formatCompactAxisNumber(v: Double): String {
    val av = abs(v)
    return when {
        av >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", v / 1_000_000.0)
        av >= 10_000.0 -> String.format(Locale.US, "%.1f万", v / 10_000.0)
        av >= 1_000.0 -> String.format(Locale.US, "%.1fk", v / 1_000.0)
        abs(v - round(v)) < 1e-6 -> String.format(Locale.US, "%.0f", v)
        else -> String.format(Locale.US, "%.1f", v)
    }
}

/**
 * Computes an adjacent non-self formula range `(rangeStr, singleCellRef)` for quick formula presets
 * so selecting B2 (default cell) NEVER produces a circular self-reference like `=SUM(B2:B2)` -> `#CIRC!`.
 */
private fun computeNonSelfFormulaRange(
    grid: List<List<String>>,
    selectedRow: Int,
    selectedCol: Int,
    engine: SolOpenOfficeEngine,
): Pair<String, String> {
    val rows = grid.size.coerceAtLeast(2)
    val cols = (grid.firstOrNull()?.size ?: 2).coerceAtLeast(2)
    val curRow1 = selectedRow + 1
    val colLetter = engine.colIndexToLetters(selectedCol)

    // 1. Prefer rows strictly ABOVE the selected cell in the same column (rows 2 .. curRow1 - 1)
    if (selectedRow >= 2) {
        val endRow1 = curRow1 - 1
        return "${colLetter}2:${colLetter}$endRow1" to "${colLetter}2"
    }
    // 2. If on row 1 or row 2, prefer rows strictly BELOW the selected cell in the same column
    if (curRow1 < rows) {
        val startRow1 = curRow1 + 1
        val endRow1 = rows.coerceAtLeast(startRow1)
        return "${colLetter}$startRow1:${colLetter}$endRow1" to "${colLetter}$startRow1"
    }
    // 3. Fallback to an adjacent column (never containing selectedCol)
    val adjCol = if (selectedCol > 1) selectedCol - 1 else (selectedCol + 1).coerceAtMost(cols - 1)
    val adjLetter = engine.colIndexToLetters(adjCol)
    val endRow1 = rows.coerceAtLeast(2)
    return "${adjLetter}2:${adjLetter}$endRow1" to "${adjLetter}2"
}

/**
 * Extracts actual text / visual content from the active PDF page via `PdfRenderer` + on-device ML Kit OCR
 * (falling back to Omni-Bridge visual distillation when the page is mainly charts/diagrams).
 */
private suspend fun extractPdfPageTextOrVisualSummary(
    app: SolNextApp,
    pdfFile: File,
    pageIndex: Int,
): String {
    val handle = SafePdfViewerHandle.open(pdfFile)
    val pageBmp = try {
        handle.renderPage(pageIndex, targetWidthPx = 1280)
    } finally {
        handle.close()
    }
    if (pageBmp == null) return ""
    return try {
        val ocrBoxes = runCatching {
            ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(pageBmp, maxSide = 1280).first
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyList())
        val ocrText = ocrBoxes
            .sortedWith(compareBy<ai.sol.next.vision.OcrBox>({ it.yNorm / 25 }, { it.xNorm }))
            .map { it.text.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
            .take(3_200)
        if (ocrText.length >= 20) {
            ocrText
        } else {
            val jpegB64 = java.io.ByteArrayOutputStream(64 * 1024).use { bos ->
                pageBmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
                android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
            }
            val distilled = runCatching {
                app.omniBridge.distillImageForTextModel(
                    imageBase64 = jpegB64,
                    mime = "image/jpeg",
                    userQuestion = "总结 PDF 文档《${pdfFile.name}》第 ${pageIndex + 1} 页内容",
                )
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault("")
            distilled.ifBlank { ocrText }.take(3_200)
        }
    } finally {
        if (!pageBmp.isRecycled) runCatching { pageBmp.recycle() }
    }
}

/**
 * **Sol Next v9.5.0 — Flagship Self-Developed Native Office Suite Sheet**
 *
 * Calm, spacious Apple Pages / Numbers / Keynote / Craft visual design:
 * - Clean Header (`Sol 办公套件` + minimalist `导入` & `WPS` actions)
 * - Soft 3-Tab Segmented Switcher (`文档` / `表格` / `演示`)
 * - Tab 0 (`文档`): Paper-like writing surface, 5-action formatting bar, animated watermark field, sticky actions
 * - Tab 1 (`表格`): DAG topological formula engine (46+ functions), 44dp spacious grid with `#CIRC!` warning tint,
 *   contextual formula presets when editing formulas, and toggleable 3-type Vector Chart Drawer (柱状图/折线图/饼图)
 * - Tab 2 (`演示`): Front-and-center 16:9 live slide canvas, thumbnail strip (`+ 新建页`), 5-dot visual theme swatches
 * - Integrated full-focus PDF preview & recent library overlay when opening PDFs or passing `initialTab = 3`
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolOpenOfficeSheet(
    app: SolNextApp,
    isDark: Boolean,
    initialTab: Int = 0,
    onDismiss: () -> Unit,
    onAskSolAi: (String) -> Unit = {},
) {
    val palette = rememberOrbitPalette(isDark)
    val hairline = remember(palette, isDark) {
        palette.ink.copy(alpha = if (isDark) 0.11f else 0.08f)
    }
    val engine = remember(app) { SolOpenOfficeEngine.get(app) }
    val savedDocs by engine.savedDocs.collectAsState()
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var showLibraryOverlay by remember { mutableStateOf(initialTab >= 3) }
    var wpsStatus by remember { mutableStateOf(engine.detectWpsOffice()) }
    var feedbackToast by remember { mutableStateOf<FeedbackToast?>(null) }
    var busyAction by remember { mutableStateOf(false) }

    val initialDraft = remember(app) { SolOfficeDraftStore.load(app) }

    // Tab 0: Writer (.docx / .pdf) state
    var docTitle by remember { mutableStateOf(initialDraft.docTitle) }
    var docBody by remember { mutableStateOf(initialDraft.docBody) }
    var activeDocFile by remember { mutableStateOf<File?>(null) }
    var pdfWatermarkEnabled by remember { mutableStateOf(initialDraft.pdfWatermarkEnabled) }
    var pdfWatermarkText by remember { mutableStateOf(initialDraft.pdfWatermarkText) }

    // Tab 1: Spreadsheet (.xlsx / .csv + DAG Engine) state
    var sheetName by remember { mutableStateOf(initialDraft.sheetName) }
    var sheetGrid by remember { mutableStateOf(initialDraft.sheetGrid) }
    var dagEval by remember { mutableStateOf(engine.evaluateSheetDag(sheetGrid)) }
    var selectedRow by remember { mutableIntStateOf(1) }
    var selectedCol by remember { mutableIntStateOf(1) }
    var activeSheetFile by remember { mutableStateOf<File?>(null) }
    var showChartDrawer by remember { mutableStateOf(false) }
    var activeChartType by remember { mutableStateOf(SheetChartType.BAR) }

    // Tab 2: Slides (.pptx) state
    var deckTitle by remember { mutableStateOf(initialDraft.deckTitle) }
    var slides by remember { mutableStateOf(initialDraft.slides) }
    var activeSlideIdx by remember { mutableIntStateOf(0) }
    var activePptFile by remember { mutableStateOf<File?>(null) }
    var selectedPptTheme by remember { mutableStateOf(initialDraft.pptTheme) }

    val latestDraftSnapshot by rememberUpdatedState(
        OfficeDraftSnapshot(
            docTitle = docTitle,
            docBody = docBody,
            pdfWatermarkEnabled = pdfWatermarkEnabled,
            pdfWatermarkText = pdfWatermarkText,
            sheetName = sheetName,
            sheetGrid = sheetGrid,
            deckTitle = deckTitle,
            slides = slides,
            pptTheme = selectedPptTheme,
        ),
    )

    // Auto-persist drafts with light debounce + immediate flush on dismiss so edits are NEVER lost.
    LaunchedEffect(
        docTitle,
        docBody,
        pdfWatermarkEnabled,
        pdfWatermarkText,
        sheetName,
        sheetGrid,
        deckTitle,
        slides,
        selectedPptTheme,
    ) {
        delay(300L)
        withContext(Dispatchers.IO) {
            SolOfficeDraftStore.save(app, latestDraftSnapshot)
        }
    }
    DisposableEffect(app) {
        onDispose {
            SolOfficeDraftStore.save(app, latestDraftSnapshot)
        }
    }

    // PDF Preview / Library overlay state
    var selectedPdfFile by remember { mutableStateOf<File?>(null) }
    var pdfCurrentPage by remember { mutableIntStateOf(0) }

    fun postToast(
        ok: Boolean,
        msg: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        feedbackToast = FeedbackToast(ok = ok, message = msg, actionLabel = actionLabel, onAction = onAction)
    }

    fun applyLoadedContent(
        file: File,
        kind: OfficeDocKind,
        loadedTitle: String,
        loadedText: String,
        loadedGrid: List<List<String>>?,
        loadedSlides: List<SlideItem>?,
        switchTab: Boolean,
    ) {
        when (kind) {
            OfficeDocKind.DOCX, OfficeDocKind.MARKDOWN, OfficeDocKind.TEXT -> {
                docTitle = loadedTitle.ifBlank { file.nameWithoutExtension }
                docBody = loadedText
                activeDocFile = file
                showLibraryOverlay = false
                if (switchTab) selectedTab = 0
            }
            OfficeDocKind.XLSX, OfficeDocKind.CSV -> {
                sheetName = loadedTitle.ifBlank { file.nameWithoutExtension }
                val normalized = loadedGrid?.takeIf { it.isNotEmpty() } ?: blankSpreadsheetGrid()
                sheetGrid = normalized
                dagEval = engine.evaluateSheetDag(normalized)
                selectedRow = 0
                selectedCol = 0
                activeSheetFile = file
                showLibraryOverlay = false
                if (switchTab) selectedTab = 1
            }
            OfficeDocKind.PPTX -> {
                deckTitle = loadedTitle.ifBlank { file.nameWithoutExtension }
                slides = loadedSlides?.takeIf { it.isNotEmpty() } ?: blankSlides()
                activeSlideIdx = 0
                activePptFile = file
                showLibraryOverlay = false
                if (switchTab) selectedTab = 2
            }
            OfficeDocKind.PDF -> {
                selectedPdfFile = file
                pdfCurrentPage = 0
                if (switchTab) showLibraryOverlay = true
            }
        }
    }

    fun syncCurrentTabFromWps() {
        val target = when (selectedTab) {
            0 -> activeDocFile
            1 -> activeSheetFile
            else -> activePptFile
        }
        if (target == null) {
            postToast(true, "通用办公格式互通已就绪，导出或用外部应用打开后可随时点此回流修改")
            return
        }
        scope.launch {
            busyAction = true
            val res = withContext(Dispatchers.IO) { engine.reloadFileFromDisk(target) }
            busyAction = false
            res.fold(
                onSuccess = { reloaded ->
                    applyLoadedContent(
                        file = reloaded.file,
                        kind = reloaded.kind,
                        loadedTitle = reloaded.docTitle,
                        loadedText = reloaded.docText,
                        loadedGrid = reloaded.sheetGrid,
                        loadedSlides = reloaded.slides,
                        switchTab = false,
                    )
                    postToast(
                        true,
                        if (reloaded.updatedFromWps) {
                            "已同步外部办公应用保存的最新修改（${target.name}）"
                        } else {
                            "已重新加载「${target.name}」（如需回流请先在外部办公应用中保存）"
                        },
                    )
                },
                onFailure = { postToast(false, "同步失败：${it.message}") },
            )
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            engine.refreshSavedDocs()
        }
        wpsStatus = engine.detectWpsOffice()
        if (selectedPdfFile == null) {
            selectedPdfFile = engine.savedDocs.value.firstOrNull { it.kind == OfficeDocKind.PDF }?.file
        }
    }

    val importDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyAction = true
            val res = withContext(Dispatchers.IO) { engine.importFromUri(uri) }
            busyAction = false
            res.fold(
                onSuccess = { imported ->
                    applyLoadedContent(
                        file = imported.file,
                        kind = imported.kind,
                        loadedTitle = imported.docTitle,
                        loadedText = imported.docText,
                        loadedGrid = imported.sheetGrid,
                        loadedSlides = imported.slides,
                        switchTab = true,
                    )
                    postToast(true, "已导入「${imported.name}」")
                },
                onFailure = { err ->
                    postToast(false, "导入失败：${err.message ?: "无法读取文件"}")
                },
            )
        }
    }

    val launchImport = {
        importDocLauncher.launch(
            arrayOf(
                SolOpenOfficeEngine.MIME_DOCX,
                SolOpenOfficeEngine.MIME_XLSX,
                SolOpenOfficeEngine.MIME_PPTX,
                SolOpenOfficeEngine.MIME_PDF,
                SolOpenOfficeEngine.MIME_CSV,
                "text/comma-separated-values",
                SolOpenOfficeEngine.MIME_MD,
                SolOpenOfficeEngine.MIME_TXT,
            ),
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // ================= Calm Header =================
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(top = 2.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("Sol 办公套件"),
                    style = SolType.LargeTitle.copy(
                        fontSize = 21.sp,
                        lineHeight = 27.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Minimalist Import Action
                    Surface(
                        onClick = { if (!busyAction) launchImport() },
                        shape = SolShapes.Pill,
                        color = palette.surfaceHigh.copy(alpha = 0.72f),
                        border = BorderStroke(0.5.dp, hairline),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            OfficeMiniIcon(
                                kind = OfficeIconKind.IMPORT,
                                color = palette.ink2,
                                size = 14.dp,
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("导入"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.ink,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }

                    // Minimalist System Office App Sync Action
                    Surface(
                        onClick = {
                            if (busyAction) return@Surface
                            val fresh = engine.detectWpsOffice()
                            wpsStatus = fresh
                            if (fresh.installed) {
                                syncCurrentTabFromWps()
                            } else {
                                showLibraryOverlay = true
                                postToast(true, "文档工坊支持通用办公格式（DOCX / XLSX / PPTX / PDF）离线导出与互通")
                            }
                        },
                        shape = SolShapes.Pill,
                        color = palette.surfaceHigh.copy(alpha = 0.72f),
                        border = BorderStroke(0.5.dp, hairline),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (wpsStatus.installed) palette.green else palette.blue),
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("系统文档应用"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.ink,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }

            // ================= Clean 3-Tab Segmented Switcher =================
            if (!showLibraryOverlay) {
                OfficeSegmentedControl(
                    options = listOf("文档", "表格", "演示"),
                    selectedIndex = selectedTab,
                    onSelect = { selectedTab = it },
                    palette = palette,
                    hairline = hairline,
                    isDark = isDark,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                )
            }

            // ================= Quiet Status Feedback Toast =================
            AnimatedVisibility(
                visible = feedbackToast != null,
                enter = expandVertically(tween(180)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(160)),
            ) {
                feedbackToast?.let { toast ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (toast.ok) palette.surfaceHigh.copy(alpha = 0.85f) else palette.redSoft,
                        border = BorderStroke(
                            0.5.dp,
                            if (toast.ok) hairline else palette.red.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .padding(top = 12.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = toast.message,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                color = if (toast.ok) palette.ink else palette.red,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (toast.actionLabel != null && toast.onAction != null) {
                                Text(
                                    text = toast.actionLabel,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.blue,
                                    modifier = Modifier
                                        .clip(SolShapes.Pill)
                                        .clickable { toast.onAction.invoke() }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .clickable { feedbackToast = null },
                                contentAlignment = Alignment.Center,
                            ) {
                                OfficeMiniIcon(
                                    kind = OfficeIconKind.CLOSE,
                                    color = palette.ink3,
                                    size = 12.dp,
                                )
                            }
                        }
                    }
                }
            }

            // ================= Main Scrollable Canvas =================
            if (showLibraryOverlay) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    PdfAndLibraryOverlayContent(
                        palette = palette,
                        hairline = hairline,
                        engine = engine,
                        savedDocs = savedDocs,
                        selectedPdfFile = selectedPdfFile,
                        pdfCurrentPage = pdfCurrentPage,
                        onBack = { showLibraryOverlay = false },
                        onSelectPdfFile = { file ->
                            selectedPdfFile = file
                            pdfCurrentPage = 0
                        },
                        onChangePdfPage = { page -> pdfCurrentPage = page },
                        onAskAiSummarizePdf = { pdfFile, pageIdx, totalPages ->
                            if (!busyAction) {
                                scope.launch {
                                    busyAction = true
                                    postToast(true, "正在提取第 ${pageIdx + 1} 页文字与画面内容…")
                                    val pageExcerpt = withContext(Dispatchers.IO) {
                                        extractPdfPageTextOrVisualSummary(app, pdfFile, pageIdx)
                                    }
                                    busyAction = false
                                    val prompt = if (pageExcerpt.isNotBlank()) {
                                        "请根据以下 PDF 文档《${pdfFile.name}》第 ${pageIdx + 1}/$totalPages 页的实际页面内容，提炼核心要点并给出结构化总结：\n\n$pageExcerpt"
                                    } else {
                                        "我正在阅读 PDF 文档《${pdfFile.name}》第 ${pageIdx + 1}/$totalPages 页（该页可能为空白页或无法提取文字），请告诉我如何进一步分析。"
                                    }
                                    onDismiss()
                                    onAskSolAi(prompt)
                                }
                            }
                        },
                        onOpenDocLocally = { doc ->
                            scope.launch {
                                busyAction = true
                                val res = withContext(Dispatchers.IO) { engine.reloadFileFromDisk(doc.file) }
                                busyAction = false
                                res.fold(
                                    onSuccess = { reloaded ->
                                        applyLoadedContent(
                                            file = reloaded.file,
                                            kind = reloaded.kind,
                                            loadedTitle = reloaded.docTitle,
                                            loadedText = reloaded.docText,
                                            loadedGrid = reloaded.sheetGrid,
                                            loadedSlides = reloaded.slides,
                                            switchTab = true,
                                        )
                                        postToast(true, "已打开「${doc.name}」")
                                    },
                                    onFailure = { postToast(false, "打开失败：${it.message}") },
                                )
                            }
                        },
                        onOpenDocInWps = { doc ->
                            engine.openFileInWps(doc.file, readOnly = false).fold(
                                onSuccess = {
                                    postToast(true, "✓ 已通过系统文档应用打开「${doc.name}」")
                                },
                                onFailure = { postToast(false, "外部打开失败：${it.message}") },
                            )
                        },
                        onDeleteDoc = { doc ->
                            if (selectedPdfFile?.absolutePath == doc.file.absolutePath) {
                                selectedPdfFile = null
                                pdfCurrentPage = 0
                            }
                            if (activeDocFile?.absolutePath == doc.file.absolutePath) activeDocFile = null
                            if (activeSheetFile?.absolutePath == doc.file.absolutePath) activeSheetFile = null
                            if (activePptFile?.absolutePath == doc.file.absolutePath) activePptFile = null
                            engine.deleteDoc(doc.file)
                            postToast(true, "已删除「${doc.name}」")
                        },
                        onResetDrafts = {
                            SolOfficeDraftStore.clear(app)
                            docTitle = DEFAULT_DOC_TITLE
                            docBody = DEFAULT_DOC_BODY
                            activeDocFile = null
                            pdfWatermarkEnabled = false
                            pdfWatermarkText = "Sol Next 内部机密"
                            sheetName = "月度预算表"
                            val freshGrid = defaultSpreadsheetGrid()
                            sheetGrid = freshGrid
                            dagEval = engine.evaluateSheetDag(freshGrid)
                            selectedRow = 1
                            selectedCol = 1
                            activeSheetFile = null
                            deckTitle = "Sol Next 项目汇报"
                            slides = defaultSlides()
                            activeSlideIdx = 0
                            activePptFile = null
                            selectedPptTheme = PptThemeStyle.BUSINESS_BLUE
                            showLibraryOverlay = false
                            postToast(true, "已重置文档、表格与演示草稿为默认模板")
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                }
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp)
                        .padding(top = 18.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    when (selectedTab) {
                        0 -> WriterTabCanvas(
                            palette = palette,
                            hairline = hairline,
                            isDark = isDark,
                            docTitle = docTitle,
                            onTitleChange = { docTitle = it },
                            docBody = docBody,
                            onBodyChange = { docBody = it },
                            pdfWatermarkEnabled = pdfWatermarkEnabled,
                            onTogglePdfWatermark = { pdfWatermarkEnabled = !pdfWatermarkEnabled },
                            pdfWatermarkText = pdfWatermarkText,
                            onPdfWatermarkTextChange = { pdfWatermarkText = it },
                            savedCount = savedDocs.size,
                            onOpenLibrary = { showLibraryOverlay = true },
                            onAskAiPolish = {
                                onDismiss()
                                onAskSolAi(
                                    "请帮我专业润色并结构化扩写以下文档《${docTitle.ifBlank { "未命名文档" }}》，保留清晰标题、表格与要点：\n\n${docBody.take(3000)}",
                                )
                            },
                        )

                        1 -> SpreadsheetTabCanvas(
                            palette = palette,
                            hairline = hairline,
                            isDark = isDark,
                            engine = engine,
                            sheetName = sheetName,
                            onSheetNameChange = { sheetName = it },
                            grid = sheetGrid,
                            dagEval = dagEval,
                            selectedRow = selectedRow.coerceIn(0, (sheetGrid.size - 1).coerceAtLeast(0)),
                            selectedCol = selectedCol.coerceIn(0, ((sheetGrid.firstOrNull()?.size ?: 1) - 1).coerceAtLeast(0)),
                            showChartDrawer = showChartDrawer,
                            activeChartType = activeChartType,
                            onSelectChartType = { activeChartType = it },
                            onSelectCell = { r, c ->
                                selectedRow = r
                                selectedCol = c
                            },
                            onUpdateCell = { r, c, value ->
                                val nextGrid = sheetGrid.mapIndexed { rIdx, rowList ->
                                    if (rIdx == r) {
                                        rowList.mapIndexed { cIdx, old -> if (cIdx == c) value else old }
                                    } else {
                                        rowList
                                    }
                                }
                                sheetGrid = nextGrid
                                dagEval = engine.recalculateDirty(nextGrid, r, c, dagEval)
                            },
                            onAddRow = {
                                val cols = (sheetGrid.firstOrNull()?.size ?: 4).coerceAtLeast(1)
                                if (sheetGrid.size < 60) {
                                    val nextGrid = sheetGrid + listOf(List(cols) { "" })
                                    sheetGrid = nextGrid
                                    dagEval = engine.evaluateSheetDag(nextGrid)
                                } else {
                                    postToast(false, "单表预览建议控制在 60 行以内")
                                }
                            },
                            onAddCol = {
                                val cols = sheetGrid.firstOrNull()?.size ?: 4
                                if (cols < 20) {
                                    val nextGrid = sheetGrid.mapIndexed { rIdx, row ->
                                        row + if (rIdx == 0) "列${cols + 1}" else ""
                                    }
                                    sheetGrid = nextGrid
                                    dagEval = engine.evaluateSheetDag(nextGrid)
                                } else {
                                    postToast(false, "已达 20 列上限")
                                }
                            },
                            onExportChartPdf = {
                                scope.launch {
                                    busyAction = true
                                    val pdfChart = if (activeChartType == SheetChartType.LINE) {
                                        PdfChartType.LINE
                                    } else {
                                        PdfChartType.BAR
                                    }
                                    val res = withContext(Dispatchers.IO) {
                                        engine.exportSpreadsheetPdf(
                                            sheetName = sheetName,
                                            grid = sheetGrid,
                                            chartType = pdfChart,
                                            includeChart = true,
                                        )
                                    }
                                    busyAction = false
                                    res.fold(
                                        onSuccess = { exp ->
                                            selectedPdfFile = exp.file
                                            pdfCurrentPage = 0
                                            postToast(
                                                ok = true,
                                                msg = "已导出矢量图表 PDF：${exp.downloadsPath}",
                                                actionLabel = "预览",
                                                onAction = { showLibraryOverlay = true },
                                            )
                                        },
                                        onFailure = { postToast(false, "导出 PDF 失败：${it.message}") },
                                    )
                                }
                            },
                        )

                        else -> SlidesTabCanvas(
                            palette = palette,
                            hairline = hairline,
                            isDark = isDark,
                            deckTitle = deckTitle,
                            onDeckTitleChange = { deckTitle = it },
                            slides = slides,
                            activeIndex = activeSlideIdx.coerceIn(0, (slides.size - 1).coerceAtLeast(0)),
                            selectedTheme = selectedPptTheme,
                            onSelectTheme = { selectedPptTheme = it },
                            onSelectSlide = { activeSlideIdx = it },
                            onAddSlide = {
                                val nextNum = slides.size + 1
                                slides = slides + SlideItem(
                                    title = "第 $nextNum 页核心观点",
                                    bullets = listOf("明确目标与关键结论", "补充数据或案例支撑"),
                                )
                                activeSlideIdx = slides.lastIndex
                            },
                            onDeleteSlide = {
                                if (slides.size > 1) {
                                    val idx = activeSlideIdx.coerceIn(0, slides.lastIndex)
                                    slides = slides.filterIndexed { i, _ -> i != idx }
                                    activeSlideIdx = idx.coerceAtMost(slides.lastIndex)
                                }
                            },
                            onUpdateActiveSlide = { updated ->
                                val idx = activeSlideIdx.coerceIn(0, slides.lastIndex)
                                slides = slides.mapIndexed { i, old -> if (i == idx) updated else old }
                            },
                            onAskAiSlide = {
                                val idx = activeSlideIdx.coerceIn(0, slides.lastIndex)
                                val cur = slides[idx]
                                onDismiss()
                                onAskSolAi(
                                    "请帮我优化演示文稿《$deckTitle》第 ${idx + 1} 页幻灯片，提供更精炼的标题与 3-5 条要点：\n标题：${cur.title}\n现有要点：\n${cur.bullets.joinToString("\n") { "- $it" }}",
                                )
                            },
                        )
                    }
                }

                // ================= Sticky Bottom Action Row =================
                HairlineDivider(hairline)
                when (selectedTab) {
                    0 -> WriterStickyActionBar(
                        palette = palette,
                        hairline = hairline,
                        busy = busyAction,
                        onExportDocx = {
                            scope.launch {
                                busyAction = true
                                val res = withContext(Dispatchers.IO) {
                                    engine.exportDocx(docTitle, docBody, activeDocFile)
                                }
                                busyAction = false
                                res.fold(
                                    onSuccess = { exp ->
                                        activeDocFile = exp.file
                                        postToast(true, "已导出 DOCX：${exp.downloadsPath}")
                                    },
                                    onFailure = { postToast(false, "导出 DOCX 失败：${it.message}") },
                                )
                            }
                        },
                        onExportPdf = {
                            scope.launch {
                                busyAction = true
                                val wm = if (pdfWatermarkEnabled) pdfWatermarkText.trim() else ""
                                val res = withContext(Dispatchers.IO) {
                                    engine.exportPdf(docTitle, docBody, watermark = wm)
                                }
                                busyAction = false
                                res.fold(
                                    onSuccess = { exp ->
                                        selectedPdfFile = exp.file
                                        pdfCurrentPage = 0
                                        postToast(
                                            ok = true,
                                            msg = "已导出矢量 PDF：${exp.downloadsPath}",
                                            actionLabel = "预览",
                                            onAction = { showLibraryOverlay = true },
                                        )
                                    },
                                    onFailure = { postToast(false, "导出 PDF 失败：${it.message}") },
                                )
                            }
                        },
                        onOpenInWps = {
                            scope.launch {
                                busyAction = true
                                val expRes = withContext(Dispatchers.IO) {
                                    engine.exportDocx(docTitle, docBody, activeDocFile)
                                }
                                val msgRes = expRes.mapCatching { exp ->
                                    activeDocFile = exp.file
                                    engine.openFileInWps(exp.file, readOnly = false).getOrThrow()
                                }
                                busyAction = false
                                msgRes.fold(
                                    onSuccess = {
                                        postToast(
                                            ok = true,
                                            msg = "✓ 已通过系统文档应用打开，保存后可点击「同步回流」更新内容",
                                            actionLabel = "同步回流",
                                            onAction = { syncCurrentTabFromWps() },
                                        )
                                    },
                                    onFailure = { postToast(false, "外部打开失败：${it.message}") },
                                )
                            }
                        },
                    )

                    1 -> SpreadsheetStickyActionBar(
                        palette = palette,
                        hairline = hairline,
                        busy = busyAction,
                        chartOpen = showChartDrawer,
                        onExportXlsx = {
                            scope.launch {
                                busyAction = true
                                val res = withContext(Dispatchers.IO) {
                                    engine.exportXlsx(sheetName, sheetGrid, activeSheetFile)
                                }
                                busyAction = false
                                res.fold(
                                    onSuccess = { exp ->
                                        activeSheetFile = exp.file
                                        postToast(true, "已导出 XLSX（保留实时公式）：${exp.downloadsPath}")
                                    },
                                    onFailure = { postToast(false, "导出 XLSX 失败：${it.message}") },
                                )
                            }
                        },
                        onOpenInWps = {
                            scope.launch {
                                busyAction = true
                                val expRes = withContext(Dispatchers.IO) {
                                    engine.exportXlsx(sheetName, sheetGrid, activeSheetFile)
                                }
                                val msgRes = expRes.mapCatching { exp ->
                                    activeSheetFile = exp.file
                                    engine.openFileInWps(exp.file, readOnly = false).getOrThrow()
                                }
                                busyAction = false
                                msgRes.fold(
                                    onSuccess = {
                                        postToast(
                                            ok = true,
                                            msg = "✓ 已通过系统文档应用打开，保存后可点击「同步回流」更新内容",
                                            actionLabel = "同步回流",
                                            onAction = { syncCurrentTabFromWps() },
                                        )
                                    },
                                    onFailure = { postToast(false, "外部打开失败：${it.message}") },
                                )
                            }
                        },
                        onToggleChart = { showChartDrawer = !showChartDrawer },
                    )

                    else -> SlidesStickyActionBar(
                        palette = palette,
                        hairline = hairline,
                        busy = busyAction,
                        onExportPptx = {
                            scope.launch {
                                busyAction = true
                                val res = withContext(Dispatchers.IO) {
                                    engine.exportPptx(deckTitle, slides, activePptFile, theme = selectedPptTheme)
                                }
                                busyAction = false
                                res.fold(
                                    onSuccess = { exp ->
                                        activePptFile = exp.file
                                        postToast(true, "已导出 16:9 PPTX（${selectedPptTheme.labelZh}）：${exp.downloadsPath}")
                                    },
                                    onFailure = { postToast(false, "导出 PPTX 失败：${it.message}") },
                                )
                            }
                        },
                        onOpenInWps = {
                            scope.launch {
                                busyAction = true
                                val expRes = withContext(Dispatchers.IO) {
                                    engine.exportPptx(deckTitle, slides, activePptFile, theme = selectedPptTheme)
                                }
                                val msgRes = expRes.mapCatching { exp ->
                                    activePptFile = exp.file
                                    engine.openFileInWps(exp.file, readOnly = false).getOrThrow()
                                }
                                busyAction = false
                                msgRes.fold(
                                    onSuccess = {
                                        postToast(
                                            ok = true,
                                            msg = "✓ 已通过系统文档应用打开，保存后可点击「同步回流」更新内容",
                                            actionLabel = "同步回流",
                                            onAction = { syncCurrentTabFromWps() },
                                        )
                                    },
                                    onFailure = { postToast(false, "外部打开失败：${it.message}") },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

// ================================================================================================
// SHARED CHROME: SEGMENTED SWITCHER, STICKY PILLS & MINIMALIST VECTOR ICONS
// ================================================================================================

@Composable
private fun OfficeSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    palette: OrbitPalette,
    hairline: Color,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.surfaceHigh,
        border = BorderStroke(0.5.dp, hairline),
        modifier = modifier.height(40.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            options.forEachIndexed { idx, label ->
                val active = idx == selectedIndex
                val bgColor by animateColorAsState(
                    targetValue = if (active) palette.surface else Color.Transparent,
                    animationSpec = tween(180),
                    label = "segBg",
                )
                val textColor by animateColorAsState(
                    targetValue = if (active) palette.ink else palette.ink2,
                    animationSpec = tween(180),
                    label = "segText",
                )
                Surface(
                    onClick = { onSelect(idx) },
                    shape = RoundedCornerShape(17.dp),
                    color = bgColor,
                    shadowElevation = if (active && !isDark) 2.dp else 0.dp,
                    border = if (active) BorderStroke(0.5.dp, hairline) else null,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = label,
                            fontSize = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = textColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PrimaryPillButton(
    label: String,
    enabled: Boolean,
    palette: OrbitPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = { if (enabled) onClick() },
        shape = SolShapes.Pill,
        color = if (enabled) palette.blue else palette.blue.copy(alpha = 0.45f),
        modifier = modifier.height(44.dp),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.onBlue,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun TonalPillButton(
    label: String,
    enabled: Boolean,
    palette: OrbitPalette,
    hairline: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = { if (enabled) onClick() },
        shape = SolShapes.Pill,
        color = palette.surfaceHigh,
        border = BorderStroke(0.5.dp, hairline),
        modifier = modifier.height(44.dp),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (enabled) palette.ink else palette.ink3,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HairlineDivider(color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(color),
    )
}

@Composable
private fun OfficeMiniIcon(
    kind: OfficeIconKind,
    color: Color,
    size: Dp = 16.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val sw = 1.6.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (kind) {
            OfficeIconKind.IMPORT -> {
                // Clean downward arrow into open tray
                drawLine(color, Offset(w * 0.5f, h * 0.14f), Offset(w * 0.5f, h * 0.64f), sw, StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.28f, h * 0.44f)
                    lineTo(w * 0.5f, h * 0.66f)
                    lineTo(w * 0.72f, h * 0.44f)
                }
                drawPath(arrow, color, style = stroke)
                val tray = Path().apply {
                    moveTo(w * 0.16f, h * 0.68f)
                    lineTo(w * 0.16f, h * 0.84f)
                    lineTo(w * 0.84f, h * 0.84f)
                    lineTo(w * 0.84f, h * 0.68f)
                }
                drawPath(tray, color, style = stroke)
            }
            OfficeIconKind.CHART -> {
                // Crisp 3-bar minimalist chart glyph
                drawLine(color, Offset(w * 0.22f, h * 0.82f), Offset(w * 0.22f, h * 0.48f), sw * 1.2f, StrokeCap.Round)
                drawLine(color, Offset(w * 0.50f, h * 0.82f), Offset(w * 0.50f, h * 0.20f), sw * 1.2f, StrokeCap.Round)
                drawLine(color, Offset(w * 0.78f, h * 0.82f), Offset(w * 0.78f, h * 0.36f), sw * 1.2f, StrokeCap.Round)
            }
            OfficeIconKind.PLUS -> {
                drawLine(color, Offset(w * 0.5f, h * 0.2f), Offset(w * 0.5f, h * 0.8f), sw, StrokeCap.Round)
                drawLine(color, Offset(w * 0.2f, h * 0.5f), Offset(w * 0.8f, h * 0.5f), sw, StrokeCap.Round)
            }
            OfficeIconKind.CLOSE -> {
                drawLine(color, Offset(w * 0.22f, h * 0.22f), Offset(w * 0.78f, h * 0.78f), sw, StrokeCap.Round)
                drawLine(color, Offset(w * 0.78f, h * 0.22f), Offset(w * 0.22f, h * 0.78f), sw, StrokeCap.Round)
            }
            OfficeIconKind.BACK -> {
                val chevron = Path().apply {
                    moveTo(w * 0.64f, h * 0.20f)
                    lineTo(w * 0.32f, h * 0.50f)
                    lineTo(w * 0.64f, h * 0.80f)
                }
                drawPath(chevron, color, style = stroke)
            }
        }
    }
}

// ================================================================================================
// TAB 0: WRITER — CRAFT / APPLE PAGES FEEL
// ================================================================================================

@Composable
private fun WriterTabCanvas(
    palette: OrbitPalette,
    hairline: Color,
    isDark: Boolean,
    docTitle: String,
    onTitleChange: (String) -> Unit,
    docBody: String,
    onBodyChange: (String) -> Unit,
    pdfWatermarkEnabled: Boolean,
    onTogglePdfWatermark: () -> Unit,
    pdfWatermarkText: String,
    onPdfWatermarkTextChange: (String) -> Unit,
    savedCount: Int,
    onOpenLibrary: () -> Unit,
    onAskAiPolish: () -> Unit,
) {
    val stats = remember(docTitle, docBody) { computeWordStats("$docTitle\n$docBody") }
    val paperBg = if (isDark) palette.surface else Color(0xFFFFFFFF)

    // Sleek 5-Action Horizontal Formatting Bar
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val actions = listOf(
            "标题" to { onBodyChange(docBody.trimEnd() + "\n\n## ") },
            "表格" to {
                onBodyChange(
                    docBody.trimEnd() + "\n\n| 列1 | 列2 | 列3 |\n| --- | --- | --- |\n| 数据A | 数据B | 数据C |\n",
                )
            },
            "引用" to { onBodyChange(docBody.trimEnd() + "\n\n> ") },
            "代码" to { onBodyChange(docBody.trimEnd() + "\n\n```kotlin\n// 在此输入代码\n```\n") },
        )
        actions.forEach { (label, onClick) ->
            Surface(
                onClick = onClick,
                shape = SolShapes.Pill,
                color = palette.surface,
                border = BorderStroke(0.5.dp, hairline),
            ) {
                Text(
                    text = label,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.ink2,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Surface(
            onClick = onTogglePdfWatermark,
            shape = SolShapes.Pill,
            color = if (pdfWatermarkEnabled) palette.blueContainer else palette.surface,
            border = BorderStroke(
                0.5.dp,
                if (pdfWatermarkEnabled) palette.blue.copy(alpha = 0.35f) else hairline,
            ),
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("水印"),
                fontSize = 13.sp,
                fontWeight = if (pdfWatermarkEnabled) FontWeight.SemiBold else FontWeight.Medium,
                color = if (pdfWatermarkEnabled) palette.onBlueContainer else palette.ink2,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                maxLines = 1,
                softWrap = false,
            )
        }
    }

    // Smoothly Reveal Watermark Field ONLY When Toggled On
    AnimatedVisibility(
        visible = pdfWatermarkEnabled,
        enter = expandVertically(tween(200)) + fadeIn(tween(200)),
        exit = shrinkVertically(tween(180)) + fadeOut(tween(180)),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, hairline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("PDF 水印"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.ink2,
                )
                Box(modifier = Modifier.weight(1f)) {
                    if (pdfWatermarkText.isEmpty()) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("输入斜向水印文字"),
                            fontSize = 14.sp,
                            color = palette.ink3.copy(alpha = 0.65f),
                        )
                    }
                    BasicTextField(
                        value = pdfWatermarkText,
                        onValueChange = onPdfWatermarkTextChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 14.sp,
                            color = palette.ink,
                            fontWeight = FontWeight.Normal,
                        ),
                        cursorBrush = SolidColor(palette.blue),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    // Full-Focus Paper-Like Writing Card
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = paperBg,
        border = BorderStroke(0.5.dp, hairline),
        shadowElevation = if (isDark) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 20.dp),
        ) {
            // Document Title (20sp Bold)
            Box(modifier = Modifier.fillMaxWidth()) {
                if (docTitle.isEmpty()) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("无标题文档"),
                        fontSize = 20.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.ink3.copy(alpha = 0.55f),
                    )
                }
                BasicTextField(
                    value = docTitle,
                    onValueChange = onTitleChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 20.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.ink,
                    ),
                    cursorBrush = SolidColor(palette.blue),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(14.dp))
            HairlineDivider(hairline)
            Spacer(Modifier.height(16.dp))

            // Generous Markdown Body Canvas (15sp, 24sp line-height)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 250.dp),
            ) {
                if (docBody.isEmpty()) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("在此自由写作，支持标题、表格、引用与代码块..."),
                        fontSize = 15.sp,
                        lineHeight = 24.sp,
                        color = palette.ink3.copy(alpha = 0.55f),
                    )
                }
                BasicTextField(
                    value = docBody,
                    onValueChange = onBodyChange,
                    textStyle = TextStyle(
                        fontSize = 15.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.Normal,
                        color = palette.ink,
                    ),
                    cursorBrush = SolidColor(palette.blue),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 250.dp),
                )
            }

            Spacer(Modifier.height(16.dp))
            HairlineDivider(hairline)
            Spacer(Modifier.height(12.dp))

            // Quiet Paper Footer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${stats.wordCount} 字 · ${stats.lineCount} 行",
                    fontSize = 12.sp,
                    color = palette.ink3,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (savedCount > 0) {
                        Text(
                            text = "文档库 ($savedCount)",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.ink2,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable(onClick = onOpenLibrary)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("AI 润色"),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.blue,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(onClick = onAskAiPolish)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun WriterStickyActionBar(
    palette: OrbitPalette,
    hairline: Color,
    busy: Boolean,
    onExportDocx: () -> Unit,
    onExportPdf: () -> Unit,
    onOpenInWps: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PrimaryPillButton(
            label = "导出 DOCX",
            enabled = !busy,
            palette = palette,
            onClick = onExportDocx,
            modifier = Modifier.weight(1.1f),
        )
        TonalPillButton(
            label = "导出 PDF",
            enabled = !busy,
            palette = palette,
            hairline = hairline,
            onClick = onExportPdf,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .height(44.dp)
                .clip(SolShapes.Pill)
                .clickable(enabled = !busy, onClick = onOpenInWps)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("用外部文档应用打开"),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (busy) palette.ink3 else palette.blue,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ================================================================================================
// TAB 1: SPREADSHEET — APPLE NUMBERS FEEL + DAG ENGINE + 3-TYPE VECTOR CHART DRAWER
// ================================================================================================

@Composable
private fun SpreadsheetTabCanvas(
    palette: OrbitPalette,
    hairline: Color,
    isDark: Boolean,
    engine: SolOpenOfficeEngine,
    sheetName: String,
    onSheetNameChange: (String) -> Unit,
    grid: List<List<String>>,
    dagEval: DagEvalResult,
    selectedRow: Int,
    selectedCol: Int,
    showChartDrawer: Boolean,
    activeChartType: SheetChartType,
    onSelectChartType: (SheetChartType) -> Unit,
    onSelectCell: (Int, Int) -> Unit,
    onUpdateCell: (Int, Int, String) -> Unit,
    onAddRow: () -> Unit,
    onAddCol: () -> Unit,
    onExportChartPdf: () -> Unit,
) {
    val activeRef = engine.cellRef(selectedRow, selectedCol)
    val rawCellValue = grid.getOrNull(selectedRow)?.getOrNull(selectedCol).orEmpty()
    val evalCellValue = dagEval.valueAt(selectedRow, selectedCol)
    val isFormula = rawCellValue.trim().startsWith("=")
    val isCellCycle = (selectedRow to selectedCol) in dagEval.cycleCells || evalCellValue == "#CIRC!"
    val isError = evalCellValue.startsWith("#")
    var isFormulaFocused by remember { mutableStateOf(false) }

    // Sheet Title & Quiet Structure Controls
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(modifier = Modifier.weight(1f)) {
            if (sheetName.isEmpty()) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("未命名表格"),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.ink3.copy(alpha = 0.6f),
                )
            }
            BasicTextField(
                value = sheetName,
                onValueChange = onSheetNameChange,
                singleLine = true,
                textStyle = TextStyle(
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.ink,
                ),
                cursorBrush = SolidColor(palette.blue),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("+ 行"),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = palette.ink2,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .clickable(onClick = onAddRow)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Text(
                text = ai.sol.next.i18n.SolLabels.show("+ 列"),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = palette.ink2,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .clickable(onClick = onAddCol)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }

    // Clean Formula Bar (fx + Active Cell Badge + Input + Quiet DAG Status Caption)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, if (isCellCycle) palette.red.copy(alpha = 0.4f) else hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "fx",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontStyle = FontStyle.Italic,
                    color = palette.blue,
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isCellCycle) palette.redSoft else palette.blueContainer,
                ) {
                    Text(
                        text = activeRef,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        color = if (isCellCycle) palette.red else palette.onBlueContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                    if (rawCellValue.isEmpty()) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("输入数值或以 = 开头的公式"),
                            fontSize = 14.sp,
                            color = palette.ink3.copy(alpha = 0.55f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = rawCellValue,
                        onValueChange = { onUpdateCell(selectedRow, selectedCol, it) },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 14.sp,
                            fontFamily = if (isFormula) FontFamily.Monospace else FontFamily.Default,
                            color = palette.ink,
                        ),
                        cursorBrush = SolidColor(palette.blue),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { isFormulaFocused = it.isFocused },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val leftCaption = when {
                    dagEval.hasCycles -> "检测到循环引用 · #CIRC! (${dagEval.cycleCells.size})"
                    isFormula -> "结果：$evalCellValue"
                    else -> "DAG 拓扑引擎 · 46 函数"
                }
                val leftColor = when {
                    dagEval.hasCycles || isError -> palette.red
                    isFormula -> palette.green
                    else -> palette.ink3
                }
                Text(
                    text = leftCaption,
                    fontSize = 12.sp,
                    fontWeight = if (dagEval.hasCycles) FontWeight.Medium else FontWeight.Normal,
                    color = leftColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isFormula || dagEval.hasCycles) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("DAG 拓扑引擎 · 46 函数"),
                        fontSize = 12.sp,
                        color = palette.ink3,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    // Contextual Quick-Formula Presets — ONLY shown when editing a formula cell!
    AnimatedVisibility(
        visible = isFormula || isFormulaFocused,
        enter = expandVertically(tween(180)) + fadeIn(tween(180)),
        exit = shrinkVertically(tween(160)) + fadeOut(tween(160)),
    ) {
        val (safeRange, safeSingleRef) = remember(grid, selectedRow, selectedCol) {
            computeNonSelfFormulaRange(grid, selectedRow, selectedCol, engine)
        }
        val safeLookupKey = if (selectedRow == 1 && selectedCol == 0) "A3" else "A2"
        val safeLookupCol = if (selectedCol == 1) "C" else "B"
        val safeLookupEnd = grid.size.coerceAtLeast(3)
        val presets = listOf(
            "=SUM" to "=SUM($safeRange)",
            "=AVERAGE" to "=AVERAGE($safeRange)",
            "=XLOOKUP" to "=XLOOKUP($safeLookupKey,A2:A$safeLookupEnd,${safeLookupCol}2:${safeLookupCol}$safeLookupEnd,\"未找到\")",
            "=INDEX" to "=INDEX($safeRange,1,1)",
            "=MATCH" to "=MATCH($safeLookupKey,A2:A$safeLookupEnd,0)",
            "=NPV" to "=NPV(0.08,$safeRange)",
            "=IRR" to "=IRR($safeRange)",
            "=PERCENTILE" to "=PERCENTILE($safeRange,0.9)",
            "=RANK" to "=RANK($safeSingleRef,$safeRange)",
            "=DAYS" to "=DAYS(\"2026-12-31\",\"2026-01-01\")",
            "=IF" to "=IF($safeSingleRef>1000,\"高\",\"正常\")",
            "清空" to "",
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            presets.forEach { (label, formulaText) ->
                Surface(
                    onClick = { onUpdateCell(selectedRow, selectedCol, formulaText) },
                    shape = SolShapes.Pill,
                    color = palette.surface,
                    border = BorderStroke(0.5.dp, hairline),
                ) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        fontFamily = if (label.startsWith("=")) FontFamily.Monospace else FontFamily.Default,
                        fontWeight = FontWeight.Medium,
                        color = if (label == "清空") palette.ink3 else palette.ink2,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    // Toggleable 3-Type Vector Chart Drawer (柱状图 / 折线图 / 饼图)
    AnimatedVisibility(
        visible = showChartDrawer,
        enter = expandVertically(tween(220)) + fadeIn(tween(220)),
        exit = shrinkVertically(tween(180)) + fadeOut(tween(180)),
    ) {
        SpreadsheetVectorChartDrawer(
            palette = palette,
            hairline = hairline,
            isDark = isDark,
            engine = engine,
            grid = grid,
            dagEval = dagEval,
            chartType = activeChartType,
            onSelectChartType = onSelectChartType,
            onExportChartPdf = onExportChartPdf,
        )
    }

    // Spacious Apple-Numbers-Style Spreadsheet Grid (44dp Cell Height) with LazyColumn row virtualization
    val colCount = (grid.firstOrNull()?.size ?: 4).coerceAtLeast(1)
    val cellWidth = 104.dp
    val rowNumWidth = 38.dp
    val cellHeight = 44.dp
    val totalGridWidth = rowNumWidth + cellWidth * colCount
    val rowsViewportHeight = (grid.size.coerceIn(1, 10) * 44).dp
    val headerTint = palette.surfaceHigh.copy(alpha = if (isDark) 0.72f else 0.65f)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            // Sticky Column Letter Headers (A, B, C...)
            Row(modifier = Modifier.width(totalGridWidth)) {
                Box(
                    modifier = Modifier
                        .width(rowNumWidth)
                        .height(34.dp)
                        .background(headerTint)
                        .border(0.5.dp, hairline),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "",
                        fontSize = 12.sp,
                        color = palette.ink3,
                    )
                }
                for (c in 0 until colCount) {
                    val colSelected = c == selectedCol
                    Box(
                        modifier = Modifier
                            .width(cellWidth)
                            .height(34.dp)
                            .background(if (colSelected) palette.blueContainer.copy(alpha = 0.65f) else headerTint)
                            .border(0.5.dp, hairline),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = engine.colIndexToLetters(c),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (colSelected) palette.onBlueContainer else palette.ink3,
                        )
                    }
                }
            }

            // Virtualized Data Rows (keeps large imported XLSX/CSV sheets responsive at 60fps)
            LazyColumn(
                modifier = Modifier
                    .width(totalGridWidth)
                    .height(rowsViewportHeight),
            ) {
                itemsIndexed(
                    items = grid,
                    key = { rIdx, _ -> rIdx },
                ) { rIdx, rowCells ->
                    val rowSelected = rIdx == selectedRow
                    Row(modifier = Modifier.width(totalGridWidth)) {
                        Box(
                            modifier = Modifier
                                .width(rowNumWidth)
                                .height(cellHeight)
                                .background(if (rowSelected) palette.blueContainer.copy(alpha = 0.65f) else headerTint)
                                .border(0.5.dp, hairline),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${rIdx + 1}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (rowSelected) palette.onBlueContainer else palette.ink3,
                            )
                        }

                        for (cIdx in 0 until colCount) {
                            val cellRaw = rowCells.getOrElse(cIdx) { "" }
                            val cellDisplay = dagEval.valueAt(rIdx, cIdx)
                            val isSelected = rIdx == selectedRow && cIdx == selectedCol
                            val cellIsFormula = cellRaw.trim().startsWith("=")
                            val cellInCycle = (rIdx to cIdx) in dagEval.cycleCells || cellDisplay == "#CIRC!"
                            val cellIsError = cellDisplay.startsWith("#")
                            val isNumericDisplay = rIdx > 0 && !cellIsError &&
                                cellDisplay.trim().replace(",", "").removeSuffix("%").toDoubleOrNull() != null

                            val cellBg = when {
                                cellInCycle -> palette.redSoft.copy(alpha = if (isDark) 0.55f else 0.72f)
                                isSelected -> palette.blue.copy(alpha = if (isDark) 0.22f else 0.10f)
                                rIdx == 0 -> headerTint.copy(alpha = 0.55f)
                                else -> Color.Transparent
                            }
                            val cellBorderColor = when {
                                isSelected -> palette.blue
                                cellInCycle -> palette.red.copy(alpha = 0.5f)
                                else -> hairline
                            }

                            Box(
                                modifier = Modifier
                                    .width(cellWidth)
                                    .height(cellHeight)
                                    .background(cellBg)
                                    .border(
                                        width = if (isSelected) 1.5.dp else 0.5.dp,
                                        color = cellBorderColor,
                                    )
                                    .clickable { onSelectCell(rIdx, cIdx) }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = if (isNumericDisplay) Alignment.CenterEnd else Alignment.CenterStart,
                            ) {
                                Text(
                                    text = cellDisplay,
                                    fontSize = 13.5.sp,
                                    fontWeight = when {
                                        rIdx == 0 -> FontWeight.SemiBold
                                        cellInCycle || cellIsError -> FontWeight.SemiBold
                                        cellIsFormula -> FontWeight.Medium
                                        else -> FontWeight.Normal
                                    },
                                    color = when {
                                        cellInCycle || cellIsError -> palette.red
                                        cellIsFormula -> palette.blue
                                        else -> palette.ink
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpreadsheetStickyActionBar(
    palette: OrbitPalette,
    hairline: Color,
    busy: Boolean,
    chartOpen: Boolean,
    onExportXlsx: () -> Unit,
    onOpenInWps: () -> Unit,
    onToggleChart: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PrimaryPillButton(
            label = "导出 XLSX",
            enabled = !busy,
            palette = palette,
            onClick = onExportXlsx,
            modifier = Modifier.weight(1.1f),
        )
        TonalPillButton(
            label = "用外部文档应用打开",
            enabled = !busy,
            palette = palette,
            hairline = hairline,
            onClick = onOpenInWps,
            modifier = Modifier.weight(1f),
        )
        Surface(
            onClick = onToggleChart,
            shape = SolShapes.Pill,
            color = if (chartOpen) palette.blueContainer else palette.surfaceHigh,
            border = BorderStroke(
                0.5.dp,
                if (chartOpen) palette.blue.copy(alpha = 0.35f) else hairline,
            ),
            modifier = Modifier.height(44.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OfficeMiniIcon(
                    kind = OfficeIconKind.CHART,
                    color = if (chartOpen) palette.onBlueContainer else palette.ink2,
                    size = 15.dp,
                )
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("图表"),
                    fontSize = 13.5.sp,
                    fontWeight = if (chartOpen) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (chartOpen) palette.onBlueContainer else palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

// ================================================================================================
// 3-TYPE VECTOR CHART DRAWER (柱状图 / 折线图 / 饼图 — PURE COMPOSE CANVAS)
// ================================================================================================

private data class ChartSeriesData(
    val colIndex: Int,
    val name: String,
    val values: List<Double>,
)

private data class SheetChartModel(
    val categories: List<String>,
    val series: List<ChartSeriesData>,
)

private val CHART_SERIES_COLORS = listOf(
    Color(0xFF1A73E8),
    Color(0xFF059669),
    Color(0xFFD97706),
    Color(0xFF7C3AED),
    Color(0xFF0891B2),
    Color(0xFFE11D48),
)

@Composable
private fun SpreadsheetVectorChartDrawer(
    palette: OrbitPalette,
    hairline: Color,
    isDark: Boolean,
    engine: SolOpenOfficeEngine,
    grid: List<List<String>>,
    dagEval: DagEvalResult,
    chartType: SheetChartType,
    onSelectChartType: (SheetChartType) -> Unit,
    onExportChartPdf: () -> Unit,
) {
    val model = remember(grid, dagEval) { extractSheetChartModel(engine, grid, dagEval) }
    var selectedSeriesIdx by remember(model.series.size, chartType) {
        mutableIntStateOf(
            when {
                chartType == SheetChartType.PIE -> (model.series.lastIndex).coerceAtLeast(0)
                model.series.size > 1 -> -1
                else -> 0
            },
        )
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Chart Type Selector + Quiet PDF Vector Export
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(
                    shape = SolShapes.Pill,
                    color = palette.surfaceHigh,
                    border = BorderStroke(0.5.dp, hairline),
                    modifier = Modifier.height(34.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        SheetChartType.entries.forEach { type ->
                            val active = type == chartType
                            Surface(
                                onClick = { onSelectChartType(type) },
                                shape = SolShapes.Pill,
                                color = if (active) palette.surface else Color.Transparent,
                                shadowElevation = if (active && !isDark) 1.dp else 0.dp,
                            ) {
                                Text(
                                    text = type.labelZh,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (active) palette.ink else palette.ink2,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }

                if (chartType != SheetChartType.PIE && model.series.isNotEmpty()) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("导出 PDF"),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.blue,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(onClick = onExportChartPdf)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }

            if (model.categories.isEmpty() || model.series.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(110.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.surfaceHigh.copy(alpha = 0.5f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("暂无可绘制的数值列，请在表格中填入数字或公式"),
                        fontSize = 13.sp,
                        color = palette.ink3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else {
                // Clean Legend / Series Picker
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (chartType != SheetChartType.PIE && model.series.size > 1) {
                        val allChosen = selectedSeriesIdx < 0
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("全部系列"),
                            fontSize = 12.sp,
                            fontWeight = if (allChosen) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (allChosen) palette.blue else palette.ink3,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable { selectedSeriesIdx = -1 }
                                .padding(vertical = 2.dp),
                        )
                    }
                    model.series.forEachIndexed { idx, ser ->
                        val active = if (chartType == SheetChartType.PIE) {
                            selectedSeriesIdx == idx
                        } else {
                            selectedSeriesIdx < 0 || selectedSeriesIdx == idx
                        }
                        val seriesColor = CHART_SERIES_COLORS[idx % CHART_SERIES_COLORS.size]
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable { selectedSeriesIdx = idx }
                                .padding(vertical = 2.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (active) seriesColor else seriesColor.copy(alpha = 0.28f)),
                            )
                            Text(
                                text = ser.name,
                                fontSize = 12.sp,
                                fontWeight = if (selectedSeriesIdx == idx) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) palette.ink else palette.ink3,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                when (chartType) {
                    SheetChartType.BAR -> BarChartCanvasView(
                        model = model,
                        selectedSeriesIdx = selectedSeriesIdx,
                        palette = palette,
                        hairline = hairline,
                    )
                    SheetChartType.LINE -> LineChartCanvasView(
                        model = model,
                        selectedSeriesIdx = selectedSeriesIdx,
                        palette = palette,
                        hairline = hairline,
                    )
                    SheetChartType.PIE -> PieChartCanvasView(
                        model = model,
                        seriesIdx = selectedSeriesIdx.coerceIn(0, model.series.lastIndex),
                        palette = palette,
                    )
                }
            }
        }
    }
}

@Composable
private fun BarChartCanvasView(
    model: SheetChartModel,
    selectedSeriesIdx: Int,
    palette: OrbitPalette,
    hairline: Color,
) {
    val activeSeries = if (selectedSeriesIdx in model.series.indices) {
        listOf(selectedSeriesIdx to model.series[selectedSeriesIdx])
    } else {
        model.series.mapIndexed { idx, s -> idx to s }
    }
    val allValues = activeSeries.flatMap { it.second.values }
    val rawMax = allValues.maxOrNull() ?: 0.0
    val rawMin = allValues.minOrNull() ?: 0.0
    val chartMax = max(rawMax, 0.0).let { if (it <= 1e-9 && rawMin >= 0.0) 1.0 else it * 1.08 }
    val chartMin = min(rawMin, 0.0).let { if (it < 0.0) it * 1.08 else 0.0 }
    val span = (chartMax - chartMin).coerceAtLeast(1e-9)
    val baselineColor = palette.ink3.copy(alpha = 0.4f)

    val midVal = (chartMax + chartMin) / 2.0

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(
                modifier = Modifier
                    .width(44.dp)
                    .fillMaxHeight()
                    .padding(top = 6.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                Text(formatCompactAxisNumber(chartMax), fontSize = 10.sp, color = palette.ink3, maxLines = 1, softWrap = false)
                Text(formatCompactAxisNumber(midVal), fontSize = 10.sp, color = palette.ink3, maxLines = 1, softWrap = false)
                Text(formatCompactAxisNumber(chartMin), fontSize = 10.sp, color = palette.ink3, maxLines = 1, softWrap = false)
            }
            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                val topPad = 10.dp.toPx()
                val bottomPad = 6.dp.toPx()
                val drawH = (size.height - topPad - bottomPad).coerceAtLeast(24f)
                val zeroY = topPad + drawH * (chartMax / span).toFloat()
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)

                for (step in 0..2) {
                    val y = topPad + drawH * (step / 2f)
                    drawLine(hairline, Offset(0f, y), Offset(size.width, y), 1f, pathEffect = dash)
                }
                drawLine(baselineColor, Offset(0f, zeroY), Offset(size.width, zeroY), 1.2f)

                val catCount = model.categories.size.coerceAtLeast(1)
                val slotW = size.width / catCount.toFloat()
                val nSeries = activeSeries.size.coerceAtLeast(1)
                val groupPad = (slotW * 0.16f).coerceIn(4.dp.toPx(), 14.dp.toPx())
                val availW = (slotW - groupPad * 2f).coerceAtLeast(8f)
                val gap = if (nSeries > 1) 3.dp.toPx() else 0f
                val barW = ((availW - gap * (nSeries - 1)) / nSeries.toFloat()).coerceIn(6.dp.toPx(), 32.dp.toPx())
                val groupW = barW * nSeries + gap * (nSeries - 1)
                val radiusPx = 5.dp.toPx()

                for (catIdx in 0 until catCount) {
                    val startX = catIdx * slotW + (slotW - groupW) / 2f
                    activeSeries.forEachIndexed { localIdx, (origIdx, ser) ->
                        val v = ser.values.getOrElse(catIdx) { 0.0 }
                        val barY = topPad + drawH * ((chartMax - v) / span).toFloat()
                        val rectTop = min(zeroY, barY)
                        val rectH = if (abs(v) > 1e-12) max(abs(barY - zeroY), 3.dp.toPx()) else 0f
                        if (rectH > 0f) {
                            drawRoundRect(
                                color = CHART_SERIES_COLORS[origIdx % CHART_SERIES_COLORS.size],
                                topLeft = Offset(startX + localIdx * (barW + gap), rectTop),
                                size = Size(barW, rectH),
                                cornerRadius = CornerRadius(radiusPx, radiusPx),
                            )
                        }
                    }
                }
            }
        }

        // Value readout strip aligned with categories when single series or compact
        if (activeSeries.size == 1) {
            val vals = activeSeries.first().second.values
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 50.dp),
            ) {
                model.categories.indices.forEach { idx ->
                    val v = vals.getOrElse(idx) { 0.0 }
                    Text(
                        text = formatCompactAxisNumber(v),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.ink2,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth().padding(start = 50.dp)) {
            ChartCategoryAxisStrip(categories = model.categories, palette = palette)
        }
    }
}

@Composable
private fun LineChartCanvasView(
    model: SheetChartModel,
    selectedSeriesIdx: Int,
    palette: OrbitPalette,
    hairline: Color,
) {
    val activeSeries = if (selectedSeriesIdx in model.series.indices) {
        listOf(selectedSeriesIdx to model.series[selectedSeriesIdx])
    } else {
        model.series.mapIndexed { idx, s -> idx to s }
    }
    val allValues = activeSeries.flatMap { it.second.values }
    val rawMax = allValues.maxOrNull() ?: 0.0
    val rawMin = allValues.minOrNull() ?: 0.0
    val chartMax = max(rawMax, 0.0).let { if (it <= 1e-9 && rawMin >= 0.0) 1.0 else it * 1.1 }
    val chartMin = min(rawMin, 0.0).let { if (it < 0.0) it * 1.1 else 0.0 }
    val span = (chartMax - chartMin).coerceAtLeast(1e-9)
    val baselineColor = palette.ink3.copy(alpha = 0.4f)
    val nodeCoreColor = palette.surface
    val midVal = (chartMax + chartMin) / 2.0

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(
                modifier = Modifier
                    .width(44.dp)
                    .fillMaxHeight()
                    .padding(top = 6.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                Text(formatCompactAxisNumber(chartMax), fontSize = 10.sp, color = palette.ink3, maxLines = 1, softWrap = false)
                Text(formatCompactAxisNumber(midVal), fontSize = 10.sp, color = palette.ink3, maxLines = 1, softWrap = false)
                Text(formatCompactAxisNumber(chartMin), fontSize = 10.sp, color = palette.ink3, maxLines = 1, softWrap = false)
            }
            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                val topPad = 12.dp.toPx()
                val bottomPad = 8.dp.toPx()
                val drawH = (size.height - topPad - bottomPad).coerceAtLeast(24f)
                val zeroY = topPad + drawH * (chartMax / span).toFloat()
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)

                for (step in 0..2) {
                    val y = topPad + drawH * (step / 2f)
                    drawLine(hairline, Offset(0f, y), Offset(size.width, y), 1f, pathEffect = dash)
                }
                drawLine(baselineColor, Offset(0f, zeroY), Offset(size.width, zeroY), 1.2f)

                val catCount = model.categories.size.coerceAtLeast(1)
                val slotW = size.width / catCount.toFloat()
                val lineStroke = Stroke(
                    width = 2.4.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val nodeRadius = 4.dp.toPx()
                val nodeStroke = Stroke(width = 2.dp.toPx())

                activeSeries.forEach { (origIdx, ser) ->
                    val color = CHART_SERIES_COLORS[origIdx % CHART_SERIES_COLORS.size]
                    val pts = (0 until catCount).map { catIdx ->
                        val v = ser.values.getOrElse(catIdx) { 0.0 }
                        val x = catIdx * slotW + slotW / 2f
                        val y = topPad + drawH * ((chartMax - v) / span).toFloat()
                        Offset(x, y)
                    }
                    if (pts.isNotEmpty()) {
                        val linePath = Path().apply {
                            moveTo(pts.first().x, pts.first().y)
                            for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
                        }
                        if (activeSeries.size == 1 && pts.size >= 2) {
                            val areaPath = Path().apply {
                                moveTo(pts.first().x, zeroY)
                                pts.forEach { pt -> lineTo(pt.x, pt.y) }
                                lineTo(pts.last().x, zeroY)
                                close()
                            }
                            drawPath(
                                path = areaPath,
                                brush = Brush.verticalGradient(
                                    colors = listOf(color.copy(alpha = 0.20f), color.copy(alpha = 0.01f)),
                                    startY = topPad,
                                    endY = zeroY,
                                ),
                            )
                        }
                        drawPath(linePath, color = color, style = lineStroke)
                        pts.forEach { pt ->
                            drawCircle(color = nodeCoreColor, radius = nodeRadius, center = pt)
                            drawCircle(color = color, radius = nodeRadius, center = pt, style = nodeStroke)
                        }
                    }
                }
            }
        }

        if (activeSeries.size == 1) {
            val vals = activeSeries.first().second.values
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 50.dp),
            ) {
                model.categories.indices.forEach { idx ->
                    val v = vals.getOrElse(idx) { 0.0 }
                    Text(
                        text = formatCompactAxisNumber(v),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.ink2,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth().padding(start = 50.dp)) {
            ChartCategoryAxisStrip(categories = model.categories, palette = palette)
        }
    }
}

@Composable
private fun PieChartCanvasView(
    model: SheetChartModel,
    seriesIdx: Int,
    palette: OrbitPalette,
) {
    val ser = model.series.getOrElse(seriesIdx) { return }
    val slices = model.categories.mapIndexed { idx, label ->
        Triple(label, max(ser.values.getOrElse(idx) { 0.0 }, 0.0), CHART_SERIES_COLORS[idx % CHART_SERIES_COLORS.size])
    }.filter { it.second > 1e-12 }
    val total = slices.sumOf { it.second }

    if (slices.isEmpty() || total <= 1e-12) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("所选列暂无正数可用于饼图占比展示"),
                fontSize = 12.5.sp,
                color = palette.ink3,
            )
        }
        return
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // Sleek Donut Pie Vector Canvas
        Box(
            modifier = Modifier.size(144.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val ringWidth = 24.dp.toPx()
                val inset = ringWidth / 2f + 2.dp.toPx()
                val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
                val topLeft = Offset(inset, inset)
                val gapDeg = if (slices.size > 1) 2.2f else 0f
                var startAngle = -90f
                slices.forEach { (_, value, color) ->
                    val sweep = ((value / total) * 360.0).toFloat()
                    val drawSweep = (sweep - gapDeg).coerceAtLeast(1f)
                    drawArc(
                        color = color,
                        startAngle = startAngle,
                        sweepAngle = drawSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = ringWidth, cap = StrokeCap.Butt),
                    )
                    startAngle += sweep
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = formatChartNumber(total),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.ink,
                    maxLines = 1,
                )
                Text(
                    text = ser.name,
                    fontSize = 11.5.sp,
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Clean Proportional Legend
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            slices.take(6).forEach { (label, value, color) ->
                val pct = (value / total) * 100.0
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(color),
                        )
                        Text(
                            text = label,
                            fontSize = 12.5.sp,
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = String.format(Locale.US, "%.1f%%", pct),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = palette.ink2,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChartCategoryAxisStrip(
    categories: List<String>,
    palette: OrbitPalette,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        categories.forEach { label ->
            Text(
                text = label,
                fontSize = 11.5.sp,
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 2.dp),
            )
        }
    }
}

private fun extractSheetChartModel(
    engine: SolOpenOfficeEngine,
    grid: List<List<String>>,
    dagEval: DagEvalResult,
): SheetChartModel {
    if (grid.size < 2) return SheetChartModel(emptyList(), emptyList())
    val lastFirstCell = dagEval.valueAt(grid.lastIndex, 0).trim()
    val excludeLastSummary = grid.size >= 3 && (
        lastFirstCell.contains("总计") ||
            lastFirstCell.contains("合计") ||
            lastFirstCell.contains("汇总") ||
            lastFirstCell.equals("total", ignoreCase = true) ||
            lastFirstCell.equals("sum", ignoreCase = true)
        )
    val endRowExclusive = if (excludeLastSummary) grid.size - 1 else grid.size
    val dataRowIndices = (1 until endRowExclusive).take(10)
    if (dataRowIndices.isEmpty()) return SheetChartModel(emptyList(), emptyList())

    val colCount = (grid.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
    val categories = dataRowIndices.map { r ->
        dagEval.valueAt(r, 0).trim().ifBlank { "第${r + 1}行" }
    }

    fun parseNumeric(raw: String): Double? {
        val t = raw.trim().replace(",", "")
        if (t.isEmpty() || t.startsWith("#")) return null
        if (t.endsWith("%")) {
            return t.dropLast(1).toDoubleOrNull()?.takeIf { it.isFinite() }?.div(100.0)
        }
        return t.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    val startCol = if (colCount > 1) 1 else 0
    val series = mutableListOf<ChartSeriesData>()
    for (c in startCol until colCount) {
        if (series.size >= 6) break
        var validCount = 0
        val vals = dataRowIndices.map { r ->
            val parsed = parseNumeric(dagEval.valueAt(r, c))
            if (parsed != null) {
                validCount++
                parsed
            } else {
                0.0
            }
        }
        if (validCount > 0) {
            val header = grid.firstOrNull()?.getOrNull(c)?.trim().orEmpty()
                .ifBlank { "列 ${engine.colIndexToLetters(c)}" }
            series.add(ChartSeriesData(colIndex = c, name = header, values = vals))
        }
    }
    return SheetChartModel(categories = categories, series = series)
}

// ================================================================================================
// TAB 2: SLIDES — APPLE KEYNOTE FEEL (16:9 CANVAS + THUMBNAIL STRIP + 5-DOT THEME SWATCHES)
// ================================================================================================

@Composable
private fun SlidesTabCanvas(
    palette: OrbitPalette,
    hairline: Color,
    isDark: Boolean,
    deckTitle: String,
    onDeckTitleChange: (String) -> Unit,
    slides: List<SlideItem>,
    activeIndex: Int,
    selectedTheme: PptThemeStyle,
    onSelectTheme: (PptThemeStyle) -> Unit,
    onSelectSlide: (Int) -> Unit,
    onAddSlide: () -> Unit,
    onDeleteSlide: () -> Unit,
    onUpdateActiveSlide: (SlideItem) -> Unit,
    onAskAiSlide: () -> Unit,
) {
    val activeSlide = slides.getOrElse(activeIndex) { SlideItem("幻灯片 1", emptyList()) }
    val bulletsText = remember(activeIndex, activeSlide.bullets) {
        activeSlide.bullets.joinToString("\n")
    }
    val themeBg = remember(selectedTheme) { parseHexColor(selectedTheme.bgHex, Color(0xFFF8FAFC)) }
    val themeAccent = remember(selectedTheme) { parseHexColor(selectedTheme.accentHex, Color(0xFF1A73E8)) }
    val themeTitle = remember(selectedTheme) { parseHexColor(selectedTheme.titleHex, Color(0xFF0F172A)) }
    val themeBody = remember(selectedTheme) { parseHexColor(selectedTheme.bodyHex, Color(0xFF334155)) }
    val themeFooter = remember(selectedTheme) { parseHexColor(selectedTheme.footerHex, Color(0xFF64748B)) }

    // 1. Front-and-Center 16:9 Live Slide Canvas
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = themeBg,
        shadowElevation = if (isDark) 2.dp else 6.dp,
        border = BorderStroke(0.5.dp, themeAccent.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(themeAccent),
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (activeIndex == 0) {
                    Box(
                        modifier = Modifier
                            .width(3.5.dp)
                            .fillMaxHeight(0.78f)
                            .clip(RoundedCornerShape(2.dp))
                            .background(themeAccent),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = activeSlide.title.ifBlank { "未命名幻灯片" },
                        fontSize = if (activeIndex == 0) 18.sp else 16.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.Bold,
                        color = themeTitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val nonBlankBullets = activeSlide.bullets.filter { it.isNotBlank() }
                    val bulletFont = if (nonBlankBullets.size > 4) 10.5.sp else 12.sp
                    val bulletLineH = if (nonBlankBullets.size > 4) 14.sp else 17.sp
                    val bulletGap = if (nonBlankBullets.size > 4) 3.dp else 6.dp
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(bulletGap),
                    ) {
                        nonBlankBullets.forEach { bullet ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .padding(top = if (nonBlankBullets.size > 4) 5.dp else 6.dp)
                                        .size(if (nonBlankBullets.size > 4) 4.dp else 5.dp)
                                        .clip(CircleShape)
                                        .background(themeAccent),
                                )
                                Text(
                                    text = bullet,
                                    fontSize = bulletFont,
                                    lineHeight = bulletLineH,
                                    color = themeBody,
                                    maxLines = if (nonBlankBullets.size > 5) 1 else 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = deckTitle.ifBlank { "Sol 演示文稿" },
                    fontSize = 11.5.sp,
                    color = themeFooter,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${activeIndex + 1} / ${slides.size}",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = themeFooter,
                )
            }
        }
    }

    // 2. Clean 16:9 Slide Thumbnail Strip Underneath (+ 新建页)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        slides.forEachIndexed { idx, slide ->
            val selected = idx == activeIndex
            Surface(
                onClick = { onSelectSlide(idx) },
                shape = RoundedCornerShape(10.dp),
                color = themeBg,
                border = BorderStroke(
                    width = if (selected) 1.8.dp else 0.5.dp,
                    color = if (selected) palette.blue else hairline,
                ),
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(16f / 9f),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.5.dp)
                            .background(themeAccent),
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 7.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = slide.title.ifBlank { "第 ${idx + 1} 页" },
                            fontSize = 11.sp,
                            lineHeight = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = themeTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${idx + 1}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = themeFooter,
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
            }
        }

        // + 新建页 Thumbnail Card
        Surface(
            onClick = onAddSlide,
            shape = RoundedCornerShape(10.dp),
            color = palette.surfaceHigh.copy(alpha = 0.7f),
            border = BorderStroke(0.5.dp, hairline),
            modifier = Modifier
                .width(96.dp)
                .aspectRatio(16f / 9f),
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                OfficeMiniIcon(kind = OfficeIconKind.PLUS, color = palette.blue, size = 16.dp)
                Spacer(Modifier.height(3.dp))
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("新建页"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.ink2,
                )
            }
        }
    }

    // 3. Sleek 5-Dot Visual Theme Swatch Row (Zero Noisy Tag Pills!)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("主题"),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = palette.ink2,
            )
            PptThemeStyle.entries.forEach { theme ->
                val isSelected = theme == selectedTheme
                val swatchBg = parseHexColor(theme.bgHex, Color.White)
                val swatchAccent = parseHexColor(theme.accentHex, palette.blue)
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .border(
                            width = if (isSelected) 2.dp else 0.5.dp,
                            color = if (isSelected) swatchAccent else hairline,
                            shape = CircleShape,
                        )
                        .clickable { onSelectTheme(theme) }
                        .padding(3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(swatchBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(swatchAccent),
                        )
                    }
                }
            }
        }
        Text(
            text = selectedTheme.labelZh,
            fontSize = 13.sp,
            color = palette.ink3,
            maxLines = 1,
        )
    }

    // 4. Clean Unified Slide Content Editor Card
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (activeSlide.title.isEmpty()) {
                        Text(
                            text = "第 ${activeIndex + 1} 页标题",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.ink3.copy(alpha = 0.55f),
                        )
                    }
                    BasicTextField(
                        value = activeSlide.title,
                        onValueChange = { onUpdateActiveSlide(activeSlide.copy(title = it)) },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.ink,
                        ),
                        cursorBrush = SolidColor(palette.blue),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (slides.size > 1) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("删除"),
                        fontSize = 12.5.sp,
                        color = palette.ink3,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(onClick = onDeleteSlide)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            HairlineDivider(hairline)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 84.dp),
            ) {
                if (bulletsText.isEmpty()) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("每行输入一条演示要点..."),
                        fontSize = 14.5.sp,
                        lineHeight = 22.sp,
                        color = palette.ink3.copy(alpha = 0.55f),
                    )
                }
                BasicTextField(
                    value = bulletsText,
                    onValueChange = { raw ->
                        val list = raw.replace("\r\n", "\n").split('\n')
                        onUpdateActiveSlide(activeSlide.copy(bullets = list))
                    },
                    textStyle = TextStyle(
                        fontSize = 14.5.sp,
                        lineHeight = 22.sp,
                        color = palette.ink,
                    ),
                    cursorBrush = SolidColor(palette.blue),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp),
                )
            }

            HairlineDivider(hairline)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (deckTitle.isEmpty()) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("文稿总标题"),
                            fontSize = 13.sp,
                            color = palette.ink3.copy(alpha = 0.55f),
                        )
                    }
                    BasicTextField(
                        value = deckTitle,
                        onValueChange = onDeckTitleChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 13.sp,
                            color = palette.ink2,
                        ),
                        cursorBrush = SolidColor(palette.blue),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("AI 优化"),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.blue,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .clickable(onClick = onAskAiSlide)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun SlidesStickyActionBar(
    palette: OrbitPalette,
    hairline: Color,
    busy: Boolean,
    onExportPptx: () -> Unit,
    onOpenInWps: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PrimaryPillButton(
            label = "导出 PPTX",
            enabled = !busy,
            palette = palette,
            onClick = onExportPptx,
            modifier = Modifier.weight(1.1f),
        )
        TonalPillButton(
            label = "用外部文档应用打开",
            enabled = !busy,
            palette = palette,
            hairline = hairline,
            onClick = onOpenInWps,
            modifier = Modifier.weight(1f),
        )
    }
}

// ================================================================================================
// INTEGRATED CALM PDF PREVIEW & RECENT LIBRARY OVERLAY
// ================================================================================================

@Composable
private fun PdfAndLibraryOverlayContent(
    palette: OrbitPalette,
    hairline: Color,
    engine: SolOpenOfficeEngine,
    savedDocs: List<OfficeDocMeta>,
    selectedPdfFile: File?,
    pdfCurrentPage: Int,
    onBack: () -> Unit,
    onSelectPdfFile: (File) -> Unit,
    onChangePdfPage: (Int) -> Unit,
    onAskAiSummarizePdf: (File, Int, Int) -> Unit,
    onOpenDocLocally: (OfficeDocMeta) -> Unit,
    onOpenDocInWps: (OfficeDocMeta) -> Unit,
    onDeleteDoc: (OfficeDocMeta) -> Unit,
    onResetDrafts: () -> Unit = {},
) {
    val pdfDocs = remember(savedDocs) { savedDocs.filter { it.kind == OfficeDocKind.PDF } }
    val activePdf = selectedPdfFile?.takeIf { it.exists() } ?: pdfDocs.firstOrNull()?.file

    var pdfHandle by remember(activePdf?.absolutePath, activePdf?.lastModified()) {
        mutableStateOf<SafePdfViewerHandle?>(null)
    }
    var renderedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var renderingPdf by remember { mutableStateOf(false) }

    // Open & close PdfRenderer strictly on the dedicated single-thread IO dispatcher (zero Main-thread disk I/O).
    LaunchedEffect(activePdf?.absolutePath, activePdf?.lastModified()) {
        renderedBitmap = null
        if (activePdf == null) {
            pdfHandle = null
            renderingPdf = false
            return@LaunchedEffect
        }
        renderingPdf = true
        val opened = withContext(NonCancellable + pdfRendererDispatcher) {
            SafePdfViewerHandle.openOnWorkerThread(activePdf)
        }
        try {
            if (!isActive) return@LaunchedEffect
            pdfHandle = opened
            if (opened.pageCount <= 0) {
                renderingPdf = false
            }
            awaitCancellation()
        } finally {
            if (pdfHandle === opened) {
                pdfHandle = null
            }
            withContext(NonCancellable + pdfRendererDispatcher) {
                opened.closeOnWorkerThread()
            }
        }
    }

    val currentPdfHandle = pdfHandle
    val pageCount = currentPdfHandle?.pageCount ?: 0
    val safePage = if (pageCount > 0) pdfCurrentPage.coerceIn(0, pageCount - 1) else 0

    LaunchedEffect(currentPdfHandle, safePage) {
        if (currentPdfHandle == null || currentPdfHandle.pageCount <= 0) {
            renderedBitmap = null
            if (activePdf == null || currentPdfHandle != null) {
                renderingPdf = false
            }
            return@LaunchedEffect
        }
        renderingPdf = true
        renderedBitmap = currentPdfHandle.renderPage(safePage, targetWidthPx = 1080)
        renderingPdf = false
    }

    // Calm Back Header
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .clip(SolShapes.Pill)
                .clickable(onClick = onBack)
                .padding(end = 8.dp, top = 4.dp, bottom = 4.dp),
        ) {
            OfficeMiniIcon(kind = OfficeIconKind.BACK, color = palette.blue, size = 16.dp)
            Text(
                text = ai.sol.next.i18n.SolLabels.show("返回创作台"),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = palette.blue,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (activePdf != null && pageCount > 0) {
                Text(
                    text = "第 ${safePage + 1} / $pageCount 页",
                    fontSize = 12.5.sp,
                    color = palette.ink3,
                )
            }
            Text(
                text = ai.sol.next.i18n.SolLabels.show("重置草稿"),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.ink2,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(palette.surfaceHigh)
                    .clickable(onClick = onResetDrafts)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }

    // PDF Reader Card
    if (activePdf != null) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, hairline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = activePdf.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                val pdfOpenError = currentPdfHandle?.openError
                if (pdfOpenError != null) {
                    Text(
                        text = "无法渲染该 PDF：$pdfOpenError",
                        fontSize = 13.sp,
                        color = palette.red,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 240.dp, max = 420.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.surfaceHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = renderedBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "${activePdf.name} 第 ${safePage + 1} 页",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(6.dp),
                            )
                        } else if (renderingPdf) {
                            CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.dp)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("上一页"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (safePage > 0) palette.ink else palette.ink3.copy(alpha = 0.4f),
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable(enabled = safePage > 0) { onChangePdfPage(safePage - 1) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("下一页"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (safePage + 1 < pageCount) palette.ink else palette.ink3.copy(alpha = 0.4f),
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable(enabled = safePage + 1 < pageCount) { onChangePdfPage(safePage + 1) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("AI 总结本页"),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.blue,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable { onAskAiSummarizePdf(activePdf, safePage, pageCount.coerceAtLeast(1)) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }

    // Recent Documents List
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "本地文档库（${savedDocs.size}）",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.ink,
        )
        if (savedDocs.isEmpty()) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("暂无本地归档文档，导出或导入后会自动显示在这里。"),
                fontSize = 13.sp,
                color = palette.ink3,
            )
        } else {
            val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.surface,
                border = BorderStroke(0.5.dp, hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    savedDocs.take(30).forEachIndexed { idx, doc ->
                        if (idx > 0) HairlineDivider(hairline)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (doc.kind == OfficeDocKind.PDF) {
                                        onSelectPdfFile(doc.file)
                                    } else {
                                        onOpenDocLocally(doc)
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = doc.name,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${doc.kind.ext.uppercase(Locale.ROOT)} · ${engine.formatFileSize(doc.sizeBytes)} · ${timeFmt.format(Date(doc.lastModified))}",
                                    fontSize = 12.sp,
                                    color = palette.ink3,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("文档工坊"),
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.blue,
                                    modifier = Modifier
                                        .clip(SolShapes.Pill)
                                        .clickable { onOpenDocInWps(doc) }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("删除"),
                                    fontSize = 12.5.sp,
                                    color = palette.ink3,
                                    modifier = Modifier
                                        .clip(SolShapes.Pill)
                                        .clickable { onDeleteDoc(doc) }
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ================================================================================================
// HELPERS
// ================================================================================================

private fun formatChartNumber(v: Double): String {
    if (!v.isFinite()) return "0"
    val clean = if (abs(v) < 1e-12) 0.0 else v
    return when {
        abs(clean) >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", clean / 1_000_000.0)
        abs(clean) >= 10_000.0 -> String.format(Locale.US, "%.1fk", clean / 1_000.0)
        abs(clean - round(clean)) < 1e-6 -> round(clean).toLong().toString()
        else -> String.format(Locale.US, "%.2f", clean).trimEnd('0').trimEnd('.')
    }
}

private fun parseHexColor(hex: String, fallback: Color): Color = runCatching {
    val clean = hex.trim().removePrefix("#")
    val rgb = clean.toLong(16) and 0xFFFFFFL
    Color(0xFF000000L or rgb)
}.getOrDefault(fallback)

private data class WordStats(
    val wordCount: Int,
    val charCount: Int,
    val lineCount: Int,
)

private fun computeWordStats(text: String): WordStats {
    val nonWs = text.count { !it.isWhitespace() }
    val cjkCount = text.count { ch ->
        val code = ch.code
        (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF) || (code in 0xF900..0xFAFF)
    }
    val latinWords = LATIN_WORD_REGEX.findAll(text).count()
    val lines = if (text.isEmpty()) 0 else text.split('\n').size
    return WordStats(
        wordCount = cjkCount + latinWords,
        charCount = nonWs,
        lineCount = lines,
    )
}

private val LATIN_WORD_REGEX = Regex("""[A-Za-z0-9_]+""")
