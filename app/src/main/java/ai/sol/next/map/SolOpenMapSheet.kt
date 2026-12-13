/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v10.0 Native Compose Canvas Quadtree Navigation Map)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.map

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.graphics.Bitmap
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private const val MIN_MAP_ZOOM = 2.5
private const val MAX_MAP_ZOOM = 18.2
private const val DEFAULT_MAP_ZOOM = 12.6

/**
 * Calibrated inverted-luminance, 180-degree hue-preserving ColorMatrix for instant zero-latency
 * GPU night navigation over standard daytime tiles (maps white land to deep midnight slate #111620
 * while keeping water blue, parks emerald, and highways amber).
 */
private val NIGHT_NAVIGATION_COLOR_MATRIX = ColorMatrix(
    floatArrayOf(
        0.4707f, -1.1726f, -0.1181f, 0f, 225.675f,
        -0.3493f, -0.3526f, -0.1181f, 0f, 230.775f,
        -0.3493f, -1.1726f, 0.7019f, 0f, 240.975f,
        0f, 0f, 0f, 1f, 0f,
    ),
)

private val SCALE_BAR_METERS_STEPS = intArrayOf(
    10, 20, 50, 100, 200, 500,
    1_000, 2_000, 5_000, 10_000, 20_000, 50_000,
    100_000, 200_000, 500_000, 1_000_000, 2_000_000,
)

private class CameraControllerHolder {
    var flyJob: Job? = null
    var lastPanNs: Long = 0L
    var emaVx: Double = 0.0
    var emaVy: Double = 0.0
}

/**
 * Sol Native Pure-Kotlin + Compose Canvas GPU-Accelerated Quadtree Slippy-Tile Navigation Map.
 * - Full-bleed edge-to-edge interactive Compose Canvas with 2-level L1/L2 tile caching & parent-tile fallback
 * - Real-time Hardware ColorMatrix Night Filter for instant glare-free dark navigation
 * - Uncrowded flagship Apple-Maps / Amap floating chrome: top search bar, right minimal control stack,
 *   dynamic metric scale bar, compact layer/cache modal popover, and collapsible bottom navigation card
 */
