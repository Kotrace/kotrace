package dev.kotrace

import kotlin.coroutines.CoroutineContext

/**
 * A context element that mirrors itself onto the thread a coroutine runs on, the supertype of [SpanContext],
 * [SpanCollector], [TraceConfig] and [ScopeContext] (ADR-047). On the JVM it is coroutines' `ThreadContextElement`, which
 * coroutines calls at every resume. On other targets nothing calls it, since coroutines has no such element there:
 * [withMirroredContext] mirrors the context for one block instead.
 *
 * Public only because the elements that extend it are; there is no reason to implement it.
 */
expect interface ThreadMirrorElement<S> : CoroutineContext.Element {
    /** Mirrors this element onto the thread, and returns the state [restoreThreadContext] puts back. */
    fun updateThreadContext(context: CoroutineContext): S

    /** Puts back [oldState], what the thread held before [updateThreadContext]. */
    fun restoreThreadContext(context: CoroutineContext, oldState: S)
}
