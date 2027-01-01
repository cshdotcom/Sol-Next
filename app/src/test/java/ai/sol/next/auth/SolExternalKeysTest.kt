// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Synthetic protocol checks only. Never open a socket or obtain an application session. */
class SolExternalKeysTest {
    private val wire = SolExternalKeys
    private val id = "ab".repeat(16)
    private val secret = "sk-go-" + "1a".repeat(32)
    private val label = "工作电脑"
    private val created = 1_800_000_000_000L
    private val entry = buildJsonObject {
        put("id", id)
        put("name", label)
        put("suffix", secret.takeLast(6))
        put("created_at_ms", created)
    }
    private val issued = entry.change("key", JsonPrimitive(secret))
    private val listing = buildJsonObject {
        put("eligible", true)
        put("limit", 5)
        put("keys", JsonArray(listOf(entry)))
        put("base_url", "https://api.solnext.app/v1")
        put("model", "deepseek-v4.1-flash")
    }

    private fun JsonObject.change(key: String, value: JsonElement) = JsonObject(this + (key to value))

    private fun unavailable(action: () -> Unit) {
        val failure = assertThrows(ModelServiceUnavailable::class.java) { action() }
        assertNull(failure.cause)
        assertFalse(failure.toString().contains(secret))
    }

    private fun mutation(req: Request): JsonObject {
        val body = requireNotNull(req.body)
        assertEquals("POST", req.method)
        assertTrue(body.isOneShot())
        assertEquals("application/json", body.contentType().toString())
        val bytes = Buffer()
        body.writeTo(bytes)
        assertEquals(body.contentLength(), bytes.size)
        return Json.parseToJsonElement(bytes.readUtf8()).jsonObject
    }

    @Test fun dedicatedEndpointNeverPutsCredentialsInARequestOrTheUrl() {
        val list = wire.request(ExternalKeyAction.LIST)
        val create = wire.request(ExternalKeyAction.CREATE, "  $label  ")
        val revoke = wire.request(ExternalKeyAction.REVOKE, id)
        for (req in listOf(list, create, revoke)) {
            assertEquals("https://api.solnext.app/v1/models-service/external-keys", req.url.toString())
            assertNull(req.header("Authorization"))
            assertNull(req.header("Cookie"))
            assertEquals("no-store", req.header("Cache-Control"))
            assertEquals("application/json", req.header("Accept"))
            assertFalse(req.toString().contains(label))
        }
        assertEquals("GET", list.method)
        assertEquals("2", list.header("X-Codex-Go-Keys"))
        assertEquals("0", list.header("X-Codex-Go-Keys-Page"))
        for (request in listOf(create, revoke)) {
            assertNull(request.header("X-Codex-Go-Keys"))
            assertNull(request.header("X-Codex-Go-Keys-Page"))
        }
        assertNull(list.body)
        val data = mutation(create)
        assertEquals(setOf("action", "name", "request_id"), data.keys)
        assertEquals(JsonPrimitive("create"), data["action"])
        assertEquals(JsonPrimitive(label), data["name"])
        assertTrue(Regex("[0-9a-f]{32}").matches(data.getValue("request_id").jsonPrimitive.content))
        assertNotEquals(data["request_id"], mutation(wire.request(ExternalKeyAction.CREATE, label))["request_id"])
        assertEquals(buildJsonObject { put("action", "revoke"); put("id", id) }, mutation(revoke))
    }

    @Test fun requestValidationCountsUnicodeCharactersAndEscapesNamesAsJson() {
        val name = "📱".repeat(32)
        for (valid in listOf(name, "a", "主机 \"A\" \\ Linux")) {
            val body = mutation(wire.request(ExternalKeyAction.CREATE, " $valid "))
            assertEquals(JsonPrimitive(valid), body["name"])
            assertEquals(3, body.size)
        }
        for (invalid in listOf("", "  ", name + "x", "a\nb", "a\u0000b", "a\u007fb", "\uD800", secret)) {
            val failure = assertThrows(ExternalKeyInvalid::class.java) {
                wire.request(ExternalKeyAction.CREATE, invalid)
            }
            assertFalse(failure.toString().contains(secret))
        }
        for (invalid in listOf("", id.uppercase(), id.drop(1), id + "0", "../$id", id + "\n", secret)) {
            assertThrows(ExternalKeyInvalid::class.java) { wire.request(ExternalKeyAction.REVOKE, invalid) }
        }
        assertThrows(ExternalKeyInvalid::class.java) { wire.request(ExternalKeyAction.LIST, id) }
    }

