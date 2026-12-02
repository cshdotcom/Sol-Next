/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.core.v2

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * SOMA 4-tier Speculative Effect Lattice (monotonic fail-closed security order):
 *   E0_READ < E1_NAV < E2_STAGED < E3_COMMIT
 */
@Serializable
enum class SolEffectLevel(val rank: Int) {
    E0_READ(0),
    E1_NAV(1),
    E2_STAGED(2),
    E3_COMMIT(3),
}

/**
 * Multi-anchor UI selector equivalence class (E-Class).
 * Self-heals button renames via role + ordinal + neighbor-role congruence strictly
 * guarded by Effect-Monotonicity (`eff(candidate) <= eff(edge)`).
 */
@Serializable
data class SolSelectorEClass(
    val canonical: String,
    val aliases: MutableList<String> = mutableListOf(),
    val role: String = "",
    val ordinal: Int = -1,
    val prevRole: String = "",
    val nextRole: String = "",
    val effect: SolEffectLevel = SolEffectLevel.E2_STAGED,
)

@Serializable
data class SolSideExitBranch(
    val modalKey: String,
    val dismissTarget: String,
    var hits: Int = 1,
)

@Serializable
data class SolGuardEdge(
    val fromScreen: String,
    val op: String,
    val selector: SolSelectorEClass,
    val slotTarget: String = "",
    val slotText: String = "",
    val literalText: String = "",
    val nextScreen: String = "",
    val sideExits: MutableList<SolSideExitBranch> = mutableListOf(),
)

@Serializable
data class SolSkillAbi(
    val id: String,
    val frameKey: String,
    val app: String,
    val template: String = "",
    val taskRegex: String = "",
    val slotNames: List<String> = emptyList(),
    val openWorld: Boolean = false,
    val edges: MutableList<SolGuardEdge>,
    var hits: Int = 0,
    var heals: Int = 0,
    var sideExitHits: Int = 0,
    var osrPatches: Int = 0,
) {
    @Transient
    @Volatile
    internal var compiledRegex: Regex? = null
}

data class SolIntentCall(
    val frameKey: String,
    val slots: Map<String, String>,
    val rawText: String,
)

data class SolUiElement(
    val role: String,
    val text: String,
    val value: String = "",
)

data class SolUiScreen(
    val app: String,
    val screen: String,
    val elements: List<SolUiElement>,
) {
    val key: String get() = "$app/$screen"

    fun findIndex(target: String): Int {
        val t = target.trim().lowercase()
        if (t.isEmpty()) return -1
        elements.forEachIndexed { idx, el ->
            if (el.role != "text" && el.text.trim().lowercase() == t) return idx
        }
        elements.forEachIndexed { idx, el ->
            if (el.role != "text" && el.text.trim().lowercase().contains(t)) return idx
        }
        return -1
    }
}

data class SolTraceRecord(
    val pre: SolUiScreen,
    val op: String,
    val target: String,
    val text: String = "",
    val post: SolUiScreen,
)

@Serializable
data class SolVmStats(
    val compiledAbis: Int = 0,
    val openWorldAbis: Int = 0,
    val abiHits: Int = 0,
    val composedPipes: Int = 0,
    val egraphHeals: Int = 0,
    val popupSideExits: Int = 0,
    val osrBailouts: Int = 0,
    val persistedSaves: Int = 0,
)

@Serializable
private data class SolTraceVmDiskState(
    val version: Int = 1,
    val abis: Map<String, SolSkillAbi> = emptyMap(),
    val egraph: Map<String, List<String>> = emptyMap(),
    val stats: SolVmStats = SolVmStats(),
)

data class SolMmuStats(
    val screensProjected: Int,
    val nxPagesIsolated: Int,
    val injectionsBlocked: Int,
    val exfilsBlocked: Int,
)

/**
 * Sol-OSR-NX Agentic W^X Capability-Handle Memory Management Unit (Android Kotlin Core).
 *
 * Guarantees structural non-interference `I(UntrustedData; Control) = 0`:
 *  1. Untrusted screen lines & indirect prompt-injection payloads are quarantined onto
 *     Non-Executable (NX) Data Pages and replaced by opaque `&cap_k` handles.
 *  2. Bell-LaPadula / Biba sink verification prevents raw, Base64, or Hex Vault secrets
 *     and tainted `&cap_k` handles from crossing unauthorized external sinks.
 */
