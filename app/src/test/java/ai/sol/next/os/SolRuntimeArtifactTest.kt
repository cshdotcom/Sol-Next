// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolRuntimeArtifactTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = MessageDigest.getInstance("SHA-256").digest("abcdef".toByteArray())
        .joinToString("") { "%02x".format(it) }
    @Test fun automaticFetchPreservesOffsetThroughGatewayAndResumes() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        File(temp.root, "$hash.part").writeText("abc")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(502))
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "3"))
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range","bytes 3-5/6").setBody("def"))
            val request = Request.Builder().url(server.url("/file")).build()
            val waits = mutableListOf<Long>()
            assertTrue(artifact.fetchOnOpen(OkHttpClient(), { request }, { true }, {}) { waits.add(it) })
            assertEquals(listOf(750L,3000L), waits)
            repeat(3) { assertEquals("bytes=3-", server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)?.getHeader("Range")) }
            assertEquals("abcdef", artifact.ready.readText())
            assertTrue(artifact.fetchOnOpen(OkHttpClient(), { error("already ready") }, { true }, {}) {})
        }
    }

    @Test fun autoFetchPausesWhenLeavingOrNetworkChangesAndReusesVerifiedBytes() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        var allowed = true
        var attempts = 0
        assertFalse(artifact.fetchOnOpen(OkHttpClient(), {
            attempts++; throw java.net.SocketTimeoutException()
        }, { allowed }, {}) { allowed = false })
        assertEquals(1, attempts)
        assertFalse(artifact.ready.exists())
        File(temp.root, "$hash.part").writeText("abcdef")
        assertTrue(artifact.fetchOnOpen(OkHttpClient(), { error("no transfer needed") }, { true }, {}) {})
        assertTrue(artifact.valid())
    }

    @Test fun staleConnectionAfterGatewayFailureResumesWithoutDiscardingPartial() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root, hash)
        File(temp.root, "$hash.part").writeText("abc")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After","1"))
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 3-5/6").setBody("def"))
            val request = Request.Builder().url(server.url("/file")).build()
            var attempts = 0
            val waits = mutableListOf<Long>()
            val complete = artifact.fetchOnOpen(OkHttpClient(), {
                if (++attempts == 2) {
                    throw IOException("unexpected end of stream on http://localhost/...", java.io.EOFException())
                }
                request
            }, { true }, {}) { waits.add(it) }
            assertTrue(complete)
            assertEquals(listOf(1000L,1500L), waits)
            assertEquals(3, attempts)
            assertEquals(2, server.requestCount)
            repeat(2) { assertEquals("bytes=3-", server.takeRequest().getHeader("Range")) }
            assertTrue(artifact.valid())
        }
    }

    @Test fun permanentOutageStopsAfterThreeDelays() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        var attempts = 0
        val waits = mutableListOf<Long>()
        assertFalse(artifact.fetchOnOpen(OkHttpClient(), {
            attempts++; throw java.net.UnknownHostException()
        }, { true }, {}) { waits.add(it) })
        assertEquals(4, attempts)
        assertEquals(listOf(750L,1500L,3000L), waits)
        assertFalse(artifact.ready.exists())
    }

    @Test fun autoFetchNeverRetriesRejectedPermissionOrBadBytes() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        MockWebServer().use { server ->
            val request = Request.Builder().url(server.url("/file")).build()
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(MockResponse().setBody("wrong"))
            val client = OkHttpClient()
            val errors = List(2) {
                runCatching { artifact.fetchOnOpen(client, { request }, { true }, {}) { error("must stop") } }.exceptionOrNull()
            }
            assertTrue(errors[0] is IOException)
            assertTrue(errors[1] is SecurityException)
            assertEquals(2, server.requestCount)
            assertFalse(artifact.ready.exists())
        }
    }

    @Test fun longRateLimitDoesNotCauseRapidRequests() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        var attempts = 0
        assertFalse(artifact.fetchOnOpen(OkHttpClient(), {
            attempts++; throw SolRuntimeArtifact.Transient("HTTP 429","120")
        }, { true }, {}) { error("must pause") })
        assertEquals(1, attempts)
    }

    @Test fun automaticFetchResumesAfterServerCutsTheBody() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root, hash)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("abcdef").setSocketPolicy(
                okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range","bytes 3-5/6").setBody("def"))
            val request = Request.Builder().url(server.url("/file")).build()
            val waits = mutableListOf<Long>()
            assertTrue(artifact.fetchOnOpen(OkHttpClient(), { request }, { true }, {}) { waits.add(it) })
            assertEquals(listOf(750L), waits)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
            assertEquals("abcdef", artifact.ready.readText())
        }
    }

    @Test fun leavingDuringMetadataPreventsTheBodyRequest() = kotlinx.coroutines.runBlocking {
        val artifact = SolRuntimeArtifact(temp.root, hash)
        MockWebServer().use { server ->
            var allowed = true
            val request = Request.Builder().url(server.url("/file")).build()
            assertFalse(artifact.fetchOnOpen(OkHttpClient(), { allowed = false; request },
                { allowed }, {}) { error("no retry") })
            assertEquals(0, server.requestCount)
            assertFalse(artifact.ready.exists())
        }
    }

    @Test fun rejectsInconsistentRangeEvenIfDigestWouldMatch() = download(MockResponse().setResponseCode(206)
        .addHeader("Content-Range","bytes 3-5/9").setBody("def"), false)

    private fun download(response: MockResponse, success: Boolean) {
        val part = File(temp.root,"$hash.part").apply { writeText("abc") }
        val artifact = SolRuntimeArtifact(temp.root,hash)
        MockWebServer().use { server ->
            server.enqueue(response)
            val request = Request.Builder().url(server.url("/file")).build()
            val result = runCatching { artifact.fetch(OkHttpClient(),request) { } }
            assertEquals(success,result.isSuccess)
            assertEquals("bytes=3-",server.takeRequest().getHeader("Range"))
            assertEquals(success,artifact.valid())
            assertFalse(part.exists())
        }
    }
    @Test fun resumesMatchingRange() = download(MockResponse().setResponseCode(206)
        .addHeader("Content-Range","bytes 3-5/6").setBody("def"),true)
    @Test fun replacesOldBytesOnFullResponse() = download(MockResponse().setBody("abcdef"),true)
    @Test fun rejectsIncorrectOffset() = download(MockResponse().setResponseCode(206)
        .addHeader("Content-Range","bytes 2-4/6").setBody("def"),false)
    @Test fun neverPublishesCorruptFile() = download(MockResponse().setBody("other"),false)
    @Test fun importRechecksBeforeUse() {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        artifact.importFile("abcdef".byteInputStream()) {}
        assertTrue(artifact.valid())
        artifact.ready.writeText("modified")
        assertFalse(artifact.valid())
    }
    @Test fun interruptedStreamSurvivesForResume() {
        val artifact = SolRuntimeArtifact(temp.root,hash)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("abc"))
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range","bytes 3-5/6").setBody("def"))
            val req = Request.Builder().url(server.url("/file")).build()
            val client = OkHttpClient()
            val error = runCatching { artifact.fetch(client,req) { throw IOException("offline") } }.exceptionOrNull()
            assertTrue(error is IOException)
            assertFalse(artifact.ready.exists())
            artifact.fetch(client,req) {}
            assertTrue(artifact.valid())
        }
    }
}
