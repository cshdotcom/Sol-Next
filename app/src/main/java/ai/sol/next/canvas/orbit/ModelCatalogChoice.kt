// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.CustomSetup
import ai.sol.next.superapp.ModelSetupAdvisor
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.superapp.SolModuleMatcher

/** A catalog read is sufficient to suggest an ID. It does not prove access or authorize a generation. */
internal object ModelCatalogChoice {
    fun choose(
        base: String,
        slot: String,
        models: List<String>,
        metadata: List<Gateway.ModelMetadata>,
    ): String? {
        val ids = Gateway.filterAllowedModels(models, base).map { Gateway.catalogId(it, base) }
            .distinct().filter(CustomSetup::validModel)
        if (ids.isEmpty()) return null
        val facts = metadata.associateBy { Gateway.catalogId(it.id, base) }
        val provider = ModelSetupAdvisor.Provider.entries.firstOrNull { it.baseUrl == base.trimEnd('/') }
        val ranked = when {
            slot !in setOf("chat", "agent") -> ids
            provider != null -> ModelSetupAdvisor.rank(provider, ids, metadata, "balanced")
            else -> CustomSetup.rankCatalog(base, ids, metadata)
        }
        if (slot == "chat") return ranked.firstOrNull()
        val candidates = ranked.mapIndexed { position, id ->
            ProviderProfile(
                id = id, name = id, kind = "custom", baseUrl = base, chatModel = id,
                failoverPriority = position, modelMetadata = listOfNotNull(facts[id]?.copy(id = id)),
            )
        }
        return SolModuleMatcher.best(candidates, slot, "")?.chatModel
    }
}
