// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient
import kotlinx.serialization.json.*

/** Deliberately keyless. Only the account transport can obtain a model ticket. */
internal object ManagedChatRoute {
    fun snapshot() = SolMeshClient.PrimaryRouteSnapshot(
        baseUrl = Service.chatUrl.toString().removeSuffix("/chat/completions"),
        apiKey = "", model = Service.CLI_MODEL, protocol = "openai_chat",
        suppressCloudFallback = true,
    )

    // Keep selection bound to this login. Billing belongs exclusively to Sub2.
    fun profile(choice: ModelServiceSelection): String =
        "${Service.PROFILE_ID}:${System.identityHashCode(choice)}"
    fun isManaged(route: SelectedBuilderRoute): Boolean =
        route.candidate.profileId.startsWith(Service.PROFILE_ID + ":") &&
            route.routeSnapshot == snapshot()

    fun bind(app: SolNextApp, selected: SelectedBuilderRoute): ModelServiceSelection? {
        if (!isManaged(selected)) return null
        return checkNotNull(app.activeManagedModel()?.takeIf { profile(it) == selected.candidate.profileId && it.isCurrent(app) }) {
            "账号或价格已变化，请重新确认模型服务"
        }
    }
    // Count bytes with the actual model alias and streaming flag used by the account service.
    fun bindService(chat: JsonObject) =
        JsonObject(chat + mapOf("model" to JsonPrimitive(Service.MODEL), "stream" to JsonPrimitive(true)))

    fun payload(request: JsonObject, effort: String): JsonObject =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(
            ManagedContextBudget.prioritizeScreens(request), Service.CLI_MODEL, effort, managed = true,
        )
}