@Composable
fun SolOpenMapSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
) {
    val engine = remember(app) { SolOpenMapEngine.get(app) }
    val state by engine.state.collectAsState()
    val tileFrameVersion by engine.tileFrameVersion.collectAsState()

    val effectiveDark = state.nightMode
    val palette = rememberOrbitPalette(effectiveDark)
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()

    // Scale 256px slippy tiles cleanly for high-DPI screens so street labels remain crisp & readable
    val tileBasePx = remember(density.density) {
        (SolOpenMapEngine.TILE_SIZE_PX * density.density.coerceIn(1.0f, 2.25f)).toDouble()
    }

    var queryDraft by remember { mutableStateOf("") }
    var lastOnlineQuery by remember { mutableStateOf("") }
    var instantOfflineMatches by remember { mutableStateOf<List<MapPlace>>(emptyList()) }
    var showSearchDropdown by remember { mutableStateOf(false) }
    var showSettingsPopover by remember { mutableStateOf(false) }
    var stepsExpanded by remember { mutableStateOf(false) }
    var recenterSeq by remember { mutableIntStateOf(0) }
    var recentPlace by remember { mutableStateOf<MapPlace?>(null) }

    // Continuous Web Mercator camera state
    val cameraLatState = remember { mutableDoubleStateOf(state.selectedPlace?.lat ?: state.myLat) }
    val cameraLonState = remember { mutableDoubleStateOf(state.selectedPlace?.lon ?: state.myLon) }
    val cameraZoomState = remember { mutableDoubleStateOf(DEFAULT_MAP_ZOOM) }
    val viewportSizeState = remember { mutableStateOf(IntSize.Zero) }
    val cameraHolder = remember { CameraControllerHolder() }
    val flyProgress = remember { Animatable(1f) }

    // Bounded LruCache prevents unbounded Bitmap -> ImageBitmap retention across long pans
    val imageBitmapCache = remember { LruCache<Bitmap, ImageBitmap>(160) }
    val routePath = remember { Path() }
    val pinPath = remember { Path() }

    val quickJumpCities = remember(engine) { engine.quickJumpPlaces() }

    val locationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        engine.refreshMyLocation()
        recenterSeq++
    }

    // Sync initial night mode with app theme unless manually overridden
    LaunchedEffect(engine, isDark) {
        engine.syncThemeDarkMode(isDark)
    }

    // Best-effort silent GPS & disk cache stats refresh on open
    LaunchedEffect(engine) {
        engine.refreshTileCacheStats()
        if (engine.hasLocationPermission() && !state.hasGpsFix) {
            engine.refreshMyLocation()
        }
    }

    // Smooth spring-animated camera fly-to interpolating in Mercator world space
    fun flyTo(targetLat: Double, targetLon: Double, targetZoom: Double) {
        val clampedZoom = targetZoom.coerceIn(MIN_MAP_ZOOM, MAX_MAP_ZOOM)
        val clampedLat = targetLat.coerceIn(SolOpenMapEngine.MIN_MERCATOR_LAT, SolOpenMapEngine.MAX_MERCATOR_LAT)
        val wrappedLon = SolOpenMapEngine.wrapLon(targetLon)

        cameraHolder.flyJob?.cancel()
        cameraHolder.flyJob = scope.launch {
            val startLat = cameraLatState.doubleValue
            val startLon = cameraLonState.doubleValue
            val startZoom = cameraZoomState.doubleValue

            val (startMx, startMy) = SolOpenMapEngine.latLonToTileDouble(startLat, startLon, 0.0)
            val (rawEndMx, endMy) = SolOpenMapEngine.latLonToTileDouble(clampedLat, wrappedLon, 0.0)
            // Shortest horizontal wrap around world seam
            var deltaMx = rawEndMx - startMx
            if (deltaMx > 0.5) deltaMx -= 1.0
            if (deltaMx < -0.5) deltaMx += 1.0

            flyProgress.snapTo(0f)
            flyProgress.animateTo(
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.86f, stiffness = 210f),
            ) {
                val t = value.toDouble().coerceIn(0.0, 1.0)
                val mx = (startMx + deltaMx * t).let { ((it % 1.0) + 1.0) % 1.0 }
                val my = (startMy + (endMy - startMy) * t).coerceIn(0.0, 1.0)
                val (latNow, lonNow) = SolOpenMapEngine.tileToLatLon(mx, my, 0.0)
                cameraLatState.doubleValue = latNow
                cameraLonState.doubleValue = lonNow
                cameraZoomState.doubleValue = (startZoom + (clampedZoom - startZoom) * t)
                    .coerceIn(MIN_MAP_ZOOM, MAX_MAP_ZOOM)
            }

            // Warm adjacent tiles right around landing position
            val iz = floor(cameraZoomState.doubleValue).toInt().coerceIn(2, 18)
            val (cx, cy) = SolOpenMapEngine.latLonToTileDouble(
                cameraLatState.doubleValue,
                cameraLonState.doubleValue,
                iz,
            )
            engine.prefetchAdjacentTiles(state.activeLayer.id, cx, cy, iz, 0.0, 0.0)
        }
    }

    fun fitRouteBounds(route: NavRoute) {
        val vp = viewportSizeState.value
        val w = if (vp.width > 100) vp.width.toDouble() else 1080.0
        val h = if (vp.height > 100) vp.height.toDouble() else 2100.0
        val pts = route.polylineCoords
        if (pts.isEmpty()) return

        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLon = Double.POSITIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY
        for ((la, lo) in pts) {
            if (la < minLat) minLat = la
            if (la > maxLat) maxLat = la
            if (lo < minLon) minLon = lo
            if (lo > maxLon) maxLon = lo
        }
        val centerLat = (minLat + maxLat) * 0.5
        val centerLon = (minLon + maxLon) * 0.5

        // Reserve clear visual headroom for floating top search bar & bottom navigation card
        val usableW = w * 0.72
        val usableH = h * 0.44
        var bestZoom = 15.0
        for (zInt in 16 downTo 3) {
            val zD = zInt.toDouble()
            val (x1, y1) = SolOpenMapEngine.latLonToTileDouble(maxLat, minLon, zD)
            val (x2, y2) = SolOpenMapEngine.latLonToTileDouble(minLat, maxLon, zD)
            val spanX = abs(x2 - x1) * tileBasePx
            val spanY = abs(y2 - y1) * tileBasePx
            bestZoom = zD
            if (spanX <= usableW && spanY <= usableH) {
                break
            }
        }
        // Shift visual center slightly south so route sits cleanly above the bottom card
        val (_, cMy) = SolOpenMapEngine.latLonToTileDouble(centerLat, centerLon, bestZoom)
        val offsetTilesY = (h * 0.08) / tileBasePx
        val (shiftedLat, _) = SolOpenMapEngine.tileToLatLon(0.0, cMy + offsetTilesY, bestZoom)
        flyTo(shiftedLat, centerLon, bestZoom.coerceIn(3.0, 15.8))
    }

    // Auto-fly camera smoothly on semantic navigation transitions
    val viewportMeasured = viewportSizeState.value.width > 100 && viewportSizeState.value.height > 100
    LaunchedEffect(state.activeRoute, viewportMeasured) {
        val route = state.activeRoute ?: return@LaunchedEffect
        recentPlace = route.destination
        stepsExpanded = false
        fitRouteBounds(route)
    }

    LaunchedEffect(state.selectedPlace) {
        val place = state.selectedPlace ?: return@LaunchedEffect
        recentPlace = place
        if (state.activeRoute == null) {
            val targetZoom = when (place.category) {
                "城市", "国际城市" -> 11.4
                else -> max(cameraZoomState.doubleValue, 14.2).coerceAtMost(15.2)
            }
            flyTo(place.lat, place.lon, targetZoom)
        }
    }

    LaunchedEffect(state.hasGpsFix) {
        if (state.hasGpsFix && state.selectedPlace == null && state.activeRoute == null) {
            flyTo(state.myLat, state.myLon, 14.2)
        }
    }

    LaunchedEffect(state.navigating, state.activeStepIndex) {
        val route = state.activeRoute ?: return@LaunchedEffect
        if (state.navigating) {
            val step = route.steps.getOrNull(state.activeStepIndex) ?: return@LaunchedEffect
            flyTo(step.lat, step.lon, 16.0)
        }
    }

    LaunchedEffect(recenterSeq) {
        if (recenterSeq > 0) {
            flyTo(state.myLat, state.myLon, 15.0)
        }
    }

    // Keep latest references for long-lived gesture detector
    val latestLayer by rememberUpdatedState(state.activeLayer)
    val latestTileBasePx by rememberUpdatedState(tileBasePx)

    // Smooth pulsing GPS halo driver
    val infiniteTransition = rememberInfiniteTransition(label = "gps_pulse")
    val gpsPulse by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "gps_halo_radius",
    )

    // Calibrated GPU ColorMatrix filter (zero latency night navigation without dark tile re-downloads)
    val tileColorFilter = remember(state.nightMode, state.activeLayer) {
        if (state.nightMode && state.activeLayer != OpenMapLayer.CARTO_DARK) {
            ColorFilter.colorMatrix(NIGHT_NAVIGATION_COLOR_MATRIX)
        } else {
            null
        }
    }

    // Zoom-adaptive Douglas-Peucker polyline simplification for locked 120fps Canvas rendering
    val currentIntZoom = floor(cameraZoomState.doubleValue).toInt().coerceIn(2, 18)
    val simplifiedRouteCoords = remember(state.activeRoute, currentIntZoom) {
        val route = state.activeRoute ?: return@remember emptyList()
        val epsMeters = (SolOpenMapEngine.metersPerPixel(route.origin.lat, currentIntZoom.toDouble()) * 1.25)
            .coerceAtLeast(1.5)
        SolOpenMapEngine.simplifyPolyline(route.polylineCoords, epsMeters)
    }

    // Pre-measure destination pill label outside the 120fps Canvas draw loop
    val activeDest = state.activeRoute?.destination ?: state.selectedPlace
    val latestState by rememberUpdatedState(state)
    val latestActiveDest by rememberUpdatedState(activeDest)
    val pinHitRadiusPx = with(density) { 32.dp.toPx() }
    val destLabelColor = if (effectiveDark) Color(0xFFF8FAFC) else Color(0xFF0F172A)
    val maxPinLabelPx = with(density) { 176.dp.roundToPx() }
    val destLabelLayout = remember(activeDest?.name, destLabelColor, maxPinLabelPx) {
        val label = activeDest?.name?.take(18).orEmpty()
        if (label.isEmpty()) {
            null
        } else {
            textMeasurer.measure(
                text = label,
                style = TextStyle(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = destLabelColor,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = maxPinLabelPx),
            )
        }
    }

    // Compute dynamic metric scale bar for current latitude & zoom
    val scaleBarInfo = remember(cameraLatState.doubleValue, cameraZoomState.doubleValue, tileBasePx, density.density) {
        computeScaleBar(
            lat = cameraLatState.doubleValue,
            zoom = cameraZoomState.doubleValue,
            tileBasePx = tileBasePx,
            density = density.density,
        )
    }

    // Merge live online results (for the matching query) or instant 0ms offline matches (max 5 visible)
    val dropdownPlaces = remember(queryDraft, lastOnlineQuery, instantOfflineMatches, state.searchResults) {
        val trimmed = queryDraft.trim()
        when {
            trimmed.isEmpty() -> emptyList()
            lastOnlineQuery.equals(trimmed, ignoreCase = true) && state.searchResults.isNotEmpty() ->
                state.searchResults.take(5)
            else -> instantOfflineMatches.take(5)
        }
    }

    fun triggerOnlineSearch() {
        val trimmed = queryDraft.trim()
        if (trimmed.isEmpty()) return
        focusManager.clearFocus()
        lastOnlineQuery = trimmed
        showSearchDropdown = true
        scope.launch {
            engine.searchPlaces(trimmed)
        }
    }

    fun triggerLocate() {
        focusManager.clearFocus()
        showSearchDropdown = false
        if (engine.hasLocationPermission()) {
            engine.refreshMyLocation()
            recenterSeq++
        } else {
            locationPermLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
        }
    }

    fun selectPlaceFromSearch(place: MapPlace) {
        focusManager.clearFocus()
        showSearchDropdown = false
        queryDraft = place.name
        engine.selectPlace(place)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(if (effectiveDark) Color(0xFF0E1420) else Color(0xFFECE9E1)),
        ) {
            // =========================================================================
            // 1. FULL-BLEED PURE COMPOSE CANVAS GPU-ACCELERATED QUADTREE MAP VIEWPORT
            // =========================================================================
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewportSizeState.value = it }
                    .pointerInput(Unit) {
                        detectTransformGestures(panZoomLock = false) { centroid, pan, zoomChange, _ ->
                            val vp = viewportSizeState.value
                            if (vp.width <= 0 || vp.height <= 0) return@detectTransformGestures

                            // Cancel any running spring fly-to immediately on user touch
                            cameraHolder.flyJob?.cancel()

                            val w = vp.width.toDouble()
                            val h = vp.height.toDouble()
                            val basePx = latestTileBasePx
                            val oldZ = cameraZoomState.doubleValue
                            val oldLat = cameraLatState.doubleValue
                            val oldLon = cameraLonState.doubleValue
                            val oldWorldPx = basePx * 2.0.pow(oldZ)

                            // Anchor geographic world point under gesture centroid
                            val (camMx, camMy) = SolOpenMapEngine.latLonToTileDouble(oldLat, oldLon, 0.0)
                            val anchorMx = camMx + (centroid.x - w * 0.5) / oldWorldPx
                            val anchorMy = camMy + (centroid.y - h * 0.5) / oldWorldPx

                            val zoomDelta = if (zoomChange > 0f && zoomChange.isFinite()) {
                                ln(zoomChange.toDouble()) / ln(2.0)
                            } else {
                                0.0
                            }
                            val newZ = (oldZ + zoomDelta).coerceIn(MIN_MAP_ZOOM, MAX_MAP_ZOOM)
                            val newWorldPx = basePx * 2.0.pow(newZ)

                            val newCamMx = anchorMx - (centroid.x + pan.x - w * 0.5) / newWorldPx
                            val newCamMy = (anchorMy - (centroid.y + pan.y - h * 0.5) / newWorldPx)
                                .coerceIn(0.0001, 0.9999)
                            val (newLat, newLon) = SolOpenMapEngine.tileToLatLon(newCamMx, newCamMy, 0.0)

                            cameraLatState.doubleValue = newLat
                            cameraLonState.doubleValue = newLon
                            cameraZoomState.doubleValue = newZ

                            // Estimate pan velocity in tiles/sec for predictive ahead-of-motion tile prefetch
                            val nowNs = System.nanoTime()
                            val dtSec = ((nowNs - cameraHolder.lastPanNs) / 1_000_000_000.0)
                                .takeIf { cameraHolder.lastPanNs > 0L && it in 0.002..0.25 }
                            cameraHolder.lastPanNs = nowNs

                            val iz = floor(newZ).toInt().coerceIn(2, 18)
                            val (cxTile, cyTile) = SolOpenMapEngine.latLonToTileDouble(newLat, newLon, iz)
                            if (dtSec != null) {
                                val tileScale = basePx * 2.0.pow(newZ - iz)
                                val instVx = (-pan.x / tileScale) / dtSec
                                val instVy = (-pan.y / tileScale) / dtSec
                                cameraHolder.emaVx = cameraHolder.emaVx * 0.65 + instVx * 0.35
                                cameraHolder.emaVy = cameraHolder.emaVy * 0.65 + instVy * 0.35
                            }
                            engine.prefetchAdjacentTiles(
                                layerId = latestLayer.id,
                                centerX = cxTile,
                                centerY = cyTile,
                                z = iz,
                                vx = cameraHolder.emaVx,
                                vy = cameraHolder.emaVy,
                            )
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { tapOffset ->
                                focusManager.clearFocus()
                                showSearchDropdown = false
                                showSettingsPopover = false
                                val vp = viewportSizeState.value
                                if (vp.width <= 0 || vp.height <= 0) return@detectTapGestures
                                val w = vp.width.toDouble()
                                val h = vp.height.toDouble()
                                val curZ = cameraZoomState.doubleValue
                                val worldPx = latestTileBasePx * 2.0.pow(curZ)
                                val (camMx, camMy) = SolOpenMapEngine.latLonToTileDouble(
                                    cameraLatState.doubleValue,
                                    cameraLonState.doubleValue,
                                    0.0,
                                )
                                fun projectTap(lat: Double, lon: Double): Offset {
                                    val (mx, my) = SolOpenMapEngine.latLonToTileDouble(lat, lon, 0.0)
                                    var dMx = mx - camMx
                                    if (dMx > 0.5) dMx -= 1.0
                                    if (dMx < -0.5) dMx += 1.0
                                    return Offset(
                                        (w * 0.5 + dMx * worldPx).toFloat(),
                                        (h * 0.5 + (my - camMy) * worldPx).toFloat(),
                                    )
                                }
                                // Check clickable search result pins first
                                val curSt = latestState
                                val hitSearch = if (curSt.activeRoute == null) {
                                    curSt.searchResults.take(5).firstOrNull { place ->
                                        val pt = projectTap(place.lat, place.lon)
                                        kotlin.math.hypot((tapOffset.x - pt.x).toDouble(), (tapOffset.y - pt.y).toDouble()) <= pinHitRadiusPx
                                    }
                                } else null
                                if (hitSearch != null) {
                                    selectPlaceFromSearch(hitSearch)
                                    flyTo(hitSearch.lat, hitSearch.lon, kotlin.math.max(curZ, 14.5))
                                    return@detectTapGestures
                                }
                                // Check active destination teardrop pin (anchor is bottom tip; visual head is ~16dp above)
                                val dest = latestActiveDest
                                if (dest != null) {
                                    val dpPt = projectTap(dest.lat, dest.lon)
                                    val pinHeadY = dpPt.y - pinHitRadiusPx * 0.5f
                                    val dTip = kotlin.math.hypot((tapOffset.x - dpPt.x).toDouble(), (tapOffset.y - dpPt.y).toDouble())
                                    val dHead = kotlin.math.hypot((tapOffset.x - dpPt.x).toDouble(), (tapOffset.y - pinHeadY).toDouble())
                                    if (dTip <= pinHitRadiusPx || dHead <= pinHitRadiusPx) {
                                        engine.selectPlace(dest)
                                        flyTo(dest.lat, dest.lon, kotlin.math.max(curZ, 15.0))
                                    }
                                }
                            },
                            onDoubleTap = { tapOffset ->
                                focusManager.clearFocus()
                                showSearchDropdown = false
                                val vp = viewportSizeState.value
                                if (vp.width <= 0 || vp.height <= 0) return@detectTapGestures
                                val w = vp.width.toDouble()
                                val h = vp.height.toDouble()
                                val curZ = cameraZoomState.doubleValue
                                val worldPx = latestTileBasePx * 2.0.pow(curZ)
                                val (camMx, camMy) = SolOpenMapEngine.latLonToTileDouble(
                                    cameraLatState.doubleValue,
                                    cameraLonState.doubleValue,
                                    0.0,
                                )
                                val tapMx = camMx + (tapOffset.x - w * 0.5) / worldPx
                                val tapMy = (camMy + (tapOffset.y - h * 0.5) / worldPx).coerceIn(0.0001, 0.9999)
                                val (targetLat, targetLon) = SolOpenMapEngine.tileToLatLon(tapMx, tapMy, 0.0)
                                flyTo(targetLat, targetLon, (curZ + 1.25).coerceAtMost(MAX_MAP_ZOOM))
                            },
                        )
                    },
            ) {
                // Subscribe Canvas draw phase to asynchronous tile arrival ticks
                @Suppress("UNUSED_VARIABLE")
                val redrawTick = tileFrameVersion

                val w = size.width
                val h = size.height
                if (w <= 1f || h <= 1f) return@Canvas

                val camLat = cameraLatState.doubleValue
                val camLon = cameraLonState.doubleValue
                val camZoom = cameraZoomState.doubleValue
                val layerId = state.activeLayer.id

                // 1a. Base background fill
                drawRect(color = if (effectiveDark) Color(0xFF0E1420) else Color(0xFFECE9E1))

                // 1b. Quadtree slippy tile grid with L1/L2 hits, z-1..z-3 parent fallback, and topo grid fallback
                val iz = floor(camZoom).toInt().coerceIn(2, 18)
                val nTiles = 1 shl iz
                val drawTilePx = tileBasePx * 2.0.pow(camZoom - iz)
                val (cxTile, cyTile) = SolOpenMapEngine.latLonToTileDouble(camLat, camLon, iz)
                val halfW = w * 0.5
                val halfH = h * 0.5

                val minTileX = floor(cxTile - halfW / drawTilePx).toInt()
                val maxTileX = ceil(cxTile + halfW / drawTilePx).toInt()
                val minTileY = floor(cyTile - halfH / drawTilePx).toInt().coerceAtLeast(0)
                val maxTileY = ceil(cyTile + halfH / drawTilePx).toInt().coerceAtMost(nTiles - 1)

                for (ty in minTileY..maxTileY) {
                    val sy = floor(halfH + (ty - cyTile) * drawTilePx).toInt()
                    val nextSy = floor(halfH + (ty + 1 - cyTile) * drawTilePx).toInt()
                    val dh = (nextSy - sy).coerceAtLeast(1)

                    for (tx in minTileX..maxTileX) {
                        val sx = floor(halfW + (tx - cxTile) * drawTilePx).toInt()
                        val nextSx = floor(halfW + (tx + 1 - cxTile) * drawTilePx).toInt()
                        val dw = (nextSx - sx).coerceAtLeast(1)
                        val wx = SolOpenMapEngine.wrapTileX(tx, iz)

                        val exactBmp = engine.getCachedTileBitmap(layerId, iz, wx, ty)
                        if (exactBmp != null) {
                            val img = imageBitmapCache.get(exactBmp)
                                ?: exactBmp.asImageBitmap().also { imageBitmapCache.put(exactBmp, it) }
                            drawImage(
                                image = img,
                                dstOffset = IntOffset(sx, sy),
                                dstSize = IntSize(dw, dh),
                                filterQuality = FilterQuality.Low,
                                colorFilter = tileColorFilter,
                            )
                        } else {
                            // Fire non-blocking deduplicated L2 -> Network tile fetch
                            engine.requestTileBitmap(layerId, iz, wx, ty)

                            // Stretch cached ancestor tile (z-1..z-3) smoothly so viewport is never blank
                            val parent = engine.resolveCachedParentTile(layerId, iz, wx, ty)
                            if (parent != null) {
                                val pImg = imageBitmapCache.get(parent.bitmap)
                                    ?: parent.bitmap.asImageBitmap().also { imageBitmapCache.put(parent.bitmap, it) }
                                drawImage(
                                    image = pImg,
                                    srcOffset = IntOffset(parent.srcLeft, parent.srcTop),
                                    srcSize = IntSize(parent.srcWidth, parent.srcHeight),
                                    dstOffset = IntOffset(sx, sy),
                                    dstSize = IntSize(dw, dh),
                                    filterQuality = FilterQuality.Low,
                                    colorFilter = tileColorFilter,
                                )
                            } else {
                                drawTopographicFallbackTile(
                                    left = sx.toFloat(),
                                    top = sy.toFloat(),
                                    width = dw.toFloat(),
                                    height = dh.toFloat(),
                                    tileX = wx,
                                    tileY = ty,
                                    isDark = effectiveDark,
                                )
                            }
                        }
                    }
                }

                // Helper projection (lat, lon) -> Canvas screen Offset at continuous zoom
                val worldPx = tileBasePx * 2.0.pow(camZoom)
                val (camWorldMx, camWorldMy) = SolOpenMapEngine.latLonToTileDouble(camLat, camLon, 0.0)
                fun project(lat: Double, lon: Double): Offset {
                    val (mx, my) = SolOpenMapEngine.latLonToTileDouble(lat, lon, 0.0)
                    var dMx = mx - camWorldMx
                    if (dMx > 0.5) dMx -= 1.0
                    if (dMx < -0.5) dMx += 1.0
                    val px = (halfW + dMx * worldPx).toFloat()
                    val py = (halfH + (my - camWorldMy) * worldPx).toFloat()
                    return Offset(px, py)
                }

                // 1c. Anti-aliased route polyline (solid glowing cyan/blue live or amber dashed offline)
                val activeRoute = state.activeRoute
                if (activeRoute != null && simplifiedRouteCoords.size >= 2) {
                    routePath.reset()
                    for (i in simplifiedRouteCoords.indices) {
                        val (rLat, rLon) = simplifiedRouteCoords[i]
                        val pt = project(rLat, rLon)
                        if (i == 0) routePath.moveTo(pt.x, pt.y) else routePath.lineTo(pt.x, pt.y)
                    }

                    if (activeRoute.isOfflineEstimate) {
                        val dash = PathEffect.dashPathEffect(
                            floatArrayOf(11.dp.toPx(), 7.dp.toPx()),
                            0f,
                        )
                        drawPath(
                            path = routePath,
                            color = if (effectiveDark) Color(0xCC0F172A) else Color(0xE6FFFFFF),
                            style = Stroke(
                                width = 8.5.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                                pathEffect = dash,
                            ),
                        )
                        drawPath(
                            path = routePath,
                            color = if (effectiveDark) Color(0xFFFBBF24) else Color(0xFFD97706),
                            style = Stroke(
                                width = 4.6.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                                pathEffect = dash,
                            ),
                        )
                    } else {
                        val coreColor = if (effectiveDark) Color(0xFF38BDF8) else Color(0xFF2563EB)
                        val glowColor = if (effectiveDark) Color(0x4738BDF8) else Color(0x362563EB)
                        val casingColor = if (effectiveDark) Color(0xE60B1220) else Color(0xF5FFFFFF)

                        drawPath(
                            path = routePath,
                            color = glowColor,
                            style = Stroke(
                                width = 14.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                        drawPath(
                            path = routePath,
                            color = casingColor,
                            style = Stroke(
                                width = 8.5.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                        drawPath(
                            path = routePath,
                            color = coreColor,
                            style = Stroke(
                                width = 5.2.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }

                    // Turn-by-turn waypoint dots & active navigation step beacon
                    val accentStroke = if (activeRoute.isOfflineEstimate) {
                        if (effectiveDark) Color(0xFFFBBF24) else Color(0xFFD97706)
                    } else {
                        if (effectiveDark) Color(0xFF38BDF8) else Color(0xFF2563EB)
                    }
                    activeRoute.steps.forEachIndexed { idx, step ->
                        val sp = project(step.lat, step.lon)
                        if (sp.x < -32f || sp.x > w + 32f || sp.y < -32f || sp.y > h + 32f) return@forEachIndexed
                        val isActiveStep = idx == state.activeStepIndex
                        if (isActiveStep && state.navigating) {
                            drawCircle(
                                color = Color(0xFF10B981).copy(alpha = 0.28f * (1f - gpsPulse * 0.4f)),
                                radius = (12.dp + 5.dp * gpsPulse).toPx(),
                                center = sp,
                            )
                        }
                        drawCircle(
                            color = if (isActiveStep) Color(0xFF10B981) else Color.White,
                            radius = if (isActiveStep) 5.5.dp.toPx() else 3.2.dp.toPx(),
                            center = sp,
                        )
                        drawCircle(
                            color = if (isActiveStep) Color.White else accentStroke,
                            radius = if (isActiveStep) 5.5.dp.toPx() else 3.2.dp.toPx(),
                            center = sp,
                            style = Stroke(width = 1.6.dp.toPx()),
                        )
                    }

                    // Crisp start pin when route origin differs visibly from destination
                    val origPt = project(activeRoute.origin.lat, activeRoute.origin.lon)
                    drawCircle(
                        color = Color.Black.copy(alpha = 0.18f),
                        radius = 7.dp.toPx(),
                        center = Offset(origPt.x, origPt.y + 1.5.dp.toPx()),
                    )
                    drawCircle(color = Color.White, radius = 6.5.dp.toPx(), center = origPt)
                    drawCircle(color = Color(0xFF10B981), radius = 4.3.dp.toPx(), center = origPt)
                } else if (state.searchResults.isNotEmpty()) {
                    // Subtle markers for top search matches when no route is active
                    state.searchResults.take(5).forEach { place ->
                        if (place == activeDest) return@forEach
                        val pp = project(place.lat, place.lon)
                        if (pp.x < -32f || pp.x > w + 32f || pp.y < -32f || pp.y > h + 32f) return@forEach
                        drawCircle(
                            color = Color.Black.copy(alpha = 0.20f),
                            radius = 6.5.dp.toPx(),
                            center = Offset(pp.x, pp.y + 1.5.dp.toPx()),
                        )
                        drawCircle(color = Color.White, radius = 6.dp.toPx(), center = pp)
                        drawCircle(color = Color(0xFF0EA5E9), radius = 4.dp.toPx(), center = pp)
                    }
                }

                // 1d. Pulsing translucent blue GPS accuracy halo & position dot
                val myPt = project(state.myLat, state.myLon)
                val gpsColor = if (state.hasGpsFix) Color(0xFF007AFF) else Color(0xFF64748B)
                val pulseRadius = (12.dp + 20.dp * gpsPulse).toPx()
                val pulseAlpha = (0.34f * (1f - gpsPulse)).coerceAtLeast(0f)
                drawCircle(
                    color = gpsColor.copy(alpha = pulseAlpha),
                    radius = pulseRadius,
                    center = myPt,
                )
                drawCircle(
                    color = gpsColor.copy(alpha = 0.16f),
                    radius = 16.dp.toPx(),
                    center = myPt,
                )
                drawCircle(
                    color = Color.Black.copy(alpha = 0.20f),
                    radius = 9.dp.toPx(),
                    center = Offset(myPt.x, myPt.y + 1.5.dp.toPx()),
                )
                drawCircle(color = Color.White, radius = 8.5.dp.toPx(), center = myPt)
                drawCircle(color = gpsColor, radius = 5.8.dp.toPx(), center = myPt)

                // 1e. Destination sculpted teardrop pin with ground shadow + floating pill label
                if (activeDest != null) {
                    val dpPt = project(activeDest.lat, activeDest.lon)
                    val pinH = 34.dp.toPx()
                    val pinHalfW = 13.5.dp.toPx()

                    // Soft ground shadow ellipse
                    drawOval(
                        color = Color.Black.copy(alpha = 0.26f),
                        topLeft = Offset(dpPt.x - 8.dp.toPx(), dpPt.y - 2.5.dp.toPx()),
                        size = Size(16.dp.toPx(), 6.dp.toPx()),
                    )

                    // Sculpted teardrop pin path
                    pinPath.reset()
                    pinPath.moveTo(dpPt.x, dpPt.y)
                    pinPath.cubicTo(
                        dpPt.x - pinHalfW,
                        dpPt.y - pinH * 0.44f,
                        dpPt.x - pinHalfW,
                        dpPt.y - pinH,
                        dpPt.x,
                        dpPt.y - pinH,
                    )
                    pinPath.cubicTo(
                        dpPt.x + pinHalfW,
                        dpPt.y - pinH,
                        dpPt.x + pinHalfW,
                        dpPt.y - pinH * 0.44f,
                        dpPt.x,
                        dpPt.y,
                    )
                    pinPath.close()

                    drawPath(path = pinPath, color = Color(0xFFEF4444))
                    drawPath(
                        path = pinPath,
                        color = Color.White,
                        style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round),
                    )
                    drawCircle(
                        color = Color.White,
                        radius = 4.5.dp.toPx(),
                        center = Offset(dpPt.x, dpPt.y - pinH * 0.65f),
                    )

                    // Crisp floating destination label pill above pin
                    destLabelLayout?.let { layout ->
                        val padH = 10.dp.toPx()
                        val padV = 4.dp.toPx()
                        val pillW = layout.size.width + padH * 2f
                        val pillH = layout.size.height + padV * 2f
                        val pillX = (dpPt.x - pillW * 0.5f).coerceIn(12.dp.toPx(), (w - pillW - 12.dp.toPx()).coerceAtLeast(12.dp.toPx()))
                        val pillY = dpPt.y - pinH - pillH - 6.dp.toPx()
                        val corner = CornerRadius(pillH * 0.5f, pillH * 0.5f)

                        drawRoundRect(
                            color = Color.Black.copy(alpha = 0.16f),
                            topLeft = Offset(pillX, pillY + 2.dp.toPx()),
                            size = Size(pillW, pillH),
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = if (effectiveDark) Color(0xE8131B2B) else Color(0xF5FFFFFF),
                            topLeft = Offset(pillX, pillY),
                            size = Size(pillW, pillH),
                            cornerRadius = corner,
                        )
                        drawRoundRect(
                            color = if (effectiveDark) Color(0x40FFFFFF) else Color(0x220F172A),
                            topLeft = Offset(pillX, pillY),
                            size = Size(pillW, pillH),
                            cornerRadius = corner,
                            style = Stroke(width = 0.8.dp.toPx()),
                        )
                        drawText(
                            textLayoutResult = layout,
                            topLeft = Offset(pillX + padH, pillY + padV),
                        )
                    }
                }
            }

            // =========================================================================
            // 2. TOP FLOATING TRANSLUCENT SEARCH BAR + INSTANT DROPDOWN (MAX 5 ROWS)
            // =========================================================================
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = palette.sheetBg.copy(alpha = if (effectiveDark) 0.90f else 0.94f),
                    border = BorderStroke(0.75.dp, palette.border.copy(alpha = 0.85f)),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(start = 16.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (state.searching) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = palette.blue,
                            )
                        } else {
                            SearchGlyph(color = palette.ink2, modifier = Modifier.size(18.dp))
                        }

                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (queryDraft.isEmpty()) {
                                Text(
                                    text = "搜索地点或 ${SolOpenMapEngine.OFFLINE_LANDMARK_COUNT} 个内置离线地标",
                                    style = SolType.Body.copy(fontSize = 15.sp),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = queryDraft,
                                onValueChange = { next ->
                                    queryDraft = next
                                    val trimmed = next.trim()
                                    if (trimmed.isEmpty()) {
                                        instantOfflineMatches = emptyList()
                                        showSearchDropdown = false
                                    } else {
                                        instantOfflineMatches = engine.searchOfflinePlaces(trimmed, limit = 5)
                                        showSearchDropdown = true
                                    }
                                },
                                singleLine = true,
                                textStyle = SolType.Body.copy(
                                    fontSize = 15.sp,
                                    color = palette.ink,
                                ),
                                cursorBrush = SolidColor(palette.blue),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { triggerOnlineSearch() }),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        if (queryDraft.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        queryDraft = ""
                                        instantOfflineMatches = emptyList()
                                        showSearchDropdown = false
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                CloseGlyph(color = palette.ink3, modifier = Modifier.size(14.dp))
                            }
                        }

                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(20.dp)
                                .background(palette.hairline),
                        )

                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .clickable { onDismiss() },
                            contentAlignment = Alignment.Center,
                        ) {
                            CloseGlyph(color = palette.ink, modifier = Modifier.size(16.dp))
                        }
                    }
                }

                // Visible live GPS / routing / offline status pill (surfaces `state.statusNote` cleanly)
                val statusText = state.statusNote.trim()
                val showStatusPill = statusText.isNotBlank() && !(showSearchDropdown && queryDraft.isNotBlank())
                AnimatedVisibility(
                    visible = showStatusPill,
                    enter = fadeIn(tween(150)) + expandVertically(tween(160)),
                    exit = fadeOut(tween(120)) + shrinkVertically(tween(140)),
                ) {
                    val isStatusWarn = statusText.contains("未授予") ||
                        statusText.contains("失败") ||
                        statusText.contains("未找到") ||
                        statusText.contains("等待") ||
                        statusText.contains("离线") ||
                        statusText.contains("无网络")
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (isStatusWarn) {
                            palette.sheetBg.copy(alpha = if (effectiveDark) 0.90f else 0.95f)
                        } else {
                            palette.sheetBg.copy(alpha = if (effectiveDark) 0.84f else 0.90f)
                        },
                        border = BorderStroke(
                            0.75.dp,
                            if (isStatusWarn) Color(0xFFF59E0B).copy(alpha = 0.55f) else palette.border.copy(alpha = 0.70f),
                        ),
                        shadowElevation = 3.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (isStatusWarn) Color(0xFFF59E0B) else if (state.hasGpsFix) Color(0xFF10B981) else palette.blue),
                            )
                            Text(
                                text = statusText,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                                color = palette.ink2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // Floating instant search matches dropdown (max 5 visible, generous >=56dp row height)
                AnimatedVisibility(
                    visible = showSearchDropdown && queryDraft.isNotBlank(),
                    enter = fadeIn(tween(150)) + expandVertically(tween(180)),
                    exit = fadeOut(tween(120)) + shrinkVertically(tween(150)),
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = palette.sheetBg.copy(alpha = if (effectiveDark) 0.95f else 0.97f),
                        border = BorderStroke(0.75.dp, palette.border.copy(alpha = 0.85f)),
                        shadowElevation = 8.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            dropdownPlaces.forEachIndexed { index, place ->
                                val originRef = state.selectedOrigin ?: if (state.hasGpsFix) {
                                    MapPlace(name = "我的位置", displayName = "", lat = state.myLat, lon = state.myLon)
                                } else {
                                    null
                                }
                                val distSuffix = originRef?.let { ref ->
                                    val dist = SolOpenMapEngine.haversineDistanceMeters(
                                        ref.lat,
                                        ref.lon,
                                        place.lat,
                                        place.lon,
                                    )
                                    " · ${SolOpenMapEngine.formatKmShort(dist)}"
                                }.orEmpty()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .clickable { selectPlaceFromSearch(place) }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    PinGlyph(
                                        color = if (place.isOffline) palette.blue else palette.ink2,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = place.name,
                                            style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${place.displayName}$distSuffix",
                                            style = SolType.Caption.copy(fontSize = 12.5.sp),
                                            color = palette.ink2,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Surface(
                                        onClick = {
                                            focusManager.clearFocus()
                                            showSearchDropdown = false
                                            queryDraft = place.name
                                            if (!state.hasGpsFix && state.selectedOrigin == null) {
                                                engine.selectPlace(place)
                                                if (!engine.hasLocationPermission()) {
                                                    triggerLocate()
                                                } else {
                                                    scope.launch {
                                                        engine.planRouteTo(place, state.travelMode)
                                                    }
                                                }
                                            } else {
                                                scope.launch {
                                                    engine.planRouteTo(place, state.travelMode)
                                                }
                                            }
                                        },
                                        shape = SolShapes.Pill,
                                        color = palette.blueContainer,
                                    ) {
                                        Text(
                                            text = ai.sol.next.i18n.SolLabels.show("路线"),
                                            style = SolType.Label.copy(
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = palette.onBlueContainer,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                                if (index < dropdownPlaces.lastIndex) {
                                    HorizontalDivider(
                                        color = palette.hairline,
                                        thickness = 0.5.dp,
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                    )
                                }
                            }

                            if (dropdownPlaces.isNotEmpty()) {
                                HorizontalDivider(color = palette.hairline, thickness = 0.5.dp)
                            }

                            // 1-tap full Nominatim online search row
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .clickable { triggerOnlineSearch() }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                SearchGlyph(color = palette.blue, modifier = Modifier.size(16.dp))
                                Text(
                                    text = if (state.searching) {
                                        "正在联网检索「${queryDraft.trim()}」…"
                                    } else {
                                        "在线搜索更多「${queryDraft.trim()}」结果"
                                    },
                                    style = SolType.Label.copy(fontSize = 14.sp),
                                    color = palette.blue,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // =========================================================================
            // 3. RIGHT-EDGE FLOATING MINIMAL CONTROL STACK (44dp TRANSLUCENT CIRCLES)
            // =========================================================================
            AnimatedVisibility(
                visible = !showSearchDropdown,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(120)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 80.dp, end = 14.dp),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FloatingMapCircleButton(
                        palette = palette,
                        effectiveDark = effectiveDark,
                        highlighted = state.hasGpsFix,
                        onClick = { triggerLocate() },
                    ) { tint ->
                        LocateGlyph(color = tint, modifier = Modifier.size(20.dp))
                    }

                    FloatingMapCircleButton(
                        palette = palette,
                        effectiveDark = effectiveDark,
                        onClick = {
                            flyTo(
                                cameraLatState.doubleValue,
                                cameraLonState.doubleValue,
                                cameraZoomState.doubleValue + 1.0,
                            )
                        },
                    ) { tint ->
                        PlusGlyph(color = tint, modifier = Modifier.size(18.dp))
                    }

                    FloatingMapCircleButton(
                        palette = palette,
                        effectiveDark = effectiveDark,
                        onClick = {
                            flyTo(
                                cameraLatState.doubleValue,
                                cameraLonState.doubleValue,
                                cameraZoomState.doubleValue - 1.0,
                            )
                        },
                    ) { tint ->
                        MinusGlyph(color = tint, modifier = Modifier.size(18.dp))
                    }

                    FloatingMapCircleButton(
                        palette = palette,
                        effectiveDark = effectiveDark,
                        highlighted = state.nightMode,
                        onClick = { engine.toggleNightMode() },
                    ) { tint ->
                        if (state.nightMode) {
                            SunGlyph(color = tint, modifier = Modifier.size(20.dp))
                        } else {
                            MoonGlyph(color = tint, modifier = Modifier.size(19.dp))
                        }
                    }

                    FloatingMapCircleButton(
                        palette = palette,
                        effectiveDark = effectiveDark,
                        highlighted = showSettingsPopover,
                        onClick = {
                            focusManager.clearFocus()
                            showSettingsPopover = !showSettingsPopover
                        },
                    ) { tint ->
                        LayersGlyph(color = tint, modifier = Modifier.size(20.dp))
                    }
                }
            }

            // =========================================================================
            // 4. BOTTOM FLOATING SCALE BAR + COLLAPSIBLE MINIMALIST SHEET CARD
            // =========================================================================
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Dynamic metric scale bar + subtle compass North badge anchored cleanly above sheet
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ScaleBarBadge(
                        label = scaleBarInfo.label,
                        barWidthDp = scaleBarInfo.widthDp,
                        effectiveDark = effectiveDark,
                        palette = palette,
                    )

                    if (state.routing) {
                        Surface(
                            shape = SolShapes.Pill,
                            color = palette.blue,
                            shadowElevation = 4.dp,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = palette.onBlue,
                                )
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("路线规划中"),
                                    style = SolType.Label.copy(fontSize = 13.sp),
                                    color = palette.onBlue,
                                )
                            }
                        }
                    }
                }

                // Bottom Sheet Card: switches cleanly between Idle / Place Selected / Active Route
                val route = state.activeRoute
                val selected = state.selectedPlace
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = palette.sheetBg.copy(alpha = if (effectiveDark) 0.94f else 0.96f),
                    border = BorderStroke(0.75.dp, palette.border.copy(alpha = 0.85f)),
                    shadowElevation = 10.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    when {
                        route != null -> ActiveRouteBottomCard(
                            route = route,
                            state = state,
                            palette = palette,
                            stepsExpanded = stepsExpanded,
                            onToggleSteps = { stepsExpanded = !stepsExpanded },
                            onClearRoute = {
                                app.voiceSpeaker.stop()
                                stepsExpanded = false
                                engine.clearRoute()
                            },
                            onSelectMode = { mode ->
                                engine.setTravelMode(mode)
                                scope.launch { engine.planRouteTo(route.destination, mode) }
                            },
                            onStartNav = {
                                engine.startNavigation { text ->
                                    app.voiceSpeaker.speak(text, force = true)
                                }
                            },
                            onNextStep = {
                                engine.nextStep { text ->
                                    app.voiceSpeaker.speak(text, force = true)
                                }
                            },
                            onReplayStep = {
                                route.steps.getOrNull(state.activeStepIndex)?.let { cur ->
                                    app.voiceSpeaker.speak(cur.instructionZh, force = true)
                                }
                            },
                            onStopNav = {
                                app.voiceSpeaker.stop()
                                engine.stopNavigation()
                            },
                            onSelectStep = { idx ->
                                engine.selectStep(idx) { text ->
                                    app.voiceSpeaker.speak(text, force = true)
                                }
                                route.steps.getOrNull(idx)?.let { st ->
                                    flyTo(st.lat, st.lon, 15.8)
                                }
                            },
                        )

                        selected != null -> SelectedPlaceBottomCard(
                            place = selected,
                            state = state,
                            palette = palette,
                            onDismissPlace = {
                                queryDraft = ""
                                engine.clearSelectedPlace()
                            },
                            onSelectMode = { mode -> engine.setTravelMode(mode) },
                            onSetAsOrigin = { engine.setOrigin(selected) },
                            onClearOrigin = { engine.setOrigin(null) },
                            onLocateNow = { triggerLocate() },
                            onPlanRoute = {
                                scope.launch { engine.planRouteTo(selected, state.travelMode) }
                            },
                        )

                        else -> IdleMapBottomBar(
                            state = state,
                            palette = palette,
                            quickJumps = remember(recentPlace, quickJumpCities) {
                                val r = recentPlace
                                if (r != null && quickJumpCities.none { it.name == r.name }) {
                                    listOf(r) + quickJumpCities.take(2)
                                } else {
                                    quickJumpCities.take(3)
                                }
                            },
                            onQuickJump = { place ->
                                engine.selectPlace(place)
                            },
                        )
                    }
                }
            }

            // =========================================================================
            // 5. COMPACT LAYER & CACHE SETTINGS MODAL POPOVER
            // =========================================================================
            AnimatedVisibility(
                visible = showSettingsPopover,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(130)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = if (effectiveDark) 0.45f else 0.25f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { showSettingsPopover = false },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    MapSettingsPopoverCard(
                        state = state,
                        focusLat = activeDest?.lat ?: cameraLatState.doubleValue,
                        focusLon = activeDest?.lon ?: cameraLonState.doubleValue,
                        focusTitle = activeDest?.name ?: if (state.hasGpsFix) "当前地图中心" else "默认中心",
                        palette = palette,
                        onSelectLayer = { layer ->
                            engine.setLayer(layer)
                        },
                        onClearCache = {
                            scope.launch(Dispatchers.IO) {
                                engine.clearTileCache()
                            }
                        },
                        onClose = { showSettingsPopover = false },
                    )
                }
            }
        }
    }
}

