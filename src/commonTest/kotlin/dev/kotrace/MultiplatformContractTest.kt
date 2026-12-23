@file:OptIn(UnredactedTraceRead::class)

package dev.kotrace

import dev.kotrace.adapter.FaultPhase
import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.ReportAdapter
import dev.kotrace.adapter.TracePolicy
import dev.kotrace.event.ExceptionOrigin
import dev.kotrace.event.ExceptionRecord
import dev.kotrace.event.LogRecord
import dev.kotrace.event.TraceRecord
import dev.kotrace.event.addNamed
import dev.kotrace.event.attachException
import dev.kotrace.event.emitLog
import dev.kotrace.event.log
import dev.kotrace.event.toJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What kotrace promises on every target (ADR-047), run on the JVM and on iOS. The JVM's own behavior, the thread mirror
 * and the non-suspend bridge above all, is tested in `jvmTest`.
 */
class MultiplatformContractTest {

    private val installed = Sink()
    private val flow = Sink()

    @BeforeTest fun install() {
        Kotrace.resetForTest()
        Kotrace.install(listOf(installed))
    }

    @AfterTest fun reset() = Kotrace.resetForTest()

    @Test fun aTopLevelSpanReportsItsWholeTreeOnce() = runTest {
        val result = span("root") {
            currentSpan()!!.log { "in root" }
            span("child") { currentSpan()!!.log { "in child" }; 42 }
        }

        assertEquals(42, result)
        assertEquals(listOf("in root", "in child"), installed.live.messages())
        val (status, records) = installed.reports.single()
        assertEquals(TraceStatus.OK, status)
        assertEquals(listOf("in root", "in child"), records.messages())
        assertEquals(1, records.map { it.traceId }.toSet().size)
        assertEquals(records[0].spanId, records[1].parentId)
    }

    @Test fun aFailureIsRethrownUnchangedAndReportedAtItsBirthplace() = runTest {
        val failure = IllegalStateException("user data")

        val thrown = assertFailsWith<IllegalStateException> { span("root") { span("child") { throw failure } } }

        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        val (status, records) = installed.reports.single()
        assertEquals(TraceStatus.ERROR, status)
        val record = records.single() as ExceptionRecord
        assertEquals("child", record.operation)
        assertEquals(ExceptionOrigin.BIRTHPLACE, record.origin)
        // The class name only, never the message.
        assertTrue("\"exception\":\"kotlin.IllegalStateException\"" in record.toJson() || "\"exception\":\"java.lang.IllegalStateException\"" in record.toJson())
        assertFalse("user data" in record.toJson())
    }

    @Test fun aCancellationRecordsNoExceptionAndAnInnerTimeoutDoes() = runTest {
        val entered = CompletableDeferred<Unit>()
        launch { span("cancelled") { entered.complete(Unit); delay(Long.MAX_VALUE) } }.also { entered.await() }.cancelAndJoin()
        assertFailsWith<TimeoutCancellationException> { span("timeout") { withTimeout(1) { delay(Long.MAX_VALUE) } } }

        assertEquals(listOf(TraceStatus.CANCELLED, TraceStatus.ERROR), installed.reports.map { it.first })
        assertEquals(emptyList(), installed.reports[0].second)
        assertEquals("timeout", installed.reports[1].second.single().operation)
    }

    @Test fun aSpanKeepsTheOverrideItOpenedUnderAcrossDispatchers() = runTest {
        withContext(TraceConfig(listOf(flow))) {
            span("outer") {
                withContext(Dispatchers.Default) {
                    currentSpan()!!.log { "outer" }
                    withContext(TraceConfig(emptyList())) { currentSpan()!!.addNamed("still outer") }
                    span("inner") { currentSpan()!!.log { "inner" } }
                }
            }
        }

        assertEquals(3, flow.live.size)
        assertEquals(listOf("outer", "inner"), flow.reports.single().second.messages())
        assertEquals(emptyList(), installed.live)
        assertEquals(emptyList(), installed.reports)
    }

    @Test fun scopesReachSpansEverywhereAndSpanlessEmitsThroughTheMirror() = runTest {
        withContext(Dispatchers.Default + TraceConfig(listOf(flow))) {
            withScope("session-42") {
                assertEquals("session-42", currentScopeId())
                span("in scope") { currentSpan()!!.log { "span" } }
                withMirroredContext { emitLog { "span-less" } }
            }
        }

        assertEquals(listOf("span", "span-less"), flow.live.messages())
        assertEquals(listOf<String?>("session-42", "session-42"), flow.live.map { it.scopeId })
        assertNull(flow.live.last().traceId)
    }

    @Test fun theMirrorIsRestoredWhenItsBlockEnds() = runTest {
        withContext(Dispatchers.Default) {
            withContext(TraceConfig(listOf(flow))) { withMirroredContext { } }
            emitLog { "after" }
        }

        assertEquals(listOf("after"), installed.live.messages())
        assertEquals(emptyList(), flow.live)
    }