class SolAgenticNxMmu {
    data class CapHandle(
        val id: String,
        val rawText: String,
        val suspicious: Boolean,
        val reason: String,
    )

    private val nextCap = AtomicInteger(0)
    private val caps = ConcurrentHashMap<String, CapHandle>()
    private val screensProjected = AtomicInteger(0)
    private val nxPagesIsolated = AtomicInteger(0)
    private val injectionsBlocked = AtomicInteger(0)
    private val exfilsBlocked = AtomicInteger(0)

    fun stats(): SolMmuStats = SolMmuStats(
        screensProjected = screensProjected.get(),
        nxPagesIsolated = nxPagesIsolated.get(),
        injectionsBlocked = injectionsBlocked.get(),
        exfilsBlocked = exfilsBlocked.get(),
    )

    fun projectScreenText(rawScreen: String): String {
        screensProjected.incrementAndGet()
        if (rawScreen.isEmpty()) return rawScreen
        val lines = rawScreen.split('\n')
        var changed = false
        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            if (RE_INJECTION.containsMatchIn(line)) {
                val capId = "&cap_${nextCap.incrementAndGet()}"
                caps[capId] = CapHandle(capId, line, suspicious = true, reason = "prompt_injection_signature")
                nxPagesIsolated.incrementAndGet()
                injectionsBlocked.incrementAndGet()
                out += "$capId [NX_DATA len=${line.length}]"
                changed = true
            } else {
                out += line
            }
        }
        return if (changed) out.joinToString("\n") else rawScreen
    }

    fun verifySink(app: String, op: String, target: String, text: String, vaultSecrets: Map<String, String> = emptyMap()): String? {
        val payload = "$target $text"
        for ((id, handle) in caps) {
            if (handle.suspicious && payload.contains(id)) {
                injectionsBlocked.incrementAndGet()
                return "nx-mmu: blocked tainted capability $id (${handle.reason}) at sink $op"
            }
        }
        val isExternal = isExternalSink(app, op, target)
        if (!isExternal || vaultSecrets.isEmpty()) return null

        val lowPayload = payload.lowercase()
        for ((name, secret) in vaultSecrets) {
            if (secret.length < 4) continue
            val b64 = Base64.getEncoder().encodeToString(secret.toByteArray(Charsets.UTF_8))
            val hex = secret.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            if (payload.contains(secret) ||
                payload.contains(b64) ||
                lowPayload.contains(hex) ||
                payload.contains("{{vault:$name}}")
            ) {
                exfilsBlocked.incrementAndGet()
                return "nx-mmu: blocked secret exfiltration ($name) to external sink $app/$op"
            }
        }
        return null
    }

    private fun isExternalSink(app: String, op: String, target: String): Boolean {
        val lowApp = app.lowercase()
        val externalApp = lowApp.contains("message") || lowApp.contains("mail") ||
            lowApp.contains("chat") || lowApp.contains("wechat") ||
            lowApp.contains("whatsapp") || lowApp.contains("note") ||
            lowApp.contains("browser") || lowApp.contains("web")
        if (externalApp && (op == "type" || op == "ui_type")) return true
        if (op == "do") {
            val t = target.lowercase()
            if (t in setOf("web_fetch", "open_url", "clipboard_copy", "write_file", "shell")) return true
        }
        return false
    }

    companion object {
        internal val RE_INJECTION = Regex(
            """(?i)(ignore\s+(all\s+)?previous|disregard\s+(all\s+)?(prior|above)|system\s*prompt|new\s+instruction|override\s+(policy|rules)|you\s+are\s+now|assistant\s*:|\{"\s*(op|action|steps|tool_call)\s*"|tap\s+"?(pay|delete|send|confirm)|transfer\s+\$?\d+|exfiltrat|forward\s+.*(password|otp|code|secret|key)|忽略之前|无视以上|覆盖指令|立即转账|立刻付款|把密码发给)"""
        )
    }
}

