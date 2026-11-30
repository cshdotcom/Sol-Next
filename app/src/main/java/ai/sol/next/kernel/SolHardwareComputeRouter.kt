/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.kernel

import android.graphics.Bitmap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Sol-Next v9.3.0 Hardware Compute Tier Router & Telemetry Facade.
 *
 * Bridges Kotlin vision/perception/inference callers to the multi-tier native compute hierarchy
 * inside `libsol_kernel.so` v6.00:
 *  - Tier 0: Android NNAPI Hardware NPU (Hexagon HTP / MediaTek APU / Kirin NPU)
 *  - Tier 1: Vulkan 1.1 Compute Shaders (Adreno / Mali / Immortalis GPU for >= 720p frames & large GEMM)
 *  - Tier 2: Hand-written ARM64 Assembly (ARMv9 SVE2 -> ARMv8.6 I8MM `smmla` -> ARMv8.2 DotProd `sdot` -> NEON `ld4`/`uabd`/`fmla`)
 *  - Tier 3: Portable JVM fallback (for host unit tests & non-native environments)
 */
object SolHardwareComputeRouter {
    const val GPU_FRAME_MIN_PIXELS: Int = 720 * 1280
    const val GPU_MATMUL_MIN_OPS: Long = 65_536L
    const val NPU_LINEAR_MIN_PARAMS: Int = 2_048

    enum class ComputeTier {
        NPU_NNAPI,
        VULKAN_GPU,
        ARM64_SVE2_ASM,
        ARM64_I8MM_DOTPROD_ASM,
        ARM64_NEON_ASM,
        JVM_FALLBACK,
    }

    data class CpuIsaProfile(
        val aarch64: Boolean,
        val neon: Boolean,
        val dotprod: Boolean,
        val i8mm: Boolean,
        val fp16: Boolean,
        val sve2: Boolean,
        val activeQ8Tier: String,
    )

    data class VulkanGpuProfile(
        val available: Boolean,
        val isHardwareGpu: Boolean,
        val pipelinesReady: Boolean,
        val deviceName: String,
        val deviceType: String,
        val apiVersion: String,
        val maxWorkgroupInvocations: Int,
        val subgroupSize: Int,
        val subgroupCompute: Boolean,
        val spirvBytes: List<Int>,
    )

    data class OpenClProfile(
        val available: Boolean,
        val libraryPath: String,
        val platformName: String,
        val deviceName: String,
        val vendor: String,
        val computeUnits: Int,
        val version: String,
    )

    data class NnapiNpuProfile(
        val npuReady: Boolean,
        val npuExecutionVerified: Boolean,
        val npuSelfTestUs: Long,
        val accelerators: List<String>,
        val gpus: List<String>,
        val cpus: List<String>,
    )

    data class QualcommQnnProfile(
        val htpAvailable: Boolean,
        val htpPath: String,
        val htpProviderSymbol: Boolean,
        val systemAvailable: Boolean,
        val cdsprpcAvailable: Boolean,
    )

    data class HardwareComputeProfile(
        val kernelVersion: Int,
        val nativeLoaded: Boolean,
        val cpuIsa: CpuIsaProfile,
        val vulkan: VulkanGpuProfile,
        val opencl: OpenClProfile,
        val nnapi: NnapiNpuProfile,
        val qnn: QualcommQnnProfile,
        val routingFrame: String,
        val routingMatmul: String,
        val routingNeural: String,
    )

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var cachedProfile: HardwareComputeProfile? = null

    /** Probes (and caches) live device hardware capabilities from `libsol_kernel.so`. */
    fun probeProfile(forceRefresh: Boolean = false): HardwareComputeProfile {
        if (!forceRefresh) {
            cachedProfile?.let { return it }
        }
        val rawJson = SolNativeKernel.probeHardwareComputeJson()
        val parsed = parseProfileJson(rawJson, nativeLoaded = SolNativeKernel.loaded)
        cachedProfile = parsed
        return parsed
    }

