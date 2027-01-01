// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SolModelServiceProtocolTest {
    private val wire = SolModelServiceProtocol
    private val now = 1_800_000_000_000L
    private val nonce = "ab".repeat(32)
    private val launch = "https://api.solnext.app/go/launch#" + nonce
    private val secret = "go_mt_" + nonce
    private val status = buildJsonObject {
        put("enabled", true)
        put("linked", true)
        put("model", "go-assistant")
        put("balance_usd", "2.001900")
        put("payment_enabled", true)
    }
    private val issued = buildJsonObject {
        put("model", "go-assistant")
        put("ticket", secret)
        put("expires_at_ms", now + 300_000)
    }
    private fun JsonObject.change(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private fun link(url: String) = ModelPortalLaunch.parse(buildJsonObject { put("url", url) })
    private fun unavailable(action: () -> Unit) = assertThrows(ModelServiceUnavailable::class.java) { action() }

    private val defaultOffer = buildJsonObject {
        put("id", wire.MODEL)
        put("display_name", wire.DISPLAY_MODEL)
        put("recommended", false)
        put("available", true)
    }
    private val otherOffer = buildJsonObject {
        put("id", "go-example-5.3")
        put("display_name", "Example 5.3 Flash")
        put("recommended", true)
        put("available", true)
        put("input_usd_per_million", "0.0100")
        put("output_usd_per_million", "1.25")
        put("cached_usd_per_million", "0.000001")
    }

    private fun catalog(vararg offers: JsonObject) = status.change("models", JsonArray(offers.toList()))

    @Test fun recommendationsCannotChangeLegacyConsentAndRatesRemainExactDecimals() {
        val old = requireNotNull(wire.status(status))
        assertEquals(wire.MODEL, old.models.single().id)
        assertEquals(wire.DISPLAY_MODEL, old.selectableModel(wire.MODEL).displayName)
        assertNull(old.models.single().inputUsdPerMillion)
        val parsed = requireNotNull(wire.status(catalog(otherOffer, defaultOffer)))
        assertEquals(wire.MODEL, parsed.model)
        assertEquals(listOf("go-example-5.3", wire.MODEL), parsed.models.map { it.id })
        val offer = parsed.selectableModel("go-example-5.3")
        assertTrue(offer.recommended)
        assertEquals("Example 5.3 Flash", offer.displayName)
        assertEquals("0.0100", offer.inputUsdPerMillion)
        assertEquals("1.25", offer.outputUsdPerMillion)
        assertEquals("0.000001", offer.cachedUsdPerMillion)
        assertNull(offer.officialInputUsdPerMillion)
        assertNull(offer.officialOutputUsdPerMillion)
        assertNull(parsed.selectableModel(wire.MODEL).cachedUsdPerMillion)
        assertThrows(ModelServiceDenied::class.java) { old.selectableModel(offer.id) }
        assertThrows(ModelServiceDenied::class.java) { parsed.selectableModel("go-missing") }
    }

    @Test fun officialRatesAreOptionalAndIndependentOfBilledRates() {
        val input = "official_input_usd_per_million"
        val output = "official_output_usd_per_million"
        val quoted = otherOffer.change(input, JsonPrimitive("1.00200")).change(output, JsonPrimitive("2.5000"))
        for (id in listOf("go-gpt-6.2-sol", "go-claude-sonnet-4-6", "go-grok-4.7")) {
            val model = requireNotNull(wire.status(catalog(quoted.change("id", JsonPrimitive(id))))).selectableModel(id)
            assertEquals(id, wire.wireModel(id))
            assertEquals("1.00200", model.officialInputUsdPerMillion)
            assertEquals("2.5000", model.officialOutputUsdPerMillion)
            assertEquals("0.0100", model.inputUsdPerMillion)
            assertEquals("1.25", model.outputUsdPerMillion)
            assertEquals("0.000001", model.cachedUsdPerMillion)
        }
        val partial = requireNotNull(wire.status(catalog(quoted.change(output, JsonNull)))).models.single()
        assertEquals("1.00200", partial.officialInputUsdPerMillion)
        assertNull(partial.officialOutputUsdPerMillion)
        for (key in listOf(input, output)) {
            for (invalid in listOf(JsonPrimitive(1), JsonPrimitive("-0.1"), JsonPrimitive("1e2"), JsonPrimitive("USD"))) {
                unavailable { wire.status(catalog(quoted.change(key, invalid))) }
            }
        }
    }

    @Test fun hundredOffersWithMaximumLengthRatesFitThe64KiBResponseLimit() {
        val maxRate = "9".repeat(19) + "." + "9".repeat(18)
        val offers = List(100) { index ->
            buildJsonObject {
                put("id", "go-" + index.toString().padStart(93, '0'))
                put("display_name", "A".repeat(64))
                put("recommended", false)
                put("available", true)
                for (prefix in listOf("input", "output", "cached", "official_input", "official_output")) {
                    put("${prefix}_usd_per_million", maxRate)
                }
            }
        }
        val json = status.change("models", JsonArray(offers)).toString()
        assertTrue(json.toByteArray().size < 64 * 1024)
        val parsed = requireNotNull(wire.status(Json.parseToJsonElement(json).jsonObject))
        assertEquals(100, parsed.models.size)
        assertTrue(parsed.models.all { it.officialInputUsdPerMillion == maxRate && it.officialOutputUsdPerMillion == maxRate })
    }

    @Test fun onlyAvailableOffersForAnAccountWithCreditCanBeSelected() {
        val unavailable = otherOffer.change("available", JsonPrimitive(false))
        assertFalse(requireNotNull(wire.status(catalog(unavailable))).selectable)
        assertFalse(requireNotNull(wire.status(catalog())).selectable)
        for (input in listOf(catalog(), catalog(defaultOffer, unavailable),
            catalog(otherOffer).change("linked", JsonPrimitive(false)),
            catalog(otherOffer).change("balance_usd", JsonPrimitive("0")))) {
            val parsed = requireNotNull(wire.status(input))
            assertThrows(ModelServiceDenied::class.java) { parsed.selectableModel("go-example-5.3") }
        }
        val noDefault = requireNotNull(wire.status(catalog(otherOffer)))
        assertThrows(ModelServiceDenied::class.java) { noDefault.selectableModel(wire.MODEL) }
    }

    @Test fun malformedCatalogNeverEnablesAnImplicitFallback() {
        unavailable { wire.status(status.change("models", JsonNull)) }
        unavailable { wire.status(catalog(defaultOffer, otherOffer, otherOffer)) }
        for (id in listOf("go-", "model", "go-UPPER", "go-a/b", "go-a|b", "go-a\n", "go-" + "a".repeat(94))) {
            unavailable { wire.status(catalog(otherOffer.change("id", JsonPrimitive(id)))) }
            assertNull(wire.wireModel(id))
        }
        for (name in listOf("", " Model", "Model ", "a|b", "Line\ntwo", "a\u202eb", "<a>", "a".repeat(65))) {
            unavailable { wire.status(catalog(otherOffer.change("display_name", JsonPrimitive(name)))) }
        }
        for (key in listOf("recommended", "available")) {
            unavailable { wire.status(catalog(otherOffer.change(key, JsonPrimitive("true")))) }
        }
        for (key in listOf("input_usd_per_million", "output_usd_per_million", "cached_usd_per_million")) {
            for (invalid in listOf(JsonPrimitive(1), JsonPrimitive("1e-2"), JsonPrimitive("-0.1"),
                JsonPrimitive("1 USD"), JsonPrimitive("0." + "1".repeat(19)))) {
                unavailable { wire.status(catalog(otherOffer.change(key, invalid))) }
            }
            if (key != "cached_usd_per_million") unavailable { wire.status(catalog(JsonObject(otherOffer - key))) }
        }
    }

    @Test fun explicitChoiceSurvivesOnlyTheSameLoginWithAnUnchangedModelAndLabel() {
        val uid = "mock-account-A"
        val offer = requireNotNull(wire.status(catalog(otherOffer))).models.single()
        val picked = ModelServiceSelection(uid, now, offer.id, offer.displayName)
        val record = picked.record()
        assertFalse(record.contains(uid))
        val restored = requireNotNull(ModelServiceSelection.restore(record, uid, now))
        assertEquals(offer.id, restored.model)
        assertEquals(offer.id, restored.cliModel)
        assertEquals(offer.displayName, restored.displayName)
        assertEquals(offer.id, wire.wireModel(restored.cliModel))
        assertEquals(wire.MODEL, wire.wireModel(ModelServiceSelection(uid, now).cliModel))
        assertNull(ModelServiceSelection.restore(record, "mock-account-B", now))
        assertNull(ModelServiceSelection.restore(record, uid, now + 1))
        for (bad in listOf(record.replace(offer.id, "go-another"), record.replace(offer.id, wire.MODEL),
            record.replace(offer.displayName, "Other"), record.replace("sub2-v2", "sub2-v1"), record + "|extra")) {
            assertNull(ModelServiceSelection.restore(bad, uid, now))
        }
    }

    @Test fun undoKeepsTheChosenModelWithoutReactivatingThePreviousGrant() {
        val uid = "mock-account-A"
        for (previous in listOf(ModelServiceSelection(uid, now),
            ModelServiceSelection(uid, now, "go-example-5.3", "Example 5.3 Flash"))) {
            var active: ModelServiceSelection? = previous
            val old = wire.ticket(issued, now, { now }, previous) { active === previous }
            assertTrue(old.canStart())
            active = null
            assertFalse(old.canStart())
            val restored = previous.renewed()
            active = restored
            assertNotSame(previous, restored)
            assertEquals(previous.record(), restored.record())
            assertEquals(previous.cliModel, restored.cliModel)
            assertEquals(previous.displayName, restored.displayName)
            assertFalse(old.canStart())
            val fresh = wire.ticket(issued, now, { now }, restored) { active === restored }
            assertTrue(fresh.canStart())
            assertEquals(previous.model, fresh.model)
            old.close()
            fresh.close()
        }
    }

    @Test fun legacyTicketResponseIsRestrictedToTheChosenModelAndActiveLogin() {
        val choice = ModelServiceSelection("mock-account-A", now, "go-example-5.3", "Example 5.3 Flash")
        var active = true
        val grant = wire.ticket(issued, now, { now }, choice) { active }
        assertEquals(choice.model, grant.model)
        assertTrue(grant.canStart())
        for (bad in listOf(wire.MODEL, "go-other")) {
            unavailable { runBlocking { grant.chat(buildJsonObject { put("model", bad) }) { fail() } } }
        }
        active = false
        assertFalse(grant.canStart())
        assertThrows(ModelServiceDenied::class.java) {
            runBlocking { grant.chat(buildJsonObject { put("model", choice.model) }) { fail() } }
        }
        grant.close()
    }

    @Test fun endpointsUseOnlyDedicatedOriginAndOfficialPageIdentifiers() {
        val root = "https://api.solnext.app/v1/models-service"
        assertEquals(root + "/status", wire.statusUrl.toString())
        assertEquals(root + "/activate", wire.activateUrl.toString())
        assertEquals(root + "/portal", wire.portalUrl.toString())
        assertEquals(root + "/ticket", wire.ticketUrl.toString())
        assertEquals(root + "/v1/chat/completions", wire.chatUrl.toString())
        assertEquals(listOf("dashboard", "purchase", "orders", "usage", "topup"), ModelPortalPage.entries.map { it.wire })
        ModelPortalPage.entries.forEach { page ->
            val body = Json.parseToJsonElement(wire.portalBody(page))
            assertEquals(buildJsonObject { put("page", page.wire) }, body)
        }
    }

    @Test fun statusDisabledMeansNoService() {
        assertNull(wire.status(buildJsonObject { put("enabled", false) }))
        assertNull(wire.status(status.change("enabled", JsonPrimitive(false))))
        for (field in listOf("enabled", "linked", "payment_enabled")) {
            unavailable { wire.status(status.change(field, JsonPrimitive("true"))) }
            unavailable { wire.status(JsonObject(status - field)) }
        }
        assertThrows(ModelServiceOfferChanged::class.java) {
            wire.status(status.change("model", JsonPrimitive("other")))
        }
    }

    @Test fun anUnlinkedAccountCannotSelectOrOpenBilling() {
        val unlinked = status.change("linked", JsonPrimitive(false))
        for (raw in listOf(unlinked, JsonObject(unlinked - "balance_usd"), unlinked.change("balance_usd", JsonNull))) {
            val st = requireNotNull(wire.status(raw))
            assertFalse(st.linked)
            assertFalse(st.selectable)
            assertTrue(ModelPortalPage.entries.none(st::allows))
        }
    }

    @Test fun linkedStatusPreservesExactBalanceAndRequiresAPositiveAmountToSelect() {
        for (raw in listOf("0.000000", "-0.000001", "-439.000000", "0", "-0", "0.000000000000000001", "2.001900")) {
            val st = requireNotNull(wire.status(status.change("balance_usd", JsonPrimitive(raw))))
            assertEquals(raw, st.balanceUsd)
            assertEquals(raw.toBigDecimal().signum() > 0, st.selectable)
            assertEquals(ModelPortalPage.entries - ModelPortalPage.TOPUP, ModelPortalPage.entries.filter(st::allows))
        }
        val off = requireNotNull(wire.status(status.change("payment_enabled", JsonPrimitive(false))))
        assertFalse(off.allows(ModelPortalPage.PURCHASE))
        assertTrue(off.allows(ModelPortalPage.DASHBOARD))
        assertTrue(off.allows(ModelPortalPage.USAGE))
        assertFalse(off.allows(ModelPortalPage.ORDERS))
        assertFalse(off.allows(ModelPortalPage.TOPUP))
        assertTrue(off.selectable)
    }

    private fun manualStatus(auto: Boolean = false) = status
        .change("manual_topup", JsonPrimitive(true))
        .change("sub2_user_id", JsonPrimitive(7321004))
        .change("payment_enabled", JsonPrimitive(auto))

    private fun creditStatus(trial: Boolean, hide: Boolean, available: Boolean) = manualStatus()
        .change("trial_only", JsonPrimitive(trial))
        .change("hide_balance", JsonPrimitive(hide))
        .change("credit_available", JsonPrimitive(available))

    @Test fun trialAndUnclassifiedAccountsNeverRetainAReportedAmount() {
        for ((trial, hide) in listOf(true to false, true to true, false to true)) {
            for (available in listOf(false, true)) {
                val raw = creditStatus(trial, hide, available)
                for (input in listOf(raw, JsonObject(raw - "balance_usd"),
                    raw.change("balance_usd", JsonPrimitive("not an amount")),
                    raw.change("balance_usd", JsonPrimitive(42)), raw.change("balance_usd", JsonNull))) {
                    val parsed = requireNotNull(wire.status(input))
                    assertEquals(trial, parsed.trialOnly)
                    assertTrue(parsed.hideBalance)
                    assertNull(parsed.balanceUsd)
                    assertEquals(available, parsed.creditAvailable)
                    assertEquals(available, parsed.selectable)
                    assertEquals(7321004L, parsed.sub2UserId)
                    assertEquals(listOf("dashboard", "usage", "topup"),
                        ModelPortalPage.entries.filter(parsed::allows).map { it.wire })
                }
            }
        }
    }

    @Test fun incompleteCreditMetadataDoesNotFallBackToAnAmount() {
        for (flag in listOf("trial_only", "hide_balance")) {
            val raw = manualStatus().change(flag, JsonPrimitive(true))
            assertTrue(requireNotNull(wire.status(raw.change("credit_available", JsonPrimitive(true)))).selectable)
            for (input in listOf(raw, raw.change("credit_available", JsonPrimitive("true")),
                raw.change("credit_available", JsonPrimitive(1)), raw.change("credit_available", JsonNull))) {
                val parsed = requireNotNull(wire.status(input))
                assertNull(parsed.balanceUsd)
                assertFalse(parsed.selectable)
                assertTrue(parsed.allows(ModelPortalPage.TOPUP))
            }
        }
        for (bad in listOf(JsonPrimitive("false"), JsonPrimitive(0), JsonNull)) {
            for (name in listOf("trial_only", "hide_balance")) {
                val input = creditStatus(false, false, true).change(name, bad)
                assertNull(requireNotNull(wire.status(input)).balanceUsd)
            }
        }
    }

    @Test fun paidAndLegacyAccountsKeepExactVisibleBalances() {
        val paid = creditStatus(false, false, true)
        for (raw in listOf(paid, status)) {
            val parsed = requireNotNull(wire.status(raw))
            assertFalse(parsed.hideBalance)
            assertFalse(parsed.trialOnly)
            assertEquals("2.001900", parsed.balanceUsd)
            assertTrue(parsed.selectable)
        }
        assertFalse(requireNotNull(wire.status(paid.change("credit_available", JsonPrimitive(false)))).selectable)
        assertFalse(requireNotNull(wire.status(paid.change("balance_usd", JsonPrimitive("-0.1")))).selectable)
        val unlinked = requireNotNull(wire.status(creditStatus(true, false, true).change("linked", JsonPrimitive(false))))
        assertNull(unlinked.balanceUsd)
        assertFalse(unlinked.selectable)
    }

    @Test fun manualTopupOverridesAutomaticCheckoutAndOrdersWithoutGivingCredit() {
        for (auto in listOf(false, true)) {
            val raw = manualStatus(auto).change("balance_usd", JsonPrimitive("0.000000"))
            val st = requireNotNull(wire.status(raw))
            assertFalse(st.selectable)
            assertEquals(7321004L, st.sub2UserId)
            assertEquals(listOf("dashboard", "usage", "topup"),
                ModelPortalPage.entries.filter(st::allows).map { it.wire })
            assertEquals(buildJsonObject { put("page", "topup") },
                Json.parseToJsonElement(wire.portalBody(ModelPortalPage.TOPUP)))
            link(launch).consume({ true }) { assertEquals(launch, it) }
            assertEquals("0.000000", st.balanceUsd)
            assertFalse(st.selectable)
            val normal = requireNotNull(wire.status(raw.change("manual_topup", JsonPrimitive(false))))
            assertFalse(normal.allows(ModelPortalPage.TOPUP))
            assertEquals(auto, normal.allows(ModelPortalPage.ORDERS))
            assertEquals(auto, normal.allows(ModelPortalPage.PURCHASE))
        }
    }

    @Test fun manualTopupRequiresAnAuthenticatedPositiveIntegralId() {
        val raw = manualStatus()
        unavailable { wire.status(JsonObject(raw - "sub2_user_id")) }
        for (bad in listOf(JsonNull, JsonPrimitive("123"), JsonPrimitive(false), JsonPrimitive(0),
            JsonPrimitive(-1), JsonPrimitive(1.5), Json.parseToJsonElement("9223372036854775808"))) {
            unavailable { wire.status(raw.change("sub2_user_id", bad)) }
        }
        unavailable { wire.status(raw.change("manual_topup", JsonPrimitive("true"))) }
        val unlinked = requireNotNull(wire.status(raw.change("linked", JsonPrimitive(false))))
        assertNull(unlinked.sub2UserId)
        assertTrue(ModelPortalPage.entries.none(unlinked::allows))
        assertThrows(ModelServiceDenied::class.java) { unlinked.copyUserId({ true }) { fail() } }
    }

    @Test fun userIdCopyAndManualLinkAreScopedToTheSameLogin() {
        val first = requireNotNull(wire.status(manualStatus()))
        val second = requireNotNull(wire.status(manualStatus().change("sub2_user_id", JsonPrimitive(4321))))
        var active = first
        val copied = mutableListOf<String>()
        first.copyUserId({ active === first }) { copied.add(it) }
        assertEquals(listOf("7321004"), copied)
        assertFalse(first.toString().contains("7321004"))
        val pending = link(launch)
        active = second
        assertThrows(ModelServiceDenied::class.java) {
            first.copyUserId({ active === first }) { copied.add(it) }
        }
        assertThrows(ModelServiceDenied::class.java) { pending.consume({ active === first }) { fail() } }
        unavailable { pending.consume({ true }) { fail() } }
        second.copyUserId({ active === second }) { copied.add(it) }
        assertEquals(listOf("7321004", "4321"), copied)
    }

    @Test fun smallUsdBalancesUsePlainExactDecimalsWithoutRounding() {
        for ((raw, plain) in listOf(
            "1e-7" to "0.0000001", "1E-08" to "0.00000001",
            "1.2500e-8" to "0.000000012500", "-1.25e-8" to "-0.0000000125",
            "1e-18" to "0.000000000000000001", "0e-8" to "0.00000000",
            "4.25E+3" to "4250", "1e18" to "1000000000000000000",
        )) {
            val parsed = requireNotNull(wire.status(status.change("balance_usd", JsonPrimitive(raw))))
            assertEquals(plain, parsed.balanceUsd)
            assertEquals(raw.toBigDecimal().signum() > 0, parsed.selectable)
        }
    }

    @Test fun usdExponentsAreBoundedBeforeExpansion() {
        for (bad in listOf("1e19", "1e-19", "1e+999999999", "1e-2147483647",
            "1.0e--2", "1e", "1E +4", "10e18", "1e" + "0".repeat(200))) {
            unavailable { wire.status(status.change("balance_usd", JsonPrimitive(bad))) }
        }
    }

    @Test fun aMalformedLinkedBalanceCannotEnableChat() {
        unavailable { wire.status(JsonObject(status - "balance_usd")) }
        for (bad in listOf(JsonNull, JsonPrimitive(100), JsonPrimitive(true), JsonPrimitive("1e99"),
            JsonPrimitive(" 1.2"), JsonPrimitive("NaN"), JsonPrimitive("00.1"), JsonPrimitive("5\n"),
            JsonPrimitive("<html>"), JsonPrimitive("1".repeat(200)))) {
            unavailable { wire.status(status.change("balance_usd", bad)) }
        }
    }

    @Test fun aPortalLinkCanBeConsumedOnlyOnce() {
        val value = link(launch)
        assertFalse(value.toString().contains(nonce))
        var count = 0
        value.consume({ true }) { assertEquals(launch, it); count++ }
        unavailable { value.consume({ true }) { count++ } }
        assertEquals(1, count)
    }

    @Test fun aChangedLoginOrFailedIntentBurnsThePortalLinkWithoutDisclosingItsFragment() {
        val previous = link(launch)
        assertThrows(ModelServiceDenied::class.java) { previous.consume({ false }) { fail() } }
        unavailable { previous.consume({ true }) { fail() } }
        val missingBrowser = link(launch)
        val failure = unavailable { missingBrowser.consume({ true }) { throw IllegalStateException(it) } }
        assertNull(failure.cause)
        assertFalse(failure.toString().contains(nonce))
        unavailable { missingBrowser.consume({ true }) { fail() } }
    }

    @Test fun rejectPortalLookalikesAndMalformedOrExposedFragments() {
        for (bad in listOf(
            launch.replace("https:", "http:"), launch.replace(".app", ".app.invalid"),
            launch.replace(".app", ".app:443"), launch.replace(".app", ".app@untrusted.invalid"),
            launch.replace("api.", "other."), launch.replace("/go/", "/x/../go/"),
            launch.replace("#", "?code="), launch.replace("#", "?x#"),
            launch.replace("#", "/#"), launch.replace("/launch", "/%6caunch"),
            launch.replace(nonce, nonce.uppercase()), launch.dropLast(1), launch + "a",
            launch + "\n", " " + launch, launch.replace("#", "#%61"),
        )) {
            val failure = unavailable { link(bad) }
            assertFalse(failure.toString().contains(nonce))
            assertNull(failure.cause)
        }
        unavailable { ModelPortalLaunch.parse(buildJsonObject {}) }
        unavailable { ModelPortalLaunch.parse(buildJsonObject { put("url", false) }) }
    }

    @Test fun selectionIsBoundToTheLoginAndOnlyTheSupportedModel() {
        val uid = "mock-account-A"
        val selection = ModelServiceSelection(uid, now)
        val record = selection.record()
        assertFalse(record.contains(uid))
        val same = requireNotNull(ModelServiceSelection.restore(record, uid, now))
        assertEquals("managed:codex-go", same.profileId)
        assertEquals("deepseek-v4.1-flash-1214", wire.CLI_MODEL)
        assertEquals("go-assistant", same.model)
        assertNull(ModelServiceSelection.restore(record, uid, now + 1))
        assertNull(ModelServiceSelection.restore(record, "mock-account-B", now))
        assertNull(ModelServiceSelection.restore(record.replace(wire.CLI_MODEL, "other"), uid, now))
        assertNull(ModelServiceSelection.restore(record.replace(wire.MODEL, "other"), uid, now))
        assertNull(ModelServiceSelection.restore(record + "|extra", uid, now))
        assertNull(ModelServiceSelection.restore(null, uid, now))
    }

    @Test fun aReusableTicketExpiresWithLoginAndRefreshesTwentySecondsEarly() {
        var active = true
        val ticket = wire.ticket(issued, now) { active }
        assertEquals("go-assistant", ticket.model)
        assertEquals(now + 300_000, ticket.expiresAtMs)
        assertFalse(ticket.toString().contains(secret))
        assertTrue(ticket.canStart(now))
        assertFalse(ticket.shouldProactivelyRefresh(now))
        assertFalse(ticket.shouldProactivelyRefresh(now + 179_999))
        assertTrue(ticket.shouldProactivelyRefresh(now + 180_000))
        assertTrue(ticket.canStart(now + 279_999))
        assertTrue(ticket.shouldProactivelyRefresh(now + 279_999))
        assertFalse(ticket.canStart(now + 280_000))
        assertFalse(ticket.shouldProactivelyRefresh(now + 280_000))
        assertFalse(ticket.canStart(now + 300_000))
        active = false
        assertFalse(ticket.canStart(now))
        assertThrows(ModelServiceDenied::class.java) { wire.ticket(issued, now) { false } }
        ticket.close()
        active = true
        assertFalse(ticket.canStart(now))
    }

    @Test fun rejectsMalformedOrLongLivedTicketsWithoutLeakingThem() {
        for (bad in listOf(secret.dropLast(1), secret + "f", "go_mt_" + "A".repeat(64), secret + "\n")) {
            val failure = unavailable { wire.ticket(issued.change("ticket", JsonPrimitive(bad)), now) { true } }
            assertFalse(failure.toString().contains(bad))
            assertNull(failure.cause)
        }
        for (expiry in listOf(now - 1, now, now + 300_001, Long.MAX_VALUE)) {
            unavailable { wire.ticket(issued.change("expires_at_ms", JsonPrimitive(expiry)), now) { true } }
        }
        unavailable { wire.ticket(issued.change("expires_at_ms", JsonPrimitive((now + 1).toString())), now) { true } }
        assertThrows(ModelServiceOfferChanged::class.java) {
            wire.ticket(issued.change("model", JsonPrimitive("other")), now) { true }
        }
    }
}
