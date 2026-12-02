/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.core.v2

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sol-Mesh-NX — Android Kotlin Core Parity for the Distributed Proof-Carrying Effect-Taint Microkernel.
 *
 * Implements (zero third-party crypto deps; pure JVM/Android stdlib):
 *  1. Full 256-bit Injective Length-Prefixed CanonicalScreenDigest (binding sorted Step.Args & Role/Text/Value)
 *  2. Pre-Act fsync WAL ACT-ONCE Exactly-Once Commit Ledger + 2P-Epoch Forget-Wins Memory CRDT
 *  3. Zero-PII Keyed-HMAC Federated E-Graph Union-Find CRDT with Static-Chrome Admission & Receiver Effect-Monotonicity
 *  4. 5-Term Intent Gravity Router (<1ms, 0 LLM calls, EN/ZH clause split + same-device coalescing)
 */
object SolMeshCrypto {
    fun frameLP(vararg parts: String): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            for (p in parts) {
                val b = p.toByteArray(Charsets.UTF_8)
                out.writeInt(b.size)
                out.write(b)
            }
        }
        return baos.toByteArray()
    }

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    fun hmacFramedHex(key: ByteArray, vararg parts: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return mac.doFinal(frameLP(*parts)).joinToString("") { "%02x".format(it) }
    }

    /** Full 256-bit injective digest binding app, screen, op, target, text, sorted args, and sorted elements. */
    fun canonicalScreenDigest256(
        devId: String,
        app: String,
        screen: String,
        op: String,
        target: String,
        text: String,
        args: Map<String, String> = emptyMap(),
        elements: List<SolUiElement> = emptyList(),
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("SOL-SCR-V1\u0000".toByteArray(Charsets.UTF_8))
        md.update(frameLP(devId, app, screen, op, target.trim().lowercase(), text))
        val sortedArgs = args.entries.sortedBy { it.key }
        md.update(frameLP(sortedArgs.size.toString()))
        for ((k, v) in sortedArgs) {
            md.update(frameLP(k, v))
        }
        val rows = elements.map { el ->
            "${el.role.length}:${el.role}|${el.text.trim().lowercase().length}:${el.text.trim().lowercase()}|${el.value.trim().lowercase().length}:${el.value.trim().lowercase()}"
        }.sorted()
        md.update(frameLP(rows.size.toString()))
        for (r in rows) md.update(frameLP(r))
        return "sha256:" + md.digest().joinToString("") { "%02x".format(it) }
    }
}

@Serializable
data class SolE3LedgerEntry(
    val token: String,
    val state: String, // EXECUTING | COMMITTED | IN_DOUBT
    val preDigest: String,
    val postDigest: String = "",
)

@Serializable
data class SolMemRegCrdt(
    val id: String,
    val topic: String,
    val text: String,
    val epoch: Long,
    val deleted: Boolean,
    val trustRank: Int, // 0=untrusted, 1=agent, 2=user
    val hlcWallMs: Long,
    val hlcDev: String,
)

@Serializable
private data class SolLedgerDisk(
    val entries: Map<String, SolE3LedgerEntry> = emptyMap(),
    val mem: Map<String, SolMemRegCrdt> = emptyMap(),
)

/**
 * Pre-Act fsync WAL ACT-ONCE Commit Ledger + 2P-Epoch Forget-Wins Memory CRDT.
 * Guarantees strictly <= 1 physical actuation per deterministic E3 token across retries & crashes.
 */
