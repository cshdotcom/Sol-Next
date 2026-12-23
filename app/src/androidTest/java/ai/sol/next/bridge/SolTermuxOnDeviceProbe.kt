/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.kernel.SolNativeKernel
import android.os.Bundle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * Real Android 10–17 (`targetSdk = 36`, `untrusted_app`) on-device acceptance probe for
 * Sol Next's embedded Termux workstation + Rust POSIX PTY + Codex CLI toolchain.
 */
object SolTermuxOnDeviceProbe {
    suspend fun run(app: SolNextApp): Bundle {
        check(app.packageName in setOf("ai.sol.next.coretest", "ai.sol.next.codextest"))
        val out = Bundle()
        val env = app.termuxEnv
        val caps = env.ensureBootstrapped(force = true)

        out.putBoolean("bootstrapped", caps.bootstrapped)
        out.putBoolean("hasBash", caps.hasBash)
        out.putBoolean("hasBusybox", caps.hasBusybox)
        out.putBoolean("hasPython3", caps.hasPython3)
        out.putBoolean("hasBunNode", caps.hasBunNode)
        out.putBoolean("hasGit", caps.hasGit)
        out.putBoolean("hasRipgrep", caps.hasRipgrep)
        out.putBoolean("hasFd", caps.hasFd)
        out.putBoolean("hasJq", caps.hasJq)
        out.putBoolean("hasCurl", caps.hasCurl)
        out.putBoolean("hasSqlite3", caps.hasSqlite3)
        out.putBoolean("hasCodex", caps.hasCodex)
        out.putBoolean("hasPty", caps.hasPty)
        out.putBoolean("hasCaBundle", caps.hasCaBundle)
        out.putString("tools", caps.availableTools.joinToString(","))

        check(caps.hasBash) { "bash missing in ${caps.nativeLibDir}" }
        check(caps.hasBusybox) { "busybox missing" }
        check(caps.hasPython3) { "python3 missing or stdlib not unpacked" }
        check(caps.hasBunNode) { "bun missing" }
        check(caps.hasGit) { "git missing" }
        check(caps.hasRipgrep && caps.hasFd && caps.hasJq && caps.hasCurl && caps.hasSqlite3) {
            "core CLI tools missing: ${caps.availableTools}"
        }
        check(caps.hasCaBundle) { "AndroidCAStore cert.pem missing" }

        val scratch = File(app.workbenchRuntime.workspaceRoot, "tmp/termux_probe_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // 1. GNU Bash + BusyBox pipes + awk + sed + jq + rg + fd
            val bashRes = env.execCommand(
                """echo '{"a":21}' | jq '.a * 2' && printf 'hello world\n' | awk '{print toupper($1)}' && echo "needle_42" > note.txt && rg -n needle_42 note.txt && fd note.txt""",
                cwd = scratch,
            )
            check(bashRes.ok && "42" in bashRes.stdout && "HELLO" in bashRes.stdout && "needle_42" in bashRes.stdout) {
                "bash/busybox/jq/rg/fd failed: code=${bashRes.exitCode} out=${bashRes.stdout} err=${bashRes.stderr}"
            }
            out.putBoolean("bashPipelineOk", true)

            // 2. Python 3.12 + SSL + SQLite3 + zlib + bz2 + lzma + ctypes + pip
            val pyRes = env.execCommand(
                """python3 -c "import sys, ssl, sqlite3, zlib, bz2, lzma, hashlib, ctypes, json, pip; print('PY_OK', sys.version.split()[0], sqlite3.sqlite_version, pip.__version__)" && pip --version""",
                cwd = scratch,
            )
            check(pyRes.ok && "PY_OK 3.12" in pyRes.stdout && "pip" in pyRes.stdout) {
                "python3/pip failed: code=${pyRes.exitCode} out=${pyRes.stdout} err=${pyRes.stderr}"
            }
            out.putString("pythonSummary", pyRes.stdout.lines().firstOrNull { "PY_OK" in it }.orEmpty())

            // 3. Bun + Node + npm + TypeScript + built-in bun:sqlite
            val bunRes = env.execCommand(
                """bun --version && node -v && npm --version && bun -e 'import { Database } from "bun:sqlite"; const db = new Database(":memory:"); const x: number = 42; console.log("BUN_OK", x, db.query("select 6*7 as v").get());'""",
                cwd = scratch,
            )
            check(bunRes.ok && "BUN_OK 42" in bunRes.stdout) {
                "bun/node/npm failed: code=${bunRes.exitCode} out=${bunRes.stdout} err=${bunRes.stderr}"
            }
            out.putString("bunSummary", bunRes.stdout.lines().firstOrNull { "BUN_OK" in it }.orEmpty())

            // 4. Git real repository workflow (init, add, commit, log, diff)
            val gitRes = env.execCommand(
                """mkdir repo && cd repo && git init && echo "sol_next" > README.md && git add README.md && git commit -m "init" && git log --oneline -n 1""",
                cwd = scratch,
            )
            check(gitRes.ok && "init" in gitRes.stdout) {
                "git workflow failed: code=${gitRes.exitCode} out=${gitRes.stdout} err=${gitRes.stderr}"
            }
            out.putBoolean("gitWorkflowOk", true)

            // 5. SQLite3 CLI + pkg doctor + curl version + sol-run shebang script (targetSdk=36 W^X)
            val cliRes = env.execCommand(
                """sqlite3 :memory: "SELECT 6*7;" && curl --version | head -n 1 && pkg doctor""",
                cwd = scratch,
            )
            check(cliRes.ok && "42" in cliRes.stdout && "curl" in cliRes.stdout && "Sol Next Embedded Termux" in cliRes.stdout) {
                "sqlite3/curl/pkg failed: code=${cliRes.exitCode} out=${cliRes.stdout} err=${cliRes.stderr}"
            }
            out.putBoolean("sqliteCurlPkgOk", true)

            val shebangRes = env.execCommand(
                """printf '#!/usr/bin/env python3\nimport sys\nprint("SHEBANG_OK", sys.argv[1])\n' > mytool && sol-run ./mytool ARG_99""",
                cwd = scratch,
            )
            check(shebangRes.ok && "SHEBANG_OK ARG_99" in shebangRes.stdout) {
                "sol-run shebang failed: code=${shebangRes.exitCode} out=${shebangRes.stdout} err=${shebangRes.stderr}"
            }
            out.putBoolean("solRunShebangOk", true)

            // 5b. Android-DNS HTTPS/HTTP proxy active check + metadata SSRF rejection check
            val proxyCheck = env.execCommand(
                """python3 -c "import os, urllib.request, urllib.error
proxy = os.environ.get('HTTP_PROXY', '')
assert proxy.startswith('http://'), f'missing proxy: {proxy}'
opener = urllib.request.build_opener(urllib.request.ProxyHandler({'http': proxy}))
try:
    opener.open('http://169.254.169.254/latest/meta-data/', timeout=5)
    raise SystemExit('SSRF_NOT_BLOCKED')
except urllib.error.HTTPError as e:
    assert e.code == 403, f'expected 403, got {e.code}'
    print('PROXY_SSRF_403_OK')
" """,
                cwd = scratch,
            )
            check(proxyCheck.ok && "PROXY_SSRF_403_OK" in proxyCheck.stdout) {
                "proxy SSRF check failed: code=${proxyCheck.exitCode} out=${proxyCheck.stdout} err=${proxyCheck.stderr}"
            }
            out.putBoolean("netProxySsrfGuardOk", true)

            // Best-effort live HTTPS via Android DNS + AndroidCAStore cert.pem (recorded, does not fail offline emulators)
            val liveHttps = env.execCommand(
                """curl -fsSI --max-time 8 https://example.com | head -n 1""",
                cwd = scratch,
                timeoutMs = 15_000L,
            )
            out.putBoolean("liveHttpsOk", liveHttps.ok && "HTTP/" in liveHttps.stdout)
            out.putString("liveHttpsHeader", liveHttps.stdout.trim().take(120))

            if (caps.hasCodex) {
                val codexRes = env.execCommand("codex --version", cwd = scratch)
                check(codexRes.ok && "codex" in codexRes.stdout.lowercase()) {
                    "codex --version failed: code=${codexRes.exitCode} out=${codexRes.stdout} err=${codexRes.stderr}"
                }
                out.putString("codexCliVersion", codexRes.stdout.trim())
            }

            // 6. Real Rust POSIX PTY spawn + resize + bidirectional I/O inside untrusted_app (targetSdk=36)
            val shell = env.resolvePreferredShell()
            val envMap = env.buildProcessEnvironment(includeNetProxy = false)
            val spec = buildJsonObject {
                put("exec_path", shell.absolutePath)
                put("argv", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(shell.absolutePath))
                    add(kotlinx.serialization.json.JsonPrimitive("-c"))
                    add(kotlinx.serialization.json.JsonPrimitive("read line; echo PTY_ECHO_${'$'}{line}_OK"))
                })
                put("envp", buildJsonArray {
                    envMap.forEach { (k, v) -> add(kotlinx.serialization.json.JsonPrimitive("$k=$v")) }
                })
                put("cwd", scratch.absolutePath)
                put("rows", 28)
                put("cols", 80)
            }.toString()
            val spawnRaw = checkNotNull(SolNativeKernel.ptySpawnJson(spec)) { "nativePtySpawn returned null" }
            val spawnObj = Json.parseToJsonElement(spawnRaw).jsonObject
            check(spawnObj["ok"]?.jsonPrimitive?.booleanOrNull == true) { "nativePtySpawn failed: $spawnRaw" }
            val fd = spawnObj["master_fd"]!!.jsonPrimitive.intOrNull!!
            val pid = spawnObj["pid"]!!.jsonPrimitive.intOrNull!!
            try {
                check(SolNativeKernel.ptyResize(fd, pid, 36, 100)) { "nativePtyResize failed" }
                check(SolNativeKernel.ptyWrite(fd, "TERMUX_ALIVE\n".toByteArray()) > 0) { "nativePtyWrite failed" }
                val sb = StringBuilder()
                for (i in 0 until 25) {
                    val bytes = SolNativeKernel.ptyRead(fd, 4096, 150) ?: break
                    if (bytes.isNotEmpty()) {
                        sb.append(String(bytes, Charsets.UTF_8))
                        if ("PTY_ECHO_TERMUX_ALIVE_OK" in sb) break
                    }
                }
                check("PTY_ECHO_TERMUX_ALIVE_OK" in sb) { "PTY output mismatch: $sb" }
                val exitCode = SolNativeKernel.ptyWaitPid(pid, noHang = false)
                check(exitCode == 0) { "PTY child exit=$exitCode" }
                out.putBoolean("nativePtyOk", true)
            } finally {
                SolNativeKernel.ptyClose(fd)
            }

