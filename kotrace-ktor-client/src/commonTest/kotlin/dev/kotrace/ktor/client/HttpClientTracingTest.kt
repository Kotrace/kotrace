package dev.kotrace.ktor.client

import dev.kotrace.Kotrace
import dev.kotrace.Span
import dev.kotrace.SpanCollector
import dev.kotrace.SpanContext
import dev.kotrace.SpanStatus
import dev.kotrace.TraceConfig
import dev.kotrace.TraceStatus
import dev.kotrace.UnredactedTraceRead
import dev.kotrace.adapter.FaultPhase
import dev.kotrace.currentCollector
import dev.kotrace.event.LogEvent
import dev.kotrace.event.LogRecord
import dev.kotrace.toTraceparent
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.HttpClientCall
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.providers.BearerTokens
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the plugin promises on every target (ADR-049), against Ktor's mock engine. */
@OptIn(UnredactedTraceRead::class)
class HttpClientTracingTest {

    private val sink = Sink()

    /** The `traceparent` of each request that reached the engine. */
    private val wire = ArrayList<String?>()

    @BeforeTest fun install() {
        Kotrace.resetForTest()
        Kotrace.install(listOf(sink))
    }

    @AfterTest fun reset() = Kotrace.resetForTest()

    /** On a real dispatcher: Ktor's timeouts and the engine run in real time. */
    private fun test(block: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = 30.seconds) { withContext(Dispatchers.Default, block) }

    private fun client(
        config: HttpClientConfig<*>.() -> Unit = { install(HttpClientTracing) },
        handler: suspend MockRequestHandleScope.(attempt: Int, request: HttpRequestData) -> HttpResponseData = { _, _ -> respond("ok") },
    ): HttpClient {
        var attempts = 0
        return HttpClient(MockEngine { request ->
            wire += request.headers["traceparent"]
            handler(attempts++, request)
        }) { config() }
    }

    // One span per request sent

    @Test fun aCallIsAChildSpanWhoseIdIsOnTheWire() = test {
        val client = client()

        val flow = flow { client.get("http://host/a").bodyAsText() }

        assertEquals("ok", flow.result.getOrThrow())
        val http = flow.http.single()
        assertEquals("http GET", http.name)
        assertEquals(flow.root.spanId, http.parentId)
        assertEquals(flow.root.traceId, http.traceId)
        assertEquals(SpanStatus.OK, http.status)
        assertEquals("200", http.attributes[HttpClientSpan.STATUS])
        assertNotNull(http.endNanos)
        assertEquals(listOf<String?>(http.toTraceparent()), wire)
    }

    @Test fun parallelCallsAreSiblings() = test {
        val client = client()

        val flow = flow { coroutineScope { List(20) { async { client.get("http://host/$it") } }.awaitAll() } }

        assertEquals(20, flow.http.size)
        assertTrue(flow.http.all { it.parentId == flow.root.spanId })
    }

