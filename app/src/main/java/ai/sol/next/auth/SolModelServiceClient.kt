// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.SolNextApp
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.BufferedSource
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal class ModelServiceDenied(val needsLogin: Boolean = false) : IOException()
/** Preserve only the retry category at the transport boundary, never provider messages or URLs. */
internal class ModelServiceUnavailable(
    val transientStream: Boolean = false,
    val rejectedPayload: Boolean = false,
    val httpStatus: Int? = null,
    val stage: ManagedFailureStage = ManagedFailureStage.RESPONSE,
) : IOException() {
    companion object {
        fun http(code: Int) = ModelServiceUnavailable(
            transientStream = code == 502 || code == 503 || code == 504,
            rejectedPayload = code == 400 || code == 413 || code == 415 || code == 422,
            httpStatus = code,
        )

        /** Inspect only explicit error envelopes. Never carry provider text into an exception or log. */
        fun providerError(description: String): ModelServiceUnavailable {
            val detail = description.take(4096).lowercase().replace('_', ' ').replace('-', ' ')
            val visual = listOf("image", "vision", "multimodal", "multi modal", "图片", "图像", "视觉", "多模态")
                .any { it in detail }
            val rejected = visual && listOf(
                "unsupported", "not support", "doesn't support", "not accept", "not allowed",
                "only supported", "not enabled", "no endpoints found that support", "不支持", "不接受",
            ).any { it in detail } || "text only" in detail || "only supports text" in detail ||
                "仅支持文本" in detail || "content must be a string" in detail
            return ModelServiceUnavailable(rejectedPayload = rejected)
        }

        fun http(response: Response): ModelServiceUnavailable {
            // This exact response is returned by model_service.rs before prepare/inference.
            // An upstream model 429 has a different code (rate_limited). Do not replay
            // other envelopes, redirects or a response with an explicit waiting policy.
            if (response.code == 429 && response.request.method == "POST" &&
                response.request.url == SolModelServiceProtocol.chatUrl &&
                response.header("Retry-After") == null && response.priorResponse == null) {
                val envelope = runCatching {
                    Json.parseToJsonElement(response.peekBody(512L).string())
                }.getOrNull()
                val rejection = buildJsonObject {
                    put("error", buildJsonObject {
                        put("code", "too_many_requests")
                        put("message", "too_many_requests")
                    })
                }
                if (envelope == rejection) return ModelServiceUnavailable(
                    httpStatus = 429, stage = ManagedFailureStage.ADMISSION)
            }
            // A managed gateway failure cannot prove that sending the same turn again is safe.
            // Only trust the exact service code, never a provider message or another endpoint.
            if ((response.code == 502 || response.code == 503 || response.code == 504) &&
                response.request.url == SolModelServiceProtocol.chatUrl) {
                val envelope = runCatching {
                    Json.parseToJsonElement(response.peekBody(4096L).string()).jsonObject["error"] as? JsonObject
                }.getOrNull()
                val code = (envelope?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
                val stage = when {
                    response.code == 503 && code == MANAGED_CAPACITY_UNAVAILABLE -> ManagedFailureStage.CAPACITY
                    code == "completion_failed" -> ManagedFailureStage.FAILED
                    code == "completion_timeout" -> ManagedFailureStage.TIMED_OUT
                    code == "completion_truncated" -> ManagedFailureStage.TRUNCATED
                    else -> ManagedFailureStage.RESPONSE
                }
                // Only an explicit image-input rejection permits a text-only fallback.
                // Unknown gateway failures must never replay an inference.
                val rejected = code == "unsupported_image" || code == "unsupported_image_input" ||
                    code == "unsupported_vision" || code == "image_input_not_supported"
                return ModelServiceUnavailable(httpStatus = response.code, stage = stage, rejectedPayload = rejected)
            }
            val failure = http(response.code)
            // Some compatible relays use 404/406 or a server error for unsupported visual input.
            // Never convert authentication, billing, rate limits, redirects or offer changes into retries.
            if (response.code != 404 && response.code != 406 && response.code !in 500..599) return failure
            val detail = runCatching { response.peekBody(4096L).string() }.getOrNull() ?: return failure
            return if (providerError(detail).rejectedPayload)
                ModelServiceUnavailable(rejectedPayload = true, httpStatus = response.code) else failure
        }

        fun stream(error: Exception): ModelServiceUnavailable {
            if (error is ModelServiceUnavailable) return error
            if (error is ManagedFailureSignal) return ModelServiceUnavailable(stage = error.managedStage)
            var cause: Throwable? = error
            repeat(4) {
                val part = cause ?: return ModelServiceUnavailable()
                if (part is java.io.EOFException || part is java.net.SocketTimeoutException ||
                    part is java.io.InterruptedIOException && part.message == "timeout" ||
                    part is java.net.ProtocolException && part.message == "unexpected end of stream"
                ) return ModelServiceUnavailable(true, stage = ManagedFailureStage.INTERRUPTED)
                if (part is java.net.SocketException || part is java.net.UnknownHostException ||
                    part is javax.net.ssl.SSLException) return ModelServiceUnavailable(stage = ManagedFailureStage.NETWORK)
                cause = part.cause
            }
            return ModelServiceUnavailable()
        }
    }
}

// The activation callback receives a model and an opaque login binding. No route secret.
internal class ModelServiceSelection internal constructor(
    private val owner: String,
    private val signedInAt: Long,
    val model: String = SolModelServiceProtocol.MODEL,
    val displayName: String = SolModelServiceProtocol.DISPLAY_MODEL,
) {
    init {
        require(SolModelServiceProtocol.validIdentity(model, displayName))
    }
    val cliModel get() = if (model == SolModelServiceProtocol.MODEL) SolModelServiceProtocol.CLI_MODEL else model
    val profileId get() = SolModelServiceProtocol.PROFILE_ID
    fun isCurrent(app: SolNextApp): Boolean = matchesAccount(app.auth.account.value)

    // Undo restores the model, but old requests and late failures must stay bound to
    // the retired selection. SolNextApp checks this login again before installing it.
    internal fun renewed() = ModelServiceSelection(owner, signedInAt, model, displayName)

    internal fun matchesAccount(now: SolAccountAuthManager.SolUserAccount?): Boolean =
        now != null && owner.isNotBlank() && signedInAt > 0 && now.uid == owner &&
            now.loggedInAtMs == signedInAt && now.sessionToken.isNotBlank()

    // No session, ticket, upstream address or raw account ID is part of the saved consent.
    internal fun record(): String {
        val legacy = model == SolModelServiceProtocol.MODEL
        val binding = if (legacy) owner else listOf(owner, signedInAt, model, displayName).joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256").digest(binding.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return if (legacy) listOf("sub2-v1", digest, signedInAt, model, cliModel).joinToString("|")
            else listOf("sub2-v2", digest, signedInAt, model, displayName).joinToString("|")
    }

    internal companion object {
        fun restore(record: String?, uid: String, signedInAt: Long): ModelServiceSelection? {
            if (record.isNullOrBlank() || record.length > 256 || uid.isBlank() || signedInAt <= 0) return null
            val fields = record.split('|', limit = 6)
            if (fields.size != 5) return null
            val selection = when (fields[0]) {
                "sub2-v1" -> ModelServiceSelection(uid, signedInAt)
                "sub2-v2" -> {
                    if (fields[3] == SolModelServiceProtocol.MODEL ||
                        !SolModelServiceProtocol.validIdentity(fields[3], fields[4])) return null
                    ModelServiceSelection(uid, signedInAt, fields[3], fields[4])
                }
                else -> return null
            }
            return selection.takeIf { it.record() == record }
        }
    }
}

private val transportLazy = lazy { SolModelTransport() }
private val transport by transportLazy

internal fun evictManagedModelTransportConnections() {
    if (transportLazy.isInitialized()) {
        runCatching { transport.onNetworkChanged() }
    }
}

// A single POST can never be replayed by redirects, connection recovery or a 503 response.
// Credentials enter only the final network interceptor and never the public request object.
private suspend fun <T> exchange(
    req: Request,
    current: () -> Boolean,
    credential: () -> String,
    keyAction: ExternalKeyAction? = null,
    freshStatus: Boolean = false,
    onServerDate: ((Long?) -> Unit)? = null,
    parse: (ResponseBody) -> T,
): T = beforeManagedSend(req.url == SolModelServiceProtocol.ticketUrl || req.url == SolModelServiceProtocol.chatUrl, current) { fresh ->
    exchangeOnce(req, current, credential, keyAction, freshStatus, onServerDate, fresh, parse)
}

private suspend fun <T> exchangeOnce(
    req: Request,
    current: () -> Boolean,
    credential: () -> String,
    keyAction: ExternalKeyAction?,
    freshStatus: Boolean,
    onServerDate: ((Long?) -> Unit)?,
    fresh: Boolean,
    parse: (ResponseBody) -> T,
): T = transport.dispatch(req, freshStatus) { builder ->
    if (!current()) throw ModelServiceDenied()
    val once = AtomicBoolean()
    val chat = req.url == SolModelServiceProtocol.chatUrl
    val status = SolModelStatus.accepts(req)
    val ticket = req.url == SolModelServiceProtocol.ticketUrl
    val http = builder.apply {
        if (req.tag(ManagedMediaModel::class.java) != null) {
            readTimeout(4, java.util.concurrent.TimeUnit.MINUTES)
            callTimeout(5, java.util.concurrent.TimeUnit.MINUTES)
        }
        if (fresh) connectionPool(ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS))
        addNetworkInterceptor { chain ->
            if (!current()) throw ModelServiceDenied()
            val request = chain.request()
            if (request.url != req.url || !once.compareAndSet(false, true)) throw ModelServiceUnavailable()
            chain.proceed(request.newBuilder().header("Authorization", "Bearer " + credential()).build())
        }
    }.build()
    val result = suspendCancellableCoroutine<T> { continuation ->
        val call = http.newCall(req)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(when {
                    !current() -> ModelServiceDenied()
                    status && e is ModelStatusFailure -> e
                    status && e is ModelServiceDenied -> e
                    status -> SolModelStatus.transport(e)
                    e is ModelServiceDenied -> e
                    e is UnsentManagedRequest -> e
                    (chat || ticket) && !once.get() && !call.isCanceled() && canReconnectBeforeSend(e) -> UnsentManagedRequest()
                    chat -> ModelServiceUnavailable.stream(e)
                    else -> ModelServiceUnavailable()
                })
            }
            override fun onResponse(call: Call, response: Response) {
                val parsed = try {
                    response.use {
                        if (!current()) throw ModelServiceDenied()
                        if (status && it.code != 200)
                            throw SolModelStatus.http(it.code, it.header("Retry-After") != null)
                        if (it.code == 401 || it.code == 403)
                            throw ModelServiceDenied(needsLogin = !chat && keyAction == null)
                        keyAction?.checkStatus(it.code)
                        if (it.code == 409 && (chat || req.url == SolModelServiceProtocol.ticketUrl))
                            throw ModelServiceOfferChanged()
                        if (!it.isSuccessful) throw when {
                            chat -> ModelServiceUnavailable.http(it)
                            req.url == SolModelServiceProtocol.ticketUrl ->
                                ModelServiceUnavailable(httpStatus = it.code, stage = ManagedFailureStage.TICKET)
                            else -> ModelServiceUnavailable()
                        }
                        onServerDate?.invoke(it.headers.getDate("Date")?.time)
                        parse(it.body ?: throw ModelServiceUnavailable())
                    }
                } catch (change: ModelServiceOfferChanged) {
                    continuation.resumeWithException(change)
                    return
                } catch (failure: ExternalKeyFailure) {
                    continuation.resumeWithException(failure)
                    return
                } catch (failure: ModelServiceDenied) {
                    continuation.resumeWithException(failure)
                    return
                } catch (failure: Exception) {
                    continuation.resumeWithException(when {
                        chat -> ModelServiceUnavailable.stream(failure)
                        ticket && failure is ModelServiceUnavailable -> failure
                        !status -> ModelServiceUnavailable()
                        failure is ModelStatusFailure -> failure
                        failure is IOException && failure !is ModelServiceUnavailable -> SolModelStatus.transport(failure)
                        else -> ModelStatusFailure(StatusProblem.RESPONSE)
                    })
                    return
                }
                continuation.resume(parsed)
            }
        })
    }
    if (!current()) throw ModelServiceDenied()
    result
}

