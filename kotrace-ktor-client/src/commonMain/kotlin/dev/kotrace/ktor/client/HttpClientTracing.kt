package dev.kotrace.ktor.client

import dev.kotrace.ReturnVerdict
import dev.kotrace.Span
import dev.kotrace.TRACEPARENT_HEADER
import dev.kotrace.adapter.FaultPhase
import dev.kotrace.bridge.runIsolated
import dev.kotrace.currentCollector
import dev.kotrace.currentSpan
import dev.kotrace.event.log
import dev.kotrace.span
import dev.kotrace.toTraceparent
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.utils.unwrapCancellationException
import io.ktor.http.encodedPath
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelineContext
import io.ktor.util.pipeline.PipelinePhase
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.time.TimeSource

/**
 * The Ktor client plugin that opens one HTTP [Span] **per request sent** and writes its W3C `traceparent` on the wire
 * (ADR-049):
 *
 * ```
 * val client = HttpClient { install(HttpClientTracing) }
 * span("pricing.fetch") { client.get(url).bodyAsText() }
 * ```
 *
 * **One span per request, whatever the install order.** A retry, a redirect hop, a token refresh and the request
 * repeated after it each get their own span, all children of the caller's. A response the `HttpCache` plugin serves
 * without a request opens none.
 *
 * **Only inside a trace.** A call with neither a current span nor a [dev.kotrace.SpanCollector] in its coroutine
 * context passes through untouched: no span and no header. Wrap a lone call in `span` to trace it.
 * Ktor launches the request of an `sse { }` and a `webSocketSession()` in the client's own scope, so those are never
 * traced; they keep a `traceparent` the caller sets by hand. `webSocket { }` is traced.
 *
 * **What the span records.**
 * - The response code as [HttpClientSpan.STATUS], stamped when the response headers arrive. A code of 400 or more ends
 *   the span `ERROR`; a redirect is not a failure.
 * - One **sensitive** breadcrumb when the request is over, with the method, path, code and time: the path can hold user
 *   data. The span's name never holds it ([HttpClientTracingConfig.spanName]).
 * - What the send pipeline waits for. From Ktor 3.2 on, `client.get()` reads the whole body inside it, so its span
 *   includes the download and records a failure there. On Ktor 3.0 and 3.1, and with `prepareGet().execute { }` or
 *   `webSocket { }`, the span ends at the response headers.
 *
 * **It only observes.** The caller receives the response or the exception it would without the plugin. A request
 * timeout reaches the send pipeline as a `CancellationException` whose cause is the timeout: the span records the cause
 * and the original is rethrown. A call its caller cancelled ends its span `CANCELLED` and records no exception
 * (ADR-022). A telemetry fault goes to the `FaultHook` as [FaultPhase.HTTP] (ADR-035); only an armed strict check fails
 * the call, and the response is then closed.
 *
 * **Ktor writes the full URL into some exception messages,** its timeout and `ResponseException` among them. An adapter
 * receives the live `Throwable`, so a crash sink can receive a query string with it.
 */
val HttpClientTracing: ClientPlugin<HttpClientTracingConfig> =
    createClientPlugin("HttpClientTracing", ::HttpClientTracingConfig) {
        val spanName = pluginConfig.spanName
        val traits = pluginConfig.traits.toMap()

        // The send pipeline runs once per request that leaves, so its place needs no install order. `on(Send)` would:
        // it wraps only the plugins installed after it. HttpCache answers in an earlier phase.
        client.sendPipeline.intercept(HttpSendPipeline.Monitoring) {
            if (currentSpan() != null || currentCollector() != null) trace(spanName, traits)
        }

        // Before `Receive`, where Ktor reads the body of a `get()`: a body that fails halfway still leaves the code.
        val responseHead = PipelinePhase("KotraceResponseHead")
        client.sendPipeline.insertPhaseBefore(HttpSendPipeline.Receive, responseHead)
        client.sendPipeline.intercept(responseHead) { call ->
            if (call !is HttpClientCall) return@intercept
            context.attributes.getOrNull(ExchangeKey)?.onResponse(call.response.status.value)
        }
    }

