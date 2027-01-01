// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import kotlinx.serialization.json.*
import okhttp3.Response
import java.io.IOException

/** Plans one stateless request. Never pass a built HTTP request, provider state or a key to another adapter. */
internal object CcSwitchChatFailover {
    class RejectedBeforeStream : IOException()

    fun eligible(request: JsonObject): Boolean {
        if (listOf("previous_response_id", "conversation", "prompt", "background", "store", "mcp_servers", "attachments",
                "plugins", "actions", "web_search_options", "tool_outputs", "payment", "billing").any {
                request[it] != null && request[it] != JsonNull && request[it] != JsonPrimitive(false)
            }) return false
        // Hosted tools can carry provider-specific state and credentials.
        val tools = request["tools"]
        if (tools != null && (tools !is JsonArray || tools.any {
                (it as? JsonObject)?.get("type") !in setOf(JsonPrimitive("function"), JsonPrimitive("custom"))
            })) return false
        val input = request["input"]
        if (input is JsonPrimitive) return input.isString && input.content.isNotBlank()
        if (input !is JsonArray || input.isEmpty()) return false
        var user = false
        for (element in input) {
            val row = element as? JsonObject ?: return false
            if (row["type"] != null && row["type"] != JsonPrimitive("message")) return false
            when ((row["role"] as? JsonPrimitive)?.contentOrNull) {
                "user" -> user = true
                "system", "developer" -> Unit
                else -> return false
            }
            val content = row["content"]
            if (content is JsonPrimitive && content.isString) continue
            if (content !is JsonArray || content.any {
                    (it as? JsonObject)?.get("type") != JsonPrimitive("input_text")
                }) return false
        }
        return user
    }

    fun matches(p: ProviderProfile, route: PrimaryRouteSnapshot): Boolean =
        p.baseUrl.trim() == route.baseUrl && p.apiKey.trim() == route.apiKey &&
            p.chatModel.trim() == route.model && p.protocol == route.protocol

    private fun cloudChat(p: ProviderProfile): Boolean =
        !p.builtInRelay && p.apiKey.isNotBlank() && p.chatModel.isNotBlank() &&
            p.category in setOf("chat", "all", "") && p.baseUrl.startsWith("https://", true) &&
            !SolCcSwitchStore.isLocalEndpoint(p.baseUrl) && !OfficialCodex.apiEndpoint(p.baseUrl) &&
            !SolCcSwitchStore.isPlaceholderEndpoint(p.baseUrl) &&
            SolProviderGateway.isAllowedDeepSeekModel(p.chatModel, p.baseUrl)

    fun backups(state: CcSwitchState, primary: PrimaryRouteSnapshot): List<ProviderProfile> {
        if (!state.failoverEnabled || state.routingMode != "failover" ||
            primary.allowKeylessLocal || primary.isBuiltInCharity) return emptyList()
        val active = state.profiles.firstOrNull { it.id == state.activeChatProfileId } ?: return emptyList()
        if (!matches(active, primary) || !cloudChat(active)) return emptyList()
        val seen = hashSetOf(ChatEndpoint(primary, false))
        return state.profiles.asSequence()
            .filter { it.id != active.id && it.inFailoverQueue && cloudChat(it) }
            .sortedWith(compareBy({ it.status == "degraded" }, { it.failoverPriority }))
            .filter { seen.add(ChatEndpoint(snapshot(it), false)) }
            .take(3).toList()
    }

    fun snapshot(p: ProviderProfile) = PrimaryRouteSnapshot(
        p.baseUrl.trim(), p.apiKey.trim(), p.chatModel.trim(), p.protocol, suppressCloudFallback = true,
    )

    // Only a structurally explicit non-dispatch can move a 403/429 to the user's
    // configured backup queue. Never infer permission from free-form messages.
    private fun rejectedBeforeDispatch(response: Response): Boolean {
        val raw = ResponsesRelayPolicy.boundedErrorText(response) ?: return false
        val root = runCatching { ChatCompletionValidation.requireArguments(raw) }.getOrNull() ?: return false
        if (root.keys != setOf("error")) return false
        val error = root["error"] as? JsonObject ?: return false
        val code = (error["code"] as? JsonPrimitive)?.takeIf { it.isString } ?: return false
        val allowed = when (response.code) {
            403 -> code.content in setOf("model_not_found", "insufficient_quota")
            429 -> code.content in MobileModelRecovery.rateLimits
            else -> false
        }
        return allowed && error["submitted"] == JsonPrimitive(false) && error.all { (key, value) ->
                when (key) {
                    "code", "submitted" -> true
                    "type" -> value == code
                    "accepted", "dispatched", "charged", "sent" -> value == JsonPrimitive(false)
                    "retryable" -> value == JsonPrimitive(true)
                    else -> false
                }
            }
    }

    /** Called before any response bytes reach the downstream socket. No timeout/5xx/stream replay. */
    fun checkRejection(response: Response, hasNext: Boolean): Response {
        if (!hasNext || (response.code != 403 && response.code != 429) ||
            !ResponsesRelayPolicy.canNegotiate(response) || !MobileModelRecovery.hasRefusalEnvelope(response)) return response
        val checked = ResponsesRelayPolicy.probeOnce(response)
        if (rejectedBeforeDispatch(checked)) {
            checked.close()
            throw RejectedBeforeStream()
        }
        return checked
    }
}
