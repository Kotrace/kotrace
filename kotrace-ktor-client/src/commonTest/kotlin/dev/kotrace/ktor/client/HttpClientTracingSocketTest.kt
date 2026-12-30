package dev.kotrace.ktor.client

import dev.kotrace.Kotrace
import dev.kotrace.SpanStatus
import dev.kotrace.TRACEPARENT_HEADER
import dev.kotrace.currentCollector
import dev.kotrace.currentSpan
import dev.kotrace.toTraceparent
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sse.sse
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.sse.SSE as ServerSSE
import io.ktor.server.websocket.WebSockets as ServerWebSockets

/**
 * The plugin over a real socket, on one [engine] for each subclass. A request that fails, times out or is cancelled, and
 * a stream that opens, stays open and closes, end as they do without the plugin.
 */
abstract class HttpClientTracingSocketTest(private val engine: HttpClientEngineFactory<*>) {

    internal val sink = Sink()

    @BeforeTest fun install() {
        Kotrace.resetForTest()
        Kotrace.install(listOf(sink))
    }

    @AfterTest fun reset() = Kotrace.resetForTest()

    @Test fun aRequestCarriesTraceparent() = served {
        val flow = flow { client.get("http://$host/hello").bodyAsText() }

        assertEquals("hi", flow.result.getOrThrow())
        assertEquals("200", flow.http.single().attributes[HttpClientSpan.STATUS])
        assertEquals(listOf<String?>(flow.http.single().toTraceparent()), received)
    }

    @Test fun aRefusedConnectionIsRecordedWithNoStatus() = served {
        // Nothing listens on port 1.
        val untraced = runCatching { client.get("http://127.0.0.1:1/") }.exceptionOrNull()

        val flow = flow { client.get("http://127.0.0.1:1/") }

        assertNotNull(untraced)
        assertEquals(untraced::class, flow.failure!!::class)
        val http = flow.http.single()
        assertEquals(SpanStatus.ERROR, http.status)
        assertEquals(null, http.attributes[HttpClientSpan.STATUS])
        assertTrue(sink.exceptions.any { it.operation == "http GET" })
    }

    @Test fun aRequestTimeoutIsRecordedAsTheTimeout() = served {
        val flow = flow { client.get("http://$host/slow") { timeout { requestTimeoutMillis = 100 } } }

        assertIs<HttpRequestTimeoutException>(flow.failure)
        assertEquals(SpanStatus.ERROR, flow.http.single().status)
        assertTrue(sink.exceptions.isNotEmpty())
        assertTrue(sink.exceptions.all { it.throwable is HttpRequestTimeoutException }, "${sink.exceptions}")
    }

    @Test fun aSocketTimeoutIsRecordedAsItIsThrown() = served {
        val untraced = runCatching { client.get("http://$host/slow") { timeout { socketTimeoutMillis = 100 } } }.exceptionOrNull()

        val flow = flow { client.get("http://$host/slow") { timeout { socketTimeoutMillis = 100 } } }

        // An engine that does not apply this timeout waits for the answer, traced or not.
        assertEquals(untraced?.let { it::class }, flow.failure?.let { it::class })
        assertEquals(if (untraced == null) SpanStatus.OK else SpanStatus.ERROR, flow.http.single().status)
        assertEquals(setOfNotNull(untraced?.let { it::class }), sink.exceptions.map { it.throwable::class }.toSet())
    }

    @Test fun aCancelledCallerEndsTheSpanCancelledAndRecordsNothing() = served {
        lateinit var flow: Flow<*>
        coroutineScope {
            val caller = launch { flow = flow { client.get("http://$host/slow") } }
            slowArrived.receive()
            caller.cancelAndJoin()
        }

        assertIs<CancellationException>(flow.failure)
        assertEquals(SpanStatus.CANCELLED, flow.http.single().status)
        assertEquals(emptyList(), sink.exceptions)
    }