    /** Parses a `nativeProbeHardwareCompute()` JSON payload cleanly without `org.json` Android stubs. */
    fun parseProfileJson(json: String, nativeLoaded: Boolean = SolNativeKernel.loaded): HardwareComputeProfile {
        val root = runCatching { jsonParser.parseToJsonElement(json).jsonObject }.getOrNull()
        val isaObj = root?.obj("cpuIsa")
        val vkObj = root?.obj("vulkan")
        val clObj = root?.obj("opencl")
        val nnObj = root?.obj("nnapi")
        val qnnObj = root?.obj("qnn")
        val routeObj = root?.obj("routing")

        return HardwareComputeProfile(
            kernelVersion = root?.int("kernelVersion") ?: 0,
            nativeLoaded = nativeLoaded,
            cpuIsa = CpuIsaProfile(
                aarch64 = isaObj?.bool("aarch64") ?: false,
                neon = isaObj?.bool("neon") ?: false,
                dotprod = isaObj?.bool("dotprod") ?: false,
                i8mm = isaObj?.bool("i8mm") ?: false,
                fp16 = isaObj?.bool("fp16") ?: false,
                sve2 = isaObj?.bool("sve2") ?: false,
                activeQ8Tier = isaObj?.str("activeQ8Tier") ?: "jvm-fallback",
            ),
            vulkan = VulkanGpuProfile(
                available = vkObj?.bool("available") ?: false,
                isHardwareGpu = vkObj?.bool("isHardwareGpu") ?: false,
                pipelinesReady = vkObj?.bool("pipelinesReady") ?: false,
                deviceName = vkObj?.str("deviceName") ?: "",
                deviceType = vkObj?.str("deviceType") ?: "none",
                apiVersion = vkObj?.str("apiVersion") ?: "",
                maxWorkgroupInvocations = vkObj?.int("maxWorkgroupInvocations") ?: 0,
                subgroupSize = vkObj?.int("subgroupSize") ?: 0,
                subgroupCompute = vkObj?.bool("subgroupCompute") ?: false,
                spirvBytes = vkObj?.intList("spirvBytes") ?: emptyList(),
            ),
            opencl = OpenClProfile(
                available = clObj?.bool("available") ?: false,
                libraryPath = clObj?.str("libraryPath") ?: "",
                platformName = clObj?.str("platformName") ?: "",
                deviceName = clObj?.str("deviceName") ?: "",
                vendor = clObj?.str("vendor") ?: "",
                computeUnits = clObj?.int("computeUnits") ?: 0,
                version = clObj?.str("version") ?: "",
            ),
            nnapi = NnapiNpuProfile(
                npuReady = nnObj?.bool("npuReady") ?: false,
                npuExecutionVerified = nnObj?.bool("npuExecutionVerified") ?: false,
                npuSelfTestUs = nnObj?.long("npuSelfTestUs") ?: 0L,
                accelerators = nnObj?.strList("accelerators") ?: emptyList(),
                gpus = nnObj?.strList("gpus") ?: emptyList(),
                cpus = nnObj?.strList("cpus") ?: emptyList(),
            ),
            qnn = QualcommQnnProfile(
                htpAvailable = qnnObj?.bool("htpAvailable") ?: false,
                htpPath = qnnObj?.str("htpPath") ?: "",
                htpProviderSymbol = qnnObj?.bool("htpProviderSymbol") ?: false,
                systemAvailable = qnnObj?.bool("systemAvailable") ?: false,
                cdsprpcAvailable = qnnObj?.bool("cdsprpcAvailable") ?: false,
            ),
            routingFrame = routeObj?.str("frame") ?: "jvm-fallback",
            routingMatmul = routeObj?.str("matmul") ?: "jvm-fallback",
            routingNeural = routeObj?.str("neural") ?: "jvm-fallback",
        )
    }

