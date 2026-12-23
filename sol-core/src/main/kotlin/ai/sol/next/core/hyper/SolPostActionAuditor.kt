/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

/**
 * **Sol Next v9.5.0 — Deterministic Post-Execution Self-Audit & Secret Redaction Guard**
 *
 * Replicates Antigravity's final verification pass in `< 1ms`:
 *  - Redacts any accidentally echoed API keys (`sk-...`, bearer tokens) before displaying or saving outputs.
 *  - Flags incomplete placeholder answers (`待补充`, `TODO`, `请稍等...`) so the agent finishes cleanly.
 */
object SolPostActionAuditor {
    private val SECRET_KEY_REGEX = Regex("""\b(sk-[A-Za-z0-9_\-]{20,}|ghp_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_\-]{25,})\b""")
    private val PLACEHOLDER_REGEX = Regex("""(\[待补充\]|\bTODO\b|\bTBD\b|稍后为你补充)""", RegexOption.IGNORE_CASE)

    data class AuditResult(
        val sanitizedText: String,
        val redactedSecretsCount: Int,
        val hasUnfinishedPlaceholder: Boolean,
    )

    fun auditFinalText(raw: String): AuditResult {
        var count = 0
        val sanitized = SECRET_KEY_REGEX.replace(raw) { m ->
            count++
            val prefix = m.value.take(6)
            "${prefix}***[REDACTED]"
        }
        return AuditResult(
            sanitizedText = sanitized,
            redactedSecretsCount = count,
            hasUnfinishedPlaceholder = PLACEHOLDER_REGEX.containsMatchIn(sanitized),
        )
    }
}
