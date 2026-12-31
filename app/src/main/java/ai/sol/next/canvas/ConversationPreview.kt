// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

/** One filtered list for the prompt, mounted preview and manual picker. */
internal data class ConversationPreview(
    val screens: List<MobileScreen>,
    val preferred: String?,
    val reveal: Pair<Long, String>?,
)

internal fun conversationPreview(
    screens: List<MobileScreen>,
    bound: String?,
    selected: String?,
    voice: String?,
    shared: String?,
    reveal: Pair<Long, String>?,
    slotForDisplay: (Int) -> String? = { null },
    available: (String) -> Boolean,
): ConversationPreview {
    // mobileScreenChoices deduplicates by display, keeping the session entry.
    // A pool display must still pass the lease check under that alias.
    val candidates = screens.mapNotNull { screen ->
        val id = screen.slotId ?: slotForDisplay(screen.displayId) ?: return@mapNotNull screen
        if (!available(id)) null else if (id == screen.slotId) screen else screen.copy(slotId = id)
    }
    val preferred = voice ?: shared ?: bound
    // A newly allocated display can arrive one snapshot after its binding.
    // Never mount a different display during that gap.
    if (preferred != null && candidates.none { it.slotId == preferred }) {
        return ConversationPreview(emptyList(), null, null)
    }
    val target = preferred ?: selected?.takeIf { id -> candidates.any { it.slotId == id } }
    // Reveal events are process-wide. An event may predate the current chat or
    // have been emitted while a different chat held the same slot.
    val event = reveal?.takeIf { it.second == target }
    return ConversationPreview(candidates, target, event)
}

internal fun conversationPreviewTarget(
    screens: List<MobileScreen>, pinned: String?, preferred: String?,
): MobileScreen? = screens.find { it.key == pinned }
    ?: preferred?.let { id -> screens.find { it.slotId == id } }
    ?: chooseChatScreen(screens, null, null)
