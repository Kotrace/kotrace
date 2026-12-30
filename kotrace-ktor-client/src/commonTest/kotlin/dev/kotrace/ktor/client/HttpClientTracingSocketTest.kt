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
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.sse.SSE as ServerSSE
import io.ktor.server.websocket.WebSockets as ServerWebSockets

/**
 * The plugin over a real socket, on Ktor's own engine and on the one an app on this platform uses: OkHttp on the JVM,
 * Darwin on iOS. A stream opens, stays open and closes as it does without the plugin.
 */
class HttpClientTracingSocketTest {

    private val sink = Sink()

    @BeforeTest fun install() {
        Kotrace.resetForTest()
        Kotrace.install(listOf(sink))
    }

    @AfterTest fun reset() = Kotrace.resetForTest()

    @Test fun aRequestCarriesTraceparentOnCio() = request(CIO)
    @Test fun aRequestCarriesTraceparentOnThePlatformEngine() = request(platformEngine)

    private fun request(engine: HttpClientEngineFactory<*>) = served(engine) { client, host, received ->
        val flow = flow { client.get("http://$host/hello").bodyAsText() }

        assertEquals("hi", flow.result.getOrThrow())
        assertEquals("200", flow.http.single().attributes[HttpClientSpan.STATUS])
        assertEquals(listOf<String?>(flow.http.single().toTraceparent()), received)
    }

    @Test fun aWebSocketSessionRunsPastItsSpanOnCio() = webSocket(CIO)
    @Test fun aWebSocketSessionRunsPastItsSpanOnThePlatformEngine() = webSocket(platformEngine)

    private fun webSocket(engine: HttpClientEngineFactory<*>) = served(engine) { client, host, received ->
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

    /**
     * Ktor sends an `sse { }` request, and a `webSocketSession()` one, from the client's own scope: the caller's trace
     * does not reach the plugin, which leaves the request alone. A `traceparent` set by hand then passes.
     */
    @Test fun serverSentEventsAreUntracedAndKeepAHeaderSetByHandOnCio() = serverSentEvents(CIO)
    @Test fun serverSentEventsAreUntracedAndKeepAHeaderSetByHandOnThePlatformEngine() = serverSentEvents(platformEngine)

    private fun serverSentEvents(engine: HttpClientEngineFactory<*>) = served(engine) { client, host, received ->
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

    @Test fun aDetachedWebSocketSessionIsUntraced() = served(CIO) { client, host, received ->
        val flow = flow {
            val session = client.webSocketSession("ws://$host/echo")
            session.send("bye")
            session.closeReason.await()?.code
        }

        assertEquals(CloseReason.Codes.NORMAL.code, flow.result.getOrThrow())
        assertEquals(emptyList(), flow.http)
        assertEquals(listOf<String?>(null), received)
    }

    /** Runs [block] with a traced client on [engine] and a server; `received` is the `traceparent` of each request. */
    private fun served(
        engine: HttpClientEngineFactory<*>,
        block: suspend (client: HttpClient, host: String, received: List<String?>) -> Unit,
    ) = runTest(timeout = 30.seconds) {
        withContext(Dispatchers.Default) {
            val received = ArrayList<String?>()
            val server = embeddedServer(ServerCIO, port = 0, host = "127.0.0.1") {
                install(ServerWebSockets)
                install(ServerSSE)
                routing {
                    get("/hello") {
                        received += call.request.headers["traceparent"]
                        call.respondText("hi")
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
            val client = HttpClient(engine) { install(HttpClientTracing); install(WebSockets); install(SSE) }
            try {
                block(client, "127.0.0.1:${server.engine.resolvedConnectors().first().port}", received)
            } finally {
                client.close()
                server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
            }
        }
    }
}
