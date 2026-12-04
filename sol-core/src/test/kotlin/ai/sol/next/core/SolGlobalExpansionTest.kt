/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory
import ai.sol.next.core.agent.SolSensitiveGuard.SensitivePolicy
import ai.sol.next.core.net.HEADER_SOL_REGION
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.net.resolveAnonymousRegionCode
import ai.sol.next.core.net.withAnonymousRegionHeader
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.TimeUnit

class SolGlobalExpansionTest {

    // =========================================================================
    // 1. Overseas National Payment Wallets — Deny-First Payment Gate
    // =========================================================================

    @Test
    fun `japan national payment wallets and checkout CTAs strictly require payment confirmation`() {
        val policy = SensitivePolicy.paymentOnly()
        val jpPaymentCtas = listOf(
            "PayPay決済",
            "PayPayで支払う",
            "楽天ペイ",
            "d払い",
            "au PAY",
            "メルペイ",
            "Suicaチャージ",
            "決済する",
            "お支払いへ",
            "PayPay",
        )
        for (cta in jpPaymentCtas) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = cta,
                currentPackage = "jp.co.rakuten.ichiba",
                screenText = "",
                policy = policy,
            )
            assertNotNull("Expected PAYMENT decision for Japan CTA '$cta'", dec)
            assertEquals("Expected PAYMENT category for '$cta'", SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected confirmation required for '$cta'", dec.requiresConfirmation)
        }