// =============================================================================
// BOTTOM SHEET STATES (IDLE / SELECTED PLACE / ACTIVE ROUTE)
// =============================================================================

@Composable
private fun IdleMapBottomBar(
    state: OpenMapState,
    palette: OrbitPalette,
    quickJumps: List<MapPlace>,
    onQuickJump: (MapPlace) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (state.hasGpsFix) palette.green else palette.blue),
            )
            Text(
                text = if (state.hasGpsFix) {
                    "当前位置已就绪 · ${SolOpenMapEngine.OFFLINE_LANDMARK_COUNT} 离线地标"
                } else {
                    "当前位置 · ${SolOpenMapEngine.OFFLINE_LANDMARK_COUNT} 离线地标就绪"
                },
                style = SolType.Label.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (quickJumps.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                quickJumps.forEach { place ->
                    Surface(
                        onClick = { onQuickJump(place) },
                        shape = SolShapes.Pill,
                        color = palette.surfaceHigh,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = place.name,
                                style = SolType.Label.copy(fontSize = 14.sp),
                                color = palette.ink,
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

@Composable
private fun SelectedPlaceBottomCard(
    place: MapPlace,
    state: OpenMapState,
    palette: OrbitPalette,
    onDismissPlace: () -> Unit,
    onSelectMode: (MapTravelMode) -> Unit,
    onSetAsOrigin: () -> Unit,
    onClearOrigin: () -> Unit,
    onLocateNow: () -> Unit,
    onPlanRoute: () -> Unit,
) {
    val effectiveOrigin = state.selectedOrigin ?: if (state.hasGpsFix) {
        MapPlace(name = "我的位置", displayName = "", lat = state.myLat, lon = state.myLon)
    } else {
        null
    }
    val hasValidOrigin = effectiveOrigin != null
    val subtitleText = remember(effectiveOrigin, place.lat, place.lon, place.displayName) {
        if (effectiveOrigin != null) {
            val straightMeters = SolOpenMapEngine.vincentyDistanceMeters(
                effectiveOrigin.lat,
                effectiveOrigin.lon,
                place.lat,
                place.lon,
            )
            val bearing = SolOpenMapEngine.bearingDegrees(
                effectiveOrigin.lat,
                effectiveOrigin.lon,
                place.lat,
                place.lon,
            )
            val dirZh = SolOpenMapEngine.bearingToCompassZh(bearing)
            "$dirZh ${SolOpenMapEngine.formatKmShort(straightMeters)} · ${place.displayName}"
        } else {
            place.displayName
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = place.name,
                    style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitleText,
                    style = SolType.Caption.copy(fontSize = 13.5.sp),
                    color = palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.selectedOrigin != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "起点：${state.selectedOrigin.name}",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("清除"),
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                            modifier = Modifier.clickable { onClearOrigin() },
                        )
                    }
                } else if (!state.hasGpsFix) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("尚未获取 GPS 定位，请先定位或将某地点设为起点后再规划路线"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = Color(0xFFD97706),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(palette.surfaceHigh)
                    .clickable { onDismissPlace() },
                contentAlignment = Alignment.Center,
            ) {
                CloseGlyph(color = palette.ink2, modifier = Modifier.size(14.dp))
            }
        }

        TravelModeSegmentedBar(
            activeMode = state.travelMode,
            palette = palette,
            onSelectMode = onSelectMode,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                enabled = !state.routing,
                onClick = onSetAsOrigin,
                shape = SolShapes.Pill,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("设为起点"),
                    style = SolType.Label.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
            }
            Button(
                enabled = !state.routing,
                onClick = {
                    if (!hasValidOrigin) {
                        onLocateNow()
                    } else {
                        onPlanRoute()
                    }
                },
                shape = SolShapes.Pill,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.blue,
                    contentColor = palette.onBlue,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
            ) {
                if (state.routing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = palette.onBlue,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = if (hasValidOrigin) "规划${state.travelMode.labelZh}路线" else "先定位再规划路线",
                    style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                )
            }
        }
    }
}

