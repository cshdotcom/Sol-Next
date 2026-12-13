package ai.sol.next.core.plugins

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class HttpToolContractTest {
    private val base=SolHttpTool("lookup","https://api.example.org/v1/search")
    @Test fun noNetworkUntilExplicitUseAndNoQueryInjection() {
        val q="a/b &key=not-a-key 中文 +"
        val r=base.request(q)
        assertEquals("GET",r.method)
        assertEquals(q,r.url.queryParameter("q"))
        assertEquals(1,r.url.querySize)
        assertTrue(r.headers["Authorization"]==null)
        assertEquals("api.example.org",r.url.host)
    }
    @Test fun privacyAndUnsupportedOperationsDoNotCrossTheBoundary() {
        for(url in listOf("http://api.example.org","https://127.0.0.1/a","https://user:pw@api.example.org/",
            "https://api.example.org/?q=fire","https://api.example.org/#abc","file:///ignored")) {
            assertNotNull(url,base.copy(endpoint=url).validate())
        }
        assertNotNull(base.copy(method="DELETE").validate())
        assertNotNull(base.copy(method="JSON-RPC").validate())
        assertTrue(runCatching {base.request("abc","bad\nvalue")}.isFailure)
    }
    @Test fun parameterIsALiteralAndAuthorizationIsNeverPartOfTheManifest() {
        val action=base.copy(method="JSON-RPC",rpcMethod="calendar.lookup",argument="name")
        val raw="\"} , \"override\":true"
        val auth="testOnly"
        val request=action.request(raw,auth)
        val b=Buffer()
        request.body!!.writeTo(b)
        val body=Json.parseToJsonElement(b.readUtf8()).jsonObject
        assertEquals("Bearer "+auth,request.headers["Authorization"])
        assertEquals("calendar.lookup",body["method"]!!.jsonPrimitive.content)
        assertEquals(raw,body["params"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(1,body["params"]!!.jsonObject.size)
        assertFalse(action.toString().contains(auth))
    }
}
