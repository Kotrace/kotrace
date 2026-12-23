package dev.kotrace

import dev.kotrace.event.emitLog
import dev.kotrace.report.reportTrace
import kotlinx.coroutines.currentCoroutineContext

/**
 * Runs the non-suspend [block] with this coroutine's trace context (its span, collector, [TraceConfig] override and
 * [withScope] id) mirrored onto the thread, then restores what the thread held (ADR-047). A span-less emit
 * ([emitLog]) or a manual [reportTrace] inside sees that context.
 *
 * On the JVM and Android a coroutine's thread already mirrors it, so there this changes nothing for ordinary code. On
 * iOS nothing does: a bare `emitLog` in a [withScope] loses its scope and its flow's adapters without an error, so
 * shared code wraps it in this.
 *
 * What the coroutine lacks is mirrored as absent: inside a `runBlocking` nested in a traced flow, whose own context is
 * empty, [block] does not see the outer flow. [block] cannot suspend, so it never leaves the thread; a throw from it
 * propagates unchanged.
 *
 * @sample dev.kotrace.samples.ScopeSamples.mirroredContextUsage
 */
suspend fun <T> withMirroredContext(block: () -> T): T {
    val context = currentCoroutineContext()
    return mirroringContext(
        span = context[SpanContext]?.span,
        collector = context[SpanCollector],
        config = context[TraceConfig],
        scopeId = context[ScopeContext]?.scopeId,
        block = block,
    )
}