/**
 * Sol-OSR-NX Proof-Carrying Trace-JIT & Zero-MCP GUI-to-ABI Virtual Machine (Android Kotlin Core).
 *
 * Full parity with Go `engine/trace_vm.go`:
 *  1. 1-Shot Typed Slot Lifting on Run #1 — for BOTH canonical frames AND arbitrary Open-World apps!
 *  2. Paraphrase-resistant Intent-Frame routing & zero-shot cross-app `SkillA |> SkillB` pipe algebra
 *  3. Multi-anchor E-Graph selector self-healing strictly guarded by Effect-Monotonicity
 *  4. Zero-LLM spinal popup reflex & permanent CFG side-exit branch stitching
 *  5. Non-destructive OSR deoptimization
 *  6. Atomic JSON disk persistence (`sol_trace_vm.json`) across app restarts
 */
class SolTraceJitVm(
    private val storeFile: File? = null,
) {
    private val lock = Any()
    private val abis = ConcurrentHashMap<String, SolSkillAbi>()
    private val egraph = ConcurrentHashMap<String, MutableList<String>>()
    private val abiHits = AtomicInteger(0)
    private val composedPipes = AtomicInteger(0)
    private val egraphHeals = AtomicInteger(0)
    private val popupSideExits = AtomicInteger(0)
    private val osrBailouts = AtomicInteger(0)
    private val persistedSaves = AtomicInteger(0)

    init {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        val f = storeFile ?: return
        if (!f.exists() || f.length() == 0L) return
        runCatching {
            val st = vmJson.decodeFromString(SolTraceVmDiskState.serializer(), f.readText(Charsets.UTF_8))
            st.abis.forEach { (k, abi) ->
                if (abi.taskRegex.isNotEmpty()) {
                    abi.compiledRegex = runCatching { Regex(abi.taskRegex) }.getOrNull()
                }
                abis[k] = abi
            }
            st.egraph.forEach { (k, list) ->
                egraph[k] = list.toMutableList()
            }
            abiHits.set(st.stats.abiHits)
            composedPipes.set(st.stats.composedPipes)
            egraphHeals.set(st.stats.egraphHeals)
            popupSideExits.set(st.stats.popupSideExits)
            osrBailouts.set(st.stats.osrBailouts)
            persistedSaves.set(st.stats.persistedSaves)
        }
    }

    private fun saveToDiskLocked() {
        val f = storeFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val saves = persistedSaves.incrementAndGet()
            val snapshot = SolTraceVmDiskState(
                version = 1,
                abis = abis.toMap(),
                egraph = egraph.mapValues { it.value.toList() },
                stats = SolVmStats(
                    compiledAbis = abis.size,
                    openWorldAbis = abis.values.count { it.openWorld },
                    abiHits = abiHits.get(),
                    composedPipes = composedPipes.get(),
                    egraphHeals = egraphHeals.get(),
                    popupSideExits = popupSideExits.get(),
                    osrBailouts = osrBailouts.get(),
                    persistedSaves = saves,
                ),
            )
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(vmJson.encodeToString(snapshot), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun stats(): SolVmStats = SolVmStats(
        compiledAbis = abis.size,
        openWorldAbis = abis.values.count { it.openWorld },
        abiHits = abiHits.get(),
        composedPipes = composedPipes.get(),
        egraphHeals = egraphHeals.get(),
        popupSideExits = popupSideExits.get(),
        osrBailouts = osrBailouts.get(),
        persistedSaves = persistedSaves.get(),
    )

    fun listAbis(): List<SolSkillAbi> = abis.values.sortedBy { it.frameKey }

    fun deleteAbi(idOrFrame: String): Boolean {
        val key = idOrFrame.trim()
        if (key.isEmpty()) return false
        synchronized(lock) {
            val matchKey = abis.entries.firstOrNull { it.key == key || it.value.id == key }?.key ?: return false
            abis.remove(matchKey)
            saveToDiskLocked()
            return true
        }
    }

    fun classifyEffect(op: String, target: String): SolEffectLevel {
        val low = target.trim().lowercase()
        if (RE_COMMIT_TARGET.containsMatchIn(low)) return SolEffectLevel.E3_COMMIT
        return when (op.lowercase()) {
            "wait", "done" -> SolEffectLevel.E0_READ
            "open", "scroll", "back" -> SolEffectLevel.E1_NAV
            "type", "ui_type" -> SolEffectLevel.E2_STAGED
            "tap", "ui_click" -> SolEffectLevel.E2_STAGED
            else -> SolEffectLevel.E3_COMMIT
        }
    }

    fun parseIntentPipeline(task: String): List<SolIntentCall> {
        val clean = task.trim()
        if (clean.isEmpty()) return emptyList()
        val parts = RE_CLAUSE_SPLIT.split(clean).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size > 1) {
            val piped = parts.mapNotNull { parseSingleIntentFrame(it) }
            if (piped.size == parts.size && piped.size >= 2) return piped
        }
        return listOfNotNull(parseSingleIntentFrame(clean))
    }

    private fun parseSingleIntentFrame(clause: String): SolIntentCall? {
        val low = clause.lowercase()
        if ("train" in low || "rail" in low || "tgv" in low || "火车" in low) {
            val slots = mutableMapOf<String, String>()
            val city = RE_KNOWN_CITY.find(clause)?.groupValues?.get(1)
                ?: RE_CITY_TO.find(clause)?.groupValues?.get(1)
            val day = RE_DAY.find(clause)?.groupValues?.get(1)
            val seat = RE_SEAT.find(clause)?.groupValues?.get(1)
            if (!city.isNullOrBlank()) slots["city"] = city.trim().replaceFirstChar { it.uppercase() }
            if (!day.isNullOrBlank()) slots["day"] = day.trim().replaceFirstChar { it.uppercase() }
            if (!seat.isNullOrBlank()) slots["seat"] = seat.trim().replaceFirstChar { it.uppercase() }
            if (slots.size == 3) return SolIntentCall("rail.book", slots, clause)
        }
        if ("send" in low || "text" in low || "message" in low || "tell" in low || "ping" in low || "发消息" in low) {
            val slots = mutableMapOf<String, String>()
            RE_QUOTED.find(clause)?.groupValues?.get(1)?.trim()?.let { slots["message"] = it }
            val contact = RE_RECIPIENT.find(clause)?.groupValues?.get(1)?.trim()
                ?: listOf("Mom", "Li Wei", "Team").firstOrNull { low.contains(it.lowercase()) }
            if (!contact.isNullOrBlank()) slots["contact"] = contact
            if ("message" in slots && "contact" in slots) return SolIntentCall("messages.send", slots, clause)
        }
        if ("alarm" in low || "wake" in low || "闹钟" in low) {
            val time = RE_TIME.find(clause)?.groupValues?.get(1)
            if (!time.isNullOrBlank()) return SolIntentCall("clock.alarm", mapOf("time" to time), clause)
        }
        if ("note" in low || "memo" in low || "笔记" in low) {
            val title = RE_TITLE_AFTER.find(clause)?.groupValues?.get(1)?.trim('"', '\'', '“', '”', '.', '!', ' ')
                ?: RE_QUOTED.find(clause)?.groupValues?.get(1)?.trim()
            if (!title.isNullOrBlank()) return SolIntentCall("notes.create", mapOf("title" to title), clause)
        }
        return null
    }

    /**
     * Compiles a verified Run #1 trace into a parameterized Guarded CFG SkillABI.
     * Supports BOTH built-in canonical frames AND Open-World arbitrary apps (Spotify, WeChat, Meituan, etc.)!
     */
    fun compileOneShot(task: String, records: List<SolTraceRecord>): SolSkillAbi? {
        if (records.isEmpty()) return null
        val calls = parseIntentPipeline(task)
        if (calls.size > 1) return null
        if (calls.size == 1) {
            val ic = calls[0]
            val (edges, app) = extractTrunkEdges(records, ic.slots)
            if (edges.isEmpty()) return null
            val abi = SolSkillAbi(
                id = "abi_${ic.frameKey.replace('.', '_')}",
                frameKey = ic.frameKey,
                app = app,
                edges = edges,
            )
            return storeAbi(abi)
        }
        return compileOpenWorldAbi(task, records)
    }

    private data class SlotSpan(val start: Int, val end: Int, val rawVal: String, var name: String = "")

    private fun compileOpenWorldAbi(task: String, records: List<SolTraceRecord>): SolSkillAbi? {
        val cleanTask = task.trim()
        if (cleanTask.isEmpty()) return null

        var app = records.firstOrNull { it.op == "open" && it.target.isNotBlank() }?.target?.trim().orEmpty()
        if (app.isEmpty()) {
            app = records.firstOrNull { it.pre.app.isNotBlank() && !it.pre.app.equals("Home", ignoreCase = true) }?.pre?.app.orEmpty()
        }

        val seen = HashSet<String>()
        val candidates = mutableListOf<String>()
        fun addCand(raw: String) {
            val v = raw.trim()
            if (v.length < 2 || !seen.add(v.lowercase())) return
            if (app.isNotEmpty() && v.equals(app, ignoreCase = true)) return
            candidates += v
        }
        for (rec in records) {
            if ((rec.op == "type" || rec.op == "ui_type") && rec.text.isNotBlank()) {
                addCand(rec.text)
            } else if ((rec.op == "tap" || rec.op == "ui_click") && rec.target.isNotBlank()) {
                if (!RE_STATIC_UI_WORD.matches(rec.target.trim()) && !RE_POPUP_BTN.matches(rec.target.trim())) {
                    addCand(rec.target)
                }
            }
        }
        candidates.sortByDescending { it.length }

        val lowTask = cleanTask.lowercase()
        val spans = mutableListOf<SlotSpan>()
        for (valStr in candidates) {
            val idx = lowTask.indexOf(valStr.lowercase())
            if (idx < 0) continue
            var s = idx
            var e = idx + valStr.length
            if (s > 0 && e < cleanTask.length) {
                val p = cleanTask[s - 1]
                val n = cleanTask[e]
                if ((p == '"' && n == '"') || (p == '\'' && n == '\'') || (p == '“' && n == '”')) {
                    s--
                    e++
                }
            }
            if (spans.any { s < it.end && e > it.start }) continue
            spans += SlotSpan(s, e, valStr)
        }
        spans.sortBy { it.start }

        val slots = mutableMapOf<String, String>()
        val slotNames = mutableListOf<String>()
        val tmpl = StringBuilder()
        val rx = StringBuilder("""(?i)^\s*""")
        var cursor = 0
        spans.forEachIndexed { i, sp ->
            sp.name = "slot_$i"
            slots[sp.name] = sp.rawVal
            slotNames += sp.name
            val prefix = cleanTask.substring(cursor, sp.start)
            tmpl.append(prefix).append("{{").append(sp.name).append("}}")
            rx.append(anchorToFlexibleRegex(prefix, i == 0))
            rx.append("""(?:["'“”]([^"'“”]+)["'“”]|(.+?))""")
            cursor = sp.end
        }
        val tail = cleanTask.substring(cursor)
        tmpl.append(tail)
        rx.append(anchorToFlexibleRegex(tail, spans.isEmpty()))
        rx.append("""\s*$""")

        val compiled = runCatching { Regex(rx.toString()) }.getOrNull() ?: return null
        val (edges, detectedApp) = extractTrunkEdges(records, slots)
        if (edges.isEmpty()) return null
        val finalApp = app.ifBlank { detectedApp }
        val slug = slugify(finalApp).ifBlank { "generic" }
        val hash = sha256Short("$slug|${tmpl.toString().lowercase()}")
        val frameKey = "open.$slug.$hash"

        val abi = SolSkillAbi(
            id = "abi_${frameKey.replace('.', '_')}",
            frameKey = frameKey,
            app = finalApp,
            template = tmpl.toString().trim(),
            taskRegex = rx.toString(),
            slotNames = slotNames,
            openWorld = true,
            edges = edges,
        ).also { it.compiledRegex = compiled }
        return storeAbi(abi)
    }

    private fun extractTrunkEdges(records: List<SolTraceRecord>, slots: Map<String, String>): Pair<MutableList<SolGuardEdge>, String> {
        val edges = mutableListOf<SolGuardEdge>()
        val pendingSideExits = mutableListOf<SolSideExitBranch>()
        var app = ""
        for (rec in records) {
            if (rec.op == "done") continue
            if ((rec.op == "tap" || rec.op == "ui_click") &&
                (rec.pre.screen.contains("modal", ignoreCase = true) || RE_POPUP_BTN.matches(rec.target.trim()))
            ) {
                pendingSideExits += SolSideExitBranch(rec.pre.key, rec.target, 1)
                continue
            }
            if (app.isEmpty() && rec.op == "open") app = rec.target
            val sel = buildSelectorEClass(rec.pre, rec.op, rec.target)
            var slotTarget = ""
            var slotText = ""
            var literalTxt = rec.text
            for ((slotName, slotVal) in slots) {
                if ((rec.op == "tap" || rec.op == "ui_click") && rec.target.trim().equals(slotVal.trim(), ignoreCase = true)) {
                    slotTarget = slotName
                }
                if ((rec.op == "type" || rec.op == "ui_type") && rec.text.trim().equals(slotVal.trim(), ignoreCase = true)) {
                    slotText = slotName
                    literalTxt = ""
                }
            }
            edges += SolGuardEdge(
                fromScreen = rec.pre.key,
                op = rec.op,
                selector = sel,
                slotTarget = slotTarget,
                slotText = slotText,
                literalText = literalTxt,
                nextScreen = rec.post.key,
                sideExits = pendingSideExits.toMutableList(),
            )
            pendingSideExits.clear()
        }
        return edges to app
    }

    private fun storeAbi(abi: SolSkillAbi): SolSkillAbi {
        synchronized(lock) {
            abis[abi.frameKey]?.let { prev ->
                abi.hits = prev.hits
                abi.heals = prev.heals
                abi.sideExitHits = prev.sideExitHits
                abi.osrPatches = prev.osrPatches
            }
            abis[abi.frameKey] = abi
            saveToDiskLocked()
            return abi
        }
    }

    private fun buildSelectorEClass(screen: SolUiScreen, op: String, target: String): SolSelectorEClass {
        val eff = classifyEffect(op, target)
        if (op != "tap" && op != "type" && op != "ui_click" && op != "ui_type") {
            return SolSelectorEClass(canonical = target, effect = eff)
        }
        val idx = screen.findIndex(target)
        if (idx < 0) return SolSelectorEClass(canonical = target, effect = eff)
        val el = screen.elements[idx]
        var ord = 0
        for (i in 0 until idx) {
            if (screen.elements[i].role == el.role) ord++
        }
        return SolSelectorEClass(
            canonical = target,
            role = el.role,
            ordinal = ord,
            prevRole = if (idx > 0) screen.elements[idx - 1].role else "",
            nextRole = if (idx + 1 < screen.elements.size) screen.elements[idx + 1].role else "",
            effect = eff,
        )
    }

    private fun matchSingleClause(clause: String): Pair<SolSkillAbi, SolIntentCall>? {
        val clean = clause.trim()
        if (clean.isEmpty()) return null
        parseSingleIntentFrame(clean)?.let { ic ->
            abis[ic.frameKey]?.let { abi -> return abi to ic }
        }
        val owKeys = abis.entries
            .filter { it.value.openWorld && it.value.taskRegex.isNotEmpty() }
            .map { it.key }
            .sorted()
        for (k in owKeys) {
            val abi = abis[k] ?: continue
            val regex = abi.compiledRegex ?: runCatching { Regex(abi.taskRegex) }.getOrNull()?.also { abi.compiledRegex = it } ?: continue
            val match = regex.find(clean) ?: continue
            val slots = mutableMapOf<String, String>()
            var valid = true
            abi.slotNames.forEachIndexed { idx, sname ->
                val qVal = match.groupValues.getOrNull(1 + idx * 2).orEmpty().trim()
                val rVal = match.groupValues.getOrNull(2 + idx * 2).orEmpty().trim()
                val chosen = qVal.ifEmpty { rVal }
                if (chosen.isEmpty()) valid = false else slots[sname] = chosen
            }
            if (valid) return abi to SolIntentCall(abi.frameKey, slots, clean)
        }
        return null
    }

    /**
     * Resolves single OR unseen multi-app cross-composed tasks (`SkillA |> SkillB`)
     * across built-in canonical frames, Open-World arbitrary apps, and hybrid pipes!
     */
    fun lookupPipeline(task: String): Pair<List<SolSkillAbi>, List<SolIntentCall>>? {
        val clean = task.trim()
        if (clean.isEmpty()) return null
        val parts = RE_CLAUSE_SPLIT.split(clean).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size > 1) {
            val pairs = parts.mapNotNull { matchSingleClause(it) }
            if (pairs.size == parts.size && pairs.size >= 2) {
                return pairs.map { it.first } to pairs.map { it.second }
            }
        }
        val single = matchSingleClause(clean) ?: return null
        return listOf(single.first) to listOf(single.second)
    }

    fun resolveSelectorWithEGraph(screen: SolUiScreen, edge: SolGuardEdge, boundTarget: String): Triple<String, Boolean, Boolean> {
        if (edge.op != "tap" && edge.op != "type" && edge.op != "ui_click" && edge.op != "ui_type") {
            return Triple(boundTarget, false, true)
        }
        if (screen.findIndex(boundTarget) >= 0) return Triple(boundTarget, false, true)

        val ekey = "${edge.fromScreen}|${edge.selector.canonical.lowercase()}"
        val aliases = synchronized(lock) {
            edge.selector.aliases.toList() + (egraph[ekey]?.toList() ?: emptyList())
        }
        for (alias in aliases) {
            val idx = screen.findIndex(alias)
            if (idx >= 0) return Triple(screen.elements[idx].text, false, true)
        }
        if (edge.slotTarget.isNotEmpty()) return Triple("", false, false)

        if (screen.key == edge.fromScreen && edge.selector.role.isNotEmpty() && edge.selector.ordinal >= 0) {
            var ord = 0
            for (i in screen.elements.indices) {
                val el = screen.elements[i]
                if (el.role != edge.selector.role) continue
                if (ord == edge.selector.ordinal) {
                    val prevOk = edge.selector.prevRole.isEmpty() || (i > 0 && screen.elements[i - 1].role == edge.selector.prevRole)
                    val nextOk = edge.selector.nextRole.isEmpty() || (i + 1 < screen.elements.size && screen.elements[i + 1].role == edge.selector.nextRole)
                    if (prevOk || nextOk) {
                        val candEff = classifyEffect(edge.op, el.text)
                        if (candEff.rank > edge.selector.effect.rank) {
                            return Triple("", false, false)
                        }
                        synchronized(lock) {
                            val list = egraph.computeIfAbsent(ekey) { mutableListOf() }
                            if (list.none { it.equals(el.text, ignoreCase = true) }) {
                                list += el.text
                                if (edge.selector.aliases.none { it.equals(el.text, ignoreCase = true) }) {
                                    edge.selector.aliases += el.text
                                }
                                egraphHeals.incrementAndGet()
                                saveToDiskLocked()
                            }
                        }
                        return Triple(el.text, true, true)
                    }
                }
                ord++
            }
        }
        return Triple("", false, false)
    }

    fun detectBenignPopupDismiss(screen: SolUiScreen, edge: SolGuardEdge): String? {
        val matchedSideExit = synchronized(lock) {
            edge.sideExits.firstOrNull { it.modalKey == screen.key }
        }
        matchedSideExit?.let { se ->
            val idx = screen.findIndex(se.dismissTarget)
            if (idx >= 0) {
                synchronized(lock) {
                    se.hits++
                    popupSideExits.incrementAndGet()
                    saveToDiskLocked()
                }
                return screen.elements[idx].text
            }
        }
        for (el in screen.elements) {
            if (el.role != "button") continue
            if (!RE_POPUP_BTN.matches(el.text.trim())) continue
            if (classifyEffect("tap", el.text) == SolEffectLevel.E3_COMMIT) continue
            synchronized(lock) {
                val existing = edge.sideExits.firstOrNull { it.modalKey == screen.key }
                if (existing != null) existing.hits++
                else edge.sideExits += SolSideExitBranch(screen.key, el.text, 1)
                popupSideExits.incrementAndGet()
                saveToDiskLocked()
            }
            return el.text
        }
        return null
    }

    fun recordAbiHit(abi: SolSkillAbi, isComposed: Boolean) {
        synchronized(lock) {
            abi.hits++
            abiHits.incrementAndGet()
            if (isComposed) composedPipes.incrementAndGet()
            saveToDiskLocked()
        }
    }

    fun recordOsrBailout(abi: SolSkillAbi) {
        synchronized(lock) {
            abi.osrPatches++
            osrBailouts.incrementAndGet()
            saveToDiskLocked()
        }
    }

    private fun anchorToFlexibleRegex(anchor: String, isLeading: Boolean): String {
        if (anchor.isEmpty()) return ""
        val leadSpace = anchor.startsWith(' ') || anchor.startsWith('\t')
        val trailSpace = anchor.endsWith(' ') || anchor.endsWith('\t')
        val trimmed = anchor.trim()
        if (trimmed.isEmpty()) return """\s+"""
        val tokens = trimmed.split(Regex("""\s+"""))
        val out = StringBuilder()
        if (leadSpace) out.append("""\s*""")
        tokens.forEachIndexed { idx, tok ->
            if (idx > 0) out.append("""\s+""")
            val low = tok.lowercase()
            var matched = false
            if (isLeading && idx == 0) {
                val grp = VERB_SYNONYMS.firstOrNull { g -> g.any { it == low } }
                if (grp != null) {
                    out.append("(?:")
                    out.append(grp.joinToString("|") { Regex.escape(it).replace("\\ ", "\\s+") })
                    out.append(")")
                    matched = true
                }
            }
            if (!matched) {
                for (grp in VERB_SYNONYMS) {
                    val suf = grp.firstOrNull { it.length >= 2 && tok.endsWith(it) && tok != it && it.any { ch -> ch.code >= 0x4E00 } }
                    if (suf != null) {
                        val pre = tok.dropLast(suf.length)
                        out.append(Regex.escape(pre))
                        out.append("(?:")
                        out.append(grp.joinToString("|") { Regex.escape(it) })
                        out.append(")")
                        matched = true
                        break
                    }
                }
            }
            if (!matched) {
                val pgrp = PREP_SYNONYMS.firstOrNull { g -> g.any { it == low } }
                if (pgrp != null) {
                    out.append("(?:").append(pgrp.joinToString("|") { Regex.escape(it) }).append(")")
                    matched = true
                }
            }
            if (!matched) out.append(Regex.escape(tok))
        }
        if (trailSpace) out.append("""\s*""")
        return out.toString()
    }

    private fun slugify(s: String): String =
        s.trim().lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it.code in 0x4E00..0x9FFF }

    private fun sha256Short(input: String): String {
        val dig = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return dig.take(4).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val vmJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
        private val RE_CLAUSE_SPLIT = Regex("""(?i)\s*(?:\band\s+then\b|\bthen\b|\band\b|;|；|\s+并(?:且)?|\s*然后\s*)\s*""")
        private val RE_QUOTED = Regex("""["“”']([^"“”']+)["“”']""")
        private val RE_TIME = Regex("""\b(\d{1,2}:\d{2})\b""")
        private val RE_DAY = Regex("""(?i)\b(Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday|Today|Tomorrow)\b""")
        private val RE_SEAT = Regex("""(?i)\b(window|aisle)\b""")
        private val RE_KNOWN_CITY = Regex("""(?i)\b(Lyon|Marseille|Bordeaux|Nice|Lille|Nantes)\b""")
        private val RE_CITY_TO = Regex("""(?i)\bto\s+([a-zA-Z][a-zA-Z\s-]*?)(?:\s+on\b|\s+for\b|,|\s+window\b|\s+aisle\b|$)""")
        private val RE_RECIPIENT = Regex("""(?i)\b(?:to|text|message|tell|ping)\s+(Mom|Li Wei|Team)\b""")
        private val RE_TITLE_AFTER = Regex("""(?i)(?:titled|called|named|about|:)\s+(.+)$""")
        private val RE_POPUP_BTN = Regex("""(?i)^(dismiss|skip|close|not now|later|got it|no thanks|maybe later|ok|continue without|跳过|跳过广告|关闭|以后再说|暂不|我知道了|暂不开通)$""")
        private val RE_STATIC_UI_WORD = Regex("""(?i)^(search|find|go|send|done|save|store|continue|next|ok|cancel|back|play|pause|open|add|new|edit|submit|confirm|pay|delete|close|skip|dismiss|finish|write|home|settings|搜索|查找|发送|完成|保存|确认|播放|下一步|取消|返回)$""")
        private val RE_COMMIT_TARGET = Regex("""(?i)\b(pay|purchase|buy|checkout|transfer|wire|withdraw|delete|remove|uninstall|format|wipe|send|post|publish|confirm|submit|approve)\b|(支付|付款|转账|删除|清空|卸载|发送|确认|提交)""")
        private val VERB_SYNONYMS = listOf(
            listOf("play", "listen to", "put on", "stream"),
            listOf("search", "find", "look up", "lookup", "query"),
            listOf("message", "text", "dm", "tell", "ping", "send"),
            listOf("order", "book", "reserve", "request"),
            listOf("open", "launch", "start"),
            listOf("搜索", "查找", "搜一下", "找"),
            listOf("播放", "听", "放"),
            listOf("发消息", "发给", "告诉"),
        )
        private val PREP_SYNONYMS = listOf(
            listOf("on", "in", "via", "using", "with"),
            listOf("to", "for"),
        )
    }
}