    /**
     * Ktor sends an `sse { }` request, and a `webSocketSession()` one, from the client's own scope: the caller's trace
     * does not reach the plugin, which leaves the request alone. A `traceparent` set by hand then passes.
     */
    @Test fun serverSentEventsAreUntracedAndKeepAHeaderSetByHand() = served {
        suspend fun events(): List<String?> {
            var seen = emptyList<String?>()
            val span = currentSpan()
            client.sse("http://$host/events", request = { span?.let { header(TRACEPARENT_HEADER, it.toTraceparent()) } }) {
                seen = incoming.map { it.data }.toList()
            }
            return seen
        }
        val untraced = events()

        val flow = flow { events() }

        assertEquals(listOf<String?>("0", "1", "2"), flow.result.getOrThrow())
        assertEquals(untraced, flow.result.getOrThrow())
        assertEquals(emptyList(), flow.http)
        assertEquals(listOf(null, flow.root.toTraceparent()), received)
    }

    /**
     * A traced [client] and the server at [host]. [received] is the `traceparent` of each request, and [slowArrived] has
     * an element for each one that reached `/slow`, which answers after two seconds.
     */
    protected class Served(val client: HttpClient, val host: String, val received: List<String?>, val slowArrived: Channel<Unit>)

    protected fun served(block: suspend Served.() -> Unit) = runTest(timeout = 30.seconds) {
        withContext(Dispatchers.Default) {
            val received = ArrayList<String?>()
            val slowArrived = Channel<Unit>(Channel.UNLIMITED)
            val server = embeddedServer(ServerCIO, port = 0, host = "127.0.0.1") {
                install(ServerWebSockets)
                install(ServerSSE)
                routing {
                    get("/hello") {
                        received += call.request.headers["traceparent"]
                        call.respondText("hi")
                    }
                    get("/slow") {
                        slowArrived.send(Unit)
                        delay(2.seconds)
                        call.respondText("late")
                    }
                    webSocket("/echo") {
                        received += call.request.headers["traceparent"]
                        while (true) {
                            val text = (incoming.receive() as Frame.Text).readText()
                            if (text == "bye") break
                            send(text)
                        }
                        close(CloseReason(CloseReason.Codes.NORMAL, "done"))
                    }
                    sse("/events") {
                        received += call.request.headers["traceparent"]
                        repeat(3) { send(data = "$it") }
                    }
                }
            }
            server.start(wait = false)
            val client = HttpClient(engine) {
                install(HttpClientTracing)
                install(HttpTimeout)
                install(WebSockets)
                install(SSE)
            }
            try {
                Served(client, "127.0.0.1:${server.engine.resolvedConnectors().first().port}", received, slowArrived).block()
            } finally {
                client.close()
                server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
            }
        }
    }
}

/** For an engine that has WebSockets. */
abstract class HttpClientTracingWebSocketTest(engine: HttpClientEngineFactory<*>) : HttpClientTracingSocketTest(engine) {

    @Test fun aWebSocketSessionRunsPastItsSpan() = served {
        suspend fun session(): List<String?> {
            val seen = ArrayList<String?>()
            client.webSocket("ws://$host/echo") {
                // The span ended with the handshake, not with the session. No span outside a trace.
                currentCollector()?.let { assertNotNull(it.spans.last().endNanos) }
                repeat(3) { send("$it"); seen += (incoming.receive() as Frame.Text).readText() }
                send("bye")
                seen += closeReason.await()?.knownReason?.name
            }
            return seen
        }
        val untraced = session()

        val flow = flow { session() }

        assertEquals(listOf<String?>("0", "1", "2", "NORMAL"), flow.result.getOrThrow())
        assertEquals(untraced, flow.result.getOrThrow())
        val http = flow.http.single()
        assertEquals(SpanStatus.OK, http.status)
        assertEquals("101", http.attributes[HttpClientSpan.STATUS])
        assertEquals(listOf(null, http.toTraceparent()), received)
    }

    @Test fun aDetachedWebSocketSessionIsUntraced() = served {
        val flow = flow {
            val session = client.webSocketSession("ws://$host/echo")
            session.send("bye")
            session.closeReason.await()?.code
        }

        assertEquals(CloseReason.Codes.NORMAL.code, flow.result.getOrThrow())
        assertEquals(emptyList(), flow.http)
        assertEquals(listOf<String?>(null), received)
    }
}

/** Ktor's own engine, on every platform. */
class CioSocketTest : HttpClientTracingWebSocketTest(CIO)

/** The engine most apps on this platform use: OkHttp on the JVM, Darwin on iOS. */
class PlatformEngineSocketTest : HttpClientTracingWebSocketTest(platformEngine)