@Composable
private fun ActiveRouteBottomCard(
    route: NavRoute,
    state: OpenMapState,
    palette: OrbitPalette,
    stepsExpanded: Boolean,
    onToggleSteps: () -> Unit,
    onClearRoute: () -> Unit,
    onSelectMode: (MapTravelMode) -> Unit,
    onStartNav: () -> Unit,
    onNextStep: () -> Unit,
    onReplayStep: () -> Unit,
    onStopNav: () -> Unit,
    onSelectStep: (Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Destination title (20sp) + ETA & Distance (16sp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = route.destination.name,
                        style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (route.isOfflineEstimate) {
                        Surface(
                            shape = SolShapes.Pill,
                            color = palette.amberSoft,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("离线估算"),
                                style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.amber,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = SolOpenMapEngine.formatDurationZh(route.durationSeconds),
                        style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                        color = if (route.isOfflineEstimate) palette.amber else palette.blue,
                    )
                    Text(
                        text = "·",
                        style = SolType.Title.copy(fontSize = 16.sp),
                        color = palette.ink3,
                    )
                    Text(
                        text = SolOpenMapEngine.formatKmShort(route.distanceMeters),
                        style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                    val meta = if (route.isOfflineEstimate && route.compassDirectionZh.isNotBlank()) {
                        "· ${route.compassDirectionZh} ${route.bearingDegrees.roundToInt()}°"
                    } else {
                        "· ${route.steps.size} 步"
                    }
                    Text(
                        text = meta,
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(palette.surfaceHigh)
                    .clickable { onClearRoute() },
                contentAlignment = Alignment.Center,
            ) {
                CloseGlyph(color = palette.ink2, modifier = Modifier.size(14.dp))
            }
        }

        if (!state.navigating) {
            // Crisp 3-mode selector (驾车 / 步行 / 骑行)
            TravelModeSegmentedBar(
                activeMode = state.travelMode,
                palette = palette,
                onSelectMode = onSelectMode,
            )

            // Primary Start Navigation pill + Collapsible Steps toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onStartNav,
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.blue,
                        contentColor = palette.onBlue,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("开始导航"),
                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                    )
                }
                OutlinedButton(
                    onClick = onToggleSteps,
                    shape = SolShapes.Pill,
                    border = BorderStroke(0.9.dp, palette.border),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                    modifier = Modifier.height(48.dp),
                ) {
                    Text(
                        text = if (stepsExpanded) "收起步骤" else "路线步骤",
                        style = SolType.Label.copy(fontSize = 14.sp),
                        color = palette.ink,
                    )
                }
            }
        } else {
            // Active Turn-by-Turn Banner
            val activeStep = route.steps.getOrNull(state.activeStepIndex)
            if (activeStep != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.blueContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(palette.blue),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${state.activeStepIndex + 1}",
                                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold),
                                color = palette.onBlue,
                            )
                        }
                        Text(
                            text = activeStep.instructionZh,
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, lineHeight = 20.sp),
                            color = palette.onBlueContainer,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Voice Navigation Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onNextStep,
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.blue,
                        contentColor = palette.onBlue,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("下一步"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                    )
                }
                OutlinedButton(
                    onClick = onReplayStep,
                    shape = SolShapes.Pill,
                    border = BorderStroke(0.9.dp, palette.border),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(46.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("重播"),
                        style = SolType.Label.copy(fontSize = 14.sp),
                        color = palette.ink,
                    )
                }
                OutlinedButton(
                    onClick = onToggleSteps,
                    shape = SolShapes.Pill,
                    border = BorderStroke(0.9.dp, palette.border),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(46.dp),
                ) {
                    Text(
                        text = if (stepsExpanded) "收起" else "步骤",
                        style = SolType.Label.copy(fontSize = 14.sp),
                        color = palette.ink,
                    )
                }
                OutlinedButton(
                    onClick = onStopNav,
                    shape = SolShapes.Pill,
                    border = BorderStroke(0.9.dp, palette.red.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(46.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("结束"),
                        style = SolType.Label.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.red,
                    )
                }
            }
        }

        // Collapsible Turn-by-Turn Steps Drawer
        AnimatedVisibility(
            visible = stepsExpanded,
            enter = fadeIn(tween(150)) + expandVertically(tween(200)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(160)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HorizontalDivider(color = palette.hairline, thickness = 0.75.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 224.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    route.steps.forEachIndexed { idx, step ->
                        val isActive = idx == state.activeStepIndex
                        Surface(
                            onClick = { onSelectStep(idx) },
                            shape = RoundedCornerShape(14.dp),
                            color = if (isActive) palette.blueContainer else palette.surfaceHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(if (isActive) palette.blue else palette.border),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${idx + 1}",
                                        style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                                        color = if (isActive) palette.onBlue else palette.ink,
                                    )
                                }
                                Text(
                                    text = step.instructionZh,
                                    style = SolType.Body.copy(
                                        fontSize = 14.sp,
                                        lineHeight = 19.sp,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = if (isActive) palette.onBlueContainer else palette.ink,
                                    modifier = Modifier.weight(1f),
                                )
                                if (step.distanceMeters >= 1.0) {
                                    Text(
                                        text = SolOpenMapEngine.formatDistanceZh(step.distanceMeters),
                                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                                        color = if (isActive) palette.blue else palette.ink3,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TravelModeSegmentedBar(
    activeMode: MapTravelMode,
    palette: OrbitPalette,
    onSelectMode: (MapTravelMode) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MapTravelMode.entries.forEach { mode ->
                val selected = activeMode == mode
                Surface(
                    onClick = { onSelectMode(mode) },
                    shape = RoundedCornerShape(11.dp),
                    color = if (selected) palette.sheetBg else Color.Transparent,
                    shadowElevation = if (selected) 2.dp else 0.dp,
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = mode.labelZh,
                            style = SolType.Label.copy(
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (selected) palette.blue else palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// COMPACT LAYER & CACHE SETTINGS MODAL POPOVER
// =============================================================================

@Composable
private fun MapSettingsPopoverCard(
    state: OpenMapState,
    focusLat: Double,
    focusLon: Double,
    focusTitle: String,
    palette: OrbitPalette,
    onSelectLayer: (OpenMapLayer) -> Unit,
    onClearCache: () -> Unit,
    onClose: () -> Unit,
) {
    val gcjPair = remember(focusLat, focusLon) {
        SolOpenMapEngine.wgs84ToGcj02(focusLat, focusLon)
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = palette.sheetBg,
        border = BorderStroke(0.75.dp, palette.border),
        shadowElevation = 14.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("图层与离线缓存"),
                    style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    color = palette.ink,
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(palette.surfaceHigh)
                        .clickable { onClose() },
                    contentAlignment = Alignment.Center,
                ) {
                    CloseGlyph(color = palette.ink2, modifier = Modifier.size(14.dp))
                }
            }

            // 2x2 Layer Switcher
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val layers = OpenMapLayer.entries
                for (rowIdx in 0 until layers.size step 2) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        for (colIdx in rowIdx until min(rowIdx + 2, layers.size)) {
                            val layer = layers[colIdx]
                            val selected = state.activeLayer == layer
                            Surface(
                                onClick = { onSelectLayer(layer) },
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) palette.blueContainer else palette.surfaceHigh,
                                border = BorderStroke(
                                    width = if (selected) 1.25.dp else 0.75.dp,
                                    color = if (selected) palette.blue else palette.border,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = layer.cleanDisplayLabel(),
                                        style = SolType.Label.copy(
                                            fontSize = 14.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (selected) palette.onBlueContainer else palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = palette.hairline, thickness = 0.75.dp)

            // Dual WGS-84 & GCJ-02 Coordinate Inspector
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "双坐标系 · $focusTitle",
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.surfaceHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "WGS-84",
                                style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink3,
                            )
                            Text(
                                text = "${SolOpenMapEngine.formatCoord(focusLat)}, ${SolOpenMapEngine.formatCoord(focusLon)}",
                                style = SolType.Caption.copy(
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = palette.ink,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "GCJ-02",
                                style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink3,
                            )
                            Text(
                                text = "${SolOpenMapEngine.formatCoord(gcjPair.first)}, ${SolOpenMapEngine.formatCoord(gcjPair.second)}",
                                style = SolType.Caption.copy(
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = palette.ink,
                            )
                        }
                    }
                }
            }

            // 1-Tap Offline Tile Cache Management
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.surfaceHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "离线缓存 ${SolOpenMapEngine.formatCacheSizeMb(state.cachedTileBytes)}",
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = "${state.cachedTileCount} 个本地瓦片 · 100 MB 自动 LRU",
                            style = SolType.Caption.copy(fontSize = 12.sp),
                            color = palette.ink3,
                        )
                    }
                    Surface(
                        onClick = onClearCache,
                        enabled = state.cachedTileCount > 0,
                        shape = SolShapes.Pill,
                        color = if (state.cachedTileCount > 0) palette.redSoft else palette.border.copy(alpha = 0.4f),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("清空"),
                            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            color = if (state.cachedTileCount > 0) palette.red else palette.ink3,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            // Attribution
            Text(
                text = "Sol 原生引擎 · ${state.activeLayer.attribution}",
                style = SolType.Caption.copy(fontSize = 12.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// =============================================================================
// FLOATING CONTROL BUTTONS, DYNAMIC SCALE BAR & MINIMAL VECTOR GLYPHS
// =============================================================================

@Composable
private fun FloatingMapCircleButton(
    palette: OrbitPalette,
    effectiveDark: Boolean,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    icon: @Composable (tint: Color) -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (highlighted) {
            palette.blueContainer.copy(alpha = 0.94f)
        } else {
            palette.sheetBg.copy(alpha = if (effectiveDark) 0.90f else 0.94f)
        },
        border = BorderStroke(
            width = 0.75.dp,
            color = if (highlighted) palette.blue.copy(alpha = 0.65f) else palette.border.copy(alpha = 0.85f),
        ),
        shadowElevation = 5.dp,
        modifier = Modifier.size(44.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            icon(if (highlighted) palette.blue else palette.ink)
        }
    }
}

private data class ScaleBarSpec(
    val label: String,
    val widthDp: Float,
)

private fun computeScaleBar(
    lat: Double,
    zoom: Double,
    tileBasePx: Double,
    density: Float,
): ScaleBarSpec {
    val metersPerPhysicalPx = SolOpenMapEngine.metersPerPixel(lat, zoom) *
        (SolOpenMapEngine.TILE_SIZE_PX.toDouble() / tileBasePx.coerceAtLeast(1.0))
    val metersPerDp = metersPerPhysicalPx * density.coerceAtLeast(1f)
    val maxTargetMeters = metersPerDp * 104.0

    var chosen = SCALE_BAR_METERS_STEPS.first()
    for (step in SCALE_BAR_METERS_STEPS) {
        if (step <= maxTargetMeters) {
            chosen = step
        } else {
            break
        }
    }
    val widthDp = (chosen / metersPerDp.coerceAtLeast(1e-6)).toFloat().coerceIn(44f, 112f)
    val label = if (chosen >= 1_000) "${chosen / 1_000} km" else "$chosen m"
    return ScaleBarSpec(label = label, widthDp = widthDp)
}

@Composable
private fun ScaleBarBadge(
    label: String,
    barWidthDp: Float,
    effectiveDark: Boolean,
    palette: OrbitPalette,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = palette.sheetBg.copy(alpha = if (effectiveDark) 0.78f else 0.84f),
        border = BorderStroke(0.5.dp, palette.border.copy(alpha = 0.65f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Subtle North compass glyph
            Text(
                text = "N",
                style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                color = palette.red,
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = label,
                    style = SolType.Label.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
                Canvas(
                    modifier = Modifier
                        .width(barWidthDp.dp)
                        .height(5.dp),
                ) {
                    val stroke = 1.6.dp.toPx()
                    val yBottom = size.height - stroke * 0.5f
                    drawLine(
                        color = palette.ink,
                        start = Offset(stroke * 0.5f, 0f),
                        end = Offset(stroke * 0.5f, yBottom),
                        strokeWidth = stroke,
                    )
                    drawLine(
                        color = palette.ink,
                        start = Offset(0f, yBottom),
                        end = Offset(size.width, yBottom),
                        strokeWidth = stroke,
                    )
                    drawLine(
                        color = palette.ink,
                        start = Offset(size.width - stroke * 0.5f, 0f),
                        end = Offset(size.width - stroke * 0.5f, yBottom),
                        strokeWidth = stroke,
                    )
                }
            }
        }
    }
}

/**
 * Tasteful topographic cartographic fallback drawn for uncached offline tiles so the viewport
 * stays calm, textured, and readable instead of displaying stark blank white/black squares.
 */
private fun DrawScope.drawTopographicFallbackTile(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    tileX: Int,
    tileY: Int,
    isDark: Boolean,
) {
    val bgColor = if (isDark) Color(0xFF101827) else Color(0xFFECE9E0)
    val majorGrid = if (isDark) Color(0x1E94A3B8) else Color(0x2264748B)
    val minorGrid = if (isDark) Color(0x1094A3B8) else Color(0x1464748B)
    val contourColor = if (isDark) Color(0x1638BDF8) else Color(0x1464748B)

    drawRect(
        color = bgColor,
        topLeft = Offset(left, top),
        size = Size(width, height),
    )

    // Subtle tile boundary & quadrant hairlines
    val strokePx = 1f
    drawLine(majorGrid, Offset(left, top), Offset(left + width, top), strokeWidth = strokePx)
    drawLine(majorGrid, Offset(left, top), Offset(left, top + height), strokeWidth = strokePx)
    drawLine(
        minorGrid,
        Offset(left + width * 0.5f, top),
        Offset(left + width * 0.5f, top + height),
        strokeWidth = strokePx,
    )
    drawLine(
        minorGrid,
        Offset(left, top + height * 0.5f),
        Offset(left + width, top + height * 0.5f),
        strokeWidth = strokePx,
    )

    // Delicate topographic arc accent keyed deterministically to (tileX, tileY)
    val parity = ((tileX xor tileY) and 1) == 0
    val arcOrigin = if (parity) Offset(left, top) else Offset(left + width, top + height)
    val startAngle = if (parity) 0f else 180f
    val r1 = min(width, height) * 0.42f
    val r2 = min(width, height) * 0.72f
    drawArc(
        color = contourColor,
        startAngle = startAngle,
        sweepAngle = 90f,
        useCenter = false,
        topLeft = Offset(arcOrigin.x - r1, arcOrigin.y - r1),
        size = Size(r1 * 2f, r1 * 2f),
        style = Stroke(width = 1.1f),
    )
    drawArc(
        color = contourColor,
        startAngle = startAngle,
        sweepAngle = 90f,
        useCenter = false,
        topLeft = Offset(arcOrigin.x - r2, arcOrigin.y - r2),
        size = Size(r2 * 2f, r2 * 2f),
        style = Stroke(width = 0.9f),
    )
}

private fun OpenMapLayer.cleanDisplayLabel(): String = when (this) {
    OpenMapLayer.OSM_STANDARD -> "标准街道"
    OpenMapLayer.CARTO_LIGHT -> "极简浅色"
    OpenMapLayer.CARTO_DARK -> "暗夜原生"
    OpenMapLayer.OPEN_TOPO -> "地形等高线"
}

// =============================================================================
// CRISP PURE COMPOSE CANVAS VECTOR GLYPHS (ZERO EXTERNAL ICON DEPENDENCIES)
// =============================================================================

@Composable
private fun SearchGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.11f
        val r = size.minDimension * 0.34f
        val center = Offset(size.width * 0.43f, size.height * 0.43f)
        drawCircle(color = color, radius = r, center = center, style = Stroke(width = sw))
        drawLine(
            color = color,
            start = Offset(center.x + r * 0.72f, center.y + r * 0.72f),
            end = Offset(size.width * 0.90f, size.height * 0.90f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun CloseGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.13f
        val inset = size.minDimension * 0.18f
        drawLine(
            color = color,
            start = Offset(inset, inset),
            end = Offset(size.width - inset, size.height - inset),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(size.width - inset, inset),
            end = Offset(inset, size.height - inset),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun PlusGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.12f
        val inset = size.minDimension * 0.16f
        val midX = size.width * 0.5f
        val midY = size.height * 0.5f
        drawLine(color, Offset(inset, midY), Offset(size.width - inset, midY), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(midX, inset), Offset(midX, size.height - inset), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
private fun MinusGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.12f
        val inset = size.minDimension * 0.16f
        val midY = size.height * 0.5f
        drawLine(color, Offset(inset, midY), Offset(size.width - inset, midY), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
private fun LocateGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.10f
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val r = size.minDimension * 0.28f
        drawCircle(color = color, radius = r, center = Offset(cx, cy), style = Stroke(width = sw))
        drawCircle(color = color, radius = size.minDimension * 0.10f, center = Offset(cx, cy))
        val outer = size.minDimension * 0.46f
        val inner = r + sw * 0.5f
        drawLine(color, Offset(cx, cy - outer), Offset(cx, cy - inner), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(cx, cy + inner), Offset(cx, cy + outer), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(cx - outer, cy), Offset(cx - inner, cy), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(cx + inner, cy), Offset(cx + outer, cy), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
private fun MoonGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.10f
        val path = Path().apply {
            val w = size.width
            val h = size.height
            moveTo(w * 0.62f, h * 0.14f)
            cubicTo(w * 0.30f, h * 0.18f, w * 0.14f, h * 0.48f, w * 0.26f, h * 0.74f)
            cubicTo(w * 0.38f, h * 0.94f, w * 0.72f, h * 0.94f, w * 0.86f, h * 0.72f)
            cubicTo(w * 0.62f, h * 0.76f, w * 0.44f, h * 0.58f, w * 0.48f, h * 0.34f)
            cubicTo(w * 0.50f, h * 0.24f, w * 0.55f, h * 0.18f, w * 0.62f, h * 0.14f)
            close()
        }
        drawPath(path = path, color = color, style = Stroke(width = sw, join = StrokeJoin.Round))
    }
}

@Composable
private fun SunGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.10f
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val r = size.minDimension * 0.21f
        drawCircle(color = color, radius = r, center = Offset(cx, cy), style = Stroke(width = sw))
        val inner = size.minDimension * 0.34f
        val outer = size.minDimension * 0.46f
        for (i in 0 until 8) {
            val angle = i * (Math.PI / 4.0)
            val cosA = kotlin.math.cos(angle).toFloat()
            val sinA = kotlin.math.sin(angle).toFloat()
            drawLine(
                color = color,
                start = Offset(cx + inner * cosA, cy + inner * sinA),
                end = Offset(cx + outer * cosA, cy + outer * sinA),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun LayersGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.095f
        val w = size.width
        val h = size.height
        val topDiamond = Path().apply {
            moveTo(w * 0.5f, h * 0.14f)
            lineTo(w * 0.88f, h * 0.34f)
            lineTo(w * 0.5f, h * 0.54f)
            lineTo(w * 0.12f, h * 0.34f)
            close()
        }
        drawPath(topDiamond, color = color, style = Stroke(width = sw, join = StrokeJoin.Round))

        val midChevron = Path().apply {
            moveTo(w * 0.14f, h * 0.54f)
            lineTo(w * 0.5f, h * 0.72f)
            lineTo(w * 0.86f, h * 0.54f)
        }
        drawPath(midChevron, color = color, style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))

        val botChevron = Path().apply {
            moveTo(w * 0.14f, h * 0.70f)
            lineTo(w * 0.5f, h * 0.88f)
            lineTo(w * 0.86f, h * 0.70f)
        }
        drawPath(botChevron, color = color, style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun PinGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.11f
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.90f)
            cubicTo(w * 0.18f, h * 0.62f, w * 0.18f, h * 0.14f, w * 0.5f, h * 0.14f)
            cubicTo(w * 0.82f, h * 0.14f, w * 0.82f, h * 0.62f, w * 0.5f, h * 0.90f)
            close()
        }
        drawPath(path, color = color, style = Stroke(width = sw, join = StrokeJoin.Round))
        drawCircle(color = color, radius = w * 0.12f, center = Offset(w * 0.5f, h * 0.42f))
    }
}