/** Opaque, short-lived grant. Only a fixed chat endpoint can receive its bearer value. */
internal class ModelServiceTicket internal constructor(
    token: String,
    val expiresAtMs: Long,
    private val current: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    val model: String = SolModelServiceProtocol.MODEL,
    private val authorizedMedia: ManagedMediaModel? = null,
) : java.io.Closeable {
    private val secret = token.toCharArray()
    private val closed = AtomicBoolean()
    private fun fresh(nowMs: Long): Boolean = nowMs > 0 && expiresAtMs > nowMs &&
        expiresAtMs - nowMs in (SolModelServiceProtocol.REFRESH_BEFORE_MS + 1)..SolModelServiceProtocol.TICKET_TTL_MS
    fun canStart(nowMs: Long = clock()): Boolean =
        current() && !closed.get() && fresh(nowMs)

    fun shouldProactivelyRefresh(nowMs: Long = clock()): Boolean =
        canStart(nowMs) && (expiresAtMs - nowMs) <= PROACTIVE_REFRESH_BEFORE_MS

    companion object {
        internal const val PROACTIVE_REFRESH_BEFORE_MS = 120_000L
    }

    @Synchronized override fun close() {
        closed.set(true)
        secret.fill('\u0000')
    }

    @Synchronized private fun takeBearer(): String {
        if (!current()) throw ModelServiceDenied()
        if (closed.get() || !fresh(clock())) throw UnsentManagedRequest(expired = true)
        return String(secret)
    }

    internal suspend fun <T> media(
        offer: ManagedMediaModel, body: RequestBody?, videoId: String?, videoContent: Boolean, consume: (ResponseBody) -> T,
    ): T {
        if (offer != authorizedMedia || !canStart()) throw ModelServiceDenied()
        val req = ManagedMediaRequest.request(offer, body, videoId, videoContent)
        return exchange(req, current, ::takeBearer, parse = consume)
    }

    // Read SSE/JSON within the callback. No headers or HTTP request object reach the caller.
    internal suspend fun <T> chat(body: JsonObject, consume: (BufferedSource) -> T): T {
        if (authorizedMedia != null || !current()) throw ModelServiceDenied()
        if (body["model"] != JsonPrimitive(model)) throw ModelServiceUnavailable()
        if (!canStart()) throw UnsentManagedRequest(expired = true)
        val streaming = body["stream"] == JsonPrimitive(true)
        // Reuse the actual send buffer for the final byte check, including escaped JSON.
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > ai.sol.next.bridge.ManagedContextBudget.MAX_BYTES)
            throw ModelServiceUnavailable(httpStatus = 413)
        val req = Request.Builder().url(SolModelServiceProtocol.chatUrl)
            .header("Accept", if (streaming) "text/event-stream" else "application/json")
            .apply { if (streaming) header("Accept-Encoding", "identity") }
            .header("Cache-Control", "no-store")
            .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return exchange(req, current, ::takeBearer) { content ->
            val type = content.contentType()
            require((type?.type == "application" && type.subtype == "json") ||
                (streaming && type?.type == "text" && type.subtype == "event-stream"))
            try {
                consume(content.source())
            } catch (e: ModelServiceUnavailable) {
                // A consumer may itself access another service. Its failure cannot
                // establish that this HTTP exchange was rejected before inference.
                if (e.stage == ManagedFailureStage.QUEUE || e.stage == ManagedFailureStage.ADMISSION)
                    throw ModelServiceUnavailable(stage = ManagedFailureStage.INTERRUPTED)
                throw e
            }
        }
    }
}

