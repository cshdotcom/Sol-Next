/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import org.json.JSONObject
import java.util.Base64

/** Keeps an OpenAI bearer token and its workspace routing ID paired across refreshes. */
class SolChatCredentials private constructor(
    val token: String,
    val accountId: String?,
) {
    companion object {
        private val accountFormat = Regex("[A-Za-z0-9_-]{1,128}")

        internal fun extractWorkspaceId(jwt: String): String? {
            val parts = jwt.split('.', limit = 4)
            if (parts.size != 3) return null
            return runCatching {
                val payload = Base64.getUrlDecoder().decode(parts[1]).decodeToString()
                val auth = JSONObject(payload).optJSONObject("https://api.openai.com/auth")
                (auth?.opt("chatgpt_account_id") as? String)?.takeIf(accountFormat::matches)
            }.getOrNull()
        }

        fun stored(session: JSONObject): SolChatCredentials {
            val token = session.getString("access_token")
            val account = (session.opt("account_id") as? String)?.takeIf(accountFormat::matches)
            return SolChatCredentials(token, account ?: extractWorkspaceId(token))
        }

        fun exchanged(result: JSONObject, refreshing: SolChatCredentials? = null): SolChatCredentials {
            val token = result.getString("access_token")
            val account = extractWorkspaceId(token) ?: extractWorkspaceId(result.optString("id_token"))
            // A fresh browser login must never inherit the prior workspace ID.
            return SolChatCredentials(token, account ?: refreshing?.accountId)
        }
    }
}
