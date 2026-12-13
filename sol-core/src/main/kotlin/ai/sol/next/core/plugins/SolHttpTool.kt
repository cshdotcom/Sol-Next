package ai.sol.next.core.plugins

import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** Declarative remote tool. The user controls the only parameter. No device data is attached. */
@Serializable
data class SolHttpTool(
    val name:String,
    val endpoint:String,
    val method:String="GET",
    val argument:String="q",
    val rpcMethod:String="",
    val description:String="",
) {
    fun validate():String? {
        if(!key.matches(name) || !key.matches(argument) || description.length>240)
            return "Invalid tool name, argument or description"
        if(method !in setOf("GET","POST","JSON-RPC") ||
            (method=="JSON-RPC" && !key.matches(rpcMethod)) || (method!="JSON-RPC" && rpcMethod.isNotEmpty()))
            return "Invalid HTTP or RPC method"
        val url=endpoint.toHttpUrlOrNull() ?: return "Invalid endpoint"
        if(endpoint.length>2048 || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query!=null || url.fragment!=null || SolBrowserSafetyGuard.validateUrl(endpoint)!=null)
            return "Use a public HTTPS endpoint without credentials, query or fragment"
        return null
    }
    internal fun request(value:String,bearer:String=""):Request {
        require(validate()==null && value.length<=16384)
        val url=checkNotNull(endpoint.toHttpUrlOrNull())
        val builder=Request.Builder().header("Accept","application/json, text/plain")
        if(bearer.isNotEmpty()) {
            require(bearer.length<=4096 && bearer.all{ it.code in 33..126 })
            builder.header("Authorization","Bearer "+bearer)
        }
        if(method=="GET")return builder.url(url.newBuilder().addQueryParameter(argument,value).build()).get().build()
        val args=buildJsonObject { put(argument,value) }
        val body=if(method=="JSON-RPC")buildJsonObject {
            put("jsonrpc","2.0");put("id",1);put("method",rpcMethod);put("params",args)
        } else args
        return builder.url(url).post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    suspend fun call(input:String,bearer:String=""):String=withContext(Dispatchers.IO) {
        val call=client.newCall(request(input,bearer))
        call.execute().use { response ->
            check(response.isSuccessful) { "HTTP "+response.code }
            val stream=checkNotNull(response.body).source()
            check(!stream.request(262145)) {"Response exceeds 256 KiB"}
            val text=stream.readUtf8()
            if(method=="JSON-RPC") {
                val data=Json.parseToJsonElement(text).jsonObject
                check(data["jsonrpc"]==JsonPrimitive("2.0") && data["id"]==JsonPrimitive(1) &&
                    "result" in data && "error" !in data) { "Invalid JSON-RPC response" }
                data.getValue("result").toString()
            } else text
        }
    }
    companion object {
        private val key=Regex("[a-zA-Z][a-zA-Z0-9._-]{0,79}")
        // Independent client: no session cookies, application headers, redirects or write retries.
        private val client by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).proxy(Proxy.NO_PROXY)
                .callTimeout(15,TimeUnit.SECONDS)
                .dns(object:Dns {
                    override fun lookup(hostname:String)=Dns.SYSTEM.lookup(hostname).also { addresses ->
                        if(addresses.isEmpty() || addresses.any{!SolBrowserSafetyGuard.isSafePublicAddress(it)})
                            throw UnknownHostException("Non-public destination")
                    }
                }).build()
        }
    }
}
