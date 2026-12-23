package dev.kotrace

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The [Span] in the current coroutine, or null. Non-suspend code reads `currentThreadSpan` instead. */
expect suspend fun currentSpan(): Span?

/**
 * Carries the current [Span] in the `CoroutineContext`, so a child [span] finds its parent. As a
 * [ThreadMirrorElement] it mirrors the span onto the thread for `currentThreadSpan`.
 */
class SpanContext(val span: Span) :
    ThreadMirrorElement<Span?>, AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<SpanContext>

    override fun updateThreadContext(context: CoroutineContext): Span? = spanMirror.swap(span)

    override fun restoreThreadContext(context: CoroutineContext, oldState: Span?) = spanMirror.restore(oldState)
}