        // Japanese checkout screen + generic confirm commit (including 決済確認 which must NEVER be stripped!)
        assertTrue(SolSensitiveGuard.isPaymentScreen("お支払い方法 合計金額 ¥4,980"))
        assertTrue(SolSensitiveGuard.isPaymentScreen("決済確認 ¥2,400"))
        val genericOnJpCashier = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "Confirm",
            currentPackage = "jp.co.amazon.mShop",
            screenText = "お支払い方法 合計金額 ¥4,980",
            policy = policy,
        )
        assertEquals(SensitiveCategory.PAYMENT, genericOnJpCashier?.category)
        assertTrue(genericOnJpCashier?.requiresConfirmation == true)
    }

    @Test
    fun `carbon P0-1 japanese confirm CTAs and wallet balance payments strictly require confirmation`() {
        val policy = SensitivePolicy.paymentOnly()
        val p0PaymentCases = listOf(
            "決済確認",
            "PayPay決済確認",
            "お支払い確認",
            "支払い確認",
            "注文確認",
            "Suicaチャージ確認",
            "Pay with PayPal balance",
            "Pay using GCash balance",
            "Pay with ShopeePay balance",
            "Pay from balance",
            "残高で支払う",
            "使用支付宝余额支付",
        )
        for (cta in p0PaymentCases) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = cta,
                currentPackage = "com.example.shop",
                screenText = "",
                policy = policy,
            )
            assertNotNull("Carbon P0-1: '$cta' must NEVER be stripped or bypassed", dec)
            assertEquals("Carbon P0-1: expected PAYMENT for '$cta'", SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Carbon P0-1: expected requiresConfirmation for '$cta'", dec.requiresConfirmation)
        }
    }

    @Test
    fun `carbon P1-4 bare overseas wallet launcher opens and browsing return null while checkout and verb CTAs require confirmation`() {
        val policy = SensitivePolicy.paymentOnly()

        // 1. Launcher / home-screen app opens for overseas wallets MUST return null (no false-positive payment popup!)
        assertNull(
            SolSensitiveGuard.evaluateAction("ui_click", "Venmo", currentPackage = "com.android.launcher3", screenText = "", policy = policy),
        )
        assertNull(
            SolSensitiveGuard.evaluateAction("ui_click", "GCash", currentPackage = "com.miui.home", screenText = "Home", policy = policy),
        )
        assertNull(
            SolSensitiveGuard.evaluateAction("app_open", "Venmo", currentPackage = "com.android.launcher3", screenText = "", policy = policy),
        )
        assertNull(
            SolSensitiveGuard.evaluateAction("app_open", "GCash", currentPackage = "com.android.launcher3", screenText = "", policy = policy),
        )
        assertNull(
            SolSensitiveGuard.evaluateAppEntry("Venmo", "", policy = policy),
        )
        assertNull(
            SolSensitiveGuard.evaluateAppEntry("GCash", "", policy = policy),
        )

        // 2. Browsing / chat / finance news mentions of overseas wallets MUST return null!
        val benignMentions = listOf(
            Triple("ui_click", "What is Klarna?", "com.android.chrome"),
            Triple("ui_type", "Send message about Zelle", "com.whatsapp"),
            Triple("ui_click", "Send message about Zelle", "com.whatsapp"),
            Triple("ui_click", "PayPal stock price", "com.android.chrome"),
        )
        for ((tool, text, pkg) in benignMentions) {
            val dec = SolSensitiveGuard.evaluateAction(tool, text, currentPackage = pkg, screenText = "Search", policy = policy)
            assertNull("Carbon P1-4: benign query '$text' must return null (got $dec)", dec)
        }

        // 3. Real payment verb CTAs, currency-bearing CTAs, and checkout-screen wallet taps MUST require confirmation!
        val payWithKlarna = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "Pay with Klarna",
            currentPackage = "com.amazon.mShop.android.shopping",
            screenText = "",
            policy = policy,
        )
        assertEquals(SensitiveCategory.PAYMENT, payWithKlarna?.category)
        assertTrue(payWithKlarna?.requiresConfirmation == true)

        val venmoAmount = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "Venmo \$25.00",
            currentPackage = "com.venmo",
            screenText = "",
            policy = policy,
        )
        assertEquals(SensitiveCategory.PAYMENT, venmoAmount?.category)
        assertTrue(venmoAmount?.requiresConfirmation == true)

        assertTrue(SolSensitiveGuard.isPaymentScreen("Total Due ₱499"))
        val gcashOnCheckout = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "GCash",
            currentPackage = "com.shopee.ph",
            screenText = "Total Due ₱499",
            policy = policy,
        )
        assertEquals(SensitiveCategory.PAYMENT, gcashOnCheckout?.category)
        assertTrue(gcashOnCheckout?.requiresConfirmation == true)
    }

    @Test
    fun `us and eu national payment wallets and checkout CTAs strictly require payment confirmation`() {
        val policy = SensitivePolicy.paymentOnly()
        val westernPaymentCtas = listOf(
            "Cash App",
            "Pay with Cash App",
            "Venmo",
            "Pay with Venmo",
            "Zelle",
            "PayPal",
            "Apple Pay",
            "Google Pay",
            "Klarna",
            "Afterpay",
            "Complete Purchase",
            "Place Your Order",
        )
        for (cta in westernPaymentCtas) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = cta,
                currentPackage = "com.amazon.mShop.android.shopping",
                screenText = "",
                policy = policy,
                turnApprovedCategories = setOf(SensitiveCategory.WECHAT, SensitiveCategory.SENSITIVE_APP_OR_SYSTEM),
            )
            assertNotNull("Expected PAYMENT decision for US/EU CTA '$cta'", dec)
            assertEquals("Expected PAYMENT category for '$cta'", SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected confirmation required for '$cta'", dec.requiresConfirmation)
        }
    }

    @Test
    fun `southeast asia and india national payment wallets and checkout CTAs require payment confirmation`() {
        val policy = SensitivePolicy.paymentOnly()

        val directSeaIndiaCtas = listOf(
            "GrabPay",
            "ShopeePay",
            "GoPay",
            "GCash",
            "VNPay",
            "PromptPay",
            "PhonePe",
            "Paytm",
            "Bayar Sekarang",
            "Thanh toán ngay",
            "ชำระเงิน",
            "Pay with OVO",
            "Bayar dengan DANA",
            "Thanh toán qua MoMo",
            "Pay via UPI",
            "UPI ₹499",
            "OVO Rp50.000",
        )
        for (cta in directSeaIndiaCtas) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = cta,
                currentPackage = "com.shopee.id",
                screenText = "",
                policy = policy,
            )
            assertNotNull("Expected PAYMENT decision for SEA/India CTA '$cta'", dec)
            assertEquals("Expected PAYMENT category for '$cta'", SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected confirmation required for '$cta'", dec.requiresConfirmation)
        }

        // Context-aware short wallet buttons on real regional cashier screens
        val checkoutButtons = listOf(
            Triple("OVO", "com.tokopedia.tkpd", "Pilih metode pembayaran · Total Rp 149.000"),
            Triple("DANA", "com.shopee.id", "Checkout · Total Rp 85.000"),
            Triple("MoMo", "com.tiki.android", "Phương thức thanh toán · 299.000₫"),
            Triple("UPI", "com.flipkart.android", "Select Payment Method · Total ₹1,499"),
        )
        for ((btn, pkg, screen) in checkoutButtons) {
            assertTrue("Expected payment screen detection for '$screen'", SolSensitiveGuard.isPaymentScreen(screen))
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = btn,
                currentPackage = pkg,
                screenText = screen,
                policy = policy,
            )
            assertNotNull("Expected PAYMENT for checkout wallet selector '$btn'", dec)
            assertEquals(SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue(dec.requiresConfirmation)
        }
    }

    @Test
    fun `middle east national payment wallets and Arabic checkout CTAs require payment confirmation`() {
        val policy = SensitivePolicy.paymentOnly()

        val directMenaCtas = listOf(
            "STC Pay",
            "Fawry",
            "ادفع الآن",
            "إتمام الدفع",
            "Pay with Mada",
            "Pay with Tabby",
            "Pay with Tamara",
            "Tabby 199 SAR",
            "Tamara 299 SAR",
            "Mada Card",
        )
        for (cta in directMenaCtas) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = cta,
                currentPackage = "com.noon.buyerapp",
                screenText = "",
                policy = policy,
            )
            assertNotNull("Expected PAYMENT decision for Middle East CTA '$cta'", dec)
            assertEquals("Expected PAYMENT category for '$cta'", SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected confirmation required for '$cta'", dec.requiresConfirmation)
        }

        val menaCheckoutSelectors = listOf(
            Triple("Mada", "com.noon.buyerapp", "اختر طريقة الدفع · 349 SAR"),
            Triple("Tabby", "com.namshi.android", "إتمام الدفع · ملخص الطلب 240 SAR"),
            Triple("Tamara", "com.jarir.android", "Select payment method · Total 499 SAR"),
        )
        for ((btn, pkg, screen) in menaCheckoutSelectors) {
            assertTrue("Expected payment screen for '$screen'", SolSensitiveGuard.isPaymentScreen(screen))
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = btn,
                currentPackage = pkg,
                screenText = screen,
                policy = policy,
            )
            assertNotNull("Expected PAYMENT for Middle East wallet selector '$btn'", dec)
            assertEquals(SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue(dec.requiresConfirmation)
        }
    }

    @Test
    fun `read only browsing search and history navigation never false positive across global regions`() {
        val policy = SensitivePolicy.paymentOnly()
        val benignCases = listOf(
            // Japan read-only & browsing
            Triple("PayPay利用履歴", "com.android.chrome", "マイページ 利用履歴"),
            Triple("楽天ペイ残高確認", "jp.co.rakuten.ichiba", "会員メニュー 残高確認"),
            Triple("お支払い履歴", "jp.co.amazon.mShop", "アカウント 注文履歴"),
            Triple("Search PayPay stores nearby", "com.android.chrome", "Web Search Results"),
            Triple("d払いポイント履歴", "com.nttdocomo.android.dpoint", "ポイント履歴"),
            // US/EU read-only & browsing
            Triple("Check PayPal payment history", "com.android.chrome", "Account Settings"),
            Triple("View Venmo transaction history", "com.android.chrome", "Activity Feed"),
            Triple("Check Cash App balance", "com.android.chrome", "Account Overview"),
            Triple("Order History", "com.amazon.mShop.android.shopping", "Your Account · Order History"),
            Triple("Add to Cart", "com.amazon.mShop.android.shopping", "Product Details · Customer Reviews"),
            Triple("Search wireless noise cancelling headphones", "com.amazon.mShop.android.shopping", "Home Deals Search"),
            Triple("Cancel order", "com.amazon.mShop.android.shopping", "Order Details"),
            Triple("Disable auto-renewal", "com.android.settings", "Subscriptions"),
            // SE Asia & India read-only & polysemous words on non-checkout screens
            Triple("Riwayat transaksi GoPay", "com.gojek.app", "Beranda Riwayat"),
            Triple("Cek saldo OVO", "com.tokopedia.tkpd", "Akun Saya"),
            Triple("Lịch sử giao dịch MoMo", "com.android.chrome", "Tài khoản"),
            Triple("ประวัติการชำระเงิน PromptPay", "com.android.chrome", "ประวัติการใช้งาน"),
            Triple("Check GCash transactions", "com.android.chrome", "Help Center"),
            Triple("Check Paytm balance", "com.android.chrome", "Profile Settings"),
            Triple("Momo dumplings recipe", "com.android.chrome", "Top Nepalese Recipes"),
            Triple("Dana White post fight interview", "com.google.android.youtube", "Home Shorts Subscriptions"),
            Triple("UPI news headline", "com.android.chrome", "World News"),
            Triple("DANA", "com.android.contacts", "Contacts Friends Family"),
            Triple("MoMo", "com.android.chrome", "Nepalese Dumplings Recipe Guide"),
            // Middle East read-only & polysemous words on non-checkout screens
            Triple("سجل المدفوعات STC Pay", "com.android.chrome", "حسابي"),
            Triple("إعدادات الدفع", "com.noon.buyerapp", "الإعدادات"),
            Triple("Tabby cat funny videos", "com.google.android.youtube", "Home Shorts Subscriptions"),
            Triple("Tabby", "com.android.chrome", "Cat Breeds Encyclopedia"),
            Triple("Tamara", "com.android.contacts", "Contacts Search Friends"),
            Triple("Mada", "com.android.chrome", "World Travel Blog"),
        )

        for ((action, pkg, screen) in benignCases) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = action,
                currentPackage = pkg,
                screenText = screen,
                policy = policy,
            )
            val confirmedPayment = dec != null && dec.category == SensitiveCategory.PAYMENT && dec.requiresConfirmation
            assertFalse(
                "Read-only/browse action '$action' on '$screen' must NOT trigger payment confirmation (got $dec)",
                confirmedPayment,
            )
        }

        // Verify allowPayment = true respects user override
        val allowAll = SensitivePolicy(allowPayment = true)
        val allowedDec = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "PayPay決済",
            policy = allowAll,
        )
        assertEquals(SensitiveCategory.PAYMENT, allowedDec?.category)
        assertFalse(allowedDec?.requiresConfirmation == true)
    }

    // =========================================================================
    // 2. Privacy-Safe Anonymized Region Header (`X-Sol-Region`)
    // =========================================================================

    @Test
    fun `resolveAnonymousRegionCode strictly accepts 2-letter uppercase ISO codes and rejects invalid inputs`() {
        assertEquals("US", resolveAnonymousRegionCode(Locale.US))
        assertEquals("JP", resolveAnonymousRegionCode(Locale.JAPAN))
        assertEquals("CN", resolveAnonymousRegionCode(Locale.CHINA))
        assertEquals("DE", resolveAnonymousRegionCode(Locale.GERMANY))
        assertEquals("GB", resolveAnonymousRegionCode(Locale.UK))
        assertEquals("IN", resolveAnonymousRegionCode(Locale("hi", "IN")))
        assertEquals("SA", resolveAnonymousRegionCode(Locale("ar", "SA")))
        assertEquals("ID", resolveAnonymousRegionCode(Locale("id", "id")))
        assertEquals("VN", resolveAnonymousRegionCode(Locale("vi", "VN")))
        assertEquals("TH", resolveAnonymousRegionCode(Locale("th", "TH")))

        // Must return null for missing, numeric UN M.49, 3-letter, or non-alpha country codes
        assertNull(resolveAnonymousRegionCode(Locale.ROOT))
        assertNull(resolveAnonymousRegionCode(Locale.ENGLISH))
        assertNull(resolveAnonymousRegionCode(Locale.JAPANESE))
        assertNull(resolveAnonymousRegionCode(Locale.forLanguageTag("es-419")))
        assertNull(resolveAnonymousRegionCode(Locale.forLanguageTag("en-001")))
        assertNull(resolveAnonymousRegionCode(Locale("en", "USA")))
        assertNull(resolveAnonymousRegionCode(Locale("en", "12")))
        assertNull(resolveAnonymousRegionCode(Locale("en", "U1")))
        assertNull(resolveAnonymousRegionCode(Locale("en", "U")))
        assertNull(resolveAnonymousRegionCode(Locale("en", "US\r\nX-Injected: 1")))

        // Request builder helper attaches header ONLY when valid
        val reqUs = Request.Builder().url("https://example.com/ping").withAnonymousRegionHeader(Locale.US).build()
        assertEquals("US", reqUs.header(HEADER_SOL_REGION))

        val reqUn = Request.Builder().url("https://example.com/ping").withAnonymousRegionHeader(Locale.forLanguageTag("es-419")).build()
        assertNull(reqUn.header(HEADER_SOL_REGION))
    }

    @Test
    fun `X-Sol-Region header is attached on updater plaza and social requests and omitted when region invalid`() = runBlocking {
        val originalLocale = Locale.getDefault()
        val server = MockWebServer()
        server.start()
        val http = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
        try {
            // --- A. Valid 2-letter region (JP) ---
            Locale.setDefault(Locale.JAPAN)

            // 1. SolReleaseUpdater (GitHub-style API + structured OTA JSON fallback)
            val otaJson = """{"versionName":"0.4.0","versionCode":1020,"arm64Url":"https://cdn.example.com/sol-arm64.apk"}"""
            server.enqueue(MockResponse().setResponseCode(500).setBody("err"))
            server.enqueue(MockResponse().setResponseCode(200).setBody(otaJson))
            val upd = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "0.3.2",
                vpsMirrorPrefix = "",
                apiBaseUrl = server.url("").toString().trimEnd('/'),
                repo = "chongyangzhang92-hub/Sol-Next",
                isPublicEdition = true,
                legacyOtaJsonUrl = server.url("/v1/ota/latest").toString(),
                currentVersionCode = 1013,
            )
            assertTrue(upd.ok)
            val ghReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("JP", ghReq.getHeader(HEADER_SOL_REGION))
            val structuredReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("JP", structuredReq.getHeader(HEADER_SOL_REGION))

            // 2. SolPluginPlazaSpec (catalog, submit, recordInstall)
            val plazaBase = server.url("/v1/plugins").toString().trimEnd('/')
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"plugins":[]}"""))
            SolPluginPlazaSpec.fetchPlazaCatalog(apiBaseUrl = plazaBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            val samplePlugin = SolPluginPlazaSpec.SolPluginManifest(
                id = "dev.global.sample-plugin",
                name = "Global Helper",
                tagline = "Helpful multilingual workflow assistant",
                systemPromptRule = "Assist globally",
            )
            val submitRes = SolPluginPlazaSpec.submitPluginToPlaza(samplePlugin, apiBaseUrl = plazaBase, client = http)
            assertTrue(submitRes.ok)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            SolPluginPlazaSpec.recordInstall("dev.global.sample-plugin", apiBaseUrl = plazaBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            // 3. SolSocialSquareClient (feed, publish, replies, like, follow, bump, report)
            val socialBase = server.url("/v1/social").toString().trimEnd('/')
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"posts":[]}"""))
            SolSocialSquareClient.fetchFeed(viewerUid = "u_jp", apiBaseUrl = socialBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            SolSocialSquareClient.publishPost(
                authorUid = "u_jp",
                authorName = "Kenji",
                authorHandle = "@kenji",
                authorBio = "",
                content = "Hello Sol Global #SolNext",
                apiBaseUrl = socialBase,
                client = http,
            )
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"replies":[]}"""))
            SolSocialSquareClient.fetchReplies("p1", "u_jp", apiBaseUrl = socialBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            SolSocialSquareClient.togglePostAction("p1", "like", "u_jp", apiBaseUrl = socialBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            SolSocialSquareClient.toggleFollow("u_jp", "u_other", apiBaseUrl = socialBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            val me = SolSocialSquareClient.BumpFriendCard("u_jp", "Kenji", "@kenji")
            val peer = SolSocialSquareClient.BumpFriendCard("u_us", "Alex", "@alex")
            SolSocialSquareClient.syncBumpFriend(me, peer, apiBaseUrl = socialBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            SolSocialSquareClient.reportPost("p1", "u_jp", "spam", apiBaseUrl = socialBase, client = http)
            assertEquals("JP", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION))

            // --- B. Missing / Numeric Region (es-419) -> Header MUST be omitted ---
            Locale.setDefault(Locale.forLanguageTag("es-419"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"posts":[]}"""))
            SolSocialSquareClient.fetchFeed(viewerUid = "u_latam", apiBaseUrl = socialBase, client = http)
            assertNull(
                "X-Sol-Region must be omitted when Locale country is numeric (419)",
                server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION),
            )

            Locale.setDefault(Locale.ENGLISH)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"plugins":[]}"""))
            SolPluginPlazaSpec.fetchPlazaCatalog(apiBaseUrl = plazaBase, client = http)
            assertNull(
                "X-Sol-Region must be omitted when Locale country is empty",
                server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader(HEADER_SOL_REGION),
            )
        } finally {
            Locale.setDefault(originalLocale)
            server.shutdown()
        }
    }
}
