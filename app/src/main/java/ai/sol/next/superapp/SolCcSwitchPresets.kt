// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.BuildConfig
import android.content.Context
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Read-only choices. Selecting a preset must never transfer credentials between providers. */
internal object SolCcSwitchPresets {
    @Serializable
    data class Preset(
        val name: String,
        val kind: String,
        val baseUrl: String,
        val protocol: String,
        val model: String,
        /** CC Switch applications that declare this exact endpoint and model combination. */
        val sourceClients: List<String> = emptyList(),
        /** Provider-level search terms from CC Switch's pinned provider alias catalog. */
        val searchAliases: List<String> = emptyList(),
        /** Model display aliases declared by the provider's source preset. */
        val modelAliases: List<String> = emptyList(),
        /** Public capability and size facts declared alongside the source model preset. */
        val modelMetadata: ModelMetadata = ModelMetadata(),
    )

    @Serializable
    data class ModelMetadata(
        val contextWindow: Int? = null,
        val maxOutputTokens: Int? = null,
        val reasoning: Boolean? = null,
        val inputModalities: List<String> = emptyList(),
        val outputModalities: List<String> = emptyList(),
        val reasoningEfforts: List<String> = emptyList(),
    )

    private const val ASSET = "solnext-models/cc-switch-presets.json"
    @Volatile private var cached: List<Preset>? = null

    fun load(context: Context): List<Preset> {
        if (!BuildConfig.SOL_CODEX_MOBILE) return emptyList()
        return cached ?: synchronized(this) {
            cached ?: read(context).also { cached = it }
        }
    }

    private fun read(context: Context): List<Preset> = try {
        context.assets.open(ASSET).bufferedReader().use { decode(it.readText()) }
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    internal fun decode(text: String): List<Preset> = Json.decodeFromString(text)
}
