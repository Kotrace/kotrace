@file:OptIn(KotraceTestApi::class, NonSuspendTracingBridge::class)

package dev.kotrace

import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.ReportAdapter
import dev.kotrace.adapter.TracePolicy
import dev.kotrace.bridge.NonSuspendTracingBridge
import dev.kotrace.bridge.startSpan
import dev.kotrace.event.LogRecord
import dev.kotrace.event.TraceRecord
import dev.kotrace.event.addException
import dev.kotrace.event.addNamed
import dev.kotrace.event.log
import dev.kotrace.report.reportTrace
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A span keeps the per-flow [TraceConfig] override it opened under, and every emit on it goes there, whatever is
 * overlaid later and whatever thread emits (ADR-047).
 */
class SpanConfigOverrideTest {

    private val installed = Sink()
    private val flow = Sink()
    private val overlay = Sink()

    @Before fun install() {
        Kotrace.resetForTest()
        Kotrace.install(listOf(installed))
    }

    @After fun reset() = Kotrace.resetForTest()

    @Test fun `a configuration overlaid inside an open span applies to the spans opened under it only`() = runTest {
        withContext(TraceConfig(listOf(flow))) {
            span("outer") {
                withContext(TraceConfig(listOf(overlay))) {
                    currentSpan()!!.log { "outer" }
                    span("inner") { currentSpan()!!.log { "inner" } }
                }
            }
        }

        assertEquals(listOf("outer"), flow.live)
        assertEquals(listOf("inner"), overlay.live)
        assertEquals("nothing leaks to the installed adapter", emptyList<String>(), installed.live)
    }

    @Test fun `the report of an overlaid span still goes to the root's adapters`() = runTest {
        withContext(TraceConfig(listOf(flow))) {
            span("outer") {
                withContext(TraceConfig(listOf(overlay))) { span("inner") { currentSpan()!!.log { "inner" } } }
            }
        }

        // An overlay is no privacy boundary: the outer adapters' own policies are.
        assertEquals(listOf("inner"), flow.reported)
        assertEquals(emptyList<String>(), overlay.reported)
    }

    @Test fun `an emit from a thread no coroutine mirrors onto reaches the flow's override`() = runTest {
        withContext(TraceConfig(listOf(flow))) {
            span("upload") {
                val held = currentSpan()!!
                onPlainThread {
                    held.log { "log" }
                    held.addNamed("named")
                    held.addException(IllegalStateException("exception"))
                }
            }
        }

        assertEquals(listOf("log", "NamedRecord", "ExceptionRecord"), flow.live)
        assertEquals(emptyList<String>(), installed.live)
    }

    @Test fun `with no override, an emit takes the installed configuration, resolved at the emit`() = runTest {
        Kotrace.resetForTest()
        val held = collectTrace { span("early") { } }.single()
        Kotrace.install(listOf(installed))

        held.log { "after the install" }

        assertEquals(listOf("after the install"), installed.live)
    }

    @Test fun `startSpan takes the thread's override, else its parent's`() = runTest {
        withContext(TraceConfig(listOf(flow))) {
            span("caller") {
                val parent = currentSpan()!!
                withContext(TraceConfig(listOf(overlay))) { startSpan("on the thread").log { "thread" } }
                onPlainThread { startSpan("off the thread", parent = parent).log { "parent" } }
            }
        }

        assertEquals(listOf("thread"), overlay.live)
        assertEquals(listOf("parent"), flow.live)
    }

    @Test fun `startSpan off the thread takes its parent's event cap too`() = runTest {
        withContext(TraceConfig(emptyList(), maxEventsPerSpan = 7)) {
            span("caller") {
                val parent = currentSpan()!!
                assertEquals(7, onPlainThread { startSpan("bridge", parent = parent) }.maxEvents)
            }
        }
    }

    @Test fun `a span built by hand keeps the override of the thread that built it`() = runTest {
        val outside = Span("t", "outside", null, "outside", startNanos = 0L)
        withContext(TraceConfig(listOf(flow))) {
            val inside = Span("t", "inside", null, "inside", startNanos = 0L)
            inside.log { "inside" }
            onPlainThread { inside.log { "inside, off the thread" } }
            outside.log { "outside" }
        }

        assertEquals(listOf("inside", "inside, off the thread"), flow.live)
        assertEquals(listOf("outside"), installed.live)
    }

    @Test fun `a span in a nested runBlocking keeps the override the thread still mirrors`() = runTest {
        withContext(TraceConfig(listOf(flow))) {
            blockingApi()
        }

        assertEquals(listOf("blocking"), flow.live)
        assertEquals(listOf("blocking"), flow.reported)
        assertEquals(emptyList<String>(), installed.live)
    }

    /** Non-suspend code on the coroutine's thread: its `runBlocking` starts with an empty context. */
    private fun blockingApi() = runBlocking { span("blocking") { currentSpan()!!.log { "blocking" } } }

    @Test fun `a manual report from a plain thread takes the override its first span opened under`() = runTest {
        val collector = SpanCollector()
        withContext(collector + TraceConfig(listOf(flow))) { span("manual") { currentSpan()!!.log { "line" } } }

        onPlainThread { collector.reportTrace(TraceStatus.OK) }

        assertEquals(listOf("line"), flow.reported)
        assertEquals(emptyList<String>(), installed.reported)
    }

    @Test fun `a report of several roots goes to the override of the first one only`() = runTest {
        val collector = SpanCollector()
        withContext(collector) {
            withContext(TraceConfig(listOf(flow))) { span("first") { currentSpan()!!.log { "first" } } }
            withContext(TraceConfig(listOf(overlay))) { span("second") { currentSpan()!!.log { "second" } } }
        }

        onPlainThread { collector.reportTrace(TraceStatus.OK) }

        assertEquals(listOf("first", "second"), flow.reported)
        assertEquals(emptyList<String>(), overlay.reported)
    }

    @Test fun `a first root with no override sends the report to the installed configuration`() = runTest {
        val collector = SpanCollector()
        withContext(collector) {
            span("first") { currentSpan()!!.log { "first" } }
            withContext(TraceConfig(listOf(flow))) { span("second") { currentSpan()!!.log { "second" } } }
        }

        onPlainThread { collector.reportTrace(TraceStatus.OK) }

        assertEquals(listOf("first", "second"), installed.reported)
        assertEquals(emptyList<String>(), flow.reported)
    }

    @Test fun `a manual report under an overlay goes to the calling thread's override`() = runTest {
        val collector = SpanCollector()
        withContext(collector + TraceConfig(listOf(flow))) { span("manual") { currentSpan()!!.log { "line" } } }

        withContext(TraceConfig(listOf(overlay))) { collector.reportTrace(TraceStatus.OK) }

        assertEquals(listOf("line"), overlay.reported)
        assertEquals(emptyList<String>(), flow.reported)
    }

    private fun <T> onPlainThread(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }

    /** Collects what it receives: a log by its message, any other record by its type. */
    private class Sink : LiveAdapter, ReportAdapter {
        val live = CopyOnWriteArrayList<String>()
        val reported = CopyOnWriteArrayList<String>()

        override val policy = object : TracePolicy {}

        override fun onLive(record: TraceRecord) {
            live += label(record)
        }

        override fun onReport(status: TraceStatus, records: Sequence<TraceRecord>) {
            reported += records.map(::label)
        }

        private fun label(record: TraceRecord) = (record as? LogRecord)?.message ?: record::class.java.simpleName
    }
}
