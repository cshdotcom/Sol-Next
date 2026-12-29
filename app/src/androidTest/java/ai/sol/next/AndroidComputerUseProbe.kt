// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bridge.AndroidComputerUsePlugin
import ai.sol.next.bridge.LoopbackHttp
import ai.sol.next.bridge.OfficialCodex
import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray

/** Two isolated component checks. Neither grants control of an Android display. */
internal fun verifyAndroidComputerUse(app: SolNextApp, assets: AssetManager, result: Bundle) {
    runPluginCheck(app, assets, result, jpeg = null)
    // Separately exercise the CLI's image serialization with a synthetic JPEG.
    val bitmap = Bitmap.createBitmap(192, 256, Bitmap.Config.ARGB_8888)
    val jpg = try {
        bitmap.eraseColor(0xff4488bb.toInt())
        ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 76, it)) }.toByteArray()
    } finally {
        bitmap.recycle()
    }
    runPluginCheck(app, assets, result, jpeg = jpg)
}

private fun runPluginCheck(app: SolNextApp, assets: AssetManager, result: Bundle, jpeg: ByteArray?) {
    check(app.auth.account.value == null && app.computerUseShare.state.value == null)
    val probeRoute = OfficialCodex.subscription()
    val label = if (jpeg == null) "computerUse" else "imageTransport"
    val root = Files.createTempDirectory(app.cacheDir.toPath(), "android-cua-").toFile()
    val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val secret = UUID.randomUUID().toString()
    val checked = AtomicInteger()
    val attempted = AtomicInteger()
    val called = AtomicInteger()
    val denied = AtomicInteger()
    val worker = thread(isDaemon = true) {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            socket.use { s ->
                s.soTimeout = 5000
                runCatching {
                    val req = LoopbackHttp.lease().use { lease ->
                        LoopbackHttp.read(s.getInputStream().buffered(), lease) {
                            it["authorization"] == "Bearer $secret"
                        }
                    } ?: return@use
                    check(req.path in setOf(AndroidComputerUsePlugin.PATH, ai.sol.next.bridge.AndroidCuaPlugin.PATH))
                    val reply = if (req.path == ai.sol.next.bridge.AndroidCuaPlugin.PATH)
                        ai.sol.next.bridge.AndroidCuaPlugin.rpc(Json.parseToJsonElement(req.body.decodeToString()).jsonObject,
                            images = true, authorized = { false }, execute = null)
                    else if (req.method == "POST") AndroidComputerUsePlugin.rpc(
                        Json.parseToJsonElement(req.body.decodeToString()).jsonObject,
                        images = true,
                        authorized = { id ->
                            checked.incrementAndGet()
                            jpeg != null || app.computerUseShare.allowsThread("probe", id, probeRoute, primary = true)
                        },
                        execute = { id, args ->
                            attempted.incrementAndGet()
                            if (jpeg == null) {
                                runBlocking { app.computerUseShare.call("probe", id, args, true, probeRoute, primary = true) { true } }
                            } else {
                                check(args == Json.parseToJsonElement("""{"op":"computer","actions":[{"type":"screenshot"}]}"""))
                                val encoded = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                                Json.parseToJsonElement("""{"isError":false,"content":[{"type":"text","text":"fixture"},
                                    {"type":"image","mimeType":"image/jpeg","data":"$encoded"}]}""").jsonObject
                            }
                        },
                    ) else null
                    if (reply?.contains("没有正在共享") == true) denied.incrementAndGet()
                    if (req.body.decodeToString().contains("tools/call")) called.incrementAndGet()
                    val body = reply.orEmpty().encodeToByteArray()
                    val status = when {
                        req.method != "POST" -> "405 Method Not Allowed"
                        reply == null -> "202 Accepted"
                        else -> "200 OK"
                    }
                    val header = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().apply { write(header.encodeToByteArray()); write(body); flush() }
                }
            }
        }
    }
    try {
        val home = File(root, "home")
        val codex = File(home, ".codex").apply { mkdirs() }
        val cwd = File(root, "workspace").apply { mkdirs() }
        val tmp = File(root, "tmp").apply { mkdirs() }
        val fixture = File(root, "probe.mjs")
        assets.open("android-computer-use.mjs").use { input -> fixture.outputStream().use { input.copyTo(it) } }
        AndroidComputerUsePlugin.install(codex, server.localPort)
        val args = SolEmbeddedAgentRuntime.webOverrides("gpt-5.4", "medium", server.localPort, cwd, androidComputerUse = true)
            .chunked(2).filter { it.last() == AndroidComputerUsePlugin.ENABLE ||
                it.last().substringBefore('=') in setOf("approval_policy", "sandbox_mode",
                    "features.code_mode.direct_only_tool_namespaces") }.flatten()
        check(args.size == 8)
        val prefix = app.termuxEnv.prefixDir
        val child = ProcessBuilder(File(prefix, "bin/bun").absolutePath, fixture.absolutePath)
            .directory(cwd).redirectErrorStream(true)
        child.environment().apply {
            clear()
            put("PREFIX", prefix.path)
            put("SOL_TERMUX_PREFIX", prefix.path)
            put("PATH", "$prefix/bin:/system/bin")
            put("SHELL", "$prefix/bin/bash")
            put("HOME", home.path)
            put("CODEX_HOME", codex.path)
            put("TMPDIR", tmp.path)
            put("LANG", "C.UTF-8")
            put("TERM", "xterm-256color")
            put("SOL_RT_PROXY_TOKEN", secret)
            put("TEST_CUA_ARGS", JSONArray(args).toString())
            if (jpeg != null) put("TEST_CUA_IMAGE_SHA", Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(jpeg), Base64.NO_WRAP))
        }
        val process = child.start()
        try {
            check(process.waitFor(45, TimeUnit.SECONDS)) { "CLI probe timed out" }
            val output = process.inputStream.bufferedReader().use { it.readLines() }
            result.putString("${label}Dispatch", "tools=$called status=$checked capture=$attempted denied=$denied")
            check(process.exitValue() == 0 && "CUA_PROBE_OK" in output) {
                output.find { it.startsWith("CUA_PROBE_FAILED ") }?.take(100) ?: "CLI probe failed (${process.exitValue()})"
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        check(checked.get() == 1 && attempted.get() == 1 && app.computerUseShare.state.value == null)
        check(called.get() == 2 && denied.get() == (if (jpeg == null) 1 else 0))
        result.putString(label, if (jpeg == null) "OK plugin + status + screenshot denied without sharing"
            else "OK synthetic JPEG matched in CLI and model request")
    } finally {
        server.close()
        worker.join(1000)
        root.deleteRecursively()
    }
}