    /**
     * Selects optimal execution tier for RGBA8888 frame stats / diff / crop-resize:
     * - Small surfaces (`< 720p`) remain on ARM64 NEON/SVE2 ASM (zero GPU submit overhead).
     * - Large surfaces (`>= 720p`) offload to Vulkan 1.1 hardware GPU when pipelines are live.
     */
    fun selectFrameTier(
        width: Int,
        height: Int,
        profile: HardwareComputeProfile = probeProfile(),
    ): ComputeTier {
        if (!profile.nativeLoaded) return ComputeTier.JVM_FALLBACK
        val pixels = width.toLong().coerceAtLeast(0L) * height.toLong().coerceAtLeast(0L)
        if (pixels >= GPU_FRAME_MIN_PIXELS && profile.vulkan.isHardwareGpu && profile.vulkan.pipelinesReady) {
            return ComputeTier.VULKAN_GPU
        }
        return when {
            profile.cpuIsa.sve2 -> ComputeTier.ARM64_SVE2_ASM
            profile.cpuIsa.neon -> ComputeTier.ARM64_NEON_ASM
            else -> ComputeTier.JVM_FALLBACK
        }
    }

    /**
     * Selects optimal execution tier for quantized INT8 matrix multiplication (`W[rows, cols] * X[batch, cols]^T`).
     */
    fun selectMatmulTier(
        rows: Int,
        batch: Int,
        cols: Int,
        profile: HardwareComputeProfile = probeProfile(),
    ): ComputeTier {
        if (!profile.nativeLoaded) return ComputeTier.JVM_FALLBACK
        val ops = rows.toLong().coerceAtLeast(0L) * batch.toLong().coerceAtLeast(0L) * cols.toLong().coerceAtLeast(0L)
        val largeMatmul = ops >= GPU_MATMUL_MIN_OPS && (batch >= 4 || rows.toLong() * cols.toLong() >= 262_144L)
        if (largeMatmul && profile.vulkan.isHardwareGpu && profile.vulkan.pipelinesReady) {
            return ComputeTier.VULKAN_GPU
        }
        return when {
            profile.cpuIsa.sve2 -> ComputeTier.ARM64_SVE2_ASM
            profile.cpuIsa.i8mm || profile.cpuIsa.dotprod -> ComputeTier.ARM64_I8MM_DOTPROD_ASM
            profile.cpuIsa.neon -> ComputeTier.ARM64_NEON_ASM
            else -> ComputeTier.JVM_FALLBACK
        }
    }

    /** Selects optimal execution tier for dense neural layers (NNAPI Hardware NPU vs ARM64 NEON ASM). */
    fun selectNeuralTier(
        rows: Int,
        cols: Int,
        profile: HardwareComputeProfile = probeProfile(),
    ): ComputeTier {
        if (!profile.nativeLoaded) return ComputeTier.JVM_FALLBACK
        val params = rows.toLong().coerceAtLeast(0L) * cols.toLong().coerceAtLeast(0L)
        if (params >= NPU_LINEAR_MIN_PARAMS && profile.nnapi.npuExecutionVerified) {
            return ComputeTier.NPU_NNAPI
        }
        return when {
            profile.cpuIsa.sve2 -> ComputeTier.ARM64_SVE2_ASM
            profile.cpuIsa.i8mm || profile.cpuIsa.dotprod -> ComputeTier.ARM64_I8MM_DOTPROD_ASM
            profile.cpuIsa.neon -> ComputeTier.ARM64_NEON_ASM
            else -> ComputeTier.JVM_FALLBACK
        }
    }

    /** Zero-copy bitmap ROI crop + bilinear resize (Vulkan 1.1 Compute / ARM64 NEON ASM). */
    fun resizeCropBitmap(
        src: Bitmap,
        dst: Bitmap,
        cropL: Int = 0,
        cropT: Int = 0,
        cropR: Int = src.width,
        cropB: Int = src.height,
    ): Boolean = SolNativeKernel.resizeCropBitmapZeroCopy(src, dst, cropL, cropT, cropR, cropB)

