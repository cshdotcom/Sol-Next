/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v10.0 Native Pure-Kotlin Quadtree Navigation Map Engine)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.map

import ai.sol.next.core.net.SolSharedHttp
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.util.LruCache
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

enum class MapTravelMode(val osrmProfile: String, val labelZh: String) {
    DRIVING("driving", "驾车"),
    WALKING("foot", "步行"),
    CYCLING("bike", "骑行"),
}

enum class OpenMapLayer(
    val id: String,
    val labelZh: String,
    val tileUrl: String,
    val attribution: String,
) {
    OSM_STANDARD(
        id = "osm",
        labelZh = "标准街道 (OSM)",
        tileUrl = "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
        attribution = "© OpenStreetMap contributors",
    ),
    CARTO_LIGHT(
        id = "carto_light",
        labelZh = "极简浅色",
        tileUrl = "https://a.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}.png",
        attribution = "© OSM & CARTO",
    ),
    CARTO_DARK(
        id = "carto_dark",
        labelZh = "暗夜导航",
        tileUrl = "https://a.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png",
        attribution = "© OSM & CARTO Dark Matter",
    ),
    OPEN_TOPO(
        id = "topo",
        labelZh = "地形等高线",
        tileUrl = "https://a.tile.opentopomap.org/{z}/{x}/{y}.png",
        attribution = "© OpenTopoMap (CC-BY-SA)",
    );

    fun mirrorTileUrls(): List<String> = when (this) {
        OSM_STANDARD -> listOf(
            "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
            "https://a.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}.png",
        )
        CARTO_LIGHT -> listOf(
            "https://a.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}.png",
            "https://b.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}.png",
            "https://c.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}.png",
            "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
        )
        CARTO_DARK -> listOf(
            "https://a.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png",
            "https://b.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png",
            "https://c.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png",
            "https://d.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png",
        )
        OPEN_TOPO -> listOf(
            "https://a.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://b.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://c.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
        )
    }

    companion object {
        fun fromId(id: String): OpenMapLayer =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) } ?: OSM_STANDARD
    }
}

data class MapPlace(
    val name: String,
    val displayName: String,
    val lat: Double,
    val lon: Double,
    val category: String = "",
    val isOffline: Boolean = false,
)

data class NavStep(
    val instructionZh: String,
    val distanceMeters: Double,
    val lat: Double,
    val lon: Double,
)

data class NavRoute(
    val mode: MapTravelMode,
    val origin: MapPlace,
    val destination: MapPlace,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val polylineCoords: List<Pair<Double, Double>>,
    val steps: List<NavStep>,
    val isOfflineEstimate: Boolean = false,
    val straightDistanceMeters: Double = distanceMeters,
    val bearingDegrees: Double = 0.0,
    val compassDirectionZh: String = "",
)

data class OpenMapState(
    val myLat: Double = 39.9042,
    val myLon: Double = 116.4074,
    val hasGpsFix: Boolean = false,
    val selectedOrigin: MapPlace? = null,
    val activeLayer: OpenMapLayer = OpenMapLayer.OSM_STANDARD,
    val travelMode: MapTravelMode = MapTravelMode.DRIVING,
    val searching: Boolean = false,
    val routing: Boolean = false,
    val searchResults: List<MapPlace> = emptyList(),
    val selectedPlace: MapPlace? = null,
    val activeRoute: NavRoute? = null,
    val navigating: Boolean = false,
    val activeStepIndex: Int = 0,
    val statusNote: String = "当前位置 · 156 离线地标就绪",
    val cachedTileCount: Int = 0,
    val cachedTileBytes: Long = 0L,
    val cachedTileMb: Double = 0.0,
    val tileCacheEpoch: Int = 0,
    val nightMode: Boolean = false,
)

/**
 * Resolved ancestor quadtree tile crop used by the GPU Compose Canvas renderer to smoothly
 * stretch cached parent tiles (`z-1..z-3`) while finer zoom tiles are loading or unavailable offline.
 */
data class ParentTileFallback(
    val bitmap: Bitmap,
    val srcLeft: Int,
    val srcTop: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val parentZ: Int,
    val parentX: Int,
    val parentY: Int,
)

/**
 * Disk-backed LRU Offline Tile Cache (`<filesDir>/sol_map_tiles/<layer>/<z>_<x>_<y>.png`).
 * - Zero external dependencies, atomic temp-file writes, sub-2ms offline hits.
 * - Capped strictly at [maxBytes] (default 100 MB) with automatic oldest-LRU eviction.
 * - Reports live tile count and byte usage back to [SolOpenMapEngine].
 */
class SolMapTileCache(
    private val rootDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val onStatsChanged: (count: Int, bytes: Long) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var initialized = false
    private var tileCount = 0
    private var totalBytes = 0L

    private fun sanitizeLayer(layerId: String): String {
        val cleaned = buildString(layerId.length) {
            for (ch in layerId) {
                if (ch.isLetterOrDigit() || ch == '_' || ch == '-') {
                    append(ch.lowercaseChar())
                }
            }
        }
        return cleaned.ifBlank { OpenMapLayer.OSM_STANDARD.id }
    }

    private fun tileFile(layerId: String, z: Int, x: Int, y: Int): File {
        val layerDir = File(rootDir, sanitizeLayer(layerId))
        return File(layerDir, "${z}_${x}_${y}.png")
    }

    private fun ensureStatsScannedLocked() {
        if (initialized) return
        var count = 0
        var bytes = 0L
        if (rootDir.isDirectory) {
            rootDir.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    child.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".png")) {
                            val len = f.length()
                            if (len > 0L) {
                                count++
                                bytes += len
                            } else {
                                runCatching { f.delete() }
                            }
                        } else if (f.isFile && f.name.contains(".tmp.")) {
                            runCatching { f.delete() }
                        }
                    }
                }
            }
        }
        tileCount = count
        totalBytes = bytes
        initialized = true
    }

    fun scanStats(): Pair<Int, Long> {
        val snapshot = synchronized(lock) {
            initialized = false
            ensureStatsScannedLocked()
            tileCount to totalBytes
        }
        onStatsChanged(snapshot.first, snapshot.second)
        return snapshot
    }

    fun get(layerId: String, z: Int, x: Int, y: Int): ByteArray? {
        val file = tileFile(layerId, z, x, y)
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (!isValidImageBytes(bytes)) {
            runCatching { file.delete() }
            return null
        }
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > MTIME_TOUCH_INTERVAL_MS) {
            runCatching { file.setLastModified(now) }
        }
        return bytes
    }

    fun put(layerId: String, z: Int, x: Int, y: Int, bytes: ByteArray): Boolean {
        if (!isValidImageBytes(bytes)) return false
        val target = tileFile(layerId, z, x, y)
        val layerDir = target.parentFile ?: return false
        if (!layerDir.exists() && !layerDir.mkdirs() && !layerDir.isDirectory) {
            return false
        }

        val tmp = File(layerDir, "${z}_${x}_${y}.tmp.${Thread.currentThread().id}.${System.nanoTime()}")
        val wrote = runCatching {
            tmp.writeBytes(bytes)
            true
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { tmp.delete() }
            return false
        }

        val snapshot: Pair<Int, Long> = synchronized(lock) {
            ensureStatsScannedLocked()
            val existed = target.isFile
            val oldSize = if (existed) target.length() else 0L
            val committed = if (tmp.renameTo(target)) {
                true
            } else {
                // Fallback when destination exists on filesystems that disallow atomic overwrite via renameTo
                runCatching { target.delete() }
                if (tmp.renameTo(target)) {
                    true
                } else {
                    runCatching { tmp.delete() }
                    false
                }
            }
            if (!committed) {
                null
            } else {
                val newSize = bytes.size.toLong()
                runCatching { target.setLastModified(System.currentTimeMillis()) }
                if (existed) {
                    totalBytes = (totalBytes - oldSize + newSize).coerceAtLeast(0L)
                } else {
                    tileCount++
                    totalBytes += newSize
                }
                if (totalBytes > maxBytes) {
                    evictOldestLocked()
                }
                tileCount to totalBytes
            }
        } ?: return false

        onStatsChanged(snapshot.first, snapshot.second)
        return true
    }

    private fun evictOldestLocked() {
        val targetBytes = (maxBytes * EVICTION_TARGET_RATIO).toLong()
        val files = ArrayList<File>(tileCount.coerceAtLeast(64))
        if (rootDir.isDirectory) {
            rootDir.listFiles()?.forEach { dir ->
                if (dir.isDirectory) {
                    dir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".png")) {
                            files.add(f)
                        }
                    }
                }
            }
        }
        files.sortBy { it.lastModified() }

        var bytesNow = files.sumOf { it.length() }
        var countNow = files.size
        for (f in files) {
            if (bytesNow <= targetBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                bytesNow = (bytesNow - len).coerceAtLeast(0L)
                countNow = (countNow - 1).coerceAtLeast(0)
            }
        }
        tileCount = countNow
        totalBytes = bytesNow
    }

    fun clear(): Int {
        val removed = synchronized(lock) {
            var deleted = 0
            if (rootDir.isDirectory) {
                rootDir.listFiles()?.forEach { child ->
                    if (child.isDirectory) {
                        child.listFiles()?.forEach { f ->
                            val isTile = f.isFile && f.name.endsWith(".png")
                            if (runCatching { f.delete() }.getOrDefault(false) && isTile) {
                                deleted++
                            }
                        }
                        runCatching { child.delete() }
                    } else if (child.isFile) {
                        val isTile = child.name.endsWith(".png")
                        if (runCatching { child.delete() }.getOrDefault(false) && isTile) {
                            deleted++
                        }
                    }
                }
            }
            tileCount = 0
            totalBytes = 0L
            initialized = true
            deleted
        }
        onStatsChanged(0, 0L)
        return removed
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 100L * 1024L * 1024L
        private const val EVICTION_TARGET_RATIO: Double = 0.88
        private const val MTIME_TOUCH_INTERVAL_MS: Long = 30_000L

        internal fun isValidImageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 64) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val isPng = b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
            val isJpeg = b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF
            val isWebp = b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46
            return isPng || isJpeg || isWebp
        }
    }
}

private data class OfflineGeoEntry(
    val name: String,
    val displayName: String,
    val lat: Double,
    val lon: Double,
    val category: String,
    val aliases: String,
)

private data class ScoredOfflineGeo(
    val entry: OfflineGeoEntry,
    val score: Int,
    val distMeters: Double,
)

/**
 * Native Pure-Kotlin GPU-Ready Quadtree Slippy-Tile Navigation Map Engine for Sol Next:
 * - 2-Level Tile Bitmap Engine: L1 in-memory `LruCache<String, Bitmap>` (~16 MB / ~120 decoded tiles)
 *   sitting in front of L2 100 MB Disk LRU `SolMapTileCache` (<2ms offline hits)
 * - Pure Kotlin Web Mercator slippy-map projection, parent-tile quadtree fallback (`z-1..z-3`),
 *   predictive pan-velocity tile prefetching, and Douglas-Peucker polyline simplification
 * - Built-in 156 China & Global City / Airport / HSR Station / Landmark Offline Gazetteer (0ms search)
 * - Exact WGS-84 ↔ GCJ-02 Coordinate Conversion + Vincenty/Haversine Geodesy + Compass Bearing
 * - Zero-Fail Routing: Live OSRM road-snapped turn-by-turn routing with automatic offline great-circle fallback
 * - Turn-by-turn voice navigation state machine wired to on-device neural voice (`app.voiceSpeaker`)
 * - Unified Agent Tool Bridge (`handleAgentToolCall`) for conversational map search, route planning & cache control
 */
