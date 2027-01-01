// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ModelServiceModel
import ai.sol.next.auth.SolModelServiceProtocol
import java.math.RoundingMode

internal enum class ManagedModelOrder { CAPABILITY, RECOMMENDED, INPUT, OUTPUT }

internal enum class ManagedFamily(val label: String) {
    GPT("GPT"), CLAUDE("Claude"), GROK("Grok"), DEEPSEEK("DeepSeek"), GLM("GLM"),
    GEMINI("Gemini"), QWEN("Qwen"), KIMI("Kimi"), OTHER(""),
}

private val featured = listOf(ManagedFamily.GPT, ManagedFamily.CLAUDE, ManagedFamily.GROK)

internal val ModelServiceModel.family: ManagedFamily
    get() = ManagedFamily.entries.firstOrNull {
        it != ManagedFamily.OTHER && displayName.contains(it.label, ignoreCase = true)
    } ?: ManagedFamily.OTHER

internal val ModelServiceModel.hasRates: Boolean
    get() = inputUsdPerMillion != null && outputUsdPerMillion != null

/** Only the original offer on older servers can be selected without a published price. */
internal val ModelServiceModel.canChoose: Boolean
    get() = available && (hasRates || id == SolModelServiceProtocol.MODEL)

// A promotion can only preview a quoted, enabled model in the current account's catalog.
internal fun List<ModelServiceModel>.featuredAstra() = singleOrNull { it.id == "go-gpt-6.3-astra" }
    ?.takeIf { it.canChoose && it.hasRates && it.displayName.equals("GPT-6.3 Astra", ignoreCase = true) }

// The static sidebar copy quotes this exact pair. A price update hides the offer.
internal fun ModelServiceModel.matchesAstraPromotion() =
    id == "go-gpt-6.3-astra" && available &&
        inputUsdPerMillion?.toBigDecimalOrNull()?.compareTo("0.2016".toBigDecimal()) == 0 &&
        outputUsdPerMillion?.toBigDecimalOrNull()?.compareTo("1.008".toBigDecimal()) == 0

/** A missing explicit or current choice needs another user action, never a substitute. */
internal fun List<ModelServiceModel>.previewModel(draftId: String?, activeId: String?): ModelServiceModel? {
    val requested = draftId ?: activeId
    if (requested != null) return singleOrNull { it.id == requested }
    featuredAstra()?.let { return it }
    // The first family in the featured order wins. Don't sort an entire catalog on recomposition.
    var result: ModelServiceModel? = null
    var bestFamily = ManagedFamily.OTHER
    for (model in this) {
        if (!model.canChoose) continue
        val family = model.family
        if (result == null || family < bestFamily ||
            (family == bestFamily && model.recommended && !result.recommended)) {
            result = model
            bestFamily = family
        }
    }
    return result
}

/** Compare the offer the user saw with a fresh authenticated response, including cached input. */
internal fun List<ModelServiceModel>.stillOffers(confirmed: ModelServiceModel): Boolean {
    val current = singleOrNull { it.id == confirmed.id } ?: return false
    return confirmed.canChoose && current.canChoose && current.displayName == confirmed.displayName &&
        current.inputUsdPerMillion == confirmed.inputUsdPerMillion &&
        current.outputUsdPerMillion == confirmed.outputUsdPerMillion &&
        current.cachedUsdPerMillion == confirmed.cachedUsdPerMillion &&
        current.officialInputUsdPerMillion == confirmed.officialInputUsdPerMillion &&
        current.officialOutputUsdPerMillion == confirmed.officialOutputUsdPerMillion
}

internal fun List<ModelServiceModel>.modelResults(
    query: String, order: ManagedModelOrder, family: ManagedFamily? = null,
): List<ModelServiceModel> {
    val words = query.trim().split(Regex("\\s+"))
    val matches = filter { model ->
        (family == null || model.family == family) &&
            words.all { model.displayName.contains(it, ignoreCase = true) || model.id.contains(it, ignoreCase = true) }
    }
    if (order == ManagedModelOrder.CAPABILITY) return matches.rankedByCapability()
    // Preserve service order for ties and keep unquoted items below quoted ones when sorting by price.
    val usableFirst = compareByDescending<ModelServiceModel> { it.canChoose }
    if (order == ManagedModelOrder.RECOMMENDED) {
        val ranked = matches.sortedWith(usableFirst.thenByDescending { it.id == "go-gpt-6.3-astra" }.thenBy { it.family }.thenByDescending { it.recommended })
        val leaders = featured.mapNotNull { group -> ranked.firstOrNull { it.canChoose && it.family == group } }
        return leaders + ranked.filterNot { it in leaders }
    }
    fun price(model: ModelServiceModel) = when (order) {
        ManagedModelOrder.INPUT -> model.inputUsdPerMillion
        else -> model.outputUsdPerMillion
    }?.toBigDecimalOrNull()
    return matches.sortedWith(usableFirst.thenBy { price(it) == null }.thenBy { price(it) })
}

/** Positive direction means a lower service price. Preserve the sign of sub-0.1% differences. */
internal data class ManagedRateDelta(val direction: Int, val magnitude: String)

private fun rateDelta(ours: String?, standard: String?): ManagedRateDelta? {
    val actual = ours?.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 } ?: return null
    val reference = standard?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return null
    val difference = reference - actual
    val magnitude = difference.abs().movePointRight(2).divide(reference, 1, RoundingMode.DOWN)
    return ManagedRateDelta(difference.signum(), magnitude.stripTrailingZeros().toPlainString())
}

internal data class ManagedRateComparison(val input: ManagedRateDelta, val output: ManagedRateDelta)

/** Never infer an official price from the model's name, cached rate or a different rate tier. */
internal fun ModelServiceModel.rateComparison(): ManagedRateComparison? {
    if (!available) return null
    val input = rateDelta(inputUsdPerMillion, officialInputUsdPerMillion) ?: return null
    val output = rateDelta(outputUsdPerMillion, officialOutputUsdPerMillion) ?: return null
    return ManagedRateComparison(input, output)
}