    @Test fun listingKeepsRevocationMetadataWhenPaymentEligibilityLapses() {
        for (eligible in listOf(true, false)) {
            val result = wire.listing(listing.change("eligible", JsonPrimitive(eligible)))
            assertEquals(eligible, result.eligible)
            assertEquals(5, result.limit)
            assertEquals("https://api.solnext.app/v1", result.baseUrl)
            assertEquals("deepseek-v4.1-flash", result.model)
            val info = result.keys.single()
            assertEquals(label, info.name)
            assertEquals(id, info.id)
            assertEquals(secret.takeLast(6), info.suffix)
            assertEquals(created, info.createdAtMs)
            for (value in listOf(result, info)) {
                assertFalse(value.toString().contains(id))
                assertFalse(value.toString().contains(label))
            }
        }
        assertTrue(wire.listing(listing.change("keys", JsonArray(emptyList()))).keys.isEmpty())
    }

    @Test fun listsRejectAlternateDestinationsUnexpectedSecretsAndDuplicateOrExcessEntries() {
        for (url in listOf(
            "http://api.solnext.app/v1", "https://api.solnext.app.invalid/v1",
            "https://api.solnext.app@untrusted.invalid/v1", "https://api.solnext.app/v1?x=$secret",
            "https://api.solnext.app/v1/../v1", "https://api.solnext.app:443/v1",
        )) unavailable { wire.listing(listing.change("base_url", JsonPrimitive(url))) }
        for (bad in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonNull)) {
            unavailable { wire.listing(listing.change("eligible", bad)) }
        }
        for (bad in listOf(JsonPrimitive("5"), JsonPrimitive(6), JsonPrimitive(5.0), JsonNull)) {
            unavailable { wire.listing(listing.change("limit", bad)) }
        }
        for (field in listing.keys) unavailable { wire.listing(JsonObject(listing - field)) }
        unavailable { wire.listing(listing.change("key", JsonPrimitive(secret))) }
        unavailable { wire.listing(listing.change("model", JsonPrimitive("go-assistant"))) }
        val six = List(6) { entry.change("id", JsonPrimitive(it.toString().repeat(32))) }
        assertEquals(5, wire.listing(listing.change("keys", JsonArray(six.take(5)))).keys.size)
        for (invalid in listOf(JsonNull, JsonArray(listOf(issued)), JsonArray(listOf(entry, entry)), JsonArray(six))) {
            unavailable { wire.listing(listing.change("keys", invalid)) }
        }
    }

    private fun model(capability: String, id: String = "go-demo") = buildJsonObject {
        put("id", id)
        put("display_name", "Demo 2.0")
        put("recommended", capability == "chat")
        put("capability", capability)
    }

    private fun page(size: Int) = listing
        .change("model", JsonPrimitive("go-demo"))
        .change("models", JsonArray(listOf("chat", "image", "video", "speech", "transcription").map { model(it) }))
        .change("limit", JsonNull)
        .change("keys", JsonArray(List(size) { entry.change("id", JsonPrimitive(it.toString(16).padStart(32, '0'))) }))

    @Test fun versionTwoUsesTheServerCatalogAndSupportsMoreThanFiveKeys() {
        val reply = wire.listing(page(130))
        assertEquals(130, reply.total)
        assertNull(reply.limit)
        assertFalse(reply.atLimit)
        assertFalse(reply.hasNext)
        assertEquals("go-demo", reply.model)
        assertEquals(5, reply.models.size)
        assertEquals("Demo 2.0", reply.models.first().displayName)
        assertTrue(reply.models.first().recommended)
        assertFalse(reply.models.last().recommended)
        val expired = wire.listing(page(13).change("eligible", JsonPrimitive(false)))
        assertFalse(expired.eligible)
        assertEquals(13, expired.keys.size)
    }

    @Test fun keyPagesUseAnOffsetHeaderAndValidateTheirSize() {
        val request = wire.request(ExternalKeyAction.LIST, offset = 100)
        assertEquals("100", request.header("X-Codex-Go-Keys-Page"))
        assertNull(request.url.query)
        for (offset in listOf(-100, 1, 99)) {
            assertThrows(ExternalKeyInvalid::class.java) { wire.request(ExternalKeyAction.LIST, offset = offset) }
        }
        assertThrows(ExternalKeyInvalid::class.java) { wire.request(ExternalKeyAction.REVOKE, id, 100) }
        val total = JsonPrimitive(103)
        assertTrue(wire.listing(page(100).change("total", total)).hasNext)
        val tail = wire.listing(page(3).change("total", total), 100)
        assertEquals(100, tail.offset)
        assertEquals(103, tail.total)
        assertFalse(tail.hasNext)
        val empty = wire.listing(page(0).change("total", JsonPrimitive(100)), 100)
        assertTrue(empty.keys.isEmpty())
        unavailable { wire.listing(page(4).change("total", total), 100) }
        unavailable { wire.listing(page(0).change("total", JsonPrimitive("0"))) }
        unavailable { wire.listing(page(0).change("total", JsonPrimitive(-1))) }
        unavailable { wire.listing(page(0), 100) }
    }

    @Test fun versionTwoRejectsUnexpectedSecretsMalformedCatalogsAndDuplicateIdsPerCapability() {
        val data = page(1)
        val chat = model("chat")
        for (bad in listOf(
            chat, model("unknown"), model("image", secret),
            chat.change("key", JsonPrimitive(secret)),
            chat.change("recommended", JsonPrimitive("true")),
            chat.change("display_name", JsonPrimitive("secret\ntext")),
            chat.change("display_name", JsonPrimitive(secret)),
        )) unavailable { wire.listing(data.change("models", JsonArray(listOf(chat, bad)))) }
        unavailable { wire.listing(data.change("models", JsonArray(listOf(model("image"))))) }
        unavailable { wire.listing(data.change("limit", JsonPrimitive(5))) }
        unavailable { wire.listing(data.change("base_url", JsonPrimitive("https://untrusted.invalid/v1"))) }
        unavailable { wire.listing(data.change("keys", JsonArray(listOf(issued)))) }
        unavailable { wire.listing(data.change("keys", JsonArray(listOf(entry, entry)))) }
    }

    @Test fun badMetadataFailsClosedOnListAndCreateWithoutEchoingData() {
        val malformed = listOf(
            entry.change("name", JsonPrimitive(" ")),
            entry.change("name", JsonPrimitive("a\nb")),
            entry.change("name", JsonPrimitive("a".repeat(33))),
            entry.change("id", JsonPrimitive(id.uppercase())),
            entry.change("id", JsonPrimitive(id + "a")),
            entry.change("suffix", JsonPrimitive("12345")),
            entry.change("suffix", JsonPrimitive("ABCDEF")),
            entry.change("created_at_ms", JsonPrimitive(created.toString())),
            entry.change("created_at_ms", JsonPrimitive(0)),
            entry.change("created_at_ms", JsonPrimitive(1.25)),
            entry.change("created_at_ms", Json.parseToJsonElement("9223372036854775808")),
        ) + entry.keys.map { JsonObject(entry - it) }
        for (bad in malformed) {
            unavailable { wire.listing(listing.change("keys", JsonArray(listOf(bad)))) }
            unavailable { wire.issued(bad.change("key", JsonPrimitive(secret)), label) { true } }
        }
    }

    @Test fun issuanceBindsTheRequestedNameAndSuffixAndRejectsOtherCredentialTypes() {
        for (key in listOf(
            secret.dropLast(1), secret + "f", secret.uppercase(), secret + "\n",
            "sk-go-" + "a".repeat(64), "go_mt_" + "a".repeat(64), "go_web_" + "a".repeat(64),
        )) unavailable { wire.issued(issued.change("key", JsonPrimitive(key)), label) { true } }
        unavailable { wire.issued(entry, label) { true } }
        unavailable { wire.issued(issued, "another name") { true } }
        unavailable { wire.issued(issued.change("url", JsonPrimitive(secret)), label) { true } }
        assertThrows(ModelServiceDenied::class.java) { wire.issued(issued, label) { false } }
    }

    @Test fun closingOrChangingAccountsPermanentlyDisablesDisclosure() {
        var active = true
        val key = wire.issued(issued, " $label ") { active }
        assertTrue(key.key == secret)
        assertEquals(id, key.id)
        assertEquals(label, key.name)
        assertEquals(created, key.createdAtMs)
        assertEquals(secret.takeLast(6), key.suffix)
        assertFalse(key.toString().contains(secret))
        assertFalse(key.toString().contains(label))
        active = false
        assertThrows(ModelServiceDenied::class.java) { key.key }
        active = true
        unavailable { key.key }
        val other = wire.issued(issued, label) { true }
        other.close()
        other.close()
        unavailable { other.key }
    }

    @Test fun exactSuccessCodesAndRevocationAcknowledgementsAreRequired() {
        val create = ExternalKeyAction.CREATE
        val revoke = ExternalKeyAction.REVOKE
        val list = ExternalKeyAction.LIST
        list.checkStatus(200)
        create.checkStatus(201)
        revoke.checkStatus(200)
        unavailable { list.checkStatus(201) }
        unavailable { create.checkStatus(200) }
        unavailable { revoke.checkStatus(204) }
        for (action in ExternalKeyAction.entries) {
            for (code in listOf(401, 403)) {
                assertThrows(ModelServiceDenied::class.java) { action.checkStatus(code) }
            }
            for (code in listOf(302, 307, 408, 429, 500, 503)) unavailable { action.checkStatus(code) }
        }
        assertThrows(ExternalKeyInvalid::class.java) { create.checkStatus(400) }
        assertThrows(ExternalKeyConflict::class.java) { create.checkStatus(409) }
        assertThrows(ExternalKeyNotFound::class.java) { revoke.checkStatus(404) }
        unavailable { list.checkStatus(404) }
        val ok = buildJsonObject { put("revoked", true) }
        wire.revoked(ok)
        unavailable { wire.revoked(ok.change("key", JsonPrimitive(secret))) }
        unavailable { wire.revoked(buildJsonObject {}) }
        for (bad in listOf(JsonPrimitive(false), JsonPrimitive("true"), JsonPrimitive(1), JsonNull)) {
            unavailable { wire.revoked(ok.change("revoked", bad)) }
        }
    }
}
