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
    fun snapshot(choice: ModelServiceSelection? = null) = snapshotFor(choice?.cliModel ?: Service.CLI_MODEL)

    private fun snapshotFor(cliModel: String) = SolMeshClient.PrimaryRouteSnapshot(
        baseUrl = Service.chatUrl.toString().removeSuffix("/chat/completions"),
        apiKey = "", model = cliModel, protocol = "openai_chat",
        suppressCloudFallback = true,
    )

    // Keep selection bound to this login. Billing belongs exclusively to Sub2.
    fun profile(choice: ModelServiceSelection): String =
        "${Service.PROFILE_ID}:${System.identityHashCode(choice)}"
    fun isManaged(route: SelectedBuilderRoute): Boolean =
        route.candidate.profileId.startsWith(Service.PROFILE_ID + ":") &&
            route.candidate.modelId == route.routeSnapshot.model &&
            Service.wireModel(route.routeSnapshot.model) != null &&
            route.routeSnapshot == snapshotFor(route.routeSnapshot.model)

    fun matches(route: SelectedBuilderRoute, choice: ModelServiceSelection): Boolean =
        route.candidate.profileId == profile(choice) && isManaged(route) &&
            route.routeSnapshot.model == choice.cliModel && Service.wireModel(choice.cliModel) == choice.model

    // Only the capability classifier sees the model family without the public alias prefix.
    fun capabilityModel(route: SelectedBuilderRoute): String =
        if (isManaged(route)) route.routeSnapshot.model.removePrefix("go-") else route.routeSnapshot.model

    fun bind(app: SolNextApp, selected: SelectedBuilderRoute): ModelServiceSelection? {
        if (!isManaged(selected)) return null
        return checkNotNull(app.activeManagedModel()?.takeIf { matches(selected, it) && it.isCurrent(app) }) {
            "账号或价格已变化，请重新确认模型服务"
        }
    }
    // Older CLI requests used the undated Flash name. Accept only that exact legacy alias
    // at the codec boundary. Route and ticket binding still require the current selection.
    fun wireModel(cliModel: String): String =
        if (cliModel == "deepseek-v4.1-flash") Service.MODEL else requireNotNull(Service.wireModel(cliModel))

    // Count bytes with the actual model alias and streaming flag used by the account service.
    fun bindService(chat: JsonObject, cliModel: String): JsonObject {
        val model = wireModel(cliModel)
        return JsonObject(chat + mapOf("model" to JsonPrimitive(model), "stream" to JsonPrimitive(true)))
    }

    fun payload(request: JsonObject, effort: String, cliModel: String = Service.CLI_MODEL): JsonObject =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(
            request, cliModel, effort, managed = true,
        )
}
