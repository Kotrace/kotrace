package dev.kotrace.ktor.client

import dev.kotrace.TRACEPARENT_HEADER
import dev.kotrace.currentSpan
import dev.kotrace.span
import dev.kotrace.toTraceparent
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodedPath

/**
 * The README's Ktor snippets, compiled against this module. Each `README snippet` region is the README block verbatim
 * (imports aside); the core `ReadmeSnippetsTest` fails if the two drift. Never executed.
 */
@Suppress("unused", "UNUSED_VARIABLE", "UnusedVariable")
internal object ReadmeSnippets {

    private const val pricingUrl = "https://api.example.com/pricing"
    private fun routeTemplateOf(request: HttpRequestBuilder): String = request.url.encodedPath
    private fun show(price: String?) = println(price)

    fun setup() {
        // README snippet: ktor-setup
        val client = HttpClient { install(HttpClientTracing) }

        // traceparent goes on the wire; the span emits http.status, and a code of 400 or more flips it to ERROR.
        suspend fun price(): String = span("pricing.fetch") { client.get(pricingUrl).bodyAsText() }
        // end README snippet
    }

    fun serverSentEvents(client: HttpClient) {
        // README snippet: ktor-sse
        suspend fun prices() = span("pricing.watch") {
            val traceparent = currentSpan()?.toTraceparent()
            client.sse(pricingUrl, request = { traceparent?.let { header(TRACEPARENT_HEADER, it) } }) {
                incoming.collect { event -> show(event.data) }
            }
        }
        // end README snippet
    }

    fun config() {
        // README snippet: ktor-config
        val client = HttpClient {
            install(HttpClientTracing) {
                spanName = { request -> "http ${request.method.value} ${routeTemplateOf(request)}" }  // e.g. /users/{id}
                traits = mapOf("layer" to "network")
            }
        }
        // end README snippet
    }
}
