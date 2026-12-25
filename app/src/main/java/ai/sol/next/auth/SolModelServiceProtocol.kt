// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class ModelServiceOfferChanged : java.io.IOException()

/** The only supported destinations. The official portal resolves their actual paths. */
internal enum class ModelPortalPage(val wire: String) {
    DASHBOARD("dashboard"), PURCHASE("purchase"), ORDERS("orders"), USAGE("usage"), TOPUP("topup")
}

internal class ModelServiceStatus(
    val linked: Boolean,
    val model: String,
    val balanceUsd: String?,
    val paymentEnabled: Boolean,
    val manualTopup: Boolean,
    val sub2UserId: Long?,
    val trialOnly: Boolean,
    val hideBalance: Boolean,
    val creditAvailable: Boolean,
) {
    val selectable: Boolean get() = linked && creditAvailable
    fun allows(page: ModelPortalPage): Boolean = linked && when (page) {
        ModelPortalPage.DASHBOARD, ModelPortalPage.USAGE -> true
        ModelPortalPage.PURCHASE, ModelPortalPage.ORDERS -> paymentEnabled && !manualTopup
        ModelPortalPage.TOPUP -> manualTopup && sub2UserId != null
    }

    fun copyUserId(current: () -> Boolean, copy: (String) -> Unit) {
        val id = sub2UserId ?: throw ModelServiceDenied()
        if (!linked || !current()) throw ModelServiceDenied()
        copy(id.toString())
    }
}

/** Consume the fragment exactly once. Never retain a launch URI in state or exception text. */
internal class ModelPortalLaunch private constructor(private var link: String?) {
    @Synchronized fun consume(current: () -> Boolean, open: (String) -> Unit) {
        val value = link ?: throw ModelServiceUnavailable()
        link = null
        if (!current()) throw ModelServiceDenied()
        try {
            open(value)
        } catch (_: Exception) {
            throw ModelServiceUnavailable()
        }
    }

    companion object {
        private const val PREFIX = "https://api.solnext.app/go/launch#"
        private val suffixPattern = Regex("[0-9a-f]{64}")
        fun parse(obj: JsonObject): ModelPortalLaunch {
            val url = (obj["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw ModelServiceUnavailable()
            // Check the raw spelling before handing it to Android. No normalization, redirects,
            // query parameters, userinfo, alternate ports, path traversal or encoded fragments.
            if (url.length != PREFIX.length + 64 || !url.startsWith(PREFIX) ||
                !suffixPattern.matches(url.substring(PREFIX.length))) throw ModelServiceUnavailable()
            return ModelPortalLaunch(url)
        }
    }
}

internal object SolModelServiceProtocol {
    const val PROFILE_ID = "managed:codex-go"
    const val CLI_MODEL = "deepseek-v4.1-flash-1214"
    const val MODEL = "go-assistant"
    const val DISPLAY_MODEL = "DeepSeek V4.1 Flash 1214"
    const val TICKET_TTL_MS = 300_000L
    const val REFRESH_BEFORE_MS = 20_000L
    private val balancePattern = Regex("""-?(?:0|[1-9][0-9]{0,18})(?:\.[0-9]{1,18})?(?:[eE]([+-]?[0-9]{1,2}))?""")
    private val positiveInteger = Regex("[1-9][0-9]{0,18}")
    private val ticketPattern = Regex("go_mt_[a-f0-9]{64}")

    // The dedicated service origin is independent of account login and user-supplied routes.
    private val root: HttpUrl = "https://api.solnext.app/v1/models-service".toHttpUrl()
    val dotUrl get() = root.newBuilder().addPathSegment("dot").build()
    val statusUrl get() = root.newBuilder().addPathSegment("status").build()
    val activateUrl get() = root.newBuilder().addPathSegment("activate").build()
    val portalUrl get() = root.newBuilder().addPathSegment("portal").build()
    val ticketUrl get() = root.newBuilder().addPathSegment("ticket").build()
    val chatUrl get() = root.newBuilder().addPathSegments("v1/chat/completions").build()
    fun portalBody(page: ModelPortalPage): String = buildJsonObject { put("page", page.wire) }.toString()

    private fun JsonObject.flag(key: String): Boolean =
        getValue(key).jsonPrimitive.also { require(!it.isString) }.boolean
    private fun JsonObject.optionalFlag(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    private fun JsonObject.text(key: String): String =
        getValue(key).jsonPrimitive.also { require(it.isString) }.content

    private fun plainUsd(raw: String): String {
        val match = balancePattern.matchEntire(raw) ?: throw ModelServiceUnavailable()
        val exponent = match.groups[1]?.value?.toInt() ?: return raw
        // Bound expansion before converting exponents to plain decimal text.
        require(exponent in -18..18)
        val amount = raw.toBigDecimal()
        require(amount.precision() - amount.scale() <= 19)
        return amount.toPlainString()
    }

    fun status(obj: JsonObject): ModelServiceStatus? {
        try {
            if (!obj.flag("enabled")) return null
            if (obj.text("model") != MODEL) throw ModelServiceOfferChanged()
            val linked = obj.flag("linked")
            // Drop hidden amounts before parsing. A stale server can still send a numeric field.
            val trial = obj.optionalFlag("trial_only")
            val hide = obj.optionalFlag("hide_balance")
            val available = obj.optionalFlag("credit_available")
            val legacy = "trial_only" !in obj && "hide_balance" !in obj && "credit_available" !in obj
            val masked = !legacy && (trial != false || hide != false)
            val balance = if (!linked || masked) null else plainUsd(obj.text("balance_usd"))
            val canUse = linked && when {
                masked -> available == true
                else -> balance?.toBigDecimal()?.signum() == 1 && (legacy || available == true)
            }
            val manual = "manual_topup" in obj && obj.flag("manual_topup")
            // Older automatic-payment servers did not return the account number.
            val id = if (linked && "sub2_user_id" in obj) {
                val raw = obj.getValue("sub2_user_id").jsonPrimitive
                require(!raw.isString && positiveInteger.matches(raw.content))
                raw.content.toLong()
            } else null
            require(!linked || !manual || id != null)
            return ModelServiceStatus(linked, MODEL, balance, obj.flag("payment_enabled"), manual, id,
                trialOnly = trial == true, hideBalance = masked, creditAvailable = canUse)
        } catch (change: ModelServiceOfferChanged) {
            throw change
        } catch (_: Exception) {
            throw ModelServiceUnavailable()
        }
    }

    fun ticket(obj: JsonObject, nowMs: Long, clock: () -> Long = System::currentTimeMillis,
               current: () -> Boolean): ModelServiceTicket {
        if (!current()) throw ModelServiceDenied()
        try {
            if (obj.text("model") != MODEL) throw ModelServiceOfferChanged()
            val secret = obj.text("ticket")
            require(ticketPattern.matches(secret))
            val raw = obj.getValue("expires_at_ms").jsonPrimitive
            require(!raw.isString && positiveInteger.matches(raw.content))
            val expires = raw.content.toLong()
            require(nowMs > 0 && expires > nowMs && expires - nowMs <= TICKET_TTL_MS)
            return ModelServiceTicket(secret, expires, current, clock)
        } catch (change: ModelServiceOfferChanged) {
            throw change
        } catch (_: Exception) {
            throw ModelServiceUnavailable()
        }
    }
}