            // 7. Black Tech #1: Real ARM64 JNI Rust hyper_exec.rs latency & correctness benchmark
            check(SolNativeKernel.isNativeLoaded()) { "libsol_kernel.so failed to load on device" }
            val w = 64
            val h = 128
            val baseLuma = ByteArray(w * h) { 200.toByte() }
            val modalLuma = ByteArray(w * h) { 85.toByte() }
            for (y in 40 until 88) {
                for (x in 16 until 48) {
                    modalLuma[y * w + x] = 248.toByte()
                }
            }
            val tTile0 = System.nanoTime()
            val tileRaw = checkNotNull(SolNativeKernel.hyperTileDeltaJson(baseLuma, modalLuma, w, h)) {
                "nativeHyperTileDelta returned null"
            }
            val tileUs = (System.nanoTime() - tTile0) / 1_000L
            check("POPUP_MODAL" in tileRaw) { "Expected POPUP_MODAL from native Rust, got: $tileRaw" }
            out.putBoolean("rustHyperTileOk", true)
            out.putLong("rustHyperTileUs", tileUs)

            val tRank0 = System.nanoTime()
            val rankRep = ai.sol.next.os.SolHyperExecBridge.rankUiTargets(
                query = "立即询价",
                nearText = "搬运机器人厂家",
                candidates = listOf(
                    ai.sol.next.os.SolHyperExecBridge.UiCandidate(1, "搬运机器人厂家", "", "TextView", 40, 400, 500, 470, false),
                    ai.sol.next.os.SolHyperExecBridge.UiCandidate(2, "立即询价", "广告推广", "Button", 700, 180, 998, 250, true),
                    ai.sol.next.os.SolHyperExecBridge.UiCandidate(3, "立即询价", "", "Button", 700, 405, 998, 468, true),
                ),
            )
            val rankUs = (System.nanoTime() - tRank0) / 1_000L
            check(rankRep.bestId == 3 && rankRep.deterministic) { "Rust UI ranker mismatch: $rankRep" }
            out.putBoolean("rustHyperRankOk", true)
            out.putLong("rustHyperRankUs", rankUs)

