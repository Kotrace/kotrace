package dev.kotrace.ktor.client

import dev.kotrace.Kotrace
import dev.kotrace.SpanStatus
import dev.kotrace.UnredactedTraceRead
import dev.kotrace.adapter.FaultPhase
import dev.kotrace.okhttp.HttpSpan
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(UnredactedTraceRead::class)
class HttpClientTracingJvmTest {

    @Before fun clean() = Kotrace.resetForTest()
    @After fun reset() = Kotrace.resetForTest()

    @Test fun `one policy admits the status of both HTTP integrations`() {
        assertEquals(HttpSpan.STATUS, HttpClientSpan.STATUS)
    }

    @Test fun `a span that fails to open leaves the call alone and stamps nothing on the caller's`() = runTest {
        val faults = mutableListOf<FaultPhase>()
        Kotrace.install(emptyList())
        Kotrace.installFaultHook { phase, _, _ -> faults += phase }
        var header: String? = null
        val client = HttpClient(MockEngine { header = it.headers["traceparent"]; respondError(HttpStatusCode.BadGateway, "down") }) {
            // A null a Java caller could return: the span cannot take it as a name.
            @Suppress("UNCHECKED_CAST")
            install(HttpClientTracing) { spanName = { _: HttpRequestBuilder -> null } as (HttpRequestBuilder) -> String }
        }

        val flow = flow { client.get("http://host/a").bodyAsText() }

        assertEquals("down", flow.result.getOrThrow())
        assertTrue("$faults", FaultPhase.SPAN_OPEN in faults)
        assertEquals(emptyList<Any>(), flow.http)
        assertEquals("the caller's id keeps the backend in the trace", flow.root.spanId, header!!.spanId())
        assertEquals(SpanStatus.OK, flow.root.status)
        assertNull(flow.root.attributes[HttpClientSpan.STATUS])
        assertEquals(emptyList<Any>(), flow.root.events)
    }
}
