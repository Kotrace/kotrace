package dev.kotrace.ktor.client

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.utils.io.KtorDsl

/**
 * What `install(HttpClientTracing) { }` configures. Read once, at install: a later change reaches no client.
 *
 * - [spanName] names the span of each request, `http <METHOD>` by default. The name is a symbol, never the raw URL
 *   (ADR-021): it becomes `operation` on every record, and a path can hold user data. To tell endpoints apart, return a
 *   sanitized route template (`http GET /users/{id}`). When it throws, the span takes the default name and the fault
 *   goes to the `FaultHook`.
 * - [traits] are the fixed filter dimensions of every HTTP span, the ones a policy's `acceptsSpan` reads.
 */
@KtorDsl
class HttpClientTracingConfig internal constructor() {
    var spanName: (HttpRequestBuilder) -> String = ::defaultSpanName
    var traits: Map<String, String> = emptyMap()
}

internal fun defaultSpanName(request: HttpRequestBuilder): String = "http ${request.method.value}"
