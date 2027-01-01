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

internal data class ModelServiceModel(
    val id: String,
    val displayName: String,
    val recommended: Boolean,
    val available: Boolean,
    val inputUsdPerMillion: String? = null,
    val outputUsdPerMillion: String? = null,
    val cachedUsdPerMillion: String? = null,
    val officialInputUsdPerMillion: String? = null,
    val officialOutputUsdPerMillion: String? = null,
)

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
    val models: List<ModelServiceModel>,
    val mediaModels: List<ManagedMediaModel> = emptyList(),
) {
    internal var mediaOwner: String? = null
    val selectable: Boolean get() = linked && creditAvailable && models.any { it.available }

    fun selectableModel(id: String): ModelServiceModel {
        if (!selectable || model != SolModelServiceProtocol.MODEL) throw ModelServiceDenied()
        return models.singleOrNull { it.id == id }?.takeIf { it.available } ?: throw ModelServiceDenied()
    }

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
    private val modelIdPattern = Regex("go-[a-z0-9.-]{1,93}")
    private val displayPattern = Regex("[A-Za-z0-9][A-Za-z0-9 ._()+-]{0,63}")
    private val pricePattern = Regex("""(?:0|[1-9][0-9]{0,18})(?:\.[0-9]{1,18})?""")
    private val legacyModel = ModelServiceModel(MODEL, DISPLAY_MODEL, recommended = true, available = true)

    fun wireModel(cliModel: String): String? = when {
        cliModel == CLI_MODEL -> MODEL
        modelIdPattern.matches(cliModel) -> cliModel
        else -> null
    }

    fun validIdentity(id: String, name: String): Boolean =
        modelIdPattern.matches(id) && displayPattern.matches(name) && !name.endsWith(' ')

    // The dedicated service origin is independent of account login and user-supplied routes.
    private val root: HttpUrl = "https://api.solnext.app/v1/models-service".toHttpUrl()
    val dotUrl get() = root.newBuilder().addPathSegment("dot").build()
    val statusUrl get() = root.newBuilder().addPathSegment("status").build()
    val activateUrl get() = root.newBuilder().addPathSegment("activate").build()
    val portalUrl get() = root.newBuilder().addPathSegment("portal").build()
    val ticketUrl get() = root.newBuilder().addPathSegment("ticket").build()
    val chatUrl get() = root.newBuilder().addPathSegments("v1/chat/completions").build()
    fun mediaUrl(capability: String, videoId: String? = null, videoContent: Boolean = false): HttpUrl {
        val path = when (capability) {
            "image" -> "images/generations"
            "video" -> "videos"
            "transcription" -> "audio/transcriptions"
            "speech" -> "audio/speech"
            else -> throw ModelServiceDenied()
        }
        val url = root.newBuilder().addPathSegment("v1").addPathSegments(path)
        if (videoContent && videoId == null) throw ModelServiceDenied()
        if (videoId != null) {
            if (capability != "video" || !videoId.matches(Regex("[A-Za-z0-9_-]{1,160}"))) throw ModelServiceDenied()
            url.addPathSegment(videoId)
            if (videoContent) url.addPathSegment("content")
        }
        return url.build()
    }
    fun portalBody(page: ModelPortalPage): String = buildJsonObject { put("page", page.wire) }.toString()

    private fun JsonObject.flag(key: String): Boolean =
        getValue(key).jsonPrimitive.also { require(!it.isString) }.boolean
    private fun JsonObject.optionalFlag(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    private fun JsonObject.text(key: String): String =
        getValue(key).jsonPrimitive.also { require(it.isString) }.content

    private fun JsonObject.price(key: String): String? =
        if (get(key) == null || get(key) == JsonNull) null else text(key).also { require(pricePattern.matches(it)) }

    private fun mediaModels(obj: JsonObject): List<ManagedMediaModel> {
        val entries = obj["media_models"]?.jsonArray ?: return emptyList()
        require(entries.size <= 128)
        val ids = HashSet<Pair<String, String>>()
        return entries.map { raw ->
            val item = raw.jsonObject
            val id = item.text("id")
            val name = item.text("display_name")
            val capability = item.text("capability")
            val unit = item.text("unit")
            require(validIdentity(id, name) && ids.add(capability to id))
            require(when (capability) {
                "image" -> unit == "image"
                "video" -> unit == "second"
                "transcription" -> unit == "minute" || unit == "second"
                "speech" -> unit == "character" || unit == "second" || unit == "minute"
                else -> false
            })
            val available = item.flag("available")
            val price = item.price("price_usd")
            require(!available || price != null)
            ManagedMediaModel(id, name, capability, available, item.flag("recommended"), unit, price ?: "0")
        }
    }

    private fun models(obj: JsonObject): List<ModelServiceModel> {
        // Only old servers omit the catalog. Never substitute a recommendation for a missing choice.
        val entries = obj["models"]?.jsonArray ?: return listOf(legacyModel)
        require(entries.size <= 128)
        val ids = HashSet<String>()
        return entries.map { raw ->
            val entry = raw.jsonObject
            val id = entry.text("id")
            val name = entry.text("display_name")
            require(validIdentity(id, name) && ids.add(id))
            val available = entry.flag("available")
            val input = entry.price("input_usd_per_million")
            val output = entry.price("output_usd_per_million")
            require(id == MODEL || !available || (input != null && output != null))
            ModelServiceModel(id, name, entry.flag("recommended"), available, input, output,
                cachedUsdPerMillion = entry.price("cached_usd_per_million"),
                officialInputUsdPerMillion = entry.price("official_input_usd_per_million"),
                officialOutputUsdPerMillion = entry.price("official_output_usd_per_million"))
        }
    }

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
                trialOnly = trial == true, hideBalance = masked, creditAvailable = canUse, models = models(obj),
                mediaModels = mediaModels(obj))
        } catch (change: ModelServiceOfferChanged) {
            throw change
        } catch (_: Exception) {
            throw ModelServiceUnavailable()
        }
    }

    fun ticket(obj: JsonObject, nowMs: Long, clock: () -> Long = System::currentTimeMillis,
               consent: ModelServiceSelection? = null,
               media: ManagedMediaSelection? = null,
               current: () -> Boolean): ModelServiceTicket {
        if (!current() || (consent != null && media != null)) throw ModelServiceDenied()
        try {
            if (obj.text("model") != MODEL) throw ModelServiceOfferChanged()
            val secret = obj.text("ticket")
            require(ticketPattern.matches(secret))
            val raw = obj.getValue("expires_at_ms").jsonPrimitive
            require(!raw.isString && positiveInteger.matches(raw.content))
            val expires = raw.content.toLong()
            require(nowMs > 0 && expires > nowMs && expires - nowMs <= TICKET_TTL_MS)
            // The ticket endpoint still reports the service identity. Bind the local grant
            // to the exact model chosen for this login before it can send any chat request.
            return ModelServiceTicket(secret, expires, current, clock, consent?.model ?: MODEL, media?.model)
        } catch (change: ModelServiceOfferChanged) {
            throw change
        } catch (_: Exception) {
            throw ModelServiceUnavailable()
        }
    }
}