            val tCausal0 = System.nanoTime()
            val causalRep = ai.sol.next.os.SolHyperExecBridge.verifyActionCausality(
                action = "tap",
                tileDelta = ai.sol.next.os.SolHyperExecBridge.TileDeltaReport(classification = "POPUP_MODAL", outerDimRatio = 0.85f),
                preTreeHash = 10L,
                postTreeHash = 11L,
            )
            val causalUs = (System.nanoTime() - tCausal0) / 1_000L
            check(causalRep.verdict == "POPUP_INTERCEPTED") { "Rust causal verifier mismatch: $causalRep" }
            out.putBoolean("rustHyperCausalOk", true)
            out.putLong("rustHyperCausalUs", causalUs)

            // 8. Black Tech #3: On-Device JIT Skill Engine live execution (Python 3.12 + Bun-TS)
            val jit = app.workbenchRuntime.skillJit
            val builtInIds = jit.ensureBuiltInSkills().map { it.id }.toSet()
            check(builtInIds.containsAll(setOf("sdcard-radar", "data-forge", "doc-digest", "local-web-studio"))) {
                "Built-in JIT skills missing: $builtInIds"
            }
            val csvFile = File(scratch, "quotes.csv").apply {
                writeText("vendor,price\n机器人A,12800\n机器人B,11500\n", Charsets.UTF_8)
            }
            val (dfOk, dfOut) = jit.runSkill("data-forge", listOf(csvFile.absolutePath), timeoutSec = 25)
            check(dfOk && "\"rows\": 2" in dfOut && "机器人B" in dfOut) { "data-forge failed: $dfOut" }

