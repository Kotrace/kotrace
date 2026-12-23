package dev.kotrace.bridge

import dev.kotrace.Kotrace
import dev.kotrace.ScopeContext
import dev.kotrace.Span
import dev.kotrace.SpanCollector
import dev.kotrace.SpanContext
import dev.kotrace.TraceConfig
import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.TracePolicy
import dev.kotrace.currentSpan
import dev.kotrace.currentThreadCollector
import dev.kotrace.currentThreadConfig
import dev.kotrace.currentThreadScopeId
import dev.kotrace.currentThreadSpan
import dev.kotrace.event.TraceRecord
import dev.kotrace.event.log
import dev.kotrace.span
import dev.kotrace.withScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.concurrent.thread

/**
 * [TraceHandoff] (ADR-023): capture a flow's trace context on its coroutine thread, then open spans and emit
 * against it from a plain thread where no mirror is live: the shape the OkHttp interceptor relies on.
 */
@OptIn(NonSuspendTracingBridge::class)
class TraceHandoffTest {

    @Before fun clean() = Kotrace.resetForTest()
    @After fun reset() = Kotrace.resetForTest()

    private class CollectingLive : LiveAdapter {
        override val policy = object : TracePolicy {}
        val records = CopyOnWriteArrayList<TraceRecord>()
        override fun onLive(record: TraceRecord) {
            records += record
        }
    }

    /** Runs [block] on a fresh thread: no coroutine, so every thread mirror reads null there. */
    private fun <T> onPlainThread(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }

    /** Opens [name] under the captured context, as the OkHttp interceptor does. */
    private fun TraceHandoff.openSpan(name: String): Span =
        startSpan(name, parent = parent, collector = collector, scopeId = scopeId)

    @Test fun `nothing to consume a span - no span, no collector, no live adapter - captures null`() {
        assertNull(TraceHandoff.captureOrNull())
    }

    @Test fun `a process-wide live adapter is enough to capture`() {
        Kotrace.install(listOf(CollectingLive()))
        assertNotNull(TraceHandoff.captureOrNull())
    }

    @Test fun `a span opened from another thread is a collected child of the captured parent`() = runTest {
        val collector = SpanCollector()
        var parent: Span? = null
        val handoff = withContext(collector) {
            span("caller") {
                parent = currentSpan()
                TraceHandoff.captureOrNull()!!
            }
        }

        val child = onPlainThread { handoff.openSpan("bridge").also { it.end() } }

        assertEquals(parent!!.traceId, child.traceId)
        assertEquals(parent!!.spanId, child.parentId)
        assertTrue("registered into the captured collector", collector.spans.any { it === child })
    }

    @Test fun `withCapturedConfig routes emits to the flow's override, then restores the thread`() = runTest {
        val global = CollectingLive()
        val flowOverride = CollectingLive()
        Kotrace.install(listOf(global))
        val handoff = withContext(SpanCollector() + TraceConfig(listOf(flowOverride))) { TraceHandoff.captureOrNull()!! }

        val seenAfter = onPlainThread {
            handoff.withCapturedConfig { handoff.openSpan("bridge").log { "on the flow's configuration" } }
            currentThreadConfig()
        }

        assertEquals(1, flowOverride.records.size)
        assertTrue("nothing leaks to the process-wide adapter", global.records.isEmpty())
        assertNull("the thread's mirror is restored after the block", seenAfter)
    }

    @Test fun `withCapturedContext mirrors the whole captured context onto another thread, then restores it`() = runTest {
        val collector = SpanCollector()
        val config = TraceConfig(emptyList())
        var parent: Span? = null
        val handoff = withContext(collector + config) {
            withScope("journey-1") {
                span("caller") {
                    parent = currentSpan()
                    TraceHandoff.captureOrNull()!!
                }
            }
        }

        val (inside, after) = onPlainThread {
            val inside = handoff.withCapturedContext {
                listOf(currentThreadSpan(), currentThreadCollector(), currentThreadConfig(), currentThreadScopeId())
            }
            inside to listOf(currentThreadSpan(), currentThreadCollector(), currentThreadConfig(), currentThreadScopeId())
        }

        assertEquals("each thread read returns what it did at capture", listOf(parent, collector, config, "journey-1"), inside)
        assertEquals("the thread's mirrors are restored after the block", listOf(null, null, null, null), after)
    }

