// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedDashboardTest {
    private val root = "https://api.solnext.app"
    private val token = "af".repeat(32)
    private val launch = "$root/go/launch#$token"

    @Test fun launchRequiresExactlyOneFragmentAndHistoryCannotReplayIt() {
        assertTrue(DashboardPolicy.validLaunch(launch))
        assertTrue(DashboardPolicy.allows(launch))
        assertFalse(DashboardPolicy.canReturnTo(launch))
        assertFalse(DashboardPolicy.canReturnTo("$root/go/launch"))
        assertFalse(DashboardPolicy.canReturnTo(null))
        for (bad in listOf(
            "$root/go/launch?code=$token", "$root/go/launch?x#$token", "$root/dashboard#$token",
            "$root/go/launch#${token.uppercase()}", "$launch#", launch.dropLast(1), "$launch\n",
        )) assertFalse(DashboardPolicy.validLaunch(bad))
    }

    @Test fun navigationAllowsTheDashboardItsAssetsAndAccountRequests() {
        for (path in listOf("/", "/dashboard", "/usage?period=week", "/go/credit.js", "/assets/logo.svg", "/go/external-keys")) {
            assertTrue(DashboardPolicy.allows(root + path))
            assertTrue(DashboardPolicy.canReturnTo(root + path))
        }
    }

    @Test fun deniesThirdPartyDestinationsAndAmbiguousAuthorities() {
        for (url in listOf(
            "http://api.solnext.app/dashboard", "https://api.solnext.app.invalid/", "https://api.solnext.app:443/",
            "https://api.solnext.app@invalid.example/", "https://invalid.example@api.solnext.app/",
            "https://api.solnext.app%2Finvalid.example/", "https://api.solnext.app\\@invalid.example/",
            "$root/../dashboard", "$root/x/./dashboard", "$root/\ndashboard", "$root/#bad token",
            "file:///android_asset/index.html", "content://api.solnext.app/", "javascript:void(0)",
            "data:text/plain,hello", "intent://api.solnext.app/", "//api.solnext.app/", "about:blank",
        )) {
            assertFalse(DashboardPolicy.allows(url))
            assertFalse(DashboardPolicy.canReturnTo(url))
        }
    }

    @Test fun coldStartCanOnlyReloadTheStaticGetOnce() {
        val retry = DashboardLaunch(launch)
        retry.started(launch)
        assertTrue(retry.retry("$root/go/launch", "GET", android.webkit.WebViewClient.ERROR_CONNECT))
        assertTrue(retry.pending)
        assertTrue(retry.take() == launch)
        assertTrue(retry.take() == null)
        assertFalse(retry.retry(launch, "GET", android.webkit.WebViewClient.ERROR_TIMEOUT))
    }

    @Test fun noRetryForPostsBadCertificatesOtherTargetsOrAfterExit() {
        val code = android.webkit.WebViewClient.ERROR_IO
        assertFalse(DashboardLaunch(launch).retry(launch, "POST", code))
        assertFalse(DashboardLaunch(launch).retry(launch, "GET", android.webkit.WebViewClient.ERROR_FAILED_SSL_HANDSHAKE))
        assertFalse(DashboardLaunch(launch).retry("$root/go/referral/bind", "GET", code))
        assertFalse(DashboardLaunch(launch).retry("$launch#other", "GET", code))
        val exit = DashboardLaunch(launch)
        assertTrue(exit.retry(launch, "GET", code))
        exit.stop()
        assertTrue(exit.take() == null)
        val navigate = DashboardLaunch(launch)
        assertTrue(navigate.retry(launch, "GET", code))
        navigate.started("$root/dashboard")
        assertTrue(navigate.take() == null)
        assertFalse(navigate.retry(launch, "GET", code))
    }
}