            val htmlFile = File(scratch, "page.html").apply {
                writeText("<html><body><h1>Sol Next</h1><p>搬运机器人报价汇总</p></body></html>", Charsets.UTF_8)
            }
            val (ddOk, ddOut) = jit.runSkill("doc-digest", listOf(htmlFile.absolutePath), timeoutSec = 25)
            check(ddOk && "搬运机器人报价汇总" in ddOut) { "doc-digest failed: $ddOut" }

            val (compOk, compMsg) = jit.compileSkill(
                rawId = "probe_bun_ts",
                runtime = "bun",
                description = "On-device Bun TS JIT probe",
                code = """const target: string = process.argv[2] ?? "none"; console.log("JIT_BUN_OK:" + target);""",
            )
            check(compOk) { "compileSkill failed: $compMsg" }
            try {
                val (runOk, runOut) = jit.runSkill("probe_bun_ts", listOf("SM-W9026"), timeoutSec = 25)
                check(runOk && "JIT_BUN_OK:SM-W9026" in runOut) { "JIT bun run failed: $runOut" }
            } finally {
                jit.deleteSkill("probe_bun_ts")
            }
            out.putBoolean("jitSkillEngineOk", true)

            // 9. Black Tech #4: Live Hyper System Bus hardware telemetry
            val hyperSnap = ai.sol.next.os.SolHyperSystemBus.capture(app)
            check(hyperSnap.termuxToolsCount >= 10 && hyperSnap.jitSkillsCount >= 4) {
                "HyperSystemBus snapshot incomplete: $hyperSnap"
            }
            out.putString("hyperThermalMode", "${hyperSnap.thermal.mode}/${hyperSnap.thermal.thermalLabel}/${hyperSnap.thermal.batteryPct}%")
            out.putInt("hyperTermuxTools", hyperSnap.termuxToolsCount)
            out.putInt("hyperJitSkills", hyperSnap.jitSkillsCount)
            out.putBoolean("hyperSystemBusOk", true)
        } finally {
            scratch.deleteRecursively()
        }
        return out
    }
}
