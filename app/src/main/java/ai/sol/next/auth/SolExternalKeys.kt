// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.io.Closeable
import java.io.IOException
import java.security.SecureRandom
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString.Companion.toByteString

// These errors carry neither a response body nor a nested exception with credentials.
internal sealed class ExternalKeyFailure : IOException()
internal class ExternalKeyInvalid : ExternalKeyFailure()
internal class ExternalKeyConflict : ExternalKeyFailure()
internal class ExternalKeyNotFound : ExternalKeyFailure()

internal class ExternalKeyInfo(
    val id: String,
    val name: String,
    val suffix: String,
    val createdAtMs: Long,
)

internal class ExternalKeyList(
    val eligible: Boolean,
    val keys: List<ExternalKeyInfo>,
) {
    val limit get() = SolExternalKeys.LIMIT
    val baseUrl get() = SolExternalKeys.BASE_URL
    val model get() = SolExternalKeys.MODEL
}

/** Only the creation response contains a secret. Close when the disclosure UI is dismissed. */
internal class IssuedExternalKey internal constructor(
    info: ExternalKeyInfo,
    key: String,
    private val current: () -> Boolean,
) : Closeable {
    val id = info.id
    val name = info.name
    val suffix = info.suffix
    val createdAtMs = info.createdAtMs
    private var secret: CharArray? = key.toCharArray()

    val key: String
        @Synchronized get() {
            if (!current()) {
                close()
                throw ModelServiceDenied()
            }
            return String(secret ?: throw ModelServiceUnavailable())
        }

    @Synchronized override fun close() {
        secret?.fill('\u0000')
        secret = null
    }
}

internal enum class ExternalKeyAction(private val success: Int) {
    LIST(200), CREATE(201), REVOKE(200);

    fun checkStatus(code: Int) {
        when {
            code == success -> return
            code == 401 || code == 403 -> throw ModelServiceDenied()
            code == 409 && this == CREATE -> throw ExternalKeyConflict()
            code == 404 && this == REVOKE -> throw ExternalKeyNotFound()
            code == 400 && this != LIST -> throw ExternalKeyInvalid()
            else -> throw ModelServiceUnavailable()
        }
    }
}

/** Fixed account endpoint. Neither a third-party client URL nor an issued key is an input. */
internal object SolExternalKeys {
    const val LIMIT = 5
    const val BASE_URL = "https://api.solnext.app/v1"
    const val MODEL = "deepseek-v4.1-flash"
    private val url = "$BASE_URL/models-service/external-keys".toHttpUrl()
    private val random = SecureRandom()
    private val identifier = Regex("[a-f0-9]{32}")
    private val suffix = Regex("[a-f0-9]{6}")
    private val issuedKey = Regex("sk-go-[a-f0-9]{64}")
    private val timestamp = Regex("[1-9][0-9]{0,18}")
    private val infoFields = setOf("id", "name", "suffix", "created_at_ms")

    // Count Unicode scalar values as on the server. Do not silently replace broken UTF-16.
    private fun validName(value: String): Boolean =
        value.length in 1..64 && value.codePointCount(0, value.length) <= 32 &&
            value == value.trim() && value.none { it.isISOControl() } &&
            value.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == value

    private fun creationName(input: String): String {
        val name = input.trim()
        if (input.any { it.isISOControl() } || !validName(name)) throw ExternalKeyInvalid()
        return name
    }

    // isOneShot also prevents OkHttp follow-ups on HTTP 408/503. The transport permits one send.
    private class Mutation(body: JsonObject) : RequestBody() {
        private val bytes = body.toString().toByteArray(Charsets.UTF_8)
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    }

    fun request(action: ExternalKeyAction, argument: String = ""): Request {
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json").header("Cache-Control", "no-store")
        when (action) {
            ExternalKeyAction.LIST -> if (argument.isNotEmpty()) throw ExternalKeyInvalid()
            ExternalKeyAction.CREATE -> builder.post(Mutation(buildJsonObject {
                put("action", "create")
                put("name", creationName(argument))
                put("request_id", ByteArray(16).also(random::nextBytes).toByteString().hex())
            }))
            ExternalKeyAction.REVOKE -> {
                if (!identifier.matches(argument)) throw ExternalKeyInvalid()
                builder.post(Mutation(buildJsonObject {
                    put("action", "revoke")
                    put("id", argument)
                }))
            }
        }
        return builder.build()
    }

    private fun JsonObject.text(key: String): String =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ModelServiceUnavailable()

    private fun requireReply(valid: Boolean) {
        if (!valid) throw ModelServiceUnavailable()
    }

    private fun info(obj: JsonObject): ExternalKeyInfo {
        val id = obj.text("id")
        val name = obj.text("name")
        val tail = obj.text("suffix")
        val created = obj["created_at_ms"] as? JsonPrimitive ?: throw ModelServiceUnavailable()
        requireReply(identifier.matches(id) && validName(name) && suffix.matches(tail))
        requireReply(!created.isString && timestamp.matches(created.content))
        return ExternalKeyInfo(id, name, tail, created.longOrNull ?: throw ModelServiceUnavailable())
    }

    fun listing(obj: JsonObject): ExternalKeyList {
        requireReply(obj.keys == setOf("eligible", "limit", "keys", "base_url", "model"))
        requireReply(obj.text("base_url") == BASE_URL && obj.text("model") == MODEL)
        requireReply(obj["limit"] == JsonPrimitive(LIMIT))
        val eligible = when (obj["eligible"]) {
            JsonPrimitive(true) -> true
            JsonPrimitive(false) -> false
            else -> throw ModelServiceUnavailable()
        }
        val items = obj["keys"] as? JsonArray ?: throw ModelServiceUnavailable()
        requireReply(items.size <= LIMIT)
        val ids = HashSet<String>()
        val keys = items.map { element ->
            val item = element as? JsonObject ?: throw ModelServiceUnavailable()
            requireReply(item.keys == infoFields)
            info(item).also { requireReply(ids.add(it.id)) }
        }
        // A former customer must still be able to see and revoke existing credentials.
        return ExternalKeyList(eligible, keys)
    }

    fun issued(obj: JsonObject, requestedName: String, current: () -> Boolean): IssuedExternalKey {
        if (!current()) throw ModelServiceDenied()
        requireReply(obj.keys == infoFields + "key")
        val metadata = info(obj)
        val value = obj.text("key")
        requireReply(metadata.name == creationName(requestedName))
        requireReply(issuedKey.matches(value) && value.endsWith(metadata.suffix))
        return IssuedExternalKey(metadata, value, current)
    }

    fun revoked(obj: JsonObject) {
        requireReply(obj.keys == setOf("revoked") && obj["revoked"] == JsonPrimitive(true))
    }
}