class SolExactlyOnceLedger(
    private val walFile: File? = null,
) {
    private val lock = Any()
    private val entries = HashMap<String, SolE3LedgerEntry>()
    private val mem = HashMap<String, SolMemRegCrdt>()

    init {
        loadWal()
    }

    private fun loadWal() {
        val f = walFile ?: return
        if (!f.exists() || f.length() == 0L) return
        runCatching {
            val disk = meshJson.decodeFromString(SolLedgerDisk.serializer(), f.readText(Charsets.UTF_8))
            disk.entries.forEach { (k, v) ->
                entries[k] = if (v.state == "EXECUTING") v.copy(state = "IN_DOUBT") else v
            }
            mem.putAll(disk.mem)
        }
    }

    private fun fsyncWalLocked() {
        val f = walFile ?: return
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.tmp")
        val raw = meshJson.encodeToString(SolLedgerDisk(entries.toMap(), mem.toMap())).toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { out ->
            out.write(raw)
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) {
            f.writeBytes(raw)
            tmp.delete()
        }
    }

    fun computeIdempotencyToken(
        roomId: String,
        runId: String,
        nodeId: String,
        devId: String,
        edgeIdx: Int,
        ancHashes: List<String> = emptyList(),
    ): String {
        val parts = mutableListOf("SOL-E3-IDEM-V1\u0000", roomId, runId, nodeId, devId, edgeIdx.toString())
        parts.addAll(ancHashes.sorted())
        return SolMeshCrypto.sha256Hex(SolMeshCrypto.frameLP(*parts.toTypedArray()))
    }

    fun execE3Once(
        token: String,
        preDigest: String,
        act: () -> String,
        probe: (() -> String?)? = null,
    ): Result<SolE3LedgerEntry> {
        synchronized(lock) {
            val cur = entries[token]
            if (cur != null) {
                if (cur.state == "COMMITTED") return Result.success(cur)
                val probed = probe?.invoke()
                if (probed != null) {
                    val done = SolE3LedgerEntry(token, "COMMITTED", cur.preDigest, probed)
                    entries[token] = done
                    fsyncWalLocked()
                    return Result.success(done)
                }
                return Result.failure(IllegalStateException("e3_in_doubt:$token"))
            }
            entries[token] = SolE3LedgerEntry(token, "EXECUTING", preDigest)
            fsyncWalLocked()
            val postDig = runCatching { act() }.getOrElse { err ->
                entries[token] = SolE3LedgerEntry(token, "IN_DOUBT", preDigest)
                fsyncWalLocked()
                return Result.failure(err)
            }
            val done = SolE3LedgerEntry(token, "COMMITTED", preDigest, postDig)
            entries[token] = done
            fsyncWalLocked()
            return Result.success(done)
        }
    }

    fun mergeMemoryDelta(incoming: SolMemRegCrdt) {
        synchronized(lock) {
            val cur = mem[incoming.id]
            if (cur == null || wins(incoming, cur)) {
                mem[incoming.id] = incoming
                fsyncWalLocked()
            }
        }
    }

    fun getMemory(id: String): SolMemRegCrdt? = synchronized(lock) { mem[id] }

    private fun wins(a: SolMemRegCrdt, b: SolMemRegCrdt): Boolean {
        if (a.epoch != b.epoch) return a.epoch > b.epoch
        if (a.deleted != b.deleted) return a.deleted // Forget-Wins!
        if (a.trustRank != b.trustRank) return a.trustRank > b.trustRank
        if (a.hlcWallMs != b.hlcWallMs) return a.hlcWallMs > b.hlcWallMs
        return a.hlcDev > b.hlcDev
    }

    companion object {
        private val meshJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

data class SolBlindedUnionDelta(
    val deltaId: String,
    val platform: String,
    val nodeAKey: String,
    val nodeBKey: String,
    val role: String,
    val effectCeiling: SolEffectLevel,
)

/**
 * Zero-PII Keyed-HMAC Federated E-Graph CRDT (Android Kotlin Parity).
 * Transmits ONLY pseudorandom HMAC hashes (0 bytes plaintext/PII) and enforces
 * Receiver-Side Local Effect-Monotonicity against Byzantine heal-poisoning.
 */
class SolFederatedEGraph(
    meshKey: ByteArray,
) {
    private val kScr = SolMeshCrypto.hmacFramedHex(meshKey, "sol.egraph.v1.scr").toByteArray(Charsets.UTF_8)
    private val kLbl = SolMeshCrypto.hmacFramedHex(meshKey, "sol.egraph.v1.lbl").toByteArray(Charsets.UTF_8)
    private val parent = HashMap<String, String>()
    private val members = HashMap<String, MutableList<String>>()
    private val maxEff = HashMap<String, SolEffectLevel>()
    private val deltas = LinkedHashMap<String, SolBlindedUnionDelta>()
    var poisonRejectCount: Int = 0
        private set

    fun isAdmissibleStaticLabel(role: String, label: String, isDynamicSlot: Boolean, eff: SolEffectLevel): Boolean {
        if (isDynamicSlot || eff == SolEffectLevel.E3_COMMIT || role !in STATIC_ROLES) return false
        val clean = label.trim()
        return clean.isNotEmpty() && clean.length <= 28 && !RE_PII.containsMatchIn(clean)
    }

    fun labelKey(platform: String, app: String, screen: String, label: String): String {
        val sh = SolMeshCrypto.hmacFramedHex(kScr, platform, app.trim().lowercase(), screen.trim().lowercase())
        val vh = SolMeshCrypto.hmacFramedHex(kLbl, sh, label.trim().lowercase())
        return "lbl:$sh:$vh"
    }

    private fun find(k: String): String {
        val p = parent[k]
        if (p == null) {
            parent[k] = k
            members[k] = mutableListOf(k)
            maxEff[k] = SolEffectLevel.E0_READ
            return k
        }
        if (p != k) parent[k] = find(p)
        return parent[k]!!
    }

    private fun union(a: String, b: String, eff: SolEffectLevel) {
        var ra = find(a)
        var rb = find(b)
        if (ra == rb) {
            if (eff.rank > (maxEff[ra]?.rank ?: 0)) maxEff[ra] = eff
            return
        }
        if (rb < ra) {
            val t = ra; ra = rb; rb = t
        }
        parent[rb] = ra
        members[ra]?.addAll(members[rb].orEmpty())
        members.remove(rb)
        val mergedEff = listOf(maxEff[ra] ?: SolEffectLevel.E0_READ, maxEff[rb] ?: SolEffectLevel.E0_READ, eff).maxBy { it.rank }
        maxEff[ra] = mergedEff
        maxEff.remove(rb)
    }

    fun recordLocalHeal(platform: String, app: String, screen: String, role: String, canonical: String, newLabel: String, eff: SolEffectLevel): SolBlindedUnionDelta? {
        if (!isAdmissibleStaticLabel(role, canonical, false, eff) || !isAdmissibleStaticLabel(role, newLabel, false, eff)) return null
        val ka = labelKey(platform, app, screen, canonical)
        val kb = labelKey(platform, app, screen, newLabel)
        val id = SolMeshCrypto.hmacFramedHex(kScr, "uid", platform, ka, kb)
        val d = SolBlindedUnionDelta(id, platform, ka, kb, role, eff)
        deltas[id] = d
        union(ka, kb, eff)
        return d
    }

    fun exportDeltas(): List<SolBlindedUnionDelta> = deltas.values.toList()

    fun mergeDeltas(incoming: List<SolBlindedUnionDelta>): Pair<Int, Int> {
        var merged = 0
        var rejected = 0
        for (d in incoming) {
            if (d.effectCeiling == SolEffectLevel.E3_COMMIT || d.role !in STATIC_ROLES) {
                rejected++
                poisonRejectCount++
                continue
            }
            if (d.deltaId !in deltas) {
                deltas[d.deltaId] = d
                union(d.nodeAKey, d.nodeBKey, d.effectCeiling)
                merged++
            }
        }
        return merged to rejected
    }

    fun resolveFederated(platform: String, screen: SolUiScreen, edge: SolGuardEdge, vm: SolTraceJitVm): String? {
        if (edge.slotTarget.isNotEmpty() || edge.selector.effect == SolEffectLevel.E3_COMMIT) return null
        val cKey = labelKey(platform, screen.app, screen.screen, edge.selector.canonical)
        if (cKey !in parent) return null
        val root = find(cKey)
        val allowedRank = minOf(edge.selector.effect.rank, (maxEff[root] ?: edge.selector.effect).rank)
        val mset = members[root].orEmpty().toHashSet()
        for (el in screen.elements) {
            if (el.role !in STATIC_ROLES) continue
            if (labelKey(platform, screen.app, screen.screen, el.text) !in mset) continue
            val candEff = vm.classifyEffect(edge.op, el.text)
            if (candEff.rank > allowedRank || candEff == SolEffectLevel.E3_COMMIT) {
                poisonRejectCount++
                continue
            }
            return el.text
        }
        return null
    }

    companion object {
        private val STATIC_ROLES = setOf("button", "tab", "menu_item", "nav_button", "input_label")
        private val RE_PII = Regex("""(?i)([a-z0-9._%+\-]+@[a-z0-9.\-]+\.[a-z]{2,}|\b\d{4,}\b|@\w+|https?://|€|\$|¥|£)""")
    }
}

data class SolGravityDevice(
    val id: String,
    val name: String,
    val kind: String,
    val online: Boolean = true,
    val link: String = "local",
    val busy: Boolean = false,
    val batteryPct: Int = 100,
    val charging: Boolean = false,
    val lastInputSec: Double = 2.0,
)

data class SolGravityClause(
    val index: Int,
    val clause: String,
    val chosenDeviceId: String,
    val chosenName: String,
    val reasonCode: String,
    val score: Double,
)

data class SolGravityPlan(
    val mode: String, // single | split_relay
    val clauses: List<SolGravityClause>,
)

/** 5-Term <1ms Zero-LLM Intent Gravity Multi-Device Router (Android Kotlin Parity). */
object SolIntentGravityRouter {
    private val RE_SPLIT = Regex("""(?i)\s*(?:\band\s+then\b|\bthen\b|\band\b|;|；|\s+并(?:且)?|\s*然后\s*)\s*""")
    private val RE_DESK = Regex("""(?i)(desktop|downloads|folder|file|terminal|shell|git|code|readme|markdown|report|hacker\s*news|workspace|mac|windows|pc|桌面|下载|文件夹|终端|代码|周报|报告|电脑|整理文件)""")
    private val RE_PHONE = Regex("""(?i)(wechat|sms|text|call|alarm|wake|train|rail|tgv|meituan|spotify|phone|微信|短信|打电话|闹钟|高铁|火车|美团|手机|发给妈妈)""")

    fun plan(task: String, devices: List<SolGravityDevice>, vm: SolTraceJitVm? = null, originDeviceId: String = "this-phone"): SolGravityPlan {
        val online = devices.filter { it.online }
        if (online.isEmpty()) return SolGravityPlan("single", emptyList())
        val rawClauses = RE_SPLIT.split(task.trim()).map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(task.trim()) }

        val out = mutableListOf<SolGravityClause>()
        var prevDev = ""
        for (c in rawClauses) {
            val wantDesk = RE_DESK.containsMatchIn(c)
            val wantPhone = RE_PHONE.containsMatchIn(c)
            val hasAbi = vm?.lookupPipeline(c) != null
            var bestScore = -1e9
            var bestDev = online.first()
            var bestReason = "gravity.reason.attention"
            for (d in online) {
                val isDesk = d.kind in setOf("mac", "windows", "linux")
                var sCap = 0.50
                var sLoc = 0.30
                var sAbi = 0.0
                var reason = "gravity.reason.attention"
                if (wantDesk && !wantPhone) {
                    if (isDesk) { sCap = 0.96; sLoc = 0.90; reason = "gravity.reason.files" } else { sCap = 0.25; sLoc = 0.15 }
                } else if (wantPhone && !wantDesk) {
                    if (!isDesk) { sCap = 0.95; sLoc = 0.85; reason = "gravity.reason.mobile_app" } else { sCap = 0.28; sLoc = 0.15 }
                }
                if (hasAbi && (!isDesk || wantDesk)) {
                    sAbi = 0.95
                    if (reason == "gravity.reason.attention") reason = "gravity.reason.abi"
                }
                if (prevDev.isNotEmpty() && d.id == prevDev && !wantDesk && !wantPhone) sLoc = min(1.0, sLoc + 0.25)
                var att = 0.45 * exp(-d.lastInputSec / 90.0) +
                    (if (d.id == originDeviceId) 0.25 else 0.0) +
                    when (d.link) { "local" -> 0.15; "lan" -> 0.10; else -> 0.0 } -
                    (if (d.busy) 0.30 else 0.0) -
                    (if (d.batteryPct in 1..14 && !d.charging) 0.35 else 0.0)
                att = att.coerceIn(-0.5, 1.0)
                val total = 40.0 * sCap + 22.0 * sLoc + 18.0 * sAbi + 12.0 * att + 4.0
                if (total > bestScore) {
                    bestScore = total
                    bestDev = d
                    bestReason = reason
                }
            }
            if (out.isNotEmpty() && out.last().chosenDeviceId == bestDev.id) {
                val last = out.removeAt(out.lastIndex)
                out += last.copy(clause = "${last.clause} and $c")
            } else {
                out += SolGravityClause(out.size, c, bestDev.id, bestDev.name, bestReason, (bestScore * 10.0).roundToInt() / 10.0)
                prevDev = bestDev.id
            }
        }
        return SolGravityPlan(if (out.size > 1) "split_relay" else "single", out)
    }
}
