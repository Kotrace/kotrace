package dev.kotrace

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

actual suspend fun currentSpan(): Span? = currentCoroutineContext()[SpanContext]?.span

actual suspend fun currentCollector(): SpanCollector? = currentCoroutineContext()[SpanCollector]

actual suspend fun currentConfig(): TraceConfig? = currentCoroutineContext()[TraceConfig]

actual suspend fun currentScopeId(): String? = currentCoroutineContext()[ScopeContext]?.scopeId

actual suspend fun <T> withScope(scopeId: String, block: suspend () -> T): T =
    withContext(ScopeContext(scopeId)) { block() }
