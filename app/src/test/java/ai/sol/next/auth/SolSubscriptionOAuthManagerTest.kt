package ai.sol.next.auth

import ai.sol.next.core.net.SolProviderGateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolSubscriptionOAuthManagerTest {

    @Test
    fun `generates RFC 7636 PKCE verifier and S256 challenge without padding`() {
        val verifier = SolSubscriptionOAuthManager.generatePkceVerifier()
        assertTrue(verifier.length >= 43)
        assertFalse(verifier.contains("="))
        assertFalse(verifier.contains("+"))
        assertFalse(verifier.contains("/"))

        val challenge = SolSubscriptionOAuthManager.computePkceChallengeS256(verifier)
        assertTrue(challenge.length == 43)
        assertFalse(challenge.contains("="))

        val url = SolSubscriptionOAuthManager.buildOpenRouterAuthUrl(challenge)
        assertTrue(url.startsWith("https://openrouter.ai/auth?callback_url="))
        assertTrue(url.contains("code_challenge=$challenge"))
        assertTrue(url.contains("code_challenge_method=S256"))
    }

    @Test
    fun `ships all 16 mainstream official providers with valid HTTPS endpoints and English labels`() {
        val providers = SolSubscriptionOAuthManager.PROVIDERS
        assertEquals(16, providers.size)

        val expectedOrder = listOf(
            "chatgpt_plus",
            "openrouter",
            "github_models",
            "google_ai",
            "claude_pro",
            "deepseek_official",
            "xai_grok",
            "qwen_bailian",
            "kimi_moonshot",
            "zhipu_glm",
            "volc_ark",
            "minimax_official",
            "mistral_ai",
            "groq_cloud",
            "cloudflare_workers_ai",
            "deepseek_sub",
        )
        assertEquals(expectedOrder, providers.map { it.id })
        assertEquals(providers.size, providers.map { it.id }.toSet().size)

        val validCategories = setOf("direct_oauth", "global", "china")
        val forbiddenTerms = listOf("免费体验额度", "免费额度", "免费订阅", "支持免费额度", "重阳", "重陽")

        providers.forEach { spec ->
            assertTrue("baseUrl must be HTTPS for ${spec.id}", spec.baseUrl.startsWith("https://"))
            assertTrue("authPortalUrl must be HTTPS for ${spec.id}", spec.authPortalUrl.startsWith("https://"))
            assertTrue("defaultModel blank for ${spec.id}", spec.defaultModel.isNotBlank())
            assertTrue("name blank for ${spec.id}", spec.name.isNotBlank())
            assertTrue("nameEn blank for ${spec.id}", spec.nameEn.isNotBlank())
            assertTrue("subtitle blank for ${spec.id}", spec.subtitle.isNotBlank())
            assertTrue("subtitleEn blank for ${spec.id}", spec.subtitleEn.isNotBlank())
            assertTrue("badge blank for ${spec.id}", spec.badge.isNotBlank())
            assertTrue("badgeEn blank for ${spec.id}", spec.badgeEn.isNotBlank())
            assertTrue("invalid category ${spec.category} for ${spec.id}", spec.category in validCategories)

            val combinedText = listOf(
                spec.name,
                spec.nameEn,
                spec.subtitle,
                spec.subtitleEn,
                spec.badge,
                spec.badgeEn,
            ).joinToString(" ")
            forbiddenTerms.forEach { term ->
                assertFalse("Forbidden term '$term' found in ${spec.id}", combinedText.contains(term))
            }
        }
    }

    @Test
    fun `chatgpt_plus and openrouter support direct PKCE and chatgpt_plus powers Official Native Skydive`() {
        val chatgpt = SolSubscriptionOAuthManager.PROVIDERS.firstOrNull { it.id == "chatgpt_plus" }
        assertNotNull(chatgpt)
        assertTrue(chatgpt!!.supportsDirectPkce)
        assertTrue(chatgpt.supportsOfficialSkydive)
        assertEquals("direct_oauth", chatgpt.category)
        assertEquals("https://auth.openai.com", chatgpt.authPortalUrl)
        assertEquals("https://api.openai.com/v1", chatgpt.baseUrl)
        assertEquals("gpt-5.3-codex", chatgpt.defaultModel)

        val openrouter = SolSubscriptionOAuthManager.PROVIDERS.firstOrNull { it.id == "openrouter" }
        assertNotNull(openrouter)
        assertTrue(openrouter!!.supportsDirectPkce)
        assertFalse(openrouter.supportsOfficialSkydive)
        assertEquals("direct_oauth", openrouter.category)

        val claude = SolSubscriptionOAuthManager.PROVIDERS.firstOrNull { it.id == "claude_pro" }
        assertNotNull(claude)
        assertEquals(SolProviderGateway.PROTO_ANTHROPIC, claude!!.protocol)

        val nonDirect = SolSubscriptionOAuthManager.PROVIDERS.filterNot { it.id == "chatgpt_plus" || it.id == "openrouter" }
        assertTrue(nonDirect.none { it.supportsDirectPkce })
        assertTrue(nonDirect.none { it.supportsOfficialSkydive })
    }
}
