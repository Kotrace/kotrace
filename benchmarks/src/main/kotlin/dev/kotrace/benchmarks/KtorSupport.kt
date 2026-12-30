package dev.kotrace.benchmarks

import dev.kotrace.TraceConfig
import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.TracePolicy
import dev.kotrace.currentCollector
import dev.kotrace.event.LogRecord
import dev.kotrace.event.TraceRecord
import dev.kotrace.ktor.client.HttpClientTracing
import dev.kotrace.span
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import io.ktor.server.cio.CIO as ServerCIO

/** Answers in memory on the caller's thread, and keeps nothing: `MockEngine` records every request it served. */
@OptIn(InternalAPI::class)
private class InMemoryEngine : HttpClientEngineBase("in-memory") {
    override val config = HttpClientEngineConfig()
    override val dispatcher = Dispatchers.Unconfined

    /** The `traceparent` of the last request. */
    @Volatile var traceparent: String? = null

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        traceparent = data.headers["traceparent"]
        return HttpResponseData(
            HttpStatusCode.OK, GMTDate(0), Headers.Empty, HttpProtocolVersion.HTTP_1_1, ByteReadChannel("ok"), callContext(),
        )
    }
}

/** A debug log sink: it accepts the `sensitive` line of each request and reads its text. */
private class ReadingLogAdapter : LiveAdapter {
    override val policy = object : TracePolicy {
        override val acceptsSensitive = true
    }
    var lines = 0
        private set
    var characters = 0L
        private set

    override fun onLive(record: TraceRecord) {
        if (record is LogRecord) { lines++; characters += record.message.length }
    }
}

/**
 * One `client.get()` per operation, with the plugin or without it.
 *
 * - `context` is `NO_TRACE` (no span around the call), `SPAN` (inside a span, no adapter) or `SPAN_LOG` (inside a span,
 *   with a live adapter reading the request's line).
 * - `transport` is `MEMORY` or `LOOPBACK`, a server over 127.0.0.1. Its client runs on OkHttp, which reuses the
 *   connection: Ktor's CIO engine opens one per request, and a run uses up the ports.
 */
class KtorSession(plugin: Boolean, private val context: String, transport: String) : AutoCloseable {
    private val engine = InMemoryEngine()
    private val adapter = ReadingLogAdapter()
    private val config = TraceConfig(if (context == "SPAN_LOG") listOf(adapter) else emptyList())
    private val server: EmbeddedServer<*, *>? = if (transport != "LOOPBACK") null else {
        embeddedServer(ServerCIO, port = 0, host = "127.0.0.1") { routing { get("/orders") { call.respondText("ok") } } }
            .start(wait = false)
    }
    private val url = "http://127.0.0.1:" + (server?.let { runBlocking { it.engine.resolvedConnectors().first().port } } ?: 80) + "/orders"
    private val client = (if (server == null) HttpClient(engine) else HttpClient(OkHttp)).let { plain ->
        if (plugin) plain.config { install(HttpClientTracing) } else plain
    }

    /** The spans of the last call, for the preflight. */
    var spans = 0
        private set
    val lines get() = adapter.lines
    val traceparent get() = engine.traceparent

    fun call(): Int = runBlocking(config) {
        if (context == "NO_TRACE") client.get(url).bodyAsText().length
        else span("operation") {
            val length = client.get(url).bodyAsText().length
            spans = currentCollector()!!.spans.size
            length
        }
    }

    override fun close() {
        client.close()
        engine.close()
        server?.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }
}
