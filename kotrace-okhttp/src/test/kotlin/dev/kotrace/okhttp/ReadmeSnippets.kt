package dev.kotrace.okhttp

import dev.kotrace.adapter.TracePolicy
import dev.kotrace.bridge.NonSuspendTracingBridge
import dev.kotrace.span
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * The README's OkHttp snippets, compiled against this module. Each `README snippet` region is the README block
 * verbatim (imports aside); the core `ReadmeSnippetsTest` fails if the two drift. Never executed.
 */
@Suppress("unused", "UNUSED_VARIABLE", "UnusedVariable")
internal object ReadmeSnippets {

    private const val pricingUrl = "https://api.example.com/pricing"
    private fun routeTemplateOf(request: Request): String = request.url.encodedPath
    private suspend fun refreshToken(): String = "new"

    fun setup() {
        // README snippet: okhttp-setup
        // 1. Add the interceptor to the client.
        val http = OkHttpClient.Builder()
            .addInterceptor(TracingInterceptor())
            .build()

        // 2. Wrap the client (a Call.Factory) with the factory; use THIS to make calls.
        val calls: Call.Factory = TracingCallFactory(http)

        // 3. Call inside a span. traceparent goes on the wire; the span emits http.status as an attribute
        //    (to each adapter that accepts HttpSpan.STATUS, never a filter key), and a non-2xx flips it to ERROR.
        suspend fun price(): String = span("pricing.fetch") {
            calls.newCall(Request.Builder().url(pricingUrl).build())
                .execute().use { it.body?.string().orEmpty() }
        }
        // end README snippet
    }

    fun attributes() {
        // README snippet: okhttp-attributes
        val crashPolicy = object : TracePolicy {
            override fun acceptsAttribute(key: String, value: String) = key == HttpSpan.STATUS || key == HttpSpan.OUTCOME
        }
        // end README snippet
    }

    fun spanName(http: OkHttpClient) {
        // README snippet: okhttp-span-name
        val calls = TracingCallFactory(http, spanName = { req -> "http ${req.method} ${routeTemplateOf(req)}" })  // e.g. /users/{id}
        // end README snippet
    }

    @OptIn(NonSuspendTracingBridge::class)
    fun authenticator(http: OkHttpClient) {
        // README snippet: okhttp-authenticator
        val refreshing = http.newBuilder()
            .authenticator { _, response ->
                val trace = response.request.traceHandoff()?.asCoroutineContext() ?: EmptyCoroutineContext
                val token = runBlocking(Dispatchers.IO + trace) { span("token_refresh") { refreshToken() } }
                response.request.newBuilder().header("Authorization", "Bearer $token").build()
            }
            .build()
        // end README snippet
    }
}
