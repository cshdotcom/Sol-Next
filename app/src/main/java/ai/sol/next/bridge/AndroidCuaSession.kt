// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import com.google.common.util.concurrent.ListenableFuture
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * One isolated V8 process per live screen grant. AndroidX allows just one sandbox
 * per app at a time. The owner closes this session on reset, revocation or failure.
 * Only the dispatcher can perform an operation, after checking the current grant.
 */
internal class AndroidCuaSession(
    private val context: Context,
    private val packageName: String,
) : AutoCloseable {
    private val lock = Any()
    private val channel = quote(UUID.randomUUID().toString())
    private var sandbox: JavaScriptSandbox? = null
    private var isolate: JavaScriptIsolate? = null
    private var running: Job? = null
    @Volatile private var closed = false

    suspend fun evaluate(
        code: String,
        dispatch: suspend (JsonObject) -> JsonObject,
    ): String = withContext(Dispatchers.IO) {
        require(code.isNotBlank() && code.length <= 16_384) { "JS 代码需为 1 至 16384 个字符。" }
        val job = currentCoroutineContext().job
        synchronized(lock) {
            check(!closed) { "JS 会话已关闭，请重置。" }
            check(running == null) { "已有 JS 调用正在执行。" }
            running = job
        }
        var succeeded = false
        try {
            val result = withTimeoutOrNull(20_000L) {
                val engine = getOrCreateIsolate()
                engine.exchange("start", code)
                pump(engine, dispatch)
            } ?: error("JS 调用超过 20 秒，会话已关闭。")
            check(!closed) { "JS 会话已关闭。" }
            succeeded = true
            result
        } finally {
            synchronized(lock) {
                running = null
                if (!succeeded) closed = true
            }
            if (!succeeded) close()
        }
    }

    private suspend fun getOrCreateIsolate(): JavaScriptIsolate {
        synchronized(lock) { isolate?.let { return it } }
        check(JavaScriptSandbox.isSupported()) { "系统 WebView 不支持隔离 JS，请先更新 WebView。" }
        val source = context.assets.open("codex-go-cua/driver.js").bufferedReader().use { it.readText() }
        val service = JavaScriptSandbox.createConnectedInstanceAsync(context.applicationContext).awaitResult { created ->
            // Binding can finish after a cancellation. Never leak the one sandbox slot.
            val released = synchronized(lock) {
                if (!closed) sandbox = created
                closed
            }
            if (released) created.close()
        }
        check(service.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE) &&
            service.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
            "系统 WebView 缺少 JS 沙箱资源限制，请先更新 WebView。"
        }
        val settings = IsolateStartupParameters().apply {
            setMaxHeapSizeBytes(32L * 1024 * 1024)
            setMaxEvaluationReturnSizeBytes(96 * 1024)
        }
        val engine = service.createIsolate(settings)
        val released = synchronized(lock) {
            if (!closed) isolate = engine
            closed
        }
        if (released) {
            engine.close()
            error("JS 会话已关闭。")
        }
        check(engine.evaluateJavaScriptAsync("$source(${quote(packageName)},$channel)").awaitResult() == "ready") {
            "Android JS 运行时启动失败。"
        }
        return engine
    }

    // A dispatch promise is resumed by the next evaluation. Each poll runs after
    // the previous evaluation's microtasks. No blocking host callbacks or JS bridge.
    private suspend fun pump(
        engine: JavaScriptIsolate,
        dispatch: suspend (JsonObject) -> JsonObject,
    ): String {
        var remaining = 8
        var idle = 0
        while (true) {
            val message = engine.exchange("poll")
            when (message.firstOrNull()) {
                null -> {
                    check(++idle <= 20) { "JS 正等待无法完成的 Promise。" }
                    delay(10)
                }
                '=' -> return message.substring(1).take(16_384)
                // A bad snippet resets its interpreter but need not revoke the user's grant.
                '!' -> throw IllegalArgumentException("Android JS: " + message.substring(1).take(800))
                '>' -> {
                    idle = 0
                    val action = singleAction(message.substring(1))
                    remaining -= if (action["type"] == JsonPrimitive("double_click")) 2 else 1
                    require(remaining >= 0) { "每次 JS 调用最多执行 8 个动作。" }
                    currentCoroutineContext().ensureActive()
                    check(!closed) { "共享已结束。" }
                    val reply = dispatch(action).toString()
                    check(reply.length <= 131_072) { "屏幕信息过长。" }
                    engine.exchange("reply", reply)
                }
                else -> error("无效的 Android JS 消息。")
            }
        }
    }

    private suspend fun JavaScriptIsolate.exchange(op: String, data: String = ""): String {
        currentCoroutineContext().ensureActive()
        check(!closed) { "JS 会话已关闭。" }
        return evaluateJavaScriptAsync("__androidCua($channel,'$op',${quote(data)})").awaitResult()
    }

    // Isolate output is untrusted. Bound nesting before parsing. The host performs
    // the full SharedScreenAction validation against the current frame dimensions.
    private fun singleAction(raw: String): JsonObject {
        require(raw.length <= 16_384)
        var depth = 0
        var quoted = false
        var escaped = false
        for (ch in raw) {
            when {
                escaped -> escaped = false
                quoted && ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                !quoted && (ch == '{' || ch == '[') -> require(++depth <= 3)
                !quoted && (ch == '}' || ch == ']') -> require(--depth >= 0)
            }
        }
        val action = Json.parseToJsonElement(raw) as? JsonObject ?: error("无效的 Android 动作。")
        require("op" !in action && "action" !in action && "actions" !in action)
        when ((action["type"] as? JsonPrimitive)?.content) {
            "click", "double_click", "type", "drag", "scroll", "keypress", "screenshot", "wait" -> Unit
            "wait_for_change" -> {
                val timeout = action["timeout_ms"] as? JsonPrimitive
                require(action.size == 2 && timeout != null && !timeout.isString && (timeout.intOrNull ?: 0) in 1..3000)
            }
            else -> error("不支持的 Android 动作。")
        }
        return action
    }

    private suspend fun <T> ListenableFuture<T>.awaitResult(received: (T) -> Unit = {}): T =
        suspendCancellableCoroutine { continuation ->
            addListener({
                continuation.resumeWith(runCatching { get().also(received) })
            }, Executor { it.run() })
        }

    private fun quote(value: String): String = JsonPrimitive(value).toString()
        .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    override fun close() {
        val (job, service, engine) = synchronized(lock) {
            closed = true
            Triple(running, sandbox, isolate).also {
                sandbox = null
                isolate = null
            }
        }
        job?.cancel()
        // Closing the sandbox terminates even an infinite loop on WebViews
        // without per-isolate termination support.
        try {
            service?.close()
        } finally {
            engine?.close()
        }
    }
}