    @Test fun `withCapturedContext mirrors the ambient scope only, so the fallback still resolves at emit`() = runTest {
        Kotrace.install(emptyList(), fallbackScopeId = { "session-1" })
        val handoff = withContext(SpanCollector()) { TraceHandoff.captureOrNull()!! }

        val mirrored = onPlainThread { handoff.withCapturedContext { currentThreadScopeId() } }

        assertEquals("the fallback is resolved into scopeId", "session-1", handoff.scopeId)
        assertNull("but never mirrored as if it were ambient", mirrored)
    }

    @Test fun `with no override captured, emits resolve the process-wide configuration as usual`() = runTest {
        val global = CollectingLive()
        Kotrace.install(listOf(global))
        val handoff = withContext(SpanCollector()) { TraceHandoff.captureOrNull()!! }

        onPlainThread { handoff.withCapturedConfig { handoff.openSpan("bridge").log { "x" } } }

        assertEquals("x", (global.records.single() as dev.kotrace.event.LogRecord).message)
    }

    @Test fun `a handoff captured outside any scope carries the fallback scope to another thread`() = runTest {
        var session = "session-1"
        Kotrace.install(listOf(CollectingLive()), fallbackScopeId = { session })
        val handoff = withContext(SpanCollector()) { TraceHandoff.captureOrNull()!! }
        session = "session-2"

        val bridged = onPlainThread { handoff.openSpan("bridge").also { it.end() } }

        assertEquals("resolved once, at capture", "session-1", handoff.scopeId)
        assertEquals("session-1", bridged.scopeId)
    }

    @Test fun `startSpan defaults to the fallback scope, and an explicit null opens with none`() {
        Kotrace.install(emptyList(), fallbackScopeId = { "session-1" })

        val defaulted = onPlainThread { startSpan("defaulted").also { it.end() } }
        val unscoped = onPlainThread { startSpan("unscoped", scopeId = null).also { it.end() } }

        assertEquals("session-1", defaulted.scopeId)
        assertNull("an explicit argument is taken as given", unscoped.scopeId)
    }

    @Test fun `asCoroutineContext starts a coroutine on another dispatcher in the captured trace`() = runTest {
        val collector = SpanCollector()
        val config = TraceConfig(emptyList())
        var parent: Span? = null
        val handoff = withContext(collector + config) {
            withScope("journey-1") {
                span("caller") {
                    parent = currentSpan()
                    TraceHandoff.captureOrNull()!!
                }
            }
        }

        val (child, seenConfig) = onPlainThread {
            runBlocking(Dispatchers.Default + handoff.asCoroutineContext()) {
                span("refresh") { currentSpan()!! to currentThreadConfig() }
            }
        }

        assertEquals(parent!!.traceId, child.traceId)
        assertEquals(parent!!.spanId, child.parentId)
        assertEquals("journey-1", child.scopeId)
        assertTrue("registered into the captured collector", collector.spans.any { it === child })
        assertTrue("the flow's configuration override applies", seenConfig === config)
    }

    @Test fun `asCoroutineContext holds only the parts that were captured`() {
        Kotrace.install(listOf(CollectingLive()))

        val handoff = onPlainThread { TraceHandoff.captureOrNull()!! }

        assertEquals(EmptyCoroutineContext, handoff.asCoroutineContext())
    }

    @Test fun `asCoroutineContext carries the ambient scope only, so the fallback resolves when a span opens`() = runTest {
        var session = "session-1"
        Kotrace.install(emptyList(), fallbackScopeId = { session })
        val handoff = withContext(SpanCollector()) { span("caller") { TraceHandoff.captureOrNull()!! } }
        session = "session-2"

        val context = handoff.asCoroutineContext()
        val child = onPlainThread { runBlocking(context) { span("refresh") { currentSpan()!! } } }

        assertNull("never carried as if it were ambient", context[ScopeContext])
        assertNotNull(context[SpanContext])
        assertEquals("resolved when the span opens", "session-2", child.scopeId)
    }
}
