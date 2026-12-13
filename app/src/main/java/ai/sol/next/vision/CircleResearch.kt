package ai.sol.next.vision

import ai.sol.next.SolNextApp
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The caller owns this already-confirmed crop. Never request a screenshot or use a remote vision sidecar here. */
object CircleResearch {
    suspend fun inspect(
        app: SolNextApp, crop: Bitmap, query: String, evidence: String,
        onSummary: (String) -> Unit = {}, onLocalOnly: (String) -> Unit = {}
    ): String {
        val account = app.auth.account.value?.uid
        var summary = ""
        var localOnly = true
        val prompt = withContext(Dispatchers.Default) {
            val valid = !crop.isRecycled && crop.width >= 8 && crop.height >= 8
            val sample = if (valid) sampleCrop(crop) else ""
            val lang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value).code
            CircleLookup.inspect(
                query = query, evidence = evidence, lang = lang, sample = sample,
                onReport = { text, blocked -> summary = text; localOnly = blocked || !valid },
                read = {
                    if (!valid) null else SolVisionEngine.analyzeOcrBoxes(
                        crop, maxSide = 1280, highRecall = true,
                        enableCjkExtraScripts = lang.startsWith("ja") || lang.startsWith("ko")
                    ).first.sortedByDescending { box ->
                        // Prefer prominent lettering near the centre of this crop, not the whole display.
                        val area = (box.rightNorm - box.leftNorm) * (box.bottomNorm - box.topNorm)
                        area / (1.0 + (kotlin.math.abs(box.xNorm-500) + kotlin.math.abs(box.yNorm-500)) / 720.0)
                    }.map { it.text }
                },
                scene = {
                    if (!valid) null else {
                        val report = SolOnDeviceVisionCortex.analyzeFullCortex(
                            crop, includeBarcodes = false, timeoutMs = 1_050L
                        )
                        CircleScene(
                            tags = report.sceneTags.sortedByDescending { it.confidencePct }.take(8).map {
                                CircleTag(it.labelEn, it.labelZh, it.confidencePct)
                            },
                            objects = report.objects.filter { it.category != "前景主体" }.take(4).map {
                                CircleTag(it.category, "", it.confidencePct)
                            },
                            hasFace = report.faces.isNotEmpty()
                        )
                    }
                },
                describe = { if (valid) SolSystemCaption.describe(app, crop) else null },
                search = { words ->
                    if (!valid || account != app.auth.account.value?.uid) emptyList()
                    else app.deepResearch.quickWebSearch(words, maxResults = 6)
                }
            )
        }
        currentCoroutineContext().ensureActive()
        if (account != app.auth.account.value?.uid) return ""
        // Always call UI hooks in the original caller context, never in the worker pool.
        onSummary(summary)
        if (localOnly) onLocalOnly(summary)
        return prompt
    }

    /** Tiny crop-only colour sample for text models without a usable label or caption runtime.
     * Never put this in a search term. Transparent pixels from a freehand mask are excluded. */
    private fun sampleCrop(crop: Bitmap): String {
        val size = "${crop.width} × ${crop.height} px"
        return try {
            val small = Bitmap.createScaledBitmap(crop, minOf(32,crop.width),minOf(32,crop.height),true)
            try {
                val raster = if (small.config == Bitmap.Config.HARDWARE)
                    small.copy(Bitmap.Config.ARGB_8888,false) ?: return size else small
                try {
                    val pixels = IntArray(raster.width*raster.height)
                    raster.getPixels(pixels,0,raster.width,0,0,raster.width,raster.height)
                    val swatches = dominantColours(pixels)
                    if (swatches.isBlank()) size else "$size · 近似色样 $swatches"
                } finally { if (raster !== small && raster !== crop) raster.recycle() }
            } finally { if (small !== crop) small.recycle() }
        } catch (_: Exception) { size } catch (_: OutOfMemoryError) { size }
    }

    internal fun dominantColours(pixels: IntArray): String {
        val bins = linkedMapOf<Int,IntArray>()
        var visible = 0
        for (pixel in pixels) {
            if ((pixel ushr 24) < 160) continue
            visible++
            val bin = bins.getOrPut(pixel and 0x00E0E0E0) { IntArray(4) }
            bin[0]++
            for (i in 1..3) bin[i] += (pixel ushr (24 - i*8)) and 255
        }
        return bins.values.sortedByDescending { it[0] }.take(2).filter { it[0]*100 >= visible*5 }
            .joinToString(" · ") { bin ->
                val rgb = (1..3).joinToString("") { (bin[it]/bin[0]).toString(16).padStart(2,'0') }
                "#$rgb ${bin[0]*100/visible}%"
            }
    }
}