    @Test fun aRetryGetsOneSpanPerAttemptWhateverTheInstallOrder() = test {
        val retry: HttpClientConfig<*>.() -> Unit = {
            install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 2); constantDelay(millis = 1, randomizationMs = 0) }
        }
        val orders = listOf<HttpClientConfig<*>.() -> Unit>(
            { install(HttpClientTracing); retry() },
            { retry(); install(HttpClientTracing) },
        )
        for (order in orders) {
            wire.clear()
            val client = client(order) { attempt, _ -> if (attempt < 2) respondError(HttpStatusCode.InternalServerError) else respond("ok") }

            val flow = flow { client.get("http://host/a") }

            assertEquals(listOf("500", "500", "200"), flow.http.map { it.attributes[HttpClientSpan.STATUS] })
            assertEquals(listOf(SpanStatus.ERROR, SpanStatus.ERROR, SpanStatus.OK), flow.http.map { it.status })
            assertEquals(flow.http.map { it.spanId }, wire.map { it!!.spanId() })
            assertEquals(SpanStatus.OK, flow.root.status)
        }
    }

    @Test fun aRedirectHopHasItsOwnSpanAndIsNoFailure() = test {
        val client = client { attempt, _ ->
            if (attempt == 0) respond("", HttpStatusCode.Found, headersOf("Location", "http://host/b")) else respond("ok")
        }

        val flow = flow { client.get("http://host/a") }

        assertEquals(listOf("302", "200"), flow.http.map { it.attributes[HttpClientSpan.STATUS] })
        assertEquals(listOf(SpanStatus.OK, SpanStatus.OK), flow.http.map { it.status })
        assertEquals(flow.http.map { it.spanId }, wire.map { it!!.spanId() })
    }

    @Test fun aTokenRefreshAndTheRepeatedRequestAreSiblingsOfTheRefusedOne() = test {
        val client = client({
            install(HttpClientTracing)
            install(Auth) {
                bearer {
                    loadTokens { BearerTokens("old", "refresh") }
                    refreshTokens {
                        client.post("http://host/refresh") { markAsRefreshTokenRequest() }
                        BearerTokens("new", "refresh")
                    }
                }
            }
        }) { _, request ->
            val allowed = request.url.encodedPath == "/refresh" || request.headers["Authorization"] == "Bearer new"
            if (allowed) respond("ok") else respond("", HttpStatusCode.Unauthorized, headersOf("WWW-Authenticate", "Bearer"))
        }

        val flow = flow { client.get("http://host/a") }

        assertEquals(listOf("http GET", "http POST", "http GET"), flow.http.map { it.name })
        assertEquals(listOf("401", "200", "200"), flow.http.map { it.attributes[HttpClientSpan.STATUS] })
        assertTrue(flow.http.all { it.parentId == flow.root.spanId })
    }

    @Test fun aCacheHitSendsNothingAndOpensNoSpan() = test {
        val client = client({ install(HttpClientTracing); install(HttpCache) }) { _, _ ->
            respond("ok", headers = headersOf("Cache-Control", "max-age=100"))
        }

        val flow = flow { List(2) { client.get("http://host/a").bodyAsText() } }

        assertEquals(listOf("ok", "ok"), flow.result.getOrThrow())
        assertEquals(1, wire.size)
        assertEquals(1, flow.http.size)
    }

    // Only inside a trace

    @Test fun aCallOutsideATraceIsUntouched() = test {
        val client = client()

        client.get("http://host/a")
        client.get("http://host/a") { header("traceparent", "the caller's") }

        assertEquals(listOf(null, "the caller's"), wire)
        assertEquals(emptyList(), sink.live)
        assertEquals(emptyList(), sink.reports)
    }

    @Test fun aCollectorAloneIsATrace() = test {
        val client = client()
        val collector = SpanCollector()

        withContext(collector) { client.get("http://host/a") }

        val http = collector.spans.single()
        assertNull(http.parentId)
        assertEquals(listOf<String?>(http.toTraceparent()), wire)
    }

    // The header

    @Test fun aTraceparentTheCallerSetIsReplaced() = test {
        val client = client()

        val flow = flow { client.get("http://host/a") { header("Traceparent", "00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01") } }

        assertEquals(listOf<String?>(flow.http.single().toTraceparent()), wire)
    }

    @Test fun aTraceIdThatIsNotW3cSendsNoHeader() = test {
        val client = client()
        val collector = SpanCollector()

        withContext(collector + SpanContext(Span("order-7", "s", null, "parent", 0L))) {
            client.get("http://host/a") { header("traceparent", "the caller's") }
        }

        assertEquals(listOf<String?>(null), wire)
        val http = collector.spans.single()
        assertEquals("order-7", http.traceId)
        val omitted = http.events.filterIsInstance<LogEvent>().first()
        assertFalse(omitted.sensitive)
        assertTrue(omitted.message.startsWith("traceparent omitted"))
    }

    // What the span records

    @Test fun aCodeOf400OrMoreIsAnErrorWithNoException() = test {
        val client = client { _, request -> respondError(HttpStatusCode.fromValue(request.url.encodedPath.drop(1).toInt())) }

        val flow = flow { listOf(399, 400, 503).forEach { client.get("http://host/$it") } }

        assertEquals(listOf(SpanStatus.OK, SpanStatus.ERROR, SpanStatus.ERROR), flow.http.map { it.status })
        assertEquals(TraceStatus.OK, sink.reports.single().first)
        assertEquals(emptyList(), sink.exceptions)
    }

    @Test fun eachRequestLeavesOneSensitiveBreadcrumb() = test {
        val client = client { attempt, _ -> if (attempt == 0) respond("ok") else throw IOException("refused") }

        val flow = flow {
            client.get("http://host/users/alice?token=secret")
            client.post("http://host/orders")
        }

        assertIs<IOException>(flow.failure)
        assertEquals(2, sink.logs.size)
        assertTrue(sink.logs.all { it.sensitive })
        assertTrue(Regex("← 200 GET /users/alice \\(\\d+ms\\)").matches(sink.logs[0].message), sink.logs[0].message)
        assertTrue(Regex("✗ POST /orders: refused \\(\\d+ms\\)").matches(sink.logs[1].message), sink.logs[1].message)
        // The code is on the live record too: it is stamped before the breadcrumb.
        assertEquals("200", (sink.live.first() as LogRecord).spanAttributes[HttpClientSpan.STATUS])
        assertTrue(flow.spans.none { span -> "alice" in span.name || span.attributes.values.any { "alice" in it } })
    }

    @Test fun getIncludesTheBodyFromKtor32AndPrepareGetEndsAtTheHeaders() = test {
        val client = client { _, _ -> respond(body { delay(BODY_MILLIS) }) }

        val whole = flow { client.get("http://host/a").bodyAsText() }
        assertEquals("ab", whole.result.getOrThrow())
        assertEquals(GET_READS_THE_BODY_IN_THE_PIPELINE, whole.http.single().durationMillis() >= BODY_MILLIS)

        val streamed = flow {
            client.prepareGet("http://host/a").execute { response ->
                assertNotNull(currentCollector()!!.spans.last().endNanos)
                response.bodyAsText()
            }
        }
        assertEquals("ab", streamed.result.getOrThrow())
    }

    @Test fun aBodyThatFailsHalfwayLeavesTheCodeAndIsRecordedWhereItIsRead() = test {
        val client = client { _, _ -> respond(body { throw IOException("reset") }) }

        val flow = flow { client.get("http://host/a").bodyAsText() }

        assertNotNull(flow.failure)
        val http = flow.http.single()
        assertEquals("200", http.attributes[HttpClientSpan.STATUS])
        assertEquals(SpanStatus.ERROR, flow.root.status)
        if (GET_READS_THE_BODY_IN_THE_PIPELINE) {
            assertEquals(SpanStatus.ERROR, http.status)
            assertTrue(sink.exceptions.any { it.operation == "http GET" })
            assertTrue(sink.logs.single().message.startsWith("✗ 200 GET /a: "), sink.logs.single().message)
        } else {
            assertEquals(SpanStatus.OK, http.status)
            assertEquals(setOf<String?>("flow"), sink.exceptions.map { it.operation }.toSet())
        }
    }

    // Failures and cancellation

    private val timeout: HttpClientConfig<*>.() -> Unit = { install(HttpTimeout) { requestTimeoutMillis = 50 } }

    @Test fun aTimeoutIsRecordedAsTheTimeoutNotAsACancellation() = test {
        val client = client({ install(HttpClientTracing); timeout() }) { _, _ -> awaitCancellation() }

        val flow = flow { client.get("http://host/a") }

        assertIs<HttpRequestTimeoutException>(flow.failure)
        assertEquals(SpanStatus.ERROR, flow.http.single().status)
        assertEquals(TraceStatus.ERROR, sink.reports.single().first)
        assertTrue(sink.exceptions.all { it.throwable is HttpRequestTimeoutException })
        assertEquals(if (copiesExceptions) listOf("flow", "http GET") else listOf("http GET"), sink.exceptions.map { it.operation }.sortedBy { it })
    }

    @Test fun theCallerSeesTheSameExceptionWithAndWithoutThePlugin() = test {
        suspend fun seen(traced: Boolean): List<String?> {
            val client = client({ if (traced) install(HttpClientTracing); timeout() }) { _, _ -> awaitCancellation() }
            return generateSequence(flow { client.get("http://host/a") }.failure) { it.cause }.map { it::class.simpleName }.toList()
        }

        assertEquals(seen(traced = false), seen(traced = true))
    }

    @Test fun aTimeoutARetryRecoversLeavesTheTraceOk() = test {
        val client = client({
            install(HttpRequestRetry) { retryOnException(maxRetries = 1, retryOnTimeout = true); constantDelay(millis = 1, randomizationMs = 0) }
            timeout()
            install(HttpClientTracing)
        }) { attempt, _ -> if (attempt == 0) awaitCancellation() else respond("ok") }

        val flow = flow { client.get("http://host/a").bodyAsText() }

        assertEquals("ok", flow.result.getOrThrow())
        assertEquals(listOf(SpanStatus.ERROR, SpanStatus.OK), flow.http.map { it.status })
        assertEquals(TraceStatus.OK, sink.reports.single().first)
    }

    @Test fun aCancelledCallerRecordsNoException() = test {
        val flow = cancelled(cause = null)

        assertIs<CancellationException>(flow.failure)
        assertEquals(SpanStatus.CANCELLED, flow.http.single().status)
        assertEquals(TraceStatus.CANCELLED, sink.reports.single().first)
        assertEquals(emptyList(), sink.exceptions)
        assertTrue(sink.logs.single().message.startsWith("✗ GET /a: canceled ("))
    }

    /** Ktor itself may then throw the cause to its caller, and the span around the call records that. */
    @Test fun aCallerCancelledWithACauseIsNoFailureOfTheHttpSpan() = test {
        val flow = cancelled(cause = IOException("why"))

        assertEquals(SpanStatus.CANCELLED, flow.http.single().status)
        assertTrue(sink.exceptions.all { it.operation == "flow" })
    }

    private suspend fun cancelled(cause: Throwable?): Flow<*> = coroutineScope {
        val sent = CompletableDeferred<Unit>()
        val client = client { _, _ -> sent.complete(Unit); awaitCancellation() }
        var flow: Flow<*>? = null
        val caller = launch { flow = flow { client.get("http://host/a") } }
        sent.await()
        caller.cancel(CancellationException("bye", cause))
        caller.join()
        flow!!
    }

    @Test fun aTimeoutTheCallerSetCancelsTheHttpSpanAndFailsTheOneAroundIt() = test {
        val client = client { _, _ -> awaitCancellation() }

        val flow = flow { withTimeout(50) { client.get("http://host/a") } }

        assertIs<TimeoutCancellationException>(flow.failure)
        assertEquals(SpanStatus.CANCELLED, flow.http.single().status)
        assertEquals(SpanStatus.ERROR, flow.root.status)
        assertTrue(sink.exceptions.all { it.operation == "flow" })
    }

    // Isolation and configuration

    @Test fun aThrowingSpanNameFallsBackAndTellsTheHook() = test {
        val faults = ArrayList<Pair<FaultPhase, String?>>()
        Kotrace.installFaultHook { phase, message, _ -> faults += phase to message }
        val client = client({ install(HttpClientTracing) { spanName = { error("no route") } } })

        val flow = flow { client.get("http://host/a").bodyAsText() }

        assertEquals("ok", flow.result.getOrThrow())
        assertEquals("http GET", flow.http.single().name)
        assertEquals(listOf<Pair<FaultPhase, String?>>(FaultPhase.HTTP to "http.span_name"), faults)
    }

    @Test fun theConfigurationIsReadAtInstall() = test {
        val traits = mutableMapOf("layer" to "network")
        lateinit var installed: HttpClientTracingConfig
        val client = client({
            install(HttpClientTracing) {
                spanName = { request -> "http ${request.method.value} ${if (request.url.encodedPath == "/users/7") "/users/{id}" else "other"}" }
                this.traits = traits
                installed = this
            }
        })
        traits["layer"] = "changed"
        installed.spanName = { "changed" }

        val http = flow { client.get("http://host/users/7") }.http.single()

        assertEquals("http GET /users/{id}", http.name)
        assertEquals(mapOf("layer" to "network"), http.traits)
    }

    @Test fun theSpanReportsToTheFlowsOverride() = test {
        val client = client()
        val override = Sink()

        withContext(TraceConfig(listOf(override))) { flow { client.get("http://host/a") } }

        assertEquals(1, override.logs.size)
        assertEquals(1, override.live.size)
        assertEquals(emptyList(), sink.live)
    }

    @Test fun anArmedStrictCheckFailsTheCallAndClosesTheResponse() = test {
        Kotrace.resetForTest()
        Kotrace.strictWhenNotInstalled()
        lateinit var call: HttpClientCall
        val client = client({
            install(HttpClientTracing)
            install("capture") { sendPipeline.intercept(HttpSendPipeline.Receive) { call = it as HttpClientCall } }
        }) { _, _ -> respond(body { awaitCancellation() }) }

        val failure = runCatching {
            withContext(SpanCollector()) { client.prepareGet("http://host/a").execute { it.bodyAsText() } }
        }.exceptionOrNull()

        assertTrue(failure.isStrict(), "$failure")
        assertTrue(call.coroutineContext.job.isCancelled)
    }

    @Test fun anArmedStrictCheckNeverReplacesTheCallsOwnFailure() = test {
        Kotrace.resetForTest()
        Kotrace.strictWhenNotInstalled()
        val refused = IOException("refused")
        val client = client { _, _ -> throw refused }

        val failure = runCatching { withContext(SpanCollector()) { client.get("http://host/a") } }.exceptionOrNull()

        val chain = generateSequence(failure) { it.cause }.toList()
        assertTrue(chain.any { it === refused })
        // A recovery copy made further out leaves the suppressed failure behind.
        if (!copiesExceptions) assertTrue(refused.suppressedExceptions.single().isStrict())
    }

    /** The strict failure's class is internal to the core. */
    private fun Throwable?.isStrict() = this != null && this::class.simpleName == "StrictNotInstalledException"

    private fun Span.durationMillis(): Long = (endNanos!! - startNanos) / 1_000_000

    /** A body of `a`, then whatever [middle] does, then `b`. */
    private fun body(middle: suspend () -> Unit): ByteReadChannel = CoroutineScope(Dispatchers.Default).writer {
        channel.writeStringUtf8("a")
        channel.flush()
        middle()
        channel.writeStringUtf8("b")
    }.channel

    private companion object {
        const val BODY_MILLIS = 100L
    }
}
