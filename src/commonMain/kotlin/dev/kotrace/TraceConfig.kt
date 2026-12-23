package dev.kotrace

import dev.kotrace.adapter.LiveAdapter
import dev.kotrace.adapter.ReportAdapter
import dev.kotrace.adapter.TraceAdapter
import dev.kotrace.adapter.TracePolicy
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The per-flow [TraceConfig] in the current coroutine, or null. Non-suspend code reads `currentThreadConfig`
 * instead.
 */
expect suspend fun currentConfig(): TraceConfig?

/**
 * An immutable fan-out configuration: the consumer's [adapters]. It is either the process-wide default
 * ([Kotrace.install]) or a **per-flow override** in the `CoroutineContext`, which wins for its flow (ADR-010).
 * Overlay one only when a flow needs different sinks.
 *
 * **An overlay applies to the spans opened under it** (ADR-047). A span keeps the override it opened under, so one
 * overlaid inside an open span changes nothing for that span's own events. Nor does it hide the new spans from the
 * outer adapters: the auto-root's report walks the whole tree and goes to the configuration the root opened under. What
 * an adapter must not see is the business of its [TracePolicy].
 *
 * [maxEventsPerSpan] bounds each span's timeline, not the trace's (ADR-029/033): a trace of ten spans can hold ten
 * times as many events. A span reads it once, when it opens, so a configuration overlaid later never changes the
 * cap of a span already open. It must be at least 1. Raise it with care: every append copies the span's timeline,
 * so a span that fills a larger cap costs quadratically more.
 *
 * Every event is stored; each adapter's [TracePolicy] filters it at fan-out (ADR-002), and a
 * [dev.kotrace.event.LogEvent]'s lazy message is built only once an adapter accepts it. As a
 * [ThreadMirrorElement] it mirrors itself onto the thread for `currentThreadConfig`.
 */
class TraceConfig(
    val adapters: List<TraceAdapter>,
    val maxEventsPerSpan: Int = Span.MAX_EVENTS,
) : ThreadMirrorElement<TraceConfig?>, AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<TraceConfig>

    init {
        require(maxEventsPerSpan >= 1) { "maxEventsPerSpan must be at least 1, was $maxEventsPerSpan" }
    }

    val liveAdapters: List<LiveAdapter> = adapters.filterIsInstance<LiveAdapter>()
    val reportAdapters: List<ReportAdapter> = adapters.filterIsInstance<ReportAdapter>()

    override fun updateThreadContext(context: CoroutineContext): TraceConfig? = configMirror.swap(this)

    override fun restoreThreadContext(context: CoroutineContext, oldState: TraceConfig?) = configMirror.restore(oldState)
}