class SolOpenMapEngine(private val context: Context) {
    private val appContext: Context = context.applicationContext
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val tileDiskDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_DISK_DECODES)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val tileNetDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_TILE_FETCHES)
    private val tileScope = CoroutineScope(SupervisorJob() + tileDiskDispatcher)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val tileClient by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
    }

    private val tileCache: SolMapTileCache by lazy {
        SolMapTileCache(
            rootDir = File(appContext.filesDir, TILE_CACHE_DIR_NAME),
            maxBytes = SolMapTileCache.DEFAULT_MAX_BYTES,
            onStatsChanged = { count, bytes ->
                sharedState.update {
                    it.copy(
                        cachedTileCount = count,
                        cachedTileBytes = bytes,
                        cachedTileMb = bytes / BYTES_PER_MB,
                    )
                }
            },
        )
    }

    /**
     * L1 in-memory decoded tile bitmap cache (~16 MB budget, ~120+ RGB_565 256×256 tiles).
     * Evicted bitmaps are intentionally left for GC (never explicitly recycled) so active GPU
     * RenderThread frames never encounter a recycled Bitmap.
     */
    private val l1BitmapCache = object : LruCache<String, Bitmap>(L1_TILE_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(1)
    }

    private val inFlightLock = Any()
    private val inFlightCallbacks = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private val failedTileAtMs = ConcurrentHashMap<String, Long>()
    private val diskMissKeys = ConcurrentHashMap<String, Boolean>()

    private val tileFrameCounter = MutableStateFlow(0)
    val tileFrameVersion: StateFlow<Int> = tileFrameCounter.asStateFlow()

    @Volatile
    private var lastPrefetchSig: Long = Long.MIN_VALUE

    @Volatile
    private var lastPrefetchMs: Long = 0L

    @Volatile
    private var userManuallySelectedLayer: Boolean = false

    @Volatile
    private var userManuallyToggledNight: Boolean = false

    private val navLocationLock = Any()
    private val navLocationGeneration = AtomicLong(0L)
    private var navLocationManager: LocationManager? = null
    private var navLocationListener: LocationListener? = null
    private var oneShotCancelSignal: CancellationSignal? = null
    private var lastAcceptedLocation: Location? = null
    @Volatile
    private var navSpeakCallback: ((String) -> Unit)? = null
    @Volatile
    private var lastPreAnnouncedStepIndex: Int = -1

    val state: StateFlow<OpenMapState> = sharedState.asStateFlow()

    init {
        if (singleton == null) {
            synchronized(Companion) {
                if (singleton == null) {
                    singleton = this
                }
            }
        }
        val solApp = appContext as? ai.sol.next.SolNextApp
        if (solApp != null) {
            // Observe SolNextApp's eager process-wide liveActivityCount (registered in Application.onCreate)
            // so transient secondary Activities closing (2 -> 1) never tear down active GPS navigation.
            solApp.registerOnAllActivitiesDestroyedListener {
                if (solApp.liveActivityCount.get() <= 0) {
                    cleanup()
                }
            }
        }
        bgScope.launch {
            runCatching { tileCache.scanStats() }
        }
    }

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /**
     * Safely reads the freshest/most accurate last-known native Android location across
     * GPS / Network / Passive (and Fused on API 31+) without crashing when permission is denied.
     */
    @SuppressLint("MissingPermission")
    fun refreshMyLocation(): Boolean {
        if (!hasLocationPermission()) {
            sharedState.update {
                it.copy(
                    statusNote = "未授予系统定位权限，当前默认显示北京天安门（可直接搜地点或授权定位）",
                )
            }
            return false
        }

        val lm = runCatching {
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        }.getOrNull()
        if (lm == null) {
            sharedState.update { it.copy(statusNote = "当前设备未提供系统定位服务") }
            return false
        }

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }

        val candidates = providers.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }

        val best = pickBestLocation(candidates)
        if (best != null) {
            applyLocationFix(best)
            val ageMs = System.currentTimeMillis() - best.time
            if (ageMs > 120_000L) {
                requestOneShotCurrentLocation(lm)
            }
            return true
        }

        requestOneShotCurrentLocation(lm)
        sharedState.update {
            it.copy(statusNote = "正在等待本机 GPS/网络定位信号，请稍后再点定位或直接搜索地点")
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun requestOneShotCurrentLocation(lm: LocationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !hasLocationPermission()) return
        val candidateProviders = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }
        val activeProvider = candidateProviders.firstOrNull { provider ->
            runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)
        } ?: return

        val signal = CancellationSignal()
        synchronized(navLocationLock) {
            runCatching { oneShotCancelSignal?.cancel() }
            oneShotCancelSignal = signal
        }

        runCatching {
            lm.getCurrentLocation(activeProvider, signal, appContext.mainExecutor) { loc ->
                synchronized(navLocationLock) {
                    if (oneShotCancelSignal === signal) {
                        oneShotCancelSignal = null
                    }
                }
                if (loc != null) {
                    applyLocationFix(loc)
                }
            }
        }.onFailure {
            synchronized(navLocationLock) {
                if (oneShotCancelSignal === signal) {
                    oneShotCancelSignal = null
                }
            }
        }
    }

    /**
     * Timestamp + accuracy + provider arbitration to prevent coarse/stale Network fixes
     * from interleaving with higher-accuracy GPS/Fused fixes and corrupting turn-by-turn navigation.
     */
    private fun acceptLocationIfBetter(candidate: Location, isNavigating: Boolean): Boolean {
        if (!candidate.latitude.isFinite() || !candidate.longitude.isFinite()) return false
        if (candidate.latitude !in -90.0..90.0 || candidate.longitude !in -180.0..180.0) return false

        synchronized(navLocationLock) {
            val currentBest = lastAcceptedLocation
            if (!isBetterLocation(candidate, currentBest, isNavigating)) {
                return false
            }
            lastAcceptedLocation = Location(candidate)
            return true
        }
    }

    private fun isBetterLocation(candidate: Location, currentBest: Location?, isNavigating: Boolean): Boolean {
        val candidateAcc = if (candidate.hasAccuracy() && candidate.accuracy > 0f) candidate.accuracy else 999f
        if (currentBest == null) {
            return !isNavigating || candidateAcc <= MAX_NAV_FIX_ACCURACY_METERS * 2f
        }

        val timeDeltaMs = if (candidate.elapsedRealtimeNanos > 0L && currentBest.elapsedRealtimeNanos > 0L) {
            (candidate.elapsedRealtimeNanos - currentBest.elapsedRealtimeNanos) / 1_000_000L
        } else {
            candidate.time - currentBest.time
        }

        val freshnessWindowMs = if (isNavigating) 25_000L else 120_000L
        val isSignificantlyNewer = timeDeltaMs > freshnessWindowMs
        val isSignificantlyOlder = timeDeltaMs < -freshnessWindowMs
        val isNewer = timeDeltaMs > 0L

        if (isSignificantlyOlder) return false
        if (timeDeltaMs < -2_000L) return false // Reject out-of-order stale fix from another provider

        val currentAcc = if (currentBest.hasAccuracy() && currentBest.accuracy > 0f) currentBest.accuracy else 999f
        val accuracyDelta = candidateAcc - currentAcc
        val isMoreAccurate = accuracyDelta < 0f
        val isSignificantlyLessAccurate = accuracyDelta > 35f

        if (isSignificantlyNewer) {
            // Even if significantly newer, don't replace a good GPS fix with a wildly coarse cell fix during active nav
            // unless the previous fix is stale beyond 60s.
            if (isNavigating && candidateAcc > MAX_NAV_FIX_ACCURACY_METERS && timeDeltaMs < 60_000L) {
                return false
            }
            return true
        }

        val curProvider = currentBest.provider.orEmpty()
        val candProvider = candidate.provider.orEmpty()
        val sameProvider = curProvider == candProvider
        val curIsHighPrecision = curProvider == LocationManager.GPS_PROVIDER ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && curProvider == LocationManager.FUSED_PROVIDER)
        val candIsNetwork = candProvider == LocationManager.NETWORK_PROVIDER

        // Block coarse Network fixes from interleaving over fresh GPS/Fused fixes during navigation
        if (curIsHighPrecision && candIsNetwork && timeDeltaMs <= 20_000L && accuracyDelta > 0f) {
            return false
        }

        return when {
            isMoreAccurate -> true
            isNewer && accuracyDelta <= 0f -> true
            isNewer && sameProvider && !isSignificantlyLessAccurate -> true
            isNewer && !isSignificantlyLessAccurate && candidateAcc <= MAX_NAV_FIX_ACCURACY_METERS && timeDeltaMs >= 5_000L -> true
            else -> false
        }
    }

    private fun applyLocationFix(loc: Location) {
        val wasNavigating = sharedState.value.navigating
        if (!acceptLocationIfBetter(loc, isNavigating = wasNavigating)) {
            return
        }
        val accMeters = loc.accuracy.takeIf { it > 0f }?.roundToInt()?.coerceAtLeast(1)
        val accPart = if (accMeters != null) " · 精度约 ${accMeters}m" else ""
        sharedState.update { cur ->
            cur.copy(
                myLat = loc.latitude,
                myLon = loc.longitude,
                hasGpsFix = true,
                statusNote = if (cur.navigating) {
                    cur.statusNote
                } else {
                    "已定位 (${formatCoord(loc.latitude)}, ${formatCoord(loc.longitude)})$accPart"
                },
            )
        }
        if (wasNavigating || sharedState.value.navigating) {
            evaluateNavigationProgress(loc.latitude, loc.longitude, loc.accuracy)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNavigationLocationUpdates(mode: MapTravelMode) {
        stopNavigationLocationUpdates()
        if (!hasLocationPermission()) return
        val lm = runCatching {
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        }.getOrNull() ?: return

        val minTimeMs = when (mode) {
            MapTravelMode.DRIVING -> 1_500L
            MapTravelMode.CYCLING -> 2_000L
            MapTravelMode.WALKING -> 2_500L
        }
        val minDistanceMeters = when (mode) {
            MapTravelMode.DRIVING -> 5f
            MapTravelMode.CYCLING -> 3f
            MapTravelMode.WALKING -> 2f
        }

        val myGen = navLocationGeneration.incrementAndGet()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (navLocationGeneration.get() != myGen || !sharedState.value.navigating) {
                    stopNavigationLocationUpdates()
                    return
                }
                applyLocationFix(location)
            }

            @Deprecated("Deprecated in Android API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }

        val availableProviders = runCatching { lm.allProviders }.getOrNull().orEmpty()
        // Prefer Android's native FUSED_PROVIDER on API 31+ to eliminate raw GPS/Network interleaving;
        // fall back to GPS + Network (protected by timestamp/accuracy arbitration) on older devices.
        val useFusedOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            LocationManager.FUSED_PROVIDER in availableProviders &&
            runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)

        val providers = if (useFusedOnly) {
            listOf(LocationManager.FUSED_PROVIDER)
        } else {
            buildList {
                if (LocationManager.GPS_PROVIDER in availableProviders) add(LocationManager.GPS_PROVIDER)
                if (LocationManager.NETWORK_PROVIDER in availableProviders) add(LocationManager.NETWORK_PROVIDER)
            }
        }
        if (providers.isEmpty()) return

        var registeredAny = false
        synchronized(navLocationLock) {
            if (navLocationGeneration.get() != myGen) return
            navLocationManager = lm
            navLocationListener = listener
            for (provider in providers) {
                val ok = runCatching {
                    lm.requestLocationUpdates(
                        provider,
                        minTimeMs,
                        minDistanceMeters,
                        listener,
                        Looper.getMainLooper(),
                    )
                    true
                }.getOrDefault(false)
                if (ok) registeredAny = true
            }
            if (!registeredAny) {
                navLocationManager = null
                navLocationListener = null
                runCatching { lm.removeUpdates(listener) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopNavigationLocationUpdates() {
        navLocationGeneration.incrementAndGet()
        val lm: LocationManager?
        val listener: LocationListener?
        val cancelSig: CancellationSignal?
        synchronized(navLocationLock) {
            lm = navLocationManager
            listener = navLocationListener
            cancelSig = oneShotCancelSignal
            navLocationManager = null
            navLocationListener = null
            oneShotCancelSignal = null
            lastAcceptedLocation = null
        }
        if (cancelSig != null) {
            runCatching { cancelSig.cancel() }
        }
        if (lm != null && listener != null) {
            runCatching { lm.removeUpdates(listener) }
        }
    }

    private fun evaluateNavigationProgress(lat: Double, lon: Double, accuracyMeters: Float) {
        val snap = sharedState.value
        val route = snap.activeRoute ?: return
        if (!snap.navigating || route.steps.isEmpty()) return
        // Ignore low-accuracy jitter fixes (> 80m) so cell-tower / urban-canyon jumps never corrupt maneuvers.
        if (accuracyMeters > MAX_NAV_FIX_ACCURACY_METERS) return

        val arrivalThresholdM = when (route.mode) {
            MapTravelMode.DRIVING -> 40.0
            MapTravelMode.CYCLING -> 30.0
            MapTravelMode.WALKING -> 22.0
        }
        val stepAdvanceThresholdM = when (route.mode) {
            MapTravelMode.DRIVING -> 45.0
            MapTravelMode.CYCLING -> 30.0
            MapTravelMode.WALKING -> 22.0
        }
        val preAnnounceThresholdM = when (route.mode) {
            MapTravelMode.DRIVING -> 150.0
            MapTravelMode.CYCLING -> 80.0
            MapTravelMode.WALKING -> 45.0
        }

        val curIdx = snap.activeStepIndex.coerceIn(0, route.steps.lastIndex)
        val distToDest = haversineDistanceMeters(lat, lon, route.destination.lat, route.destination.lon)
        // Only trigger automatic arrival near the end of the maneuver sequence so loop/round-trip routes
        // never prematurely terminate right after starting near the origin/destination.
        val nearEndOfRoute = route.steps.size <= 2 || curIdx >= (route.steps.lastIndex - MAX_STEP_LOOKAHEAD_WINDOW).coerceAtLeast(0)
        if (nearEndOfRoute && distToDest <= arrivalThresholdM) {
            val speak = navSpeakCallback
            stopNavigationLocationUpdates()
            navSpeakCallback = null
            lastPreAnnouncedStepIndex = -1
            sharedState.update { cur ->
                cur.copy(
                    navigating = false,
                    activeStepIndex = route.steps.lastIndex.coerceAtLeast(0),
                    statusNote = "已到达目的地「${route.destination.name}」 · 导航结束",
                )
            }
            runCatching { speak?.invoke("已到达目的地${route.destination.name}，本次语音导航结束。") }
            return
        }

        // Advance sequentially forward within a bounded index lookahead window instead of scanning
        // all remaining steps (prevents jumping across self-intersecting / loop routes).
        val windowEnd = (curIdx + MAX_STEP_LOOKAHEAD_WINDOW).coerceAtMost(route.steps.lastIndex)
        var reachedIdx: Int? = null
        var bestReachedDist = Double.POSITIVE_INFINITY
        for (i in (curIdx + 1)..windowEnd) {
            val step = route.steps[i]
            val dist = haversineDistanceMeters(lat, lon, step.lat, step.lon)
            if (dist <= stepAdvanceThresholdM && dist < bestReachedDist) {
                bestReachedDist = dist
                reachedIdx = i
            }
        }

        if (reachedIdx != null) {
            if (reachedIdx >= route.steps.lastIndex) {
                val speak = navSpeakCallback
                stopNavigationLocationUpdates()
                navSpeakCallback = null
                lastPreAnnouncedStepIndex = -1
                sharedState.update { cur ->
                    cur.copy(
                        navigating = false,
                        activeStepIndex = route.steps.lastIndex,
                        statusNote = "已到达目的地「${route.destination.name}」 · 导航结束",
                    )
                }
                runCatching { speak?.invoke("已到达目的地${route.destination.name}，本次语音导航结束。") }
            } else {
                val step = route.steps[reachedIdx]
                lastPreAnnouncedStepIndex = reachedIdx
                sharedState.update { cur ->
                    if (!cur.navigating) cur
                    else cur.copy(
                        activeStepIndex = reachedIdx,
                        statusNote = "语音导航中 · 第 ${reachedIdx + 1}/${route.steps.size} 步 · ${step.instructionZh}",
                    )
                }
                runCatching { navSpeakCallback?.invoke(step.instructionZh) }
            }
            return
        }

        val nextIdx = (curIdx + 1).coerceAtMost(route.steps.lastIndex)
        val nextStep = route.steps[nextIdx]
        val distToNext = haversineDistanceMeters(lat, lon, nextStep.lat, nextStep.lon)
        sharedState.update { cur ->
            if (!cur.navigating) cur
            else cur.copy(
                statusNote = "语音导航中 · 第 ${curIdx + 1}/${route.steps.size} 步 · 距下一路口 ${formatDistanceZh(distToNext)} · 距终点 ${formatDistanceZh(distToDest)}",
            )
        }
        if (nextIdx > curIdx && nextIdx < route.steps.lastIndex && distToNext <= preAnnounceThresholdM && lastPreAnnouncedStepIndex < nextIdx) {
            lastPreAnnouncedStepIndex = nextIdx
            runCatching { navSpeakCallback?.invoke("前方${formatDistanceZh(distToNext)}，${nextStep.instructionZh}") }
        }
    }

    private fun pickBestLocation(candidates: List<Location>): Location? {
        if (candidates.isEmpty()) return null
        val newestTime = candidates.maxOf { it.time }
        return candidates.minWithOrNull(
            compareBy<Location> { loc ->
                if (newestTime - loc.time <= 180_000L) 0 else 1
            }.thenBy { loc ->
                if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else 999_999f
            }.thenByDescending { it.time },
        )
    }

    /**
     * Fetches a map tile with Disk LRU offline caching:
     * 1. Returns cached PNG bytes from `<filesDir>/sol_map_tiles/<layer>/<z>_<x>_<y>.png` in < 2ms (100% offline).
     * 2. On cache miss, fetches across clean mirror tile servers, atomically persists to disk LRU cache, and returns PNG bytes.
     */
    fun fetchTileWithOfflineCache(layerId: String, z: Int, x: Int, y: Int): ByteArray? {
        if (z !in 0..20) return null
        val maxIndex = 1L shl z
        if (y < 0 || y.toLong() >= maxIndex) return null
        val wx = wrapTileX(x, z)

        val layer = OpenMapLayer.fromId(layerId)
        val cached = tileCache.get(layer.id, z, wx, y)
        if (cached != null) return cached

        return fetchTileFromNetworkAndCache(layer, z, wx, y)
    }

    private fun fetchTileFromNetworkAndCache(layer: OpenMapLayer, z: Int, x: Int, y: Int): ByteArray? {
        val urls = layer.mirrorTileUrls()
        for (template in urls) {
            val url = template
                .replace("{z}", z.toString())
                .replace("{x}", x.toString())
                .replace("{y}", y.toString())
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Accept", "image/png,image/webp,image/*;q=0.8")
                .build()

            val bytes = runCatching {
                tileClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bodyBytes = resp.body?.bytes() ?: return@use null
                    if (SolMapTileCache.isValidImageBytes(bodyBytes)) bodyBytes else null
                }
            }.getOrNull()

            if (bytes != null) {
                tileCache.put(layer.id, z, x, y, bytes)
                diskMissKeys.remove(tileKey(layer.id, z, x, y))
                return bytes
            }
        }
        return null
    }

    private fun decodeTileBitmap(bytes: ByteArray): Bitmap? = runCatching {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()

    /**
     * Synchronous O(1) L1 memory lookup for the GPU Compose Canvas draw pass.
     */
    fun getCachedTileBitmap(layerId: String, z: Int, x: Int, y: Int): Bitmap? {
        if (z !in 0..20) return null
        val maxIndex = 1L shl z
        if (y < 0 || y.toLong() >= maxIndex) return null
        val wx = wrapTileX(x, z)
        val layer = OpenMapLayer.fromId(layerId)
        return l1BitmapCache.get(tileKey(layer.id, z, wx, y))
    }

    /**
     * Walks ancestor quadtree levels `z-1..z-3` to find a cached parent tile from L1 memory ONLY (0ms, zero disk I/O
     * or PNG decode inside the Compose Canvas draw pass!). Missing ancestor tiles are promoted asynchronously on `tileScope`.
     */
    fun resolveCachedParentTile(layerId: String, z: Int, x: Int, y: Int): ParentTileFallback? {
        if (z !in 1..20) return null
        val maxIndex = 1L shl z
        if (y < 0 || y.toLong() >= maxIndex) return null
        val wx = wrapTileX(x, z)
        val layer = OpenMapLayer.fromId(layerId)

        for (delta in 1..3) {
            val parentZ = z - delta
            if (parentZ < 0) break
            val shift = 1 shl delta
            val px = wx shr delta
            val py = y shr delta
            val key = tileKey(layer.id, parentZ, px, py)

            val bmp = l1BitmapCache.get(key)
            if (bmp == null && !diskMissKeys.containsKey(key)) {
                promoteTileFromDiskAsync(layer.id, parentZ, px, py, key)
            }

            if (bmp != null) {
                val subX = wx and (shift - 1)
                val subY = y and (shift - 1)
                val tileW = bmp.width
                val tileH = bmp.height
                val srcLeft = (subX * tileW) / shift
                val srcTop = (subY * tileH) / shift
                val srcRight = ((subX + 1) * tileW) / shift
                val srcBottom = ((subY + 1) * tileH) / shift
                return ParentTileFallback(
                    bitmap = bmp,
                    srcLeft = srcLeft,
                    srcTop = srcTop,
                    srcWidth = (srcRight - srcLeft).coerceAtLeast(1),
                    srcHeight = (srcBottom - srcTop).coerceAtLeast(1),
                    parentZ = parentZ,
                    parentX = px,
                    parentY = py,
                )
            }
        }
        return null
    }

    /** Asynchronously promotes an L2 disk-cached ancestor tile into L1 memory off the UI draw thread. */
    private fun promoteTileFromDiskAsync(layerId: String, z: Int, x: Int, y: Int, key: String) {
        val shouldLaunch = synchronized(inFlightLock) {
            if (inFlightCallbacks.containsKey(key)) {
                false
            } else {
                inFlightCallbacks[key] = mutableListOf()
                true
            }
        }
        if (!shouldLaunch) return
        tileScope.launch {
            var bmp: Bitmap? = null
            try {
                val diskBytes = tileCache.get(layerId, z, x, y)
                if (diskBytes != null) {
                    bmp = decodeTileBitmap(diskBytes)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                bmp = null
            } finally {
                if (bmp != null) {
                    l1BitmapCache.put(key, bmp)
                    diskMissKeys.remove(key)
                    tileFrameCounter.update { it + 1 }
                } else {
                    if (diskMissKeys.size > MAX_NEGATIVE_CACHE_ENTRIES) {
                        diskMissKeys.clear()
                    }
                    diskMissKeys[key] = true
                }
                val callbacks = synchronized(inFlightLock) {
                    inFlightCallbacks.remove(key)
                }.orEmpty()
                for (cb in callbacks) {
                    runCatching { cb(bmp) }
                }
            }
        }
    }

    /**
     * 2-Level asynchronous tile bitmap loader:
     * L1 memory hit (0ms) -> L2 Disk LRU decode (<2ms on dedicated disk lane) ->
     * bounded network mirror fetch (max 6 concurrent fetches, deduplicated in-flight set) ->
     * caches into L1 + L2 and invokes [onReady] + bumps [tileFrameVersion] for Canvas redraw.
     */
    fun requestTileBitmap(
        layerId: String,
        z: Int,
        x: Int,
        y: Int,
        onReady: (Bitmap?) -> Unit = {},
    ) {
        if (z !in 0..20) {
            onReady(null)
            return
        }
        val maxIndex = 1L shl z
        if (y < 0 || y.toLong() >= maxIndex) {
            onReady(null)
            return
        }
        val wx = wrapTileX(x, z)
        val layer = OpenMapLayer.fromId(layerId)
        val key = tileKey(layer.id, z, wx, y)

        l1BitmapCache.get(key)?.let { hit ->
            onReady(hit)
            return
        }

        val failedAt = failedTileAtMs[key]
        if (failedAt != null && System.currentTimeMillis() - failedAt < TILE_RETRY_BACKOFF_MS) {
            onReady(null)
            return
        }

        val shouldLaunch = synchronized(inFlightLock) {
            val existing = inFlightCallbacks[key]
            if (existing != null) {
                existing.add(onReady)
                false
            } else {
                inFlightCallbacks[key] = mutableListOf(onReady)
                true
            }
        }
        if (!shouldLaunch) return

        tileScope.launch {
            var decoded: Bitmap? = null
            try {
                // Fast L2 disk lane first so cached offline tiles never block behind remote fetches
                val diskBytes = tileCache.get(layer.id, z, wx, y)
                if (diskBytes != null) {
                    decoded = decodeTileBitmap(diskBytes)
                }
                if (decoded == null) {
                    val netBytes = withContext(tileNetDispatcher) {
                        fetchTileFromNetworkAndCache(layer, z, wx, y)
                    }
                    if (netBytes != null) {
                        decoded = decodeTileBitmap(netBytes)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                decoded = null
            } finally {
                val bmp = decoded
                if (bmp != null) {
                    l1BitmapCache.put(key, bmp)
                    diskMissKeys.remove(key)
                    failedTileAtMs.remove(key)
                    tileFrameCounter.update { it + 1 }
                } else {
                    if (failedTileAtMs.size > MAX_NEGATIVE_CACHE_ENTRIES) {
                        failedTileAtMs.clear()
                    }
                    failedTileAtMs[key] = System.currentTimeMillis()
                }
                val callbacks = synchronized(inFlightLock) {
                    inFlightCallbacks.remove(key)
                }.orEmpty()
                for (cb in callbacks) {
                    runCatching { cb(bmp) }
                }
            }
        }
    }

    /**
     * Predictive Velocity Prefetch: pre-warms the ring of slippy tiles ahead of user pan motion
     * (`vx`, `vy` in tile-coords/sec) so panning stays visually seamless with minimal tile pop-in.
     */
    fun prefetchAdjacentTiles(
        layerId: String,
        centerX: Double,
        centerY: Double,
        z: Int,
        vx: Double,
        vy: Double,
    ) {
        if (z !in 2..18) return
        val maxIndex = 1 shl z
        val layer = OpenMapLayer.fromId(layerId)

        val leadX = (vx * 0.45).coerceIn(-2.5, 2.5)
        val leadY = (vy * 0.45).coerceIn(-2.5, 2.5)
        val targetCx = floor(centerX + leadX).toInt()
        val targetCy = floor(centerY + leadY).toInt()

        val dirX = if (vx > 0.15) 1 else if (vx < -0.15) -1 else 0
        val dirY = if (vy > 0.15) 1 else if (vy < -0.15) -1 else 0
        val now = System.currentTimeMillis()
        val sig = (layer.ordinal.toLong() shl 48) xor
            (z.toLong() shl 40) xor
            ((targetCx.toLong() and 0xFFFFL) shl 20) xor
            ((targetCy.toLong() and 0xFFFFL) shl 4) xor
            (((dirX + 1) * 3 + (dirY + 1)).toLong())
        if (sig == lastPrefetchSig && now - lastPrefetchMs < PREFETCH_THROTTLE_MS) {
            return
        }
        lastPrefetchSig = sig
        lastPrefetchMs = now

        val candidates = ArrayList<Triple<Int, Int, Double>>(25)
        for (dy in -2..2) {
            val ty = targetCy + dy
            if (ty < 0 || ty >= maxIndex) continue
            for (dx in -2..2) {
                if (abs(dx) <= 1 && abs(dy) <= 1 && (dirX != 0 || dirY != 0)) {
                    // Immediate visible neighborhood is already requested by Canvas draw
                    continue
                }
                val wx = wrapTileX(targetCx + dx, z)
                val key = tileKey(layer.id, z, wx, ty)
                if (l1BitmapCache.get(key) != null) continue
                val failedAt = failedTileAtMs[key]
                if (failedAt != null && now - failedAt < TILE_RETRY_BACKOFF_MS) continue
                val alreadyInFlight = synchronized(inFlightLock) { inFlightCallbacks.containsKey(key) }
                if (alreadyInFlight) continue

                // Higher priority for tiles aligned with pan motion vector and closer to predicted center
                val alignment = dx * vx + dy * vy
                val distSq = (dx * dx + dy * dy).toDouble()
                val priority = alignment * 2.0 - distSq
                candidates.add(Triple(wx, ty, priority))
            }
        }

        if (candidates.isEmpty()) return
        candidates.sortByDescending { it.third }

        val limit = candidates.size.coerceAtMost(MAX_PREFETCH_BATCH)
        for (i in 0 until limit) {
            val (tx, ty, _) = candidates[i]
            requestTileBitmap(layer.id, z, tx, ty)
        }
    }

    /**
     * Clears both L1 in-memory decoded bitmaps and L2 disk-cached map tiles, returning deleted disk tile count.
     */
    fun clearTileCache(): Int {
        l1BitmapCache.evictAll()
        failedTileAtMs.clear()
        diskMissKeys.clear()
        val deleted = tileCache.clear()
        tileFrameCounter.update { it + 1 }
        sharedState.update {
            it.copy(
                cachedTileCount = 0,
                cachedTileBytes = 0L,
                cachedTileMb = 0.0,
                tileCacheEpoch = it.tileCacheEpoch + 1,
                statusNote = if (deleted > 0) {
                    "已清空离线缓存（释放 $deleted 个瓦片）"
                } else {
                    "离线地图瓦片缓存已为空"
                },
            )
        }
        return deleted
    }

    suspend fun refreshTileCacheStats() = withContext(Dispatchers.IO) {
        runCatching { tileCache.scanStats() }
    }

    /**
     * Returns curated quick-jump offline landmarks (Beijing / Shanghai / Shenzhen) for the idle bar.
     */
    fun quickJumpPlaces(): List<MapPlace> {
        val preferred = listOf("北京", "上海", "深圳")
        return preferred.mapNotNull { city ->
            OFFLINE_GEO_INDEX.firstOrNull { it.name == city }?.let { e ->
                MapPlace(
                    name = e.name,
                    displayName = e.displayName,
                    lat = e.lat,
                    lon = e.lon,
                    category = e.category,
                    isOffline = true,
                )
            }
        }
    }

    /**
     * Instant 0ms local search against the built-in 150+ city / airport / HSR / landmark gazetteer.
     */
    fun searchOfflinePlaces(query: String, limit: Int = 8): List<MapPlace> {
        val raw = query.trim()
        if (raw.isEmpty()) return emptyList()
        val norm = raw.lowercase(Locale.US)
        val compact = norm.replace(" ", "")
        val tokens = norm.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val snap = sharedState.value

        val matches = ArrayList<ScoredOfflineGeo>()
        for (entry in OFFLINE_GEO_INDEX) {
            val nameL = entry.name.lowercase(Locale.US)
            val dispL = entry.displayName.lowercase(Locale.US)
            val aliasL = entry.aliases.lowercase(Locale.US)
            val aliasParts = aliasL.split(' ').filter { it.isNotEmpty() }
            val isCityEntry = entry.category == "城市" || entry.category == "国际城市"
            // Never allow bare city names to hijack multi-word or qualified POI searches via loose reverse-containment.
            val allowReverseContain = !isCityEntry &&
                tokens.size == 1 &&
                nameL.length >= 3 &&
                compact.length >= nameL.length &&
                norm.contains(nameL) &&
                (nameL.length.toDouble() / compact.length.toDouble()) >= 0.65

            val score = when {
                nameL == norm || nameL == compact -> 100
                aliasParts.any { it == norm || it == compact } -> 96
                nameL.startsWith(norm) || nameL.startsWith(compact) -> 88
                aliasParts.any { it.startsWith(norm) || (compact.length >= 2 && it.startsWith(compact)) } -> 82
                nameL.contains(norm) || (compact.length >= 2 && nameL.contains(compact)) -> 74
                aliasL.contains(norm) || (tokens.size == 1 && compact.length >= 2 && aliasL.contains(compact)) -> 66
                dispL.contains(norm) -> 56
                tokens.size > 1 && tokens.all { tok ->
                    nameL.contains(tok) || aliasL.contains(tok) || dispL.contains(tok)
                } -> 52
                allowReverseContain -> 44 + (nameL.length * 2).coerceAtMost(14)
                else -> 0
            }

            if (score > 0) {
                val dist = haversineDistanceMeters(snap.myLat, snap.myLon, entry.lat, entry.lon)
                matches.add(ScoredOfflineGeo(entry, score, dist))
            }
        }

        return matches
            .sortedWith(compareByDescending<ScoredOfflineGeo> { it.score }.thenBy { it.distMeters })
            .take(limit)
            .map { (e, _, _) ->
                MapPlace(
                    name = e.name,
                    displayName = e.displayName,
                    lat = e.lat,
                    lon = e.lon,
                    category = e.category,
                    isOffline = true,
                )
            }
    }

    /**
     * Merges instant 0ms built-in offline geo-index matches with live OpenStreetMap Nominatim results.
     * Works seamlessly even in airplane mode or underground garages.
     */
    suspend fun searchPlaces(query: String): List<MapPlace> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            sharedState.update {
                it.copy(
                    searching = false,
                    searchResults = emptyList(),
                    statusNote = "请输入地点、城市、机场、高铁站或景点名称",
                )
            }
            return@withContext emptyList()
        }

        val offlineMatches = searchOfflinePlaces(trimmed, limit = 6)

        sharedState.update { cur ->
            cur.copy(
                searching = true,
                searchResults = if (offlineMatches.isNotEmpty()) offlineMatches else cur.searchResults,
                selectedPlace = offlineMatches.firstOrNull() ?: cur.selectedPlace,
                statusNote = if (offlineMatches.isNotEmpty()) {
                    "离线库秒出 ${offlineMatches.size} 个匹配，正在同步在线地名检索…"
                } else {
                    "正在检索「$trimmed」（在线 Nominatim + 本地地标库）…"
                },
            )
        }

        try {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8&accept-language=zh-CN,en&q=$encoded"
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .build()

            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Nominatim HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }

            val rootArr = json.parseToJsonElement(body) as? JsonArray ?: JsonArray(emptyList())
            val onlineResults = buildList {
                for (elem in rootArr) {
                    val obj = elem as? JsonObject ?: continue
                    val lat = (obj["lat"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: continue
                    val lon = (obj["lon"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: continue
                    val displayName = (obj["display_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val name = rawName.ifBlank {
                        displayName.substringBefore(",").trim().ifBlank { trimmed }
                    }
                    val type = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val cls = (obj["class"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    add(
                        MapPlace(
                            name = name,
                            displayName = displayName.ifBlank { name },
                            lat = lat,
                            lon = lon,
                            category = type.ifBlank { cls },
                            isOffline = false,
                        ),
                    )
                }
            }

            val merged = mergeSearchResults(offlineMatches, onlineResults, trimmed)

            sharedState.update { cur ->
                cur.copy(
                    searching = false,
                    searchResults = merged,
                    selectedPlace = merged.firstOrNull() ?: cur.selectedPlace,
                    statusNote = when {
                        merged.isNotEmpty() && offlineMatches.isNotEmpty() && onlineResults.isNotEmpty() ->
                            "找到 ${merged.size} 个地点（融合离线地标库 + 在线检索）· 点击「规划路线」立即导航"
                        merged.isNotEmpty() ->
                            "找到 ${merged.size} 个地点 · 点击「规划路线」立即开启导航"
                        else ->
                            "未找到「$trimmed」相关地点，请尝试更完整的地名或城市名"
                    },
                )
            }
            merged
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (offlineMatches.isNotEmpty()) {
                sharedState.update { cur ->
                    cur.copy(
                        searching = false,
                        searchResults = offlineMatches,
                        selectedPlace = offlineMatches.first(),
                        statusNote = "离线地标库秒出 ${offlineMatches.size} 个结果（当前离线，可直接规划估算路线）",
                    )
                }
                offlineMatches
            } else {
                sharedState.update {
                    it.copy(
                        searching = false,
                        searchResults = emptyList(),
                        statusNote = "当前离线且本地 ${OFFLINE_GEO_INDEX.size} 处地标未匹配「$trimmed」（${e.message?.take(36) ?: "网络暂不可用"}）",
                    )
                }
                emptyList()
            }
        }
    }

    private fun mergeSearchResults(
        offline: List<MapPlace>,
        online: List<MapPlace>,
        query: String = "",
    ): List<MapPlace> {
        if (offline.isEmpty()) return online.take(10)
        if (online.isEmpty()) return offline.take(10)

        val normQ = query.trim().lowercase(Locale.US)
        val compactQ = normQ.replace(" ", "")
        val exactOffline = offline.filter { p ->
            val n = p.name.lowercase(Locale.US)
            n == normQ || n == compactQ || "${n}市" == compactQ
        }
        val otherOffline = offline.filterNot { it in exactOffline }

        val merged = ArrayList<MapPlace>(10)
        fun appendIfUnique(place: MapPlace) {
            if (merged.size >= 10) return
            val duplicate = merged.any { existing ->
                val dist = haversineDistanceMeters(existing.lat, existing.lon, place.lat, place.lon)
                dist < 1_200.0 ||
                    (dist < 6_000.0 && existing.name.equals(place.name, ignoreCase = true))
            }
            if (!duplicate) {
                merged.add(place)
            }
        }
        // Keep exact offline landmark/city matches first, then specific online POI matches, then secondary offline hits.
        for (p in exactOffline) appendIfUnique(p)
        for (on in online) appendIfUnique(on)
        for (p in otherOffline) appendIfUnique(p)
        return merged
    }

    /**
     * Convenience alias for [planRouteTo].
     */
    suspend fun planRoute(
        dest: MapPlace,
        mode: MapTravelMode = sharedState.value.travelMode,
        explicitOrigin: MapPlace? = null,
    ): NavRoute? = planRouteTo(dest, mode, explicitOrigin)

    /**
     * Plans a turn-by-turn route from a verified GPS fix or explicitly selected origin to [dest]:
     * - Requires either a real GPS fix (`hasGpsFix`) or an explicitly selected origin ([explicitOrigin] / [OpenMapState.selectedOrigin]);
     *   never silently routes from hardcoded Beijing fallback coordinates.
     * - Online: uses full OSRM road-snapped geometry & turn-by-turn Chinese voice instructions.
     * - Offline / Timeout: automatically synthesizes a geodesic multi-waypoint estimated fallback route
     *   (Vincenty distance × 1.24 road-tortuosity factor, realistic mode ETA, compass bearing instruction, dashed track).
     */
    suspend fun planRouteTo(
        dest: MapPlace,
        mode: MapTravelMode = sharedState.value.travelMode,
        explicitOrigin: MapPlace? = null,
    ): NavRoute? = withContext(Dispatchers.IO) {
        var snap = sharedState.value
        if (explicitOrigin == null && snap.selectedOrigin == null && !snap.hasGpsFix && hasLocationPermission()) {
            refreshMyLocation()
            snap = sharedState.value
        }
        val chosenOrigin = explicitOrigin ?: snap.selectedOrigin
        if (chosenOrigin == null && !snap.hasGpsFix) {
            val promptHint = if (hasLocationPermission()) {
                "尚未获取本机 GPS 定位，请先点击右侧定位按钮获取当前位置，或在搜索地点后点击「设为起点」再规划路线"
            } else {
                "未授予系统定位权限且未选择起点，请先授权定位或将任意地点「设为起点」后再规划路线"
            }
            sharedState.update {
                it.copy(
                    routing = false,
                    travelMode = mode,
                    selectedPlace = dest,
                    statusNote = promptHint,
                )
            }
            return@withContext null
        }

        val origin = chosenOrigin ?: MapPlace(
            name = "我的位置",
            displayName = "${formatCoord(snap.myLat)}, ${formatCoord(snap.myLon)}",
            lat = snap.myLat,
            lon = snap.myLon,
            category = "origin",
        )
        val origLat = origin.lat
        val origLon = origin.lon
        val straightMeters = vincentyDistanceMeters(origLat, origLon, dest.lat, dest.lon)
        val bearing = bearingDegrees(origLat, origLon, dest.lat, dest.lon)
        val compassZh = bearingToCompassZh(bearing)

        stopNavigationLocationUpdates()
        navSpeakCallback = null
        lastPreAnnouncedStepIndex = -1
        sharedState.update {
            it.copy(
                routing = true,
                travelMode = mode,
                selectedPlace = dest,
                navigating = false,
                activeStepIndex = 0,
                statusNote = "正在规划${mode.labelZh}路线至「${dest.name}」…",
            )
        }

        try {
            val url = "https://router.project-osrm.org/route/v1/${mode.osrmProfile}/" +
                "${formatCoord6(origLon)},${formatCoord6(origLat)};" +
                "${formatCoord6(dest.lon)},${formatCoord6(dest.lat)}" +
                "?overview=full&geometries=geojson&steps=true"
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()

            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("OSRM HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }

            val root = json.parseToJsonElement(body) as? JsonObject
                ?: throw IllegalStateException("OSRM 返回格式异常")
            val code = (root["code"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (!code.equals("Ok", ignoreCase = true)) {
                val msg = (root["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                throw IllegalStateException(msg.ifBlank { "OSRM 未能规划出可行路线 ($code)" })
            }

            val routesArr = root["routes"] as? JsonArray
            val firstRoute = routesArr?.firstOrNull() as? JsonObject
                ?: throw IllegalStateException("OSRM 未返回可用路线")

            val distanceMeters = (firstRoute["distance"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val durationSeconds = (firstRoute["duration"] as? JsonPrimitive)?.doubleOrNull ?: 0.0

            val geometryObj = firstRoute["geometry"] as? JsonObject
            val rawCoords = geometryObj?.get("coordinates") as? JsonArray
            val polylineCoords = buildList {
                if (rawCoords != null) {
                    for (pt in rawCoords) {
                        val pair = pt as? JsonArray ?: continue
                        val lon = (pair.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: continue
                        val lat = (pair.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: continue
                        add(lat to lon)
                    }
                }
                if (isEmpty()) {
                    add(origLat to origLon)
                    add(dest.lat to dest.lon)
                }
            }

            val legsArr = firstRoute["legs"] as? JsonArray
            val firstLeg = legsArr?.firstOrNull() as? JsonObject
            val rawSteps = firstLeg?.get("steps") as? JsonArray
            val parsedSteps = buildList {
                if (rawSteps != null) {
                    for (stepElem in rawSteps) {
                        val stepObj = stepElem as? JsonObject ?: continue
                        val stepDist = (stepObj["distance"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                        val roadName = (stepObj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        val maneuver = stepObj["maneuver"] as? JsonObject
                        val mType = (maneuver?.get("type") as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.US).orEmpty()
                        val mMod = (maneuver?.get("modifier") as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.US).orEmpty()
                        val exitNum = (maneuver?.get("exit") as? JsonPrimitive)?.intOrNull
                        val locArr = maneuver?.get("location") as? JsonArray
                        val sLon = (locArr?.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: dest.lon
                        val sLat = (locArr?.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: dest.lat

                        val instruction = buildChineseInstruction(
                            maneuverType = mType,
                            modifier = mMod,
                            roadName = roadName,
                            distanceMeters = stepDist,
                            exitNum = exitNum,
                            destinationName = dest.name,
                        )
                        add(
                            NavStep(
                                instructionZh = instruction,
                                distanceMeters = stepDist,
                                lat = sLat,
                                lon = sLon,
                            ),
                        )
                    }
                }
            }

            val finalSteps = if (parsedSteps.isNotEmpty()) {
                parsedSteps
            } else {
                listOf(
                    NavStep(
                        instructionZh = "沿规划路线向${compassZh}方向前往「${dest.name}」，全程 ${formatDistanceZh(distanceMeters)}",
                        distanceMeters = distanceMeters,
                        lat = origLat,
                        lon = origLon,
                    ),
                    NavStep(
                        instructionZh = "到达目的地「${dest.name}」",
                        distanceMeters = 0.0,
                        lat = dest.lat,
                        lon = dest.lon,
                    ),
                )
            }

            val route = NavRoute(
                mode = mode,
                origin = origin,
                destination = dest,
                distanceMeters = distanceMeters,
                durationSeconds = durationSeconds,
                polylineCoords = polylineCoords,
                steps = finalSteps,
                isOfflineEstimate = false,
                straightDistanceMeters = straightMeters,
                bearingDegrees = bearing,
                compassDirectionZh = compassZh,
            )

            sharedState.update {
                it.copy(
                    routing = false,
                    travelMode = mode,
                    selectedPlace = dest,
                    activeRoute = route,
                    navigating = false,
                    activeStepIndex = 0,
                    statusNote = "${mode.labelZh}路线已就绪 · 全程 ${formatDistanceZh(distanceMeters)} · 预计 ${formatDurationZh(durationSeconds)} · ${compassZh}",
                )
            }
            route
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            val fallbackRoute = synthesizeOfflineRoute(
                origin = origin,
                dest = dest,
                mode = mode,
                straightMeters = straightMeters,
                bearing = bearing,
                compassZh = compassZh,
            )
            sharedState.update {
                it.copy(
                    routing = false,
                    travelMode = mode,
                    selectedPlace = dest,
                    activeRoute = fallbackRoute,
                    navigating = false,
                    activeStepIndex = 0,
                    statusNote = "离线估算${mode.labelZh}方案 · ${compassZh}${bearing.roundToInt()}° · 约 ${formatDistanceZh(fallbackRoute.distanceMeters)} · 预计 ${formatDurationZh(fallbackRoute.durationSeconds)}",
                )
            }
            fallbackRoute
        }
    }

    private fun synthesizeOfflineRoute(
        origin: MapPlace,
        dest: MapPlace,
        mode: MapTravelMode,
        straightMeters: Double,
        bearing: Double,
        compassZh: String,
    ): NavRoute {
        val safeStraight = straightMeters.coerceAtLeast(1.0)
        val estDistance = (safeStraight * ROAD_TORTUOSITY_FACTOR).coerceAtLeast(10.0)
        val speedMps = when (mode) {
            MapTravelMode.DRIVING -> when {
                estDistance < 5_000.0 -> 32_000.0 / 3600.0
                estDistance < 30_000.0 -> 46_000.0 / 3600.0
                estDistance < 120_000.0 -> 70_000.0 / 3600.0
                else -> 88_000.0 / 3600.0
            }
            MapTravelMode.CYCLING -> 15_000.0 / 3600.0
            MapTravelMode.WALKING -> 4_800.0 / 3600.0
        }
        val estDuration = (estDistance / speedMps).coerceAtLeast(60.0)
        val segments = (safeStraight / 5_000.0).toInt().coerceIn(8, 28)
        val polyline = interpolateGreatCircle(origin.lat, origin.lon, dest.lat, dest.lon, segments)
        val bearingInt = bearing.roundToInt()

        val steps = if (estDistance >= 2_500.0 && polyline.size >= 3) {
            val mid = polyline[polyline.size / 2]
            val halfDist = estDistance / 2.0
            listOf(
                NavStep(
                    instructionZh = "当前离线，已为你估算直线导航方案：向${compassZh}方向（${bearingInt}°）出发前往「${dest.name}」，估算路程 ${formatDistanceZh(estDistance)}",
                    distanceMeters = halfDist,
                    lat = origin.lat,
                    lon = origin.lon,
                ),
                NavStep(
                    instructionZh = "保持${compassZh}方向行进，途经中段航点（${formatCoord(mid.first)}, ${formatCoord(mid.second)}），剩余约 ${formatDistanceZh(halfDist)}",
                    distanceMeters = halfDist,
                    lat = mid.first,
                    lon = mid.second,
                ),
                NavStep(
                    instructionZh = "预计到达目的地「${dest.name}」（大地直线 ${formatDistanceZh(safeStraight)}，联网后可刷新精确道路转向）",
                    distanceMeters = 0.0,
                    lat = dest.lat,
                    lon = dest.lon,
                ),
            )
        } else {
            listOf(
                NavStep(
                    instructionZh = "当前离线，已为你估算直线导航方案：向${compassZh}方向（${bearingInt}°）前往「${dest.name}」，估算路程 ${formatDistanceZh(estDistance)}",
                    distanceMeters = estDistance,
                    lat = origin.lat,
                    lon = origin.lon,
                ),
                NavStep(
                    instructionZh = "预计到达目的地「${dest.name}」（大地直线 ${formatDistanceZh(safeStraight)}）",
                    distanceMeters = 0.0,
                    lat = dest.lat,
                    lon = dest.lon,
                ),
            )
        }

        return NavRoute(
            mode = mode,
            origin = origin,
            destination = dest,
            distanceMeters = estDistance,
            durationSeconds = estDuration,
            polylineCoords = polyline,
            steps = steps,
            isOfflineEstimate = true,
            straightDistanceMeters = safeStraight,
            bearingDegrees = bearing,
            compassDirectionZh = compassZh,
        )
    }

    fun selectPlace(place: MapPlace) {
        val snap = sharedState.value
        val refOrigin = snap.selectedOrigin ?: if (snap.hasGpsFix) {
            MapPlace(name = "我的位置", displayName = "", lat = snap.myLat, lon = snap.myLon)
        } else {
            null
        }
        val note = if (refOrigin != null) {
            val dist = vincentyDistanceMeters(refOrigin.lat, refOrigin.lon, place.lat, place.lon)
            val dir = bearingToCompassZh(bearingDegrees(refOrigin.lat, refOrigin.lon, place.lat, place.lon))
            "已选中「${place.name}」 · 距${refOrigin.name}${dir}方向约 ${formatDistanceZh(dist)}"
        } else {
            "已选中「${place.name}」 · 可设为起点或定位后规划路线 (${formatCoord(place.lat)}, ${formatCoord(place.lon)})"
        }
        sharedState.update {
            it.copy(
                selectedPlace = place,
                statusNote = note,
            )
        }
    }

    fun setOrigin(place: MapPlace?) {
        sharedState.update {
            it.copy(
                selectedOrigin = place,
                statusNote = if (place != null) {
                    "已设起点「${place.name}」 · 请再搜索或选择目的地规划路线"
                } else {
                    "已清除自定义起点，将使用实时 GPS 定位作为起点"
                },
            )
        }
    }

    fun clearSelectedPlace() {
        sharedState.update {
            it.copy(
                selectedPlace = null,
                statusNote = "当前位置 · $OFFLINE_LANDMARK_COUNT 离线地标就绪",
            )
        }
    }

    fun setLayer(layer: OpenMapLayer) {
        userManuallySelectedLayer = true
        failedTileAtMs.clear()
        sharedState.update { cur ->
            cur.copy(
                activeLayer = layer,
                nightMode = if (layer == OpenMapLayer.CARTO_DARK) true else cur.nightMode,
                statusNote = "已切换底图：${layer.labelZh}",
            )
        }
    }

    /**
     * Toggles the real-time GPU ColorMatrix night filter with zero tile re-downloads.
     * When disabling night mode from native [OpenMapLayer.CARTO_DARK], smoothly returns to [OpenMapLayer.OSM_STANDARD].
     */
    fun setNightMode(enabled: Boolean) {
        userManuallyToggledNight = true
        sharedState.update { cur ->
            val nextLayer = if (!enabled && cur.activeLayer == OpenMapLayer.CARTO_DARK) {
                OpenMapLayer.OSM_STANDARD
            } else {
                cur.activeLayer
            }
            cur.copy(
                nightMode = enabled,
                activeLayer = nextLayer,
                statusNote = if (enabled) "已开启暗夜护眼导航模式" else "已切换日间清晰地图模式",
            )
        }
    }

    fun toggleNightMode() {
        setNightMode(!sharedState.value.nightMode)
    }

    /**
     * Automatically activates the real-time hardware ColorMatrix night filter when [isDark] is true,
     * unless the user has manually toggled day/night mode during this session.
     */
    fun syncThemeDarkMode(isDark: Boolean) {
        if (userManuallyToggledNight) return
        if (sharedState.value.nightMode != isDark) {
            sharedState.update { cur ->
                val nextLayer = if (!isDark && !userManuallySelectedLayer && cur.activeLayer == OpenMapLayer.CARTO_DARK) {
                    OpenMapLayer.OSM_STANDARD
                } else {
                    cur.activeLayer
                }
                cur.copy(
                    nightMode = isDark,
                    activeLayer = nextLayer,
                    statusNote = if (isDark) {
                        "当前位置 · 暗夜护眼模式 · $OFFLINE_LANDMARK_COUNT 离线地标"
                    } else {
                        "当前位置 · $OFFLINE_LANDMARK_COUNT 离线地标就绪"
                    },
                )
            }
        }
    }

    fun setTravelMode(mode: MapTravelMode) {
        sharedState.update {
            it.copy(
                travelMode = mode,
                statusNote = "出行方式：${mode.labelZh}",
            )
        }
    }

    fun clearRoute() {
        stopNavigationLocationUpdates()
        navSpeakCallback = null
        lastPreAnnouncedStepIndex = -1
        sharedState.update {
            it.copy(
                activeRoute = null,
                navigating = false,
                activeStepIndex = 0,
                statusNote = "已清除当前规划路线",
            )
        }
    }

    fun selectStep(index: Int, speak: ((String) -> Unit)? = null) {
        val route = sharedState.value.activeRoute ?: return
        if (index !in route.steps.indices) return
        val step = route.steps[index]
        lastPreAnnouncedStepIndex = index
        sharedState.update {
            it.copy(
                activeStepIndex = index,
                statusNote = "第 ${index + 1}/${route.steps.size} 步 · ${step.instructionZh}",
            )
        }
        if (sharedState.value.navigating) {
            speak?.invoke(step.instructionZh)
        }
    }

    fun startNavigation(speak: (String) -> Unit) {
        val route = sharedState.value.activeRoute ?: return
        val firstStep = route.steps.firstOrNull()?.instructionZh.orEmpty()
        navSpeakCallback = speak
        lastPreAnnouncedStepIndex = 0
        sharedState.update {
            it.copy(
                navigating = true,
                activeStepIndex = 0,
                statusNote = if (route.isOfflineEstimate) {
                    "离线估算语音导航中 · ${route.compassDirectionZh} · 第 1/${route.steps.size.coerceAtLeast(1)} 步"
                } else {
                    "语音导航中 · 第 1/${route.steps.size.coerceAtLeast(1)} 步"
                },
            )
        }
        startNavigationLocationUpdates(route.mode)
        val opening = if (route.isOfflineEstimate) {
            buildString {
                append("当前离线，已为你估算直线导航方案。")
                append("目的地${route.destination.name}，位于${route.compassDirectionZh}方向，")
                append("直线距离${formatDistanceZh(route.straightDistanceMeters)}，")
                append("按${route.mode.labelZh}估算路程约${formatDistanceZh(route.distanceMeters)}，")
                append("预计耗时${formatDurationZh(route.durationSeconds)}。")
            }
        } else {
            buildString {
                append("开始${route.mode.labelZh}导航，目的地${route.destination.name}，")
                append("全程${formatDistanceZh(route.distanceMeters)}，")
                append("预计${formatDurationZh(route.durationSeconds)}。")
                if (firstStep.isNotBlank()) {
                    append(firstStep)
                }
            }
        }
        speak(opening)
    }

    fun nextStep(speak: (String) -> Unit) {
        val snap = sharedState.value
        val route = snap.activeRoute ?: return
        if (route.steps.isEmpty()) return
        val nextIdx = snap.activeStepIndex + 1
        if (nextIdx >= route.steps.size) {
            stopNavigationLocationUpdates()
            navSpeakCallback = null
            lastPreAnnouncedStepIndex = -1
            sharedState.update {
                it.copy(
                    navigating = false,
                    activeStepIndex = route.steps.lastIndex,
                    statusNote = "已到达目的地「${route.destination.name}」 · 导航结束",
                )
            }
            speak("已到达目的地${route.destination.name}，本次语音导航结束。")
        } else {
            val step = route.steps[nextIdx]
            lastPreAnnouncedStepIndex = nextIdx
            sharedState.update {
                it.copy(
                    navigating = true,
                    activeStepIndex = nextIdx,
                    statusNote = "语音导航中 · 第 ${nextIdx + 1}/${route.steps.size} 步 · ${step.instructionZh}",
                )
            }
            speak(step.instructionZh)
        }
    }

    fun stopNavigation() {
        stopNavigationLocationUpdates()
        navSpeakCallback = null
        lastPreAnnouncedStepIndex = -1
        sharedState.update {
            it.copy(
                navigating = false,
                statusNote = "已结束语音导航",
            )
        }
    }

    /** Cleanly unregisters active GPS/network listeners when the map surface is dismissed. */
    fun onMapDismissed() {
        cleanup()
    }

    /** Releases active navigation GPS/network listeners cleanly. */
    fun cleanup() {
        stopNavigationLocationUpdates()
        navSpeakCallback = null
        lastPreAnnouncedStepIndex = -1
        sharedState.update { cur ->
            if (cur.navigating) cur.copy(navigating = false, statusNote = "已结束语音导航") else cur
        }
    }

    /**
     * Unified Agent Tool Handler for conversational map search, route planning, GPS locating, cache status & clearing.
     * Supports `op` in: `search`, `route`, `location`, `clear`, `cache`, `clear_cache`.
     */
    suspend fun handleAgentToolCall(
        op: String,
        query: String = "",
        mode: String = "",
    ): String {
        return when (op.trim().lowercase(Locale.US)) {
            "location", "gps", "locate", "my_location" -> {
                val fixed = refreshMyLocation()
                val snap = sharedState.value
                val (gcjLat, gcjLon) = wgs84ToGcj02(snap.myLat, snap.myLon)
                if (fixed) {
                    "✓ 已获取本机定位：WGS-84 (${formatCoord(snap.myLat)}, ${formatCoord(snap.myLon)}) / GCJ-02 (${formatCoord(gcjLat)}, ${formatCoord(gcjLon)})（${snap.statusNote}）。"
                } else {
                    "当前使用默认坐标 WGS-84 (${formatCoord(snap.myLat)}, ${formatCoord(snap.myLon)})：${snap.statusNote}"
                }
            }

            "search", "find", "geocode", "poi" -> {
                if (query.isBlank()) {
                    return "请提供要搜索的地点名称或地址（query 不能为空）。"
                }
                val places = searchPlaces(query)
                if (places.isEmpty()) {
                    "未找到「$query」相关地点（${sharedState.value.statusNote}）。"
                } else {
                    buildString {
                        appendLine("✓ Sol 自研地图已找到 ${places.size} 个与「$query」匹配的地点：")
                        places.take(6).forEachIndexed { idx, p ->
                            val tag = buildString {
                                if (p.category.isNotBlank()) append(" [${p.category}]")
                                if (p.isOffline) append(" [离线秒出]")
                            }
                            appendLine("${idx + 1}. ${p.name}$tag (${formatCoord(p.lat)}, ${formatCoord(p.lon)})")
                            if (p.displayName != p.name) {
                                appendLine("   ${p.displayName.take(96)}")
                            }
                        }
                        append("已在内置地图中定位首个结果，可继续让我规划路线或打开地图查看。")
                    }.trim()
                }
            }

            "route", "navigate", "nav", "directions" -> {
                val travelMode = parseTravelMode(mode) ?: sharedState.value.travelMode
                if (!sharedState.value.hasGpsFix && hasLocationPermission()) {
                    refreshMyLocation()
                }
                val target: MapPlace = if (query.isNotBlank()) {
                    val found = searchPlaces(query)
                    found.firstOrNull()
                        ?: return "未找到目的地「$query」，无法规划路线（${sharedState.value.statusNote}）。"
                } else {
                    sharedState.value.selectedPlace
                        ?: return "请提供目的地名称（query）或先搜索选中一个地点。"
                }

                val route = planRouteTo(target, travelMode)
                    ?: return "路线规划失败：${sharedState.value.statusNote}"

                buildString {
                    if (route.isOfflineEstimate) {
                        appendLine("✓ 当前离线，已自动合成${route.mode.labelZh}估算导航方案：${route.origin.name} → ${route.destination.name}")
                        appendLine("• 方位角：${route.compassDirectionZh} (${route.bearingDegrees.roundToInt()}°)  • 大地直线：${formatDistanceZh(route.straightDistanceMeters)}")
                        appendLine("• 估算路程 (×1.24)：${formatDistanceZh(route.distanceMeters)}  • 预计耗时：${formatDurationZh(route.durationSeconds)}")
                    } else {
                        appendLine("✓ 已通过 OSRM 规划${route.mode.labelZh}路线：${route.origin.name} → ${route.destination.name}")
                        appendLine("• 全程距离：${formatDistanceZh(route.distanceMeters)}  • 预计耗时：${formatDurationZh(route.durationSeconds)}  • 共 ${route.steps.size} 步转向")
                    }
                    route.steps.take(8).forEachIndexed { idx, step ->
                        appendLine("${idx + 1}. ${step.instructionZh}")
                    }
                    if (route.steps.size > 8) {
                        appendLine("… 其余 ${route.steps.size - 8} 步可在内置地图中查看并开启语音导航。")
                    } else {
                        append("可在内置地图中查看路线并一键开启端侧语音播报导航。")
                    }
                }.trim()
            }

            "cache", "cache_stats" -> {
                refreshTileCacheStats()
                val snap = sharedState.value
                "✓ 离线地图缓存：${formatCacheSizeMb(snap.cachedTileBytes)} · ${snap.cachedTileCount} 个瓦片（上限 100 MB LRU 自动淘汰），内置 ${OFFLINE_GEO_INDEX.size} 处离线地标。"
            }

            "clear_cache" -> {
                val deleted = withContext(Dispatchers.IO) { clearTileCache() }
                "✓ 已清空离线地图瓦片缓存（删除 $deleted 个瓦片文件）。"
            }

            "clear", "reset", "stop" -> {
                stopNavigation()
                clearRoute()
                sharedState.update { it.copy(searchResults = emptyList(), selectedPlace = null) }
                "✓ 已清除内置地图的路线、搜索结果与导航状态。"
            }

            else -> "不支持的地图操作 op=$op（支持：search、route、location、cache、clear_cache、clear）。"
        }
    }

    private fun parseTravelMode(raw: String): MapTravelMode? {
        val norm = raw.trim().lowercase(Locale.US)
        if (norm.isEmpty()) return null
        return when {
            norm.contains("walk") || norm.contains("foot") || norm.contains("步") -> MapTravelMode.WALKING
            norm.contains("cycl") || norm.contains("bike") || norm.contains("骑") -> MapTravelMode.CYCLING
            norm.contains("driv") || norm.contains("car") || norm.contains("驾") || norm.contains("车") -> MapTravelMode.DRIVING
            else -> null
        }
    }

    private fun buildChineseInstruction(
        maneuverType: String,
        modifier: String,
        roadName: String,
        distanceMeters: Double,
        exitNum: Int?,
        destinationName: String,
    ): String {
        val dist = formatDistanceZh(distanceMeters)
        val hasDist = distanceMeters >= 1.0
        val roadSuffix = if (roadName.isNotBlank()) "进入$roadName" else ""
        val roadAlong = if (roadName.isNotBlank()) "沿$roadName" else "沿当前道路"

        return when (maneuverType) {
            "depart" -> {
                if (hasDist) "从当前位置出发，${roadAlong}前行 $dist"
                else "从当前位置出发，${roadAlong}前行"
            }

            "arrive" -> when (modifier) {
                "left" -> "到达目的地「$destinationName」（位于左侧）"
                "right" -> "到达目的地「$destinationName」（位于右侧）"
                else -> "到达目的地「$destinationName」"
            }

            "turn", "new name", "end of road", "continue" -> {
                if (modifier.isBlank() || modifier == "straight") {
                    if (hasDist) "${roadAlong}直行 $dist" else "${roadAlong}直行"
                } else {
                    val turnAction = modifierToZh(modifier)
                    if (hasDist) "前方 $dist${turnAction}${roadSuffix}"
                    else "${turnAction}${roadSuffix}"
                }
            }

            "merge" -> {
                val target = if (roadName.isNotBlank()) "并入$roadName" else "汇入主路"
                if (hasDist) "前方 $dist$target" else target
            }

            "on ramp" -> {
                val target = if (roadName.isNotBlank()) "进入匝道驶向$roadName" else "进入匝道"
                if (hasDist) "前方 $dist$target" else target
            }

            "off ramp" -> {
                val target = if (roadName.isNotBlank()) "从出口驶出进入$roadName" else "从出口驶出"
                if (hasDist) "前方 $dist$target" else target
            }

            "fork" -> {
                val side = when (modifier) {
                    "left", "slight left", "sharp left" -> "靠左"
                    "right", "slight right", "sharp right" -> "靠右"
                    else -> "直行"
                }
                if (hasDist) "前方岔路 $dist${side}${roadSuffix.ifBlank { "行驶" }}"
                else "前方岔路${side}${roadSuffix.ifBlank { "行驶" }}"
            }

            "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" -> {
                val exitPart = if (exitNum != null && exitNum > 0) "第${exitNum}个出口驶出" else "驶出环岛"
                if (hasDist) "前方 $dist 进入环岛，从${exitPart}${roadSuffix}"
                else "进入环岛，从${exitPart}${roadSuffix}"
            }

            "notification", "use lane" -> {
                if (hasDist) "${roadAlong}继续前行 $dist" else "${roadAlong}继续前行"
            }

            else -> {
                val action = modifierToZh(modifier)
                if (modifier.isBlank() || modifier == "straight") {
                    if (hasDist) "${roadAlong}直行 $dist" else "${roadAlong}前行"
                } else if (hasDist) {
                    "前方 $dist${action}${roadSuffix}"
                } else {
                    "${action}${roadSuffix}"
                }
            }
        }
    }

    private fun modifierToZh(modifier: String): String = when (modifier) {
        "left" -> "左转"
        "right" -> "右转"
        "sharp left" -> "向左急转"
        "sharp right" -> "向右急转"
        "slight left" -> "向左前方转"
        "slight right" -> "向右前方转"
        "uturn" -> "掉头"
        "straight" -> "直行"
        else -> "前行"
    }

    companion object {
        private const val USER_AGENT =
            "SolNext-NativeMap/10.0 (https://github.com/chongyangzhang92-hub/Sol-Next)"
        private const val TILE_CACHE_DIR_NAME = "sol_map_tiles"
        private const val BYTES_PER_MB = 1024.0 * 1024.0
        private const val ROAD_TORTUOSITY_FACTOR = 1.24

        // 2-Level Tile Engine tuning constants
        private const val L1_TILE_CACHE_MAX_BYTES = 16 * 1024 * 1024 // ~16 MB (~128 RGB_565 256×256 tiles)
        private const val MAX_CONCURRENT_TILE_FETCHES = 6
        private const val MAX_CONCURRENT_DISK_DECODES = 3
        private const val TILE_RETRY_BACKOFF_MS = 12_000L
        private const val PREFETCH_THROTTLE_MS = 140L
        private const val MAX_PREFETCH_BATCH = 10
        private const val MAX_NEGATIVE_CACHE_ENTRIES = 2048

        // Web Mercator projection bounds
        const val TILE_SIZE_PX = 256
        const val MIN_MERCATOR_LAT = -85.05112878
        const val MAX_MERCATOR_LAT = 85.05112878

        // Krasovsky 1940 constants for GCJ-02
        private const val GCJ_A = 6_378_245.0
        private const val GCJ_EE = 0.00669342162296594323

        // WGS-84 ellipsoid constants for Vincenty & Haversine geodesy
        private const val WGS84_A = 6_378_137.0
        private const val WGS84_F = 1.0 / 298.257223563
        private const val WGS84_B = (1.0 - WGS84_F) * WGS84_A
        private const val EARTH_MEAN_RADIUS_M = 6_371_008.8

        private val sharedState = MutableStateFlow(OpenMapState())

        @Volatile
        private var singleton: SolOpenMapEngine? = null

        fun get(context: Context): SolOpenMapEngine {
            return singleton ?: synchronized(this) {
                singleton ?: SolOpenMapEngine(context.applicationContext).also { singleton = it }
            }
        }

        /** Evicts decoded L1 tile bitmaps if initialized (preserves L2 disk cache, never constructs singleton). */
        fun trimInMemoryCacheIfInitialized() {
            runCatching { singleton?.l1BitmapCache?.evictAll() }
        }

        private fun tileKey(layerId: String, z: Int, x: Int, y: Int): String = "$layerId/$z/$x/$y"

        /**
         * Wraps horizontal tile coordinate [x] cleanly into `[0, 2^z)`.
         */
        fun wrapTileX(x: Int, z: Int): Int {
            val n = 1 shl z.coerceIn(0, 20)
            return ((x % n) + n) % n
        }

        /**
         * Wraps longitude cleanly into `[-180, 180)`.
         */
        fun wrapLon(lon: Double): Double {
            var v = (lon + 180.0) % 360.0
            if (v < 0.0) v += 360.0
            return v - 180.0
        }

        /**
         * Pure Kotlin Web Mercator slippy-map forward projection: `(lat, lon)` -> continuous tile coords `(tx, ty)` at [zoom].
         */
        fun latLonToTileDouble(lat: Double, lon: Double, zoom: Double): Pair<Double, Double> {
            val n = 2.0.pow(zoom)
            val clampedLat = lat.coerceIn(MIN_MERCATOR_LAT, MAX_MERCATOR_LAT)
            val latRad = Math.toRadians(clampedLat)
            val tx = ((lon + 180.0) / 360.0) * n
            val ty = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0) * n
            return tx to ty
        }

        fun latLonToTileDouble(lat: Double, lon: Double, zoom: Int): Pair<Double, Double> =
            latLonToTileDouble(lat, lon, zoom.toDouble())

        /**
         * Pure Kotlin Web Mercator slippy-map inverse projection: continuous tile coords `(tx, ty)` at [zoom] -> `(lat, lon)`.
         */
        fun tileToLatLon(tx: Double, ty: Double, zoom: Double): Pair<Double, Double> {
            val n = 2.0.pow(zoom)
            val lon = wrapLon((tx / n) * 360.0 - 180.0)
            val mercY = PI * (1.0 - 2.0 * ty / n)
            val lat = Math.toDegrees(atan(sinh(mercY))).coerceIn(MIN_MERCATOR_LAT, MAX_MERCATOR_LAT)
            return lat to lon
        }

        fun tileToLatLon(tx: Double, ty: Double, zoom: Int): Pair<Double, Double> =
            tileToLatLon(tx, ty, zoom.toDouble())

        /**
         * Ground resolution in meters per standard 256px Web Mercator tile pixel at latitude [lat] and zoom [zoom].
         */
        fun metersPerPixel(lat: Double, zoom: Double): Double {
            val clampedLat = lat.coerceIn(MIN_MERCATOR_LAT, MAX_MERCATOR_LAT)
            val circumference = 2.0 * PI * WGS84_A
            return (circumference * cos(Math.toRadians(clampedLat))) / (TILE_SIZE_PX * 2.0.pow(zoom))
        }

        /**
         * Iterative Ramer-Douglas-Peucker polyline simplification using local tangent-plane metric
         * perpendicular distance so long routes render at locked 120fps on Compose Canvas.
         */
        fun simplifyPolyline(
            points: List<Pair<Double, Double>>,
            epsilonMeters: Double,
        ): List<Pair<Double, Double>> {
            if (points.size <= 2 || !epsilonMeters.isFinite() || epsilonMeters <= 0.0) {
                return points
            }
            val n = points.size
            val keep = BooleanArray(n)
            keep[0] = true
            keep[n - 1] = true

            val stack = ArrayDeque<Pair<Int, Int>>()
            stack.addLast(0 to (n - 1))

            while (stack.isNotEmpty()) {
                val (start, end) = stack.removeLast()
                if (end - start <= 1) continue

                val a = points[start]
                val b = points[end]
                val cosLat = cos(Math.toRadians((a.first + b.first) * 0.5)).coerceAtLeast(1e-6)
                val metersPerDegLat = 111_320.0
                val metersPerDegLon = 111_320.0 * cosLat
                val bx = (b.second - a.second) * metersPerDegLon
                val by = (b.first - a.first) * metersPerDegLat
                val segLenSq = bx * bx + by * by

                var maxDist = -1.0
                var bestIdx = -1
                for (i in (start + 1) until end) {
                    val p = points[i]
                    val px = (p.second - a.second) * metersPerDegLon
                    val py = (p.first - a.first) * metersPerDegLat
                    val dist = if (segLenSq < 1e-9) {
                        hypot(px, py)
                    } else {
                        val t = ((px * bx + py * by) / segLenSq).coerceIn(0.0, 1.0)
                        hypot(px - t * bx, py - t * by)
                    }
                    if (dist > maxDist) {
                        maxDist = dist
                        bestIdx = i
                    }
                }

                if (bestIdx != -1 && maxDist > epsilonMeters) {
                    keep[bestIdx] = true
                    stack.addLast(start to bestIdx)
                    stack.addLast(bestIdx to end)
                }
            }

            return buildList(n) {
                for (i in 0 until n) {
                    if (keep[i]) add(points[i])
                }
            }
        }

        fun formatDistanceZh(meters: Double): String {
            if (!meters.isFinite() || meters <= 0.0) return "0 米"
            return if (meters < 1000.0) {
                "${meters.roundToInt().coerceAtLeast(1)} 米"
            } else {
                String.format(Locale.US, "%.1f 公里", meters / 1000.0)
            }
        }

        fun formatKmShort(meters: Double): String {
            if (!meters.isFinite() || meters <= 0.0) return "0.0 km"
            return if (meters < 1000.0) {
                "${meters.roundToInt()} m"
            } else {
                String.format(Locale.US, "%.1f km", meters / 1000.0)
            }
        }

        fun formatDurationZh(seconds: Double): String {
            if (!seconds.isFinite() || seconds <= 0.0) return "1 分钟"
            val totalMin = (seconds / 60.0).roundToInt().coerceAtLeast(1)
            return if (totalMin < 60) {
                "$totalMin 分钟"
            } else {
                val hours = totalMin / 60
                val mins = totalMin % 60
                if (mins == 0) "${hours} 小时" else "${hours} 小时 ${mins} 分钟"
            }
        }

        fun formatCacheSizeMb(bytes: Long): String {
            val mb = (bytes.coerceAtLeast(0L) / BYTES_PER_MB)
            return String.format(Locale.US, "%.1f MB", mb)
        }

        fun formatCoord(value: Double): String = String.format(Locale.US, "%.4f", value)

        private fun formatCoord6(value: Double): String = String.format(Locale.US, "%.6f", value)

        /**
         * Exact Haversine great-circle distance in meters on the WGS-84 mean sphere.
         */
        fun haversineDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val sinLat = sin(dLat / 2.0)
            val sinLon = sin(dLon / 2.0)
            val a = (sinLat * sinLat +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sinLon * sinLon)
                .coerceIn(0.0, 1.0)
            val c = 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
            return EARTH_MEAN_RADIUS_M * c
        }

        /**
         * Backwards-compatible alias for [haversineDistanceMeters].
         */
        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
            haversineDistanceMeters(lat1, lon1, lat2, lon2)

        /**
         * Sub-millimeter accurate Vincenty inverse geodesic distance in meters on the WGS-84 ellipsoid,
         * falling back gracefully to [haversineDistanceMeters] for antipodal edge cases.
         */
        fun vincentyDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            if (abs(lat1 - lat2) < 1e-11 && abs(lon1 - lon2) < 1e-11) return 0.0
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val l = Math.toRadians(lon2 - lon1)
            val u1 = atan((1.0 - WGS84_F) * tan(phi1))
            val u2 = atan((1.0 - WGS84_F) * tan(phi2))
            val sinU1 = sin(u1)
            val cosU1 = cos(u1)
            val sinU2 = sin(u2)
            val cosU2 = cos(u2)

            var lambda = l
            var sinSigma = 0.0
            var cosSigma = 0.0
            var sigma = 0.0
            var cosSqAlpha = 0.0
            var cos2SigmaM = 0.0
            var converged = false

            for (iter in 0 until 100) {
                val sinLambda = sin(lambda)
                val cosLambda = cos(lambda)
                val t1 = cosU2 * sinLambda
                val t2 = cosU1 * sinU2 - sinU1 * cosU2 * cosLambda
                sinSigma = sqrt(t1 * t1 + t2 * t2)
                if (sinSigma == 0.0) return 0.0
                cosSigma = sinU1 * sinU2 + cosU1 * cosU2 * cosLambda
                sigma = atan2(sinSigma, cosSigma)
                val sinAlpha = cosU1 * cosU2 * sinLambda / sinSigma
                cosSqAlpha = (1.0 - sinAlpha * sinAlpha).coerceAtLeast(0.0)
                cos2SigmaM = if (cosSqAlpha > 1e-12) {
                    cosSigma - 2.0 * sinU1 * sinU2 / cosSqAlpha
                } else {
                    0.0
                }
                val c = WGS84_F / 16.0 * cosSqAlpha * (4.0 + WGS84_F * (4.0 - 3.0 * cosSqAlpha))
                val lambdaPrev = lambda
                lambda = l + (1.0 - c) * WGS84_F * sinAlpha * (
                    sigma + c * sinSigma * (
                        cos2SigmaM + c * cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM)
                    )
                )
                if (abs(lambda - lambdaPrev) < 1e-12) {
                    converged = true
                    break
                }
            }

            if (!converged) {
                return haversineDistanceMeters(lat1, lon1, lat2, lon2)
            }

            val uSq = cosSqAlpha * (WGS84_A * WGS84_A - WGS84_B * WGS84_B) / (WGS84_B * WGS84_B)
            val capA = 1.0 + uSq / 16384.0 * (4096.0 + uSq * (-768.0 + uSq * (320.0 - 175.0 * uSq)))
            val capB = uSq / 1024.0 * (256.0 + uSq * (-128.0 + uSq * (74.0 - 47.0 * uSq)))
            val deltaSigma = capB * sinSigma * (
                cos2SigmaM + capB / 4.0 * (
                    cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM) -
                        capB / 6.0 * cos2SigmaM * (-3.0 + 4.0 * sinSigma * sinSigma) *
                        (-3.0 + 4.0 * cos2SigmaM * cos2SigmaM)
                )
            )
            val dist = WGS84_B * capA * (sigma - deltaSigma)
            return if (dist.isFinite() && dist >= 0.0) dist else haversineDistanceMeters(lat1, lon1, lat2, lon2)
        }

        /**
         * Initial forward azimuth / compass bearing in degrees [0, 360) from point 1 to point 2.
         */
        fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val dLon = Math.toRadians(lon2 - lon1)
            val y = sin(dLon) * cos(phi2)
            val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
            val deg = Math.toDegrees(atan2(y, x))
            return ((deg % 360.0) + 360.0) % 360.0
        }

        /**
         * Maps compass bearing in degrees [0, 360) to natural Chinese 8-point direction label.
         */
        fun bearingToCompassZh(degrees: Double): String {
            val norm = ((degrees % 360.0) + 360.0) % 360.0
            return when {
                norm < 22.5 || norm >= 337.5 -> "正北"
                norm < 67.5 -> "东北"
                norm < 112.5 -> "正东"
                norm < 157.5 -> "东南"
                norm < 202.5 -> "正南"
                norm < 247.5 -> "西南"
                norm < 292.5 -> "正西"
                else -> "西北"
            }
        }

        private fun isOutOfChina(lat: Double, lon: Double): Boolean =
            lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271

        private fun transformGcjLat(x: Double, y: Double): Double {
            var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
            ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
            ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
            ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
            return ret
        }

        private fun transformGcjLon(x: Double, y: Double): Double {
            var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
            ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
            ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
            ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
            return ret
        }

        private fun gcjOffset(lat: Double, lon: Double): Pair<Double, Double> {
            var dLat = transformGcjLat(lon - 105.0, lat - 35.0)
            var dLon = transformGcjLon(lon - 105.0, lat - 35.0)
            val radLat = lat / 180.0 * PI
            var magic = sin(radLat)
            magic = 1.0 - GCJ_EE * magic * magic
            val sqrtMagic = sqrt(magic)
            dLat = (dLat * 180.0) / ((GCJ_A * (1.0 - GCJ_EE)) / (magic * sqrtMagic) * PI)
            dLon = (dLon * 180.0) / (GCJ_A / sqrtMagic * cos(radLat) * PI)
            return dLat to dLon
        }

        /**
         * Pure-Kotlin WGS-84 → GCJ-02 coordinate conversion (returns unchanged outside Mainland China).
         */
        fun wgs84ToGcj02(lat: Double, lon: Double): Pair<Double, Double> {
            if (isOutOfChina(lat, lon)) return lat to lon
            val (dLat, dLon) = gcjOffset(lat, lon)
            return (lat + dLat) to (lon + dLon)
        }

        /**
         * Exact iterative GCJ-02 → WGS-84 inversion (sub-millimeter precision, returns unchanged outside China).
         */
        fun gcj02ToWgs84(lat: Double, lon: Double): Pair<Double, Double> {
            if (isOutOfChina(lat, lon)) return lat to lon
            var wLat = lat
            var wLon = lon
            for (i in 0 until 10) {
                val (gLat, gLon) = wgs84ToGcj02(wLat, wLon)
                val errLat = gLat - lat
                val errLon = gLon - lon
                wLat -= errLat
                wLon -= errLon
                if (abs(errLat) < 1e-8 && abs(errLon) < 1e-8) break
            }
            return wLat to wLon
        }

        private fun interpolateGreatCircle(
            lat1: Double,
            lon1: Double,
            lat2: Double,
            lon2: Double,
            segments: Int,
        ): List<Pair<Double, Double>> {
            val steps = segments.coerceAtLeast(2)
            val phi1 = Math.toRadians(lat1)
            val lam1 = Math.toRadians(lon1)
            val phi2 = Math.toRadians(lat2)
            val lam2 = Math.toRadians(lon2)
            val x1 = cos(phi1) * cos(lam1)
            val y1 = cos(phi1) * sin(lam1)
            val z1 = sin(phi1)
            val x2 = cos(phi2) * cos(lam2)
            val y2 = cos(phi2) * sin(lam2)
            val z2 = sin(phi2)
            val dot = (x1 * x2 + y1 * y2 + z1 * z2).coerceIn(-1.0, 1.0)
            val omega = atan2(sqrt((1.0 - dot * dot).coerceAtLeast(0.0)), dot)

            return buildList(steps + 1) {
                for (i in 0..steps) {
                    val f = i.toDouble() / steps.toDouble()
                    if (omega < 1e-6) {
                        add((lat1 + (lat2 - lat1) * f) to (lon1 + (lon2 - lon1) * f))
                    } else {
                        val sinO = sin(omega)
                        val a = sin((1.0 - f) * omega) / sinO
                        val b = sin(f * omega) / sinO
                        val x = a * x1 + b * x2
                        val y = a * y1 + b * y2
                        val z = a * z1 + b * z2
                        val lat = Math.toDegrees(atan2(z, sqrt(x * x + y * y)))
                        val lon = Math.toDegrees(atan2(y, x))
                        add(lat to lon)
                    }
                }
            }
        }

        private const val MAX_NAV_FIX_ACCURACY_METERS = 80f
        private const val MAX_STEP_LOOKAHEAD_WINDOW = 2

        val OFFLINE_LANDMARK_COUNT: Int
            get() = OFFLINE_GEO_INDEX.size

        /**
         * Built-in compact offline geo-landmark index (156 major China & Global cities, airports, HSR stations & landmarks).
         * All coordinates are verified WGS-84 (lat, lon).
         */
        private val OFFLINE_GEO_INDEX: List<OfflineGeoEntry> = listOf(
            // ===== Major China Cities (51) =====
            OfflineGeoEntry("北京", "中国北京市 · 首都", 39.9042, 116.4074, "城市", "beijing bj 北京市"),
            OfflineGeoEntry("上海", "中国上海市 · 国际经济中心", 31.2304, 121.4737, "城市", "shanghai sh 上海市"),
            OfflineGeoEntry("广州", "中国广东省广州市", 23.1291, 113.2644, "城市", "guangzhou gz canton 广州市"),
            OfflineGeoEntry("深圳", "中国广东省深圳市", 22.5431, 114.0579, "城市", "shenzhen sz 深圳市"),
            OfflineGeoEntry("杭州", "中国浙江省杭州市", 30.2741, 120.1551, "城市", "hangzhou hz 杭州市"),
            OfflineGeoEntry("成都", "中国四川省成都市", 30.5728, 104.0668, "城市", "chengdu cd 成都市"),
            OfflineGeoEntry("武汉", "中国湖北省武汉市", 30.5928, 114.3055, "城市", "wuhan wh 武汉市"),
            OfflineGeoEntry("西安", "中国陕西省西安市", 34.3416, 108.9398, "城市", "xian xi'an xa 西安市"),
            OfflineGeoEntry("南京", "中国江苏省南京市", 32.0603, 118.7969, "城市", "nanjing nj 南京市"),
            OfflineGeoEntry("重庆", "中国重庆市", 29.5630, 106.5516, "城市", "chongqing cq 重庆市"),
            OfflineGeoEntry("天津", "中国天津市", 39.0842, 117.2009, "城市", "tianjin tj 天津市"),
            OfflineGeoEntry("苏州", "中国江苏省苏州市", 31.2990, 120.5853, "城市", "suzhou 苏州市"),
            OfflineGeoEntry("郑州", "中国河南省郑州市", 34.7466, 113.6253, "城市", "zhengzhou zz 郑州市"),
            OfflineGeoEntry("许昌", "中国河南省许昌市", 34.0355, 113.8526, "城市", "xuchang xc 许昌市 魏都"),
            OfflineGeoEntry("长沙", "中国湖南省长沙市", 28.2282, 112.9388, "城市", "changsha cs 长沙市"),
            OfflineGeoEntry("青岛", "中国山东省青岛市", 36.0671, 120.3826, "城市", "qingdao qd 青岛市"),
            OfflineGeoEntry("厦门", "中国福建省厦门市", 24.4798, 118.0894, "城市", "xiamen xm amoy 厦门市"),
            OfflineGeoEntry("昆明", "中国云南省昆明市", 24.8801, 102.8329, "城市", "kunming km 昆明市"),
            OfflineGeoEntry("哈尔滨", "中国黑龙江省哈尔滨市", 45.8038, 126.5350, "城市", "harbin haerbin hrb 哈尔滨市"),
            OfflineGeoEntry("大连", "中国辽宁省大连市", 38.9140, 121.6147, "城市", "dalian dl 大连市"),
            OfflineGeoEntry("沈阳", "中国辽宁省沈阳市", 41.8057, 123.4315, "城市", "shenyang sy 沈阳市"),
            OfflineGeoEntry("济南", "中国山东省济南市", 36.6512, 117.1201, "城市", "jinan jn 济南市"),
            OfflineGeoEntry("合肥", "中国安徽省合肥市", 31.8206, 117.2272, "城市", "hefei hf 合肥市"),
            OfflineGeoEntry("福州", "中国福建省福州市", 26.0745, 119.2965, "城市", "fuzhou fz 福州市"),
            OfflineGeoEntry("宁波", "中国浙江省宁波市", 29.8683, 121.5440, "城市", "ningbo nb 宁波市"),
            OfflineGeoEntry("无锡", "中国江苏省无锡市", 31.4912, 120.3119, "城市", "wuxi wx 无锡市"),
            OfflineGeoEntry("佛山", "中国广东省佛山市", 23.0215, 113.1214, "城市", "foshan fs 佛山市"),
            OfflineGeoEntry("东莞", "中国广东省东莞市", 23.0207, 113.7518, "城市", "dongguan dg 东莞市"),
            OfflineGeoEntry("珠海", "中国广东省珠海市", 22.2707, 113.5767, "城市", "zhuhai zh 珠海市"),
            OfflineGeoEntry("长春", "中国吉林省长春市", 43.8171, 125.3235, "城市", "changchun cc 长春市"),
            OfflineGeoEntry("太原", "中国山西省太原市", 37.8706, 112.5489, "城市", "taiyuan ty 太原市"),
            OfflineGeoEntry("石家庄", "中国河北省石家庄市", 38.0428, 114.5149, "城市", "shijiazhuang sjz 石家庄市"),
            OfflineGeoEntry("南昌", "中国江西省南昌市", 28.6829, 115.8582, "城市", "nanchang nc 南昌市"),
            OfflineGeoEntry("贵阳", "中国贵州省贵阳市", 26.6470, 106.6302, "城市", "guiyang gy 贵阳市"),
            OfflineGeoEntry("南宁", "中国广西壮族自治区南宁市", 22.8170, 108.3665, "城市", "nanning nn 南宁市"),
            OfflineGeoEntry("海口", "中国海南省海口市", 20.0440, 110.1999, "城市", "haikou hk 海口市"),
            OfflineGeoEntry("三亚", "中国海南省三亚市", 18.2528, 109.5120, "城市", "sanya sy 三亚市"),
            OfflineGeoEntry("兰州", "中国甘肃省兰州市", 36.0611, 103.8343, "城市", "lanzhou lz 兰州市"),
            OfflineGeoEntry("乌鲁木齐", "中国新疆维吾尔自治区乌鲁木齐市", 43.8256, 87.6168, "城市", "urumqi wulumuqi urc 乌鲁木齐市"),
            OfflineGeoEntry("拉萨", "中国西藏自治区拉萨市", 29.6525, 91.1721, "城市", "lhasa lasa 拉萨市"),
            OfflineGeoEntry("呼和浩特", "中国内蒙古自治区呼和浩特市", 40.8426, 111.7492, "城市", "hohhot huhehaote 呼和浩特市"),
            OfflineGeoEntry("银川", "中国宁夏回族自治区银川市", 38.4872, 106.2309, "城市", "yinchuan yc 银川市"),
            OfflineGeoEntry("西宁", "中国青海省西宁市", 36.6171, 101.7782, "城市", "xining xn 西宁市"),
            OfflineGeoEntry("洛阳", "中国河南省洛阳市", 34.6197, 112.4540, "城市", "luoyang ly 洛阳市"),
            OfflineGeoEntry("开封", "中国河南省开封市", 34.7972, 114.3076, "城市", "kaifeng kf 开封市"),
            OfflineGeoEntry("桂林", "中国广西壮族自治区桂林市", 25.2740, 110.2991, "城市", "guilin gl 桂林市"),
            OfflineGeoEntry("丽江", "中国云南省丽江市", 26.8550, 100.2278, "城市", "lijiang lj 丽江市"),
            OfflineGeoEntry("香港", "中国香港特别行政区", 22.3193, 114.1694, "城市", "hongkong hong kong hk 香港特别行政区"),
            OfflineGeoEntry("澳门", "中国澳门特别行政区", 22.1987, 113.5439, "城市", "macau macao mo 澳门特别行政区"),
            OfflineGeoEntry("台北", "中国台湾省台北市", 25.0330, 121.5654, "城市", "taipei tp 台北市"),
            OfflineGeoEntry("高雄", "中国台湾省高雄市", 22.6273, 120.3014, "城市", "kaohsiung gaoxiong 高雄市"),

            // ===== Major Global Cities (28) =====
            OfflineGeoEntry("东京", "日本东京都 · Tokyo, Japan", 35.6762, 139.6503, "国际城市", "tokyo dongjing jp japan"),
            OfflineGeoEntry("大阪", "日本大阪府 · Osaka, Japan", 34.6937, 135.5023, "国际城市", "osaka daban japan"),
            OfflineGeoEntry("京都", "日本京都府 · Kyoto, Japan", 35.0116, 135.7681, "国际城市", "kyoto jingdu japan"),
            OfflineGeoEntry("首尔", "韩国首尔特别市 · Seoul, South Korea", 37.5665, 126.9780, "国际城市", "seoul shouer korea"),
            OfflineGeoEntry("新加坡", "新加坡共和国 · Singapore", 1.3521, 103.8198, "国际城市", "singapore sg xinjiapo"),
            OfflineGeoEntry("曼谷", "泰国曼谷 · Bangkok, Thailand", 13.7563, 100.5018, "国际城市", "bangkok mangu thailand"),
            OfflineGeoEntry("吉隆坡", "马来西亚吉隆坡 · Kuala Lumpur", 3.1390, 101.6869, "国际城市", "kuala lumpur kl jilongpo"),
            OfflineGeoEntry("悉尼", "澳大利亚悉尼 · Sydney, Australia", -33.8688, 151.2093, "国际城市", "sydney xini australia"),
            OfflineGeoEntry("墨尔本", "澳大利亚墨尔本 · Melbourne, Australia", -37.8136, 144.9631, "国际城市", "melbourne moerben australia"),
            OfflineGeoEntry("迪拜", "阿联酋迪拜 · Dubai, UAE", 25.2048, 55.2708, "国际城市", "dubai dibai uae"),
            OfflineGeoEntry("伦敦", "英国伦敦 · London, United Kingdom", 51.5074, -0.1278, "国际城市", "london lundun uk"),
            OfflineGeoEntry("巴黎", "法国巴黎 · Paris, France", 48.8566, 2.3522, "国际城市", "paris bali france"),
            OfflineGeoEntry("柏林", "德国柏林 · Berlin, Germany", 52.5200, 13.4050, "国际城市", "berlin bolin germany"),
            OfflineGeoEntry("慕尼黑", "德国慕尼黑 · Munich, Germany", 48.1351, 11.5820, "国际城市", "munich munihei germany"),
            OfflineGeoEntry("法兰克福", "德国法兰克福 · Frankfurt, Germany", 50.1109, 8.6821, "国际城市", "frankfurt falankefu germany"),
            OfflineGeoEntry("罗马", "意大利罗马 · Rome, Italy", 41.9028, 12.4964, "国际城市", "rome luoma italy"),
            OfflineGeoEntry("米兰", "意大利米兰 · Milan, Italy", 45.4642, 9.1900, "国际城市", "milan italy"),
            OfflineGeoEntry("马德里", "西班牙马德里 · Madrid, Spain", 40.4168, -3.7038, "国际城市", "madrid madeli spain"),
            OfflineGeoEntry("阿姆斯特丹", "荷兰阿姆斯特丹 · Amsterdam", 52.3676, 4.9041, "国际城市", "amsterdam amusitedan"),
            OfflineGeoEntry("苏黎世", "瑞士苏黎世 · Zurich, Switzerland", 47.3769, 8.5417, "国际城市", "zurich sulishi switzerland"),
            OfflineGeoEntry("纽约", "美国纽约 · New York, USA", 40.7128, -74.0060, "国际城市", "new york nyc niuyue usa"),
            OfflineGeoEntry("旧金山", "美国旧金山 · San Francisco, USA", 37.7749, -122.4194, "国际城市", "san francisco sf jiujinshan"),
            OfflineGeoEntry("洛杉矶", "美国洛杉矶 · Los Angeles, USA", 34.0522, -118.2437, "国际城市", "los angeles la luoshanji"),
            OfflineGeoEntry("西雅图", "美国西雅图 · Seattle, USA", 47.6062, -122.3321, "国际城市", "seattle xiyatu usa"),
            OfflineGeoEntry("芝加哥", "美国芝加哥 · Chicago, USA", 41.8781, -87.6298, "国际城市", "chicago zhijiage usa"),
            OfflineGeoEntry("波士顿", "美国波士顿 · Boston, USA", 42.3601, -71.0589, "国际城市", "boston boshidun usa"),
            OfflineGeoEntry("多伦多", "加拿大多伦多 · Toronto, Canada", 43.6532, -79.3832, "国际城市", "toronto duolunduo canada"),
            OfflineGeoEntry("温哥华", "加拿大温哥华 · Vancouver, Canada", 49.2827, -123.1207, "国际城市", "vancouver wengehua canada"),

            // ===== Major Airports (31) =====
            OfflineGeoEntry("北京首都国际机场", "PEK · 北京市顺义区首都机场", 40.0799, 116.6031, "机场", "pek 首都机场 beijing capital airport"),
            OfflineGeoEntry("北京大兴国际机场", "PKX · 北京市大兴区大兴机场", 39.5098, 116.4105, "机场", "pkx 大兴机场 beijing daxing airport"),
            OfflineGeoEntry("上海浦东国际机场", "PVG · 上海市浦东新区浦东机场", 31.1443, 121.8083, "机场", "pvg 浦东机场 shanghai pudong airport"),
            OfflineGeoEntry("上海虹桥国际机场", "SHA · 上海市长宁区虹桥机场", 31.1979, 121.3363, "机场", "sha 虹桥机场 shanghai hongqiao airport"),
            OfflineGeoEntry("广州白云国际机场", "CAN · 广州市花都区白云机场", 23.3924, 113.2988, "机场", "can 白云机场 guangzhou baiyun airport"),
            OfflineGeoEntry("深圳宝安国际机场", "SZX · 深圳市宝安区宝安机场", 22.6393, 113.8107, "机场", "szx 宝安机场 shenzhen baoan airport"),
            OfflineGeoEntry("杭州萧山国际机场", "HGH · 杭州市萧山区萧山机场", 30.2295, 120.4344, "机场", "hgh 萧山机场 hangzhou xiaoshan airport"),
            OfflineGeoEntry("成都双流国际机场", "CTU · 成都市双流区双流机场", 30.5785, 103.9471, "机场", "ctu 双流机场 chengdu shuangliu airport"),
            OfflineGeoEntry("成都天府国际机场", "TFU · 成都市简阳市天府机场", 30.3125, 104.4413, "机场", "tfu 天府机场 chengdu tianfu airport"),
            OfflineGeoEntry("西安咸阳国际机场", "XIY · 咸阳市渭城区咸阳机场", 34.4471, 108.7516, "机场", "xiy 咸阳机场 xian xianyang airport"),
            OfflineGeoEntry("郑州新郑国际机场", "CGO · 郑州市航空港区新郑机场", 34.5197, 113.8409, "机场", "cgo 新郑机场 zhengzhou xinzheng airport"),
            OfflineGeoEntry("武汉天河国际机场", "WUH · 武汉市黄陂区天河机场", 30.7838, 114.2081, "机场", "wuh 天河机场 wuhan tianhe airport"),
            OfflineGeoEntry("长沙黄花国际机场", "CSX · 长沙市长沙县黄花机场", 28.1892, 113.2196, "机场", "csx 黄花机场 changsha huanghua airport"),
            OfflineGeoEntry("重庆江北国际机场", "CKG · 重庆市渝北区江北机场", 29.7192, 106.6417, "机场", "ckg 江北机场 chongqing jiangbei airport"),
            OfflineGeoEntry("南京禄口国际机场", "NKG · 南京市江宁区禄口机场", 31.7420, 118.8620, "机场", "nkg 禄口机场 nanjing lukou airport"),
            OfflineGeoEntry("天津滨海国际机场", "TSN · 天津市东丽区滨海机场", 39.1244, 117.3462, "机场", "tsn 滨海机场 tianjin binhai airport"),
            OfflineGeoEntry("青岛胶东国际机场", "TAO · 青岛市胶州市胶东机场", 36.3661, 120.0872, "机场", "tao 胶东机场 qingdao jiaodong airport"),
            OfflineGeoEntry("厦门高崎国际机场", "XMN · 厦门市湖里区高崎机场", 24.5440, 118.1277, "机场", "xmn 高崎机场 xiamen gaoqi airport"),
            OfflineGeoEntry("昆明长水国际机场", "KMG · 昆明市官渡区长水机场", 25.1019, 102.9292, "机场", "kmg 长水机场 kunming changshui airport"),
            OfflineGeoEntry("哈尔滨太平国际机场", "HRB · 哈尔滨市道里区太平机场", 45.6234, 126.2503, "机场", "hrb 太平机场 harbin taiping airport"),
            OfflineGeoEntry("大连周水子国际机场", "DLC · 大连市甘井子区周水子机场", 38.9657, 121.5386, "机场", "dlc 周水子机场 dalian airport"),
            OfflineGeoEntry("香港国际机场", "HKG · 香港赤鱲角国际机场", 22.3080, 113.9185, "机场", "hkg 赤鱲角机场 hong kong airport"),
            OfflineGeoEntry("台北桃园国际机场", "TPE · 台湾省桃园市国际机场", 25.0777, 121.2328, "机场", "tpe 桃园机场 taipei taoyuan airport"),
            OfflineGeoEntry("东京羽田机场", "HND · Tokyo Haneda Airport", 35.5494, 139.7798, "机场", "hnd 羽田机场 haneda tokyo airport"),
            OfflineGeoEntry("东京成田机场", "NRT · Tokyo Narita Airport", 35.7720, 140.3929, "机场", "nrt 成田机场 narita tokyo airport"),
            OfflineGeoEntry("首尔仁川国际机场", "ICN · Incheon International Airport", 37.4602, 126.4407, "机场", "icn 仁川机场 incheon seoul airport"),
            OfflineGeoEntry("新加坡樟宜机场", "SIN · Singapore Changi Airport", 1.3644, 103.9915, "机场", "sin 樟宜机场 changi singapore airport"),
            OfflineGeoEntry("伦敦希思罗机场", "LHR · London Heathrow Airport", 51.4700, -0.4543, "机场", "lhr 希思罗机场 heathrow london airport"),
            OfflineGeoEntry("巴黎戴高乐机场", "CDG · Paris Charles de Gaulle Airport", 49.0097, 2.5479, "机场", "cdg 戴高乐机场 paris airport"),
            OfflineGeoEntry("纽约肯尼迪机场", "JFK · John F. Kennedy Airport", 40.6413, -73.7781, "机场", "jfk 肯尼迪机场 new york airport"),
            OfflineGeoEntry("旧金山国际机场", "SFO · San Francisco International Airport", 37.6213, -122.3790, "机场", "sfo 旧金山机场 san francisco airport"),

            // ===== Major High-Speed Rail Stations (25) =====
            OfflineGeoEntry("北京南站", "北京市丰台区 · 京沪京津高铁枢纽", 39.8651, 116.3789, "高铁站", "beijing south railway station 北京南"),
            OfflineGeoEntry("北京西站", "北京市丰台区 · 京广高铁枢纽", 39.8949, 116.3220, "高铁站", "beijing west railway station 北京西"),
            OfflineGeoEntry("北京朝阳站", "北京市朝阳区 · 京哈高铁枢纽", 39.9462, 116.5063, "高铁站", "beijing chaoyang station 朝阳站"),
            OfflineGeoEntry("上海虹桥站", "上海市闵行区 · 华东高铁核心枢纽", 31.1941, 121.3204, "高铁站", "shanghai hongqiao railway station 虹桥高铁站"),
            OfflineGeoEntry("上海站", "上海市静安区 · 上海铁路总站", 31.2497, 121.4557, "高铁站", "shanghai railway station 新客站"),
            OfflineGeoEntry("广州南站", "广州市番禺区 · 华南高铁枢纽", 22.9890, 113.2690, "高铁站", "guangzhou south station 广州南"),
            OfflineGeoEntry("深圳北站", "深圳市龙华区 · 广深港高铁枢纽", 22.6097, 114.0291, "高铁站", "shenzhen north station 深圳北"),
            OfflineGeoEntry("杭州东站", "杭州市上城区 · 沪昆杭甬高铁枢纽", 30.2909, 120.2127, "高铁站", "hangzhou east station 杭州东"),
            OfflineGeoEntry("成都东站", "成都市成华区 · 西南高铁枢纽", 30.6295, 104.1415, "高铁站", "chengdu east station 成都东"),
            OfflineGeoEntry("武汉站", "武汉市洪山区 · 京广高铁枢纽", 30.6073, 114.4244, "高铁站", "wuhan railway station 武汉高铁站"),
            OfflineGeoEntry("汉口站", "武汉市江汉区 · 汉宜沪汉蓉枢纽", 30.6194, 114.2546, "高铁站", "hankou railway station 汉口"),
            OfflineGeoEntry("西安北站", "西安市未央区 · 西北高铁枢纽", 34.3767, 108.9388, "高铁站", "xian north station 西安北"),
            OfflineGeoEntry("南京南站", "南京市雨花台区 · 京沪宁杭枢纽", 31.9690, 118.7975, "高铁站", "nanjing south station 南京南"),
            OfflineGeoEntry("重庆北站", "重庆市渝北区 · 渝万渝利枢纽", 29.6095, 106.5499, "高铁站", "chongqing north station 重庆北"),
            OfflineGeoEntry("重庆西站", "重庆市沙坪坝区 · 渝贵成渝枢纽", 29.4997, 106.4375, "高铁站", "chongqing west station 重庆西"),
            OfflineGeoEntry("天津站", "天津市河北区 · 京津城际枢纽", 39.1353, 117.2102, "高铁站", "tianjin railway station 天津火车站"),
            OfflineGeoEntry("苏州北站", "苏州市相城区 · 京沪高铁站", 31.4220, 120.6426, "高铁站", "suzhou north station 苏州北"),
            OfflineGeoEntry("郑州东站", "郑州市郑东新区 · 米字形高铁中心", 34.7590, 113.7785, "高铁站", "zhengzhou east station 郑州东"),
            OfflineGeoEntry("许昌东站", "许昌市建安区 · 京广高铁许昌枢纽", 34.0369, 113.8998, "高铁站", "xuchang east station 许昌东"),
            OfflineGeoEntry("长沙南站", "长沙市雨花区 · 京广沪昆交汇枢纽", 28.1469, 113.0652, "高铁站", "changsha south station 长沙南"),
            OfflineGeoEntry("青岛北站", "青岛市李沧区 · 济青青荣高铁枢纽", 36.1695, 120.3746, "高铁站", "qingdao north station 青岛北"),
            OfflineGeoEntry("厦门北站", "厦门市集美区 · 福厦杭深高铁枢纽", 24.6368, 118.0743, "高铁站", "xiamen north station 厦门北"),
            OfflineGeoEntry("昆明南站", "昆明市呈贡区 · 沪昆云桂高铁枢纽", 24.8632, 102.8602, "高铁站", "kunming south station 昆明南"),
            OfflineGeoEntry("哈尔滨西站", "哈尔滨市南岗区 · 哈大哈齐高铁枢纽", 45.7062, 126.5762, "高铁站", "harbin west station 哈尔滨西"),
            OfflineGeoEntry("香港西九龙站", "香港油尖旺区 · 广深港高速铁路终点", 22.3035, 114.1648, "高铁站", "west kowloon station 西九龙"),

            // ===== Iconic Landmarks & Commercial Hubs (21) =====
            OfflineGeoEntry("天安门广场", "北京市东城区长安街 · 城市中心地标", 39.9055, 116.3976, "地标", "tiananmen square 天安门"),
            OfflineGeoEntry("故宫博物院", "北京市东城区景山前街 · 紫禁城", 39.9163, 116.3972, "地标", "forbidden city gugong 紫禁城 故宫"),
            OfflineGeoEntry("颐和园", "北京市海淀区新建宫门路", 39.9999, 116.2755, "地标", "summer palace yiheyuan"),
            OfflineGeoEntry("八达岭长城", "北京市延庆区八达岭特区", 40.3598, 116.0140, "地标", "great wall badaling 长城"),
            OfflineGeoEntry("中关村", "北京市海淀区 · 科技硅谷核心区", 39.9834, 116.3164, "地标", "zhongguancun zgc"),
            OfflineGeoEntry("外滩", "上海市黄浦区中山东一路 · 浦江地标", 31.2400, 121.4903, "地标", "the bund waitan 上海外滩"),
            OfflineGeoEntry("东方明珠", "上海市浦东新区陆家嘴世纪大道", 31.2397, 121.4998, "地标", "oriental pearl tower 陆家嘴"),
            OfflineGeoEntry("上海迪士尼度假区", "上海市浦东新区川沙新镇", 31.1434, 121.6580, "地标", "shanghai disney resort 迪士尼"),
            OfflineGeoEntry("广州塔", "广州市海珠区阅江西路 · 小蛮腰", 23.1065, 113.3245, "地标", "canton tower 小蛮腰"),
            OfflineGeoEntry("深圳湾公园", "深圳市南山区滨海大道", 22.5210, 113.9522, "地标", "shenzhen bay park 深圳湾"),
            OfflineGeoEntry("杭州西湖", "杭州市西湖区龙井路 · 世界文化遗产", 30.2429, 120.1487, "地标", "west lake xihu 西湖"),
            OfflineGeoEntry("成都春熙路", "成都市锦江区核心商圈 · 太古里", 30.6562, 104.0808, "地标", "chunxi road taikoo li 春熙路 太古里"),
            OfflineGeoEntry("成都大熊猫繁育研究基地", "成都市成华区熊猫大道", 30.7330, 104.1444, "地标", "panda base 熊猫基地"),
            OfflineGeoEntry("武汉黄鹤楼", "武汉市武昌区蛇山西山坡", 30.5446, 114.3025, "地标", "yellow crane tower huanghelou 黄鹤楼"),
            OfflineGeoEntry("西安大雁塔", "西安市雁塔区大慈恩寺 · 大唐不夜城", 34.2186, 108.9642, "地标", "giant wild goose pagoda dayanta 大雁塔 大唐不夜城"),
            OfflineGeoEntry("秦始皇兵马俑", "西安市临潼区秦陵北路", 34.3841, 109.2785, "地标", "terracotta warriors bingmayong 兵马俑"),
            OfflineGeoEntry("南京夫子庙", "南京市秦淮区贡院西街 · 秦淮河", 32.0209, 118.7892, "地标", "confucius temple fuzimiao 夫子庙"),
            OfflineGeoEntry("重庆洪崖洞", "重庆市渝中区嘉陵江滨江路", 29.5624, 106.5789, "地标", "hongyadong 洪崖洞 解放碑"),
            OfflineGeoEntry("许昌胖东来天使城", "许昌市建安区建安大道 · 胖东来旗舰", 34.0419, 113.8618, "地标", "pangdonglai angel city 胖东来 天使城"),
            OfflineGeoEntry("许昌胖东来时代广场", "许昌市魏都区七一路", 34.0273, 113.8295, "地标", "pangdonglai times square 时代广场"),
            OfflineGeoEntry("厦门鼓浪屿", "厦门市思明区鼓浪屿风景区", 24.4475, 118.0672, "地标", "gulangyu 鼓浪屿"),
        )
    }
}
