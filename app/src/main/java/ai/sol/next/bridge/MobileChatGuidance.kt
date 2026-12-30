// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

/** Apply only to the bundled CLI template, never to user or project instructions.
 * The noninteractive worker does not register the optional planning tool. */
internal fun mobileChatGuidance(template: String): String {
    val start = template.indexOf("## Planning\n\nYou have access to an `update_plan` tool")
    if (start < 0) return template
    val end = template.indexOf("## Task execution", start)
    if (end <= start) return template
    val footer = template.indexOf("## `update_plan`", end).takeIf { it >= 0 } ?: template.length
    return template.substring(0, start) +
        "## Planning\n\nTrack progress internally. Give brief progress updates as text. " +
        "Use only the exact tool names and parameters available on this turn. " +
        "For large edits, make small complete patches, check each result, and continue from the saved files.\n\n" +
        template.substring(end, footer).trimEnd()
}

/** Managed chat validates flat names upstream, before the local namespace resolver.
 * Only mention known first-party keys actually present in this request. */
internal fun managedPhoneToolHints(keys: Set<String>): String {
    val android = NativeComputerUseProtocol.ANDROID_GROUP + "__"
    val skydive = "mcp__sol_bridge__sol_vscreen_skydive"
    val names = listOf(skydive, "mcp__sol_bridge__sol_vscreen_share", "mcp__sol_bridge__sol_vscreen_exec") +
        listOf("observe", "act", "follow", "watch", "status", "stop").map { android + it }
    val present = names.filter { it in keys }
    if (present.isEmpty()) return ""
    return buildString {
        append("For phone tools copy the exact function name including its prefix. Available names include ")
        append(present.joinToString())
        append(".")
        if (skydive in keys) append(" Use open_app, read_screen and moba_training as Skydive op values only.")
        if (android + "act" in keys) append(" For act send only observation_id and actions. Use gesture as actions[0].type with tracks.")
    }
}
