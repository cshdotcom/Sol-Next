/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Real OkHttp REST + Resumable SSE client for the Go `sol.v1` Hub Daemon
 * (`http://<host>:7717/v1/`).
 *
 * Enables cross-device unified thread, remote parked Slide-to-Pay approvals,
 * and Markdown Memory sync between Android and Mac/Linux desktops.
 */
class SolHubV1Client(
    baseUrl: String,
    private val bearerToken: String = "",
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS) // Finite timeout prevents half-open sockets from leaking IO threads forever
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build(),
) {
    val baseUrl: String = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val restClient: OkHttpClient by lazy {
        if (httpClient.readTimeoutMillis in 1..30_000) httpClient
        else httpClient.newBuilder().readTimeout(30, TimeUnit.SECONDS).build()
    }
    private val sseClient: OkHttpClient by lazy {
        if (httpClient.readTimeoutMillis in 1..60_000) httpClient
        else httpClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
    }

    data class HelloResult(val version: String, val contract: String, val hubName: String)

    suspend fun hello(): Result<HelloResult> = withContext(Dispatchers.IO) {
        runCatching {
            val obj = executeJson("GET", "/v1/hello")
            HelloResult(
                version = obj["version"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                contract = obj["contract"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                hubName = obj["hub"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull ?: "Sol Hub",
            )
        }
    }

    suspend fun fetchStateSnapshot(): Result<Pair<Long, SolUiState>> = withContext(Dispatchers.IO) {
        runCatching {
            val obj = executeJson("GET", "/v1/state")
            val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: 0L
            val runsActive = obj["runs_active"]?.jsonArray?.mapNotNull { parseRun(it.jsonObject) }.orEmpty()
            val runsRecent = obj["runs_recent"]?.jsonArray?.mapNotNull { parseRun(it.jsonObject) }.orEmpty()
            val approvals = obj["approvals_pending"]?.jsonArray?.mapNotNull { parseApproval(it.jsonObject) }.orEmpty()
            val devices = obj["devices"]?.jsonArray?.mapNotNull { parseDevice(it.jsonObject) }.orEmpty()
            val models = obj["models"]?.jsonArray?.mapNotNull { parseModel(it.jsonObject) }.orEmpty()
            val skills = obj["skills"]?.jsonArray?.mapNotNull { parseSkill(it.jsonObject) }.orEmpty()
            val routines = obj["up_next"]?.jsonArray?.mapNotNull { parseRoutine(it.jsonObject) }.orEmpty()
            seq to SolUiState(
                link = HubLinkStatus(mode = "hub_live", hubUrl = baseUrl),
                runsActive = runsActive,
                runsRecent = runsRecent,
                approvalsPending = approvals,
                devices = devices,
                models = models,
                skills = skills,
                routines = routines,
            )
        }
    }

    suspend fun createRun(task: String, targetDeviceId: String? = null): Result<RunView> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildString {
                append("""{"task":""")
                append(Json.encodeToString(String.serializer(), task))
                if (!targetDeviceId.isNullOrBlank()) {
                    append(""","target_device_id":""")
                    append(Json.encodeToString(String.serializer(), targetDeviceId))
                }
                append('}')
            }
            val obj = executeJson("POST", "/v1/runs", body)
            val runObj = obj["run"]?.jsonObject ?: obj
            parseRun(runObj) ?: error("Invalid run response from hub")
        }
    }

    suspend fun decideApproval(
        approvalId: String,
        approve: Boolean,
        digest: String,
        presence: String,
    ): Result<ApprovalView> = withContext(Dispatchers.IO) {
        runCatching {
            val decision = if (approve) "approve" else "deny"
            val body = """{"decision":"$decision","digest":"$digest","presence":"$presence","device_id":"android_preview"}"""
            val obj = executeJson("POST", "/v1/approvals/$approvalId/decision", body)
            parseApproval(obj) ?: error("Invalid approval response from hub")
        }
    }

    suspend fun pairConfirm(
        code: String,
        deviceId: String,
        name: String,
        batteryPct: Int? = null,
        charging: Boolean = false,
    ): Result<DeviceView> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildString {
                append("""{"code":""")
                append(Json.encodeToString(String.serializer(), code.trim().uppercase()))
                append(""","device_id":""")
                append(Json.encodeToString(String.serializer(), deviceId))
                append(""","name":""")
                append(Json.encodeToString(String.serializer(), name))
                append(""","kind":"phone","charging":$charging""")
                if (batteryPct != null) append(""","battery_pct":$batteryPct""")
                append("""}""")
            }
            val obj = executeJson("POST", "/v1/devices/pair/confirm", body)
            val devObj = obj["device"]?.jsonObject ?: obj
            parseDevice(devObj) ?: error("Invalid pair confirmation response from hub")
        }
    }

    suspend fun sendHeartbeat(
        deviceId: String,
        name: String,
        batteryPct: Int? = null,
        charging: Boolean = false,
        topApp: String = "",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildString {
                append("""{"name":""")
                append(Json.encodeToString(String.serializer(), name))
                append(""","online":true,"charging":$charging""")
                if (batteryPct != null) append(""","battery_pct":$batteryPct""")
                if (topApp.isNotBlank()) {
                    append(""","top_app":""")
                    append(Json.encodeToString(String.serializer(), topApp))
                }
                append("""}""")
            }
            executeJson("POST", "/v1/devices/$deviceId/heartbeat", body)
            Unit
        }
    }

    suspend fun reportRemoteRun(
        runId: String,
        deviceId: String,
        status: String,
        summary: String = "",
        stepOp: String = "",
        stepTarget: String = "",
        durationMs: Long = 0L,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildString {
                append("""{"device_id":""")
                append(Json.encodeToString(String.serializer(), deviceId))
                append(""","status":""")
                append(Json.encodeToString(String.serializer(), status))
                if (summary.isNotBlank()) {
                    append(""","summary":""")
                    append(Json.encodeToString(String.serializer(), summary))
                }
                if (stepOp.isNotBlank()) {
                    append(""","step_op":""")
                    append(Json.encodeToString(String.serializer(), stepOp))
                }
                if (stepTarget.isNotBlank()) {
                    append(""","step_target":""")
                    append(Json.encodeToString(String.serializer(), stepTarget))
                }
                if (durationMs > 0L) append(""","duration_ms":$durationMs""")
                append("""}""")
            }
            executeJson("POST", "/v1/runs/$runId/remote-update", body)
            Unit
        }
    }

    /**
     * Starts a resilient SSE subscription on `GET /v1/events?since=<seq>` with exponential backoff.
     * Invokes [onEvent] with `(seq, eventName, payloadJson)` and [onResync] when the hub signals a gap.
     */
    fun startEventStream(
        scope: CoroutineScope,
        initialSeq: Long,
        onEvent: suspend (seq: Long, event: String, data: JsonObject) -> Unit,
        onResync: suspend () -> Long,
        onConnectionChanged: (connected: Boolean, error: String?) -> Unit,
    ): Job = scope.launch(Dispatchers.IO) {
        var lastSeq = initialSeq
        var backoffMs = 800L
        while (isActive) {
            try {
                val req = buildRequest("GET", "/v1/events?since=$lastSeq")
                    .header("Accept", "text/event-stream")
                    .apply { if (lastSeq > 0) header("Last-Event-ID", lastSeq.toString()) }
                    .build()
                sseClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onConnectionChanged(false, "HTTP ${resp.code}")
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                        return@use
                    }
                    backoffMs = 800L
                    onConnectionChanged(true, null)
                    val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                    var evName = "message"
                    var evId: Long? = null
                    val dataBuf = StringBuilder()
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        when {
                            line.isEmpty() -> {
                                if (dataBuf.isNotEmpty()) {
                                    val raw = dataBuf.toString().trim()
                                    dataBuf.setLength(0)
                                    if (evName == "resync") {
                                        lastSeq = onResync()
                                    } else if (evName != "ping") {
                                        val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                                        if (parsed != null) {
                                            val seq = evId ?: parsed["seq"]?.jsonPrimitive?.longOrNull ?: lastSeq
                                            if (seq > lastSeq) lastSeq = seq
                                            onEvent(seq, evName, parsed)
                                        }
                                    }
                                }
                                evName = "message"
                                evId = null
                            }
                            line.startsWith("event:") -> evName = line.removePrefix("event:").trim()
                            line.startsWith("id:") -> evId = line.removePrefix("id:").trim().toLongOrNull()
                            line.startsWith("data:") -> {
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(line.removePrefix("data:").trim())
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                onConnectionChanged(false, e.message)
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
            }
        }
    }

    private fun buildRequest(method: String, path: String, jsonBody: String? = null): Request.Builder {
        val builder = Request.Builder().url("$baseUrl$path")
        if (bearerToken.isNotBlank()) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete(jsonBody?.toRequestBody(jsonMedia))
            else -> builder.method(method, (jsonBody ?: "{}").toRequestBody(jsonMedia))
        }
        return builder
    }

    private fun executeJson(method: String, path: String, jsonBody: String? = null): JsonObject {
        val req = buildRequest(method, path, jsonBody).build()
        restClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Hub $method $path failed (HTTP ${resp.code}): ${raw.take(180)}")
            }
            if (raw.isBlank()) return JsonObject(emptyMap())
            return json.parseToJsonElement(raw).jsonObject
        }
    }

    private fun parseLocalized(el: JsonObject?): LocalizedText {
        if (el == null) return LocalizedText.literal("")
        val code = el["code"]?.jsonPrimitive?.contentOrNull
        val text = el["text"]?.jsonPrimitive?.contentOrNull
        val lang = el["lang"]?.jsonPrimitive?.contentOrNull
        val argsObj = el["args"] as? JsonObject
        val args = argsObj?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty()
        return LocalizedText(code = code, args = args, text = text, lang = lang)
    }

    private fun parseRun(obj: JsonObject): RunView? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val progress = obj["progress"] as? JsonObject
        val stepsArr = obj["steps"] as? JsonArray
        val steps = stepsArr?.mapNotNull { el ->
            val s = el as? JsonObject ?: return@mapNotNull null
            RunStepView(
                index = s["index"]?.jsonPrimitive?.intOrNull ?: 0,
                state = s["state"]?.jsonPrimitive?.contentOrNull ?: "ok",
                op = s["op"]?.jsonPrimitive?.contentOrNull ?: "",
                target = s["target"]?.jsonPrimitive?.contentOrNull ?: "",
                app = s["app"]?.jsonPrimitive?.contentOrNull ?: "",
                effect = parseLocalized(s["effect"] as? JsonObject),
                durationMs = s["duration_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.orEmpty()
        return RunView(
            id = id,
            task = obj["task"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            title = parseLocalized(obj["title"] as? JsonObject),
            status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "queued",
            targetDeviceId = obj["target_device_id"]?.jsonPrimitive?.contentOrNull ?: "hub",
            where = obj["where"]?.jsonPrimitive?.contentOrNull ?: "background",
            doneSteps = progress?.get("done")?.jsonPrimitive?.intOrNull ?: steps.count { it.state == "ok" },
            totalSteps = progress?.get("total")?.jsonPrimitive?.intOrNull,
            steps = steps,
            summary = (obj["summary"] as? JsonObject)?.let { parseLocalized(it) },
            createdAt = obj["created_at"]?.jsonPrimitive?.longOrNull ?: 0L,
            endedAt = obj["ended_at"]?.jsonPrimitive?.longOrNull,
        )
    }

    private fun parseApproval(obj: JsonObject): ApprovalView? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val amountObj = obj["amount"] as? JsonObject
        val evidenceObj = obj["evidence"] as? JsonObject
        val frameId = evidenceObj?.get("frame_id")?.jsonPrimitive?.contentOrNull
        val facts = (obj["facts"] as? JsonArray)?.mapNotNull { el ->
            val f = el as? JsonObject ?: return@mapNotNull null
            ApprovalFact(
                label = parseLocalized(f["label"] as? JsonObject),
                value = f["value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.orEmpty()
        return ApprovalView(
            id = id,
            runId = obj["run_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            stepIndex = obj["step_index"]?.jsonPrimitive?.intOrNull ?: 0,
            kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: "payment",
            affordance = obj["affordance"]?.jsonPrimitive?.contentOrNull ?: "slide",
            action = parseLocalized(obj["action"] as? JsonObject),
            facts = facts,
            amount = amountObj?.let {
                MoneyAmount(
                    value = it["value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    currency = it["currency"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
            },
            appLabel = (obj["app"] as? JsonObject)?.get("label")?.jsonPrimitive?.contentOrNull.orEmpty(),
            digest = obj["digest"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            rule = obj["rule"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            requiresPresence = obj["requires_presence"]?.jsonPrimitive?.booleanOrNull ?: true,
            evidenceFrameUrl = frameId?.let { "$baseUrl/v1/frames/$it" },
            createdAt = obj["created_at"]?.jsonPrimitive?.longOrNull ?: 0L,
            status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "pending",
        )
    }

    private fun parseDevice(obj: JsonObject): DeviceView? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        return DeviceView(
            id = id,
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id,
            kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: "phone",
            online = obj["online"]?.jsonPrimitive?.booleanOrNull ?: true,
            batteryPct = obj["battery_pct"]?.jsonPrimitive?.intOrNull,
        )
    }

    private fun parseModel(obj: JsonObject): ModelConfigView? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        return ModelConfigView(
            id = id,
            label = obj["label"]?.jsonPrimitive?.contentOrNull ?: id,
            baseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            protocol = obj["protocol"]?.jsonPrimitive?.contentOrNull ?: "openai",
            tier = obj["tier"]?.jsonPrimitive?.contentOrNull ?: "fast",
            vision = obj["vision"]?.jsonPrimitive?.booleanOrNull ?: false,
            hasKey = obj["has_key"]?.jsonPrimitive?.booleanOrNull ?: false,
            lastTtftMs = obj["last_ttft_ms"]?.jsonPrimitive?.longOrNull,
            isDefaultFast = obj["is_default_fast"]?.jsonPrimitive?.booleanOrNull ?: false,
            isDefaultStrong = obj["is_default_strong"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    private fun parseSkill(obj: JsonObject): SkillSummaryView? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        return SkillSummaryView(
            id = id,
            title = parseLocalized(obj["title"] as? JsonObject),
            app = obj["app"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            stepCount = obj["step_count"]?.jsonPrimitive?.intOrNull ?: 0,
            enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
            gated = obj["gated"]?.jsonPrimitive?.booleanOrNull ?: false,
            lastUsedAt = obj["last_used_at"]?.jsonPrimitive?.longOrNull,
        )
    }

    private fun parseRoutine(obj: JsonObject): SolMarkdownMemoryStore.RoutineRecord? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val sched = (obj["schedule"] as? JsonObject)?.get("rrule")?.jsonPrimitive?.contentOrNull
            ?: obj["schedule_text"]?.jsonPrimitive?.contentOrNull
            ?: "FREQ=DAILY"
        return SolMarkdownMemoryStore.RoutineRecord(
            id = id,
            title = obj["title"]?.jsonPrimitive?.contentOrNull ?: id,
            task = obj["task"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            scheduleText = sched,
            enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
            lastRunAt = obj["last_run_at"]?.jsonPrimitive?.longOrNull,
        )
    }
}