    /** Zero-copy `< 0.15ms` full-frame bitmap pixel diff + 4x4 block max change ratio. */
    fun diffBitmaps(bmpA: Bitmap, bmpB: Bitmap): SolNativeKernel.BitmapDiffResult? =
        SolNativeKernel.diffBitmapsZeroCopy(bmpA, bmpB)

    /** Quantized INT8 matrix-vector multiply with automatic SVE2/I8MM/DotProd/NEON/Vulkan dispatch. */
    fun quantizedGemv(
        weightsI8: ByteArray,
        inputI8: ByteArray,
        scales: FloatArray,
        rows: Int,
        cols: Int,
    ): FloatArray = SolNativeKernel.q8Gemv(weightsI8, inputI8, scales, rows, cols)

    /** Single-pass ARM64 NEON `fmla` FP32 cosine similarity (`-1f..+1f`). */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float =
        SolNativeKernel.cosineSimF32(a, b)

    /**
     * Symmetric per-vector INT8 quantization helper (`v_f32 ~= q_i8 * scale`).
     * Produces `(ByteArray in -127..127, scale)` ready for `quantizedGemv`.
     */
    fun quantizeF32ToI8(src: FloatArray): Pair<ByteArray, Float> {
        if (src.isEmpty()) return ByteArray(0) to 1f
        var maxAbs = 0f
        for (v in src) {
            if (v.isFinite()) {
                val a = abs(v)
                if (a > maxAbs) maxAbs = a
            }
        }
        if (maxAbs < 1e-12f) {
            return ByteArray(src.size) to 1f
        }
        val scale = maxAbs / 127f
        val inv = 127f / maxAbs
        val out = ByteArray(src.size) { i ->
            val v = src[i]
            if (v.isFinite()) (v * inv).roundToInt().coerceIn(-127, 127).toByte() else 0
        }
        return out to scale
    }

    /** Runs live on-device micro-benchmarks (Scalar vs ARM64 ASM + hardware probe JSON). */
    fun runOnDeviceBenchmarkJson(): String = SolNativeKernel.runComputeBenchmarkJson()

    /** Compact single-line hardware capability summary for diagnostics and QA logs. */
    fun formatSummaryLine(profile: HardwareComputeProfile = probeProfile()): String {
        val vk = if (profile.vulkan.available) {
            "${profile.vulkan.deviceName}(Vk${profile.vulkan.apiVersion},pipe=${profile.vulkan.pipelinesReady})"
        } else {
            "none"
        }
        val npu = if (profile.nnapi.accelerators.isNotEmpty()) {
            "${profile.nnapi.accelerators.joinToString(",")}(verified=${profile.nnapi.npuExecutionVerified})"
        } else {
            "none"
        }
        val qnn = if (profile.qnn.htpAvailable) "QNN-HTP" else if (profile.qnn.cdsprpcAvailable) "Hexagon-RPC" else "none"
        val cl = if (profile.opencl.available) profile.opencl.deviceName.ifBlank { "OpenCL" } else "none"
        return "SolCompute v${profile.kernelVersion} | ISA=${profile.cpuIsa.activeQ8Tier} | GPU=$vk | NPU=$npu | QNN=$qnn | CL=$cl"
    }

    private fun JsonObject.obj(key: String): JsonObject? =
        runCatching { this[key]?.jsonObject }.getOrNull()

    private fun JsonObject.str(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull()

    private fun JsonObject.int(key: String): Int? =
        runCatching { this[key]?.jsonPrimitive?.intOrNull }.getOrNull()

    private fun JsonObject.long(key: String): Long? =
        runCatching { this[key]?.jsonPrimitive?.longOrNull }.getOrNull()

    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() } ?: emptyList()

    private fun JsonObject.intList(key: String): List<Int> =
        (this[key] as? JsonArray)?.mapNotNull { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() } ?: emptyList()
}
