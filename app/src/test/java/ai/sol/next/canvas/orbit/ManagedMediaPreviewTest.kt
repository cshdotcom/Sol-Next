// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ManagedMediaModel
import org.junit.Assert.*
import org.junit.Test

class ManagedMediaPreviewTest {
    private fun media(slot: String, unit: String) = ManagedMediaModel(
        "go-demo-$slot", "Demo", slot, true, true, unit, "0.125",
    )
    private val image = media("image", "image")
    private val video = media("video", "second")
    private val asr = media("transcription", "minute")
    private val tts = media("speech", "character")
    private val offers = listOf(tts, asr, video, image).associateBy { it.capability }

    @Test fun oneChatConfirmationFillsOnlyUnassignedCapabilities() {
        val manual = setOf("video", "speech")
        val shown = ManagedMediaPreview(offers, manual, emptyMap())
        assertNull(shown.forChat(false))
        val proposal = requireNotNull(shown.forChat(true))
        val verified = ManagedMediaPreview(offers, manual, emptyMap(), offers.values.reversed())
        val accepted = mapOf("image" to image, "transcription" to asr)
        assertEquals(accepted, proposal.revalidatedForChat(verified))
        assertNull(ManagedMediaPreview(offers, manual, accepted).forChat(true))
        assertNull(ManagedMediaPreview(offers, offers.keys, emptyMap()).forChat(true))
        assertNull(ManagedMediaPreview(emptyMap(), emptySet(), emptyMap()).forChat(true))
    }

    @Test fun chatConfirmationDoesNotSilentlyChangePricesOrReplaceAnotherChoice() {
        val shown = ManagedMediaPreview(offers, emptySet(), emptyMap())
        val proposal = requireNotNull(shown.forChat(true))
        fun fresh(models: Map<String, ManagedMediaModel> = offers, manual: Set<String> = emptySet(),
                  saved: Map<String, ManagedMediaModel> = emptyMap()) = ManagedMediaPreview(models, manual, saved)
        assertNull(proposal.revalidatedForChat(fresh(offers + ("image" to image.copy(priceUsd = "0.5")))))
        assertNull(proposal.revalidatedForChat(fresh(offers + ("speech" to tts.copy(id = "go-another")))))
        assertNull(proposal.revalidatedForChat(fresh(offers - "video")))
        assertNull(proposal.revalidatedForChat(fresh(manual = setOf("transcription"))))
        assertNull(proposal.revalidatedForChat(fresh(saved = mapOf("speech" to tts))))
    }

    @Test fun listsAvailableMediaOnlyAndManualOverridesAreNeverAuthorized() {
        val preview = ManagedMediaPreview(offers + ("video" to video.copy(available = false)),
            setOf("transcription", "image"), emptyMap())
        assertEquals(listOf("image", "transcription", "speech"), preview.offered.keys.toList())
        assertEquals(mapOf("speech" to tts), preview.automatic)
        assertTrue(preview.needsConsent)
        assertFalse(preview.canDisable)
        assertFalse(ManagedMediaPreview(offers, offers.keys, emptyMap()).needsConsent)
    }

    @Test fun missingCatalogAndUnsupportedSlotsDoNotOfferAnyAutomaticConfiguration() {
        val preview = ManagedMediaPreview(emptyMap(), emptySet(), emptyMap())
        assertTrue(preview.offered.isEmpty())
        assertFalse(preview.needsConsent)
        assertFalse(preview.canDisable)
        assertFalse(preview.sameSelectionAs(preview))
        val invalid = ManagedMediaPreview(mapOf(
            "image" to image.copy(priceUsd = "unknown"), "video" to video.copy(unit = "batch"),
            "speech" to asr, "music" to tts,
        ), emptySet(), emptyMap())
        assertTrue(invalid.offered.isEmpty())
    }

    @Test fun revalidationRejectsChangedModelPriceUnitOrManualSelection() {
        val old = ManagedMediaPreview(offers, emptySet(), emptyMap())
        fun updated(model: ManagedMediaModel) = ManagedMediaPreview(
            offers + (model.capability to model), emptySet(), emptyMap(),
        )
        assertTrue(old.sameSelectionAs(updated(image)))
        assertFalse(old.sameSelectionAs(updated(image.copy(id = "go-new"))))
        assertFalse(old.sameSelectionAs(updated(asr.copy(unit = "second"))))
        assertFalse(old.sameSelectionAs(updated(tts.copy(priceUsd = "1.5"))))
        assertFalse(old.sameSelectionAs(updated(video.copy(available = false))))
        assertFalse(old.sameSelectionAs(ManagedMediaPreview(offers, setOf("video"), emptyMap())))
        assertFalse(old.sameSelectionAs(ManagedMediaPreview(offers, emptySet(), offers)))
    }

    @Test fun previouslyEnabledMediaCanBeTurnedOffEvenWhenUnavailableOrOverridden() {
        val hidden = ManagedMediaPreview(emptyMap(), emptySet(), offers)
        assertTrue(hidden.canDisable)
        assertEquals(0, hidden.activeCount)
        assertFalse(hidden.needsConsent)
        val override = ManagedMediaPreview(offers, setOf("speech", "video"), offers)
        assertEquals(2, override.activeCount)
        assertTrue(override.canDisable)
        assertFalse(override.needsConsent)
    }

    @Test fun savedAlternativeSurvivesReorderingAndDraftCanChangeItWithoutReassigningOtherSlots() {
        val other = image.copy(id = "go-other-image", recommended = false, priceUsd = "0.75")
        val catalog = listOf(other, video, image)
        val defaults = mapOf("image" to image, "video" to video)
        val configured = mapOf("image" to other, "video" to video)
        val existing = ManagedMediaPreview(defaults, emptySet(), configured, catalog)
        assertEquals(other, existing.automatic["image"])
        assertFalse(existing.needsConsent)
        val draft = ManagedMediaPreview(defaults, emptySet(), configured, catalog, mapOf("image" to image.id))
        assertEquals(defaults, draft.automatic)
        assertTrue(draft.needsConsent)
        assertFalse(existing.sameSelectionAs(draft))
        assertTrue(existing.sameSelectionAs(ManagedMediaPreview(defaults, emptySet(), configured, catalog.reversed())))
        val manual = ManagedMediaPreview(defaults, setOf("image"), configured, catalog, mapOf("image" to image.id))
        assertEquals(mapOf("video" to video), manual.automatic)
        assertEquals(2, manual.options["image"]?.size)
    }

    @Test fun pausedCatalogEntriesRemainVisibleButCannotBeAuthorizedEvenAsDrafts() {
        val paused = video.copy(id = "go-disabled-video", available = false, priceUsd = "0")
        val allPaused = ManagedMediaPreview(emptyMap(), emptySet(), emptyMap(), listOf(paused))
        assertEquals(listOf(paused), allPaused.options["video"])
        assertTrue(allPaused.automatic.isEmpty())
        assertFalse(allPaused.needsConsent)
        val defaults = mapOf("video" to video)
        val catalog = listOf(paused, video)
        val draft = ManagedMediaPreview(defaults, emptySet(), emptyMap(), catalog, mapOf("video" to paused.id))
        assertEquals(listOf(video, paused), draft.options["video"])
        assertEquals(video, draft.automatic["video"])
        assertFalse(draft.sameSelectionAs(allPaused))
    }
}