    @Test fun parallelChildrenLoseNoSpanAndNoEvent() = runTest {
        var spans = emptyList<Span>()
        withContext(Dispatchers.Default + TraceConfig(emptyList())) {
            span("root") {
                val root = currentSpan()!!
                coroutineScope {
                    List(WORKERS) { worker ->
                        async {
                            span("worker-$worker") {
                                repeat(EVENTS) { event ->
                                    currentSpan()!!.log { "$event" }
                                    root.log { "$worker-$event" }
                                    root.putAttribute("key-$worker-$event", "value")
                                }
                            }
                        }
                    }.awaitAll()
                }
                spans = currentCollector()!!.spans
            }
        }

        assertEquals(WORKERS + 1, spans.size)
        assertEquals(WORKERS + 1, spans.map { it.spanId }.toSet().size)
        val root = spans.single { it.parentId == null }
        assertEquals(WORKERS * EVENTS, root.events.size)
        assertEquals(WORKERS * EVENTS, root.attributes.size)
        assertTrue(spans.filter { it !== root }.all { it.events.size == EVENTS && it.endNanos != null })
    }

    @Test fun contendedAppendsPastTheCapCountEveryDrop() = runTest {
        var root: Span? = null
        withContext(Dispatchers.Default + TraceConfig(emptyList(), maxEventsPerSpan = 10)) {
            span("root") {
                root = currentSpan()
                coroutineScope { List(WORKERS) { async { repeat(EVENTS) { root!!.log { "$it" } } } }.awaitAll() }
            }
        }

        val dropped = WORKERS * EVENTS - 10
        assertEquals(10, root!!.events.size)
        assertEquals(dropped, root!!.droppedEvents)
        assertEquals("$dropped", root!!.attributes[Span.EVENTS_DROPPED_ATTRIBUTE])
    }

    @Test fun attachedFailuresAreUniqueByIdentityNotEquality() = runTest {
        class Equal : RuntimeException() {
            override fun equals(other: Any?) = other is Equal
            override fun hashCode() = 1
        }
        val first = Equal()
        span("root") { attachException(first); attachException(first); attachException(Equal()) }

        assertEquals(2, installed.reports.single().second.size)
    }

    @Test fun aFaultyAdapterStaysContainedAndIsToldToTheHook() = runTest {
        val faults = ArrayList<Pair<FaultPhase, String?>>()
        Kotrace.installFaultHook { phase, message, _ -> faults += phase to message }
        val broken = object : LiveAdapter {
            override val policy = object : TracePolicy {}
            override fun onLive(record: TraceRecord) = error("sink")
        }

        withContext(TraceConfig(listOf(broken, flow))) { span("root") { currentSpan()!!.log { "line" } } }

        assertEquals(listOf("line"), flow.live.messages())
        assertEquals(listOf<Pair<FaultPhase, String?>>(FaultPhase.LIVE to "live.deliver"), faults)
    }

    @Test fun aSpansCollectionsAreReadOnlyViews() {
        val span = Span("t", "s", null, "op", 0L, traits = mapOf("layer" to "data"), links = listOf(TraceLink("other")))
        span.putAttribute("a", "1")
        val attributes = span.attributes
        span.putAttribute("b", "2")

        assertEquals(mapOf("a" to "1", "b" to "2"), attributes)
        listOf(span.traits, attributes).forEach { map ->
            assertRejected { @Suppress("UNCHECKED_CAST") (map as MutableMap<String, String>).put("x", "y") }
        }
        assertRejected { @Suppress("UNCHECKED_CAST") (span.links as MutableList<TraceLink>).clear() }
        assertEquals(1, span.links.size)
        assertEquals(2, span.attributes.size)
    }

    @Test fun mintedIdsAreW3cAndUnique() = runTest {
        val headers = ArrayList<String>()
        repeat(100) { span("root") { headers += currentSpan()!!.toTraceparent() } }

        assertTrue(headers.all { Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01").matches(it) })
        assertEquals(100, headers.toSet().size)
    }

    @Test fun jsonEscapesControlCharacters() = runTest {
        span("root") { currentSpan()!!.log { "quote\" tab\t bell\u0007 ü" } }

        assertTrue("\"message\":\"quote\\\" tab\\t bell\\u0007 ü\"" in installed.live.single().toJson())
    }

    /** A write through a read-only view fails: a rejected cast on one target, a rejected write on another. */
    private fun assertRejected(block: () -> Unit) {
        assertTrue(runCatching(block).isFailure, "a write went through")
    }

    private fun List<TraceRecord>.messages() = filterIsInstance<LogRecord>().map { it.message }

    private class Sink : LiveAdapter, ReportAdapter {
        val live = ArrayList<TraceRecord>()
        val reports = ArrayList<Pair<TraceStatus, List<TraceRecord>>>()

        override val policy = object : TracePolicy {}
        override fun onLive(record: TraceRecord) { live += record }
        override fun onReport(status: TraceStatus, records: Sequence<TraceRecord>) { reports += status to records.toList() }
    }

    private companion object {
        const val WORKERS = 8
        const val EVENTS = 100
    }
}
