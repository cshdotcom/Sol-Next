/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

/** Parsing shared by the app and Android's inline notification reply. Never persist a pairing code. */
internal object VirtualWirelessInput {
    class Reply(val code: String, val pairingPort: Int?) {
        override fun toString() = "Reply(redacted)"
    }

    private val sixDigits = Regex("""[0-9]{3}[- ]?[0-9]{3}""")
    private val notification = Regex("""([0-9]{3}[- ]?[0-9]{3})(?: +([0-9]{1,5}))?""")

    fun code(raw: String): String? = raw.trim().takeIf { sixDigits.matches(it) }
        ?.filter { it in '0'..'9' }

    fun port(raw: String): Int? {
        val digits = raw.trim()
        if (digits.length !in 1..5 || digits.any { it !in '0'..'9' }) return null
        return digits.toInt().takeIf { it in 1..65535 }
    }

    fun validPorts(pairing: Int?, connect: Int?): Boolean =
        (pairing == null || pairing in 1..65535) &&
            (connect == null || connect in 1..65535) &&
            (pairing == null || pairing != connect)

    fun reply(raw: String): Reply? {
        if (raw.length > 32) return null
        val match = notification.matchEntire(raw.trim()) ?: return null
        val pairingPort = match.groups[2]?.value?.let { port(it) ?: return null }
        return Reply(code(match.groupValues[1]) ?: return null, pairingPort)
    }
}
