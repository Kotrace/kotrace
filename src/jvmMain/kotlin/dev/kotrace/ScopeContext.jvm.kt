@file:JvmName("ScopeContextKt")

package dev.kotrace

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

actual suspend fun <T> withScope(scopeId: String, block: suspend () -> T): T =
    withContext(ScopeContext(scopeId)) { block() }

actual suspend fun currentScopeId(): String? = currentCoroutineContext()[ScopeContext]?.scopeId

/**
 * The [withScope] id mirrored onto this thread, or null: what a span-less emit ([dev.kotrace.event.emitLog])
 * correlates under (ADR-010). A suspend caller should prefer [currentScopeId].
 *
 * Ambient only: it never returns the installed fallback (`Kotrace.install(fallbackScopeId = …)`, ADR-038), which a
 * record emitted here would carry when this is null.
 */
fun currentThreadScopeId(): String? = scopeMirror.get()