/** One request sent, one span. The rest of the pipeline runs inside it. */
private suspend fun PipelineContext<Any, HttpRequestBuilder>.trace(
    spanName: (HttpRequestBuilder) -> String,
    traits: Map<String, String>,
) {
    val request = context
    val caller = currentSpan()
    // Naming a span must never fail the call.
    val name = runIsolated(FaultPhase.HTTP, "http.span_name", recover = { defaultSpanName(request) }) {
        spanName(request)
    }
    // What the pipeline threw, rethrown as it was whatever the span makes of it.
    var thrown: Throwable? = null
    try {
        span(name, traits, returnVerdictClassifier = Outcome::verdict) {
            val current = currentSpan()
            // Still the caller's span: this one failed to open, and the core has told the FaultHook (ADR-034). The
            // request then carries the caller's id, and nothing is stamped on a span that is not the request's.
            val exchange = if (current == null || current === caller) null else Exchange(current, request)
            if (current != null) inject(current, request, exchange)
            if (exchange != null) request.attributes.put(ExchangeKey, exchange)
            val result = try {
                proceed()
            } catch (t: Throwable) {
                thrown = t
                // Ktor cancels a request that timed out with the timeout as the cause, and unwraps it further out. A
                // cancelled caller is no failure, whatever its cause.
                val cancelled = !currentCoroutineContext().isActive
                val failure = if (cancelled) t else t.unwrapCancellationException()
                exchange?.logEnd(failure, cancelled)
                return@span Outcome.Failed(failure)
            } finally {
                request.attributes.remove(ExchangeKey)
            }
            try {
                exchange?.logEnd()
            } catch (strict: Throwable) {
                // The caller never gets this response, so nothing else would close it and release its connection.
                (result as? HttpClientCall)?.cancel()
                throw strict
            }
            Outcome.Responded(exchange?.code)
        }
    } catch (fromSpan: Throwable) {
        // An armed strict check, already suppressed on the call's own failure when there is one, or a cancellation the
        // span noticed as it closed.
        throw thrown ?: fromSpan
    }
    thrown?.let { throw it }
}

/**
 * Writes [span]'s `traceparent`, over any the caller set: that one would tie the request to an unrelated trace. A trace
 * id that is not a W3C one cannot be written, so the request leaves with no header.
 */
private fun inject(span: Span, request: HttpRequestBuilder, exchange: Exchange?) {
    val traceparent = runIsolated(phase = null, recover = { null }) { span.toTraceparent() }
    if (traceparent != null) {
        request.headers[TRACEPARENT_HEADER] = traceparent
        return
    }
    request.headers.remove(TRACEPARENT_HEADER)
    runIsolated(FaultPhase.HTTP, "http.request.log", recover = {}) {
        exchange?.span?.log { "traceparent omitted: the trace id is not a W3C trace-id" }
    }
}

/** Finds the [Exchange] of a request from the pipeline phase that sees its response. */
private val ExchangeKey = AttributeKey<Exchange>("KotraceHttpExchange")

/** One request on the wire, with the [span] that times it and the response [code], null until the headers arrive. */
private class Exchange(val span: Span, request: HttpRequestBuilder) {
    private val method = request.method.value
    private val path = runIsolated(phase = null, recover = { "" }) { request.url.encodedPath }
    private val start = TimeSource.Monotonic.markNow()

    var code: Int? = null
        private set

    fun onResponse(code: Int) {
        this.code = code
        runIsolated(FaultPhase.HTTP, "http.response.status", recover = {}) {
            span.putAttribute(HttpClientSpan.STATUS, code.toString())
        }
    }

    /** The breadcrumb, sensitive since it holds the path. A strict failure rides [failure] when there is one. */
    fun logEnd(failure: Throwable? = null, cancelled: Boolean = false) {
        val tookMs = start.elapsedNow().inWholeMilliseconds
        val code = code
        runIsolated(FaultPhase.HTTP, "http.response.log", escaping = failure, recover = {}) {
            span.log(sensitive = true) {
                val response = if (code == null) "" else "$code "
                when {
                    failure == null -> "← $response$method $path (${tookMs}ms)"
                    cancelled -> "✗ $response$method $path: canceled (${tookMs}ms)"
                    else -> "✗ $response$method $path: ${failure.message} (${tookMs}ms)"
                }
            }
        }
    }
}

/**
 * How a request ended, as a value the span classifies (ADR-020), so that it can record a failure other than the
 * exception the pipeline then rethrows.
 */
private sealed interface Outcome {
    /** The pipeline returned. [code] is the response's, null when no response passed. */
    class Responded(val code: Int?) : Outcome

    /** The pipeline threw, and [failure] is what the span records. */
    class Failed(val failure: Throwable) : Outcome

    companion object {
        fun verdict(outcome: Outcome): ReturnVerdict = when (outcome) {
            is Failed -> ReturnVerdict.Failure(outcome.failure)
            is Responded -> if ((outcome.code ?: 0) >= 400) ReturnVerdict.Failure(null) else ReturnVerdict.Success
        }
    }
}
