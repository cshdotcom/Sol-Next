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
