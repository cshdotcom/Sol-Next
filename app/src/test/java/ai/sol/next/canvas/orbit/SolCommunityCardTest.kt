// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.canvas.orbit.SolCommunityInvite.Asset
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Pure invitation protocol tests. No Android context, saved images, or network calls. */
class SolCommunityCardTest {
    private val source = SolCommunityInvite
    private val expires = 1_799_769_600_000L
    private val manifest = buildJsonObject {
        put("image", "/go/community.png")
        put("expires_at_ms", expires)
        put("name", "codex go 用户群")
    }
    private fun changed(key: String, value: JsonElement) = JsonObject(manifest + (key to value)).toString()

    @Test fun qqGroupNumberAndBundledOriginalMatchTheProvidedInvitation() {
        assertEquals("1121142613", SolCommunityInvite.QQ_GROUP)
        assertEquals("codex-go-qq-1121142613.jpg", SolCommunityInvite.QQ_FILE)
        val image = File("src/main/res/drawable-nodpi/sol_community_qq.jpg")
        val original = if (image.isFile) image else File("app", image.path)
        val digest = MessageDigest.getInstance("SHA-256").digest(original.readBytes())
        assertEquals("133f51bc5f31523a684afcf8dbfccca1ac9659e6b89b649d73bb78a6a8a4c991",
            digest.joinToString("") { "%02x".format(it) })
        assertEquals(setOf(Asset.MANIFEST, Asset.PNG), Asset.entries.toSet())
    }

    @Test fun onlyFixedPublicGetRequestsAndTheRedNotePackageAreUsed() {
        val paths = mapOf(Asset.MANIFEST to "community.json", Asset.PNG to "community.png")
        for ((asset, path) in paths) {
            val request = source.request(asset)
            assertEquals("https://api.solnext.app/go/$path", request.url.toString())
            assertEquals("GET", request.method)
            assertNull(request.body)
            assertEquals(setOf("Accept", "Cache-Control"), request.headers.names())
            assertEquals(asset.mime, request.header("Accept"))
            assertTrue(request.cacheControl.noStore)
            assertTrue(request.cacheControl.noCache)
        }
        assertEquals("com.xingin.xhs", SolCommunityInvite.XHS_PACKAGE)
        assertEquals("xhsdiscover://scan", SolCommunityInvite.XHS_SCAN)
        assertEquals("https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l", SolCommunityInvite.X_GROUP_URL)
        assertEquals("https://x.com/sqr5u4", SolCommunityInvite.X_PROFILE_URL)
        assertEquals("https://github.com/chongyangzhang92-hub/codex-go", SolCommunityInvite.REPOSITORY)
        assertEquals(CommunityChannel.QQ, defaultCommunityChannel("zh-CN"))
        assertEquals(CommunityChannel.QQ, defaultCommunityChannel("zh-TW"))
        assertEquals(CommunityChannel.X, defaultCommunityChannel("en-US"))
        assertEquals(CommunityChannel.X, defaultCommunityChannel("ja-JP"))
    }

    @Test fun midnightInBeijingIsAnExclusiveDeadlineAndTheManifestCanBeRenewed() {
        assertEquals(expires, source.expiry(manifest.toString()))
        assertEquals("2027-01-13 00:00", source.beijingTime(expires))
        assertEquals(1L, source.lifetime(expires, expires - 1, null))
        assertEquals(0L, source.lifetime(expires, expires, null))
        assertEquals(0L, source.lifetime(expires, expires + 1, expires - 1000))
        assertEquals(0L, source.lifetime(expires, expires - 60_000, expires))
        assertEquals(0L, source.lifetime(expires, 0L, null))
        assertEquals(1000L, source.lifetime(expires, expires - 60_000, expires - 1000))
        val renewed = expires + 86_400_000L
        assertEquals(renewed, source.expiry(changed("expires_at_ms", JsonPrimitive(renewed))))
    }

    @Test fun aManifestCannotRedirectTheImageOrForgeItsExpiry() {
        for (path in listOf(
            "https://api.solnext.app/go/community.png", "//example.invalid/q.png", "/go/../go/community.png",
            "content://media/external", "javascript:void(0)", "/go/community.png?key=123", "/go/community.png#fake",
            "/go/community.png\n", "/go/%63ommunity.png",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                source.expiry(changed("image", JsonPrimitive(path)))
            }
        }
        for (time in listOf(JsonNull, JsonPrimitive(-1), JsonPrimitive(expires.toString()),
            JsonPrimitive(expires / 1000), JsonPrimitive(1.5), JsonPrimitive(false))) {
            assertThrows(IllegalArgumentException::class.java) { source.expiry(changed("expires_at_ms", time)) }
        }
        assertThrows(IllegalArgumentException::class.java) { source.expiry(changed("name", JsonPrimitive("other"))) }
    }

    @Test fun onlyCompleteBoundedPngOrJsonResponsesAreAccepted() {
        for (asset in Asset.entries) {
            assertTrue(source.acceptable(asset, 200, asset.mime, asset.maxBytes))
            assertTrue(source.acceptable(asset, 200, asset.mime + "; charset=utf-8", -1))
            assertFalse(source.acceptable(asset, 200, asset.mime, 0))
            assertFalse(source.acceptable(asset, 200, asset.mime, asset.maxBytes + 1))
            assertFalse(source.acceptable(asset, 200, "text/html", 48))
            assertFalse(source.acceptable(asset, 200, null, 48))
            for (code in listOf(204, 206, 301, 302, 307, 403, 404, 410, 503)) {
                assertFalse(source.acceptable(asset, code, asset.mime, 48))
            }
        }
        assertFalse(source.acceptable(Asset.PNG, 200, "image/svg+xml", 120))
        assertTrue(source.validDimensions(1080, 1920))
        assertFalse(source.validDimensions(0, 1600))
        assertFalse(source.validDimensions(5000, 100))
        assertFalse(source.validDimensions(3000, 3000))
        assertFalse(source.validDimensions(Int.MAX_VALUE, Int.MAX_VALUE))
    }
}