/** Model access, external key management and single-use portal handoff. Sub2 owns all billing. */
internal class SolModelServiceClient(
    private val app: SolNextApp,
    private val account: SolAccountAuthManager.SolUserAccount,
    private val selected: ModelServiceSelection? = null,
) : java.io.Closeable {
    private val wire = SolModelServiceProtocol
    private val ticketLock = Mutex()
    private val admission = ManagedAdmission()
    private val activeTicket = AtomicReference<ModelServiceTicket?>(null)
    private val retiringTicket = AtomicReference<ModelServiceTicket?>(null)
    private val preRefreshing = AtomicBoolean()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopped = AtomicBoolean()
    init {
        if (current()) transport.attach(app, account)
    }
    override fun close() {
        stopped.set(true)
        backgroundScope.cancel()
        activeTicket.getAndSet(null)?.close()
        retiringTicket.getAndSet(null)?.close()
    }

    fun current(): Boolean = !stopped.get() &&
        (selected == null || app.managedModelChoice.value === selected) &&
        (if (selected == null) app.auth.account.value === account else account.sameInferenceSession(app.auth.account.value)) &&
        account.uid.isNotBlank() && account.loggedInAtMs > 0 &&
        account.sessionToken.length in 1..8192 && account.sessionToken.all { it.code in 33..126 }

    private fun requireCurrent() { if (!current()) throw ModelServiceDenied() }

    private fun readJson(content: ResponseBody): JsonObject {
        val type = content.contentType()
        require(type?.type == "application" && type.subtype == "json")
        require(content.contentLength() <= MAX_JSON)
        val source = content.source()
        require(!source.request(MAX_JSON + 1))
        return Json.parseToJsonElement(source.readUtf8()).jsonObject.also { parsed ->
            for (key in listOf("model", "url", "ticket", "balance_usd", "key", "name")) {
                val value = (parsed[key] as? JsonPrimitive)?.content ?: continue
                require(account.sessionToken !in value)
            }
            for (field in listOf("models", "media_models")) (parsed[field] as? JsonArray)?.forEach { entry ->
                entry.jsonObject.values.filterIsInstance<JsonPrimitive>().forEach { value ->
                    if (value.isString) require(account.sessionToken !in value.content)
                }
            }
        }
    }

    private suspend fun request(url: HttpUrl, body: String? = null, freshStatus: Boolean = false,
                                onServerDate: ((Long?) -> Unit)? = null): JsonObject {
        requireCurrent()
        // Never send the account session to chat, even on a future call-site mistake.
        require(when (url) {
            wire.statusUrl -> body == null
            wire.activateUrl, wire.ticketUrl -> body == "{}"
            wire.portalUrl -> ModelPortalPage.entries.any { wire.portalBody(it) == body }
            else -> false
        })
        val req = Request.Builder().url(url).header("Accept", "application/json")
            .header("Cache-Control", "no-store").apply {
                if (body != null) post(body.toRequestBody("application/json".toMediaType()))
            }.build()
        return exchange(req, ::current, { account.sessionToken }, freshStatus = freshStatus,
            onServerDate = onServerDate, parse = ::readJson)
    }

    // Fixed origin, no cookies, redirects or retries. This uses the signed-in
    // account only. A Dot workspace does not require a paid model subscription.
    internal suspend fun dot(command: JsonObject): JsonObject {
        requireCurrent()
        val url = wire.dotUrl
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(command.toString().toRequestBody("application/json".toMediaType())).build()
        return exchange(request, ::current, { account.sessionToken }) { content ->
            val mime = content.contentType()
            require(mime?.type=="application" && mime.subtype=="json")
            val source = content.source()
            require(!source.request(1_700_001L))
            Json.parseToJsonElement(source.readUtf8()).jsonObject
        }
    }

    private suspend fun keyRequest(action: ExternalKeyAction, argument: String = "", offset: Int = 0): JsonObject {
        requireCurrent()
        val req = SolExternalKeys.request(action, argument, offset)
        return exchange(req, ::current, { account.sessionToken }, action, parse = ::readJson)
    }

    suspend fun externalKeys(offset: Int = 0): ExternalKeyList {
        val reply = keyRequest(ExternalKeyAction.LIST, offset = offset)
        val page = withContext(Dispatchers.Default) { SolExternalKeys.listing(reply, offset) }
        requireCurrent()
        return page
    }

    suspend fun createExternalKey(name: String): IssuedExternalKey {
        val reply = keyRequest(ExternalKeyAction.CREATE, name)
        return SolExternalKeys.issued(reply, name, ::current)
    }

    suspend fun revokeExternalKey(id: String) {
        SolExternalKeys.revoked(keyRequest(ExternalKeyAction.REVOKE, id))
    }

    /** Concurrent turns share one grant for this login and exact consent. Never replay inference. */
    suspend fun ticket(consent: ModelServiceSelection): ModelServiceTicket {
        // Fast path: return a warm valid ticket with zero lock contention and pre-refresh asynchronously
        // before it enters the expiry window so subsequent turns never pay a synchronous /ticket RTT.
        activeTicket.get()?.takeIf { it.canStart() }?.let { cached ->
            if (consent === selected && consent.isCurrent(app) && current()) {
                if (cached.shouldProactivelyRefresh()) {
                    scheduleProactiveTicketRefresh(consent)
                }
                return cached
            }
        }
        return ticketLock.withLock {
            requireCurrent()
            if (consent !== selected || !consent.isCurrent(app)) throw ModelServiceDenied()
            activeTicket.get()?.takeIf { it.canStart() }?.let { cached ->
                if (cached.shouldProactivelyRefresh()) {
                    scheduleProactiveTicketRefresh(consent)
                }
                return@withLock cached
            }
            activeTicket.getAndSet(null)?.close()
            retiringTicket.getAndSet(null)?.close()
            acquireFreshTicketLocked(consent)
        }
    }

    private suspend fun issueTicket(
        consent: ModelServiceSelection?, media: ManagedMediaSelection? = null, valid: () -> Boolean,
    ): ModelServiceTicket {
        requireCurrent()
        var serverDate: Long? = null
        val started = android.os.SystemClock.elapsedRealtime()
        val reply = request(wire.ticketUrl, "{}", onServerDate = { serverDate = it })
        val clock = ManagedTicketClock(serverDate, started, System.currentTimeMillis()) {
            android.os.SystemClock.elapsedRealtime()
        }
        return wire.ticket(reply, clock(), clock, consent, media) { current() && valid() }
    }

    private suspend fun acquireFreshTicketLocked(consent: ModelServiceSelection): ModelServiceTicket {
        repeat(2) {
            val grant = issueTicket(consent) { consent.isCurrent(app) }
            if (grant.canStart()) {
                val previous = activeTicket.getAndSet(grant)
                if (previous != null && previous !== grant) {
                    // Keep the just-replaced ticket alive for any concurrent turn that already
                    // obtained it, while strictly zeroing any older retired grant and on close().
                    retiringTicket.getAndSet(previous)?.close()
                }
                if (current()) return grant
                activeTicket.getAndSet(null)?.close()
                retiringTicket.getAndSet(null)?.close()
                throw ModelServiceDenied()
            }
            grant.close()
        }
        throw ModelServiceUnavailable()
    }

    private fun scheduleProactiveTicketRefresh(consent: ModelServiceSelection) {
        if (stopped.get() || !preRefreshing.compareAndSet(false, true)) return
        backgroundScope.launch {
            try {
                withTimeoutOrNull(5_000L) {
                    ticketLock.withLock {
                        if (!current() || consent !== selected || !consent.isCurrent(app)) return@withLock
                        val currentGrant = activeTicket.get()
                        if (currentGrant != null && currentGrant.canStart() && !currentGrant.shouldProactivelyRefresh()) {
                            return@withLock
                        }
                        acquireFreshTicketLocked(consent)
                    }
                }
            } catch (_: Throwable) {
                // Best-effort background refresh; foreground turns still validate & acquire normally.
            } finally {
                preRefreshing.set(false)
            }
        }
    }

    /** A cancelled call or changed login interrupts the in-flight stream. No automatic inference retry. */
    suspend fun <T> chat(
        consent: ModelServiceSelection, body: JsonObject, consume: (BufferedSource) -> T,
    ): T = coroutineScope {
        requireCurrent()
        if (consent !== selected || !consent.isCurrent(app)) throw ModelServiceDenied()
        if (body["model"] != JsonPrimitive(consent.model)) throw ModelServiceUnavailable()
        val job = coroutineContext.job
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            app.auth.account.first { !account.sameInferenceSession(it) }
            job.cancel()
        }
        val routeObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            app.managedModelChoice.first { it !== consent }
            job.cancel()
        }
        try {
            admission.run({ current() && consent.isCurrent(app) }) {
                val grant = try {
                    ticket(consent)
                } catch (e: ModelServiceUnavailable) {
                    throw ModelServiceUnavailable(httpStatus = e.httpStatus, stage = ManagedFailureStage.TICKET)
                }
                try {
                    grant.chat(body, consume)
                } catch (failure: UnsentManagedRequest) {
                    if (!failure.expired) throw failure
                    // Expired in the dispatcher before the network interceptor wrote any headers.
                    requireCurrent()
                    ticket(consent).chat(body, consume)
                }
            }
        } finally {
            routeObserver.cancel()
            observer.cancel()
        }
    }

    internal suspend fun <T> media(
        selection: ManagedMediaSelection, body: RequestBody?, videoId: String?, videoContent: Boolean, consume: (ResponseBody) -> T,
    ): T {
        requireCurrent()
        if (!selection.isCurrent(app)) throw ModelServiceDenied()
        // Recheck rates before beginning a paid operation, never for polling an existing video.
        if (videoId == null && !ManagedMedia.stillOffered(status(), selection.model)) throw ModelServiceOfferChanged()
        if (!selection.isCurrent(app)) throw ModelServiceDenied()
        return issueTicket(null, selection) { selection.isCurrent(app) }.use { grant ->
            grant.media(selection.model, body, videoId, videoContent, consume)
        }
    }

    suspend fun status(): ModelServiceStatus {
        var retry = false
        return SolModelStatus.read(account, ::current) {
            val fresh = retry
            retry = true
            SolModelStatus.parse(request(wire.statusUrl, freshStatus = fresh)).also { it.mediaOwner = ManagedMedia.owner(account) }
        }
    }

    /** The user explicitly confirmed opening the official account. No local trial grant. */
    suspend fun activate(): ModelServiceStatus = SolModelStatus.serialized(account) {
        val result = wire.status(request(wire.activateUrl, "{}")) ?: throw ModelServiceDenied()
        if (!result.linked) throw ModelServiceUnavailable()
        result.also { it.mediaOwner = ManagedMedia.owner(account) }
    }

    fun selection(status: ModelServiceStatus, id: String = wire.MODEL): ModelServiceSelection {
        requireCurrent()
        val offer = status.selectableModel(id)
        return ModelServiceSelection(account.uid, account.loggedInAtMs, offer.id, offer.displayName)
    }

    /** The destination is server-selected. Do not pass either auth credential to the browser. */
    suspend fun openPortal(page: ModelPortalPage, status: ModelServiceStatus, open: (String) -> Unit) {
        requireCurrent()
        if (!status.allows(page)) throw ModelServiceDenied()
        val launch = ModelPortalLaunch.parse(request(wire.portalUrl, wire.portalBody(page)))
        currentCoroutineContext().ensureActive()
        launch.consume(::current, open)
    }

    private companion object {
        // Separate chat and media catalogs each allow up to 128 entries.
        const val MAX_JSON = 128L * 1024L
    }
}
