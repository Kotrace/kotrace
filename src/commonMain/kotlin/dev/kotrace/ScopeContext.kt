package dev.kotrace

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Runs [block] under a **scope**: a correlation key above traces (`scope ⊇ trace ⊇ span`, ADR-010), such as a
 * session or journey id, which kotrace never interprets. Every record emitted inside carries [scopeId]: a span's
 * alongside its `trace_id`, a span-less emit's ([dev.kotrace.event.emitLog]) alone.
 *
 * A scope is not a span: it opens no tree, has no outcome, and reports nothing. It holds no configuration either, so
 * the adapters in force are unchanged. A nested scope replaces this one until it exits.
 *
 * Outside any scope, a record takes the process-wide fallback installed with
 * `Kotrace.install(fallbackScopeId = …)`, if any (ADR-038). This scope always wins over it, and once it exits the
 * fallback applies again.
 *
 * @sample dev.kotrace.samples.ScopeSamples.scopeUsage
 * @sample dev.kotrace.samples.ScopeSamples.fallbackScopeUsage
 */
expect suspend fun <T> withScope(scopeId: String, block: suspend () -> T): T

/**
 * The [withScope] id in the current coroutine, or null outside any scope. Non-suspend code reads
 * `currentThreadScopeId` instead.
 *
 * Ambient only: it never returns the installed fallback (`Kotrace.install(fallbackScopeId = …)`, ADR-038), which a
 * record emitted here would carry when this is null.
 */
expect suspend fun currentScopeId(): String?

/**
 * Carries the [scope_id][dev.kotrace.event.TraceRecord.scopeId] set by [withScope] (ADR-010). A scope is a
 * correlation key above traces (`scope ⊇ trace ⊇ span`), not a span: it opens no tree and reports nothing. A nested
 * [withScope] replaces it until it exits. As a [ThreadMirrorElement] it mirrors itself for `currentThreadScopeId`.
 */
class ScopeContext(val scopeId: String) :
    ThreadMirrorElement<String?>, AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<ScopeContext>

    override fun updateThreadContext(context: CoroutineContext): String? = scopeMirror.swap(scopeId)

    override fun restoreThreadContext(context: CoroutineContext, oldState: String?) = scopeMirror.restore(oldState)
}
