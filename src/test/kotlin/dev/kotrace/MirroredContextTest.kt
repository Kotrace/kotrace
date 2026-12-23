@file:OptIn(KotraceTestApi::class)

package dev.kotrace

import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.TracePolicy
import dev.kotrace.event.LogRecord
import dev.kotrace.event.TraceRecord
import dev.kotrace.event.emitLog
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/**
 * [withMirroredContext] puts the coroutine's trace context on the thread for a non-suspend block (ADR-047). The
 * coroutine machinery already does so on the JVM, so these tests clear the mirrors first ([withoutMirrors]) to stand
 * in for a target without it.
 */
class MirroredContextTest {

    @Before fun clean() = Kotrace.resetForTest()
    @After fun reset() = Kotrace.resetForTest()

    @Test fun `a span-less emit takes the coroutine's scope and override`() = runTest {
        val installed = CollectingLive()
        val flow = CollectingLive()
        Kotrace.install(listOf(installed))

        withContext(TraceConfig(listOf(flow))) {
            withScope("session-42") {
                withoutMirrors {
                    emitLog { "bare" }
                    withMirroredContext { emitLog { "mirrored" } }
                }
            }
        }

        assertEquals("the trap it exists for", listOf("bare" to null), installed.logs)
        assertEquals(listOf("mirrored" to "session-42"), flow.logs)
    }

    @Test fun `it mirrors the whole context, then restores the thread`() = runTest {
        val collector = SpanCollector()
        val config = TraceConfig(emptyList())
        withContext(collector + config) {
            withScope("journey-1") {
                span("caller") {
                    val span = currentSpan()
                    withoutMirrors {
                        assertEquals(listOf(span, collector, config, "journey-1"), withMirroredContext(::mirrored))
                        assertEquals("restored", listOf(null, null, null, null), mirrored())
                    }
                }
            }
        }
    }

    @Test fun `on a coroutine's own thread it changes nothing`() = runTest {
        withContext(SpanCollector() + TraceConfig(emptyList())) {
            withScope("journey-1") {
                span("caller") {
                    val before = mirrored()
                    assertEquals(before, withMirroredContext(::mirrored))
                    assertEquals(before, mirrored())
                }
            }
        }
    }

    @Test fun `what the coroutine lacks is mirrored as absent`() = runTest {
        withScope("outer") {
            val inside = runBlocking { withMirroredContext { currentThreadScopeId() } }
            assertEquals(null, inside)
            assertEquals("outer", currentThreadScopeId())
        }
    }

    @Test fun `a throw propagates unchanged and still restores the thread`() = runTest {
        val failure = IllegalStateException("block")
        withoutMirrors {
            val thrown = assertThrows(IllegalStateException::class.java) {
                runBlocking(ScopeContext("journey-2")) { withMirroredContext { throw failure } }
            }
            assertEquals(failure, generateSequence<Throwable>(thrown) { it.cause }.last())
            assertEquals(listOf(null, null, null, null), mirrored())
        }
    }

    private fun mirrored(): List<Any?> =
        listOf(currentThreadSpan(), currentThreadCollector(), currentThreadConfig(), currentThreadScopeId())

    /** Runs [block] with nothing mirrored onto the thread, as on a target with no thread mirror. */
    private suspend fun withoutMirrors(block: suspend () -> Unit) {
        val span = spanMirror.swap(null)
        val collector = collectorMirror.swap(null)
        val config = configMirror.swap(null)
        val scope = scopeMirror.swap(null)
        try {
            block()
        } finally {
            scopeMirror.restore(scope)
            configMirror.restore(config)
            collectorMirror.restore(collector)
            spanMirror.restore(span)
        }
    }

    private class CollectingLive : LiveAdapter {
        val logs = ArrayList<Pair<String, String?>>()
        override val policy = object : TracePolicy {}
        override fun onLive(record: TraceRecord) {
            logs += (record as LogRecord).message to record.scopeId
        }
    }
}
