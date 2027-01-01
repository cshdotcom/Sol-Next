// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ModelServiceModel
import ai.sol.next.canvas.orbit.ManagedCapabilityTier.*
import ai.sol.next.canvas.orbit.ManagedModality.*
import org.junit.Assert.*
import org.junit.Test

class ManagedModelRankingTest {
    private fun model(id: String, name: String) = ModelServiceModel(
        "go-$id", name, recommended = false, available = true,
        inputUsdPerMillion = "1", outputUsdPerMillion = "1",
    )

    private val astra = model("gpt-6.3-astra", "GPT-6.3 Astra")
    private val earlier = model("gpt-6.2-astra", "GPT-6.2 Astra")
    private val sol = model("gpt-6.2-sol", "GPT-6.2 Sol").copy(recommended = true)
    private val opus = model("claude-opus-5-5", "Claude Opus 5.5")
    private val flash = model("qwen3.8-flash", "Qwen 3.8 Flash")
    private val review = model("codex-auto-review", "Codex Auto Review")

    @Test fun capabilityOrderIsIndependentOfPriceAndPromotionAndPreservesSelection() {
        val costly = flash.copy(recommended = true, inputUsdPerMillion = "500", outputUsdPerMillion = "1000")
        val cheap = astra.copy(inputUsdPerMillion = "0", outputUsdPerMillion = "0")
        val rows = listOf(costly, sol, review, earlier, opus, cheap)
        val ranked = rows.rankedByCapability()
        assertEquals(listOf(cheap, opus, earlier, sol, review, costly), ranked)
        assertEquals(ranked, rows.reversed().rankedByCapability())
        assertEquals(ranked, ranked.rankedByCapability())
        assertSame(costly, rows.first())
        assertSame(cheap, ranked.featuredAstra())
        assertSame(earlier, ranked.previewModel(null, earlier.id))
        assertSame(sol, ranked.previewModel(sol.id, earlier.id))
    }

    @Test fun versionsWithinLinesAndSpecialistsHaveExplicitTiers() {
        val middle = model("claude-opus-5", "Claude Opus 5")
        val prior = model("claude-opus-4-8", "Claude Opus 4.8")
        val oldest = model("claude-opus-4-6", "Claude Opus 4.6")
        val rows = listOf(review, middle, flash, oldest, prior, opus).rankedByCapability()
        assertEquals(listOf(opus, middle, prior, oldest, review, flash), rows)
        assertEquals(listOf(FLAGSHIP, ADVANCED, STANDARD, STANDARD, SPECIALIST, LIGHT),
            rows.map { it.capabilityTier })
    }

    @Test fun disabledAndUnquotedStayBehindAvailableIncludingNewRoutes() {
        val disabled = astra.copy(available = false)
        val unquoted = opus.copy(inputUsdPerMillion = null)
        val newA = model("a", "New A")
        val newB = model("b", "New B")
        val rows = listOf(unquoted, newB, disabled, newA, flash).rankedByCapability()
        assertEquals(listOf(flash, newB, newA, disabled, unquoted), rows)
        assertEquals(ManagedCapabilities(), disabled.managedCapabilities())
        assertEquals(ManagedCapabilities(), unquoted.managedCapabilities())
        assertTrue(emptyList<ModelServiceModel>().rankedByCapability().isEmpty())
    }

    @Test fun routeIdentityCannotBeInferredFromNamesPrefixesOrSimilarIds() {
        for (other in listOf(
            astra.copy(id = astra.id + "-latest"), astra.copy(displayName = "New route"),
            model("gpt-6.3-sol", "GPT-6.3 Sol"), model("grok-imagine-video", "Grok Imagine Video"),
            model("unknown", "GPT-6.3 Astra"),
        )) {
            assertEquals(UNKNOWN, other.capabilityTier)
            assertEquals(ManagedCapabilities(), other.managedCapabilities())
        }
    }

    @Test fun verifiedChatAndToolsDoNotImplyMediaGeneration() {
        for (row in listOf(astra, earlier, sol, opus, flash, review)) {
            val capabilities = row.managedCapabilities()
            assertTrue(TEXT in capabilities.inputs)
            assertEquals(setOf(TEXT), capabilities.outputs)
            assertFalse(AUDIO in capabilities.inputs || VIDEO in capabilities.inputs)
            assertTrue(capabilities.toolsVerified)
        }
    }

    @Test fun imageInputIsVerifiedPerRouteAndNeverBecomesAnOutput() {
        val grok = model("grok-4.7", "Grok 4.7")
        for (row in listOf(grok, opus, flash)) {
            assertEquals(setOf(TEXT, IMAGE), row.managedCapabilities().inputs)
            assertEquals(setOf(TEXT), row.managedCapabilities().outputs)
        }
        assertEquals(ManagedCapabilities(), grok.copy(id = "go-grok-4.7-other").managedCapabilities())
        assertEquals(ManagedCapabilities(), opus.copy(available = false).managedCapabilities())
    }

    @Test fun legacyFlashTierAloneDoesNotCertifyAnyModality() {
        val legacy = model("assistant", "DeepSeek V4.1 Flash 1214")
        assertEquals(LIGHT, legacy.capabilityTier)
        assertEquals(ManagedCapabilities(), legacy.managedCapabilities())
    }
}
